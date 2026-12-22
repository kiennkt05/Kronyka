package example.kronyka.infrastructure.cache

import example.kronyka.application.PriceReadBusy
import example.kronyka.domain.model.AuctionNotFoundException
import example.kronyka.domain.service.DutchPriceCalculator
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class DutchPriceCacheTest {
    private val start = Instant.parse("2026-12-01T00:00:00.123456789Z")
    private val terms = DutchTerms(100_000, 50_000, 10_000, 60, start)
    private val id = Uuid.random()
    private val registry = SimpleMeterRegistry()
    private val store = object : TermsStore {
        val entries = ConcurrentHashMap<Uuid, DutchTerms>()
        override fun read(id: Uuid) = entries[id]
        override fun write(id: Uuid, terms: DutchTerms) { entries[id] = terms }
    }

    @Test
    fun `each GET computes its own price even on a warm hit`() {
        var time = start - 1.seconds
        val loads = AtomicInteger()
        val reader = DutchPriceCache(store, { loads.incrementAndGet(); terms }, DutchPriceCalculator(),
            registry, 2, 8, 200) { time }
        reader.price(id) shouldBe 100_000L
        time = start + 59.seconds
        reader.price(id) shouldBe 100_000L
        time = start + 60.seconds
        reader.price(id) shouldBe 90_000L
        time = start + 600.seconds
        reader.price(id) shouldBe 50_000L
        loads.get() shouldBe 1
    }

    @Test
    fun `missing rows do not occupy slots or create negative entries`() {
        var present = false
        val reader = DutchPriceCache(store, { if (present) terms else throw AuctionNotFoundException() },
            DutchPriceCalculator(), registry, 1, 8, 200) { start }
        shouldThrow<AuctionNotFoundException> { reader.price(id) }
        present = true
        reader.price(id) shouldBe 100_000L
    }

    @Test
    fun `a hot key shares one load and spare database capacity is bounded`() = verifyBoundedLoads(store)

    @Test
    fun `an outage still coalesces hot reads and protects the database`() {
        val unavailable = object : TermsStore {
            override fun read(id: Uuid): DutchTerms = throw CacheReadUnavailable(java.net.ConnectException())
            override fun write(id: Uuid, terms: DutchTerms) = error("Do not retry an unavailable cache")
        }
        verifyBoundedLoads(unavailable)
        registry.get("kronyka.dutch.price.cache").tag("event", "fallback_db_load").counter().count() shouldBe 1.0
    }

    private fun verifyBoundedLoads(store: TermsStore) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val joined = CountDownLatch(1)
        registry.config().onMeterAdded { if (it.id.getTag("event") == "coalesced") joined.countDown() }
        val reader = DutchPriceCache(store, {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            terms
        }, DutchPriceCalculator(), registry, 1, 1, 2000) { start }
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val first = executor.submit<Long> { reader.price(id) }
            try {
                started.await(2, TimeUnit.SECONDS) shouldBe true
                val follower = executor.submit<Long> { reader.price(id) }
                joined.await(2, TimeUnit.SECONDS) shouldBe true
                shouldThrow<PriceReadBusy> { reader.price(id) }
                shouldThrow<PriceReadBusy> { reader.price(Uuid.random()) }
                release.countDown()
                first.get(2, TimeUnit.SECONDS) shouldBe follower.get(2, TimeUnit.SECONDS)
                registry.get("kronyka.dutch.price.cache").tag("event", "db_load").counter().count() shouldBe 1.0
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `a delayed miss rechecks the entry populated by a previous reader`() {
        val reads = AtomicInteger()
        val delayed = object : TermsStore {
            override fun read(id: Uuid) = if (reads.getAndIncrement() == 0) null else terms
            override fun write(id: Uuid, terms: DutchTerms) = error("Already populated")
        }
        val reader = DutchPriceCache(delayed, { error("Redundant DB read") }, DutchPriceCalculator(),
            registry, 1, 1, 200) { start }
        reader.price(id) shouldBe terms.startPrice
    }

    @Test
    fun `a timed out Redis read falls back and a failed cache write preserves the result`() {
        java.net.ServerSocket(0, 16, java.net.InetAddress.getLoopbackAddress()).use { silentServer ->
            val settings = DutchCacheSettings(port = silentServer.localPort, timeoutMillis = 50)
            DutchCacheConfig().dutchRedisClient(settings).use { redis ->
                val remote = RedisTermsStore(redis, settings, registry)
                val reader = DutchPriceCache(remote,
                    { terms.copy(startPrice = 0, floorPrice = 0) }, DutchPriceCalculator(), registry, 1, 1, 200) { start }
                reader.price(id) shouldBe 0L
                registry.find("kronyka.dutch.price.cache").tag("event", "write_error").counter() shouldBe null
                // Also cover an ordinary miss followed by a Redis failure during population.
                val failOnWrite = object : TermsStore by remote {
                    override fun read(id: Uuid): DutchTerms? = null
                }
                DutchPriceCache(failOnWrite, { terms }, DutchPriceCalculator(), registry, 1, 1, 200) { start }
                    .price(id) shouldBe terms.startPrice
                for (event in listOf("read_error", "write_error", "fallback_db_load")) {
                    registry.get("kronyka.dutch.price.cache").tag("event", event).counter().count() shouldBe 1.0
                }
            }
        }
    }
}
