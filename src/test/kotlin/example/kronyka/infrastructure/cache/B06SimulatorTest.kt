package example.kronyka.infrastructure.cache

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.uuid.Uuid

class B06SimulatorTest {
    private val id = Uuid.random()

    @Test
    fun `only committed changes including scheduler settlement reach the wire`() {
        val received = mutableListOf<B06Event>()
        val bus = B06Simulator {
            Json.parseToJsonElement(it).jsonObject.keys shouldBe setOf("auction_id", "change_type")
            received += Json.decodeFromString<B06Event>(it)
        }
        val events = Change.entries.map { B06Event(id, it) }
        for (outcome in listOf(Outcome.ROLLED_BACK, Outcome.REJECTED, Outcome.UNCHANGED)) {
            for (event in events) bus.finish(event, outcome)
            bus.drain()
            received.size shouldBe 0
        }
        for (event in events) bus.finish(event, Outcome.COMMITTED)
        received.size shouldBe 0
        bus.drain()
        received shouldBe events
        received.size shouldBe 6
        Change.BID_COMMITTED.targets shouldBe setOf(View.COUNT)
        Change.AUCTION_CREATED.targets shouldBe setOf(View.LIST, View.NOT_FOUND)
        Change.BID_REVEALED.targets shouldBe setOf(View.DETAIL)
        for (type in listOf(Change.AUCTION_CANCELLED, Change.DUTCH_PURCHASED, Change.VICKREY_SETTLED)) {
            type.targets shouldBe setOf(View.LIST, View.DETAIL, View.RESULT)
        }
    }

    // A local model of a future mutable count, never used by the production price reader.
    private class CountModel {
        var database = 0
        var time = 0
        private var generation = 0
        private var cached: Int? = null
        private var expires = 0

        fun startRead(): () -> Unit {
            val snapshot = database
            val observed = generation
            val deadline = time + 10
            return {
                if (observed == generation && time < deadline) {
                    cached = snapshot
                    expires = deadline
                }
            }
        }

        fun read(): Int {
            if (cached == null || time >= expires) startRead().invoke()
            return requireNotNull(cached)
        }

        fun invalidate() {
            generation++
            cached = null
        }
    }

    private val model = CountModel()
    private val bus = B06Simulator {
        val event = Json.decodeFromString<B06Event>(it)
        if (event.auctionId == id && View.COUNT in event.changeType.targets) model.invalidate()
    }

    private fun commit() = bus.finish(B06Event(id, Change.BID_COMMITTED), Outcome.COMMITTED)

    @Test
    fun `late and duplicate events evict without incrementing a recommit`() {
        model.read() shouldBe 0
        model.database = 1
        commit()
        commit()
        bus.deliver(index = 1, copies = 2)
        model.read() shouldBe 1
        bus.deliver()
        model.read() shouldBe 1
    }

    @Test
    fun `a missed event expires from read start even if a load finishes late`() {
        val finish = model.startRead()
        model.database = 1
        commit()
        bus.deliver(copies = 0)
        model.time = 9
        finish()
        model.read() shouldBe 0
        model.time = 10
        model.read() shouldBe 1
    }

    @Test
    fun `an invalidated in-flight snapshot cannot overwrite a newer fill`() {
        val finish = model.startRead()
        model.database = 1
        commit()
        bus.deliver()
        model.read() shouldBe 1
        finish()
        model.read() shouldBe 1
    }
}
