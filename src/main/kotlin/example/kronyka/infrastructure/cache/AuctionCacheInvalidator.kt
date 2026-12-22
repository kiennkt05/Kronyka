package example.kronyka.infrastructure.cache

import example.kronyka.application.TerminalAuctionCache
import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangePublisher
import example.kronyka.domain.event.AuctionChangeType
import io.micrometer.core.instrument.MeterRegistry

class AuctionCacheInvalidator(
    private val terminal: TerminalAuctionCache?,
    private val metrics: MeterRegistry
) : AuctionChangePublisher {
    override fun publish(change: AuctionChange) {
        metrics.counter("kronyka.cache.committed", "change", change.changeType.name).increment()
        // No event changes immutable price inputs. Counts, live details, lists and misses stay uncached.
        when (change.changeType) {
            AuctionChangeType.AUCTION_CREATED,
            AuctionChangeType.BID_COMMITTED,
            AuctionChangeType.BID_REVEALED -> Unit
            AuctionChangeType.DUTCH_PURCHASED,
            AuctionChangeType.VICKREY_SETTLED,
            AuctionChangeType.AUCTION_CANCELLED -> terminal?.invalidate(change.auctionId)
        }
    }
}
