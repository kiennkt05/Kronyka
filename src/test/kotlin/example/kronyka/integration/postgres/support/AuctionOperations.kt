package example.kronyka.integration.postgres.support

import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionPage
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.AuctionType
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.SettlementResult
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.model.VickreyBid
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import example.kronyka.domain.service.AuctionService
import example.kronyka.domain.service.DutchAuctionService
import example.kronyka.domain.service.DutchPriceCalculator
import example.kronyka.domain.service.VickreyAuctionService
import org.springframework.transaction.support.TransactionTemplate
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Pause points available inside an operation. Each hook runs right after the named repository read returns. */
class RepositoryHooks {
    @Volatile var afterAuctionRead: () -> Unit = {}
    @Volatile var afterBidRead: () -> Unit = {}
    @Volatile var afterCommitmentCount: () -> Unit = {}
    @Volatile var afterRevealedBidsRead: () -> Unit = {}
}

private class HookedAuctionRepository(
    private val delegate: AuctionRepository,
    private val hooks: RepositoryHooks,
) : AuctionRepository {
    override fun findById(id: Uuid): Auction? = delegate.findById(id).also { hooks.afterAuctionRead() }
    override fun findAll(type: AuctionType?, status: AuctionStatus?, offset: Long, limit: Int): AuctionPage =
        delegate.findAll(type, status, offset, limit)
    override fun save(auction: Auction) = delegate.save(auction)
    override fun findExpiredUnsettledVickreyAuctions(beforeTime: Instant, limit: Int): List<VickreyAuction> =
        delegate.findExpiredUnsettledVickreyAuctions(beforeTime, limit)
    override fun tryCompleteDutchPurchase(
        auctionId: Uuid,
        buyerId: Uuid,
        expectedVersion: Long,
        finalPrice: Long,
        now: Instant,
    ): Boolean = delegate.tryCompleteDutchPurchase(auctionId, buyerId, expectedVersion, finalPrice, now)
    override fun tryCancelDutchAuction(auctionId: Uuid, sellerId: Uuid, expectedVersion: Long): Boolean =
        delegate.tryCancelDutchAuction(auctionId, sellerId, expectedVersion)
}

private class HookedVickreyBidRepository(
    private val delegate: VickreyBidRepository,
    private val hooks: RepositoryHooks,
) : VickreyBidRepository {
    override fun findByAuctionIdAndBidderId(auctionId: Uuid, bidderId: Uuid): VickreyBid? =
        delegate.findByAuctionIdAndBidderId(auctionId, bidderId).also { hooks.afterBidRead() }
    override fun upsert(bid: VickreyBid) = delegate.upsert(bid)
    override fun findAllRevealedBidsByAuctionId(auctionId: Uuid): List<VickreyBid> =
        delegate.findAllRevealedBidsByAuctionId(auctionId).also { hooks.afterRevealedBidsRead() }
    override fun countCommitmentsByAuctionId(auctionId: Uuid): Long =
        delegate.countCommitmentsByAuctionId(auctionId).also { hooks.afterCommitmentCount() }
}

/**
 * One simulated request path (or application node) wired exactly like V0 production code:
 *
 * - HTTP writes run inside one Spring transaction, like the `@Transactional` methods of `AuctionController`.
 * - Settlement runs without an outer transaction, like `VickreySettlementScheduler`, so every repository
 *   call commits on its own.
 *
 * Each instance has its own [hooks], so a test can pause one path without affecting the other.
 * When the shared transactional use-case boundary (B02) is wired in, only this class needs to change.
 */
class AuctionOperations(
    auctionRepository: AuctionRepository,
    bidRepository: VickreyBidRepository,
    private val tx: TransactionTemplate,
) {
    val hooks = RepositoryHooks()

    private val auctions: AuctionRepository = HookedAuctionRepository(auctionRepository, hooks)
    private val bids: VickreyBidRepository = HookedVickreyBidRepository(bidRepository, hooks)
    private val vickreyService = VickreyAuctionService(auctions, bids)
    private val auctionService = AuctionService(auctions, vickreyService)
    private val dutchService = DutchAuctionService(auctions, DutchPriceCalculator())

    fun commitBid(auctionId: Uuid, bidderId: Uuid, blindHash: String, lockupDeposit: Long): VickreyBid =
        http { vickreyService.commitBid(auctionId, bidderId, blindHash, lockupDeposit) }

    fun revealBid(auctionId: Uuid, bidderId: Uuid, actualBid: Long, secretSalt: String): VickreyBid =
        http { vickreyService.revealBid(auctionId, bidderId, actualBid, secretSalt) }

    fun cancelAuction(auctionId: Uuid, sellerId: Uuid): Auction =
        http { auctionService.cancelAuction(auctionId, sellerId) }

    fun buyDutch(auctionId: Uuid, buyerId: Uuid): DutchAuction =
        http { dutchService.buyNow(auctionId, buyerId) }

    fun settleAsScheduler(auctionId: Uuid): SettlementResult = vickreyService.settleAuction(auctionId)

    private fun <T : Any> http(block: () -> T): T =
        checkNotNull(tx.execute { block() }) { "Transaction callback returned null" }
}
