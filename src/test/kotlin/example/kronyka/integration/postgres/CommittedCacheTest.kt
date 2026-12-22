package example.kronyka.integration.postgres

import example.kronyka.application.AuctionReads
import example.kronyka.application.DetailReadBusy
import example.kronyka.application.TerminalAuctionCache
import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangePublisher
import example.kronyka.domain.event.AuctionChangeType
import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.AuctionNotFoundException
import example.kronyka.domain.model.InvalidAuctionStateException
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.service.DutchPriceCalculator
import example.kronyka.domain.service.AuctionUseCases
import example.kronyka.infrastructure.cache.DutchCacheConfig
import example.kronyka.infrastructure.cache.DutchCacheSettings
import example.kronyka.infrastructure.cache.DutchPriceCache
import example.kronyka.infrastructure.cache.DutchTerms
import example.kronyka.infrastructure.cache.DutchTermsQuery
import example.kronyka.infrastructure.cache.ExposedDutchTermsQuery
import example.kronyka.infrastructure.cache.RedisTerminalCache
import example.kronyka.infrastructure.cache.RedisTermsStore
import example.kronyka.infrastructure.cache.TermsStore
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.presentation.dto.toDetailResponse
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import redis.clients.jedis.RedisClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.uuid.Uuid

@PostgresRaceTest
@EnabledIfEnvironmentVariable(named = "C02_REDIS_PORT", matches = "[0-9]+")
@TestPropertySource(properties = [
    "kronyka.cache.dutch-price.enabled=true",
    "kronyka.cache.terminal.enabled=true",
    "kronyka.cache.dutch-price.port=\${C02_REDIS_PORT}",
    "kronyka.cache.dutch-price.namespace=pg-cache-test",
])
class CommittedCacheTest : PostgresRaceTestBase() {
    @Autowired private lateinit var reads: AuctionReads
    @Autowired private lateinit var writes: AuctionUseCases
    @Autowired private lateinit var publisher: AuctionChangePublisher
    @Autowired private lateinit var cache: TerminalAuctionCache
    @Autowired private lateinit var settings: DutchCacheSettings
    @Autowired private lateinit var redis: RedisClient
    @Autowired private lateinit var registry: MeterRegistry
    @Autowired private lateinit var txManager: PlatformTransactionManager

    private fun key(id: Uuid) = "${settings.namespace}:terminal-detail:v1:$id"
    private fun priceKey(id: Uuid) = "${settings.namespace}:dutch-price-params:v1:$id"
    private fun purchaseEvents() =
        registry.counter("kronyka.cache.committed", "change", "DUTCH_PURCHASED").count()

    @Test
    fun `one query isolates missing and non Dutch keys and publishes only valid terms`() {
        val seller = fixtures.user()
        val now = dbNow()
        val dutch = fixtures.dutchAuction(seller, now - 90.minutes)
        val future = fixtures.dutchAuction(seller, now + 1.minutes)
        val other = fixtures.vickreyAuction(seller, now - 2.minutes, now - 1.minutes, 500L)
        val absent = Uuid.random()
        val meters = SimpleMeterRegistry()
        val store = RedisTermsStore(redis, settings, meters)
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val origin = ExposedDutchTermsQuery(TransactionTemplate(txManager).apply { isReadOnly = true })
        val reader = DutchPriceCache(store, { error("Unexpected fallback") }, DutchPriceCalculator(),
            meters, 2, 32, 10000, batchWaitMillis = 10000, query = DutchTermsQuery { ids ->
                loading.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                origin.fetch(ids)
            })
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val first = pool.submit<Long> { reader.price(dutch.id) }
            val rest = try {
                loading.await(5, TimeUnit.SECONDS) shouldBe true
                val calls = listOf(other.id, absent, future.id).map { key -> pool.submit<Long> { reader.price(key) } }
                val joined = meters.counter("kronyka.dutch.price.cache", "event", "batch_join")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (joined.count() < 3 && System.nanoTime() < deadline) Thread.sleep(1)
                joined.count() shouldBe 3.0
                calls
            } finally {
                release.countDown()
            }
            first.get(5, TimeUnit.SECONDS) shouldBe 500_000L
            val wrong = shouldThrow<ExecutionException> { rest[0].get(5, TimeUnit.SECONDS) }
            (wrong.cause is InvalidAuctionStateException) shouldBe true
            val missing = shouldThrow<ExecutionException> { rest[1].get(5, TimeUnit.SECONDS) }
            (missing.cause is AuctionNotFoundException) shouldBe true
            rest[2].get(5, TimeUnit.SECONDS) shouldBe future.startPrice
        }
        meters.counter("kronyka.dutch.price.cache", "event", "db_query").count() shouldBe 1.0
        store.read(dutch.id) shouldBe DutchTerms(dutch)
        store.read(future.id) shouldBe DutchTerms(future)
        store.read(other.id) shouldBe null
        store.read(absent) shouldBe null
    }

    @Test
    fun `a stalled price publication allows a different DB load, purchase and settlement`() {
        val (seller, buyer) = fixtures.users(2)
        val now = dbNow()
        val first = fixtures.dutchAuction(seller, now - 90.minutes)
        val second = fixtures.dutchAuction(seller, now - 90.minutes)
        val expired = fixtures.vickreyAuction(seller, now - 2.minutes, now - 1.minutes, 500L)
        fixtures.revealedBid(expired.id, buyer, 900L, "private-salt")
        val meters = SimpleMeterRegistry()
        val remote = RedisTermsStore(redis, settings, meters)
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delayed = object : TermsStore by remote {
            override fun write(id: Uuid, terms: DutchTerms) {
                if (id == first.id) {
                    publishing.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
                remote.write(id, terms)
            }
        }
        val reader = DutchPriceCache(delayed, { DutchTerms(fixtures.auction(it) as DutchAuction) },
            DutchPriceCalculator(), meters, 1, 32, 10000)
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val leader = pool.submit<Long> { reader.price(first.id) }
            try {
                publishing.await(5, TimeUnit.SECONDS) shouldBe true
                meters.get("kronyka.dutch.price.db.active").gauge().value() shouldBe 0.0
                meters.get("kronyka.dutch.price.flights").gauge().value() shouldBe 1.0
                reader.price(second.id) shouldBe 500_000L
                writes.buyDutchAuction(second.id, buyer)
                writes.settleVickreyAuction(expired.id)
                terminalWrites(second.id).size shouldBe 1
                terminalWrites(expired.id).size shouldBe 1
            } finally {
                release.countDown()
            }
            leader.get(5, TimeUnit.SECONDS) shouldBe 500_000L
        }
        val before = registry.counter("kronyka.dutch.price.cache", "event", "db_load").count()
        reads.price(first.id) shouldBe 500_000L
        reads.price(second.id) shouldBe 500_000L
        registry.counter("kronyka.dutch.price.cache", "event", "db_load").count() shouldBe before
    }

    @Test
    fun `late live snapshot cannot refill after another client buys`() {
        val (seller, buyer) = fixtures.users(2)
        val id = fixtures.dutchAuction(seller).id
        val original = reads.detail(id).auction
        val before = purchaseEvents()
        reads.price(id)
        val terms = redis.get(priceKey(id))
        (terms != null) shouldBe true
        val loaded = CountDownLatch(1)
        val resume = CountDownLatch(1)
        DutchCacheConfig().dutchRedisClient(settings).use { other ->
            val peer = RedisTerminalCache(other, settings, SimpleMeterRegistry(), 1)
            Executors.newSingleThreadExecutor().use { pool ->
                val late = pool.submit<Any> {
                    peer.read(id) {
                        val snapshot = fixtures.auction(id)
                        loaded.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                        snapshot
                    }
                }
                try {
                    loaded.await(5, TimeUnit.SECONDS) shouldBe true
                    writes.buyDutchAuction(id, buyer)
                } finally {
                    resume.countDown()
                }
                late.get(5, TimeUnit.SECONDS) shouldBe original
            }
            purchaseEvents() shouldBe before + 1
            redis.exists(key(id)) shouldBe false
            val sold = fixtures.auction(id)
            sold.status shouldBe AuctionStatus.SOLD
            reads.detail(id).auction shouldBe sold
            peer.read(id) { error("Expected a cross-client hit") } shouldBe sold
            (redis.ttl(key(id)) in 539L..600L) shouldBe true
            // A delayed duplicate can only remove the immutable result.
            repeat(2) { publisher.publish(AuctionChange(id, AuctionChangeType.DUTCH_PURCHASED)) }
            redis.exists(key(id)) shouldBe false
            redis.get(priceKey(id)) shouldBe terms
            reads.detail(id).auction shouldBe sold
            terminalWrites(id).size shouldBe 1
        }
    }

    @Test
    fun `rolled back purchase cannot fill either cache or deliver B06`() {
        val (seller, buyer) = fixtures.users(2)
        val id = fixtures.dutchAuction(seller).id
        val before = purchaseEvents()
        tx.executeWithoutResult {
            writes.buyDutchAuction(id, buyer)
            reads.detail(id).auction.status shouldBe AuctionStatus.SOLD
            reads.price(id)
            redis.exists(priceKey(id)) shouldBe false
            redis.exists(key(id)) shouldBe false
            it.setRollbackOnly()
        }
        purchaseEvents() shouldBe before
        terminalWrites(id).size shouldBe 0
        reads.detail(id).auction.status shouldBe AuctionStatus.ACTIVE
        redis.exists(key(id)) shouldBe false
    }

    @Test
    fun `lost notification cannot hide a committed purchase because no active value was retained`() {
        val (seller, buyer) = fixtures.users(2)
        val id = fixtures.dutchAuction(seller).id
        reads.detail(id).auction.status shouldBe AuctionStatus.ACTIVE
        val before = purchaseEvents()
        // Simulate a process crash before B06 publication using the same conditional repository write.
        val auction = fixtures.auction(id)
        auctionRepository.tryCompleteDutchPurchase(id, buyer, auction.version, 900000L, dbNow()) shouldBe true
        purchaseEvents() shouldBe before
        reads.detail(id).auction shouldBe fixtures.auction(id)
        cache.read(id) { error("Expected a committed result") }.status shouldBe AuctionStatus.SOLD
    }

    @Test
    fun `settlement round trips and corruption cannot cross auction ids or cache mutable phases`() {
        val (seller, buyer) = fixtures.users(2)
        val now = dbNow()
        val expired = fixtures.vickreyAuction(seller, now - 2.minutes, now - 1.minutes, 500L)
        val id = expired.id
        fixtures.revealedBid(id, buyer, 900L, "private-salt")
        expired.resolveStatus(expired.commitEndTime - 1.nanoseconds) shouldBe AuctionStatus.COMMIT
        expired.resolveStatus(expired.commitEndTime) shouldBe AuctionStatus.REVEAL
        expired.resolveStatus(expired.revealEndTime) shouldBe AuctionStatus.EXPIRED
        reads.detail(id).auction.toDetailResponse().status shouldBe AuctionStatus.EXPIRED
        redis.exists(key(id)) shouldBe false
        writes.settleVickreyAuction(id)
        writes.settleVickreyAuction(id)
        terminalWrites(id).size shouldBe 1
        val settled = fixtures.auction(id)
        settled.finalPrice shouldBe 500L
        reads.detail(id).commitments shouldBe 1L
        cache.read(id) { error("Expected a settled result") } shouldBe settled
        val snapshot = redis.get(key(id))
        snapshot.contains("private-salt") shouldBe false
        snapshot.contains("blind") shouldBe false
        snapshot.contains("commitments") shouldBe false
        val other = fixtures.dutchAuction(seller).id
        redis.set(key(other), snapshot)
        reads.detail(other).auction.id shouldBe other
        redis.exists(key(other)) shouldBe false
        redis.set(key(id), "corrupt")
        reads.detail(id).auction shouldBe settled
        redis.get(key(id)) shouldBe snapshot
    }

    @Test
    fun `a warm terminal key bypasses a slow local fill after another replica publishes it`() {
        val (seller, buyer) = fixtures.users(2)
        val id = fixtures.dutchAuction(seller).id
        writes.buyDutchAuction(id, buyer)
        val sold = fixtures.auction(id)
        val meters = SimpleMeterRegistry()
        val peer = RedisTerminalCache(redis, settings.copy(waitMillis = 500), meters, 1)
        val loading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val first = pool.submit<Auction> {
                peer.read(id) {
                    loading.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                    sold
                }
            }
            try {
                loading.await(3, TimeUnit.SECONDS) shouldBe true
                reads.detail(id).auction shouldBe sold
                val readers = List(48) {
                    pool.submit<Auction> { peer.read(id) { error("Warm key reached the loader") } }
                }
                readers.forEach { it.get(4, TimeUnit.SECONDS) shouldBe sold }
                meters.counter("kronyka.terminal.cache", "event", "hit").count() shouldBe 48.0
                meters.counter("kronyka.terminal.cache", "event", "coalesced").count() shouldBe 0.0
            } finally {
                resume.countDown()
            }
            first.get(3, TimeUnit.SECONDS) shouldBe sold
        }
    }

    @Test
    fun `followers share only immutable results and never a live snapshot`() {
        val (seller, buyer) = fixtures.users(2)
        val id = fixtures.dutchAuction(seller).id
        val active = fixtures.auction(id)
        val meters = SimpleMeterRegistry()
        val peer = RedisTerminalCache(redis, settings.copy(waitMillis = 5000), meters, 1)
        val joined = meters.counter("kronyka.terminal.cache", "event", "coalesced")
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            for (terminal in listOf(false, true)) {
                val before = joined.count()
                val loading = CountDownLatch(1)
                val leader = pool.submit<Auction> {
                    peer.read(id) {
                        loading.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                        while (joined.count() == before && System.nanoTime() < deadline) Thread.sleep(5)
                        joined.count() shouldBe before + 1
                        if (terminal) fixtures.auction(id) else active
                    }
                }
                loading.await(3, TimeUnit.SECONDS) shouldBe true
                if (!terminal) writes.buyDutchAuction(id, buyer)
                val sold = fixtures.auction(id)
                peer.read(id) {
                    terminal shouldBe false
                    fixtures.auction(id)
                } shouldBe sold
                leader.get(4, TimeUnit.SECONDS) shouldBe if (terminal) sold else active
                peer.invalidate(id)
            }
        }
        meters.counter("kronyka.terminal.cache", "event", "hit").count() shouldBe 0.0
    }

    @Test
    fun `bounded cache fill refuses excess waits and releases capacity after failure`() {
        val peer = RedisTerminalCache(redis, settings.copy(waitMillis = 50), SimpleMeterRegistry(), 1)
        val auction = fixtures.dutchAuction(fixtures.user())
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        Executors.newSingleThreadExecutor().use { pool ->
            val first = pool.submit {
                shouldThrow<IllegalStateException> {
                    peer.read(auction.id) {
                        started.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                        error("loader failed")
                    }
                }
            }
            try {
                started.await(3, TimeUnit.SECONDS) shouldBe true
                shouldThrow<DetailReadBusy> { peer.read(auction.id) { error("duplicate") } }
                shouldThrow<DetailReadBusy> { peer.read(Uuid.random()) { error("excess DB call") } }
            } finally {
                resume.countDown()
            }
            first.get(3, TimeUnit.SECONDS)
        }
        peer.read(auction.id) { auction } shouldBe auction
    }
}
