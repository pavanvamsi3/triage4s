package triage4s.demo

import triage4s.*
import scala.util.control.NonFatal

/** Operator-supplied USD per million tokens. These are estimates, not billing records. */
final case class TracePricing(input: BigDecimal, output: BigDecimal):
  require(
    TracePricing.valid(input) && TracePricing.valid(output),
    "Trace rates must be bounded and nonnegative."
  )

  private[demo] def estimate(usage: TokenUsage): BigDecimal =
    // Use exact Java decimal arithmetic, not binary floating point or display rounding.
    BigDecimal(
      input.bigDecimal
        .multiply(java.math.BigDecimal.valueOf(usage.prompt.toLong))
        .add(output.bigDecimal.multiply(java.math.BigDecimal.valueOf(usage.completion.toLong)))
        .movePointLeft(6)
    )

object TracePricing:
  private[demo] def valid(rate: BigDecimal): Boolean =
    rate >= 0 && rate <= BigDecimal(1000000) && rate.scale <= 12

final case class TraceConfig(console: Boolean = false, pricing: Option[TracePricing] = None)

object TraceConfig:
  def load(environment: Map[String, String]): Either[String, TraceConfig] =
    def optional(key: String) = environment.get(key).map(_.trim).filter(_.nonEmpty)
    def rate(value: String): Option[BigDecimal] =
      Option
        .when(value.matches("[0-9]{1,7}(\\.[0-9]{1,12})?"))(BigDecimal(value))
        .filter(TracePricing.valid)
    for
      console <- optional("TRACING_MODE") match
        case None | Some("off") => Right(false)
        case Some("console")    => Right(true)
        case _                  => Left("TRACING_MODE must be off or console.")
      pricing <- (optional("TRACING_INPUT_USD_PER_MILLION"), optional("TRACING_OUTPUT_USD_PER_MILLION")) match
        case (None, None)                => Right(None)
        case (Some(input), Some(output)) =>
          (for in <- rate(input); out <- rate(output) yield Some(TracePricing(in, out)))
            .toRight(
              "Tracing rates must be decimal USD amounts, from 0 to 1000000 with up to 12 fractional digits."
            )
        case _ =>
          Left("Set both TRACING_INPUT_USD_PER_MILLION and TRACING_OUTPUT_USD_PER_MILLION, or neither.")
    yield TraceConfig(console, pricing)

/** Only allow-listed constant model identifiers appear in the trace. Arbitrary provider or configuration
  * strings may contain sensitive values, even if they pass a character regex.
  */
private object TraceModel:
  private val publicIds = Vector("gpt-4o-mini", "gpt-4o", "gpt-4.1-mini", "gpt-4.1", "gpt-4.1-nano")

  def label(model: Option[String]): String =
    model.fold("unavailable")(id => publicIds.find(_ == id).getOrElse("other"))

private[demo] final case class TraceSpan(
    runId: String,
    ordinal: Int,
    model: String,
    outcome: String,
    latencyNanos: Option[Long],
    providerAttempts: Option[Long],
    usage: Option[TokenUsage],
    estimatedFinalResponseUSD: Option[BigDecimal]
):
  def json: ujson.Value = ujson.Obj(
    "event" -> "classification",
    "runId" -> runId,
    "ordinal" -> ordinal,
    "model" -> model,
    "outcome" -> outcome,
    "latencyNanos" -> TraceJson.long(latencyNanos),
    "providerAttempts" -> TraceJson.long(providerAttempts),
    "usage" -> usage.fold[ujson.Value](ujson.Null)(u => TraceJson.usage(u.prompt, u.completion, u.total)),
    "estimatedFinalResponseUSD" -> TraceJson.decimal(estimatedFinalResponseUSD)
  )

private object TraceJson:
  // Counts in a batch are bounded by ten Int-valued responses, safely exact in a JSON number.
  def usage(input: Long, output: Long, total: Long): ujson.Value =
    ujson.Obj("prompt" -> input.toDouble, "completion" -> output.toDouble, "total" -> total.toDouble)

  // Decimal strings avoid lossy binary JSON numbers and preserve small costs and large clocks.
  def decimal(value: Option[BigDecimal]): ujson.Value =
    value.fold[ujson.Value](ujson.Null)(v => ujson.Str(v.bigDecimal.stripTrailingZeros.toPlainString))

  def long(value: Option[Long]): ujson.Value =
    value.fold[ujson.Value](ujson.Null)(v => ujson.Str(v.toString))

/** Opt-in, local console tracing. No input, annotation, provider response prose or exception object is
  * retained in a span. Clock and sink failure are observational: they do not change the classification
  * result. A custom sink must return promptly; the application's console sink is synchronous.
  */
final class RunTracing(
    configuredModel: Option[String],
    pricing: Option[TracePricing],
    clock: () => Long = () => System.nanoTime(),
    sink: String => Unit = line => println(line)
):
  private def restoreInterrupt(): Unit = Thread.currentThread().interrupt()

  // Interruptible trace-only operations must not strand the run. The logical worker defers restoring
  // the interrupt flag until terminalization; callers outside it restore the flag immediately.
  private def observe[A](action: => A, interrupted: () => Unit): Option[A] =
    try Some(action)
    catch
      case _: InterruptedException =>
        interrupted()
        None
      case NonFatal(_) => None

  private[demo] def tick(interrupted: () => Unit = () => restoreInterrupt()): Option[Long] =
    observe(clock(), interrupted)

  private[demo] def span(
      id: String,
      ordinal: Int,
      result: Either[TriageError, TriageResponse],
      started: Option[Long],
      before: Long,
      after: Long,
      interrupted: () => Unit = () => restoreInterrupt()
  ): TraceSpan =
    val latency = for
      start <- started
      end <- tick(interrupted)
      elapsed = end - start // nanoTime subtraction permits the usual signed-counter wraparound.
      if elapsed >= 0
    yield elapsed
    val response = result.toOption
    val usage = response
      .flatMap(_.usage)
      .filter(u =>
        u.prompt >= 0 && u.completion >= 0 && u.total >= 0 && u.prompt.toLong + u.completion.toLong == u.total
      )
    val estimated = for
      r <- response
      model <- configuredModel if r.model == model
      u <- usage
      rates <- pricing
    yield rates.estimate(u)
    TraceSpan(
      id,
      ordinal,
      TraceModel.label(response.map(_.model).orElse(configuredModel)),
      response.fold("error")(r => if r.result.needsReview then "needs-review" else "suggested"),
      latency,
      Option.when(before >= 0 && after > before)(after - before),
      usage,
      estimated
    )

  private[demo] def emit(span: TraceSpan, interrupted: () => Unit = () => restoreInterrupt()): Unit =
    publish(span.json, interrupted)

  private[demo] def summary(
      id: String,
      mode: String,
      selected: Int,
      spans: Vector[TraceSpan],
      interrupted: () => Unit = () => restoreInterrupt()
  ): Unit =
    val usages = spans.flatMap(_.usage)
    val costs = spans.flatMap(_.estimatedFinalResponseUSD)
    val attempts = spans.flatMap(_.providerAttempts)
    val totalUsage = Option.when(usages.nonEmpty)(
      TraceJson.usage(
        usages.map(_.prompt.toLong).sum,
        usages.map(_.completion.toLong).sum,
        usages.map(_.total.toLong).sum
      )
    )
    val totalCost = Option.when(costs.nonEmpty)(
      BigDecimal(costs.foldLeft(java.math.BigDecimal.ZERO)((total, cost) => total.add(cost.bigDecimal)))
    )
    // RunService never overlaps logical runs and selects at most ten issues. No shared accumulator can leak
    // usage between runs; a missing value remains explicitly missing rather than an inferred zero.
    publish(
      ujson.Obj(
        "event" -> "run-summary",
        "runId" -> id,
        "mode" -> mode,
        "selected" -> selected,
        "classifications" -> spans.size,
        "suggested" -> spans.count(_.outcome == "suggested"),
        "needsReview" -> spans.count(_.outcome == "needs-review"),
        "errors" -> spans.count(_.outcome == "error"),
        "reportedUsageCount" -> usages.size,
        "missingUsageCount" -> (spans.size - usages.size),
        "knownFinalUsage" -> totalUsage.getOrElse(ujson.Null),
        "estimatedCostCount" -> costs.size,
        "missingEstimatedCostCount" -> (spans.size - costs.size),
        "knownEstimatedFinalResponseUSD" -> TraceJson.decimal(totalCost),
        "observedAttemptCountClassifications" -> attempts.size,
        "observedProviderAttempts" -> (if attempts.isEmpty then ujson.Null
                                       else ujson.Str(attempts.map(BigInt(_)).sum.toString)),
        "multiAttemptClassifications" -> attempts.count(_ > 1)
      ),
      interrupted
    )

  // Never print exception details (a logging sink may itself include confidential context in an error).
  private def publish(value: ujson.Value, interrupted: () => Unit): Unit =
    val _ = observe(sink(value.render()), interrupted)
