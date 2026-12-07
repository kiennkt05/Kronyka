package example.kronyka.integration.postgres.support

import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import example.kronyka.infrastructure.persistence.tables.AuctionTable
import example.kronyka.infrastructure.persistence.tables.UserTable
import example.kronyka.infrastructure.persistence.tables.VickreyBidTable
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * Base class for the PostgreSQL race suite. Concrete classes must be annotated with [PostgresRaceTest].
 *
 * No test here runs inside an enclosing test transaction: fixtures are committed, each racing
 * operation uses its own connection and transaction, and assertions read committed state.
 * The database is wiped before each test, which is why only a `*_test` database is accepted.
 */
abstract class PostgresRaceTestBase {
    @Autowired
    protected lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    protected lateinit var auctionRepository: AuctionRepository

    @Autowired
    protected lateinit var bidRepository: VickreyBidRepository

    protected val tx: TransactionTemplate by lazy { TransactionTemplate(transactionManager) }

    protected val fixtures: RaceFixtures by lazy { RaceFixtures(tx, auctionRepository, bidRepository) }

    /** A new, independent request path (see [AuctionOperations]). */
    protected fun newPath(): AuctionOperations = AuctionOperations(auctionRepository, bidRepository, tx)

    protected fun sql(query: String): String? = tx.execute {
        TransactionManager.current().exec(query) { rs -> if (rs.next()) rs.getString(1) else null }
    }

    @BeforeEach
    fun wipeDisposableDatabase() {
        val database = sql("SELECT current_database()")
        check(database?.endsWith("_test") == true) {
            "Refusing to wipe database '$database': the race suite only runs against a disposable *_test database"
        }
        tx.executeWithoutResult {
            VickreyBidTable.deleteAll()
            AuctionTable.deleteAll()
            UserTable.deleteAll()
        }
    }
}
