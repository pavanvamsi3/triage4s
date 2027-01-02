package triage4s.demo

import triage4s.*
import java.lang.management.ManagementFactory
import scala.collection.mutable.ArrayBuffer

/** Explicit, local-only test benchmark: `sbt "demo/Test/runMain triage4s.demo.RunTracingBenchmark"` Fake
  * synchronous worker; no network, sleeps, file writes or terminal device I/O in measurements.
  */
object RunTracingBenchmark:
  def main(args: Array[String]): Unit =
    RunTracingSpec.withStore { store =>
      val issues = (1 to 10).map(RunTracingSpec.issue).toVector
      val ids = issues.map(_.input.id)
      val result = RunTracingSpec.response(Some(TokenUsage(1000, 250, 1250)))
      var checksum = 0L
      val tracing = new RunTracing(
        Some("gpt-4o-mini"),
        Some(RunTracingSpec.price),
        () => System.nanoTime(),
        line => checksum += line.length
      )
      def make(trace: Option[RunTracing]) =
        new RunService(
          (_, _) => Right(issues),
          store,
          () =>
            Right(
              new Classifier:
                def triage(in: TriageInput, tax: Taxonomy) = Right(result)
            ),
          Taxonomy.copilotLens,
          worker = new RunTracingSpec.ManualWorker(),
          tracing = trace
        )
      val off = make(None)
      val on = make(Some(tracing))
      val allocation = ManagementFactory.getThreadMXBean match
        case bean: com.sun.management.ThreadMXBean if bean.isThreadAllocatedMemorySupported =>
          if !bean.isThreadAllocatedMemoryEnabled then bean.setThreadAllocatedMemoryEnabled(true)
          Some(bean)
        case _ => None
      def allocated(): Option[Long] = allocation.map(_.getCurrentThreadAllocatedBytes)
      def block(service: RunService, n: Int): (Vector[Double], Option[Double]) =
        val bytesBefore = allocated()
        val elapsed = Vector.tabulate(n) { _ =>
          val start = System.nanoTime()
          require(service.start(ids, true).isRight)
          (System.nanoTime() - start).toDouble / 1000
        }
        val bytes = for before <- bytesBefore; after <- allocated() yield (after - before).toDouble / n
        (elapsed, bytes)
      try
        require(off.load("live", "open", 1).isRight)
        require(on.load("live", "open", 1).isRight)
        val warmupBlocks = 8
        val sampleBlocks = 30
        val runsPerBlock = 100
        for i <- 1 to warmupBlocks do
          if i % 2 == 0 then { block(off, runsPerBlock); block(on, runsPerBlock) }
          else { block(on, runsPerBlock); block(off, runsPerBlock) }
        val offSamples = ArrayBuffer.empty[(Vector[Double], Option[Double])]
        val onSamples = ArrayBuffer.empty[(Vector[Double], Option[Double])]
        for i <- 1 to sampleBlocks do
          if i % 2 == 0 then { offSamples += block(off, runsPerBlock); onSamples += block(on, runsPerBlock) }
          else { onSamples += block(on, runsPerBlock); offSamples += block(off, runsPerBlock) }
        def percentile(values: Seq[Double], q: Double): Double =
          val sorted = values.sorted
          sorted(math.ceil(sorted.size * q).toInt.max(1) - 1)
        println(
          s"warmupBlocks=$warmupBlocks sampleBlocks=$sampleBlocks runsPerBlock=$runsPerBlock classificationsPerRun=10"
        )
        println("mode,run,microsecondsPerRun,meanThreadAllocatedBytesPerRunInBlock")
        Seq("off" -> offSamples.toVector, "on" -> onSamples.toVector).foreach { (mode, samples) =>
          samples.zipWithIndex.foreach { case ((times, bytes), i) =>
            times.zipWithIndex.foreach { case (time, run) =>
              println(s"$mode,${i * runsPerBlock + run},$time,${bytes.fold("NA")(_.toString)}")
            }
          }
          val times = samples.flatMap(_._1)
          val bytes = samples.flatMap(_._2)
          println(s"$mode p50_us=${percentile(times, 0.5)} p95_us=${percentile(times, 0.95)}")
          if bytes.nonEmpty then println(s"$mode median_thread_allocated_bytes=${percentile(bytes, 0.5)}")
        }
        require(checksum > 0)
        println(s"renderedTraceCharacters=$checksum (discarded after counting)")
      finally
        on.close()
        off.close()
    }
