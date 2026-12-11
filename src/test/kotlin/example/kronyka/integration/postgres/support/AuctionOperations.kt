package example.kronyka.integration.postgres.support

import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionPage
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.AuctionType
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.model.SettlementBacklog
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.model.VickreyBid
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import example.kronyka.domain.service.AuctionUseCases
import example.kronyka.infrastructure.persistence.ExposedAuctionRepository
import example.kronyka.infrastructure.persistence.ExposedVickreyBidRepository
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Pause points inside one operation. Each hook runs on the operation's own thread, right after the named
 * repository call returns:
 *
 * - after a read: the row is already locked if the call locks it;
 * - after a write: the change is written but not yet committed.
 *
 * The repositories are shared Spring beans, so [AuctionOperations] binds its hooks to the calling thread
 * only for the duration of one operation. A test therefore pauses exactly the operation it chose.
 */
class RepositoryHooks {
    @Volatile var afterAuctionRead: () -> Unit = {}
    @Volatile var afterBidRead: () -> Unit = {}
    @Volatile var afterCommitmentCount: () -> Unit = {}
    @Volatile var afterRevealedBidsRead: () -> Unit = {}
    @Volatile var afterAuctionWrite: () -> Unit = {}
    @Volatile var afterBidWrite: () -> Unit = {}

    companion object {
        private val bound = ThreadLocal<RepositoryHooks?>()

        fun current(): RepositoryHooks? = bound.get()

        fun <T> boundTo(hooks: RepositoryHooks, block: () -> T): T {
            bound.set(hooks)
            try {
                return block()
            } finally {
                bound.remove()
            }
        }
    }
}

private inline fun hook(select: RepositoryHooks.() -> (() -> Unit)) {
    RepositoryHooks.current()?.select()?.invoke()
}

/**
 * Wraps the production repository and fires the hooks of the current thread.
 *
 * Every port method is overridden explicitly (no interface delegation): when a port gains a method,
 * this class stops compiling, so a new read or write cannot silently bypass the pause points.
 */
class HookedAuctionRepository(private val delegate: AuctionRepository) : AuctionRepository {
    override fun findById(id: Uuid): Auction? = delegate.findById(id).also { hook { afterAuctionRead } }

    override fun findByIdForShare(id: Uuid): Auction? = delegate.findByIdForShare(id).also { hook { afterAuctionRead } }

    override fun findByIdForUpdate(id: Uuid): Auction? = delegate.findByIdForUpdate(id).also { hook { afterAuctionRead } }

    override fun findAll(type: AuctionType?, status: AuctionStatus?, offset: Long, limit: Int): AuctionPage =
        delegate.findAll(type, status, offset, limit)

    override fun save(auction: Auction) = delegate.save(auction).also { hook { afterAuctionWrite } }

    override fun findExpiredUnsettledVickreyAuctions(beforeTime: Instant, limit: Int): List<VickreyAuction> =
        delegate.findExpiredUnsettledVickreyAuctions(beforeTime, limit)

    override fun findSettlementBacklog(beforeTime: Instant): SettlementBacklog = delegate.findSettlementBacklog(beforeTime)

    override fun tryCompleteDutchPurchase(
        auctionId: Uuid,
        buyerId: Uuid,
        expectedVersion: Long,
        finalPrice: Long,
        now: Instant,
    ): Boolean = delegate.tryCompleteDutchPurchase(auctionId, buyerId, expectedVersion, finalPrice, now)
        .also { hook { afterAuctionWrite } }

    override fun tryCancelDutchAuction(auctionId: Uuid, sellerId: Uuid, expectedVersion: Long): Boolean =
        delegate.tryCancelDutchAuction(auctionId, sellerId, expectedVersion).also { hook { afterAuctionWrite } }
}

/** See [HookedAuctionRepository]. */
class HookedVickreyBidRepository(private val delegate: VickreyBidRepository) : VickreyBidRepository {
    override fun findByAuctionIdAndBidderId(auctionId: Uuid, bidderId: Uuid): VickreyBid? =
        delegate.findByAuctionIdAndBidderId(auctionId, bidderId).also { hook { afterBidRead } }

    override fun findByAuctionIdAndBidderIdForUpdate(auctionId: Uuid, bidderId: Uuid): VickreyBid? =
        delegate.findByAuctionIdAndBidderIdForUpdate(auctionId, bidderId).also { hook { afterBidRead } }

    override fun upsert(bid: VickreyBid) = delegate.upsert(bid).also { hook { afterBidWrite } }

    override fun findAllRevealedBidsByAuctionId(auctionId: Uuid): List<VickreyBid> =
        delegate.findAllRevealedBidsByAuctionId(auctionId).also { hook { afterRevealedBidsRead } }

    override fun countCommitmentsByAuctionId(auctionId: Uuid): Long =
        delegate.countCommitmentsByAuctionId(auctionId).also { hook { afterCommitmentCount } }
}

/**
 * Makes the application's own beans (services, configuration) use the hooked repositories, so the
 * race suite exercises the real wiring instead of objects built by hand.
 */
@TestConfiguration(proxyBeanMethods = false)
class HookedRepositoriesConfiguration {
    @Bean
    @Primary
    fun hookedAuctionRepository(delegate: ExposedAuctionRepository): AuctionRepository = HookedAuctionRepository(delegate)

    @Bean
    @Primary
    fun hookedVickreyBidRepository(delegate: ExposedVickreyBidRepository): VickreyBidRepository =
        HookedVickreyBidRepository(delegate)
}

/**
 * One request path (or application node). It calls the application's [AuctionUseCases] bean, the single
 * transactional boundary that `AuctionController` and `VickreySettlementScheduler` call for every write
 * (ADR-003). That both entry points really delegate to it is checked by `AuctionWriteWiringTest`.
 *
 * Each instance has its own [hooks], so a test can pause one path without affecting the other.
 */
class AuctionOperations(private val useCases: AuctionUseCases) {
    val hooks = RepositoryHooks()

    fun commitBid(auctionId: Uuid, bidderId: Uuid, blindHash: String, lockupDeposit: Long): VickreyBid =
        RepositoryHooks.boundTo(hooks) { useCases.commitBid(auctionId, bidderId, blindHash, lockupDeposit) }

    fun revealBid(auctionId: Uuid, bidderId: Uuid, actualBid: Long, secretSalt: String): VickreyBid =
        RepositoryHooks.boundTo(hooks) { useCases.revealBid(auctionId, bidderId, actualBid, secretSalt) }

    fun cancelAuction(auctionId: Uuid, sellerId: Uuid): Auction =
        RepositoryHooks.boundTo(hooks) { useCases.cancelAuction(auctionId, sellerId) }

    fun buyDutch(auctionId: Uuid, buyerId: Uuid): DutchAuction =
        RepositoryHooks.boundTo(hooks) { useCases.buyDutchAuction(auctionId, buyerId) }

    fun settleAsScheduler(auctionId: Uuid): SettlementAttempt =
        RepositoryHooks.boundTo(hooks) { useCases.settleVickreyAuction(auctionId) }
}
