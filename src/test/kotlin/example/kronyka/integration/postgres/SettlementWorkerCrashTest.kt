package example.kronyka.integration.postgres

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.service.AuctionUseCases
import example.kronyka.infrastructure.scheduler.SettlementMetrics
import example.kronyka.infrastructure.scheduler.VickreySettlementScheduler
import example.kronyka.infrastructure.time.DatabaseTimeSource
import example.kronyka.integration.postgres.support.Pause
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.RaceEvidence
import example.kronyka.integration.postgres.support.describe
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.RepeatedTest
import org.springframework.beans.factory.annotation.Autowired
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * B05: a settlement worker dies in the middle of its transaction.
 *
 * The death is produced on the database side, which is all PostgreSQL ever sees of a killed instance: the
 * worker is paused right after its uncommitted settlement write (row lock held), and its server connection
 * is terminated with `pg_terminate_backend`. The next run of a scheduler, as on the surviving instance,
 * must then find the auction still due and settle it exactly once, without waiting for a leftover lock,
 * and a settlement committed before the crash must stay as it was.
 */
@PostgresRaceTest
class SettlementWorkerCrashTest : PostgresRaceTestBase() {

    @Autowired
    private lateinit var auctionUseCases: AuctionUseCases

    @Autowired
    private lateinit var databaseTime: DatabaseTimeSource

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `a worker killed mid-settlement rolls back and the next worker settles once`() {
        val seller = fixtures.user()
        val (low, high) = fixtures.users(2)
        val now = dbNow()
        fun dueAuction() =
            fixtures.vickreyAuction(seller, commitEndTime = now - 20.minutes, revealEndTime = now - 10.minutes).also { auction ->
                fixtures.revealedBid(auction.id, low, amount = 150_000, salt = "low")
                fixtures.revealedBid(auction.id, high, amount = 300_000, salt = "high")
            }
        val settledBefore = dueAuction()
        val victim = dueAuction()
        val committedBeforeCrash = newPath().settleAsScheduler(settledBefore.id)

        val crashing = newPath()
        val pause = Pause("after-uncommitted-settlement-write", maxHold = 30.seconds)
        val backendPid = AtomicInteger()
        crashing.hooks.afterAuctionWrite = {
            backendPid.set(
                checkNotNull(TransactionManager.current().exec("SELECT pg_backend_pid()") { rs -> rs.next(); rs.getInt(1) })
            )
            pause.hold()
        }
        val executor = Executors.newSingleThreadExecutor()
        val crashed = executor.submit<Result<SettlementAttempt>> { runCatching { crashing.settleAsScheduler(victim.id) } }
        check(pause.awaitArrival(10.seconds)) { "Harness error: the worker never reached its settlement write" }

        val backendState = sql("SELECT state FROM pg_stat_activity WHERE pid = ${backendPid.get()}")
        val statusWhileInFlight = fixtures.auction(victim.id).status
        val terminated = sql("SELECT pg_terminate_backend(${backendPid.get()}, 5000)")
        pause.release()
        val crashResult = crashed.get(30, TimeUnit.SECONDS)
        executor.shutdown()
        check(!pause.releasedByTimeout) { "Harness error: the pause was released by its own timeout" }

        val statusAfterCrash = fixtures.auction(victim.id).status
        val writesAfterCrash = terminalWrites(victim.id).size

        val survivor = SettlementMetrics(SimpleMeterRegistry())
        val recovery = measureTime {
            VickreySettlementScheduler(auctionRepository, auctionUseCases, survivor, databaseTime, batchSize = 50)
                .settleExpiredAuctions()
        }

        val victimFinal = fixtures.auction(victim.id)
        val earlierFinal = fixtures.auction(settledBefore.id)
        RaceEvidence.record(
            "worker-killed-mid-settlement",
            "backendState=$backendState",
            "terminated=$terminated",
            "crashedWorker=${crashResult.describe()}",
            "statusAfterCrash=$statusAfterCrash",
            "writesAfterCrash=$writesAfterCrash",
            "survivor.settled=${survivor.count("settled")}",
            "survivor.errors=${survivor.count("error")}",
            "recoveryRun=$recovery",
            "victim=${victimFinal.status}/${victimFinal.winnerId == high}/${victimFinal.finalPrice}",
            "writesPerAuction=${terminalWrites(victim.id).size}+${terminalWrites(settledBefore.id).size}",
        )
        assertSoftly {
            committedBeforeCrash.shouldBeInstanceOf<SettlementAttempt.Settled>()
            withClue("the worker was inside an open transaction when it was killed") {
                backendState.orEmpty() shouldStartWith "idle in transaction"
            }
            withClue("the uncommitted settlement is invisible to others") { statusWhileInFlight shouldBe victim.status }
            terminated shouldBe "t"
            withClue("the killed worker's call fails") { crashResult.isFailure shouldBe true }
            withClue("the killed transaction rolled back: nothing committed") {
                statusAfterCrash shouldBe victim.status
                writesAfterCrash shouldBe 0
            }
            withClue("the next run settles the auction once, without errors") {
                survivor.count("settled") shouldBe 1L
                survivor.count("error") shouldBe 0L
                terminalWrites(victim.id).size shouldBe 1
                victimFinal.status shouldBe AuctionStatus.SETTLED
                victimFinal.winnerId shouldBe high
                victimFinal.finalPrice shouldBe 150_000L
            }
            withClue("no lock was left behind by the killed worker") { (recovery < 5.seconds) shouldBe true }
            withClue("a settlement committed before the crash is unchanged") {
                terminalWrites(settledBefore.id).size shouldBe 1
                earlierFinal.status shouldBe AuctionStatus.SETTLED
                earlierFinal.winnerId shouldBe high
                earlierFinal.finalPrice shouldBe 150_000L
            }
        }
    }
}
