# Offline human annotation export

This first milestone introduces a typed, offline review/export API in the demo module.
It does not add dashboard controls, GitHub label writes, provider calls, or automatic data
persistence. No annotation uses a model suggestion, replay, or existing GitHub label to
derive an expected outcome. The human caller is responsible for making independent choices.

## Review before seeing predictions

1. Load local issues (for the existing snapshots, use `SnapshotStore.loadIssues()`).
   Show only the issue identity and source text to the reviewer. Before seeing any model
   prediction, choose and record the development and heldout subsets, and independently
   decide the accepted type(s), component(s), expected review status, and reviewer name.
2. Capture each decision while holding the exact immutable `Issue` shown to the reviewer.
   Do not invoke capture automatically when an issue is refreshed.
3. When the reviewer deliberately exports, pass the current loaded issue collection and
   recorded decisions to the export routine. This checks identity, current content, and
   the active taxonomy. If an issue has changed, inspect it, explicitly review it again,
   and replace that annotation. Do not copy a new hash onto an old decision.
4. Save the returned JSON locally only if intended, before producing heldout predictions.
   After iterative prompt/rule development, score the heldout set once without tuning
   against its labels. Preserve a separate heldout record if needed because the existing
   evaluation command loads only the latest replay.

## Scala API

```scala
import triage4s.Taxonomy
import triage4s.demo.{Expected, HumanAnnotationExport, Issue, SnapshotStore}
import java.nio.file.Path

val taxonomy = Taxonomy.copilotLens
val loaded = new SnapshotStore(Path.of(".")).loadIssues()

// Call only after the human has reviewed the exact shown issue and supplied all decisions.
def capture(shown: Issue, types: Vector[Option[String]],
            components: Vector[Option[String]], review: Boolean,
            split: String, reviewer: String): Either[String, Expected] =
  HumanAnnotationExport.record(shown, taxonomy, types, components, review, split, reviewer)

// In a later, explicit export action, supply the CURRENT loaded issues.
// Keep the original reviewed object; never recompute the captured hash on reload.
def exportReviewed(current: Vector[Issue], decisions: Vector[Expected]) =
  HumanAnnotationExport.render(current, taxonomy, decisions)
```

`record` binds the annotation to the exact issue ID and validates its stored hash against
`Issue.hashInput`. `render` checks the hashes again, validates all annotations before
serializing, and returns a normal `Expected` JSON array. It makes no network calls and
does not write files or print output. On validation failure it returns a generic error,
never partially exported content. Callers must explicitly decide whether to persist the
JSON. When saving, keep the file private (e.g. owner-only permissions), do not overwrite
existing labels inadvertently, and handle write failures. The existing evaluation path
accepts a file of up to 1 MiB. Export also enforces the existing 90-issue snapshot
limit and bounds metadata before serialization.

All IDs, reviewer text, annotation ordering and outcome ordering are preserved exactly;
no trimming or case-folding takes place. Reviewer names consisting only of Unicode whitespace and/or ISO control characters,
including strings trimmed to empty by Evaluation,
unknown categories, invalid splits, empty choices, duplicate choices, duplicate issue IDs
(even across splits), missing IDs, and stale cached or captured hashes are rejected.
`None` is an explicit acceptable abstention; an empty vector is not a choice. The pinned
uPickle 4.4.3 encoder produces `[null]` for one accepted abstention and
`["cli", null]` for either CLI or abstention.
Both review flags are preserved independently of the outcome vectors, as in existing
`Expected` scoring. Labels or other metadata unrelated to input content are not used to
compute the input hash.

## Executable synthetic example

```bash
sbt "demo/runMain triage4s.demo.HumanAnnotationExample"
```

This explicitly prints a synthetic JSON array after round-trip decoding it using the real
`Expected` decoder. Only the array (not surrounding sbt output) is JSON. The example is
not a benchmark, and it must not be treated as a real annotation for issue numbers 1 and 2.

For an actual local export, use the returned JSON, not stdout from sbt, and place it in
`fixtures/evaluation/expected-local.json` (ignored by Git). The existing evaluation
command can score that file against the matching replay:

```bash
sbt "demo/runMain triage4s.demo.Evaluation fixtures/evaluation/expected-local.json heldout"
```

**Privacy:** the exported data includes reviewer names or aliases, issue IDs, hashes, and
human decisions. These may be sensitive even though source text is omitted. Keep exports
local and private and do not send them to a provider or GitHub. The API has no connection
to model calls, logging, or tracing. Human annotation UI and enforcement of a blind review
workflow by the dashboard are intentionally deferred.
