package example.kronyka.domain.event

import example.kronyka.domain.model.AuctionType
import kotlin.uuid.Uuid

/** Kind of committed auction write. `BID_COMMITTED` covers both a first commitment and a recommit. */
enum class AuctionChangeType {
    CREATED,
    CANCELLED,
    BID_COMMITTED,
    BID_REVEALED,
    DUTCH_PURCHASED,
    VICKREY_SETTLED,
}

/**
 * Notification that an auction write has been committed (B06 contract draft, to be agreed with Member 3).
 *
 * It carries only what a cache needs to invalidate an entry: no bid amounts, hashes, salts,
 * bidder identities or credentials. Changes that happen only because time passes (phase changes,
 * the falling Dutch price) are not writes and produce no notification.
 *
 * @property auctionVersion the stored auction version after the change, when the write knows it.
 * Vickrey writes do not change the version at V0; whether they should is an open team decision.
 */
data class AuctionChange(
    val auctionId: Uuid,
    val auctionType: AuctionType,
    val type: AuctionChangeType,
    val auctionVersion: Long?,
)

/** Outbound port: receives committed auction changes. Delivery is best-effort, never part of the business transaction. */
fun interface AuctionChangePublisher {
    fun publish(change: AuctionChange)
}
