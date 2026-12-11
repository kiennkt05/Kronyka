package example.kronyka.domain.event

import kotlin.uuid.Uuid

/** Kind of committed auction write. `BID_COMMITTED` covers both a first commitment and a recommit. */
enum class AuctionChangeType {
    AUCTION_CREATED,
    AUCTION_CANCELLED,
    BID_COMMITTED,
    BID_REVEALED,
    DUTCH_PURCHASED,
    VICKREY_SETTLED,
}

/**
 * Notification that an auction write has been committed (B06 contract agreed with Member 3, see
 * `docs/phase2/02-reliability/NOTIFICATION-CONTRACT.md`).
 *
 * It carries only what a cache needs to invalidate an entry: no bid amounts, hashes, salts, bidder
 * identities or credentials, and no revision. Changes that happen only because time passes (phase
 * changes, the falling Dutch price) are not writes and produce no notification.
 */
data class AuctionChange(
    val auctionId: Uuid,
    val changeType: AuctionChangeType,
)

/** Outbound port: receives committed auction changes. Delivery is best-effort, never part of the business transaction. */
fun interface AuctionChangePublisher {
    fun publish(change: AuctionChange)
}
