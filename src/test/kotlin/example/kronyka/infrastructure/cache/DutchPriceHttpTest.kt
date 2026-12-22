package example.kronyka.infrastructure.cache

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.infrastructure.persistence.tables.AuctionTable
import example.kronyka.infrastructure.persistence.tables.UserTable
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.MeterRegistry
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import kotlin.math.ceil
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

@AutoConfigureMockMvc
abstract class DutchPriceHttpContract {
    @Autowired private lateinit var transactionManager: PlatformTransactionManager
    private val seller = Uuid.random()
    private val tx by lazy { TransactionTemplate(transactionManager) }

    // Requests must see committed fixtures. An enclosing transaction bypasses Redis by design.
    @BeforeEach
    fun createSeller() {
        tx.executeWithoutResult {
            UserTable.insert {
                it[id] = seller
                it[username] = seller.toString()
                it[passwordHash] = "test"
                it[fullName] = "Seller"
                it[createdAt] = Clock.System.now()
            }
        }
    }

    @AfterEach
    fun removeFixtures() {
        tx.executeWithoutResult {
            AuctionTable.deleteWhere { sellerId eq seller }
            UserTable.deleteWhere { id eq seller }
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var auctions: AuctionRepository
    @Autowired private lateinit var metrics: MeterRegistry
    protected abstract val cached: Boolean

    private fun loadCount() = metrics.find("kronyka.dutch.price.cache").tag("event", "db_load").counter()?.count() ?: 0.0

    @Test
    fun `public price contract matches for every terminal state and both error types`() {
        val now = Clock.System.now()
        for (state in listOf(AuctionStatus.ACTIVE, AuctionStatus.SOLD, AuctionStatus.CANCELLED, AuctionStatus.EXPIRED)) {
            val auction = DutchAuction(id = Uuid.random(), sellerId = seller, title = "Test",
                status = state, startTime = now - 2.hours, endTime = if (state == AuctionStatus.EXPIRED) now - 1.hours else now + 1.hours,
                version = 0, createdAt = now, startPrice = 100_000, floorPrice = 50_000,
                stepDecrement = 10_000, stepIntervalSeconds = 60)
            auctions.save(auction)
            val before = loadCount()
            repeat(2) {
                mvc.perform(get("/api/auctions/{id}/price", auction.id))
                    .andExpect(status().isOk).andExpect(jsonPath("$.result.current_price").value(50_000))
            }
            (loadCount() - before) shouldBe if (cached) 1.0 else 2.0
        }

        val absent = Uuid.random()
        repeat(2) {
            mvc.perform(get("/api/auctions/{id}/price", absent))
                .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value(2001))
        }
        auctions.save(VickreyAuction(id = absent, sellerId = seller, title = "Vickrey",
            status = AuctionStatus.COMMIT, startTime = now, endTime = now + 3.hours, version = 0,
            createdAt = now, reservePrice = 10, commitEndTime = now + 1.hours, revealEndTime = now + 2.hours))
        mvc.perform(get("/api/auctions/{id}/price", absent))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.code").value(2006))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "C02_MEASURE", matches = "true")
    fun `record matched local GET latency and database loads`() {
        val now = Clock.System.now()
        val ids = List(128) {
            val id = Uuid.random()
            auctions.save(DutchAuction(id = id, sellerId = seller, title = "Sample", status = AuctionStatus.ACTIVE,
                startTime = now - 2.hours, endTime = now + 1.hours, version = 0, createdAt = now,
                startPrice = 100_000, floorPrice = 50_000, stepDecrement = 10_000, stepIntervalSeconds = 60))
            id
        }
        for (pass in 1..2) {
            val before = loadCount()
            val times = ids.map { id ->
                val start = System.nanoTime()
                mvc.perform(get("/api/auctions/{id}/price", id))
                    .andExpect(status().isOk).andExpect(jsonPath("$.result.current_price").value(50_000))
                System.nanoTime() - start
            }.sorted()
            val loads = (loadCount() - before).toInt()
            val expected = if (cached && pass == 2) 0 else ids.size
            loads shouldBe expected
            val p95 = times[ceil(times.size * 0.95).toInt() - 1] / 1_000_000.0
            println("C02 sample cached=$cached pass=$pass requests=${ids.size} dbLoads=$loads p95Ms=$p95")
        }
    }
}

@SpringBootTest(properties = ["kronyka.cache.dutch-price.enabled=false"])
class DirectDutchPriceHttpTest : DutchPriceHttpContract() {
    override val cached = false
}

@SpringBootTest(properties = ["kronyka.cache.dutch-price.enabled=true"])
@EnabledIfEnvironmentVariable(named = "C02_REDIS_PORT", matches = "[0-9]+")
class CachedDutchPriceHttpTest : DutchPriceHttpContract() {
    override val cached = true

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun redis(registry: DynamicPropertyRegistry) {
            registry.add("kronyka.cache.dutch-price.port") { System.getenv("C02_REDIS_PORT") }
            val namespace = "http-test-${Uuid.random()}"
            registry.add("kronyka.cache.dutch-price.namespace") { namespace }
        }
    }
}
