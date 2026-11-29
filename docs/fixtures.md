# Dashboard fixture formats

The dashboard stores UTF-8 JSON in `fixtures/issues/latest.json` and
`fixtures/replay/latest.json`. Both formats currently use schema version 1.

## Issue snapshot

| Field | Meaning |
| --- | --- |
| `schemaVersion` | Integer format version, currently `1`. |
| `repository` | Fixed source repository, `pavanvamsi3/copilot-lens`. |
| `issues` | Array of up to 90 issues. It may be empty. |

Each issue has these fields.

| Field | Meaning |
| --- | --- |
| `input` | Triage input with `id` (issue number as a decimal string), `title`, and `body`. A missing GitHub body is saved as an empty string. |
| `url` | Canonical GitHub issue URL for the fixed repository and input ID. |
| `state` | GitHub issue state, either `open` or `closed`. |
| `labels` | Array of existing GitHub label names. Labels are source metadata. |
| `retrievedAt` | Instant when the issue was retrieved, written as a timestamp string. |
| `hash` | Lowercase hexadecimal SHA-256 of the UTF-8 bytes of compact uPickle serialization of `input`, with keys in the order `id`, `title`, `body`. |

This example uses invented issue text and a synthetic ID. The source URL follows
the fixed repository rule.

```json
{
  "schemaVersion": 1,
  "repository": "pavanvamsi3/copilot-lens",
  "issues": [
    {
      "input": {"id": "2147483647", "title": "Export fails", "body": "The sample CSV export stops."},
      "url": "https://github.com/pavanvamsi3/copilot-lens/issues/2147483647",
      "state": "open",
      "labels": [],
      "retrievedAt": "2026-01-01T12:00:00Z",
      "hash": "2c1b30525cceb521bac5461ba289cd999af6f34f9a2b40c9c5ba4bac1279e109"
    }
  ]
}
```

## Replay

| Field | Meaning |
| --- | --- |
| `schemaVersion` | Integer format version, currently `1`. |
| `capturedAt` | Instant when the replay was captured, written as a timestamp string. |
| `taxonomy` | Full taxonomy used for the run. It contains a `version` and the `types` and `components` arrays. Each category has an `id` and a `description`. |
| `promptVersion` | Prompt identifier, currently `triage-v1`. |
| `items` | Array of 1 to 10 recorded issues. |

Each recorded issue has an `issue` in the format above and a `response` with
the following fields.

| Field | Meaning |
| --- | --- |
| `result` | Classification with optional category IDs `issueType` and `component`, a `rationale`, an `evidence` array, a `needsReview` boolean, and a `reviewReasons` array of strings. Each evidence entry has a classification `target`, a source `field`, and an exact `quote`. |
| `model` | Identity of the model that produced the result. |
| `usage` | Optional token counts with integer `prompt`, `completion`, and `total` fields. |

uPickle writes `Option` values as arrays. An empty array represents `None`,
and a one-element array represents `Some(value)`. This example can be read
with a configured taxonomy identical to the synthetic taxonomy below.

```json
{
  "schemaVersion": 1,
  "capturedAt": "2026-01-01T12:01:00Z",
  "taxonomy": {
    "version": "example-v1",
    "types": [{"id": "bug", "description": "Existing behavior fails."}],
    "components": [{"id": "export", "description": "File exports."}]
  },
  "promptVersion": "triage-v1",
  "items": [
    {
      "issue": {
        "input": {"id": "2147483647", "title": "Export fails", "body": "The sample CSV export stops."},
        "url": "https://github.com/pavanvamsi3/copilot-lens/issues/2147483647",
        "state": "open",
        "labels": [],
        "retrievedAt": "2026-01-01T12:00:00Z",
        "hash": "2c1b30525cceb521bac5461ba289cd999af6f34f9a2b40c9c5ba4bac1279e109"
      },
      "response": {
        "result": {
          "issueType": ["bug"],
          "component": ["export"],
          "rationale": "The report describes a failing export.",
          "evidence": [
            {"target": "issueType", "field": "title", "quote": "Export fails"},
            {"target": "component", "field": "body", "quote": "CSV export"}
          ],
          "needsReview": false,
          "reviewReasons": []
        },
        "model": "example-model",
        "usage": []
      }
    }
  ]
}
```

## What can make a load fail

- **File and encoding.** The loader requires an existing regular file and
  real directories for the storage root, `fixtures`, and its kind-specific
  subdirectory. Symbolic links at those paths are refused. The loader sets the
  two fixture directories to POSIX mode `0700` and the file to `0600`.
  Failure to set those permissions or read the file fails the load. The 8 MiB
  limit is checked before and during reading. Invalid UTF-8, invalid JSON,
  or an incompatible JSON schema also fails the load. A missing file produces
  an error with no automatic live fallback.
- **Issue data.** Both formats require unique IDs that are positive 32-bit
  GitHub issue numbers without leading zeroes, exact URLs for those IDs in the
  fixed repository, valid states, and parseable instant strings of at most
  64 characters. Titles must be nonblank and the combined title and body
  length cannot exceed 20,000 characters as measured by Scala string length.
  Each issue can have up to 100 distinct, nonblank labels, each up to 100
  characters. The loader recomputes the input hash. Snapshots also require
  the fixed repository name and supported schema version.
- **Replay metadata.** The replay must have the supported schema and prompt
  versions, a valid capture instant, and 1 to 10 results. Its full taxonomy
  must equal the configured taxonomy. The taxonomy needs a nonblank version and
  1 to 30 categories per group, with unique IDs within each group. IDs match
  `[a-z][a-z0-9-]{0,49}` and descriptions are nonblank and at most 500
  characters. Model identities must be nonblank, at most 200 characters, and
  free of control characters. Present token counts must be nonnegative, and
  prompt plus completion must equal total.
- **Replay classifications and evidence.** Category IDs must exist in the
  matching taxonomy group. The rationale must be nonblank and at most 2,000
  characters. Review reasons are limited to 10 nonblank strings of at most
  500 characters each. Their presence must agree with `needsReview`, and any
  missing classification requires review. Up to 10 evidence entries may
  quote the original `title` or `body` verbatim. Each quote must be nonblank,
  at most 2,000 characters, and target a present `issueType` or `component`.
  Every proposed classification needs at least one evidence entry.
