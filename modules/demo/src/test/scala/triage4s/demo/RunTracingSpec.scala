package triage4s.demo

import triage4s.*
import java.nio.file.Files
import java.util.concurrent.{AbstractExecutorService, RejectedExecutionException, TimeUnit}
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.Random
import org.scalatest.funsuite.AnyFunSuite

class RunTracingSpec extends AnyFunSuite:
  import RunTracingSpec.*

  test("tracing is off by default, blank disables it, and unsupported modes do not echo input"):
    assert(!AppConfig.load(Map.empty).toOption.get.tracing.console)
    assert(!AppConfig.load(Map("TRACING_MODE" -> " \t")).toOption.get.tracing.console)
    assert(!AppConfig.load(Map("TRACING_MODE" -> "off")).toOption.get.tracing.console)
    assert(AppConfig.load(Map("TRACING_MODE" -> " console ")).toOption.get.tracing.console)
    val invalid = AppConfig.load(Map("TRACING_MODE" -> "CREDENTIAL-FAULT-SECRET")).left.toOption.get
    assert(!invalid.contains("CREDENTIAL-FAULT-SECRET"))
    assert(AppConfig.load(Map("TRACING_MODE" -> "otel")).isLeft)

  test("operator-supplied USD rates are paired, finite, nonnegative and bounded"):
    def settings(input: String, output: String) = AppConfig.load(
      Map(
        "TRACING_MODE" -> "console",
        "TRACING_INPUT_USD_PER_MILLION" -> input,
        "TRACING_OUTPUT_USD_PER_MILLION" -> output
      )
    )
    assert(
      settings("2", "8").toOption.get.tracing.pricing.contains(TracePricing(BigDecimal(2), BigDecimal(8)))
    )
    assert(settings("0", "0").isRight)
    assert(AppConfig.load(Map("TRACING_INPUT_USD_PER_MILLION" -> "2")).isLeft)
    Vector("-1", "Infinity", "NaN", "1e10000", "CREDENTIAL-FAULT-SECRET", "1.1234567890123", "1000001")
      .foreach { v =>
        val err = settings(v, "8").left.toOption.get
        assert(!err.contains("CREDENTIAL-FAULT-SECRET"))
      }

  test("one terminal span per classification, complete outcomes and exact known cost; no raw data"):
    val outputs = Vector(
      Right(response(Some(TokenUsage(1000, 250, 1250)))),
      Right(response(Some(TokenUsage(0, 0, 0)), review = true, model = "MODEL-CANARY")),
      Left(TriageError.ProviderFailure("ERROR-CANARY\n\u0000"))
    )
    withStore { store =>
      val messages = ArrayBuffer.empty[String]
      var count = 0L
      var clock = 100L
      val tracing =
        new RunTracing(Some("gpt-4o-mini"), Some(price), () => { clock += 50; clock }, messages += _)
      val service = new RunService(
        (_, _) => Right((1 to 3).map(issue).toVector),
        store,
        () =>
          Right(
            new Classifier:
              def triage(in: TriageInput, t: Taxonomy) =
                count += 1
                outputs(in.id.toInt - 1)
          ),
        Taxonomy.copilotLens,
        worker = new ManualWorker(),
        attempts = () => count,
        tracing = Some(tracing)
      )
      try
        assert(service.load("live", "open", 1).isRight)
        assert(service.start(Vector("1", "2", "3"), true).isRight)
        assert(service.currentRun("status").str == "completed")
        val events = messages.map(ujson.read(_)).toVector
        assert(events.size == 4)
        assert(events.take(3).map(_("event").str) == Vector.fill(3)("classification"))
        assert(events.take(3).map(_("outcome").str) == Vector("suggested", "needs-review", "error"))
        assert(events.take(3).map(_("ordinal").num.toInt) == Vector(1, 2, 3))
        assert(events.take(3).forall(_("latencyNanos").str == "50"))
        assert(events(0)("model").str == "gpt-4o-mini")
        assert(events(1)("model").str == "other")
        assert(events(0)("estimatedFinalResponseUSD").str == "0.004")
        assert(events(1)("estimatedFinalResponseUSD") == ujson.Null)
        assert(events(2)("usage") == ujson.Null)
        assert(events(1)("usage")("total").num == 0)
        val summary = events.last
        assert(summary("event").str == "run-summary")
        assert(summary("classifications").num == 3)
        assert(summary("reportedUsageCount").num == 2)
        assert(summary("missingUsageCount").num == 1)
        assert(summary("knownFinalUsage")("total").num == 1250)
        assert(summary("estimatedCostCount").num == 1)
        assert(summary("knownEstimatedFinalResponseUSD").str == "0.004")
        assert(summary("observedProviderAttempts").str == "3")
        for marker <- Vector(
            "TITLE-CANARY",
            "BODY-CANARY",
            "LABEL-CANARY",
            "RATIONALE-CANARY",
            "MODEL-CANARY",
            "ERROR-CANARY",
            "REASON-CANARY",
            "QUOTE-CANARY",
            "REVIEWER-CANARY"
          )
        do assert(!messages.mkString("\n").contains(marker))
        assert(service.currentRun("items")(2)("error").str.contains("ERROR-CANARY")) // existing UI unchanged
      finally service.close()
    }

  test("invalid final usage is unknown; no pricing on absent usage, unpriced model or unknown rates"):
    val trace = new RunTracing(Some("gpt-4o-mini"), Some(price), () => 0L, _ => ())
    val cases = Vector(
      None,
      Some(TokenUsage(-1, 2, 1)),
      Some(TokenUsage(1, -2, 1)),
      Some(TokenUsage(1, 2, 4)),
      Some(TokenUsage(Int.MaxValue, Int.MaxValue, -2))
    )
    for u <- cases do
      val e = trace.span("local", 1, Right(response(u)), Some(0L), 0L, 1L)
      assert(e.usage.isEmpty)
      assert(e.estimatedFinalResponseUSD.isEmpty)
    val noRates = new RunTracing(Some("gpt-4o-mini"), None, () => 0L, _ => ())
    val valid = Some(TokenUsage(100, 20, 120))
    assert(
      noRates.span("local", 1, Right(response(valid)), Some(0L), 0L, 1L).estimatedFinalResponseUSD.isEmpty
    )
    assert(
      trace
        .span("local", 1, Right(response(valid, model = "other-model")), Some(0L), 0L, 1L)
        .estimatedFinalResponseUSD
        .isEmpty
    )
    assert(
      trace
        .span("local", 1, Right(response(Some(TokenUsage(0, 0, 0)))), Some(0L), 0L, 1L)
        .estimatedFinalResponseUSD
        .contains(BigDecimal(0))
    )

  test("seeded independent decimal oracle covers valid large counts, tiny unknown and inconsistent usage"):
    val random = new Random(92815L)
    val prices = TracePricing(BigDecimal("0.000000000001"), BigDecimal("999999.123456789012"))
    val trace = new RunTracing(Some("gpt-4o-mini"), Some(prices), () => 7L, _ => ())
    for _ <- 1 to 1500 do
      val in = random.nextInt(Int.MaxValue)
      val out = random.nextInt(Int.MaxValue - in)
      val result =
        trace.span("local", 1, Right(response(Some(TokenUsage(in, out, in + out)))), Some(8L), 0L, 1L)
      val expected = new java.math.BigDecimal("0.000000000001")
        .multiply(java.math.BigDecimal.valueOf(in.toLong))
        .add(
          new java.math.BigDecimal("999999.123456789012").multiply(java.math.BigDecimal.valueOf(out.toLong))
        )
        .movePointLeft(6)
      assert(result.estimatedFinalResponseUSD.get.bigDecimal.compareTo(expected) == 0)
      assert(result.latencyNanos.isEmpty)
      assert(
        trace.span("local", 1, Right(response(Some(TokenUsage(in, out, -1)))), Some(0L), 0L, 1L).usage.isEmpty
      )
    assert(
      trace
        .span("local", 1, Right(response(Some(TokenUsage(Int.MaxValue, 0, Int.MaxValue)))), Some(7L), 0L, 1L)
        .latencyNanos
        .contains(0L)
    )

  test("unreported usage and cost stay null in summary; replay has no classification spans or live cost"):
    withStore { store =>
      val messages = ArrayBuffer.empty[String]
      val trace = new RunTracing(Some("gpt-4o-mini"), Some(price), () => 0L, messages += _)
      val service = new RunService(
        (_, _) => Right(Vector(issue(1))),
        store,
        () =>
          Right(
            new Classifier:
              def triage(in: TriageInput, t: Taxonomy) = Right(response(None))
          ),
        Taxonomy.copilotLens,
        worker = new ManualWorker(),
        tracing = Some(trace)
      )
      try
        service.load("live", "open", 1)
        assert(service.start(Vector("1"), true).isRight)
        val summary = ujson.read(messages.last)
        assert(summary("knownFinalUsage") == ujson.Null)
        assert(summary("knownEstimatedFinalResponseUSD") == ujson.Null)
        assert(summary("observedProviderAttempts") == ujson.Null)
        val replay = Replay(
          1,
          "2026-01-01T00:00:00Z",
          Taxonomy.copilotLens,
          Triage.PromptVersion,
          Vector(RecordedIssue(issue(1), response(Some(TokenUsage(1000, 250, 1250)), review = true)))
        )
        assert(store.saveReplay(replay).isRight)
        assert(service.load("replay", "open", 1).isRight)
        messages.clear()
        assert(service.start(Vector("1"), false).isRight)
        assert(messages.size == 1)
        val replaySummary = ujson.read(messages.head)
        assert(replaySummary("mode").str == "replay")
        assert(replaySummary("classifications").num == 0)
        assert(replaySummary("knownFinalUsage") == ujson.Null)
        assert(replaySummary("knownEstimatedFinalResponseUSD") == ujson.Null)
      finally service.close()
    }

  test(
    "disabled and enabled preserve order and logical calls under 100 repeated schedules; retries are final-only"
  ):
    withStore { store =>
      def run(traced: Boolean) =
        val messages = ArrayBuffer.empty[String]
        val trace = new RunTracing(Some("gpt-4o-mini"), Some(price), () => 0L, messages += _)
        val worker = new ManualWorker(deferred = true)
        val called = ArrayBuffer.empty[String]
        var attempts = 0L
        val classifier = new Classifier:
          def triage(in: TriageInput, tax: Taxonomy) =
            called += in.id
            if in.id == "1" then
              attempts += 3
              Right(response(Some(TokenUsage(1000, 250, 1250))))
            else if in.id == "2" then
              attempts += 3
              throw new IllegalStateException("THROWN-CANARY", new RuntimeException("CAUSE-CANARY"))
            else
              attempts += 1
              Right(response(Some(TokenUsage(0, 0, 0)), review = true))
        val service = new RunService(
          (_, _) => Right((1 to 10).map(issue).toVector),
          store,
          () => Right(classifier),
          Taxonomy.copilotLens,
          worker,
          () => attempts,
          Option.when(traced)(trace)
        )
        val statuses = ArrayBuffer.empty[Vector[String]]
        try
          service.load("live", "open", 1)
          assert(service.start(Vector.empty, true).isLeft)
          assert(messages.isEmpty)
          for _ <- 1 to 100 do
            val ids = (1 to 10).map(_.toString).toVector
            val before = messages.size
            assert(service.start(ids, true).isRight)
            assert(messages.size == before)
            assert(service.start(ids, true).isLeft)
            worker.runOne()
            assert(service.currentRun("status").str == "completed")
            statuses += service.currentRun("items").arr.map(_("status").str).toVector
            if traced then
              assert(messages.size - before == 11)
              val ev = messages.drop(before).map(ujson.read(_))
              assert(ev.head("providerAttempts").str == "3")
              assert(ev(1)("providerAttempts").str == "3")
              assert(ev.head("estimatedFinalResponseUSD").str == "0.004")
              assert(ev(1)("estimatedFinalResponseUSD") == ujson.Null)
              val s = ev.last
              assert(s("knownEstimatedFinalResponseUSD").str == "0.004")
              assert(s("multiAttemptClassifications").num == 2)
              assert(s("observedProviderAttempts").str == "14")
          assert(!messages.mkString.contains("THROWN-CANARY"))
          assert(!messages.mkString.contains("CAUSE-CANARY"))
          (statuses.toVector, called.toVector, attempts)
        finally service.close()
      assert(run(false) == run(true))
    }

  test("real Triage and ReliableClient over scripted replies: retry, exhaust, malformed and console privacy"):
    import org.llm4s.error.ServiceError
    import org.llm4s.testkit.{Reply, ScriptedLLMClient}
    import org.llm4s.llmconnect.model.{TokenUsage as LlmUsage}
    import scala.concurrent.duration.*
    import java.io.{ByteArrayOutputStream, PrintStream}
    val valid = ujson
      .Obj(
        "issueType" -> "bug",
        "component" -> "cli",
        "rationale" -> "RETURNED-PROSE-CANARY",
        "evidence" -> ujson.Arr(
          ujson.Obj("target" -> "issueType", "field" -> "title", "quote" -> "QUOTE-CANARY"),
          ujson.Obj("target" -> "component", "field" -> "title", "quote" -> "CLI")
        ),
        "needsReview" -> false,
        "reviewReasons" -> ujson.Arr()
      )
      .render()
    val success = Reply.text(valid).withModel("gpt-4o-mini").withUsage(LlmUsage(1000, 250, 1250))
    val unavailable = Reply.failure(ServiceError(503, "test", "PROVIDER-ERROR-CANARY"))
    val malformed = Reply
      .text("INVALID-OUTPUT-CANARY")
      .withModel("MODEL-CONFIG-CANARY")
      .withUsage(LlmUsage(1000, 250, 1250))
    val scripted = ScriptedLLMClient.sequence(
      unavailable,
      unavailable,
      success,
      unavailable,
      unavailable,
      unavailable,
      malformed
    )
    val delays = ArrayBuffer.empty[FiniteDuration]
    val (configured, counter) = Reliability.wrap(
      ConfiguredProvider(scripted, "gemini", "gpt-4o-mini"),
      None,
      sleep = delay => delays += delay
    )
    val stdout = new ByteArrayOutputStream()
    val stderr = new ByteArrayOutputStream()
    val out = new PrintStream(stdout, true, java.nio.charset.StandardCharsets.UTF_8)
    val err = new PrintStream(stderr, true, java.nio.charset.StandardCharsets.UTF_8)
    withStore { store =>
      val markedTaxonomy = Taxonomy.copilotLens.copy(
        types = Taxonomy.copilotLens.types.map(c => c.copy(description = c.description + " PROMPT-CANARY"))
      )
      val trace = new RunTracing(Some("gpt-4o-mini"), Some(price), () => 0L)
      val service = new RunService(
        (_, _) => Right((1 to 3).map(issue).toVector),
        store,
        () => Right(new Triage(configured.client)),
        markedTaxonomy,
        worker = new ManualWorker(),
        attempts = () => counter.attempts,
        tracing = Some(trace)
      )
      try
        Console.withOut(out) {
          Console.withErr(err) {
            service.load("live", "open", 1)
            assert(service.start(Vector("1", "2", "3"), true).isRight)
            assert(service.currentRun("status").str == "completed")
          }
        }
        assert(counter.attempts == 7)
        assert(scripted.callCount == 7)
        assert(delays.size == 4)
        assert(
          service.currentRun("items").arr.map(_("status").str).toVector == Vector(
            "suggested",
            "error",
            "error"
          )
        )
        val output = stdout.toString(java.nio.charset.StandardCharsets.UTF_8)
        val errors = stderr.toString(java.nio.charset.StandardCharsets.UTF_8)
        val events = output.linesIterator.map(ujson.read(_)).toVector
        assert(events.size == 4)
        assert(events.take(3).map(_("providerAttempts").str) == Vector("3", "3", "1"))
        assert(events(0)("estimatedFinalResponseUSD").str == "0.004")
        assert(events(1)("usage") == ujson.Null)
        assert(events(2)("usage") == ujson.Null) // invalid completion discarded by Triage, not a zero
        assert(events.last("knownEstimatedFinalResponseUSD").str == "0.004")
        for marker <- Vector(
            "TITLE-CANARY",
            "BODY-CANARY",
            "LABEL-CANARY",
            "QUOTE-CANARY",
            "PROMPT-CANARY",
            "RETURNED-PROSE-CANARY",
            "INVALID-OUTPUT-CANARY",
            "PROVIDER-ERROR-CANARY",
            "MODEL-CONFIG-CANARY"
          )
        do assert(!(output + errors).contains(marker))
      finally
        service.close()
        configured.client.close()
    }

  test("rejected worker starts report a zero-classification summary; no fabricated spans"):
    withStore { store =>
      val messages = ArrayBuffer.empty[String]
      val worker = new ManualWorker()
      worker.shutdown()
      val trace = new RunTracing(Some("CONFIG-CANARY"), Some(price), () => 0L, messages += _)
      val service = new RunService(
        (_, _) => Right(Vector(issue(1))),
        store,
        () =>
          Right(
            new Classifier:
              def triage(in: TriageInput, t: Taxonomy) = fail("rejected worker cannot classify")
          ),
        Taxonomy.copilotLens,
        worker = worker,
        tracing = Some(trace)
      )
      try
        service.load("live", "open", 1)
        assert(service.start(Vector("1"), true).isLeft)
        assert(service.currentRun("status").str == "completed")
        assert(messages.size == 1)
        val summary = ujson.read(messages.head)
        assert(summary("selected").num == 1)
        assert(summary("classifications").num == 0)
        assert(summary("knownFinalUsage") == ujson.Null)
        assert(!messages.head.contains("CONFIG-CANARY"))
      finally service.close()
    }

  test("faulty clock and throwing sink never change results or prevent completion"):
    withStore { store =>
      var writes = 0
      val trace = new RunTracing(
        Some("gpt-4o-mini"),
        Some(price),
        () => throw new IllegalStateException("CLOCK-CANARY"),
        _ => { writes += 1; throw new IllegalStateException("SINK-CANARY") }
      )
      val service = new RunService(
        (_, _) => Right(Vector(issue(1), issue(2))),
        store,
        () =>
          Right(
            new Classifier:
              def triage(in: TriageInput, t: Taxonomy) = Right(response(None))
          ),
        Taxonomy.copilotLens,
        worker = new ManualWorker(),
        tracing = Some(trace)
      )
      try
        service.load("live", "open", 1)
        assert(service.start(Vector("1", "2"), true).isRight)
        assert(service.currentRun("status").str == "completed")
        assert(writes == 3)
        assert(service.currentRun("items").arr.forall(_("status").str == "suggested"))
      finally service.close()
    }

object RunTracingSpec:
  val price = TracePricing(BigDecimal(2), BigDecimal(8))
  def issue(id: Int): Issue =
    val input = TriageInput(id.toString, "TITLE-CANARY crashes CLI QUOTE-CANARY", "BODY-CANARY\n\u0000")
    Issue(
      input,
      s"https://github.com/pavanvamsi3/copilot-lens/issues/$id",
      "open",
      Vector("LABEL-CANARY"),
      "2026-01-01T00:00:00Z",
      Issue.hashInput(input)
    )
  def response(
      usage: Option[TokenUsage],
      review: Boolean = false,
      model: String = "gpt-4o-mini"
  ): TriageResponse =
    if review then
      TriageResponse(
        TriageResult(None, None, "RATIONALE-CANARY", Vector.empty, true, Vector("REASON-CANARY")),
        model,
        usage
      )
    else
      TriageResponse(
        TriageResult(
          Some("bug"),
          Some("cli"),
          "RATIONALE-CANARY",
          Vector(Evidence("issueType", "title", "QUOTE-CANARY"), Evidence("component", "title", "CLI")),
          false,
          Vector.empty
        ),
        model,
        usage
      )
  def withStore[A](test: SnapshotStore => A): A =
    val root = Files.createTempDirectory("triage-tracing-test")
    try test(new SnapshotStore(root))
    finally
      val paths = Files.walk(root)
      try paths.iterator().asScala.toVector.sortBy(_.getNameCount).reverse.foreach(Files.delete)
      finally paths.close()
  final class ManualWorker(deferred: Boolean = false) extends AbstractExecutorService:
    private var pending: Option[Runnable] = None
    private var closed = false
    override def execute(command: Runnable): Unit =
      if closed then throw new RejectedExecutionException()
      if deferred then
        require(pending.isEmpty)
        pending = Some(command)
      else command.run()
    def runOne(): Unit =
      val job = pending.get
      pending = None
      job.run()
    override def shutdown(): Unit = { closed = true }
    override def shutdownNow(): java.util.List[Runnable] =
      shutdown()
      val stopped = pending.toList
      pending = None
      stopped.asJava
    override def isShutdown(): Boolean = closed
    override def isTerminated(): Boolean = closed && pending.isEmpty
    override def awaitTermination(timeout: Long, unit: TimeUnit): Boolean = isTerminated()
