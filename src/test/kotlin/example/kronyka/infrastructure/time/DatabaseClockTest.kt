package example.kronyka.infrastructure.time

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/** H2 check of [DatabaseClock]; the PostgreSQL behaviour is covered by DatabaseClockPostgresTest. */
@SpringBootTest
class DatabaseClockTest {

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Test
    fun `returns the database time inside a transaction`() {
        val before = Clock.System.now()
        val databaseTime = checkNotNull(TransactionTemplate(transactionManager).execute { DatabaseClock().now() })
        val after = Clock.System.now()

        databaseTime shouldBeGreaterThanOrEqualTo before - 1.seconds
        databaseTime shouldBeLessThanOrEqualTo after + 1.seconds
    }

    @Test
    fun `requires a transaction`() {
        shouldThrow<IllegalStateException> { DatabaseClock().now() }
    }
}
