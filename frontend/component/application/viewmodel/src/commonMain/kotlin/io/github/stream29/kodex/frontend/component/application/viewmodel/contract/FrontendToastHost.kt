@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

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
    private data class OperationKey(val value: Any)
    private data class Notice(val key: Any, val toast: FrontendToast)
    private data class State(
        val lastId: Long = 0,
        val recent: Map<Any, TimeMark> = emptyMap(),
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
        admit(message, severity, persistent, normalizeKey(key))
    }

    public actual fun showOperationError(message: String, key: Any) {
        admit(message, FrontendToastSeverity.Error, false, OperationKey(key))
    }

    private fun admit(message: String, severity: FrontendToastSeverity, persistent: Boolean, normalized: Any) {
        while (true) {
            val previous = state.value
            if (previous.recent[normalized]?.elapsedNow()?.let { it < 4.seconds } == true) return
            val index = previous.visible.indexOfFirst { it.key == normalized }
            if (index >= 0 && previous.visible[index].toast.persistent) return
            val visible = previous.visible.toMutableList()
            val id = visible.appendNotice(index, previous.lastId, normalized, message, severity, persistent)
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
        state.update { current ->
            val notice = current.visible.firstOrNull { it.toast.id == id } ?: return@update current
            current.copy(visible = current.visible - notice, recent = current.recent - notice.key)
        }
    }

    public actual fun updatePersistent(key: String, message: String?, severity: FrontendToastSeverity) {
        val normalized = normalizeKey(key)
        state.update { current ->
            val index = current.visible.indexOfFirst { it.key == normalized }
            val visible = current.visible.toMutableList()
            var lastId = current.lastId
            if (message == null) {
                if (index >= 0) visible.removeAt(index)
            } else if (index >= 0 && visible[index].toast.persistent) {
                val notice = visible[index]
                visible[index] = notice.copy(toast = notice.toast.copy(message = message, severity = severity))
            } else {
                lastId = visible.appendNotice(index, current.lastId, normalized, message, severity, persistent = true)
            }
            current.copy(lastId = lastId, visible = visible, recent = current.recent - normalized)
        }
    }

    private fun normalizeKey(key: String) = key.trim().replace(Whitespace, " ").lowercase()

    private fun MutableList<Notice>.appendNotice(
        index: Int,
        lastId: Long,
        key: Any,
        message: String,
        severity: FrontendToastSeverity,
        persistent: Boolean,
    ): Long {
        if (index >= 0) removeAt(index)
        if (size == 3) {
            val temporary = indexOfFirst { !it.toast.persistent }
            removeAt(temporary.coerceAtLeast(0))
        }
        val id = lastId + 1
        add(Notice(key, FrontendToast(id, message, severity, persistent)))
        return id
    }
}

private val Whitespace = Regex("\\s+")
