package example.kronyka.infrastructure.security

import example.kronyka.application.AuthCapacityExhausted
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.security.crypto.password.PasswordEncoder
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@ConfigurationProperties("kronyka.auth.bcrypt-bulkhead")
data class BCryptBulkheadSettings(
    val enabled: Boolean = false,
    val maxConcurrent: Int = 2,
    val waitTimeout: Duration = Duration.ofMillis(100)
) {
    init {
        require(maxConcurrent >= 1) { "max-concurrent must be positive" }
        require(!waitTimeout.isNegative) { "wait-timeout must be non-negative" }
    }
}

internal class BCryptBulkhead(
    private val delegate: PasswordEncoder,
    settings: BCryptBulkheadSettings,
    registry: MeterRegistry
) : PasswordEncoder by delegate {
    private val permits = Semaphore(settings.maxConcurrent, true)
    private val timeoutNanos = settings.waitTimeout.toNanos()
    private val encoding = OperationMetrics(registry, "encode")
    private val matching = OperationMetrics(registry, "matches")

    override fun encode(rawPassword: CharSequence?): String? =
        admitted(encoding) { delegate.encode(rawPassword) }

    override fun matches(rawPassword: CharSequence?, encodedPassword: String?): Boolean =
        admitted(matching) { delegate.matches(rawPassword, encodedPassword) }

    private fun <T> admitted(metrics: OperationMetrics, work: () -> T): T {
        val arrival = System.nanoTime()
        metrics.waiting.incrementAndGet()
        val acquired = try {
            permits.tryAcquire(timeoutNanos, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            metrics.wait.record(System.nanoTime() - arrival, TimeUnit.NANOSECONDS)
            metrics.interrupted.increment()
            throw AuthCapacityExhausted()
        } finally {
            metrics.waiting.decrementAndGet()
        }
        val start = System.nanoTime()
        if (!acquired) {
            metrics.wait.record(start - arrival, TimeUnit.NANOSECONDS)
            metrics.timeout.increment()
            throw AuthCapacityExhausted()
        }
        metrics.active.incrementAndGet()
        try {
            return work()
        } finally {
            val elapsed = System.nanoTime() - start
            metrics.active.decrementAndGet()
            permits.release()
            metrics.wait.record(start - arrival, TimeUnit.NANOSECONDS)
            metrics.execution.record(elapsed, TimeUnit.NANOSECONDS)
        }
    }

    private class OperationMetrics(registry: MeterRegistry, op: String) {
        val active = AtomicInteger()
        val waiting = AtomicInteger()
        val wait = registry.timer("kronyka.auth.bcrypt.wait", "operation", op)
        val execution = registry.timer("kronyka.auth.bcrypt.execution", "operation", op)
        val timeout = registry.counter("kronyka.auth.bcrypt.rejected", "operation", op, "reason", "timeout")
        val interrupted = registry.counter("kronyka.auth.bcrypt.rejected", "operation", op, "reason", "interrupted")

        init {
            registry.gauge("kronyka.auth.bcrypt.waiting", io.micrometer.core.instrument.Tags.of("operation", op), waiting)
            registry.gauge("kronyka.auth.bcrypt.active", io.micrometer.core.instrument.Tags.of("operation", op), active)
        }
    }
}
