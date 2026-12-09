package example.kronyka.integration.postgres

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.service.AuctionUseCases
import example.kronyka.infrastructure.scheduler.SettlementMetrics
import example.kronyka.infrastructure.scheduler.VickreySettlementScheduler
import example.kronyka.infrastructure.time.DatabaseTimeSource
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.Race
import example.kronyka.integration.postgres.support.RaceEvidence
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.time.Duration.Companion.minutes

/**
 * Settlement workers on several application instances (B03, ADR-004): the real scheduler class, each
 * instance with its own metrics, all running at the same moment against the same due auctions.
 */
@PostgresRaceTest
class SettlementWorkerRaceTest : PostgresRaceTestBase() {

    @Autowired
    private lateinit var auctionUseCases: AuctionUseCases

    @Autowired
    private lateinit var databaseTime: DatabaseTimeSource

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `three scheduler instances settle every due auction exactly once`() {
        val seller = fixtures.user()
        val (low, high) = fixtures.users(2)
        val now = dbNow()
        val auctions = List(20) {
            fixtures.vickreyAuction(seller, commitEndTime = now - 20.minutes, revealEndTime = now - 10.minutes).also { auction ->
                fixtures.revealedBid(auction.id, low, amount = 150_000, salt = "low")
                fixtures.revealedBid(auction.id, high, amount = 300_000, salt = "high")
            }
        }
        val workers = List(3) { SettlementMetrics(SimpleMeterRegistry()) }

        val runs = Race.all(workers.map { metrics ->
            { VickreySettlementScheduler(auctionRepository, auctionUseCases, metrics, databaseTime, batchSize = 50).settleExpiredAuctions() }
        })

        val settled = workers.sumOf { it.count("settled") }
        val noOps = workers.sumOf { it.count("already_settled") }
        val errors = workers.sumOf { it.count("error") }
        val writesPerAuction = auctions.map { terminalWrites(it.id).size }
        RaceEvidence.record(
            "three-scheduler-instances",
            "auctions=${auctions.size}",
            "settled=$settled",
            "alreadySettledNoOps=$noOps",
            "errors=$errors",
            "writesPerAuction=${writesPerAuction.groupingBy { it }.eachCount()}",
        )
        assertSoftly {
            runs.forEach { it.isSuccess shouldBe true }
            withClue("every auction must be settled by exactly one committed write") {
                writesPerAuction.all { it == 1 } shouldBe true
            }
            auctions.forEach { auction ->
                val final = fixtures.auction(auction.id)
                final.status shouldBe AuctionStatus.SETTLED
                final.winnerId shouldBe high
                final.finalPrice shouldBe 150_000L
            }
            withClue("the workers together report one settlement per auction") { settled shouldBe auctions.size.toLong() }
            withClue("duplicate attempts are counted as no-ops, not errors") { errors shouldBe 0L }
        }
    }

    @Test
    fun `repeating a settlement or settling too early writes nothing`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = dbNow()
        val due = fixtures.vickreyAuction(seller, commitEndTime = now - 20.minutes, revealEndTime = now - 10.minutes)
        fixtures.revealedBid(due.id, bidder, amount = 150_000, salt = "s")
        val notDue = fixtures.vickreyAuction(seller, commitEndTime = now - 20.minutes, revealEndTime = now + 10.minutes)
        val path = newPath()

        val first = path.settleAsScheduler(due.id)
        val repeat = path.settleAsScheduler(due.id)
        val early = path.settleAsScheduler(notDue.id)

        RaceEvidence.record("settlement-no-ops", "first=$first", "repeat=$repeat", "early=$early")
        assertSoftly {
            val settled = first.shouldBeInstanceOf<SettlementAttempt.Settled>()
            withClue("lag is measured from the reveal deadline by the database clock") {
                (settled.lag >= 10.minutes && settled.lag < 11.minutes) shouldBe true
            }
            repeat shouldBe SettlementAttempt.AlreadySettled(settled.result)
            early.shouldBeInstanceOf<SettlementAttempt.NotDue>()
            terminalWrites(due.id).size shouldBe 1
            terminalWrites(notDue.id).size shouldBe 0
            fixtures.auction(notDue.id).status shouldBe AuctionStatus.COMMIT
        }
    }
}
