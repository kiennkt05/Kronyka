package example.kronyka.integration.postgres

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.integration.postgres.support.Pause
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.Race
import example.kronyka.integration.postgres.support.RaceEvidence
import example.kronyka.integration.postgres.support.RaceFixtures.Companion.blindHash
import example.kronyka.integration.postgres.support.describe
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.RepeatedTest
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Invariant (B02): cancellation cannot succeed if an accepted commitment exists, and a successful
 * cancellation cannot be followed by an accepted commitment.
 */
@PostgresRaceTest
class VickreyCommitCancelRaceTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 5, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `commit lands while cancel is between its commitment count and its write`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = Clock.System.now()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now + 10.minutes, revealEndTime = now + 20.minutes)

        val cancelPath = newPath()
        val commitPath = newPath()
        val pause = Pause("cancel after commitment count")
        cancelPath.hooks.afterCommitmentCount = pause::hold

        val outcome = Race.interleave(
            first = { cancelPath.cancelAuction(auction.id, seller) },
            pause = pause,
            second = { commitPath.commitBid(auction.id, bidder, blindHash(150_000, "salt"), 150_000) },
        )

        assertInvariant("commit-during-cancel", auction.id, cancelSucceeded = outcome.first.isSuccess, commitSucceeded = outcome.second.isSuccess) {
            listOf("cancel=${outcome.first.describe()}", "commit=${outcome.second.describe()}", "commitWaited=${outcome.secondWaitedForFirst}")
        }
    }

    @RepeatedTest(value = 5, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `cancel lands while commit is between its phase check and its write`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = Clock.System.now()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now + 10.minutes, revealEndTime = now + 20.minutes)

        val commitPath = newPath()
        val cancelPath = newPath()
        val pause = Pause("commit after bid lookup")
        commitPath.hooks.afterBidRead = pause::hold

        val outcome = Race.interleave(
            first = { commitPath.commitBid(auction.id, bidder, blindHash(150_000, "salt"), 150_000) },
            pause = pause,
            second = { cancelPath.cancelAuction(auction.id, seller) },
        )

        assertInvariant("cancel-during-commit", auction.id, cancelSucceeded = outcome.second.isSuccess, commitSucceeded = outcome.first.isSuccess) {
            listOf("commit=${outcome.first.describe()}", "cancel=${outcome.second.describe()}", "cancelWaited=${outcome.secondWaitedForFirst}")
        }
    }

    private fun assertInvariant(
        scenario: String,
        auctionId: kotlin.uuid.Uuid,
        cancelSucceeded: Boolean,
        commitSucceeded: Boolean,
        facts: () -> List<String>,
    ) {
        val final = fixtures.auction(auctionId)
        val bids = fixtures.bidsOf(auctionId)
        RaceEvidence.record(scenario, *facts().toTypedArray(), "final.status=${final.status}", "final.bids=${bids.size}")

        assertSoftly {
            withClue("cancel and commit must not both succeed") {
                (cancelSucceeded && commitSucceeded) shouldBe false
            }
            if (final.status == AuctionStatus.CANCELLED) {
                withClue("a cancelled Vickrey auction must not hold an accepted commitment") {
                    bids.shouldBeEmpty()
                }
            }
        }
    }
}
