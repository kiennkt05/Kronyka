@file:OptIn(ExperimentalUuidApi::class)

package example.kronyka.integration.postgres.support

import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.AuctionType
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.model.VickreyBid
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import example.kronyka.infrastructure.persistence.tables.UserTable
import example.kronyka.infrastructure.persistence.tables.VickreyBidTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Committed test data. Every method commits before returning, so racing operations see the
 * data through their own independent connections and transactions.
 */
class RaceFixtures(
    private val tx: TransactionTemplate,
    private val auctions: AuctionRepository,
    private val bids: VickreyBidRepository,
) {
    fun user(): Uuid = users(1).single()

    fun users(count: Int): List<Uuid> {
        val ids = List(count) { Uuid.generateV7() }
        val now = Clock.System.now()
        tx.executeWithoutResult {
            UserTable.batchInsert(ids) { id ->
                this[UserTable.id] = id
                this[UserTable.username] = id.toString()
                this[UserTable.passwordHash] = "race-test-hash"
                this[UserTable.fullName] = "Race Test User"
                this[UserTable.createdAt] = now
            }
        }
        return ids
    }

    /** Stores a Vickrey auction directly (bypassing creation-time validation) so any phase can be set up. */
    fun vickreyAuction(
        sellerId: Uuid,
        commitEndTime: Instant,
        revealEndTime: Instant,
        reservePrice: Long = RESERVE_PRICE,
    ): VickreyAuction {
        val now = Clock.System.now()
        val auction = VickreyAuction(
            id = Uuid.generateV7(),
            sellerId = sellerId,
            title = "Race test Vickrey auction",
            status = AuctionStatus.COMMIT,
            startTime = minOf(now, commitEndTime) - 2.hours,
            endTime = revealEndTime,
            version = 0L,
            createdAt = now,
            reservePrice = reservePrice,
            commitEndTime = commitEndTime,
            revealEndTime = revealEndTime,
        )
        auctions.save(auction)
        return auction
    }

    fun committedBid(auctionId: Uuid, bidderId: Uuid, amount: Long, salt: String, lockupDeposit: Long = amount): VickreyBid {
        val bid = VickreyBid(
            id = Uuid.generateV7(),
            auctionId = auctionId,
            bidderId = bidderId,
            blindHash = blindHash(amount, salt),
            lockupDeposit = lockupDeposit,
            createdAt = Clock.System.now() - 30.minutes,
        )
        bids.upsert(bid)
        return bid
    }

    fun revealedBid(auctionId: Uuid, bidderId: Uuid, amount: Long, salt: String): VickreyBid {
        val now = Clock.System.now()
        val bid = VickreyBid(
            id = Uuid.generateV7(),
            auctionId = auctionId,
            bidderId = bidderId,
            blindHash = blindHash(amount, salt),
            lockupDeposit = amount,
            actualBid = amount,
            isRevealed = true,
            createdAt = now - 30.minutes,
            revealedAt = now - 1.minutes,
        )
        bids.upsert(bid)
        return bid
    }

    fun dutchAuction(
        sellerId: Uuid,
        startTime: Instant = Clock.System.now() - 5.minutes,
        endTime: Instant = Clock.System.now() + 1.hours,
    ): DutchAuction {
        val now = Clock.System.now()
        val auction = DutchAuction(
            id = Uuid.generateV7(),
            sellerId = sellerId,
            title = "Race test Dutch auction",
            type = AuctionType.DUTCH,
            status = AuctionStatus.ACTIVE,
            startTime = startTime,
            endTime = endTime,
            version = 0L,
            createdAt = now,
            startPrice = 1_000_000L,
            floorPrice = 500_000L,
            stepDecrement = 10_000L,
            stepIntervalSeconds = 60L,
        )
        auctions.save(auction)
        return auction
    }

    fun auction(id: Uuid): Auction = checkNotNull(auctions.findById(id)) { "Auction $id not found" }

    fun bidsOf(auctionId: Uuid): List<VickreyBid> = checkNotNull(
        tx.execute {
            VickreyBidTable.selectAll()
                .where { VickreyBidTable.auctionId eq auctionId }
                .map {
                    VickreyBid(
                        id = it[VickreyBidTable.id],
                        auctionId = it[VickreyBidTable.auctionId],
                        bidderId = it[VickreyBidTable.bidderId],
                        blindHash = it[VickreyBidTable.blindHash],
                        lockupDeposit = it[VickreyBidTable.lockupDeposit],
                        actualBid = it[VickreyBidTable.actualBid],
                        isRevealed = it[VickreyBidTable.isRevealed],
                        createdAt = it[VickreyBidTable.createdAt],
                        revealedAt = it[VickreyBidTable.revealedAt],
                    )
                }
        }
    )

    companion object {
        const val RESERVE_PRICE = 100_000L

        fun blindHash(amount: Long, salt: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest("${amount}_$salt".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
