package example.kronyka.infrastructure.security

import example.kronyka.application.AuthCapacityExhausted
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BCryptBulkheadTest {
    private val registry = SimpleMeterRegistry()

    @Test
    fun `encode and matches share capacity after failure interruption and timeout`() {
        val entered = CountDownLatch(2)
        val finishEncoding = CountDownLatch(1)
        val finishMatching = CountDownLatch(1)
        val calls = AtomicInteger()
        val delegate = object : PasswordEncoder {
            override fun encode(rawPassword: CharSequence?): String {
                calls.incrementAndGet()
                when (rawPassword) {
                    "error" -> error("encoder failed")
                    "hold" -> {
                        entered.countDown()
                        check(finishEncoding.await(5, TimeUnit.SECONDS))
                    }
                }
                return "hash"
            }

            override fun matches(rawPassword: CharSequence?, encodedPassword: String?): Boolean {
                entered.countDown()
                check(finishMatching.await(5, TimeUnit.SECONDS))
                return true
            }
        }
        val bulkhead = BCryptBulkhead(delegate, BCryptBulkheadSettings(waitTimeout = Duration.ofMillis(100)), registry)
        shouldThrow<IllegalStateException> { bulkhead.encode("error") }
        Executors.newVirtualThreadPerTaskExecutor().use { workers ->
            val encode = workers.submit<String?> { bulkhead.encode("hold") }
            val match = workers.submit<Boolean> { bulkhead.matches("hold", "hash") }
            try {
                entered.await(2, TimeUnit.SECONDS) shouldBe true
                val interrupted = workers.submit<Boolean> {
                    Thread.currentThread().interrupt()
                    shouldThrow<AuthCapacityExhausted> { bulkhead.encode("interrupt") }
                    Thread.currentThread().isInterrupted
                }
                interrupted.get(2, TimeUnit.SECONDS) shouldBe true
                shouldThrow<AuthCapacityExhausted> { bulkhead.encode("timeout") }
                calls.get() shouldBe 2
                for (op in listOf("encode", "matches")) {
                    registry.get("kronyka.auth.bcrypt.active").tag("operation", op).gauge().value() shouldBe 1.0
                }
                finishEncoding.countDown()
                encode.get(2, TimeUnit.SECONDS) shouldBe "hash"
                bulkhead.encode("recovered") shouldBe "hash"
            } finally {
                finishEncoding.countDown()
                finishMatching.countDown()
            }
            match.get(2, TimeUnit.SECONDS) shouldBe true
        }
        for (reason in listOf("timeout", "interrupted")) {
            registry.get("kronyka.auth.bcrypt.rejected").tags("operation", "encode", "reason", reason)
                .counter().count() shouldBe 1.0
        }
        registry.get("kronyka.auth.bcrypt.execution").tag("operation", "encode").timer().count() shouldBe 3L
        registry.get("kronyka.auth.bcrypt.wait").tag("operation", "encode").timer().count() shouldBe 5L
    }

    @Test
    fun `interrupting a queued caller leaves the current permit owned until work finishes`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delegate = object : PasswordEncoder {
            override fun encode(rawPassword: CharSequence?): String {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return "hash"
            }
            override fun matches(rawPassword: CharSequence?, encodedPassword: String?) = true
        }
        val bulkhead = BCryptBulkhead(delegate, BCryptBulkheadSettings(maxConcurrent = 1,
            waitTimeout = Duration.ofSeconds(20)), registry)
        Executors.newVirtualThreadPerTaskExecutor().use { workers ->
            val holder = workers.submit<String?> { bulkhead.encode("hold") }
            val thread = java.util.concurrent.CompletableFuture<Thread>()
            try {
                entered.await(2, TimeUnit.SECONDS) shouldBe true
                val waiter = workers.submit<Boolean> {
                    thread.complete(Thread.currentThread())
                    shouldThrow<AuthCapacityExhausted> { bulkhead.matches("test", "hash") }
                    Thread.currentThread().isInterrupted
                }
                val waiting = thread.get(2, TimeUnit.SECONDS)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (waiting.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) Thread.yield()
                waiting.state shouldBe Thread.State.TIMED_WAITING
                waiting.interrupt()
                waiter.get(2, TimeUnit.SECONDS) shouldBe true
                registry.get("kronyka.auth.bcrypt.active").tag("operation", "encode").gauge().value() shouldBe 1.0
                registry.get("kronyka.auth.bcrypt.execution").tag("operation", "matches").timer().count() shouldBe 0L
            } finally {
                release.countDown()
            }
            holder.get(2, TimeUnit.SECONDS) shouldBe "hash"
            bulkhead.matches("test", "hash") shouldBe true
        }
    }

    @Test
    fun `existing hashes and new registrations retain bcrypt compatibility`() {
        val original = BCryptPasswordEncoder()
        val wrapped = BCryptBulkhead(original, BCryptBulkheadSettings(), registry)
        val old = original.encode("correct")
        wrapped.matches("correct", old) shouldBe true
        wrapped.matches("incorrect", old) shouldBe false
        original.matches("correct", wrapped.encode("correct")) shouldBe true
    }

    @Test
    fun `invalid capacity and negative wait cannot be configured`() {
        shouldThrow<IllegalArgumentException> { BCryptBulkheadSettings(maxConcurrent = 0) }
        shouldThrow<IllegalArgumentException> { BCryptBulkheadSettings(waitTimeout = Duration.ofMillis(-1)) }
    }
}
