@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.application.contract

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds

public actual class FrontendToastHost actual constructor(
    private val scope: CoroutineScope,
    private val clock: TimeSource,
) {
    private data class Notice(val key: String, val toast: FrontendToast)
    private data class State(
        val lastId: Long = 0,
        val recent: Map<String, TimeMark> = emptyMap(),
        val visible: List<Notice> = emptyList(),
    ) {
        val toasts get() = visible.map { it.toast }
    }

    private val state = MutableStateFlow(State())

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    public actual val toasts: StateFlow<List<FrontendToast>> = object : StateFlow<List<FrontendToast>> {
        override val value get() = state.value.toasts
        override val replayCache get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<List<FrontendToast>>): Nothing {
            state.map { it.toasts }.distinctUntilChanged().collect(collector)
            error("Toast state cannot complete")
        }
    }

    public actual fun show(message: String, severity: FrontendToastSeverity, persistent: Boolean, key: String) {
        val normalized = key.trim().replace(Whitespace, " ").lowercase()
        while (true) {
            val previous = state.value
            if (previous.recent[normalized]?.elapsedNow()?.let { it < 4.seconds } == true ||
                previous.visible.any { it.key == normalized && it.toast.persistent }
            ) return
            val id = previous.lastId + 1
            val visible = previous.visible.filterNot { it.key == normalized }.toMutableList()
            if (visible.size == 3) {
                val temporary = visible.indexOfFirst { !it.toast.persistent }
                if (temporary < 0 && !persistent) return
                visible.removeAt(temporary.coerceAtLeast(0))
            }
            visible += Notice(normalized, FrontendToast(id, message, severity, persistent))
            val recent = previous.recent.filterValues { it.elapsedNow() < 4.seconds }.toMutableMap()
            if (recent.size >= 64) recent.remove(recent.keys.first())
            recent[normalized] = clock.markNow()
            if (!state.compareAndSet(previous, State(id, recent, visible))) continue
            if (!persistent) scope.launch {
                delay(6.seconds)
                dismissToast(id)
            }
            return
        }
    }

    public actual fun dismissToast(id: Long) {
        state.update { current -> current.copy(visible = current.visible.filterNot { it.toast.id == id }) }
    }
}

private val Whitespace = Regex("\\s+")
