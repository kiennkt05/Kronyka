package example.kronyka.infrastructure.security

import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import redis.clients.jedis.RedisClient
import redis.clients.jedis.params.SetParams
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "C02_REDIS_PORT", matches = "[0-9]+")
class RedisAdmissionTest {
    private val settings = AdmissionSettings(namespace = "test-${kotlin.uuid.Uuid.random()}",
        port = System.getenv("C02_REDIS_PORT").toInt(), timeoutMillis = 1000)
    private val metrics = SimpleMeterRegistry()
    private val key = "{${settings.namespace}:admission:v1}:read"

    @Test
    fun `a burst through one connection produces one independent decision per debit`() {
        RedisAdmission(settings.copy(connections = 1, decisionTimeoutMillis = 5000), metrics).use { limiter ->
            val ready = CountDownLatch(256)
            val release = CountDownLatch(1)
            val budget = Budget("read", Quota(300, 1))
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val requests = List(256) { id ->
                    pool.submit<Admission> {
                        ready.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        limiter.acquire(listOf(budget, Budget("reader:$id", Quota(60, 1))))
                    }
                }
                try {
                    ready.await(5, TimeUnit.SECONDS) shouldBe true
                } finally {
                    release.countDown()
                }
                requests.forEach { it.get(6, TimeUnit.SECONDS) shouldBe Admission.Allowed }
            }
            val sizes = metrics.get("kronyka.admission.pipeline.size").summary()
            sizes.totalAmount() shouldBe 256.0
            (sizes.max() > 1 && sizes.max() <= settings.batchSize) shouldBe true
            RedisClient.builder().hostAndPort(settings.host, settings.port).build().use { client ->
                val balance = client.hget(key, "balance").toLong()
                (balance in 44_000L..49_999L) shouldBe true
                (0..255).all { client.exists("{${settings.namespace}:admission:v1}:reader:$it") } shouldBe true
            }
        }
    }

    @Test
    fun `a command failure is unavailable and the connection remains usable`() {
        RedisAdmission(settings.copy(connections = 1), metrics).use { limiter ->
            RedisClient.builder().hostAndPort(settings.host, settings.port).build().use { client ->
                client.set(key, "wrong-type", SetParams.setParams().ex(10))
                limiter.acquire(listOf(Budget("read", settings.read))) shouldBe Admission.Unavailable
                metersFor("command") shouldBe 1.0
                limiter.acquire(listOf(Budget("write", settings.write))) shouldBe Admission.Allowed
            }
        }
    }

    @Test
    fun `slowest depleted budget wins and policy order breaks ties without leaking identities`() {
        RedisAdmission(settings, metrics).use { limiter ->
            val groups = listOf("auth", "login", "register", "read", "anonymous", "reader", "write", "ordinary", "writer")
            for (kind in groups) {
                val budgets = listOf(Budget("$kind:private", Quota(1, 1)))
                limiter.acquire(budgets) shouldBe Admission.Allowed
                limiter.acquire(budgets) shouldBe Admission.Limited(1)
                val label = if (kind == "reader") "authenticated" else kind
                metrics.get("kronyka.admission.limited").tag("quota", label).counter().count() shouldBe 1.0
            }
            for (rate in listOf(1, 2)) {
                val budgets = listOf(Budget("write:$rate", Quota(1, rate)), Budget("writer:$rate", Quota(1, 1)))
                limiter.acquire(budgets) shouldBe Admission.Allowed
                limiter.acquire(budgets) shouldBe Admission.Limited(1, rate - 1)
            }
            metrics.meters.flatMap { it.id.tags }.any { ":" in it.value || "private" in it.value } shouldBe false
            metrics.get("kronyka.admission.limited").counters().sumOf { it.count() } shouldBe 11.0
            metrics.get("kronyka.admission").tag("result", "limited").counters().sumOf { it.count() } shouldBe 11.0
            metrics.get("kronyka.admission.duration").timer().count() shouldBe 22L
            metrics.get("kronyka.admission.redis.duration").timer().count() shouldBe 22L
        }
    }

    private fun metersFor(reason: String) =
        metrics.get("kronyka.admission.failure").tag("reason", reason).counter().count()

    @Test
    fun `concurrent clients cannot overspend the shared budget`() {
        RedisAdmission(settings, metrics).use { first ->
            RedisAdmission(settings, metrics).use { second ->
                val clients = listOf(first, second)
                val global = Budget("read", Quota(7, 1))
                Executors.newFixedThreadPool(8).use { executor ->
                    val attempts = (0..39).map { i ->
                        executor.submit<Admission> {
                            clients[i % 2].acquire(listOf(global, Budget("user:$i", Quota(1, 1))))
                        }
                    }.map { it.get() }
                    attempts.count { it == Admission.Allowed } shouldBe 7
                    attempts.count { it == Admission.Limited(1) } shouldBe 33
                }
                RedisClient.builder().hostAndPort(settings.host, settings.port).build().use { client ->
                    (client.pttl(key) in 1L..7000L) shouldBe true
                }
            }
        }
    }

    @Test
    fun `rejected requests do not debit any budget and idle buckets expire`() {
        val global = Budget("read", Quota(2, 1))
        val a = Budget("reader:a", Quota(1, 1))
        val b = Budget("reader:b", Quota(1, 1))
        RedisAdmission(settings, metrics).use { limiter ->
            limiter.acquire(listOf(global, a)) shouldBe Admission.Allowed
            limiter.acquire(listOf(global, a)) shouldBe Admission.Limited(1, 1)
            limiter.acquire(listOf(global, b)) shouldBe Admission.Allowed
            limiter.acquire(listOf(global, a)) shouldBe Admission.Limited(1)
            Thread.sleep(1100)
            limiter.acquire(listOf(global, a)) shouldBe Admission.Allowed
            Thread.sleep(2100)
            RedisClient.builder().hostAndPort(settings.host, settings.port).build().use {
                it.exists(key) shouldBe false
            }
        }
    }
}
