package example.kronyka.integration.postgres.support

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles

/**
 * Marks a test class of the PostgreSQL race/concurrency suite.
 *
 * The class runs against a real PostgreSQL 18 database (profile `postgres`) and only when the
 * `KRONYKA_PG_TEST_URL` environment variable is set, so the default H2 suite (`./gradlew test`
 * without that variable) is unchanged. See `deploy/postgres-test/README.md` for how to run it.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest
@ActiveProfiles("postgres")
@EnabledIfEnvironmentVariable(named = "KRONYKA_PG_TEST_URL", matches = ".+")
@Tag("postgres")
annotation class PostgresRaceTest
