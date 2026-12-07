package example.kronyka.integration.postgres

import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.RaceEvidence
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

        RaceEvidence.record(
            "environment",
            "server_version=$version",
            "spring_transaction_isolation=$isolation",
            "database=$database",
        )

        isolation.shouldNotBeNull()
        version.shouldNotBeNull().shouldStartWith("18.")
    }
}
