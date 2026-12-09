package example.kronyka.infrastructure.time

import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.OffsetDateTime
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/**
 * Authoritative clock for auction deadlines: the database clock at the moment the statement runs.
 *
 * Agreed rule: an operation is judged against the deadline at the time it is actually processed, after
 * it has obtained its lock. On PostgreSQL this is `clock_timestamp()`, not `now()`: `now()` is frozen at
 * transaction start and would accept an operation that waited on a lock past the deadline. Using the
 * database clock also gives every application node the same time.
 *
 * Must be called inside a transaction. Injected into `VickreyAuctionService` (see `AuctionConfig`) and
 * read only in write paths, after the auction lock is held.
 */
class DatabaseClock : Clock {
    override fun now(): Instant {
        val query = if (currentDialect is PostgreSQLDialect) "SELECT clock_timestamp()" else "SELECT CURRENT_TIMESTAMP(9)"
        val databaseTime = TransactionManager.current().exec(query) { resultSet ->
            if (resultSet.next()) resultSet.getObject(1, OffsetDateTime::class.java) else null
        }
        return checkNotNull(databaseTime) { "Database returned no current time" }.toInstant().toKotlinInstant()
    }
}
