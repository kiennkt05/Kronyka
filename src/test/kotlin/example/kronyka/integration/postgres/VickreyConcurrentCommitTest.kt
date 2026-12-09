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
import org.junit.jupiter.api.Test
import kotlin.math.absoluteValue
import kotlin.time.Duration.Companion.minutes

/**
 * Invariant (B02): two first commitments by the same bidder leave one row, every successful
 * response reports the persisted bid identity, and the original creation timestamp is kept.
 */
@PostgresRaceTest
class VickreyConcurrentCommitTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `two first commitments by one bidder report the persisted bid`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = dbNow()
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
        val responses = listOf("A" to outcome.first, "B" to outcome.second)
            .mapNotNull { (label, result) -> result.getOrNull()?.let { label to it } }
        assertSoftly {
            responses.forEach { (label, response) -> assertSameBid(label, response, persisted) }
            withClue("the last successful commitment must be reported exactly as it is stored") {
                responses.any { (_, response) -> sameCommitment(response, persisted) } shouldBe true
            }
        }
    }

    @Test
    fun `a recommit keeps the original bid id and creation time and replaces the commitment`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = dbNow()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now + 10.minutes, revealEndTime = now + 20.minutes)
        val path = newPath()

        val original = path.commitBid(auction.id, bidder, blindHash(150_000, "a"), 150_000)
        val recommit = path.commitBid(auction.id, bidder, blindHash(170_000, "b"), 180_000)

        val persisted = fixtures.bidsOf(auction.id).single()
        assertSoftly {
            persisted.id shouldBe original.id
            ((persisted.createdAt - original.createdAt).inWholeNanoseconds.absoluteValue <= 1_000) shouldBe true
            persisted.blindHash shouldBe blindHash(170_000, "b")
            persisted.lockupDeposit shouldBe 180_000L
            assertSameBid("recommit", recommit, persisted)
            sameCommitment(recommit, persisted) shouldBe true
        }
    }

    private fun sameCommitment(response: VickreyBid, persisted: VickreyBid): Boolean =
        response.blindHash == persisted.blindHash &&
            response.lockupDeposit == persisted.lockupDeposit &&
            response.isRevealed == persisted.isRevealed &&
            response.actualBid == persisted.actualBid

    /** Each response must name the stored bid row (id, creation time); the commitment itself may since be replaced. */
    private fun assertSameBid(label: String, response: VickreyBid, persisted: VickreyBid) {
        withClue("response $label must report the persisted bid id") {
            response.id shouldBe persisted.id
        }
        withClue("response $label must report the persisted creation time (within 1 microsecond of storage rounding)") {
            val diffNanos = (response.createdAt - persisted.createdAt).inWholeNanoseconds.absoluteValue
            (diffNanos <= 1_000) shouldBe true
        }
    }
}
