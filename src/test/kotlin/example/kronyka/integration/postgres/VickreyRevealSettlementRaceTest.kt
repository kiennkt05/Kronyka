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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Invariant (B02/B03): a reveal accepted inside the reveal window must be included in settlement,
 * and no reveal may be accepted after the auction is settled.
 *
 * Uses the real clock: the reveal window closes 1.5 s after setup, while the reveal is paused.
 * Settlement runs like the V0 scheduler (no outer transaction).
 */
@PostgresRaceTest
class VickreyRevealSettlementRaceTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `settlement runs while an in-window reveal is paused`() {
        val seller = fixtures.user()
        val earlyBidder = fixtures.user()
        val lateRevealer = fixtures.user()
        val now = Clock.System.now()
        val revealEnd = now + 1500.milliseconds
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now - 10.minutes, revealEndTime = revealEnd)
        fixtures.revealedBid(auction.id, earlyBidder, amount = 150_000, salt = "x")
        fixtures.committedBid(auction.id, lateRevealer, amount = 300_000, salt = "y")

        val revealPath = newPath()
        val schedulerPath = newPath()
        val pause = Pause("reveal after reading the stored bid")
        revealPath.hooks.afterBidRead = pause::hold

        val outcome = Race.interleave(
            first = { revealPath.revealBid(auction.id, lateRevealer, actualBid = 300_000, secretSalt = "y") },
            pause = pause,
            beforeSecond = { Race.waitUntilAfter(revealEnd) },
            second = { schedulerPath.settleAsScheduler(auction.id) },
        )

        val final = fixtures.auction(auction.id)
        val stored = fixtures.bidsOf(auction.id).single { it.bidderId == lateRevealer }
        RaceEvidence.record(
            "reveal-vs-settlement",
            "reveal=${outcome.first.describe()}",
            "settle=${outcome.second.describe()}",
            "settleWaited=${outcome.secondWaitedForFirst}",
            "final.status=${final.status}",
            "final.winnerIsLateRevealer=${final.winnerId == lateRevealer}",
            "final.price=${final.finalPrice}",
            "lateBid.revealed=${stored.isRevealed}",
        )

        assertSoftly {
            final.status shouldBe AuctionStatus.SETTLED
            if (outcome.first.isSuccess) {
                withClue("an accepted reveal must be included in settlement (it is the highest bid)") {
                    final.winnerId shouldBe lateRevealer
                    final.finalPrice shouldBe 150_000L
                }
            } else {
                withClue("a rejected reveal must not be persisted as revealed") {
                    stored.isRevealed shouldBe false
                }
            }
        }
    }
}
