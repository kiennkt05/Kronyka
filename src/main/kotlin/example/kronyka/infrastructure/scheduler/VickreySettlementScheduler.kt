package example.kronyka.infrastructure.scheduler

import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.service.AuctionUseCases
import example.kronyka.infrastructure.time.DatabaseTimeSource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Settles Vickrey auctions whose reveal phase has ended (B03, ADR-004).
 *
 * - Due auctions are selected with the database clock, so every node agrees on what is due.
 * - Each auction is settled through [AuctionUseCases] in its own short transaction with the auction row
 *   locked, so a settlement never interleaves with a cancel, a late reveal or another worker.
 * - Repeating work is safe: an auction another worker (or a cancel) already finished is a no-op, counted
 *   as such, not an error. Several instances may therefore run this scheduler at the same time.
 * - A failed auction stays due and is retried on the next run; failures never stop the batch.
 */
@Component
@ConditionalOnProperty(
    prefix = "kronyka.auction.settlement",
    name = ["enabled"],
    havingValue = "true",
    matchIfMissing = true
)
class VickreySettlementScheduler(
    private val auctionRepository: AuctionRepository,
    private val auctionUseCases: AuctionUseCases,
    private val metrics: SettlementMetrics,
    private val databaseTime: DatabaseTimeSource,
    @Value("\${kronyka.auction.settlement.batch-size:50}") private val batchSize: Int
) {
    private val logger = LoggerFactory.getLogger(VickreySettlementScheduler::class.java)

    /** Auctions whose last attempt on this instance failed; their next attempt counts as a retry. */
    private val failedLastRun: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    @Scheduled(fixedDelayString = "\${kronyka.auction.settlement.fixed-delay-ms:5000}")
    fun settleExpiredAuctions() {
        val now = databaseTime.now()
        metrics.backlogObserved(auctionRepository.findSettlementBacklog(now), now)
        val dueAuctions = auctionRepository.findExpiredUnsettledVickreyAuctions(beforeTime = now, limit = batchSize)
        // Forget failures of auctions that are no longer due (settled or cancelled elsewhere).
        failedLastRun.retainAll(dueAuctions.map { it.id }.toSet())

        if (dueAuctions.isEmpty()) {
            return
        }

        logger.info("Found {} expired Vickrey auction(s) to settle", dueAuctions.size)
        dueAuctions.forEach { settle(it.id) }
    }

    private fun settle(auctionId: Uuid) {
        if (auctionId in failedLastRun) metrics.retried()
        try {
            val attempt = auctionUseCases.settleVickreyAuction(auctionId)
            failedLastRun.remove(auctionId)
            metrics.attempted(attempt)
            when (attempt) {
                is SettlementAttempt.Settled -> logger.info(
                    "Settled Vickrey auction {}: winner={}, finalPrice={}, secondBidder={}, lag={}",
                    auctionId,
                    attempt.result.winnerId,
                    attempt.result.finalPrice,
                    attempt.result.secondBidderId,
                    attempt.lag,
                )
                else -> logger.debug("Vickrey auction {} needed no settlement: {}", auctionId, attempt)
            }
        } catch (ex: Exception) {
            failedLastRun.add(auctionId)
            metrics.failed()
            logger.error("Failed to settle Vickrey auction {} (retried on the next run): {}", auctionId, ex.message, ex)
        }
    }
}
