package triage4s.demo

import triage4s.{Taxonomy, TriageInput}
import upickle.default.*

/** Run explicitly on synthetic data only. For real reviews use HumanAnnotationExport with loaded issues. */
object HumanAnnotationExample:
  def main(args: Array[String]): Unit =
    if args.nonEmpty then
      System.err.println("Usage: HumanAnnotationExample (prints a synthetic Expected JSON array)")
      sys.exit(1)

    def issue(id: String, title: String): Issue =
      val input = TriageInput(id, title, "Synthetic example.")
      Issue(
        input,
        s"https://github.com/${GitHubSource.Repository}/issues/$id",
        "open",
        Vector.empty,
        "2026-01-01T00:00:00Z",
        Issue.hashInput(input)
      )

    val taxonomy = Taxonomy.copilotLens
    val development = issue("1", "Synthetic CLI example")
    val heldout = issue("2", "Synthetic ambiguous example")
    val output = for
      a <- HumanAnnotationExport.record(
        development,
        taxonomy,
        Vector(Some("bug"), Some("enhancement")),
        Vector(Some("cli")),
        false,
        "development",
        "synthetic reviewer"
      )
      b <- HumanAnnotationExport.record(
        heldout,
        taxonomy,
        Vector(None),
        Vector(None, Some("storage")),
        true,
        "heldout",
        "synthetic reviewer"
      )
      json <- HumanAnnotationExport.render(Vector(development, heldout), taxonomy, Vector(a, b))
      _ <- Either.cond(read[Vector[Expected]](json) == Vector(a, b), (), "Synthetic round trip failed.")
    yield json
    output match
      case Right(json) => println(json)
      case Left(error) =>
        System.err.println(error)
        sys.exit(1)
