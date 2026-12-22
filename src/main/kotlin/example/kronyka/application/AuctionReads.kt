package example.kronyka.application

import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.AuctionType
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.service.AuctionService
import example.kronyka.domain.service.VickreyAuctionService
import kotlin.uuid.Uuid

class DetailReadBusy : RuntimeException("Auction detail read capacity exhausted")

interface TerminalAuctionCache {
    fun read(id: Uuid, load: () -> Auction): Auction
    fun invalidate(id: Uuid)
}

data class AuctionDetail(val auction: Auction, val commitments: Long?)

class AuctionReads(
    private val auctions: AuctionService,
    private val vickrey: VickreyAuctionService,
    private val prices: DutchPriceReader,
    private val terminal: TerminalAuctionCache? = null
) {
    fun page(type: AuctionType?, status: AuctionStatus?, page: Int, size: Int) =
        auctions.getAuctions(type, status, page, size)

    fun detail(id: Uuid): AuctionDetail {
        val auction = terminal?.read(id) { auctions.getAuction(id) } ?: auctions.getAuction(id)
        val count = if (auction is VickreyAuction) vickrey.getCommitmentCount(id) else null
        return AuctionDetail(auction, count)
    }

    fun price(id: Uuid) = prices.price(id)
}
