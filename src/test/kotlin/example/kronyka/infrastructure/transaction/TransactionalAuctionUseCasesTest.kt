package example.kronyka.infrastructure.transaction

import io.kotest.matchers.types.shouldBeInstanceOf
import example.kronyka.domain.model.SettlementAttempt
import org.springframework.transaction.IllegalTransactionStateException
import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangePublisher
import example.kronyka.domain.event.AuctionChangeType
import example.kronyka.domain.event.RecordingAuctionChangePublisher
import example.kronyka.domain.model.AuctionNotFoundException
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.AuctionType
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.model.VickreyBid
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import example.kronyka.domain.service.AuctionService
import example.kronyka.domain.service.DutchAuctionService
import example.kronyka.domain.service.DutchPriceCalculator
import example.kronyka.domain.service.VickreyAuctionService
import example.kronyka.domain.service.matchesBlindHash
import example.kronyka.infrastructure.persistence.tables.AuctionTable
import example.kronyka.infrastructure.persistence.tables.UserTable
import example.kronyka.infrastructure.persistence.tables.VickreyBidTable
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * Checks the shared transactional use-case boundary (B02 draft) on H2: one transaction per write,
 * notification only after commit, nothing on failure, and a failing listener never breaks a committed write.
 * No enclosing test transaction: every assertion reads committed data.
 */
@SpringBootTest
class TransactionalAuctionUseCasesTest {

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var auctionService: AuctionService

    @Autowired
    private lateinit var vickreyAuctionService: VickreyAuctionService

    @Autowired
    private lateinit var dutchAuctionService: DutchAuctionService

    @Autowired
    private lateinit var auctionRepository: AuctionRepository

    @Autowired
    private lateinit var bidRepository: VickreyBidRepository

    private val tx by lazy { TransactionTemplate(transactionManager) }

    @AfterEach
    fun cleanUp() {
        tx.executeWithoutResult {
            VickreyBidTable.deleteAll()
            AuctionTable.deleteAll()
            UserTable.deleteAll()
        }
    }

    @Test
    fun `a committed write is announced once and only after other connections can see it`() {
        val visibleWhenPublished = CopyOnWriteArrayList<Boolean>()
        val publisher = RecordingAuctionChangePublisher { visibleWhenPublished += isCommitted(it.auctionId) }
        val seller = user()
        val now = Clock.System.now()

        val auction = useCases(publisher).createDutchAuction(
            seller, "After-commit test", 1_000_000, 500_000, 10_000, 60, now - 1.minutes, now + 1.hours,
        )

        publisher.changes shouldBe listOf(AuctionChange(auction.id, AuctionType.DUTCH, AuctionChangeType.CREATED, 0L))
        visibleWhenPublished shouldBe listOf(true)
    }

    @Test
    fun `a failed write announces nothing`() {
        val publisher = RecordingAuctionChangePublisher()

        shouldThrow<AuctionNotFoundException> {
            useCases(publisher).commitBid(Uuid.random(), user(), "a".repeat(64), 200_000)
        }

        publisher.changes.shouldBeEmpty()
    }

    @Test
    fun `a failing listener neither fails nor undoes the committed write`() {
        val failing = AuctionChangePublisher { error("listener down") }
        val seller = user()
        val now = Clock.System.now()

        val auction = useCases(failing).createDutchAuction(
            seller, "Listener failure test", 1_000_000, 500_000, 10_000, 60, now - 1.minutes, now + 1.hours,
        )

        isCommitted(auction.id) shouldBe true
    }

    @Test
    fun `each write announces its own change type`() {
        val publisher = RecordingAuctionChangePublisher()
        val useCases = useCases(publisher)
        val seller = user()
        val buyer = user()
        val bidder = user()
        val now = Clock.System.now()

        val sold = useCases.createDutchAuction(seller, "Sold", 1_000_000, 500_000, 10_000, 60, now - 1.minutes, now + 1.hours)
        useCases.buyDutchAuction(sold.id, buyer)
        val cancelled = useCases.createDutchAuction(seller, "Cancelled", 1_000_000, 500_000, 10_000, 60, now - 1.minutes, now + 1.hours)
        useCases.cancelAuction(cancelled.id, seller)
        val open = useCases.createVickreyAuction(seller, "Open", now, 100_000, now + 1.hours, now + 2.hours)
        useCases.commitBid(open.id, bidder, hash(150_000, "salt"), 150_000)
        val revealing = storedVickrey(seller, commitEnd = now - 1.minutes, revealEnd = now + 1.hours)
        storedBid(revealing.id, bidder, amount = 150_000, salt = "salt")
        useCases.revealBid(revealing.id, bidder, 150_000, "salt")
        val expired = storedVickrey(seller, commitEnd = now - 2.hours, revealEnd = now - 1.hours)
        useCases.settleVickreyAuction(expired.id).shouldBeInstanceOf<SettlementAttempt.Settled>()
        // A duplicate settlement is a no-op: it changes nothing, so it announces nothing (B06 contract).
        useCases.settleVickreyAuction(expired.id).shouldBeInstanceOf<SettlementAttempt.AlreadySettled>()

        publisher.changes.map { it.auctionId to it.type } shouldBe listOf(
            sold.id to AuctionChangeType.CREATED,
            sold.id to AuctionChangeType.DUTCH_PURCHASED,
            cancelled.id to AuctionChangeType.CREATED,
            cancelled.id to AuctionChangeType.CANCELLED,
            open.id to AuctionChangeType.CREATED,
            open.id to AuctionChangeType.BID_COMMITTED,
            revealing.id to AuctionChangeType.BID_REVEALED,
            expired.id to AuctionChangeType.VICKREY_SETTLED,
        )
        publisher.changes.single { it.type == AuctionChangeType.DUTCH_PURCHASED }.auctionVersion shouldBe 1L
        publisher.changes.single { it.type == AuctionChangeType.CANCELLED }.auctionVersion shouldBe 1L
    }

    @Test
    fun `settlement runs in one transaction through the adapter and is refused outside a transaction`() {
        val callSites = CopyOnWriteArrayList<String?>()
        val auctions = TransactionTrackingAuctionRepository(auctionRepository, callSites)
        val bids = TransactionTrackingBidRepository(bidRepository, callSites)
        val vickrey = VickreyAuctionService(auctions, bids)
        val adapter = TransactionalAuctionUseCases(
            tx,
            AuctionService(auctions, vickrey),
            vickrey,
            DutchAuctionService(auctions, DutchPriceCalculator()),
            AfterCommitPublisher(RecordingAuctionChangePublisher()),
        )
        val seller = user()
        val now = Clock.System.now()

        val viaAdapter = storedVickrey(seller, commitEnd = now - 2.hours, revealEnd = now - 1.hours)
        adapter.settleVickreyAuction(viaAdapter.id)
        val adapterCalls = callSites.toList()
        callSites.clear()

        // The V0 scheduler path (service called without a transaction) is no longer possible: the locking
        // read requires one, so the auction lock can never be released early by autocommit.
        val withoutTransaction = storedVickrey(seller, commitEnd = now - 2.hours, revealEnd = now - 1.hours)
        shouldThrow<IllegalTransactionStateException> { vickrey.settleAuction(withoutTransaction.id) }

        adapterCalls shouldHaveSize 3
        adapterCalls.toSet() shouldHaveSize 1
        adapterCalls.first().shouldNotBeNull()
        auctionRepository.findById(viaAdapter.id)?.status shouldBe AuctionStatus.SETTLED
        auctionRepository.findById(withoutTransaction.id)?.status shouldBe AuctionStatus.COMMIT
    }

    private fun useCases(publisher: AuctionChangePublisher) = TransactionalAuctionUseCases(
        tx, auctionService, vickreyAuctionService, dutchAuctionService, AfterCommitPublisher(publisher),
    )

    /** Looks the auction up on another thread, so through another connection and transaction. */
    private fun isCommitted(auctionId: Uuid): Boolean =
        Executors.newSingleThreadExecutor().use { executor ->
            executor.submit<Boolean> { auctionRepository.findById(auctionId) != null }.get(10, TimeUnit.SECONDS)
        }

    private fun user(): Uuid {
        val id = Uuid.random()
        tx.executeWithoutResult {
            UserTable.insert {
                it[UserTable.id] = id
                it[username] = id.toString()
                it[passwordHash] = "test-hash"
                it[fullName] = "Use case test user"
                it[createdAt] = Clock.System.now()
            }
        }
        return id
    }

    private fun storedVickrey(sellerId: Uuid, commitEnd: kotlin.time.Instant, revealEnd: kotlin.time.Instant): VickreyAuction {
        val now = Clock.System.now()
        return VickreyAuction(
            id = Uuid.random(),
            sellerId = sellerId,
            title = "Stored Vickrey",
            status = AuctionStatus.COMMIT,
            startTime = commitEnd - 1.hours,
            endTime = revealEnd,
            version = 0L,
            createdAt = now,
            reservePrice = 100_000L,
            commitEndTime = commitEnd,
            revealEndTime = revealEnd,
        ).also { auctionRepository.save(it) }
    }

    private fun storedBid(auctionId: Uuid, bidderId: Uuid, amount: Long, salt: String) {
        val blindHash = hash(amount, salt)
        check(matchesBlindHash(blindHash, amount, salt))
        bidRepository.upsert(
            VickreyBid(
                id = Uuid.random(),
                auctionId = auctionId,
                bidderId = bidderId,
                blindHash = blindHash,
                lockupDeposit = amount,
                createdAt = Clock.System.now() - 30.minutes,
            )
        )
    }

    private fun hash(amount: Long, salt: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("${amount}_$salt".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/** Records, for each repository call, the Exposed transaction id active at the call site (null = none). */
private class TransactionTrackingAuctionRepository(
    private val delegate: AuctionRepository,
    private val callSites: MutableList<String?>,
) : AuctionRepository by delegate {
    override fun findById(id: Uuid) = delegate.findById(id).also { callSites += currentTransactionId() }
    override fun findByIdForUpdate(id: Uuid) = delegate.findByIdForUpdate(id).also { callSites += currentTransactionId() }
    override fun save(auction: example.kronyka.domain.model.Auction) {
        callSites += currentTransactionId()
        delegate.save(auction)
    }
}

private class TransactionTrackingBidRepository(
    private val delegate: VickreyBidRepository,
    private val callSites: MutableList<String?>,
) : VickreyBidRepository by delegate {
    override fun findAllRevealedBidsByAuctionId(auctionId: Uuid) =
        delegate.findAllRevealedBidsByAuctionId(auctionId).also { callSites += currentTransactionId() }
}

private fun currentTransactionId(): String? = TransactionManager.currentOrNull()?.transactionId
