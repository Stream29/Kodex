package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpActiveToolCall
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration

internal class AcpLiveHistory(
    private val scope: CoroutineScope,
    private val reader: AcpCommitReader,
    followText: (String) -> Flow<String>,
) {
    private val tools = MutableStateFlow<List<AcpActiveToolCall>>(emptyList())
    private val thought = TextSlot(scope, followText)
    private val message = TextSlot(scope, followText)
    private val elapsed = MutableStateFlow<Duration?>(null)
    private var turnId: String? = null
    private var timer: Job? = null
    private var latest = -1

    val activeToolCalls = tools.asStateFlow()
    val liveThoughtText = thought.text
    val liveMessageText = message.text
    val activeTurnDuration = elapsed.asStateFlow()

    fun update(state: AcpSessionStateValue?, latestCommit: Int) {
        val running = state as? AcpSessionStateValue.Running
        tools.value = running?.activeToolCalls.orEmpty()
        message.update(running?.turnId, running?.activeTextKey)
        thought.update(running?.turnId, running?.activeThoughtKey)
        if (running?.turnId == turnId && (timer?.isActive == true || latestCommit == latest)) return
        turnId = running?.turnId
        latest = latestCommit
        timer?.cancel()
        elapsed.value = null
        if (running == null) return
        timer = scope.launch {
            // Initial and stream summaries agree on a durable UserMessage before Running.
            var started = Clock.System.now()
            reportAcpFailure({}) {
                started = reader.last(latestCommit, setOf(AcpCommitType.UserMessage))?.createdAt ?: started
            }
            while (isActive) {
                elapsed.value = (Clock.System.now() - started).coerceAtLeast(Duration.ZERO)
                delay(1_000)
            }
        }
    }

    private class TextSlot(
        private val scope: CoroutineScope,
        private val followText: (String) -> Flow<String>,
    ) {
        private val state = MutableStateFlow("")
        private var identity: Pair<String, String>? = null
        private var follow: Job? = null
        val text = state.asStateFlow()

        fun update(turnId: String?, key: String?) {
            val next = if (turnId == null || key == null) null else turnId to key
            if (identity == next) return
            identity = next
            follow?.cancel()
            state.value = ""
            follow = next?.second?.let { textKey ->
                scope.launch {
                    reportAcpFailure({}) {
                        coroutineScope {
                            val pending = StringBuilder()
                            var flushJob: Job? = null
                            fun flush() {
                                if (pending.isNotEmpty()) {
                                    state.value += pending.toString()
                                    pending.clear()
                                }
                            }
                            followText(textKey).collect { chunk ->
                                ensureActive()
                                pending.append(chunk)
                                if (flushJob?.isActive != true) {
                                    flushJob = launch {
                                        delay(50)
                                        flush()
                                    }
                                }
                            }
                            flushJob?.cancel()
                            flush()
                        }
                    }
                }
            }
        }
    }
}
