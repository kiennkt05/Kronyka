package example.kronyka.infrastructure.cache

import example.kronyka.application.DutchPriceReader
import example.kronyka.application.PriceReadBusy
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.AuctionNotFoundException
import example.kronyka.domain.model.InvalidAuctionStateException
import example.kronyka.domain.service.DutchPriceCalculator
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import kotlinx.serialization.Serializable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
internal data class DutchTerms(
    val startPrice: Long,
    val floorPrice: Long,
    val stepDecrement: Long,
    val stepIntervalSeconds: Long,
    val startTime: Instant
) {
    init {
        require(floorPrice in 0..startPrice)
        require(stepDecrement > 0 && stepIntervalSeconds > 0)
    }

    constructor(auction: DutchAuction) : this(
        auction.startPrice, auction.floorPrice, auction.stepDecrement,
        auction.stepIntervalSeconds, auction.startTime
    )
}

internal class CacheReadUnavailable(cause: Exception) : RuntimeException(cause)

internal interface TermsStore {
    fun read(id: Uuid): DutchTerms?
    fun write(id: Uuid, terms: DutchTerms)
}

internal class DutchPriceCache(
    private val store: TermsStore,
    private val load: (Uuid) -> DutchTerms,
    private val calculator: DutchPriceCalculator,
    private val metrics: MeterRegistry,
    maxLoads: Int,
    private val maxWaiters: Int,
    private val waitMillis: Long,
    private val maxFlights: Int = 32,
    dbQueueCapacity: Int = 16,
    private val dbWaitMillis: Long = 200,
    private val batchWaitMillis: Long = 3000,
    private val query: DutchTermsQuery? = null,
    private val now: () -> Instant = { Clock.System.now() }
) : DutchPriceReader {
    private class Flight {
        val result = CompletableFuture<DutchTerms>()
        var waiters = 0
    }

    private class Rejected(val reason: String) : RuntimeException(null, null, false, false)

    private val flights = mutableMapOf<Uuid, Flight>()
    private class Batch {
        val ids = linkedSetOf<Uuid>()
        val result = CompletableFuture<Map<Uuid, DutchTerms?>>()
    }

    private val batchLock = Any()
    private var pending: Batch? = null
    private val dbSlots = Semaphore(maxLoads, true)
    private val queue = Semaphore(dbQueueCapacity)
    private val batchSize = metrics.summary("kronyka.dutch.price.batch.size")
    private val flightWait = metrics.timer("kronyka.dutch.price.wait", "stage", "flight")
    private val batchWait = metrics.timer("kronyka.dutch.price.wait", "stage", "batch")
    private val slotWait = metrics.timer("kronyka.dutch.price.wait", "stage", "db")

    private inline fun <T> timed(timer: Timer, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            timer.record(System.nanoTime() - start, TimeUnit.NANOSECONDS)
        }
    }

    init {
        metrics.gauge("kronyka.dutch.price.db.active", dbSlots) { (maxLoads - it.availablePermits()).toDouble() }
        metrics.gauge("kronyka.dutch.price.db.waiting", queue) { (dbQueueCapacity - it.availablePermits()).toDouble() }
        metrics.gauge("kronyka.dutch.price.flights", flights) { synchronized(it) { it.size.toDouble() } }
    }

    override fun price(id: Uuid): Long = try {
        readPrice(id)
    } catch (failure: Rejected) {
        // Count each refused HTTP read once, including followers of a rejected leader.
        count(failure.reason)
        count("rejected")
        throw PriceReadBusy()
    }

    private fun readPrice(id: Uuid): Long {
        val time = now()
        val cached = try {
            store.read(id)
        } catch (_: CacheReadUnavailable) {
            return calculate(onMiss(id, cacheUnavailable = true), time)
        }
        return calculate(cached ?: onMiss(id, cacheUnavailable = false), time)
    }

    private fun calculate(terms: DutchTerms, time: Instant): Long {
        return calculator.calculatePrice(
            terms.startPrice, terms.floorPrice, terms.stepDecrement,
            terms.stepIntervalSeconds, terms.startTime, time
        )
    }

    private fun onMiss(id: Uuid, cacheUnavailable: Boolean): DutchTerms {
        val leader: Boolean
        val flight = synchronized(flights) {
            val existing = flights[id]
            leader = existing == null
            if (existing == null) {
                if (flights.size >= maxFlights) throw Rejected("flight_limit")
                Flight().also { flights[id] = it }
            } else {
                if (existing.waiters >= maxWaiters) throw Rejected("waiter_limit")
                existing.waiters++
                existing
            }
        }
        if (!leader) return await(flight, id, cacheUnavailable)
        try {
            // A previous leader may have populated Redis between our miss and registration.
            var fallback = cacheUnavailable
            val rechecked = if (cacheUnavailable) null else try {
                store.read(id)
            } catch (_: CacheReadUnavailable) {
                fallback = true
                null
            }
            // Keep the flight registered through publication, but release the DB slot before Redis I/O.
            val terms = rechecked ?: readDatabase(id, fallback).also { if (!fallback) store.write(id, it) }
            flight.result.complete(terms)
            return terms
        } catch (failure: Throwable) {
            flight.result.completeExceptionally(failure)
            throw failure
        } finally {
            synchronized(flights) { flights.remove(id) }
        }
    }

    private fun await(flight: Flight, id: Uuid, cacheUnavailable: Boolean): DutchTerms {
        try {
            count("coalesced")
            return try {
                timed(flightWait) { flight.result.get(waitMillis, TimeUnit.MILLISECONDS) }
            } catch (_: TimeoutException) {
                count("wait_timeout")
                readDatabase(id, cacheUnavailable, flight)
            }
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Rejected("interrupted")
        } finally {
            synchronized(flights) { flight.waiters-- }
        }
    }

    // Only distinct flight leaders join. The flight limit bounds the number of IDs.
    private fun loadBatch(id: Uuid, query: DutchTermsQuery): DutchTerms {
        val leader: Boolean
        val batch = synchronized(batchLock) {
            leader = pending == null
            val current = pending ?: Batch().also { pending = it }
            current.ids.add(id)
            current
        }
        val rows = if (leader) {
            try {
                acquireDatabaseSlot()
                val result = try {
                    query.fetch {
                        val ids = synchronized(batchLock) {
                            pending = null
                            batch.ids.toList()
                        }
                        batchSize.record(ids.size.toDouble())
                        count("db_query")
                        metrics.counter("kronyka.dutch.price.cache", "event", "db_load").increment(ids.size.toDouble())
                        ids
                    }
                } finally {
                    dbSlots.release()
                }
                batch.result.complete(result)
                result
            } catch (failure: Throwable) {
                synchronized(batchLock) { if (pending === batch) pending = null }
                batch.result.completeExceptionally(failure)
                throw failure
            }
        } else {
            count("batch_join")
            try {
                timed(batchWait) { batch.result.get(batchWaitMillis, TimeUnit.MILLISECONDS) }
            } catch (_: TimeoutException) {
                throw Rejected("batch_timeout")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw Rejected("interrupted")
            } catch (failure: ExecutionException) {
                throw failure.cause ?: failure
            } finally {
                // A cancelled key must not consume space while the connection is still pending.
                synchronized(batchLock) { if (pending === batch) batch.ids.remove(id) }
            }
        }
        if (id !in rows) throw AuctionNotFoundException()
        return rows[id] ?: throw InvalidAuctionStateException("Auction is not a Dutch auction")
    }

    private fun readDatabase(id: Uuid, fallback: Boolean, flight: Flight? = null): DutchTerms {
        if (query != null && flight == null) {
            if (fallback) count("fallback_db_load")
            return loadBatch(id, query)
        }
        if (flight != null && flight.result.isDone) return flight.result.get()
        try {
            acquireDatabaseSlot()
        } catch (busy: Rejected) {
            if (busy.reason != "interrupted" && flight != null && flight.result.isDone) return flight.result.get()
            throw busy
        }
        try {
            // The leader may have completed while this follower was queued.
            if (flight != null && flight.result.isDone) return flight.result.get()
            if (flight != null) count("wait_fallback")
            if (fallback) count("fallback_db_load")
            count("db_load")
            count("db_query")
            batchSize.record(1.0)
            return load(id)
        } finally {
            dbSlots.release()
        }
    }

    private fun acquireDatabaseSlot() {
        try {
            // The timed zero-wait overload respects fairness for already queued readers.
            if (dbSlots.tryAcquire(0, TimeUnit.MILLISECONDS)) return
            if (!queue.tryAcquire()) throw Rejected("db_queue_full")
            try {
                val acquired = timed(slotWait) { dbSlots.tryAcquire(dbWaitMillis, TimeUnit.MILLISECONDS) }
                if (!acquired) throw Rejected("db_wait_timeout")
            } finally {
                queue.release()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Rejected("interrupted")
        }
    }

    private fun count(event: String) = metrics.counter("kronyka.dutch.price.cache", "event", event).increment()
}
