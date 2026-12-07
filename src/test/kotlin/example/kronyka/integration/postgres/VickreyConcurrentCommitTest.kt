package example.kronyka.integration.postgres

import example.kronyka.domain.model.VickreyBid
import example.kronyka.integration.postgres.support.Pause
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.Race
import example.kronyka.integration.postgres.support.RaceEvidence
import example.kronyka.integration.postgres.support.RaceFixtures.Companion.blindHash
import example.kronyka.integration.postgres.support.describe
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.RepeatedTest
import kotlin.math.absoluteValue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Invariant (B02): two first commitments by the same bidder leave one row, every successful
 * response reports the persisted bid identity, and the original creation timestamp is kept.
 */
@PostgresRaceTest
class VickreyConcurrentCommitTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 5, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `two first commitments by one bidder report the persisted bid`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = Clock.System.now()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now + 10.minutes, revealEndTime = now + 20.minutes)

        val pathA = newPath()
        val pathB = newPath()
        val pause = Pause("first commit after empty bid lookup")
        pathA.hooks.afterBidRead = pause::hold

        val outcome = Race.interleave(
            first = { pathA.commitBid(auction.id, bidder, blindHash(150_000, "a"), 150_000) },
            pause = pause,
            second = { pathB.commitBid(auction.id, bidder, blindHash(160_000, "b"), 160_000) },
        )

        val rows = fixtures.bidsOf(auction.id)
        RaceEvidence.record(
            "two-first-commits",
            "commitA=${outcome.first.describe()}",
            "commitB=${outcome.second.describe()}",
            "commitBWaited=${outcome.secondWaitedForFirst}",
            "persisted=${rows.map { "id=${it.id}, createdAt=${it.createdAt}" }}",
        )

        rows shouldHaveSize 1
        val persisted = rows.single()
        assertSoftly {
            listOf("A" to outcome.first, "B" to outcome.second).forEach { (label, result) ->
                result.getOrNull()?.let { response -> assertMatchesPersisted(label, response, persisted) }
            }
        }
    }

    private fun assertMatchesPersisted(label: String, response: VickreyBid, persisted: VickreyBid) {
        withClue("response $label must report the persisted bid id") {
            response.id shouldBe persisted.id
        }
        withClue("response $label must report the persisted creation time (within 1 microsecond of storage rounding)") {
            val diffNanos = (response.createdAt - persisted.createdAt).inWholeNanoseconds.absoluteValue
            (diffNanos <= 1_000) shouldBe true
        }
    }
}
