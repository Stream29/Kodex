package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.agentturn.contract.TurnStream

/** Stream key supporting value-equal v0.15 [TurnStream] and reference-equal legacy flows. */
internal class HistoryStreamingIdentity(private val token: Any?) {
    override fun equals(other: Any?): Boolean {
        if (other !is HistoryStreamingIdentity) return false
        return when {
            token === other.token -> true
            token is TurnStream && other.token is TurnStream -> token == other.token
            else -> false
        }
    }

    override fun hashCode(): Int = if (token is TurnStream) token.hashCode() else 0
}

/** Frontend-only display choices, owned by one retained History widget. */
internal class AssistantMarkdownModes {
    private data class StoredKey(val generation: Long, val index: Long)

    private val stored = mutableStateMapOf<StoredKey, Boolean>()
    private var streamIdentity by mutableStateOf<HistoryStreamingIdentity?>(null)
    private var streamGeneration by mutableStateOf<Long?>(null)
    private var streamRaw by mutableStateOf(false)
    private var streamEligible by mutableStateOf(false)

    fun storedIsRaw(generation: Long, index: Long): Boolean =
        stored[StoredKey(generation, index)] == true

    fun toggleStored(generation: Long, index: Long) {
        val key = StoredKey(generation, index)
        if (stored[key] == true) stored.remove(key) else stored[key] = true
    }

    fun retainGeneration(generation: Long) {
        stored.keys.removeAll { it.generation != generation }
        if (streamGeneration != generation) clearStream()
    }

    fun streamIsRaw(generation: Long, identity: Any): Boolean =
        streamIsEligible(generation, identity) && streamRaw

    fun streamIsEligible(generation: Long, identity: Any): Boolean =
        streamGeneration == generation && streamIdentity == HistoryStreamingIdentity(identity) && streamEligible

    fun reportStreamEligibility(generation: Long, identity: Any, eligible: Boolean) {
        val wrapped = HistoryStreamingIdentity(identity)
        if (streamGeneration != generation || streamIdentity != wrapped) {
            streamGeneration = generation
            streamIdentity = wrapped
            streamRaw = false
        }
        streamEligible = eligible
        if (!eligible) streamRaw = false
    }

    fun toggleStream(generation: Long, identity: Any) {
        if (streamIsEligible(generation, identity)) streamRaw = !streamRaw
    }

    fun retainStream(generation: Long, identity: Any?) {
        val wrapped = identity?.let(::HistoryStreamingIdentity)
        if (streamGeneration != generation || streamIdentity != wrapped) clearStream()
    }

    private fun clearStream() {
        streamIdentity = null
        streamGeneration = null
        streamRaw = false
        streamEligible = false
    }
}
