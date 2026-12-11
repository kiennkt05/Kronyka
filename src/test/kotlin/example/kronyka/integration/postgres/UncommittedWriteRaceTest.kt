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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Races where the first operation has already written its change but has not committed yet.
 *
 * Under read committed, the other operation cannot see an uncommitted write. A fix that only checks
 * again right before writing (without a lock) still lets both operations through here, so these tests
 * separate such a partial fix from a fix that serializes the two operations on the auction row.
 */
@PostgresRaceTest
class UncommittedWriteRaceTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `cancel runs while a commitment is written but not committed`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = dbNow()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now + 10.minutes, revealEndTime = now + 20.minutes)
        val commitPath = newPath()
        val cancelPath = newPath()
        val pause = Pause("commit after writing the bid")
        commitPath.hooks.afterBidWrite = pause::hold

        val outcome = Race.interleave(
            first = { commitPath.commitBid(auction.id, bidder, blindHash(150_000, "salt"), 150_000) },
            pause = pause,
            second = { cancelPath.cancelAuction(auction.id, seller) },
        )

        val final = fixtures.auction(auction.id)
        val bids = fixtures.bidsOf(auction.id)
        RaceEvidence.record(
            "cancel-during-uncommitted-commit",
            "commit=${outcome.first.describe()}",
            "cancel=${outcome.second.describe()}",
            "cancelWaited=${outcome.secondWaitedForFirst}",
            "final.status=${final.status}",
            "final.bids=${bids.size}",
        )
        assertSoftly {
            withClue("cancel and commit must not both succeed") {
                (outcome.first.isSuccess && outcome.second.isSuccess) shouldBe false
            }
            if (final.status == AuctionStatus.CANCELLED) {
                withClue("a cancelled Vickrey auction must not hold an accepted commitment") { bids.shouldBeEmpty() }
            }
        }
    }

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `commit runs while a cancel is written but not committed`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = dbNow()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now + 10.minutes, revealEndTime = now + 20.minutes)
        val cancelPath = newPath()
        val commitPath = newPath()
        val pause = Pause("cancel after writing the cancelled status")
        cancelPath.hooks.afterAuctionWrite = pause::hold

        val outcome = Race.interleave(
            first = { cancelPath.cancelAuction(auction.id, seller) },
            pause = pause,
            second = { commitPath.commitBid(auction.id, bidder, blindHash(150_000, "salt"), 150_000) },
        )

        val final = fixtures.auction(auction.id)
        val bids = fixtures.bidsOf(auction.id)
        RaceEvidence.record(
            "commit-during-uncommitted-cancel",
            "cancel=${outcome.first.describe()}",
            "commit=${outcome.second.describe()}",
            "commitWaited=${outcome.secondWaitedForFirst}",
            "final.status=${final.status}",
            "final.bids=${bids.size}",
        )
        assertSoftly {
            withClue("cancel and commit must not both succeed") {
                (outcome.first.isSuccess && outcome.second.isSuccess) shouldBe false
            }
            if (final.status == AuctionStatus.CANCELLED) {
                withClue("a cancelled Vickrey auction must not hold an accepted commitment") { bids.shouldBeEmpty() }
            }
        }
    }

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `settlement runs after the deadline while an in-window reveal is written but not committed`() {
        val seller = fixtures.user()
        val earlyBidder = fixtures.user()
        val lateRevealer = fixtures.user()
        val now = dbNow()
        val revealEnd = now + 1500.milliseconds
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now - 10.minutes, revealEndTime = revealEnd)
        fixtures.revealedBid(auction.id, earlyBidder, amount = 150_000, salt = "x")
        fixtures.committedBid(auction.id, lateRevealer, amount = 300_000, salt = "y")
        val revealPath = newPath()
        val schedulerPath = newPath()
        val pause = Pause("reveal after writing the revealed bid")
        revealPath.hooks.afterBidWrite = pause::hold

        val outcome = Race.interleave(
            first = { revealPath.revealBid(auction.id, lateRevealer, actualBid = 300_000, secretSalt = "y") },
            pause = pause,
            beforeSecond = { waitUntilDatabasePasses(revealEnd) },
            second = { schedulerPath.settleAsScheduler(auction.id) },
        )

        val final = fixtures.auction(auction.id)
        val stored = fixtures.bidsOf(auction.id).single { it.bidderId == lateRevealer }
        RaceEvidence.record(
            "settle-during-uncommitted-reveal",
            "reveal=${outcome.first.describe()}",
            "settle=${outcome.second.describe()}",
            "settleWaited=${outcome.secondWaitedForFirst}",
            "final.status=${final.status}",
            "final.winnerIsLateRevealer=${final.winnerId == lateRevealer}",
            "lateBid.revealed=${stored.isRevealed}",
        )
        assertSoftly {
            if (stored.isRevealed && final.status == AuctionStatus.SETTLED) {
                withClue("a reveal that was accepted must be included in the settlement (it is the highest bid)") {
                    final.winnerId shouldBe lateRevealer
                    final.finalPrice shouldBe 150_000L
                }
            }
            if (outcome.first.isFailure) {
                withClue("a rejected reveal must not be persisted as revealed") { stored.isRevealed shouldBe false }
            }
        }
    }

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `reveal of the old commitment runs while a recommit is written but not committed`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = dbNow()
        val commitEnd = now + 1500.milliseconds
        val auction = fixtures.vickreyAuction(seller, commitEndTime = commitEnd, revealEndTime = now + 10.minutes)
        fixtures.committedBid(auction.id, bidder, amount = 200_000, salt = "s1", lockupDeposit = 300_000)
        val recommitPath = newPath()
        val revealPath = newPath()
        val pause = Pause("recommit after writing the new commitment")
        recommitPath.hooks.afterBidWrite = pause::hold

        val outcome = Race.interleave(
            first = { recommitPath.commitBid(auction.id, bidder, blindHash(250_000, "s2"), 300_000) },
            pause = pause,
            beforeSecond = { waitUntilDatabasePasses(commitEnd) },
            second = { revealPath.revealBid(auction.id, bidder, actualBid = 200_000, secretSalt = "s1") },
        )

        val persisted = fixtures.bidsOf(auction.id).single()
        RaceEvidence.record(
            "reveal-during-uncommitted-recommit",
            "recommit=${outcome.first.describe()}",
            "reveal=${outcome.second.describe()}",
            "revealWaited=${outcome.secondWaitedForFirst}",
            "final.revealed=${persisted.isRevealed}",
            "final.hashIsNewCommitment=${persisted.blindHash == blindHash(250_000, "s2")}",
        )
        assertSoftly {
            withClue("a recommit and a reveal of the replaced commitment must not both be accepted") {
                (outcome.first.isSuccess && outcome.second.isSuccess) shouldBe false
            }
            if (outcome.first.isSuccess) {
                withClue("an accepted recommit must remain the stored commitment") {
                    persisted.blindHash shouldBe blindHash(250_000, "s2")
                }
            }
            if (outcome.second.isSuccess) {
                withClue("an accepted reveal must remain persisted") { persisted.isRevealed shouldBe true }
            }
        }
    }
}
