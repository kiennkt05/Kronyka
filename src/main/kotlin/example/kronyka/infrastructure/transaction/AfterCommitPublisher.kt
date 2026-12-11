package example.kronyka.infrastructure.transaction

import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangePublisher
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * Hands an [AuctionChange] to the [AuctionChangePublisher] only after the current Spring transaction
 * commits, on the same thread and before the caller gets its result. A rolled-back transaction
 * publishes nothing.
 *
 * Delivery is best-effort, without retries: a publisher failure is logged with the change, counted in
 * `kronyka.auction.change.publish.failures` and swallowed, because the business state is already
 * committed and must not be reported as failed. A crash between commit and publication loses the
 * notification; consumers must bound staleness themselves (TTL). This is not an exactly-once or durable
 * delivery mechanism.
 */
class AfterCommitPublisher(private val publisher: AuctionChangePublisher, registry: MeterRegistry) {
    private val logger = LoggerFactory.getLogger(AfterCommitPublisher::class.java)
    private val failures: Counter = Counter.builder("kronyka.auction.change.publish.failures")
        .description("Committed auction changes the publisher failed to deliver")
        .register(registry)

    fun publishAfterCommit(change: AuctionChange) {
        check(TransactionSynchronizationManager.isSynchronizationActive()) {
            "Auction changes can only be published from inside a transaction"
        }
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() {
                try {
                    publisher.publish(change)
                } catch (ex: Exception) {
                    failures.increment()
                    logger.warn("Committed auction change {} could not be published: {}", change, ex.message, ex)
                }
            }
        })
    }

    /** Failed deliveries on this instance (for logs and tests). */
    fun failureCount(): Long = failures.count().toLong()
}
