@file:OptIn(ExperimentalUuidApi::class)

package example.kronyka.domain.service

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.model.SettlementResult
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.model.VickreyBid
import example.kronyka.domain.repository.FakeAuctionRepository
import example.kronyka.domain.repository.FakeVickreyBidRepository
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

class VickreySettleIfDueSpec : FunSpec({
    val now = Instant.parse("2026-12-09T10:00:00Z")
    val fixedClock = object : Clock {
        override fun now(): Instant = now
    }

    fun auction(status: AuctionStatus = AuctionStatus.COMMIT, revealEnd: Instant = now - 5.minutes, winnerId: Uuid? = null) =
        VickreyAuction(
            id = Uuid.generateV7(),
            sellerId = Uuid.generateV7(),
            title = "Item",
            status = status,
            startTime = now - 3.hours,
            endTime = revealEnd,
            winnerId = winnerId,
            finalPrice = winnerId?.let { 120_000L },
            version = 0L,
            createdAt = now - 3.hours,
            reservePrice = 100_000L,
            commitEndTime = now - 1.hours,
            revealEndTime = revealEnd,
        )

    fun revealedBid(auctionId: Uuid, amount: Long, id: Uuid = Uuid.generateV7(), createdAt: Instant = now - 2.hours) =
        VickreyBid(
            id = id,
            auctionId = auctionId,
            bidderId = Uuid.generateV7(),
            blindHash = "hash",
            lockupDeposit = amount,
            actualBid = amount,
            isRevealed = true,
            createdAt = createdAt,
            revealedAt = now - 30.minutes,
        )

    fun setup(vararg auctions: VickreyAuction): Triple<VickreyAuctionService, FakeAuctionRepository, FakeVickreyBidRepository> {
        val auctionRepository = FakeAuctionRepository()
        val bidRepository = FakeVickreyBidRepository()
        auctions.forEach(auctionRepository::save)
        return Triple(VickreyAuctionService(auctionRepository, bidRepository, fixedClock), auctionRepository, bidRepository)
    }

    test("a due auction is settled and the lag runs from the reveal deadline") {
        val due = auction()
        val (service, auctions, bids) = setup(due)
        val high = revealedBid(due.id, 300_000).also(bids::upsert)
        revealedBid(due.id, 150_000).also(bids::upsert)

        val attempt = service.settleIfDue(due.id).shouldBeInstanceOf<SettlementAttempt.Settled>()

        attempt.lag shouldBe 5.minutes
        attempt.result shouldBe SettlementResult(high.bidderId, due.id, 150_000L, attempt.result.secondBidderId)
        auctions.findById(due.id)?.status shouldBe AuctionStatus.SETTLED
    }

    test("an already settled auction is a no-op that reports the stored result") {
        val winner = Uuid.generateV7()
        val settled = auction(status = AuctionStatus.SETTLED, winnerId = winner)
        val (service, auctions, _) = setup(settled)

        service.settleIfDue(settled.id) shouldBe
            SettlementAttempt.AlreadySettled(SettlementResult(winner, settled.id, 120_000L, null))
        auctions.findById(settled.id) shouldBe settled
    }

    test("a cancelled auction is a no-op") {
        val cancelled = auction(status = AuctionStatus.CANCELLED)
        val (service, auctions, _) = setup(cancelled)

        service.settleIfDue(cancelled.id) shouldBe SettlementAttempt.AlreadyCancelled(cancelled.id)
        auctions.findById(cancelled.id) shouldBe cancelled
    }

    test("an auction whose reveal phase has not ended is not due") {
        val open = auction(revealEnd = now + 1.minutes)
        val (service, auctions, _) = setup(open)

        service.settleIfDue(open.id) shouldBe SettlementAttempt.NotDue(open.id, now + 1.minutes)
        auctions.findById(open.id) shouldBe open
    }

    test("equal bids committed at the same instant always resolve to the same winner") {
        val due = auction()
        val sameTime = now - 2.hours
        val first = revealedBid(due.id, 200_000, id = Uuid.parse("01900000-0000-7000-8000-000000000001"), createdAt = sameTime)
        val second = revealedBid(due.id, 200_000, id = Uuid.parse("01900000-0000-7000-8000-000000000002"), createdAt = sameTime)

        listOf(listOf(first, second), listOf(second, first)).forEach { order ->
            val result = calculateSettlement(reservePrice = 100_000L, auctionId = due.id, revealedBids = order)
            result.winnerId shouldBe first.bidderId
            result.secondBidderId shouldBe second.bidderId
            result.finalPrice shouldBe 200_000L
        }
    }
})
