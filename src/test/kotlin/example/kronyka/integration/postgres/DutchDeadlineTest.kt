package example.kronyka.integration.postgres

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.InvalidAuctionStateException
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.RaceEvidence
import example.kronyka.integration.postgres.support.describe
import example.kronyka.integration.postgres.support.httpStatus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@PostgresRaceTest
class DutchDeadlineTest : PostgresRaceTestBase() {
    @Test
    fun `a buyer waiting past the deadline cannot purchase an unchanged auction`() {
        val (seller, buyer) = fixtures.users(2)
        val deadline = dbNow() + 3.seconds
        val auction = fixtures.dutchAuction(seller, startTime = deadline - 1.minutes, endTime = deadline)

        val result = buyAfterLockWait(auction, buyer, deadline)

        RaceEvidence.record("dutch-wait-past-deadline", result.describe())
        result.exceptionOrNull().shouldBeInstanceOf<InvalidAuctionStateException>().httpStatus() shouldBe 400
        val stored = fixtures.auction(auction.id) as DutchAuction
        stored.resolveStatus(dbNow()) shouldBe AuctionStatus.EXPIRED
        stored.version shouldBe auction.version
        stored.winnerId shouldBe null
        stored.finalPrice shouldBe null
        terminalWrites(auction.id) shouldBe emptyList()
    }

    @Test
    fun `a buyer waiting across a price step pays the new price`() {
        val (seller, buyer) = fixtures.users(2)
        val step = dbNow() + 3.seconds
        val auction = fixtures.dutchAuction(seller, startTime = step - 1.minutes, endTime = step + 1.minutes)

        val sold = buyAfterLockWait(auction, buyer, step).getOrThrow()

        RaceEvidence.record("dutch-wait-past-step", "price=${sold.finalPrice}")
        sold.finalPrice shouldBe auction.startPrice - auction.stepDecrement
        sold.winnerId shouldBe buyer
        sold.version shouldBe auction.version + 1
        terminalWrites(auction.id).single().finalPrice shouldBe sold.finalPrice
    }

    private fun buyAfterLockWait(auction: DutchAuction, buyer: Uuid, boundary: Instant): Result<DutchAuction> =
        Executors.newSingleThreadExecutor().use { executor ->
            val purchase = tx.execute {
                auctionRepository.findByIdForUpdate(auction.id)
                val request = executor.submit<Result<DutchAuction>> {
                    runCatching { newPath().buyDutch(auction.id, buyer) }
                }
                // Prove the buyer reached the row before the boundary, then release it without a version change.
                val blocked = "SELECT count(*) FROM pg_locks WHERE NOT granted " +
                    "AND pg_backend_pid() = ANY(pg_blocking_pids(pid))"
                while (sql(blocked) != "1") {
                    check(!request.isDone && dbNow() < boundary) { "Buyer did not block before the boundary" }
                    Thread.sleep(10)
                }
                check(dbNow() < boundary) { "Buyer reached the lock too late" }
                waitUntilDatabasePasses(boundary)
                request
            }
            checkNotNull(purchase).get(10, TimeUnit.SECONDS)
        }
}
