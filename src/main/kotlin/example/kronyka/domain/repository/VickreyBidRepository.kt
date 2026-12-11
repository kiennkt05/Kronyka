package example.kronyka.domain.repository

import example.kronyka.domain.model.VickreyBid
import kotlin.uuid.Uuid

interface VickreyBidRepository {
    fun findByAuctionIdAndBidderId(auctionId: Uuid, bidderId: Uuid): VickreyBid?

    /**
     * Reads the bid and keeps an exclusive row lock on it until the caller's transaction ends, so a
     * recommit and a reveal of the same bidder are serialized. Take the auction lock first.
     * Must be called inside a transaction.
     */
    fun findByAuctionIdAndBidderIdForUpdate(auctionId: Uuid, bidderId: Uuid): VickreyBid?
    fun upsert(bid: VickreyBid)
    fun findAllRevealedBidsByAuctionId(auctionId: Uuid): List<VickreyBid>
    fun countCommitmentsByAuctionId(auctionId: Uuid): Long
}