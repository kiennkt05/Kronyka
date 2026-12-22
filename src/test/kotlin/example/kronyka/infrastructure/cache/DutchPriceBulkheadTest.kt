package example.kronyka.infrastructure.cache

import example.kronyka.application.PriceReadBusy
import example.kronyka.domain.service.DutchPriceCalculator
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant
import kotlin.uuid.Uuid

class DutchPriceBulkheadTest {
    private val start = Instant.parse("2026-12-01T00:00:00Z")
    private val terms = DutchTerms(100_000, 50_000, 10_000, 60, start)
    private val metrics = SimpleMeterRegistry()
    private val keys = List(4) { Uuid.random() }
    private val gate = CountDownLatch(1)
    private val entered = CountDownLatch(1)
    private val calls = AtomicInteger()
    private val otherGate = CountDownLatch(1)
    private val cold = object : TermsStore {
        override fun read(id: Uuid) = if (id == keys[3]) terms else null
        override fun write(id: Uuid, terms: DutchTerms) {}
    }

    private fun reader(
        maxLoads: Int = 1,
        maxFlights: Int = 4,
        dbWait: Long = 5000,
        flightWait: Long = 5000,
        queueSize: Int = 1,
        blockSecond: Boolean = false
    ) = DutchPriceCache(cold, { id ->
        calls.incrementAndGet()
        if (id == keys[0]) {
            entered.countDown()
            check(gate.await(12, TimeUnit.SECONDS))
        }
        if (blockSecond && id == keys[1]) check(otherGate.await(12, TimeUnit.SECONDS))
        terms
    }, DutchPriceCalculator(), metrics, maxLoads, 1, flightWait, maxFlights, queueSize, dbWait) { start }

    private fun event(name: String) =
        metrics.find("kronyka.dutch.price.cache").tag("event", name).counter()?.count()?.toInt() ?: 0

    private fun gauge(name: String) = metrics.get("kronyka.dutch.price.$name").gauge().value().toInt()

    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(1)
        condition() shouldBe true
    }

    private fun whileLoading(reader: DutchPriceCache, test: (ExecutorService) -> Unit) {
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val leader = pool.submit<Long> { reader.price(keys[0]) }
            try {
                entered.await(4, TimeUnit.SECONDS) shouldBe true
                test(pool)
            } finally {
                gate.countDown()
                otherGate.countDown()
            }
            leader.get(4, TimeUnit.SECONDS) shouldBe terms.startPrice
        }
        listOf("db.active", "db.waiting", "flights").forEach { gauge(it) shouldBe 0 }
        val causes = listOf("db_queue_full", "db_wait_timeout", "flight_limit", "waiter_limit", "interrupted", "batch_timeout")
        causes.sumOf(::event) shouldBe event("rejected")
    }

    @Test
    fun `a queued miss gets the released slot and a full queue still permits hits`() {
        val reader = reader()
        whileLoading(reader) { pool ->
            val next = pool.submit<Long> { reader.price(keys[1]) }
            until { gauge("db.waiting") == 1 }
            gauge("db.active") shouldBe 1
            calls.get() shouldBe 1
            shouldThrow<PriceReadBusy> { reader.price(keys[2]) }
            event("db_queue_full") shouldBe 1
            reader.price(keys[3]) shouldBe terms.startPrice
            gate.countDown()
            next.get(4, TimeUnit.SECONDS) shouldBe terms.startPrice
        }
        calls.get() shouldBe 2
    }

    @Test
    fun `an existing flight admits followers at capacity and counts each refused read`() {
        val reader = reader(maxFlights = 1)
        whileLoading(reader) { pool ->
            val follower = pool.submit<Long> { reader.price(keys[0]) }
            until { event("coalesced") == 1 }
            shouldThrow<PriceReadBusy> { reader.price(keys[0]) }
            shouldThrow<PriceReadBusy> { reader.price(keys[1]) }
            event("waiter_limit") shouldBe 1
            event("flight_limit") shouldBe 1
            gate.countDown()
            follower.get(4, TimeUnit.SECONDS) shouldBe terms.startPrice
        }
        calls.get() shouldBe 1
    }

    @Test
    fun `timed out followers respect the same DB limit and release queue capacity`() {
        val reader = reader(dbWait = 30, flightWait = 30)
        whileLoading(reader) {
            repeat(2) { shouldThrow<PriceReadBusy> { reader.price(keys[0]) } }
            event("wait_timeout") shouldBe 2
            event("db_wait_timeout") shouldBe 2
            event("wait_fallback") shouldBe 0
            calls.get() shouldBe 1
        }
        reader.price(keys[1]) shouldBe terms.startPrice
    }

    @Test
    fun `a timed out follower may use a spare slot without a rejection`() {
        val reader = reader(maxLoads = 2, flightWait = 30)
        whileLoading(reader) { pool ->
            val follower = pool.submit<Long> { reader.price(keys[0]) }
            until { event("wait_fallback") == 1 }
            gate.countDown()
            follower.get(4, TimeUnit.SECONDS) shouldBe terms.startPrice
        }
        event("wait_timeout") shouldBe 1
        calls.get() shouldBe 2
        event("rejected") shouldBe 0
    }

    @Test
    fun `a queued fallback observes a completed flight before querying again`() {
        val reader = reader(flightWait = 30, queueSize = 2, blockSecond = true)
        whileLoading(reader) { pool ->
            val queued = pool.submit<Long> { reader.price(keys[1]) }
            until { gauge("db.waiting") == 1 }
            val follower = pool.submit<Long> { reader.price(keys[0]) }
            until { gauge("db.waiting") == 2 }
            gate.countDown()
            until { gauge("flights") == 1 }
            otherGate.countDown()
            queued.get(4, TimeUnit.SECONDS) shouldBe terms.startPrice
            follower.get(4, TimeUnit.SECONDS) shouldBe terms.startPrice
        }
        event("wait_timeout") shouldBe 1
        event("wait_fallback") shouldBe 0
        calls.get() shouldBe 2
    }

    @Test
    fun `an interrupted DB waiter wakes followers without leaking a slot or swallowing the interrupt`() {
        val reader = reader()
        whileLoading(reader) { pool ->
            val thread = CompletableFuture<Thread>()
            val queued = pool.submit<Boolean> {
                thread.complete(Thread.currentThread())
                shouldThrow<PriceReadBusy> { reader.price(keys[1]) }
                Thread.currentThread().isInterrupted
            }
            until { gauge("db.waiting") == 1 }
            val follower = pool.submit<Long> { reader.price(keys[1]) }
            until { event("coalesced") == 1 }
            thread.get().interrupt()
            queued.get(4, TimeUnit.SECONDS) shouldBe true
            val failure = shouldThrow<ExecutionException> { follower.get(4, TimeUnit.SECONDS) }
            (failure.cause is PriceReadBusy) shouldBe true
            event("interrupted") shouldBe 2
            gauge("db.waiting") shouldBe 0
        }
        reader.price(keys[1]) shouldBe terms.startPrice
    }

    @Test
    fun `an interrupted follower leaves room for another follower on the same flight`() {
        val reader = reader()
        whileLoading(reader) { pool ->
            val thread = CompletableFuture<Thread>()
            val first = pool.submit<Boolean> {
                thread.complete(Thread.currentThread())
                shouldThrow<PriceReadBusy> { reader.price(keys[0]) }
                Thread.currentThread().isInterrupted
            }
            until { event("coalesced") == 1 }
            thread.get().interrupt()
            first.get(4, TimeUnit.SECONDS) shouldBe true
            event("interrupted") shouldBe 1
            val next = pool.submit<Long> { reader.price(keys[0]) }
            until { event("coalesced") == 2 }
            gate.countDown()
            next.get(4, TimeUnit.SECONDS) shouldBe terms.startPrice
        }
        calls.get() shouldBe 1
    }

    @Test
    fun `a DB error reaches every follower and releases the only slot for a retry`() {
        val failure = IllegalStateException("origin failed")
        val reader = DutchPriceCache(cold, {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(gate.await(10, TimeUnit.SECONDS))
                throw failure
            }
            terms
        }, DutchPriceCalculator(), metrics, 1, 2, 5000) { start }
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val leader = pool.submit<Long> { reader.price(keys[0]) }
            val followers = try {
                entered.await(4, TimeUnit.SECONDS) shouldBe true
                List(2) { pool.submit<Long> { reader.price(keys[0]) } }.also {
                    until { event("coalesced") == 2 }
                }
            } finally {
                gate.countDown()
            }
            (followers + leader).forEach { request ->
                shouldThrow<ExecutionException> { request.get(4, TimeUnit.SECONDS) }.cause shouldBe failure
            }
        }
        event("rejected") shouldBe 0
        gauge("flights") shouldBe 0
        gauge("db.active") shouldBe 0
        reader.price(keys[0]) shouldBe terms.startPrice
        calls.get() shouldBe 2
    }

    @Test
    fun `a batch timeout removes its key before the query and allows retry`() {
        val reader = DutchPriceCache(cold, { error("Unexpected fallback") }, DutchPriceCalculator(),
            metrics, 1, 1, 5000, batchWaitMillis = 30, query = DutchTermsQuery { takeIds ->
                entered.countDown()
                check(gate.await(10, TimeUnit.SECONDS))
                takeIds().associateWith { terms }
            }) { start }
        whileLoading(reader) {
            shouldThrow<PriceReadBusy> { reader.price(keys[1]) }
            event("batch_timeout") shouldBe 1
        }
        event("db_load") shouldBe 1
        reader.price(keys[1]) shouldBe terms.startPrice
        event("db_query") shouldBe 2
        metrics.get("kronyka.dutch.price.batch.size").summary().totalAmount() shouldBe 2.0
        metrics.get("kronyka.dutch.price.wait").tag("stage", "batch").timer().count() shouldBe 1L
    }

    @Test
    fun `connection failure wakes the whole batch and the next query starts cleanly`() {
        val failure = IllegalStateException("connection failed")
        val reader = DutchPriceCache(cold, { error("Unexpected fallback") }, DutchPriceCalculator(),
            metrics, 1, 1, 5000, batchWaitMillis = 5000, query = DutchTermsQuery { takeIds ->
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    check(gate.await(10, TimeUnit.SECONDS))
                    throw failure
                }
                takeIds().associateWith { terms }
            }) { start }
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val first = pool.submit<Long> { reader.price(keys[0]) }
            val second = try {
                entered.await(4, TimeUnit.SECONDS) shouldBe true
                pool.submit<Long> { reader.price(keys[1]) }.also { until { event("batch_join") == 1 } }
            } finally {
                gate.countDown()
            }
            listOf(first, second).forEach {
                shouldThrow<ExecutionException> { it.get(4, TimeUnit.SECONDS) }.cause shouldBe failure
            }
        }
        gauge("db.active") shouldBe 0
        gauge("flights") shouldBe 0
        reader.price(keys[1]) shouldBe terms.startPrice
        event("db_load") shouldBe 1
    }

    @Test
    fun `invalid limits fail configuration and zero queue capacity allows immediate admission only`() {
        shouldThrow<IllegalArgumentException> { DutchCacheSettings(batchWaitMillis = 0) }
        shouldThrow<IllegalArgumentException> { DutchCacheSettings(dbWaitMillis = 0) }
        shouldThrow<IllegalArgumentException> { DutchCacheSettings(maxFlights = 0) }
        shouldThrow<IllegalArgumentException> { DutchCacheSettings(dbQueueCapacity = -1) }
        val reader = reader(queueSize = 0)
        whileLoading(reader) {
            shouldThrow<PriceReadBusy> { reader.price(keys[1]) }
            event("db_queue_full") shouldBe 1
        }
    }

    @Test
    fun `Redis recheck leaves both DB slots available`() = blockedRedis(false)

    @Test
    fun `Redis write leaves both DB slots available`() = blockedRedis(true)

    private fun blockedRedis(write: Boolean) {
        val paused = CountDownLatch(2)
        val release = CountDownLatch(1)
        val reads = ConcurrentHashMap<Uuid, Int>()
        fun pause(id: Uuid) {
            if (id == keys[2]) return
            paused.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val store = object : TermsStore {
            override fun read(id: Uuid): DutchTerms? {
                if (reads.merge(id, 1, Int::plus) == 2 && !write) pause(id)
                return null
            }

            override fun write(id: Uuid, terms: DutchTerms) {
                if (write) pause(id)
            }
        }
        val calls = AtomicInteger()
        val reader = DutchPriceCache(store, { calls.incrementAndGet(); terms },
            DutchPriceCalculator(), metrics, 2, 32, 200) { start }
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val leaders = keys.take(2).map { key -> executor.submit<Long> { reader.price(key) } }
            try {
                paused.await(5, TimeUnit.SECONDS) shouldBe true
                calls.get() shouldBe if (write) 2 else 0
                reader.price(keys[2]) shouldBe 100_000L
            } finally {
                release.countDown()
            }
            leaders.forEach { it.get(5, TimeUnit.SECONDS) shouldBe 100_000L }
            calls.get() shouldBe 3
        }
    }
}
