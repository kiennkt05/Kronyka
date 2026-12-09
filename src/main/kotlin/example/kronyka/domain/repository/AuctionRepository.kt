package example.kronyka.domain.repository

import example.kronyka.domain.model.SettlementBacklog
import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionPage
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.AuctionType
import example.kronyka.domain.model.VickreyAuction
import kotlin.time.Instant
import kotlin.uuid.Uuid

interface AuctionRepository {
    fun findById(id: Uuid): Auction?

    /**
     * Reads the auction and keeps a shared row lock on it until the caller's transaction ends.
     * Bid writers (commit, reveal) take it: they do not block each other, but they wait for, and
     * block, an operation that holds the exclusive lock. Must be called inside a transaction.
     */
    fun findByIdForShare(id: Uuid): Auction?

    /**
     * Reads the auction and keeps an exclusive row lock on it until the caller's transaction ends.
     * Cancel and settlement take it, so they are serialized with each other and with bid writers.
     * Must be called inside a transaction.
     */
    fun findByIdForUpdate(id: Uuid): Auction?
    fun findAll(type: AuctionType?, status: AuctionStatus?, offset: Long, limit: Int): AuctionPage
    fun save(auction: Auction)
    fun findExpiredUnsettledVickreyAuctions(beforeTime: Instant, limit: Int = 50): List<VickreyAuction>

    /** Count and oldest reveal deadline of the auctions [findExpiredUnsettledVickreyAuctions] selects, without a limit. */
    fun findSettlementBacklog(beforeTime: Instant): SettlementBacklog
    fun tryCompleteDutchPurchase(
        auctionId: Uuid,
        buyerId: Uuid,
        expectedVersion: Long,
        finalPrice: Long,
        now: Instant
    ): Boolean
    fun tryCancelDutchAuction(
        auctionId: Uuid,
        sellerId: Uuid,
        expectedVersion: Long
    ): Boolean
}
