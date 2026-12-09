@file:OptIn(ExperimentalUuidApi::class)

package example.kronyka.infrastructure.transaction

import example.kronyka.domain.model.InvalidAuctionStateException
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
    fun `the scheduler settles each due auction through the use cases and isolates failures`() {
        val alreadySettledId = Uuid.generateV7()
        val dueId = Uuid.generateV7()
        val repository = mockk<AuctionRepository> {
            every { findExpiredUnsettledVickreyAuctions(any(), 50) } returns listOf(
                mockk<VickreyAuction> { every { id } returns alreadySettledId },
                mockk<VickreyAuction> { every { id } returns dueId },
            )
        }
        val useCases = mockk<AuctionUseCases> {
            every { settleVickreyAuction(alreadySettledId) } throws InvalidAuctionStateException("Auction is already settled")
            every { settleVickreyAuction(dueId) } returns SettlementResult(null, dueId, null, null)
        }

        VickreySettlementScheduler(repository, useCases, 50).settleExpiredAuctions()

        verify(exactly = 1) { useCases.settleVickreyAuction(alreadySettledId) }
        verify(exactly = 1) { useCases.settleVickreyAuction(dueId) }
    }
}
