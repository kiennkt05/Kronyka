package example.kronyka.integration.postgres.support

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ConditionEvaluationResult
import org.junit.jupiter.api.extension.ExecutionCondition
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import java.net.URI

/**
 * Marks a test class of the PostgreSQL race/concurrency suite.
 *
 * The class runs against a real PostgreSQL 18 database (profile `postgres`) and only when the
 * `KRONYKA_PG_TEST_URL` environment variable is set, so the default H2 suite (`./gradlew test`
 * without that variable) is unchanged. See `deploy/postgres-test/README.md` for how to run it.
 *
 * Safety: the suite creates tables and deletes every row, so [PostgresTestDatabaseGuard] checks the
 * URL before Spring starts (and before any DDL runs). The datasource is set from the same variables
 * as inlined test properties, which take precedence over `SPRING_DATASOURCE_*` environment variables.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest(
    properties = [
        "spring.datasource.url=\${KRONYKA_PG_TEST_URL}",
        "spring.datasource.username=\${KRONYKA_PG_TEST_USER:kronyka_test}",
        "spring.datasource.password=\${KRONYKA_PG_TEST_PASSWORD:kronyka_test}",
    ],
)
@ActiveProfiles("postgres")
@Import(HookedRepositoriesConfiguration::class)
@EnabledIfEnvironmentVariable(named = "KRONYKA_PG_TEST_URL", matches = ".+")
@ExtendWith(PostgresTestDatabaseGuard::class)
@Tag("postgres")
annotation class PostgresRaceTest

/**
 * Refuses (fails the test class) unless `KRONYKA_PG_TEST_URL` points to a disposable database:
 * a PostgreSQL URL whose database name ends with `_test`, on a loopback host. A remote host needs
 * `KRONYKA_PG_TEST_ALLOW_REMOTE=true` in addition.
 */
class PostgresTestDatabaseGuard : ExecutionCondition {
    override fun evaluateExecutionCondition(context: ExtensionContext): ConditionEvaluationResult {
        val url = System.getenv("KRONYKA_PG_TEST_URL")
        if (url.isNullOrBlank()) return ConditionEvaluationResult.disabled("KRONYKA_PG_TEST_URL is not set")
        check(url.startsWith("jdbc:postgresql://")) { "KRONYKA_PG_TEST_URL must be a jdbc:postgresql:// URL, got '$url'" }

        val target = URI(url.removePrefix("jdbc:"))
        val database = target.path.removePrefix("/")
        check(database.endsWith("_test")) {
            "Refusing to run: database '$database' in KRONYKA_PG_TEST_URL does not end with _test. " +
                "The race suite creates tables and deletes every row; use a disposable database."
        }
        val loopback = target.host in setOf("localhost", "127.0.0.1", "[::1]", "::1")
        check(loopback || System.getenv("KRONYKA_PG_TEST_ALLOW_REMOTE") == "true") {
            "Refusing to run: host '${target.host}' is not a loopback address. " +
                "Set KRONYKA_PG_TEST_ALLOW_REMOTE=true only for a disposable remote test database."
        }
        return ConditionEvaluationResult.enabled("disposable PostgreSQL database '$database' on ${target.host}")
    }
}
