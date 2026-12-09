package example.kronyka.infrastructure.persistence

import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect

/**
 * Row lock modes used by the locking repository reads (see ADR-003).
 *
 * PostgreSQL: SHARED is `FOR SHARE` (bid writers of one auction run in parallel), EXCLUSIVE is `FOR UPDATE`.
 * Other databases (H2 in the default test suite) use `FOR UPDATE` for both: stricter, still correct.
 */
internal enum class RowLock {
    SHARED,
    EXCLUSIVE;

    fun option(): ForUpdateOption =
        if (this == SHARED && currentDialect is PostgreSQLDialect) ForUpdateOption.PostgreSQL.ForShare else ForUpdateOption.ForUpdate
}
