package example.kronyka.application

import kotlin.uuid.Uuid

fun interface DutchPriceReader {
    fun price(id: Uuid): Long
}

class PriceReadBusy : RuntimeException("Dutch price read capacity exhausted")
