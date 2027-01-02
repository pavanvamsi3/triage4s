# Proposed offline issue-source milestone

Related to #103, not a complete GitLab or Jira integration. RunService already accepts a function
from a normalized state and page budget to either an error or normalized Issue records; use that
function shape directly, instead of introducing another source hierarchy or changing Main's wiring.
GitHub code, config, browser, classifier API, stored formats, live notices, and replay remain unchanged.

The internal IssueSource helpers implement **offline** GitLab and Jira normalization plus bounded
pagination. Their injected response functions have no credentials, URL creation for HTTP calls, or
default transport. The dashboard cannot select these sources. The synthetic fixtures are authored
examples, not recordings from a real project, and are only exercised by tests. No API calls are made.

- A GitLab fixture callback receives the GitLab state and sequential page number for a specified
  canonical gitlab.com project path. Non-private project identity is an assumption of the caller,
  not verified by the parser. An explicit boolean confidential=false is required; absent, null, malformed or confidential data is refused. Project-local IID and path
  scope the ID, and the expected canonical issue URL is enforced. Missing continuation metadata
  ends a short page only; a full page without metadata is refused.
- A Jira fixture callback receives the normalized state and an optional opaque JQL search pagination
  token. IDs use the immutable numeric issue ID scoped to an explicitly validated lower-case
  atlassian.net tenant, not a mutable issue key. The current key constructs the display URL.
  The JQL query construction, permission checks, and tenant authorization belong to a later live
  adapter. Jira descriptions support only a small plain paragraph/text/hardBreak subset of ADF;
  unsupported nodes are rejected rather than silently discarding them. Text formatting is not data.
- Each load validates selections first (open/closed and 1–3 pages, at most 30 entries per page),
  preserves source encounter order and normalized title/body without trimming or truncation, keeps
  labels separate, hashes ID and content, and rejects duplicate IDs, contradictory states, invalid
  continuation tokens, repeated cursors, invalid Unicode, duplicate decoded JSON object keys, oversized responses and response headers, and invalid field
  types. A short successful page with no continuation may end the batch before the budget is used.
  It does not auto-retry or return a partial batch after a failure. Errors do not include raw
  response bodies, headers or transport exception text. Interruption is restored. Response limits
  here apply to already-received bytes; the future transport must enforce streaming bounds and
  actual deadlines before bytes are allocated. No promise of asynchronous cancellation or retry.
- Missing/null descriptions or labels are normalized to empty, not strings with coerced values.
  Title, state, source identity, core-required input and labels are checked. Jira status-category
  mapping and provider encounter ordering are proposed, not a persisted format decision.

## Remaining decisions

Coordinate with #118 before extending repository/source identity, settings, snapshot/replay
validation, or URL and permission rules. The prototype deliberately avoids touching the existing
GitHub snapshot/evaluation design and does not loosen its validations. Existing snapshots/replays
continue using GitHub IDs; speculative non-GitHub records do not become replayable or selectable
in the dashboard. No live model request is required for tests.

A future [GitLab public issue list](https://docs.gitlab.com/api/issues/#list-all-project-issues)
adapter must prove the project/data is public and use read-only GET, bounded paging, request
deadlines, validated URLs and a bounded body subscriber; no private/confidential data or write
permission is permitted by this milestone. A future [Jira Cloud JQL search](https://developer.atlassian.com/cloud/jira/platform/rest/v3/api-group-issue-search/)
adapter must bind the tenant, validate JQL, select fixed fields, request only read access and
respect project/issue visibility permissions. Use [Atlassian authentication guidance](https://developer.atlassian.com/cloud/jira/platform/basic-auth-for-rest-apis/)
when selecting a least-privilege read credential; do not collect real credentials until a maintainer
approves transport, privacy, and source identity design. Do not reveal credentials, raw headers,
or raw remote exceptions. Full ADF semantics and actual recorded public-response compatibility
remain unverified. This is a proposal to validate the normalization boundary, not an assignment.
