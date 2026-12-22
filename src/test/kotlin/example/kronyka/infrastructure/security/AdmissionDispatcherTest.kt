package example.kronyka.infrastructure.security

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AdmissionDispatcherTest {
    private val meters = SimpleMeterRegistry()
    private val settings = AdmissionSettings(connections = 1, queueCapacity = 2, decisionTimeoutMillis = 5000)
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private fun budgets(key: String) = listOf(Budget(key, Quota(1, 1)))

    private fun awaitDepth(expected: Int) {
        val gauge = meters.get("kronyka.admission.queue.depth").gauge()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (gauge.value().toInt() != expected && System.nanoTime() < deadline) Thread.sleep(1)
        gauge.value().toInt() shouldBe expected
    }

    @Test
    fun `queue is bounded and ordered replies stay with their caller`() {
        val calls = AtomicInteger()
        AdmissionDispatcher(settings, meters) { batch ->
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(6, TimeUnit.SECONDS))
            }
            batch.map { if (it.budgets.single().key == "a") Admission.Allowed else Admission.Limited(2) }
        }.use { dispatcher ->
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val first = pool.submit<Admission> { dispatcher.submit(budgets("a")) }
                try {
                    entered.await(2, TimeUnit.SECONDS) shouldBe true
                    val second = pool.submit<Admission> { dispatcher.submit(budgets("b")) }
                    awaitDepth(1)
                    val third = pool.submit<Admission> { dispatcher.submit(budgets("a")) }
                    awaitDepth(2)
                    dispatcher.submit(budgets("overflow")) shouldBe Admission.Unavailable
                    release.countDown()
                    second.get() shouldBe Admission.Limited(2)
                    third.get() shouldBe Admission.Allowed
                } finally {
                    release.countDown()
                }
                first.get() shouldBe Admission.Allowed
            }
            calls.get() shouldBe 2
            meters.get("kronyka.admission.pipeline.size").summary().max() shouldBe 2.0
            meters.get("kronyka.admission.failure").tag("reason", "queue_full").counter().count() shouldBe 1.0
        }
    }

    @Test
    fun `an expired queued debit is never sent and a stalled debit is not retried`() {
        val calls = AtomicInteger()
        AdmissionDispatcher(settings.copy(decisionTimeoutMillis = 250), meters) { batch ->
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(4, TimeUnit.SECONDS))
            }
            batch.map { Admission.Allowed }
        }.use { dispatcher ->
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val first = pool.submit<Admission> { dispatcher.submit(budgets("a")) }
                try {
                    entered.await(2, TimeUnit.SECONDS) shouldBe true
                    dispatcher.submit(budgets("b")) shouldBe Admission.Unavailable
                    first.get() shouldBe Admission.Unavailable
                } finally {
                    release.countDown()
                }
                awaitDepth(0)
                dispatcher.submit(budgets("c")) shouldBe Admission.Allowed
            }
            calls.get() shouldBe 2
            meters.get("kronyka.admission.pipeline.size").summary().totalAmount() shouldBe 2.0
        }
    }

    @Test
    fun `validation that outlasts the deadline cannot send a late debit`() {
        val observed = java.util.concurrent.CompletableFuture<Boolean>()
        AdmissionDispatcher(settings.copy(decisionTimeoutMillis = 250), meters) { batch ->
            entered.countDown()
            check(release.await(4, TimeUnit.SECONDS))
            observed.complete(batch.single().pending())
            listOf(Admission.Unavailable)
        }.use { dispatcher ->
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val response = pool.submit<Admission> { dispatcher.submit(budgets("a")) }
                try {
                    entered.await(2, TimeUnit.SECONDS) shouldBe true
                    response.get(2, TimeUnit.SECONDS) shouldBe Admission.Unavailable
                } finally {
                    release.countDown()
                }
                observed.get(2, TimeUnit.SECONDS) shouldBe false
            }
        }
    }

    @Test
    fun `a failed pipeline is not replayed and the worker accepts fresh requests`() {
        val calls = AtomicInteger()
        val dispatcher = AdmissionDispatcher(settings, meters) {
            if (calls.incrementAndGet() == 1) throw IllegalStateException("ambiguous reply")
            listOf(Admission.Allowed)
        }
        dispatcher.use {
            it.submit(budgets("a")) shouldBe Admission.Unavailable
            it.submit(budgets("b")) shouldBe Admission.Allowed
        }
        dispatcher.submit(budgets("c")) shouldBe Admission.Unavailable
        calls.get() shouldBe 2
    }

    @Test
    fun `connection failures and socket timeouts are measured once per failed batch`() {
        val errors = listOf(java.net.SocketTimeoutException(), java.net.ConnectException())
        val index = AtomicInteger()
        AdmissionDispatcher(settings, meters) {
            throw IllegalStateException("Redis transport failure", errors[index.getAndIncrement()])
        }.use { dispatcher ->
            for (reason in listOf("socket_timeout", "connect")) {
                dispatcher.submit(budgets("a")) shouldBe Admission.Unavailable
                meters.get("kronyka.admission.pipeline.failure").tag("reason", reason).counter().count() shouldBe 1.0
            }
        }
    }

    @Test
    fun `invalid pipeline settings fail fast`() {
        shouldThrow<IllegalArgumentException> { settings.copy(connections = 0) }
        shouldThrow<IllegalArgumentException> { settings.copy(batchSize = 0) }
        shouldThrow<IllegalArgumentException> { settings.copy(queueCapacity = 0) }
        shouldThrow<IllegalArgumentException> { settings.copy(decisionTimeoutMillis = 0) }
    }
}
