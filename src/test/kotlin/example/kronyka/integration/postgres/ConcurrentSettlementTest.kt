package example.kronyka.integration.postgres

import example.kronyka.domain.model.AuctionException
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.SettlementAttempt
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
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * Invariant (B03): when several settlement workers (one per application node) pick the same expired
 * auction, exactly one committed settlement transition happens; the others are safe no-ops or
 * reported as already settled, and the result is never overwritten.
 */
@PostgresRaceTest
class ConcurrentSettlementTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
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
            "terminalWrites=${terminalWrites(auctionId).size}",
        )


        assertSettledOnce(auctionId, expectedWinner, listOf(outcome.first, outcome.second))
    }

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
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
            "terminalWrites=${terminalWrites(auctionId).size}",
        )

        assertSettledOnce(auctionId, expectedWinner, results)
    }

    /**
     * The settlement must be written exactly once (read from the database), with the right winner.
     * A losing worker may either fail with a domain error ("already settled") or return the stored
     * result without writing; both are safe. Any other failure is a defect.
     */
    private fun assertSettledOnce(auctionId: Uuid, expectedWinner: Uuid, results: List<Result<*>>) {
        val final = fixtures.auction(auctionId)
        val writes = terminalWrites(auctionId)
        assertSoftly {
            withClue("the settlement must be committed exactly once; writes=$writes") { writes.size shouldBe 1 }
            final.status shouldBe AuctionStatus.SETTLED
            final.winnerId shouldBe expectedWinner
            final.finalPrice shouldBe 150_000L
            withClue("exactly one worker must report that it wrote the settlement") {
                results.count { it.getOrNull() is SettlementAttempt.Settled } shouldBe 1
            }
            results.mapNotNull { it.exceptionOrNull() }.forEach { failure ->
                withClue("a losing worker may only fail with a domain error, got ${failure::class.simpleName}: ${failure.message}") {
                    (failure is AuctionException) shouldBe true
                }
            }
        }
    }

    private fun expiredAuctionWithTwoRevealedBids(): Pair<Uuid, Uuid> {
        val seller = fixtures.user()
        val (low, high) = fixtures.users(2)
        val now = dbNow()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now - 20.minutes, revealEndTime = now - 10.minutes)
        fixtures.revealedBid(auction.id, low, amount = 150_000, salt = "low")
        fixtures.revealedBid(auction.id, high, amount = 300_000, salt = "high")
        return auction.id to high
    }
}
