package example.kronyka.infrastructure.config

import example.kronyka.domain.event.AuctionChangePublisher
import example.kronyka.domain.service.AuctionService
import example.kronyka.domain.service.AuctionUseCases
import example.kronyka.domain.service.DutchAuctionService
import example.kronyka.domain.service.VickreyAuctionService
import example.kronyka.infrastructure.event.LoggingAuctionChangePublisher
import example.kronyka.infrastructure.time.DatabaseTimeSource
import example.kronyka.infrastructure.transaction.AfterCommitPublisher
import example.kronyka.infrastructure.transaction.TransactionalAuctionUseCases
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * Wires the single transactional boundary for auction writes (ADR-003). The REST controller and the
 * settlement scheduler both call [AuctionUseCases]; neither opens its own transaction.
 */
@Configuration
class AuctionUseCaseConfig {
    /**
     * Receives every committed auction change. Until the cache layer provides its own publisher
     * (see NOTIFICATION-CONTRACT.md), changes are only logged; replace this bean to consume them.
     */
    @Bean
    fun auctionChangePublisher(): AuctionChangePublisher = LoggingAuctionChangePublisher()

    /** Database time for code without an open transaction (the settlement scheduler's due-auction query). */
    @Bean
    fun databaseTimeSource(transactionManager: PlatformTransactionManager): DatabaseTimeSource =
        DatabaseTimeSource(TransactionTemplate(transactionManager).apply { isReadOnly = true })

    @Bean
    fun auctionUseCases(
        transactionManager: PlatformTransactionManager,
        auctionService: AuctionService,
        vickreyAuctionService: VickreyAuctionService,
        dutchAuctionService: DutchAuctionService,
        auctionChangePublisher: AuctionChangePublisher,
        meterRegistry: MeterRegistry,
    ): AuctionUseCases = TransactionalAuctionUseCases(
        transactions = TransactionTemplate(transactionManager),
        auctionService = auctionService,
        vickreyAuctionService = vickreyAuctionService,
        dutchAuctionService = dutchAuctionService,
        changes = AfterCommitPublisher(auctionChangePublisher, meterRegistry),
    )
}
