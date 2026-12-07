package example.kronyka.infrastructure.event

import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangePublisher
import org.slf4j.LoggerFactory

/**
 * Default [AuctionChangePublisher] until the cache invalidator (Member 3, V3) is plugged in: it only
 * logs committed changes at debug level. It is the single integration point for that invalidator.
 */
class LoggingAuctionChangePublisher : AuctionChangePublisher {
    private val logger = LoggerFactory.getLogger(LoggingAuctionChangePublisher::class.java)

    override fun publish(change: AuctionChange) {
        logger.debug("Committed auction change: {}", change)
    }
}
