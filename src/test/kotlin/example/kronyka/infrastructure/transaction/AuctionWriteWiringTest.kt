@file:OptIn(ExperimentalUuidApi::class)

package example.kronyka.infrastructure.transaction

import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Clock
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.kotest.assertions.assertSoftly
import example.kronyka.infrastructure.time.DatabaseTimeSource
import example.kronyka.infrastructure.scheduler.SettlementMetrics
import example.kronyka.domain.model.SettlementBacklog
import example.kronyka.domain.model.SettlementAttempt
import example.kronyka.domain.model.SettlementResult
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.service.AuctionUseCases
import example.kronyka.infrastructure.scheduler.VickreySettlementScheduler
import example.kronyka.presentation.controller.AuctionController
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.annotation.Transactional
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The race suite drives [AuctionUseCases] directly, so this checks that the real entry points delegate
 * every write to it and open no transaction of their own (ADR-003). That each controller write endpoint
 * calls the use cases is also enforced by the strict mocks in `AuctionControllerTest`.
 */
class AuctionWriteWiringTest {

    @Test
    fun `the controller and the scheduler open no transaction of their own`() {
        listOf(AuctionController::class.java, VickreySettlementScheduler::class.java).forEach { type ->
            withClue("${type.simpleName} must leave transactions to AuctionUseCases") {
                type.isAnnotationPresent(Transactional::class.java) shouldBe false
                type.declaredMethods.filter { it.isAnnotationPresent(Transactional::class.java) }.map { it.name }.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `the scheduler settles each due auction through the use cases, counts no-ops and retries failures`() {
        val alreadySettledId = Uuid.generateV7()
        val dueId = Uuid.generateV7()
        val failingId = Uuid.generateV7()
        val repository = mockk<AuctionRepository> {
            every { findSettlementBacklog(any()) } returns SettlementBacklog(3, Clock.System.now() - 1.minutes)
            every { findExpiredUnsettledVickreyAuctions(any(), 50) } returns listOf(
                mockk<VickreyAuction> { every { id } returns failingId },
                mockk<VickreyAuction> { every { id } returns alreadySettledId },
                mockk<VickreyAuction> { every { id } returns dueId },
            )
        }
        val useCases = mockk<AuctionUseCases> {
            every { settleVickreyAuction(failingId) } throws IllegalStateException("database unavailable")
            every { settleVickreyAuction(alreadySettledId) } returns
                SettlementAttempt.AlreadySettled(SettlementResult(null, alreadySettledId, null, null))
            every { settleVickreyAuction(dueId) } returns
                SettlementAttempt.Settled(SettlementResult(null, dueId, null, null), lag = 2.seconds)
        }
        val registry = SimpleMeterRegistry()
        val metrics = SettlementMetrics(registry)
        val databaseTime = mockk<DatabaseTimeSource> { every { now() } returns Clock.System.now() }
        val scheduler = VickreySettlementScheduler(repository, useCases, metrics, databaseTime, batchSize = 50)

        scheduler.settleExpiredAuctions()
        scheduler.settleExpiredAuctions()

        verify(exactly = 2) { useCases.settleVickreyAuction(failingId) }
        verify(exactly = 2) { useCases.settleVickreyAuction(dueId) }
        assertSoftly {
            metrics.count("settled") shouldBe 2
            metrics.count("already_settled") shouldBe 2
            metrics.count("error") shouldBe 2
            registry.get("kronyka.settlement.retries").counter().count() shouldBe 1.0
            registry.get("kronyka.settlement.backlog").gauge().value() shouldBe 3.0
            registry.get("kronyka.settlement.lag").timer().count() shouldBe 2
        }
    }
}
