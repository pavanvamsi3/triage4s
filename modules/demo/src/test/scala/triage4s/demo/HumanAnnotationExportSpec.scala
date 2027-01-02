package triage4s.demo

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import org.scalatest.funsuite.AnyFunSuite
import scala.util.Random
import triage4s.*
import upickle.default.*

class HumanAnnotationExportSpec extends AnyFunSuite:
  private val taxonomy = Taxonomy.copilotLens
  private val timestamp = "2026-01-01T00:00:00Z"
  private def issue(id: String, title: String = "CLI", body: String = "Synthetic body"): Issue =
    val input = TriageInput(id, title, body)
    Issue(
      input,
      s"https://github.com/${GitHubSource.Repository}/issues/$id",
      "open",
      Vector.empty,
      timestamp,
      Issue.hashInput(input)
    )

  private def review(
      item: Issue,
      types: Vector[Option[String]] = Vector(Some("bug")),
      components: Vector[Option[String]] = Vector(Some("cli")),
      needsReview: Boolean = false,
      split: String = "heldout",
      reviewer: String = "synthetic reviewer"
  ): Expected =
    HumanAnnotationExport.record(item, taxonomy, types, components, needsReview, split, reviewer).toOption.get

  private def encoded(items: Vector[Issue], annotations: Vector[Expected]): String =
    HumanAnnotationExport.render(items, taxonomy, annotations).toOption.get

  private def recorded(item: Issue, t: Option[String], c: Option[String], review: Boolean): RecordedIssue =
    val evidence = t.map(_ => Evidence("issueType", "title", item.input.title)).toVector ++
      c.map(_ => Evidence("component", "title", item.input.title)).toVector
    val result = TriageResult(
      t,
      c,
      "Synthetic reason",
      evidence,
      review,
      if review then Vector("Synthetic uncertainty") else Vector.empty
    )
    assert(Validation.validateResult(item.input, taxonomy, result).isRight)
    RecordedIssue(item, TriageResponse(result, "synthetic-model", None))

  private def replay(items: Vector[RecordedIssue]): Replay =
    Replay(1, timestamp, taxonomy, Triage.PromptVersion, items)

  test("the explicit synthetic runMain example prints a usable Expected array"):
    val out = new ByteArrayOutputStream()
    Console.withOut(out) { HumanAnnotationExample.main(Array.empty[String]) }
    val annotations = read[Vector[Expected]](out.toString(UTF_8))
    assert(annotations.map(_.split) == Vector("development", "heldout"))
    assert(annotations.map(_.reviewedBy).distinct == Vector("synthetic reviewer"))
    assert(annotations.head.acceptedTypes == Vector(Some("bug"), Some("enhancement")))
    assert(annotations.last.acceptedTypes == Vector(None))

  test("the existing Expected decoder rejects malformed annotation input"):
    for malformed <- Vector("[", "{}", "[{}]", """[{"id": 5}]""") do
      assert(scala.util.Try(read[Vector[Expected]](malformed)).isFailure)

  test("exports the real Expected encoding; both splits score without manual repair"):
    val a = issue("1")
    val b = issue("2")
    val c = issue("3")
    val d = issue("4")
    val annotations = Vector(
      review(a, Vector(Some("bug"), Some("enhancement")), Vector(None, Some("cli")), true, "development"),
      review(b, Vector(None), Vector(None), true, "development"),
      review(c, Vector(Some("question")), Vector(Some("storage")), false, "heldout"),
      review(d, Vector(Some("bug")), Vector(Some("cli")), false, "heldout")
    )
    val text = encoded(Vector(a, b, c, d), annotations)
    val json = ujson.read(text)
    assert(json(0)("acceptedComponents") == ujson.read("[null,\"cli\"]"))
    assert(json(1)("acceptedTypes") == ujson.read("[null]"))
    val decoded = read[Vector[Expected]](text)
    assert(decoded == annotations)
    val predictions = replay(
      Vector(
        recorded(a, Some("enhancement"), None, true),
        recorded(b, None, None, true),
        recorded(c, Some("bug"), Some("storage"), true)
      )
    )
    val dev = Evaluation.score(predictions, decoded, "development").toOption.get
    assert(dev("expected").num == 2)
    assert(dev("recorded").num == 2)
    assert(dev("exactMatch")("count").num == 2)
    assert(dev("mismatches").arr.isEmpty)
    val heldout = Evaluation.score(predictions, decoded, "heldout").toOption.get
    assert(heldout("expected").num == 2)
    assert(heldout("recorded").num == 1)
    assert(heldout("typeAccuracy")("count").num == 0)
    assert(heldout("componentAccuracy")("count").num == 1)
    assert(heldout("reviewDecisionAccuracy")("count").num == 0)
    assert(heldout("exactMatch")("count").num == 0)
    assert(heldout("missing").arr.map(_.str).toVector == Vector("4"))
    assert(heldout("mismatches").arr.map(_("id").str).toVector == Vector("3"))
    assert(heldout("mismatches")(0)("failed").arr.map(_.str).toVector == Vector("issueType", "needsReview"))

  test("all 64 combinations of outcome shapes, review flags and splits round trip"):
    val item = issue("001")
    val types = Vector(
      Vector(Some("bug")),
      Vector(Some("question"), Some("bug")),
      Vector(None),
      Vector(Some("bug"), None)
    )
    val components = Vector(
      Vector(Some("cli")),
      Vector(Some("storage"), Some("parsing")),
      Vector(None),
      Vector(None, Some("analytics"))
    )
    for
      t <- types
      c <- components
      r <- Vector(true, false)
      s <- Vector("development", "heldout")
    do
      val annotation = review(item, t, c, r, s)
      assert(
        read[Vector[Expected]](encoded(Vector(item), Vector(annotation))) ==
          Vector(Expected("001", item.hash, t, c, r, s, "synthetic reviewer"))
      )

  test("rejects invalid batches, missing or ambiguous issue IDs, invalid taxonomy and duplicate outcomes"):
    val a = issue("1")
    val b = issue("2")
    val x = review(a)
    val y = review(b, split = "development")
    val invalid = Vector(
      x.copy(reviewedBy = ""),
      x.copy(reviewedBy = " \t\n"),
      x.copy(reviewedBy = "\u2003\u00a0"),
      x.copy(reviewedBy = "\u0085"),
      x.copy(reviewedBy = "\ud800"),
      x.copy(reviewedBy = "\u0000\u001b"),
      x.copy(reviewedBy = "\u0000\u2003"),
      x.copy(reviewedBy = "\u0085\u001b"),
      x.copy(reviewedBy = "\u007f"),
      x.copy(split = "Heldout"),
      x.copy(split = "heldout "),
      x.copy(acceptedTypes = Vector.empty),
      x.copy(acceptedComponents = Vector.empty),
      x.copy(acceptedTypes = Vector(Some("invented"))),
      x.copy(acceptedComponents = Vector(Some("invented"))),
      x.copy(acceptedTypes = Vector(Some("bug"), Some("bug"))),
      x.copy(acceptedComponents = Vector(None, None)),
      x.copy(id = "01"),
      x.copy(inputHash = "wrong")
    )
    invalid.foreach(bad =>
      assert(HumanAnnotationExport.render(Vector(a, b), taxonomy, Vector(y, bad)).isLeft)
    )
    assert(HumanAnnotationExport.render(Vector(a, b), taxonomy, Vector.empty).isLeft)
    assert(
      HumanAnnotationExport.render(Vector(a, b), taxonomy, Vector(x, x.copy(split = "development"))).isLeft
    )
    assert(HumanAnnotationExport.render(Vector(a, b, a), taxonomy, Vector(x)).isLeft)
    assert(HumanAnnotationExport.render(Vector(b), taxonomy, Vector(x)).isLeft)
    assert(
      HumanAnnotationExport
        .render(Vector(a, b), taxonomy.copy(types = taxonomy.types.filterNot(_.id == "bug")), Vector(x))
        .isLeft
    )
    assert(HumanAnnotationExport.render(Vector(a, b), taxonomy.copy(types = Vector.empty), Vector(x)).isLeft)
    assert(
      HumanAnnotationExport.render(Vector(a), taxonomy, Vector(x.copy(reviewedBy = "a" * 1050000))).isLeft
    )
    assert(
      HumanAnnotationExport.record(a, taxonomy, Vector.empty, Vector(None), true, "heldout", "Name").isLeft
    )
    assert(
      HumanAnnotationExport.record(a, taxonomy, Vector(Some("bug")), Vector(None), true, "bad", "Name").isLeft
    )

  test("bounds loaded and annotation counts to the existing 90-issue limit before export"):
    val items = Vector.tabulate(91)(i => issue((i + 1).toString))
    val reviews = items.map(review(_))
    assert(read[Vector[Expected]](encoded(items.take(90), reviews.take(90))) == reviews.take(90))
    assert(HumanAnnotationExport.render(items, taxonomy, reviews.take(90)).isLeft)
    assert(HumanAnnotationExport.render(items.take(90), taxonomy, reviews).isLeft)
    assert(HumanAnnotationExport.render(items, taxonomy, reviews).isLeft)
    val giantId = items.head.copy(input = items.head.input.copy(id = "x" * (1024 * 1024 + 1)))
    assert(
      HumanAnnotationExport.record(giantId, taxonomy, Vector(None), Vector(None), true, "heldout", "r").isLeft
    )
    val giantReviewer = "x" * (1024 * 1024 + 1)
    assert(
      HumanAnnotationExport
        .record(items.head, taxonomy, Vector(None), Vector(None), true, "heldout", giantReviewer)
        .isLeft
    )

  test("export respects the existing Evaluation 1 MiB UTF-8 file limit"):
    val a = issue("1")
    val x = review(a, reviewer = "r")
    val limit = 1024 * 1024
    val overhead = encoded(Vector(a), Vector(x)).getBytes(UTF_8).length - 1
    val exact = x.copy(reviewedBy = "r" * (limit - overhead))
    assert(encoded(Vector(a), Vector(exact)).getBytes(UTF_8).length == limit)
    assert(
      HumanAnnotationExport
        .render(Vector(a), taxonomy, Vector(exact.copy(reviewedBy = exact.reviewedBy + "r")))
        .isLeft
    )
    assert(
      HumanAnnotationExport
        .render(Vector(a), taxonomy, Vector(exact.copy(reviewedBy = "😀" * (limit / 4))))
        .isLeft
    )

  test("stale hashes and source edits require explicit re-review, including Unicode and whitespace"):
    val old = issue("1", "Original", "Original body")
    val annotation = review(old)
    val edits = Vector(
      issue("1", "Original!", old.input.body),
      issue("1", old.input.title, "Different body"),
      issue("1", "Different", "Different"),
      issue("1", "Original ", old.input.body),
      issue("1", old.input.title, old.input.body + "\u0301😀\n")
    )
    for changed <- edits do
      assert(HumanAnnotationExport.render(Vector(changed), taxonomy, Vector(annotation)).isLeft)
      assert(
        HumanAnnotationExport
          .render(Vector(changed.copy(hash = old.hash)), taxonomy, Vector(annotation))
          .isLeft
      )
      assert(
        HumanAnnotationExport
          .record(
            changed.copy(hash = old.hash),
            taxonomy,
            Vector(None),
            Vector(None),
            true,
            "heldout",
            "Name"
          )
          .isLeft
      )
      val explicitReview = review(changed)
      assert(
        read[Vector[Expected]](
          encoded(Vector(changed), Vector(explicitReview))
        ).head.inputHash == changed.hash
      )
    val identicalTextDifferentId = issue("2", old.input.title, old.input.body)
    assert(
      HumanAnnotationExport
        .render(Vector(identicalTextDifferentId), taxonomy, Vector(annotation.copy(id = "2")))
        .isLeft
    )
    val invalidUnicode = old.copy(input = old.input.copy(title = "Bad \ud800"))
    assert(
      HumanAnnotationExport
        .record(invalidUnicode, taxonomy, Vector(None), Vector(None), true, "heldout", "Name")
        .isLeft
    )
    val invalid = issue("1", "", "")
    assert(
      HumanAnnotationExport
        .record(invalid, taxonomy, Vector(None), Vector(None), true, "heldout", "Name")
        .isLeft
    )

  test("preserves exact IDs and reviewer text, not source labels, input text, or model outputs"):
    val marker = "RAW-ISSUE-PRIVATE-😀\n\"quoted\""
    val a = issue("001", marker, "b" * 19000).copy(labels = Vector("existing-label-secret"))
    val b = issue("1", "CLI", "Other")
    val first = review(a, reviewer = "Reviewer \"alias\"\n😀")
    val second = review(b, reviewer = " Other ")
    val anns = Vector(second, first)
    val before = encoded(Vector(a, b), anns)
    val changedLabels = a.copy(labels = Vector("unrelated-model-suggestion"))
    val predictionsA = replay(Vector(recorded(a, Some("bug"), Some("cli"), false)))
    val predictionsB = replay(Vector(recorded(a, None, None, true)))
    assert(predictionsA != predictionsB)
    assert(encoded(Vector(b, changedLabels), anns) == before)
    assert(encoded(Vector(a, b), anns) == before)
    assert(!before.contains("RAW-ISSUE-PRIVATE"))
    assert(!before.contains("existing-label-secret"))
    assert(!before.contains("synthetic-model"))
    assert(read[Vector[Expected]](before) == anns)
    assert(a.labels == Vector("existing-label-secret"))

  test("seeded 1200 independent valid and invalid comparisons"):
    val rng = new Random(20270102L)
    val types = Vector("bug", "question", "enhancement", "documentation")
    val components = Vector("cli", "storage", "analytics", "parsing", "documentation")
    def selection(ids: Vector[String]): Vector[Option[String]] =
      rng.shuffle(ids.map(id => Some(id): Option[String]) :+ None).take(1 + rng.nextInt(ids.size + 1))
    for i <- 0 until 1200 do
      withClue(s"seed=20270102 case=$i: ") {
        val item = issue(i.toString, "CLI " + rng.nextInt(), "Unicode 😀 " + rng.nextInt())
        val ts = selection(types)
        val cs = selection(components)
        val r = rng.nextBoolean()
        val s = if rng.nextBoolean() then "development" else "heldout"
        val reviewer = "Synthetic " + i
        val oracle = Expected(item.input.id, Issue.hashInput(item.input), ts, cs, r, s, reviewer)
        val actual = review(item, ts, cs, r, s, reviewer)
        assert(actual == oracle)
        assert(read[Vector[Expected]](encoded(Vector(item), Vector(actual))) == Vector(oracle))
        val bad = i % 6 match
          case 0 => actual.copy(reviewedBy = " ")
          case 1 => actual.copy(inputHash = "stale")
          case 2 => actual.copy(acceptedTypes = Vector(Some("invalid")))
          case 3 => actual.copy(acceptedComponents = cs ++ cs.take(1))
          case 4 => actual.copy(id = actual.id + "0")
          case _ => actual.copy(split = "unknown")
        assert(HumanAnnotationExport.render(Vector(item), taxonomy, Vector(bad)).isLeft)
      }
