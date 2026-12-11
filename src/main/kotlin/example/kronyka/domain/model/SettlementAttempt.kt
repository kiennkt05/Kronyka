package example.kronyka.domain.model

import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Outcome of one idempotent settlement attempt by a worker (ADR-004).
 *
 * Only [Settled] wrote anything. The other outcomes are safe no-ops: another worker or a cancel got
 * there first, or the auction is not due yet by the database clock. A real failure is an exception.
 */
sealed interface SettlementAttempt {
    val auctionId: Uuid

    /** This attempt wrote the terminal transition. [lag] runs from the reveal deadline to the write (database clock). */
    data class Settled(val result: SettlementResult, val lag: Duration) : SettlementAttempt {
        override val auctionId: Uuid get() = result.auctionId
    }

    /** The auction was already settled; nothing was written. [result] is the stored settlement. */
    data class AlreadySettled(val result: SettlementResult) : SettlementAttempt {
        override val auctionId: Uuid get() = result.auctionId
    }

    /** The auction was cancelled; there is nothing to settle. */
    data class AlreadyCancelled(override val auctionId: Uuid) : SettlementAttempt

    /** The reveal phase has not ended yet by the authoritative clock (for example, the worker's clock ran ahead). */
    data class NotDue(override val auctionId: Uuid, val revealEndTime: Instant) : SettlementAttempt
}

/** Due, unsettled, not cancelled Vickrey auctions at one moment. [oldestDeadline] is null when [count] is 0. */
data class SettlementBacklog(val count: Long, val oldestDeadline: Instant?)
