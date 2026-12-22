package example.kronyka.infrastructure.cache

import example.kronyka.application.DetailReadBusy
import example.kronyka.application.TerminalAuctionCache
import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.model.VickreyAuction
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.springframework.transaction.support.TransactionSynchronizationManager
import redis.clients.jedis.RedisClient
import redis.clients.jedis.exceptions.JedisException
import redis.clients.jedis.params.SetParams
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.time.Instant
import kotlin.uuid.Uuid

// Only fields used by public detail. The bid count remains a separate live query.
@Serializable
private data class FinalDetail(
    val id: Uuid, val seller: Uuid, val title: String, val start: Instant, val end: Instant,
    val version: Long, val created: Instant, val winner: Uuid?, val price: Long?,
    val dutch: DutchTerms? = null, val reserve: Long? = null, val commit: Instant? = null,
    val reveal: Instant? = null, val second: Uuid? = null
) {
    fun restore(expected: Uuid): Auction {
        require(id == expected && end > start && version >= 0)
        return if (dutch != null) {
            require(start == dutch.startTime && reserve == null && commit == null && reveal == null && second == null)
            require(requireNotNull(price) in dutch.floorPrice..dutch.startPrice)
            DutchAuction(id, seller, title, status = AuctionStatus.SOLD, startTime = start,
                endTime = end, winnerId = requireNotNull(winner), finalPrice = price, version = version,
                createdAt = created, startPrice = dutch.startPrice, floorPrice = dutch.floorPrice,
                stepDecrement = dutch.stepDecrement, stepIntervalSeconds = dutch.stepIntervalSeconds)
        } else {
            require(requireNotNull(reserve) >= 0 && start < requireNotNull(commit))
            require(commit < requireNotNull(reveal) && reveal == end)
            require(if (winner == null) price == null && second == null else price != null && price >= reserve)
            VickreyAuction(id, seller, title, status = AuctionStatus.SETTLED, startTime = start,
                endTime = end, winnerId = winner, finalPrice = price, version = version, createdAt = created,
                reservePrice = reserve, commitEndTime = commit, revealEndTime = reveal, secondBidderId = second)
        }
    }

    companion object {
        fun from(a: Auction): FinalDetail? = with(a) {
            when {
                a is DutchAuction && status == AuctionStatus.SOLD ->
                    FinalDetail(id, sellerId, title, startTime, endTime, version, createdAt, winnerId,
                        finalPrice, dutch = DutchTerms(a))
                a is VickreyAuction && status == AuctionStatus.SETTLED ->
                    FinalDetail(id, sellerId, title, startTime, endTime, version, createdAt, winnerId,
                        finalPrice, reserve = a.reservePrice, commit = a.commitEndTime,
                        reveal = a.revealEndTime, second = a.secondBidderId)
                else -> null
            }
        }
    }
}

class RedisTerminalCache(
    private val redis: RedisClient,
    private val settings: DutchCacheSettings,
    private val metrics: MeterRegistry,
    maxLoads: Int
) : TerminalAuctionCache {
    private class Flight {
        val done = CountDownLatch(1)
        // Published by countDown only for immutable SOLD or SETTLED rows.
        var terminal: Auction? = null
    }

    private val flights = ConcurrentHashMap<Uuid, Flight>()
    private val waiters = Semaphore(settings.maxWaiters)
    private val loads = Semaphore(maxLoads)
    private fun key(id: Uuid) = "${settings.namespace}:terminal-detail:v1:$id"
    private fun count(event: String) = metrics.counter("kronyka.terminal.cache", "event", event).increment()

    private fun busy(): Nothing {
        count("rejected")
        throw DetailReadBusy()
    }

    private fun loadBounded(fallback: Boolean, load: () -> Auction): Auction {
        try {
            if (!loads.tryAcquire(settings.waitMillis, TimeUnit.MILLISECONDS)) busy()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            busy()
        }
        return try {
            count("db_load")
            if (fallback) count("fallback_db_load")
            load()
        } finally {
            loads.release()
        }
    }

    private fun lookup(key: String, id: Uuid): Auction? {
        val encoded = redis.get(key)
        if (encoded != null) {
            try {
                val auction = Json.decodeFromString<FinalDetail>(encoded).restore(id)
                count("hit")
                return auction
            } catch (_: IllegalArgumentException) {
                count("decode_error")
                try {
                    val removed = redis.eval("if redis.call('GET',KEYS[1]) == ARGV[1] then return redis.call('DEL',KEYS[1]) end",
                        listOf(key), listOf(encoded))
                    if (removed == 1L) count("invalidated")
                } catch (_: JedisException) {
                    count("delete_error")
                }
            }
        }
        count("miss")
        return null
    }

    private fun await(flight: Flight): Auction? {
        if (!waiters.tryAcquire()) busy()
        try {
            count("coalesced")
            if (!flight.done.await(settings.waitMillis, TimeUnit.MILLISECONDS)) busy()
            return flight.terminal
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            busy()
        } finally {
            waiters.release()
        }
    }

    override fun read(id: Uuid, load: () -> Auction): Auction {
        if (TransactionSynchronizationManager.isActualTransactionActive()) return load()
        val key = key(id)
        var unavailable = false
        fun cached(): Auction? = try {
            lookup(key, id)
        } catch (_: JedisException) {
            count("read_error")
            unavailable = true
            null
        }

        cached()?.let { return it }
        val flight = Flight()
        val leader = flights.putIfAbsent(id, flight)
        // Live snapshots can change while the caller waits. Each needs a fresh transaction.
        if (leader != null) return await(leader) ?: loadBounded(unavailable, load)
        try {
            // Another load may have finished between the miss and our registration.
            if (!unavailable) cached()?.let {
                flight.terminal = it
                return it
            }
            val auction = loadBounded(unavailable, load)
            val detail = FinalDetail.from(auction) ?: return auction
            flight.terminal = auction
            if (unavailable) return auction
            val ttl = settings.ttlSeconds - Random.nextLong(settings.jitterSeconds + 1)
            try {
                redis.set(key, Json.encodeToString(detail), SetParams.setParams().ex(ttl).nx())
            } catch (_: JedisException) {
                count("write_error")
            }
            return auction
        } finally {
            flights.remove(id, flight)
            flight.done.countDown()
        }
    }

    override fun invalidate(id: Uuid) {
        // Propagate delivery failures to V2's after-commit failure counter.
        if (redis.del(key(id)) > 0) count("invalidated")
    }
}
