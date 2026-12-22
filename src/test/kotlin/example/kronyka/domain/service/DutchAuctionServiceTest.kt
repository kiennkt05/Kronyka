package example.kronyka.domain.service

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.DutchPurchaseConflictException
import example.kronyka.domain.model.InvalidAuctionStateException
import example.kronyka.domain.repository.FakeAuctionRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class DutchAuctionServiceTest : FunSpec({
    val sellerId = Uuid.random()
    val buyerA = Uuid.random()
    val buyerB = Uuid.random()
    val startTime = Instant.parse("2026-10-27T10:00:00Z")
    val endTime = startTime + 2.hours

    class Fixture(purchaseTime: Instant = startTime) {
        val repository = FakeAuctionRepository()
        val service = DutchAuctionService(repository, DutchPriceCalculator(), object : Clock {
            override fun now() = purchaseTime
        })
        val auction = service.createDutchAuction(
            sellerId = sellerId,
            title = "Dutch Auction Test",
            startPrice = 10_000_000L,
            floorPrice = 5_000_000L,
            stepDecrement = 500_000L,
            stepIntervalSeconds = 60L,
            startTime = startTime,
            endTime = endTime,
        )
    }

    test("create auction saves correct initial data") {
        with(Fixture()) {
            auction.status shouldBe AuctionStatus.ACTIVE
            auction.version shouldBe 0L
            auction.winnerId shouldBe null
            auction.finalPrice shouldBe null
            repository.findById(auction.id) shouldBe auction
        }
    }

    test("get current price decreases correctly") {
        with(Fixture()) {
            service.getCurrentPrice(auction.id, startTime + 180.seconds) shouldBe 8_500_000L
        }
    }

    test("buy now saves correct final price") {
        with(Fixture(startTime + 180.seconds)) {
            val result = service.buyNow(auction.id, buyerA)
            result.finalPrice shouldBe 8_500_000L
            result.status shouldBe AuctionStatus.SOLD
            result.winnerId shouldBe buyerA
            result.version shouldBe 1L
            repository.findById(auction.id) shouldBe result
        }
    }

    test("buy at exact step boundary uses new price") {
        with(Fixture(startTime + 60.seconds)) {
            val result = service.buyNow(auction.id, buyerA)
            result.finalPrice shouldBe 9_500_000L
            result.status shouldBe AuctionStatus.SOLD
        }
    }

    test("second buyer cannot purchase sold auction") {
        with(Fixture(startTime + 120.seconds)) {
            service.buyNow(auction.id, buyerA)
            shouldThrow<DutchPurchaseConflictException> { service.buyNow(auction.id, buyerB) }

            val saved = repository.findById(auction.id) as DutchAuction
            saved.winnerId shouldBe buyerA
            saved.finalPrice shouldBe 9_000_000L
            saved.version shouldBe 1L
        }
    }

    test("seller cannot buy own auction") {
        with(Fixture(startTime + 60.seconds)) {
            shouldThrow<InvalidAuctionStateException> { service.buyNow(auction.id, sellerId) }
        }
    }

    test("cannot buy before auction starts") {
        with(Fixture(startTime - 1.seconds)) {
            shouldThrow<InvalidAuctionStateException> { service.buyNow(auction.id, buyerA) }
        }
    }

    test("can buy exactly at the start") {
        with(Fixture(startTime)) {
            service.buyNow(auction.id, buyerA).finalPrice shouldBe auction.startPrice
        }
    }

    test("cannot buy exactly at the deadline") {
        with(Fixture(endTime)) {
            shouldThrow<InvalidAuctionStateException> { service.buyNow(auction.id, buyerA) }
            repository.findById(auction.id) shouldBe auction
        }
    }

    test("cannot buy after auction expires") {
        with(Fixture(startTime + 3.hours)) {
            shouldThrow<InvalidAuctionStateException> { service.buyNow(auction.id, buyerA) }
        }
    }

    test("cannot buy cancelled auction") {
        with(Fixture(startTime + 60.seconds)) {
            repository.tryCancelDutchAuction(auction.id, sellerId, expectedVersion = 0L) shouldBe true
            shouldThrow<InvalidAuctionStateException> { service.buyNow(auction.id, buyerA) }
        }
    }
})
