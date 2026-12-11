package example.kronyka.infrastructure.transaction

import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangePublisher
import example.kronyka.domain.event.AuctionChangeType
import example.kronyka.domain.event.RecordingAuctionChangePublisher
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import kotlin.uuid.Uuid

@SpringBootTest
class AfterCommitPublisherTest {

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val tx by lazy { TransactionTemplate(transactionManager) }

    private val change = AuctionChange(Uuid.random(), AuctionChangeType.DUTCH_PURCHASED)

    @Test
    fun `publishes only once the transaction has committed`() {
        val recorder = RecordingAuctionChangePublisher()
        val publisher = publisher(recorder)

        tx.executeWithoutResult {
            publisher.publishAfterCommit(change)
            recorder.changes.shouldBeEmpty()
        }

        recorder.changes shouldBe listOf(change)
    }

    @Test
    fun `a rolled-back transaction publishes nothing`() {
        val recorder = RecordingAuctionChangePublisher()
        val publisher = publisher(recorder)

        tx.executeWithoutResult { status ->
            publisher.publishAfterCommit(change)
            status.setRollbackOnly()
        }

        recorder.changes.shouldBeEmpty()
    }

    @Test
    fun `a failure after registration rolls back and publishes nothing`() {
        val recorder = RecordingAuctionChangePublisher()
        val publisher = publisher(recorder)

        shouldThrow<IllegalStateException> {
            tx.executeWithoutResult {
                publisher.publishAfterCommit(change)
                error("business failure after the write")
            }
        }

        recorder.changes.shouldBeEmpty()
    }

    @Test
    fun `a failing listener does not surface to the committed caller and is counted`() {
        val publisher = publisher(AuctionChangePublisher { error("listener down") })

        shouldNotThrowAny {
            tx.executeWithoutResult { publisher.publishAfterCommit(change) }
        }
        publisher.failureCount() shouldBe 1L
    }

    @Test
    fun `refuses to publish outside a transaction`() {
        val publisher = publisher(RecordingAuctionChangePublisher())

        shouldThrow<IllegalStateException> { publisher.publishAfterCommit(change) }
    }

    private fun publisher(target: AuctionChangePublisher) = AfterCommitPublisher(target, SimpleMeterRegistry())
}
