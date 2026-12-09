package example.kronyka.integration.postgres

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
 * Invariant (B03): cancel and settlement of the same expired Vickrey auction (no commitments, so
 * both are allowed by the rules) produce exactly one terminal outcome and never overwrite each other.
 * Agreed rule: whichever operation gets there first wins.
 */
@PostgresRaceTest
class VickreyCancelSettlementRaceTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `settlement lands while cancel is paused`() {
        val (seller, auctionId) = expiredAuctionWithoutBids()
        val cancelPath = newPath()
        val schedulerPath = newPath()
        val pause = Pause("cancel after commitment count")
        cancelPath.hooks.afterCommitmentCount = pause::hold

        val outcome = Race.interleave(
            first = { cancelPath.cancelAuction(auctionId, seller) },
            pause = pause,
            second = { schedulerPath.settleAsScheduler(auctionId) },
        )

        assertOneTerminalOutcome(
            "settle-during-cancel", auctionId, cancel = outcome.first, settle = outcome.second,
            secondWaited = outcome.secondWaitedForFirst, expectedWinner = AuctionStatus.CANCELLED,
        )
    }

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `cancel lands while settlement is paused`() {
        val (seller, auctionId) = expiredAuctionWithoutBids()
        val schedulerPath = newPath()
        val cancelPath = newPath()
        val pause = Pause("settlement after reading revealed bids")
        schedulerPath.hooks.afterRevealedBidsRead = pause::hold

        val outcome = Race.interleave(
            first = { schedulerPath.settleAsScheduler(auctionId) },
            pause = pause,
            second = { cancelPath.cancelAuction(auctionId, seller) },
        )

        assertOneTerminalOutcome(
            "cancel-during-settle", auctionId, cancel = outcome.second, settle = outcome.first,
            secondWaited = outcome.secondWaitedForFirst, expectedWinner = AuctionStatus.SETTLED,
        )
    }

    private fun expiredAuctionWithoutBids(): Pair<Uuid, Uuid> {
        val seller = fixtures.user()
        val now = dbNow()
        val auction = fixtures.vickreyAuction(seller, commitEndTime = now - 20.minutes, revealEndTime = now - 10.minutes)
        return seller to auction.id
    }

    private fun assertOneTerminalOutcome(
        scenario: String,
        auctionId: Uuid,
        cancel: Result<*>,
        settle: Result<*>,
        secondWaited: Boolean,
        expectedWinner: AuctionStatus,
    ) {
        val final = fixtures.auction(auctionId)
        val writes = terminalWrites(auctionId)
        RaceEvidence.record(
            scenario,
            "cancel=${cancel.describe()}",
            "settle=${settle.describe()}",
            "secondWaited=$secondWaited",
            "final.status=${final.status}",
            "terminalWrites=${writes.map { it.status }}",
        )

        assertSoftly {
            withClue("exactly one terminal outcome may be committed; writes=$writes") {
                writes.size shouldBe 1
            }
            withClue("agreed rule: the operation that holds the auction first (the paused one) wins") {
                final.status shouldBe expectedWinner
            }
            if (cancel.isSuccess) {
                withClue("a successful cancel must be the persisted outcome") { final.status shouldBe AuctionStatus.CANCELLED }
            }
            if (settle.getOrNull() is SettlementAttempt.Settled) {
                withClue("a settlement that reports writing the result must be the persisted outcome") {
                    final.status shouldBe AuctionStatus.SETTLED
                }
            }
            if (final.status == AuctionStatus.CANCELLED && settle.isSuccess) {
                withClue("a settlement that finds the auction cancelled must report a no-op") {
                    settle.getOrNull() shouldBe SettlementAttempt.AlreadyCancelled(auctionId)
                }
            }
        }
    }
}
