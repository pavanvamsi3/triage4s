# Local console tracing (first milestone of #92)

The demo can emit one JSON line per attempted logical classification followed by a run summary. Tracing is
off by default. To enable it, set `TRACING_MODE=console` before starting the dashboard; unset it, use a blank
value, or set `TRACING_MODE=off` to disable tracing. Unsupported modes fail at startup rather than silently
running without tracing. No new service, provider request, networking, persistence or telemetry dependency
is needed. This milestone does not implement Langfuse, OpenTelemetry, dashboard controls or remote export.

Optional rates are **operator-supplied USD per million input and output tokens**. Set both
`TRACING_INPUT_USD_PER_MILLION` and `TRACING_OUTPUT_USD_PER_MILLION` or neither. Use the current official
price for the configured provider/model from your own billing source and verify currency and token units.
No rates are bundled or guessed; the configuration accepts decimals between 0 and 1,000,000 with up to
12 fractional digits. Zero is an explicit rate, not a stand-in for unknown. Environment settings are read
at startup. Example below uses hypothetical test rates only; they are **not** a current real model price.

```sh
export TRACING_MODE=console
export TRACING_INPUT_USD_PER_MILLION=2
export TRACING_OUTPUT_USD_PER_MILLION=8
sbt "demo/run"
```

A returned response with 1,000 input and 250 output tokens, using those hypothetical rates, has the exact
estimated cost of 0.004 USD. Pricing applies only if the returned model name exactly matches the configured
model (not aliases or inferred snapshot names). Otherwise cost is unknown. Rates do not account for cache
discounts, different reasoning-token rates, tiering, minimum charges, taxes, or internal provider retries.
The output is an estimate of known **final responses only**, never an invoice or total amount billed.

## Record format and coverage

Each actual sequential classifier invocation emits a terminal `classification` event with the locally
generated run ID, issue ordinal (not the original issue ID), fixed outcome (`suggested`, `needs-review`,
or `error`), bounded model label, monotonic latency in nanoseconds, observed provider-attempt count and
final-response usage where available. The model label is deliberately mapped to a short allow-list of
public OpenAI model identifiers; arbitrary names, including custom provider names and returned names, are
reported as `other`. If neither configured nor returned model is available, the label is `unavailable`.
A failed clock read or backwards elapsed clock yields a null latency, while a real zero-duration result is 0.

A `run-summary` reports counts of actual invocations, outcomes, final responses with and without valid
usage or a cost estimate, observed wrapper attempts and multi-attempt classifications. Known usage/cost
subtotals include each reported final response exactly once. Missing values remain null; if only some
responses reported usage or had a price estimate, the subtotal is partial, as shown by coverage counts.
If no response has valid usage, the usage subtotal is null rather than an invented zero. All monetary
estimates and durations/attempt counts use decimal strings in the JSON to avoid binary floating-point
precision loss; bounded token counts and classification counts are JSON numbers. Estimated cost is computed
exactly before display.

Usage is accepted only when reported input/output/total counts are nonnegative and input+output equals
total. Negative or inconsistent counts become unknown; no tokens are inferred from text. Errors and
invalid model outputs may have incurred charges, but `TriageResponse` does not expose their usage, so
tracing cannot estimate those charges. An LLM4S retry that eventually succeeds contributes one span with
the final response's usage, plus the observed wrapper attempt count if available, not the final usage
multiplied by the number of attempts. Failed attempts may be charged; hidden vendor SDK retries are not
observable by the existing attempt counter. Thus even complete final-response coverage is not assurance
of complete billing coverage. An attempt delta of zero/nonpositive is treated as unknown (it can be a
lack of instrumentation or a call rejected before reaching the provider). A positive observed count
can understate SDK retries. Elapsed time includes the logical invocation's retries.

Selections rejected before a run is created emit nothing, and a run whose worker cannot start emits a
summary with zero completed classifications (no fabricated spans). The `selected` count distinguishes
this from a fully classified run. Replay emits a separate `mode=replay` summary with zero live
classifications, no spans, and unknown usage/cost subtotals; historical tokens are deliberately not counted
as fresh usage. The unchanged dashboard continues to show the original classifications and errors.
No explicit cancellation API exists; tracing does not add one. Closing the service retains the existing
graceful worker shutdown behavior.

## Data, privacy, and local files

Only fixed fields above are emitted; no original issue identifiers, titles, bodies, labels, input hashes,
reviewer names, prompts, rationales, evidence, raw exceptions (including nested causes), API keys,
credentials, or arbitrary model/configuration strings are serialized into trace events. Ordinary runtime
logs and dashboard content are separate existing functionality; do not treat a full combined process log
as a trace-only file. Numeric usage, model family and timing can themselves be sensitive usage metadata.
Trace output is local standard output; do not redirect or share it without reviewing what the destination
retains. There is no implicit trace file, external export or opt-in mechanism for raw text in this milestone.
A nonfatal clock/sink failure is ignored without logging the exception or changing the classification outcome.
An InterruptedException from a trace-only clock or sink is treated as missing observation; the worker
restores the interrupt flag after terminalizing the logical run (outside the worker, immediately).
The synchronous console sink must remain responsive; no unbounded background buffer or thread is introduced.
