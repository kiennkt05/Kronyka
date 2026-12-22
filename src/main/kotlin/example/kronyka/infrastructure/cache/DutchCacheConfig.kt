package example.kronyka.infrastructure.cache

import com.zaxxer.hikari.HikariDataSource
import example.kronyka.application.DutchPriceReader
import example.kronyka.application.TerminalAuctionCache
import example.kronyka.domain.service.DutchAuctionService
import example.kronyka.domain.service.DutchPriceCalculator
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.apache.commons.pool2.impl.GenericObjectPoolConfig
import redis.clients.jedis.Connection
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.RedisClient
import java.time.Duration
import javax.sql.DataSource

@ConfigurationProperties("kronyka.cache.dutch-price")
data class DutchCacheSettings(
    val namespace: String = "kronyka-local",
    val host: String = "localhost",
    val port: Int = 6379,
    val ttlSeconds: Long = 600,
    val jitterSeconds: Long = 60,
    val timeoutMillis: Int = 100,
    val waitMillis: Long = 200,
    val maxWaiters: Int = 32,
    val maxLoads: Int = Int.MAX_VALUE,
    val maxFlights: Int = 32,
    val dbQueueCapacity: Int = 16,
    val dbWaitMillis: Long = 200,
    val batchWaitMillis: Long = 3000
) {
    init {
        require(namespace.isNotBlank() && port in 1..65535)
        require(jitterSeconds in 0 until ttlSeconds)
        require(timeoutMillis > 0 && waitMillis > 0 && maxWaiters > 0 && maxLoads > 0)
        require(maxFlights > 0 && dbQueueCapacity >= 0 && dbWaitMillis > 0 && batchWaitMillis > 0)
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "kronyka.cache.dutch-price", name = ["enabled"], havingValue = "true")
@EnableConfigurationProperties(DutchCacheSettings::class)
class DutchCacheConfig {
    @Bean
    @ConditionalOnProperty(prefix = "kronyka.cache.terminal", name = ["enabled"], havingValue = "true")
    fun terminalCache(
        redis: RedisClient, settings: DutchCacheSettings, metrics: MeterRegistry, dataSource: DataSource
    ): TerminalAuctionCache = RedisTerminalCache(redis, settings, metrics, loadLimit(settings, dataSource))

    private fun loadLimit(settings: DutchCacheSettings, dataSource: DataSource): Int {
        val poolSize = dataSource.unwrap(HikariDataSource::class.java).maximumPoolSize
        return minOf(settings.maxLoads, maxOf(1, poolSize / 2))
    }

    @Bean(destroyMethod = "close")
    fun dutchRedisClient(settings: DutchCacheSettings): RedisClient {
        val config = GenericObjectPoolConfig<Connection>().apply {
            setMaxWait(Duration.ofMillis(settings.timeoutMillis.toLong()))
        }
        return RedisClient.builder()
            .hostAndPort(settings.host, settings.port)
            .clientConfig(DefaultJedisClientConfig.builder().timeoutMillis(settings.timeoutMillis).build())
            .poolConfig(config)
            .build()
    }

    @Bean
    fun cachedPriceReader(
        redis: RedisClient, settings: DutchCacheSettings, metrics: MeterRegistry,
        service: DutchAuctionService, calculator: DutchPriceCalculator, dataSource: DataSource,
        transactionManager: PlatformTransactionManager
    ): DutchPriceReader {
        val reader = DutchPriceCache(
            RedisTermsStore(redis, settings, metrics), { DutchTerms(service.getDutchAuction(it)) },
            calculator, metrics, loadLimit(settings, dataSource),
            settings.maxWaiters, settings.waitMillis,
            maxFlights = settings.maxFlights, dbQueueCapacity = settings.dbQueueCapacity,
            dbWaitMillis = settings.dbWaitMillis, batchWaitMillis = settings.batchWaitMillis,
            query = ExposedDutchTermsQuery(TransactionTemplate(transactionManager).apply { isReadOnly = true })
        )
        return DutchPriceReader { id ->
            if (TransactionSynchronizationManager.isActualTransactionActive()) service.getCurrentPrice(id)
            else reader.price(id)
        }
    }
}
