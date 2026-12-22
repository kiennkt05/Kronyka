package example.kronyka.infrastructure.cache

import example.kronyka.domain.service.DutchPriceCalculator
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@EnabledIfEnvironmentVariable(named = "C02_REDIS_PORT", matches = "[0-9]+")
class RedisTermsIntegrationTest {
    @Test
    fun `independent clients share exact terms and recover from malformed entries`() {
        val settings = DutchCacheSettings(namespace = "test-${Uuid.random()}",
            port = System.getenv("C02_REDIS_PORT").toInt())
        val config = DutchCacheConfig()
        val meters = SimpleMeterRegistry()
        val id = Uuid.random()
        val key = "${settings.namespace}:dutch-price-params:v1:$id"
        val terms = DutchTerms(9007199254740993, 0, 1, 60, Instant.parse("2026-12-01T12:34:56.123456789Z"))
        config.dutchRedisClient(settings).use { first ->
            config.dutchRedisClient(settings).use { second ->
                val a = RedisTermsStore(first, settings, meters)
                val b = RedisTermsStore(second, settings, meters)
                try {
                    a.read(id) shouldBe null
                    a.write(id, terms)
                    b.read(id) shouldBe terms
                    RedisTermsStore(second, settings.copy(namespace = "other-${settings.namespace}"), meters)
                        .read(id) shouldBe null
                    first.let { redis ->
                        (redis.ttl(key) in 539L..600L) shouldBe true
                        redis.set(key, """{"unknown_version":2}""")
                    }
                    b.read(id) shouldBe null
                    first.exists(key) shouldBe false
                    val reader = DutchPriceCache(b, { terms }, DutchPriceCalculator(), meters, 1, 2, 200) { terms.startTime }
                    reader.price(id) shouldBe terms.startPrice
                    a.read(id) shouldBe terms
                    meters.get("kronyka.dutch.price.cache").tag("event","invalidated").counter().count() shouldBe 1.0
                } finally {
                    first.del(key)
                }
            }
        }
    }
}
