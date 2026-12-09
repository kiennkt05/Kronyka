package example.kronyka.infrastructure.time

import org.springframework.transaction.support.TransactionOperations
import kotlin.time.Instant

/**
 * The database clock for code that has no transaction open, such as the settlement scheduler when it
 * selects due auctions: the time is read in a short read-only transaction, so every application node
 * uses the same clock as the deadline checks inside the write transactions.
 */
class DatabaseTimeSource(private val transactions: TransactionOperations) {
    private val clock = DatabaseClock()

    fun now(): Instant = checkNotNull(transactions.execute { clock.now() }) { "Database returned no current time" }
}
