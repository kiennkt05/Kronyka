package example.kronyka.infrastructure.transaction

import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangePublisher
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * Hands an [AuctionChange] to the [AuctionChangePublisher] only after the current Spring transaction
 * commits. A rolled-back transaction publishes nothing.
 *
 * Delivery is best-effort: a publisher failure is logged and swallowed, because the business state is
 * already committed and must not be reported as failed. A crash between commit and publication loses
 * the notification; consumers must bound staleness themselves (TTL, version checks). This is not an
 * exactly-once or durable delivery mechanism.
 */
class AfterCommitPublisher(private val publisher: AuctionChangePublisher) {
    private val logger = LoggerFactory.getLogger(AfterCommitPublisher::class.java)

    fun publishAfterCommit(change: AuctionChange) {
        check(TransactionSynchronizationManager.isSynchronizationActive()) {
            "Auction changes can only be published from inside a transaction"
        }
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() {
                try {
                    publisher.publish(change)
                } catch (ex: Exception) {
                    logger.warn("Committed auction change {} could not be published: {}", change, ex.message, ex)
                }
            }
        })
    }
}
