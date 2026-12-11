package example.kronyka.integration.postgres

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.DutchAuction
import example.kronyka.integration.postgres.support.Pause
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.Race
import example.kronyka.integration.postgres.support.RaceEvidence
import example.kronyka.integration.postgres.support.describe
import example.kronyka.integration.postgres.support.httpStatus
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.RepeatedTest
import kotlin.uuid.Uuid

/**
 * Dutch auctions already use a version-guarded conditional update. These tests check that it holds
 * on PostgreSQL when many independent connections (as from several application nodes) compete,
 * and record which HTTP status each losing caller would receive.
 *
 * "Multi-instance" is simulated with independent connections/transactions in one JVM; the
 * two-node deployment itself is exercised by the external B05 scripts.
 */
@PostgresRaceTest
class DutchMultiInstanceRaceTest : PostgresRaceTestBase() {

    private val buyerCount: Int = System.getenv("KRONYKA_PG_TEST_BUYERS")?.toIntOrNull() ?: 100

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `exactly one of many concurrent buyers wins`() {
        val seller = fixtures.user()
        val buyers = fixtures.users(buyerCount)
        val auction = fixtures.dutchAuction(seller)

        val results = Race.all(buyers.map { buyer -> { newPath().buyDutch(auction.id, buyer) } })

        val winners = buyers.zip(results).filter { (_, result) -> result.isSuccess }.map { it.first }
        val final = fixtures.auction(auction.id) as DutchAuction
        val failuresByStatus = results.mapNotNull { it.exceptionOrNull() }
            .groupingBy { "${it.httpStatus() ?: "unmapped"} ${it::class.simpleName}" }
            .eachCount()
        RaceEvidence.record(
            "dutch-$buyerCount-buyers",
            "successes=${winners.size}",
            "failures=$failuresByStatus",
            "final.status=${final.status}",
            "final.version=${final.version}",
            "final.price=${final.finalPrice}",
        )

        assertSoftly {
            winners.size shouldBe 1
            final.status shouldBe AuctionStatus.SOLD
            final.winnerId shouldBe winners.singleOrNull()
            final.version shouldBe 1L
            withClue("every losing buyer is an expected conflict (HTTP 409)") {
                failuresByStatus.keys.all { it.startsWith("409") } shouldBe true
            }
        }
    }

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `cancel lands while a purchase is paused after reading the auction`() {
        val seller = fixtures.user()
        val buyer = fixtures.user()
        val auction = fixtures.dutchAuction(seller)
        val buyPath = newPath()
        val cancelPath = newPath()
        val pause = Pause("buy after reading the auction")
        buyPath.hooks.afterAuctionRead = pause::hold

        val outcome = Race.interleave(
            first = { buyPath.buyDutch(auction.id, buyer) },
            pause = pause,
            second = { cancelPath.cancelAuction(auction.id, seller) },
        )

        assertOneLegalOutcome("dutch-cancel-during-buy", auction.id, buy = outcome.first, cancel = outcome.second)
    }

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `purchase lands while a cancel is paused after reading the auction`() {
        val seller = fixtures.user()
        val buyer = fixtures.user()
        val auction = fixtures.dutchAuction(seller)
        val cancelPath = newPath()
        val buyPath = newPath()
        val pause = Pause("cancel after reading the auction")
        cancelPath.hooks.afterAuctionRead = pause::hold

        val outcome = Race.interleave(
            first = { cancelPath.cancelAuction(auction.id, seller) },
            pause = pause,
            second = { buyPath.buyDutch(auction.id, buyer) },
        )

        assertOneLegalOutcome("dutch-buy-during-cancel", auction.id, buy = outcome.second, cancel = outcome.first)
    }

    @RepeatedTest(value = 10, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `purchase and cancel start at the same moment`() {
        val seller = fixtures.user()
        val buyer = fixtures.user()
        val auction = fixtures.dutchAuction(seller)

        val (buy, cancel) = Race.all(
            listOf(
                { newPath().buyDutch(auction.id, buyer) },
                { newPath().cancelAuction(auction.id, seller) },
            )
        )

        assertOneLegalOutcome("dutch-buy-cancel-free-race", auction.id, buy = buy, cancel = cancel)
    }

    private fun assertOneLegalOutcome(scenario: String, auctionId: Uuid, buy: Result<*>, cancel: Result<*>) {
        val final = fixtures.auction(auctionId) as DutchAuction
        RaceEvidence.record(
            scenario,
            "buy=${buy.describe()}",
            "cancel=${cancel.describe()}",
            "final.status=${final.status}",
            "final.winner=${final.winnerId}",
            "final.version=${final.version}",
        )

        assertSoftly {
            withClue("exactly one of purchase and cancel may succeed") {
                listOf(buy, cancel).count { it.isSuccess } shouldBe 1
            }
            if (buy.isSuccess) {
                final.status shouldBe AuctionStatus.SOLD
                withClue("current API contract (open team question): a seller who loses to a buyer gets 400") {
                    cancel.exceptionOrNull()?.httpStatus() shouldBe 400
                }
            }
            if (cancel.isSuccess) {
                final.status shouldBe AuctionStatus.CANCELLED
                final.winnerId shouldBe null
                withClue("a buyer who loses to a cancel gets 409 Conflict") {
                    buy.exceptionOrNull()?.httpStatus() shouldBe 409
                }
            }
            final.version shouldBe 1L
        }
    }
}
