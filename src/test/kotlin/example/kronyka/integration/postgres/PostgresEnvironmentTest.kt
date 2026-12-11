package example.kronyka.integration.postgres

import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.RaceEvidence
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test

/** Records the database facts every race result depends on (server version and effective isolation level). */
@PostgresRaceTest
class PostgresEnvironmentTest : PostgresRaceTestBase() {

    @Test
    fun `suite runs against PostgreSQL 18 and records the effective isolation level`() {
        val version = sql("SELECT current_setting('server_version')")
        val isolation = sql("SELECT current_setting('transaction_isolation')")
        val database = sql("SELECT current_database()")
        val applicationBefore = Clock.System.now()
        val databaseTime = dbNow()
        val applicationAfter = Clock.System.now()
        val skew = databaseTime - (applicationBefore + (applicationAfter - applicationBefore) / 2)

        RaceEvidence.record(
            "environment",
            "server_version=$version",
            "spring_transaction_isolation=$isolation",
            "database=$database",
            "databaseMinusApplicationClock=$skew",
        )

        // Every expected outcome in this suite (for example 409 for a losing Dutch buyer) assumes read committed.
        isolation shouldBe "read committed"
        version.shouldNotBeNull().shouldStartWith("18.")
        // Deadline tests wait on the database clock; V1 services still judge deadlines by the JVM clock.
        withClue("database and application clocks must agree within 200 ms, measured $skew") {
            (skew.absoluteValue < 200.milliseconds) shouldBe true
        }
    }
}
