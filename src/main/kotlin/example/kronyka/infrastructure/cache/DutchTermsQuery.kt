package example.kronyka.infrastructure.cache

import example.kronyka.domain.model.AuctionType
import example.kronyka.infrastructure.persistence.tables.AuctionTable
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.springframework.transaction.support.TransactionOperations
import kotlin.uuid.Uuid

/** An absent row is missing, a present null denotes a non-Dutch auction. */
internal fun interface DutchTermsQuery {
    fun fetch(takeIds: () -> List<Uuid>): Map<Uuid, DutchTerms?>
}

internal class ExposedDutchTermsQuery(private val transactions: TransactionOperations) : DutchTermsQuery {
    override fun fetch(takeIds: () -> List<Uuid>): Map<Uuid, DutchTerms?> = checkNotNull(transactions.execute {
        // Exposed can acquire the connection lazily. Seal the batch only once it is available.
        TransactionManager.current().connection
        val ids = takeIds()
        with(AuctionTable) {
            select(id, type, startPrice, floorPrice, stepDecrement, stepIntervalSeconds, startTime)
                .where { id inList ids }
                .associate { row ->
                    row[id] to if (row[type] != AuctionType.DUTCH) null else DutchTerms(
                        checkNotNull(row[startPrice]), checkNotNull(row[floorPrice]),
                        checkNotNull(row[stepDecrement]), checkNotNull(row[stepIntervalSeconds]), row[startTime]
                    )
                }
        }
    })
}
