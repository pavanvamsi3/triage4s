package triage4s.demo

import java.nio.charset.StandardCharsets.UTF_8
import triage4s.{Taxonomy, Validation}
import upickle.default.*

/** Offline review and export only: no model responses, existing labels, or persistence are used. */
object HumanAnnotationExport:
  // Match the existing Evaluation command's annotation-file limit.
  private val MaxExportBytes = 1024 * 1024
  // SnapshotStore/GitHubSource already limit loaded issues to 90.
  private val MaxIssues = 90
  private val Splits = Set("development", "heldout")

  /** Capture the hash of the exact issue being reviewed. The caller must present this issue to the reviewer
    * before invoking this method; do not invoke it automatically on reload.
    */
  def record(
      issue: Issue,
      taxonomy: Taxonomy,
      acceptedTypes: Vector[Option[String]],
      acceptedComponents: Vector[Option[String]],
      needsReview: Boolean,
      split: String,
      reviewedBy: String
  ): Either[String, Expected] =
    val annotation = Expected(
      issue.input.id,
      issue.hash,
      acceptedTypes,
      acceptedComponents,
      needsReview,
      split,
      reviewedBy
    )
    for
      _ <- checkedTaxonomy(taxonomy)
      _ <- Either.cond(
        annotation.reviewedBy.length.toLong + annotation.id.length <= MaxExportBytes,
        (),
        "Annotation metadata exceeds the 1 MiB limit."
      )
      _ <- checkedIssue(issue)
      _ <- checkedAnnotation(annotation, taxonomy)
    yield annotation

  /** Explicit export action. Validate the whole batch, then return an existing Expected JSON array. All
    * selected IDs must refer to current loaded issues. Capture time and current hashes must agree; changed
    * inputs require explicit human review again. Caller chooses if and where to persist the result.
    */
  def render(
      currentIssues: Vector[Issue],
      taxonomy: Taxonomy,
      annotations: Vector[Expected]
  ): Either[String, String] =
    for
      _ <- checkedTaxonomy(taxonomy)
      _ <- Either.cond(annotations.nonEmpty, (), "At least one human annotation is required.")
      _ <- Either.cond(
        currentIssues.size <= MaxIssues && annotations.size <= MaxIssues,
        (),
        "At most 90 issues may be exported."
      )
      // Bound the variable-size metadata before hashing or serializing. Limit counts first.
      _ <- Either.cond(
        currentIssues.iterator.map(_.input.id.length.toLong).sum <= MaxExportBytes &&
          annotations.iterator.map(a => a.reviewedBy.length.toLong + a.id.length).sum <= MaxExportBytes,
        (),
        "Annotation metadata exceeds the 1 MiB limit."
      )
      _ <- Either.cond(
        annotations.map(_.id).distinct.size == annotations.size,
        (),
        "Annotation IDs must be unique."
      )
      _ <- Either.cond(
        currentIssues.map(_.input.id).distinct.size == currentIssues.size,
        (),
        "Loaded issue IDs must be unique."
      )
      _ <- currentIssues.foldLeft[Either[String, Unit]](Right(())) { (previous, issue) =>
        previous.flatMap(_ => checkedIssue(issue))
      }
      byId = currentIssues.map(issue => issue.input.id -> issue).toMap
      _ <- annotations.foldLeft[Either[String, Unit]](Right(())) { (previous, annotation) =>
        previous.flatMap { _ =>
          for
            _ <- checkedAnnotation(annotation, taxonomy)
            current <- byId.get(annotation.id).toRight("An annotation refers to a missing issue.")
            _ <- Either.cond(
              annotation.inputHash == current.hash,
              (),
              "An annotation is stale; explicit re-review is required."
            )
          yield ()
        }
      }
      json = write(annotations, indent = 2)
      _ <- Either.cond(
        json.getBytes(UTF_8).length <= MaxExportBytes,
        (),
        "Annotation export exceeds the 1 MiB limit."
      )
    yield json

  private def checkedTaxonomy(taxonomy: Taxonomy): Either[String, Unit] =
    Validation.validateTaxonomy(taxonomy).left.map(_ => "The active taxonomy is invalid.")

  private def checkedIssue(issue: Issue): Either[String, Unit] =
    Validation.validateInput(issue.input).left.map(_ => "A loaded issue has invalid input.").flatMap { _ =>
      val encoder = UTF_8.newEncoder()
      if !encoder.canEncode(issue.input.id) || !encoder.canEncode(issue.input.title) ||
        !encoder.canEncode(issue.input.body)
      then Left("A loaded issue has invalid Unicode.")
      else
        Either.cond(
          Issue.hashInput(issue.input) == issue.hash,
          (),
          "A loaded issue has an invalid or stale input hash."
        )
    }

  private def checkedAnnotation(annotation: Expected, taxonomy: Taxonomy): Either[String, Unit] =
    def choices(values: Vector[Option[String]], allowed: Set[String]): Boolean =
      values.nonEmpty && values.size <= allowed.size + 1 &&
        values.distinct.size == values.size && values.flatten.forall(allowed.contains)

    if annotation.reviewedBy.trim.isEmpty ||
      annotation.reviewedBy.forall(c =>
        c.isWhitespace || Character.isSpaceChar(c) || Character.isISOControl(c)
      )
    then Left("A nonblank reviewer name is required.")
    else if annotation.reviewedBy.length > MaxExportBytes || !UTF_8
        .newEncoder()
        .canEncode(annotation.reviewedBy)
    then Left("The reviewer name is too large or has invalid Unicode.")
    else if !Splits.contains(annotation.split) then Left("Split must be development or heldout.")
    else if !choices(annotation.acceptedTypes, taxonomy.types.map(_.id).toSet) ||
      !choices(annotation.acceptedComponents, taxonomy.components.map(_.id).toSet)
    then Left("Acceptable outcomes must be nonempty, unique, and from the active taxonomy (or abstention).")
    else Right(())
