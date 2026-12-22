package example.kronyka.infrastructure.cache

import io.micrometer.core.instrument.MeterRegistry
import kotlinx.serialization.json.Json
import redis.clients.jedis.RedisClient
import redis.clients.jedis.params.SetParams
import redis.clients.jedis.exceptions.JedisConnectionException
import redis.clients.jedis.exceptions.JedisException
import kotlin.random.Random
import kotlin.uuid.Uuid

internal class RedisTermsStore(
    private val redis: RedisClient,
    private val settings: DutchCacheSettings,
    private val metrics: MeterRegistry
) : TermsStore {
    private fun key(id: Uuid) = "${settings.namespace}:dutch-price-params:v1:$id"

    override fun read(id: Uuid): DutchTerms? = try {
        val key = key(id)
        val value = redis.get(key)
        if (value == null) {
            count("miss")
            null
        } else {
            try {
                Json.decodeFromString<DutchTerms>(value).also { count("hit") }
            } catch (_: IllegalArgumentException) {
                count("decode_error")
                // Delete only the corrupt value we observed, preserving a concurrent refill.
                val removed = redis.eval(
                    "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
                    listOf(key), listOf(value)
                )
                if (removed == 1L) count("invalidated")
                null
            }
        }
    } catch (failure: JedisException) {
        recordFailure(failure)
        count("read_error")
        throw CacheReadUnavailable(failure)
    }

    override fun write(id: Uuid, terms: DutchTerms) {
        val ttl = settings.ttlSeconds - Random.nextLong(settings.jitterSeconds + 1)
        try {
            redis.set(key(id), Json.encodeToString(terms), SetParams.setParams().ex(ttl))
        } catch (failure: JedisException) {
            recordFailure(failure)
            count("write_error")
        }
    }

    private fun recordFailure(error: JedisException) {
        val causes = generateSequence<Throwable>(error) { it.cause }
        when {
            causes.any { it is java.net.SocketTimeoutException } -> count("redis_timeout")
            causes.any { it is JedisConnectionException } -> count("redis_connect")
        }
    }

    private fun count(event: String) = metrics.counter("kronyka.dutch.price.cache", "event", event).increment()
}
