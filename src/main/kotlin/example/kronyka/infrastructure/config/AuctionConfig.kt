package example.kronyka.infrastructure.config

import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import example.kronyka.domain.service.AuctionService
import example.kronyka.domain.service.VickreyAuctionService
import example.kronyka.application.DutchPriceReader
import example.kronyka.application.AuctionReads
import example.kronyka.application.TerminalAuctionCache
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import example.kronyka.domain.service.DutchAuctionService
import example.kronyka.domain.service.DutchPriceCalculator
import example.kronyka.infrastructure.time.DatabaseClock

@Configuration
class AuctionConfig {
    @Bean
    fun auctionReads(auctions: AuctionService, vickrey: VickreyAuctionService,
                     prices: DutchPriceReader, terminal: TerminalAuctionCache?) =
        AuctionReads(auctions, vickrey, prices, terminal)

    @Bean
    @ConditionalOnProperty(prefix = "kronyka.cache.dutch-price", name = ["enabled"], havingValue = "false", matchIfMissing = true)
    fun directPriceReader(service: DutchAuctionService, metrics: MeterRegistry): DutchPriceReader {
        val loads = metrics.counter("kronyka.dutch.price.cache", "event", "db_load")
        return DutchPriceReader { id ->
            loads.increment()
            service.getCurrentPrice(id)
        }
    }

    @Bean
    fun auctionService(
        auctionRepository: AuctionRepository,
        vickreyAuctionService: VickreyAuctionService
    ): AuctionService = AuctionService(auctionRepository, vickreyAuctionService)

    @Bean
    fun vickreyAuctionService(
        auctionRepository: AuctionRepository,
        bidRepository: VickreyBidRepository
    ): VickreyAuctionService = VickreyAuctionService(auctionRepository, bidRepository, DatabaseClock())
    @Bean
    fun dutchPriceCalculator(): DutchPriceCalculator =
        DutchPriceCalculator()

    @Bean
    fun dutchAuctionService(
        auctionRepository: AuctionRepository,
        dutchPriceCalculator: DutchPriceCalculator
    ): DutchAuctionService =
        DutchAuctionService(auctionRepository, dutchPriceCalculator, DatabaseClock())
}
