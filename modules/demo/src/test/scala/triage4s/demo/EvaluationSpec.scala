package triage4s.demo

import org.scalatest.funsuite.AnyFunSuite
import triage4s.*
import java.time.Instant

class EvaluationSpec extends AnyFunSuite:
  private val input = TriageInput("1", "CLI", "Unclear request")
  private val issue = Issue(
    input,
    "https://github.com/pavanvamsi3/copilot-lens/issues/1",
    "open",
    Vector.empty,
    Instant.now().toString,
    Issue.hashInput(input)
  )
  private val result = TriageResult(
    None,
    Some("cli"),
    "Type is unclear.",
    Vector(Evidence("component", "title", "CLI")),
    true,
    Vector("Insufficient context.")
  )
  private val replay = Replay(
    1,
    Instant.now().toString,
    Taxonomy.copilotLens,
    Triage.PromptVersion,
    Vector(RecordedIssue(issue, TriageResponse(result, "test-only", None)))
  )
  private val expected =
    Expected("1", issue.hash, Vector(None), Vector(Some("cli")), true, "heldout", "test reviewer")

  test("reports abstentions and missing outcomes in denominators"):
    val report = Evaluation.score(replay, Vector(expected, expected.copy(id = "2")), "heldout").toOption.get
    assert(report("expected").num == 2)
    assert(report("missingResults").num == 1)
    assert(report("typeAccuracy")("fraction").num == 0.5)
    assert(report("abstentions")("count").num == 1)
    assert(report("coverage")("fraction").num == 0.5)

  test("requires human annotation, nonempty evaluation split and matching source hashes"):
    assert(Evaluation.score(replay, Vector(expected.copy(reviewedBy = "")), "heldout").isLeft)
    assert(Evaluation.score(replay, Vector(expected.copy(inputHash = "wrong")), "heldout").isLeft)
    assert(Evaluation.score(replay, Vector(expected), "development").isLeft)
    assert(Evaluation.score(replay, Vector(expected, expected), "heldout").isLeft)

  test("reports precision and recall for every category, with null for an empty denominator"):
    def recorded(id: String, issueType: Option[String], component: String) =
      val in = TriageInput(id, "CLI", "Unclear request")
      val result = TriageResult(
        issueType,
        Some(component),
        "Recorded for scoring.",
        Vector(Evidence("component", "title", "CLI")) ++ issueType.map(_ =>
          Evidence("issueType", "title", "CLI")
        ),
        issueType.isEmpty,
        if issueType.isEmpty then Vector("Type unclear.") else Vector.empty
      )
      val is = Issue(
        in,
        s"https://github.com/pavanvamsi3/copilot-lens/issues/$id",
        "open",
        Vector.empty,
        Instant.now().toString,
        Issue.hashInput(in)
      )
      RecordedIssue(is, TriageResponse(result, "test-only", None))
    val items = Vector(
      recorded("a", Some("bug"), "cli"),
      recorded("b", Some("bug"), "storage"),
      recorded("c", None, "parsing")
    )
    val hashOf = items.map(i => i.issue.input.id -> i.issue.hash).toMap
    def annotation(id: String, types: Vector[Option[String]], components: Vector[Option[String]]) =
      Expected(id, hashOf.getOrElse(id, "missing"), types, components, false, "heldout", "test reviewer")
    val annotations = Vector(
      annotation("a", Vector(Some("bug")), Vector(Some("cli"))),
      annotation("b", Vector(Some("enhancement")), Vector(Some("storage"), Some("analytics"))),
      annotation("c", Vector(Some("question"), None), Vector(Some("parsing"))),
      annotation("d", Vector(Some("bug")), Vector(Some("cli")))
    )
    val report = Evaluation.score(replay.copy(items = items), annotations, "heldout").toOption.get
    val types = report("perCategory")("types")
    val components = report("perCategory")("components")
    def check(
        v: ujson.Value,
        predicted: Int,
        correct: Int,
        annotated: Int,
        precision: Option[Double],
        recall: Option[Double]
    ) =
      assert(
        v("predicted").num == predicted && v("correct").num == correct && v("annotated").num == annotated,
        v
      )
      assert(precision.fold(v("precision").isNull)(p => v("precision").num == p), v)
      assert(recall.fold(v("recall").isNull)(r => v("recall").num == r), v)
    assert(types.obj.keySet == Taxonomy.copilotLens.types.map(_.id).toSet)
    assert(components.obj.keySet == Taxonomy.copilotLens.components.map(_.id).toSet)
    check(types("bug"), 2, 1, 2, Some(0.5), Some(0.5))
    check(types("enhancement"), 0, 0, 1, None, Some(0.0))
    check(types("question"), 0, 0, 1, None, Some(0.0))
    check(types("documentation"), 0, 0, 0, None, None)
    check(components("cli"), 1, 1, 2, Some(1.0), Some(0.5))
    check(components("storage"), 1, 1, 1, Some(1.0), Some(1.0))
    check(components("analytics"), 0, 0, 1, None, Some(0.0))
    check(components("parsing"), 1, 1, 1, Some(1.0), Some(1.0))
    assert(report("expected").num == 4 && report("missingResults").num == 1)

  test("lists each mismatched example by ID, and missing results separately"):
    def recorded(id: String, issueType: Option[String], component: String, review: Boolean) =
      val in = TriageInput(id, "CLI", "Unclear request")
      val result = TriageResult(
        issueType,
        Some(component),
        "Recorded for scoring.",
        Vector(Evidence("component", "title", "CLI")) ++ issueType.map(_ =>
          Evidence("issueType", "title", "CLI")
        ),
        review,
        if review then Vector("Check.") else Vector.empty
      )
      val is = Issue(
        in,
        s"https://github.com/pavanvamsi3/copilot-lens/issues/$id",
        "open",
        Vector.empty,
        Instant.now().toString,
        Issue.hashInput(in)
      )
      RecordedIssue(is, TriageResponse(result, "test-only", None))
    val items = Vector(
      recorded("ok", Some("bug"), "cli", false),
      recorded("type", Some("bug"), "cli", false),
      recorded("component", Some("bug"), "storage", false),
      recorded("review", Some("bug"), "cli", true)
    )
    val hashOf = items.map(i => i.issue.input.id -> i.issue.hash).toMap
    def annotation(id: String, types: Vector[Option[String]]) =
      Expected(
        id,
        hashOf.getOrElse(id, "missing"),
        types,
        Vector(Some("cli")),
        false,
        "heldout",
        "test reviewer"
      )
    val annotations = Vector(
      annotation("review", Vector(Some("bug"))),
      annotation("type", Vector(Some("enhancement"), None)),
      annotation("ok", Vector(Some("bug"))),
      annotation("component", Vector(Some("bug"))),
      annotation("gone", Vector(Some("bug")))
    )
    val report = Evaluation.score(replay.copy(items = items), annotations, "heldout").toOption.get
    val mismatches = report("mismatches").arr
    assert(mismatches.map(_("id").str) == Seq("component", "review", "type"))
    assert(
      mismatches
        .map(_("failed").arr.map(_.str).toSeq) == Seq(Seq("component"), Seq("needsReview"), Seq("issueType"))
    )
    val typeRow = mismatches.find(_("id").str == "type").get
    assert(typeRow("predicted")("issueType").str == "bug")
    assert(typeRow("expected")("acceptedTypes").arr.toSeq == Seq(ujson.Str("enhancement"), ujson.Null))
    assert(typeRow("expected")("needsReview").bool == false)
    assert(report("missing").arr.map(_.str) == Seq("gone"))
    assert(!report.render().contains("Unclear request"))

  private val syntheticTimestamp = "2026-09-13T21:00:00Z"

  private def classified(id: String): RecordedIssue =
    val in = input.copy(id = id, title = "CLI crashes", body = s"The launcher crashes on startup (case $id).")
    val source = issue.copy(
      input = in,
      url = s"https://github.com/${GitHubSource.Repository}/issues/$id",
      retrievedAt = syntheticTimestamp,
      hash = Issue.hashInput(in)
    )
    val prediction = result.copy(
      issueType = Some("bug"),
      rationale = "An existing CLI operation fails.",
      evidence =
        Vector(Evidence("issueType", "body", "crashes on startup"), Evidence("component", "title", "CLI")),
      needsReview = false,
      reviewReasons = Vector.empty
    )
    RecordedIssue(source, TriageResponse(prediction, "test-only", None))

  private def checkMetric(report: ujson.Value, key: String, count: Int, total: Int, fraction: Double): Unit =
    assert(report(key)("count").num == count, key)
    assert(report(key)("total").num == total, key)
    assert(report(key)("fraction").num == fraction, key)

  test("matches later acceptable type and component outcomes in the same prediction"):
    val item = classified("1")
    val annotation = expected.copy(
      inputHash = item.issue.hash,
      acceptedTypes = Vector(None, Some("bug")),
      acceptedComponents = Vector(None, Some("cli")),
      needsReview = false
    )
    val report = Evaluation
      .score(
        replay.copy(capturedAt = syntheticTimestamp, items = Vector(item)),
        Vector(annotation),
        "heldout"
      )
      .toOption
      .get
    assert(report("expected").num == 1)
    assert(report("recorded").num == 1)
    checkMetric(report, "typeAccuracy", 1, 1, 1.0)
    checkMetric(report, "componentAccuracy", 1, 1, 1.0)
    checkMetric(report, "reviewDecisionAccuracy", 1, 1, 1.0)
    checkMetric(report, "exactMatch", 1, 1, 1.0)
    assert(report("mismatches").arr.isEmpty)

  test("scores only the requested split of a fully recorded mixed dataset"):
    val items = (2 to 7).map(n => classified(n.toString)).toVector
    def annotation(item: RecordedIssue, split: String) =
      expected.copy(
        id = item.issue.input.id,
        inputHash = item.issue.hash,
        acceptedTypes = Vector(Some("bug")),
        acceptedComponents = Vector(Some("cli")),
        needsReview = false,
        split = split
      )
    val annotations = Vector(
      annotation(items(0), "development"),
      annotation(items(1), "heldout").copy(
        acceptedTypes = Vector(Some("enhancement")),
        acceptedComponents = Vector(Some("storage"))
      ),
      annotation(items(2), "development"),
      annotation(items(3), "heldout").copy(acceptedComponents = Vector(Some("storage"))),
      annotation(items(4), "heldout").copy(acceptedTypes = Vector(Some("enhancement"))),
      annotation(items(5), "heldout").copy(needsReview = true)
    )
    val mixed = replay.copy(capturedAt = syntheticTimestamp, items = items)

    val development = Evaluation.score(mixed, annotations, "development").toOption.get
    assert(development("expected").num == 2)
    assert(development("recorded").num == 2)
    assert(development("missingResults").num == 0)
    checkMetric(development, "typeAccuracy", 2, 2, 1.0)
    checkMetric(development, "componentAccuracy", 2, 2, 1.0)
    checkMetric(development, "reviewDecisionAccuracy", 2, 2, 1.0)
    checkMetric(development, "exactMatch", 2, 2, 1.0)
    assert(development("mismatches").arr.isEmpty)

    val heldout = Evaluation.score(mixed, annotations, "heldout").toOption.get
    assert(heldout("expected").num == 4)
    assert(heldout("recorded").num == 4)
    assert(heldout("missingResults").num == 0)
    checkMetric(heldout, "typeAccuracy", 2, 4, 0.5)
    checkMetric(heldout, "componentAccuracy", 2, 4, 0.5)
    checkMetric(heldout, "reviewDecisionAccuracy", 3, 4, 0.75)
    checkMetric(heldout, "exactMatch", 0, 4, 0.0)
    val mismatches = heldout("mismatches").arr
    assert(mismatches.map(_("id").str) == Seq("3", "5", "6", "7"))
    assert(
      mismatches.map(_("failed").arr.map(_.str).toSeq) ==
        Seq(Seq("issueType", "component"), Seq("component"), Seq("issueType"), Seq("needsReview"))
    )
