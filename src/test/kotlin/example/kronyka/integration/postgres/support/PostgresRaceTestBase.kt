package example.kronyka.integration.postgres.support

import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import example.kronyka.domain.service.AuctionService
import example.kronyka.domain.service.DutchAuctionService
import example.kronyka.domain.service.VickreyAuctionService
import example.kronyka.infrastructure.persistence.tables.AuctionTable
import example.kronyka.infrastructure.persistence.tables.UserTable
import example.kronyka.infrastructure.persistence.tables.VickreyBidTable
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import javax.sql.DataSource
import kotlin.time.Instant
import kotlin.time.toKotlinInstant
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid

/** One committed write of a terminal auction status, recorded by a database trigger (see [PostgresRaceTestBase]). */
data class TerminalWrite(val status: AuctionStatus, val winnerId: Uuid?, val finalPrice: Long?)

/**
 * Base class for the PostgreSQL race suite. Concrete classes must be annotated with [PostgresRaceTest].
 *
 * No test here runs inside an enclosing test transaction: fixtures are committed, each racing
 * operation uses its own connection and transaction, and assertions read committed state.
 *
 * The database is wiped before each test, which is why only a `*_test` database is accepted: the URL is
 * checked before Spring starts ([PostgresTestDatabaseGuard]), and the connected database is checked again here.
 *
 * Outcomes are judged from the database, not from which call threw: a trigger records every committed
 * write of a terminal status (SETTLED, CANCELLED, SOLD) in `race_terminal_write`. A rolled-back write
 * leaves no record, and a write that repeats a terminal status is recorded again.
 */
abstract class PostgresRaceTestBase {
    @Autowired
    protected lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    protected lateinit var auctionRepository: AuctionRepository

    @Autowired
    protected lateinit var bidRepository: VickreyBidRepository

    @Autowired
    protected lateinit var dataSource: DataSource

    @Autowired
    private lateinit var auctionService: AuctionService

    @Autowired
    private lateinit var vickreyService: VickreyAuctionService

    @Autowired
    private lateinit var dutchService: DutchAuctionService

    protected val tx: TransactionTemplate by lazy { TransactionTemplate(transactionManager) }

    protected val fixtures: RaceFixtures by lazy { RaceFixtures(tx, auctionRepository, bidRepository) }

    /** A new, independent request path (see [AuctionOperations]). */
    protected fun newPath(): AuctionOperations =
        AuctionOperations(ApplicationBeans(auctionService, vickreyService, dutchService, tx))

    protected fun sql(query: String): String? = tx.execute {
        TransactionManager.current().exec(query) { rs -> if (rs.next()) rs.getString(1) else null }
    }

    /** The database clock, which is the clock deadlines are judged by. */
    protected fun dbNow(): Instant = checkNotNull(
        tx.execute {
            TransactionManager.current().exec("SELECT clock_timestamp()") { rs ->
                if (rs.next()) rs.getObject(1, OffsetDateTime::class.java).toInstant().toKotlinInstant() else null
            }
        }
    )

    /** Waits until the database clock has passed [deadline] by a margin. */
    protected fun waitUntilDatabasePasses(deadline: Instant) = Race.waitUntilAfter(deadline, ::dbNow)

    protected fun terminalWrites(auctionId: Uuid): List<TerminalWrite> = checkNotNull(
        tx.execute {
            TransactionManager.current().exec(
                "SELECT status, winner_id, final_price FROM race_terminal_write " +
                    "WHERE auction_id = '${auctionId.toJavaUuid()}' ORDER BY seq",
            ) { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            TerminalWrite(
                                status = AuctionStatus.valueOf(rs.getString(1)),
                                winnerId = rs.getString(2)?.let(Uuid::parse),
                                finalPrice = rs.getObject(3)?.let { (it as Number).toLong() },
                            )
                        )
                    }
                }
            }
        }
    )

    @BeforeEach
    fun wipeDisposableDatabase() {
        val database = sql("SELECT current_database()")
        check(database?.endsWith("_test") == true) {
            "Refusing to wipe database '$database': the race suite only runs against a disposable *_test database"
        }
        tx.executeWithoutResult {
            val connection = TransactionManager.current()
            TERMINAL_WRITE_AUDIT.forEach { statement -> connection.exec(statement) }
            connection.exec("TRUNCATE race_terminal_write")
            VickreyBidTable.deleteAll()
            AuctionTable.deleteAll()
            UserTable.deleteAll()
        }
    }

    private companion object {
        val TERMINAL_WRITE_AUDIT = listOf(
            """
            CREATE TABLE IF NOT EXISTS race_terminal_write (
                seq BIGSERIAL PRIMARY KEY,
                auction_id UUID NOT NULL,
                status TEXT NOT NULL,
                winner_id UUID,
                final_price BIGINT
            )
            """.trimIndent(),
            """
            CREATE OR REPLACE FUNCTION race_record_terminal_write() RETURNS trigger LANGUAGE plpgsql AS ${'$'}fn${'$'}
            BEGIN
                IF NEW.status IN ('SETTLED', 'CANCELLED', 'SOLD') THEN
                    INSERT INTO race_terminal_write (auction_id, status, winner_id, final_price)
                    VALUES (NEW.id, NEW.status, NEW.winner_id, NEW.final_price);
                END IF;
                RETURN NEW;
            END
            ${'$'}fn${'$'}
            """.trimIndent(),
            "CREATE OR REPLACE TRIGGER race_terminal_write AFTER INSERT OR UPDATE ON auction " +
                "FOR EACH ROW EXECUTE FUNCTION race_record_terminal_write()",
        )
    }
}
