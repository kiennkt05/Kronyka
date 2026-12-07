package example.kronyka.integration.postgres

import example.kronyka.integration.postgres.support.Pause
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.Race
import example.kronyka.integration.postgres.support.RaceEvidence
import example.kronyka.integration.postgres.support.RaceFixtures.Companion.blindHash
import example.kronyka.integration.postgres.support.describe
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.RepeatedTest
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Invariant (B02): a recommit that straddles the commit deadline must not overwrite a bid that was
 * revealed in the meantime; a recommit and a reveal of the old commitment cannot both be accepted.
 *
 * Uses the real clock: the commit window closes 1.5 s after setup, while the recommit is paused.
 */
@PostgresRaceTest
class VickreyRecommitRevealRaceTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `reveal lands while a recommit that started before the deadline is paused`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = Clock.System.now()
        val commitEnd = now + 1500.milliseconds
        val auction = fixtures.vickreyAuction(seller, commitEndTime = commitEnd, revealEndTime = now + 10.minutes)
        fixtures.committedBid(auction.id, bidder, amount = 200_000, salt = "s1", lockupDeposit = 300_000)

        val recommitPath = newPath()
        val revealPath = newPath()
        val pause = Pause("recommit after reading the stored bid")
        recommitPath.hooks.afterBidRead = pause::hold

        val outcome = Race.interleave(
            first = { recommitPath.commitBid(auction.id, bidder, blindHash(250_000, "s2"), 300_000) },
            pause = pause,
            beforeSecond = { Race.waitUntilAfter(commitEnd) },
            second = { revealPath.revealBid(auction.id, bidder, actualBid = 200_000, secretSalt = "s1") },
        )

        val persisted = fixtures.bidsOf(auction.id).single()
        RaceEvidence.record(
            "recommit-vs-reveal",
            "recommit=${outcome.first.describe()}",
            "reveal=${outcome.second.describe()}",
            "revealWaited=${outcome.secondWaitedForFirst}",
            "final.revealed=${persisted.isRevealed}",
            "final.actualBid=${persisted.actualBid}",
            "final.hashMatchesOldCommitment=${persisted.blindHash == blindHash(200_000, "s1")}",
        )

        assertSoftly {
            withClue("a recommit and a reveal of the previous commitment must not both be accepted") {
                (outcome.first.isSuccess && outcome.second.isSuccess) shouldBe false
            }
            if (outcome.second.isSuccess) {
                withClue("an accepted reveal must remain persisted") {
                    persisted.isRevealed shouldBe true
                    persisted.actualBid shouldBe 200_000L
                }
            }
        }
    }
}
