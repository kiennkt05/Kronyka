package example.kronyka.integration.postgres.support

import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionException
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.SettlementResult
import example.kronyka.domain.model.VickreyBid
import example.kronyka.presentation.advice.GlobalExceptionHandler
import org.springframework.dao.DataIntegrityViolationException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A one-shot pause point placed inside an operation through a repository hook.
 *
 * The operation thread calls [hold]; only the first call pauses. The pause ends when the test
 * calls [release] or after [maxHold], so a fixed implementation that makes the other operation
 * wait on a lock cannot deadlock the test: the paused operation simply continues after [maxHold].
 */
class Pause(val name: String, private val maxHold: Duration = 5.seconds) {
    private val armed = AtomicBoolean(true)
    private val arrived = CountDownLatch(1)
    private val resumed = CountDownLatch(1)

    @Volatile
    var releasedByTimeout: Boolean = false
        private set

    fun hold() {
        if (!armed.compareAndSet(true, false)) return
        arrived.countDown()
        if (!resumed.await(maxHold.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
            releasedByTimeout = true
        }
    }

    fun awaitArrival(timeout: Duration): Boolean =
        arrived.await(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    fun release() = resumed.countDown()
}

/** Outcome of a two-operation interleaving. */
data class RaceOutcome<A, B>(
    val first: Result<A>,
    val second: Result<B>,
    /** True when the second operation could not finish while the first was paused (for example, blocked on a lock). */
    val secondWaitedForFirst: Boolean,
)

object Race {
    /**
     * Runs [first] until it reaches [pause], then runs [second] while [first] is held, then lets
     * [first] continue. Every wait is bounded.
     *
     * @param beforeSecond runs after [first] is paused and before [second] starts (e.g. wait for a deadline).
     * @param secondGrace how long [second] may run while [first] is held before it is considered blocked.
     */
    fun <A, B> interleave(
        first: () -> A,
        pause: Pause,
        second: () -> B,
        beforeSecond: () -> Unit = {},
        secondGrace: Duration = 3.seconds,
        timeout: Duration = 30.seconds,
    ): RaceOutcome<A, B> {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val firstFuture = pool.submit(Callable { runCatching { first() } })
            val arrivalDeadline = Clock.System.now() + timeout
            while (!pause.awaitArrival(50.milliseconds)) {
                if (firstFuture.isDone) {
                    error("First operation finished before reaching pause '${pause.name}': ${firstFuture.get().describe()}")
                }
                check(Clock.System.now() < arrivalDeadline) { "First operation never reached pause '${pause.name}'" }
            }
            beforeSecond()
            val secondFuture = pool.submit(Callable { runCatching { second() } })
            val secondFinishedWhileFirstHeld = try {
                secondFuture.get(secondGrace.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                true
            } catch (_: TimeoutException) {
                false
            }
            pause.release()
            val firstResult = firstFuture.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            val secondResult = secondFuture.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            // A harness problem, not an invariant violation: the test lost control of the schedule.
            check(!pause.releasedByTimeout) { "Harness error: pause '${pause.name}' was released by its own timeout" }
            return RaceOutcome(firstResult, secondResult, !secondFinishedWhileFirstHeld)
        } finally {
            pause.release()
            pool.shutdownNow()
        }
    }

    /** Starts every operation at the same moment and waits (bounded) for all of them. */
    fun <T> all(operations: List<() -> T>, timeout: Duration = 60.seconds): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(operations.size)
        try {
            val start = CountDownLatch(1)
            val futures = operations.map { operation ->
                pool.submit(Callable {
                    start.await()
                    runCatching { operation() }
                })
            }
            start.countDown()
            return futures.map { it.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Waits (in 10 ms steps) until [clock] has passed [instant] by [margin]. Tests pass the database
     * clock, because deadlines are judged by the database clock.
     */
    fun waitUntilAfter(instant: Instant, clock: () -> Instant, margin: Duration = 200.milliseconds) {
        val target = instant + margin
        while (clock() < target) {
            Thread.sleep(10)
        }
    }
}

private val exceptionHandler = GlobalExceptionHandler()

/** HTTP status the existing GlobalExceptionHandler would return for this failure, if it maps it. */
fun Throwable.httpStatus(): Int? = when (this) {
    is AuctionException -> exceptionHandler.handleAuctionException(this).statusCode.value()
    is DataIntegrityViolationException -> exceptionHandler.handleDataIntegrityViolation(this).statusCode.value()
    else -> null
}

fun Result<*>.describe(): String = fold(
    onSuccess = { "OK(${summarize(it)})" },
    onFailure = { "FAIL(${it.httpStatus() ?: "unmapped"} ${it::class.simpleName}: ${it.message})" },
)

private fun summarize(value: Any?): String = when (value) {
    is VickreyBid -> "bid=${value.id}, revealed=${value.isRevealed}, createdAt=${value.createdAt}"
    is SettlementResult -> "winner=${value.winnerId}, price=${value.finalPrice}"
    is DutchAuction -> "status=${value.status}, winner=${value.winnerId}, version=${value.version}"
    is Auction -> "status=${value.status}, version=${value.version}"
    else -> value.toString()
}

/** Prints one evidence line per scenario run; Gradle keeps it in the test report (system-out). */
object RaceEvidence {
    fun record(scenario: String, vararg facts: String) {
        println("[race-evidence] $scenario | ${facts.joinToString(" | ")}")
    }
}
