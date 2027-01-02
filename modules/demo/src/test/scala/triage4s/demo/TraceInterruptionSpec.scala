package triage4s.demo

import org.scalatest.funsuite.AnyFunSuite
import triage4s.*
import scala.collection.mutable.ArrayBuffer

class TraceInterruptionSpec extends AnyFunSuite:
  import RunTracingSpec.*

  for
    fault <- Vector("start clock", "end clock", "span sink", "summary sink")
    flagRetained <- Vector(false, true)
  do
    test(s"interruptible $fault does not stall the run (flag retained=$flagRetained)"):
      withStore { store =>
        var ticks = 0
        var calls = 0
        val events = ArrayBuffer.empty[String]
        def interruptTrace(message: String): Nothing =
          if flagRetained then Thread.currentThread().interrupt()
          throw new InterruptedException(message)
        val clock = () =>
          ticks += 1
          if (fault == "start clock" && ticks == 1) || (fault == "end clock" && ticks == 2) then
            interruptTrace("CLOCK-CANARY")
          ticks.toLong
        val sink = (line: String) =>
          val event = ujson.read(line)("event").str
          if (fault == "span sink" && event == "classification") ||
            (fault == "summary sink" && event == "run-summary")
          then interruptTrace("SINK-CANARY")
          events += line
          ()
        val trace = new RunTracing(Some("gpt-4o-mini"), Some(price), clock, sink)
        val worker = new ManualWorker(deferred = true)
        val service = new RunService(
          (_, _) => Right(Vector(issue(1), issue(2))),
          store,
          () =>
            Right(
              new Classifier:
                def triage(in: TriageInput, t: Taxonomy) =
                  assert(!Thread.currentThread().isInterrupted)
                  calls += 1
                  Right(response(None))
            ),
          Taxonomy.copilotLens,
          worker = worker,
          tracing = Some(trace)
        )
        try
          assert(service.load("live", "open", 1).isRight)
          assert(service.start(Vector("1", "2"), true).isRight)
          worker.runOne()
          // ManualWorker runs on this thread; observe and clear the restored worker flag
          // before the test thread invokes any serialization or subsequent request.
          assert(Thread.interrupted())
          val run = service.currentRun
          assert(run("status").str == "completed")
          assert(run("items").arr.map(_("status").str).toVector == Vector("suggested", "suggested"))
          assert(calls == 2)
          val firstEvents = events.map(ujson.read(_)).toVector
          val expectedKinds = fault match
            case "span sink"    => Vector("run-summary")
            case "summary sink" => Vector("classification", "classification")
            case _              => Vector("classification", "classification", "run-summary")
          assert(firstEvents.map(_("event").str) == expectedKinds)
          if fault.endsWith("clock") then
            assert(firstEvents.head("latencyNanos") == ujson.Null)
            assert(firstEvents(1)("latencyNanos") != ujson.Null)
          assert(service.start(Vector("1"), true).isRight)
          worker.runOne()
          assert(Thread.interrupted() == fault.endsWith("sink"))
          assert(service.currentRun("status").str == "completed")
          assert(calls == 3)
          val secondEvents = events.drop(firstEvents.size).map(ujson.read(_)).toVector
          val secondKinds = fault match
            case "span sink"    => Vector("run-summary")
            case "summary sink" => Vector("classification")
            case _              => Vector("classification", "run-summary")
          assert(secondEvents.map(_("event").str) == secondKinds)
          if fault.endsWith("clock") then assert(secondEvents.head("latencyNanos") != ujson.Null)
        finally
          service.close()
          Thread.interrupted() // isolate artificial fault flags from ScalaTest runner
      }
