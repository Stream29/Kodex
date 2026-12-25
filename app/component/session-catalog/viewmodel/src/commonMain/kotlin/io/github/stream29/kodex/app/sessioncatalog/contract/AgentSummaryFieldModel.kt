package io.github.stream29.kodex.app.sessioncatalog.contract

// Read starts order competing samples. Delivery, not the sample's start, witnesses
// overlap with a command. Both numbers belong to the same store-local sequence.
internal data class SummaryOrder(val floor: Long, val delivered: Long = 0L) {
    fun <T : Any> read(supplied: T?, start: Long, now: Long): SummaryObservation<T>? {
        if (supplied == null || start < floor) return null
        return SummaryObservation(supplied, SummaryOrder(start, now))
    }

    fun <T : Any> confirm(
        current: T?, receipt: T, start: Long, otherInFlight: Boolean, confirmation: Long,
    ): SummaryConfirmation<T> {
        val overlap = delivered >= start
        val conflict = overlap && current != null && current != receipt
        val chosen = if (conflict) checkNotNull(current) else receipt
        return SummaryConfirmation(
            SummaryObservation(chosen, SummaryOrder(confirmation, confirmation)),
            conflict, repair = overlap || otherInFlight,
        )
    }
}

internal data class SummaryObservation<T : Any>(val value: T, val order: SummaryOrder)

internal data class SummaryConfirmation<T : Any>(
    val observation: SummaryObservation<T>,
    val conflict: Boolean,
    val repair: Boolean,
)
