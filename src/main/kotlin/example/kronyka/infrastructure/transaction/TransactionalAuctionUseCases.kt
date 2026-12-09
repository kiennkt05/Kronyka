package example.kronyka.infrastructure.transaction

import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangeType
import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionType
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.model.VickreyBid
import example.kronyka.domain.service.AuctionService
import example.kronyka.domain.service.AuctionUseCases
import example.kronyka.domain.service.DutchAuctionService
import example.kronyka.domain.service.VickreyAuctionService
import org.springframework.transaction.support.TransactionOperations
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Transactional adapter for [AuctionUseCases] (B02).
 *
 * Every call runs as exactly one transaction through an explicit [TransactionOperations] (no proxy, so
 * no self-invocation pitfalls), whether it comes from HTTP or from the settlement scheduler. All
 * repository calls made by the domain services join that transaction, because the Exposed Spring
 * transaction manager is the only transaction manager and repositories use the default propagation.
 * The change is announced only after commit.
 *
 * Wired in `AuctionUseCaseConfig`; `AuctionController` and `VickreySettlementScheduler` call it for every
 * write. Inside the transaction the domain services take the per-auction row locks and judge deadlines
 * by the database clock after the lock (ADR-003).
 */
class TransactionalAuctionUseCases(
    private val transactions: TransactionOperations,
    private val auctionService: AuctionService,
    private val vickreyAuctionService: VickreyAuctionService,
    private val dutchAuctionService: DutchAuctionService,
    private val changes: AfterCommitPublisher,
) : AuctionUseCases {

    override fun createVickreyAuction(
        sellerId: Uuid,
        title: String,
        startTime: Instant,
        reservePrice: Long,
        commitEndTime: Instant,
        revealEndTime: Instant,
    ): VickreyAuction = write(
        operation = {
            vickreyAuctionService.createVickreyAuction(sellerId, title, startTime, reservePrice, commitEndTime, revealEndTime)
        },
        change = { AuctionChange(it.id, AuctionType.VICKREY, AuctionChangeType.CREATED, it.version) },
    )

    override fun createDutchAuction(
        sellerId: Uuid,
        title: String,
        startPrice: Long,
        floorPrice: Long,
        stepDecrement: Long,
        stepIntervalSeconds: Long,
        startTime: Instant,
        endTime: Instant,
    ): DutchAuction = write(
        operation = {
            dutchAuctionService.createDutchAuction(
                sellerId, title, startPrice, floorPrice, stepDecrement, stepIntervalSeconds, startTime, endTime,
            )
        },
        change = { AuctionChange(it.id, AuctionType.DUTCH, AuctionChangeType.CREATED, it.version) },
    )

    override fun cancelAuction(auctionId: Uuid, sellerId: Uuid): Auction = write(
        operation = { auctionService.cancelAuction(auctionId, sellerId) },
        change = { AuctionChange(it.id, it.type, AuctionChangeType.CANCELLED, it.version) },
    )

    override fun commitBid(auctionId: Uuid, bidderId: Uuid, blindHash: String, lockupDeposit: Long): VickreyBid = write(
        operation = { vickreyAuctionService.commitBid(auctionId, bidderId, blindHash, lockupDeposit) },
        change = { AuctionChange(it.auctionId, AuctionType.VICKREY, AuctionChangeType.BID_COMMITTED, auctionVersion = null) },
    )

    override fun revealBid(auctionId: Uuid, bidderId: Uuid, actualBid: Long, secretSalt: String): VickreyBid = write(
        operation = { vickreyAuctionService.revealBid(auctionId, bidderId, actualBid, secretSalt) },
        change = { AuctionChange(it.auctionId, AuctionType.VICKREY, AuctionChangeType.BID_REVEALED, auctionVersion = null) },
    )

    override fun buyDutchAuction(auctionId: Uuid, buyerId: Uuid): DutchAuction = write(
        operation = { dutchAuctionService.buyNow(auctionId, buyerId) },
        change = { AuctionChange(it.id, AuctionType.DUTCH, AuctionChangeType.DUTCH_PURCHASED, it.version) },
    )

    override fun settleVickreyAuction(auctionId: Uuid): SettlementAttempt = write(
        operation = { vickreyAuctionService.settleIfDue(auctionId) },
        // A no-op changed nothing, so there is nothing to announce.
        change = { attempt ->
            (attempt as? SettlementAttempt.Settled)?.let {
                AuctionChange(it.auctionId, AuctionType.VICKREY, AuctionChangeType.VICKREY_SETTLED, auctionVersion = null)
            }
        },
    )

    private fun <T : Any> write(operation: () -> T, change: (T) -> AuctionChange?): T =
        checkNotNull(
            transactions.execute {
                val result = operation()
                change(result)?.let(changes::publishAfterCommit)
                result
            }
        ) { "Transaction callback returned no result" }
}
