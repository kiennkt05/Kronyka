package example.kronyka.integration.postgres

import example.kronyka.infrastructure.time.DatabaseClock
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.RaceEvidence
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toKotlinInstant

/**
 * The agreed deadline rule judges an operation at the time it is processed, after its lock. This
 * requires a clock that keeps moving inside a transaction (`clock_timestamp()`), unlike `now()`,
 * which PostgreSQL freezes at transaction start.
 */
@PostgresRaceTest
class DatabaseClockPostgresTest : PostgresRaceTestBase() {

    @Test
    fun `database clock keeps moving inside one transaction while now() stays frozen`() {
        val applicationTimeBefore = Clock.System.now()
        val readings = checkNotNull(tx.execute {
            val clock = DatabaseClock()
            val first = clock.now()
            val frozenFirst = transactionStart()
            Thread.sleep(150)
            val second = clock.now()
            val frozenSecond = transactionStart()
            listOf(first, second, frozenFirst, frozenSecond)
        })
        val (first, second, frozenFirst, frozenSecond) = readings

        RaceEvidence.record(
            "database-clock",
            "clockAdvancedInsideTransaction=${second - first}",
            "nowFrozen=${frozenFirst == frozenSecond}",
            "databaseMinusApplicationClock=${first - applicationTimeBefore}",
        )

        (second - first) shouldBeGreaterThanOrEqualTo 140.milliseconds
        frozenSecond shouldBe frozenFirst
    }

    private fun transactionStart() = checkNotNull(
        TransactionManager.current().exec("SELECT now()") { rs ->
            if (rs.next()) rs.getObject(1, OffsetDateTime::class.java) else null
        }
    ).toInstant().toKotlinInstant()
}
