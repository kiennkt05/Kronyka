package example.kronyka.integration.postgres

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.InvalidAuctionStateException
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
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.toJavaUuid

/**
 * The concurrency rules the team agreed for V2, each pinned by a test:
 *
 * 1. Deadlines are judged by the database clock after the operation has its lock, so an operation
 *    that waited on a lock past the deadline is rejected.
 * 2. Commitments of different bidders do not block each other.
 * 3. Commit and cancel never both succeed, also when they start at exactly the same moment
 *    (free-running, many iterations, no pause points).
 */
@PostgresRaceTest
class AgreedConcurrencyRulesTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `a commitment that waits on the auction lock past the deadline is rejected`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = dbNow()
        val commitEnd = now + 1500.milliseconds
        val auction = fixtures.vickreyAuction(seller, commitEndTime = commitEnd, revealEndTime = now + 10.minutes)

        val executor = Executors.newSingleThreadExecutor()
        val commit = dataSource.connection.use { blocker ->
            // Another transaction holds the auction row, as a cancel or a settlement would.
            blocker.autoCommit = false
            blocker.prepareStatement("SELECT id FROM auction WHERE id = ? FOR UPDATE").use { statement ->
                statement.setObject(1, auction.id.toJavaUuid())
                statement.executeQuery().close()
            }
            try {
                val pending = executor.submit(Callable {
                    runCatching { newPath().commitBid(auction.id, bidder, blindHash(150_000, "salt"), 150_000) }
                })
                waitUntilDatabasePasses(commitEnd)
                pending
            } finally {
                blocker.rollback()
            }
        }
        val result = try {
            commit.get(30, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }

        val bids = fixtures.bidsOf(auction.id)
        RaceEvidence.record("commit-waits-past-deadline", "commit=${result.describe()}", "final.bids=${bids.size}")
        assertSoftly {
            withClue("the commitment could only proceed after the deadline, so it must be rejected") {
                result.exceptionOrNull().shouldBeInstanceOf<InvalidAuctionStateException>()
            }
            bids.shouldBeEmpty()
        }
    }

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `commitments of different bidders do not wait for each other`() {
        val seller = fixtures.user()
        val (first, second) = fixtures.users(2)
        val now = dbNow()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now + 10.minutes, revealEndTime = now + 20.minutes)
        val firstPath = newPath()
        val secondPath = newPath()
        val pause = Pause("first commit after its bid lookup")
        firstPath.hooks.afterBidRead = pause::hold

        val outcome = Race.interleave(
            first = { firstPath.commitBid(auction.id, first, blindHash(150_000, "a"), 150_000) },
            pause = pause,
            second = { secondPath.commitBid(auction.id, second, blindHash(160_000, "b"), 160_000) },
        )

        RaceEvidence.record(
            "parallel-commits",
            "first=${outcome.first.describe()}",
            "second=${outcome.second.describe()}",
            "secondWaited=${outcome.secondWaitedForFirst}",
        )
        assertSoftly {
            withClue("agreed rule: commitments share the auction lock, so the second bidder is not blocked") {
                outcome.secondWaitedForFirst shouldBe false
            }
            outcome.first.isSuccess shouldBe true
            outcome.second.isSuccess shouldBe true
            fixtures.bidsOf(auction.id).size shouldBe 2
        }
    }

    @Test
    fun `commit and cancel started at the same moment never both succeed`() {
        val iterations = System.getenv("KRONYKA_PG_RACE_ITERATIONS")?.toIntOrNull() ?: 200
        val seller = fixtures.user()
        val bidder = fixtures.user()
        var bothSucceeded = 0
        var cancelledWithBid = 0
        var commitWon = 0
        var cancelWon = 0

        repeat(iterations) { index ->
            val now = dbNow()
            val auction = fixtures.vickreyAuction(seller, commitEndTime = now + 10.minutes, revealEndTime = now + 20.minutes)
            val (commit, cancel) = Race.all(
                listOf(
                    { newPath().commitBid(auction.id, bidder, blindHash(150_000L + index, "salt"), 200_000) },
                    { newPath().cancelAuction(auction.id, seller) },
                )
            )
            val final = fixtures.auction(auction.id)
            val bids = fixtures.bidsOf(auction.id)
            if (commit.isSuccess && cancel.isSuccess) bothSucceeded++
            if (final.status == AuctionStatus.CANCELLED && bids.isNotEmpty()) cancelledWithBid++
            if (commit.isSuccess) commitWon++
            if (cancel.isSuccess) cancelWon++
        }

        RaceEvidence.record(
            "free-running-commit-vs-cancel",
            "iterations=$iterations",
            "bothSucceeded=$bothSucceeded",
            "cancelledWithBid=$cancelledWithBid",
            "commitWon=$commitWon",
            "cancelWon=$cancelWon",
        )
        assertSoftly {
            withClue("iterations where both commit and cancel reported success") { bothSucceeded shouldBe 0 }
            withClue("iterations that ended cancelled but holding a commitment") { cancelledWithBid shouldBe 0 }
        }
    }
}
