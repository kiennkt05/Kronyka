package example.kronyka.integration.postgres

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.integration.postgres.support.Pause
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.Race
import example.kronyka.integration.postgres.support.RaceEvidence
import example.kronyka.integration.postgres.support.describe
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.RepeatedTest
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * Invariant (B03): when several settlement workers (one per application node) pick the same expired
 * auction, exactly one committed settlement transition happens; the others are safe no-ops or
 * reported as already settled, and the result is never overwritten.
 */
@PostgresRaceTest
class ConcurrentSettlementTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 5, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `second worker settles while the first worker is paused after reading the auction`() {
        val (auctionId, expectedWinner) = expiredAuctionWithTwoRevealedBids()
        val worker1 = newPath()
        val worker2 = newPath()
        val pause = Pause("worker 1 after reading the auction")
        worker1.hooks.afterAuctionRead = pause::hold

        val outcome = Race.interleave(
            first = { worker1.settleAsScheduler(auctionId) },
            pause = pause,
            second = { worker2.settleAsScheduler(auctionId) },
        )

        val final = fixtures.auction(auctionId)
        RaceEvidence.record(
            "two-workers-interleaved",
            "worker1=${outcome.first.describe()}",
            "worker2=${outcome.second.describe()}",
            "worker2Waited=${outcome.secondWaitedForFirst}",
            "final.status=${final.status}",
            "final.version=${final.version}",
        )

        assertSoftly {
            withClue("exactly one worker may commit the settlement transition") {
                listOf(outcome.first, outcome.second).count { it.isSuccess } shouldBe 1
            }
            final.status shouldBe AuctionStatus.SETTLED
            final.winnerId shouldBe expectedWinner
            final.finalPrice shouldBe 150_000L
        }
    }

    @RepeatedTest(value = 5, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `four workers start settling the same auction at once`() {
        val (auctionId, expectedWinner) = expiredAuctionWithTwoRevealedBids()
        val workers = List(4) { newPath() }

        val results = Race.all(workers.map { worker -> { worker.settleAsScheduler(auctionId) } })

        val final = fixtures.auction(auctionId)
        RaceEvidence.record(
            "four-workers-free-race",
            "successes=${results.count { it.isSuccess }}",
            "results=${results.map { it.describe() }}",
            "final.status=${final.status}",
        )

        assertSoftly {
            withClue("exactly one worker may commit the settlement transition") {
                results.count { it.isSuccess } shouldBe 1
            }
            final.status shouldBe AuctionStatus.SETTLED
            final.winnerId shouldBe expectedWinner
        }
    }

    private fun expiredAuctionWithTwoRevealedBids(): Pair<Uuid, Uuid> {
        val seller = fixtures.user()
        val (low, high) = fixtures.users(2)
        val now = Clock.System.now()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now - 20.minutes, revealEndTime = now - 10.minutes)
        fixtures.revealedBid(auction.id, low, amount = 150_000, salt = "low")
        fixtures.revealedBid(auction.id, high, amount = 300_000, salt = "high")
        return auction.id to high
    }
}
