package example.kronyka.infrastructure.scheduler

import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.model.SettlementBacklog
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Instant
import kotlin.time.toJavaDuration

/**
 * Settlement worker metrics (B03, ADR-004). Per application instance; sum across instances.
 *
 * - `kronyka.settlement.backlog`: due, unsettled, not cancelled Vickrey auctions at the start of the last run.
 * - `kronyka.settlement.backlog.oldest.age` (seconds): how long the oldest of them has been due.
 * - `kronyka.settlement.attempts{outcome}`: `settled` (the transition was written), the no-ops
 *   `already_settled`, `already_cancelled`, `not_due`, and `error`.
 * - `kronyka.settlement.retries`: attempts on an auction whose previous attempt on this instance failed.
 * - `kronyka.settlement.lag`: reveal deadline to the settlement write, both read from the database clock
 *   (microsecond precision; the commit follows the write within the same short transaction). It does not
 *   include the scheduler interval wait before the write, which is part of the lag by design.
 */
@Component
class SettlementMetrics(private val registry: MeterRegistry) {
    private val backlog = AtomicLong()
    private val oldestDueMillis = AtomicLong()
    private val lag: Timer = Timer.builder("kronyka.settlement.lag")
        .description("Reveal deadline to the committed settlement write (database clock)")
        .register(registry)
    private val retries: Counter = Counter.builder("kronyka.settlement.retries")
        .description("Settlement attempts on an auction whose previous attempt on this instance failed")
        .register(registry)

    init {
        Gauge.builder("kronyka.settlement.backlog", backlog) { it.get().toDouble() }
            .description("Due, unsettled, not cancelled Vickrey auctions at the start of the last run")
            .register(registry)
        Gauge.builder("kronyka.settlement.backlog.oldest.age", oldestDueMillis) { it.get() / 1000.0 }
            .description("Age of the oldest due, unsettled Vickrey auction at the start of the last run")
            .baseUnit("seconds")
            .register(registry)
    }

    fun backlogObserved(observed: SettlementBacklog, now: Instant) {
        backlog.set(observed.count)
        oldestDueMillis.set(observed.oldestDeadline?.let { (now - it).inWholeMilliseconds } ?: 0L)
    }

    fun attempted(attempt: SettlementAttempt) {
        val outcome = when (attempt) {
            is SettlementAttempt.Settled -> {
                lag.record(attempt.lag.toJavaDuration())
                "settled"
            }
            is SettlementAttempt.AlreadySettled -> "already_settled"
            is SettlementAttempt.AlreadyCancelled -> "already_cancelled"
            is SettlementAttempt.NotDue -> "not_due"
        }
        attempts(outcome).increment()
    }

    fun failed() = attempts("error").increment()

    fun retried() = retries.increment()

    /** Count of attempts with this outcome on this instance (for logs and tests). */
    fun count(outcome: String): Long = attempts(outcome).count().toLong()

    private fun attempts(outcome: String): Counter = Counter.builder("kronyka.settlement.attempts")
        .description("Settlement attempts by outcome")
        .tag("outcome", outcome)
        .register(registry)
}
