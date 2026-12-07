package example.kronyka.domain.event

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Test double for [AuctionChangePublisher]: records every published change in order.
 * Usable by any test that needs to observe committed-change notifications (including the cache work).
 *
 * @param onPublish optional extra behaviour per change, e.g. a visibility probe or a simulated failure.
 */
class RecordingAuctionChangePublisher(
    private val onPublish: (AuctionChange) -> Unit = {},
) : AuctionChangePublisher {
    private val recorded = CopyOnWriteArrayList<AuctionChange>()

    val changes: List<AuctionChange> get() = recorded.toList()

    override fun publish(change: AuctionChange) {
        recorded += change
        onPublish(change)
    }
}
