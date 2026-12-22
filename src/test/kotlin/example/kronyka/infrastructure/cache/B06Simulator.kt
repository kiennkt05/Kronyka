package example.kronyka.infrastructure.cache

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

// Test-only candidate views. The current price cache contains none of these.
enum class View { LIST, NOT_FOUND, DETAIL, COUNT, RESULT }

@Serializable
enum class Change(val targets: Set<View>) {
    AUCTION_CREATED(setOf(View.LIST, View.NOT_FOUND)),
    AUCTION_CANCELLED(setOf(View.LIST, View.DETAIL, View.RESULT)),
    BID_COMMITTED(setOf(View.COUNT)),
    BID_REVEALED(setOf(View.DETAIL)),
    DUTCH_PURCHASED(setOf(View.LIST, View.DETAIL, View.RESULT)),
    VICKREY_SETTLED(setOf(View.LIST, View.DETAIL, View.RESULT))
}

@Serializable
data class B06Event(
    @SerialName("auction_id") val auctionId: Uuid,
    @SerialName("change_type") val changeType: Change
)

enum class Outcome { COMMITTED, ROLLED_BACK, REJECTED, UNCHANGED }

class B06Simulator(private val receive: (String) -> Unit) {
    private val pending = mutableListOf<String>()

    fun finish(event: B06Event, outcome: Outcome) {
        if (outcome == Outcome.COMMITTED) pending += Json.encodeToString(event)
    }

    fun deliver(index: Int = 0, copies: Int = 1) {
        val payload = pending.removeAt(index)
        repeat(copies) { receive(payload) }
    }

    fun drain() {
        while (pending.isNotEmpty()) deliver()
    }
}
