package example.kronyka.domain.service

import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.SettlementResult
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.model.VickreyBid
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Inbound port for every auction write.
 *
 * The REST controller and the settlement scheduler call this interface instead of the domain
 * services directly. The infrastructure adapter runs each call as one authoritative transaction and
 * announces the change only after it commits, so both entry points share the same consistency
 * guarantees. The domain services behind it stay free of framework code.
 */
interface AuctionUseCases {
    fun createVickreyAuction(
        sellerId: Uuid,
        title: String,
        startTime: Instant,
        reservePrice: Long,
        commitEndTime: Instant,
        revealEndTime: Instant,
    ): VickreyAuction

    fun createDutchAuction(
        sellerId: Uuid,
        title: String,
        startPrice: Long,
        floorPrice: Long,
        stepDecrement: Long,
        stepIntervalSeconds: Long,
        startTime: Instant,
        endTime: Instant,
    ): DutchAuction

    fun cancelAuction(auctionId: Uuid, sellerId: Uuid): Auction

    fun commitBid(auctionId: Uuid, bidderId: Uuid, blindHash: String, lockupDeposit: Long): VickreyBid

    fun revealBid(auctionId: Uuid, bidderId: Uuid, actualBid: Long, secretSalt: String): VickreyBid

    fun buyDutchAuction(auctionId: Uuid, buyerId: Uuid): DutchAuction

    /**
     * Idempotent settlement for workers: settles a due auction, or reports a no-op when it is already
     * settled, cancelled or not due yet (ADR-004). A change is announced only when this call settled it.
     */
    fun settleVickreyAuction(auctionId: Uuid): SettlementAttempt
}
