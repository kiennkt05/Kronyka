package example.kronyka.domain.service

import example.kronyka.domain.model.*
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import java.security.MessageDigest
import kotlin.math.max
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

fun matchesBlindHash(blindHash: String, actualBid: Long, salt: String): Boolean {
    val userString = "${actualBid}_${salt}"
    val userHash = MessageDigest.getInstance("SHA-256")
        .digest(userString.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    return blindHash.equals(userHash, ignoreCase = true)
}

fun calculateSettlement(
    reservePrice: Long,
    auctionId: Uuid,
    revealedBids: List<VickreyBid>
): SettlementResult {
    val qualifyingBids = revealedBids
        .filter { it.actualBid != null && it.actualBid >= reservePrice }
        .sortedWith(
            compareByDescending<VickreyBid> { it.actualBid }
                .thenBy { it.createdAt }
                // Equal bids committed at the same instant: the bid id (UUIDv7) still gives one fixed order.
                .thenBy { it.id.toString() }
        )

    if (qualifyingBids.isEmpty())
        return SettlementResult(winnerId = null, auctionId = auctionId, finalPrice = null, secondBidderId = null)

    if (qualifyingBids.size == 1) {
        return SettlementResult(
            winnerId = qualifyingBids.first().bidderId,
            auctionId = auctionId,
            finalPrice = reservePrice,
            secondBidderId = null
        )
    }

    val topBids = qualifyingBids.take(2)
    val secondBidPrice = topBids[1].actualBid ?: reservePrice
    return SettlementResult(
        winnerId = topBids[0].bidderId,
        auctionId = auctionId,
        finalPrice = max(secondBidPrice, reservePrice),
        secondBidderId = topBids[1].bidderId
    )
}


/**
 * Vickrey (sealed-bid, second-price) auction rules.
 *
 * Concurrency (ADR-003): every write method must run inside one transaction (the transactional use-case
 * boundary). Commit and reveal hold the auction with a shared lock, then lock the bidder's bid row;
 * settlement holds the auction with an exclusive lock. The deadline is read from [deadlineClock] only
 * after the locks are held, so an operation that waited on a lock past the deadline is rejected.
 * Production passes the database clock, which also gives every application node the same time.
 */
class VickreyAuctionService(
    private val auctionRepository: AuctionRepository,
    private val bidRepository: VickreyBidRepository,
    private val deadlineClock: Clock = Clock.System,
) {
    @OptIn(ExperimentalUuidApi::class)
    fun createVickreyAuction(
        sellerId: Uuid,
        title: String,
        startTime: Instant,
        reservePrice: Long,
        commitEndTime: Instant,
        revealEndTime: Instant,
    ): VickreyAuction {
        if (reservePrice < 0) throw InvalidReservePriceException()

        val now = Clock.System.now()

        if (now > startTime + 10.seconds
            || startTime >= commitEndTime
            || commitEndTime >= revealEndTime)
            throw InvalidAuctionTimeException()

        val auction = VickreyAuction(
            id = Uuid.generateV7(),
            sellerId = sellerId,
            title = title,
            type = AuctionType.VICKREY,
            status = AuctionStatus.COMMIT,
            startTime = startTime,
            endTime = revealEndTime,
            version = 0L,
            createdAt = now,
            reservePrice = reservePrice,
            commitEndTime = commitEndTime,
            revealEndTime = revealEndTime,
        )
        auctionRepository.save(auction)
        return auction
    }
    private fun getVickreyAuction(auctionId: Uuid): VickreyAuction =
        asVickrey(auctionRepository.findById(auctionId))

    private fun asVickrey(auction: Auction?): VickreyAuction {
        if (auction == null) throw AuctionNotFoundException()

        if (auction !is VickreyAuction)
            throw InvalidAuctionTypeException()

        return auction
    }

    @OptIn(ExperimentalUuidApi::class)
    fun commitBid(auctionId: Uuid,
                  bidderId: Uuid,
                  blindHash: String,
                  lockupDeposit: Long
    ): VickreyBid {
        // Lock order: auction (shared), then the bid row. The deadline is judged after both locks.
        val auction = asVickrey(auctionRepository.findByIdForShare(auctionId))
        val existingBid = bidRepository.findByAuctionIdAndBidderIdForUpdate(auctionId, bidderId)
        val currentTime = deadlineClock.now()
        auction.ensureCommitPhase(currentTime)

        if (lockupDeposit < auction.reservePrice) throw InvalidDepositException()

        val bid = existingBid
            ?.copy(blindHash = blindHash, lockupDeposit = lockupDeposit)
            ?: VickreyBid(
                id = Uuid.generateV7(),
                auctionId = auction.id,
                bidderId = bidderId,
                blindHash = blindHash,
                lockupDeposit = lockupDeposit,
                createdAt = currentTime
            )
        bidRepository.upsert(bid)
        // A concurrent first commitment by the same bidder may have created the row first; the upsert then
        // kept that row's id and creation time, so report what is actually stored.
        return checkNotNull(bidRepository.findByAuctionIdAndBidderId(auctionId, bidderId)) {
            "Bid of bidder $bidderId on auction $auctionId is missing right after it was written"
        }
    }

    fun revealBid(auctionId: Uuid,
                  bidderId: Uuid,
                  actualBid: Long,
                  secretSalt: String
    ): VickreyBid {
        // Lock order: auction (shared), then the bid row. The deadline is judged after both locks.
        val auction = asVickrey(auctionRepository.findByIdForShare(auctionId))
        val storedBid = bidRepository.findByAuctionIdAndBidderIdForUpdate(auctionId, bidderId)
        val currentTime = deadlineClock.now()
        auction.ensureRevealPhase(currentTime)

        val bid = storedBid ?: throw BidNotFoundException()

        if (actualBid > bid.lockupDeposit) throw RevealMismatchException()

        if (!matchesBlindHash(bid.blindHash, actualBid, secretSalt)) throw RevealMismatchException()

        val newBid = bid.copy(
            actualBid = actualBid,
            isRevealed = true,
            revealedAt = currentTime
        )
        bidRepository.upsert(newBid)
        return newBid
    }

    /**
     * Settles the auction or reports why it does not need to (ADR-004). Unlike [settleAuction], a
     * duplicate or late attempt is a [SettlementAttempt] no-op, not an exception, so workers can repeat
     * it safely. Must run inside one transaction.
     */
    fun settleIfDue(auctionId: Uuid): SettlementAttempt {
        // Exclusive lock: no commit, reveal, cancel or other settlement of this auction runs meanwhile.
        val auction = asVickrey(auctionRepository.findByIdForUpdate(auctionId))
        return when (auction.status) {
            AuctionStatus.SETTLED -> SettlementAttempt.AlreadySettled(
                SettlementResult(auction.winnerId, auction.id, auction.finalPrice, auction.secondBidderId)
            )
            AuctionStatus.CANCELLED -> SettlementAttempt.AlreadyCancelled(auction.id)
            else -> {
                val currentTime = deadlineClock.now()
                if (currentTime < auction.revealEndTime) {
                    SettlementAttempt.NotDue(auction.id, auction.revealEndTime)
                } else {
                    SettlementAttempt.Settled(writeSettlement(auction), lag = currentTime - auction.revealEndTime)
                }
            }
        }
    }

    fun settleAuction(auctionId: Uuid): SettlementResult {
        // Exclusive lock: no commit, reveal, cancel or other settlement of this auction runs meanwhile.
        val auction = asVickrey(auctionRepository.findByIdForUpdate(auctionId))
        val currentTime = deadlineClock.now()
        auction.ensureSettlePhase(currentTime)
        return writeSettlement(auction)
    }

    private fun writeSettlement(auction: VickreyAuction): SettlementResult {
        val bids = bidRepository.findAllRevealedBidsByAuctionId(auction.id)
        val results = calculateSettlement(
            reservePrice = auction.reservePrice,
            auctionId = auction.id,
            revealedBids = bids
        )
        auctionRepository.save(auction.copy(
            status = AuctionStatus.SETTLED,
            winnerId = results.winnerId,
            finalPrice = results.finalPrice,
            secondBidderId = results.secondBidderId,
        ))
        return results
    }

    fun getCommitmentCount(auctionId: Uuid): Long =
        bidRepository.countCommitmentsByAuctionId(auctionId)

    fun validateCanCancel(auctionId: Uuid) {
        if (bidRepository.countCommitmentsByAuctionId(auctionId) > 0) {
            throw AuctionCancellationException()
        }
    }
}
