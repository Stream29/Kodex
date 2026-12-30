package io.github.stream29.kodex.app.adminweb

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal sealed interface ReadPhase {
    data object Idle : ReadPhase // 仅用于可选详情未选中态与卸载态
    data object Loading : ReadPhase
    data object Ready : ReadPhase
    data class Failed(val message: String, val notFound: Boolean = false) : ReadPhase
}

internal data class ReadState<Q, R>(
    val query: Q,
    val generation: Long = 0L,
    val value: R? = null, // 硬不变量：非空时必然归属当前 query
    val phase: ReadPhase = ReadPhase.Loading,
) {
    val isFresh: Boolean
        get() = value != null && phase is ReadPhase.Ready

    val isRefreshing: Boolean
        get() = value != null && phase is ReadPhase.Loading

    val isStaleAfterRefreshFailure: Boolean
        get() = value != null && phase is ReadPhase.Failed

    fun request(nextQuery: Q): ReadState<Q, R> = ReadState(
        query = nextQuery,
        generation = generation + 1L,
        value = if (nextQuery == query) value else null,
        phase = ReadPhase.Loading,
    )

    fun complete(ticketGen: Long, result: R): ReadState<Q, R> =
        if (ticketGen == generation && phase is ReadPhase.Loading) {
            copy(value = result, phase = ReadPhase.Ready)
        } else {
            this
        }

    fun fail(ticketGen: Long, message: String, notFound: Boolean = false): ReadState<Q, R> =
        if (ticketGen == generation && phase is ReadPhase.Loading) {
            copy(
                value = if (notFound) null else value,
                phase = ReadPhase.Failed(message = message, notFound = notFound),
            )
        } else {
            this
        }

    fun adopt(nextQuery: Q, value: R): ReadState<Q, R> = ReadState(
        query = nextQuery,
        generation = generation + 1L,
        value = value,
        phase = ReadPhase.Ready,
    )

    fun invalidate(): ReadState<Q, R> = ReadState(
        query = query,
        generation = generation + 1L,
        value = null,
        phase = ReadPhase.Loading,
    )

    fun revokeFreshness(message: String): ReadState<Q, R> = ReadState(
        query = query,
        generation = generation + 1L,
        value = value,
        phase = ReadPhase.Failed(message = message, notFound = false),
    )

    fun idle(nextQuery: Q = query): ReadState<Q, R> = ReadState(
        query = nextQuery,
        generation = generation + 1L,
        value = null,
        phase = ReadPhase.Idle,
    )
}

internal data class ReadFailure(
    val message: String,
    val notFound: Boolean = false,
)

/**
 * 协程与 Compose 读取槽绑定。
 * 取消职责分离：协程取消触发底层请求已有的 AbortController 终止冗余网络请求，
 * [ReadState.generation] 与 [ReadPhase.Loading] 裁决发布权。
 */
internal class ReadSlot<Q, R>(
    initialQuery: Q,
    private val scope: CoroutineScope,
    private val load: suspend (Q) -> R,
    initialPhase: ReadPhase = ReadPhase.Loading,
    private val classifyFailure: (Exception) -> ReadFailure? = {
        ReadFailure(it.message?.takeIf(String::isNotBlank) ?: "读取失败，请重试。")
    },
    private val onNotFound: (query: Q, message: String) -> Unit = { _, _ -> },
    private val onError: (query: Q, message: String) -> Unit = { _, _ -> },
) {
    var state: ReadState<Q, R> by mutableStateOf(
        ReadState(query = initialQuery, phase = initialPhase),
    )
        private set

    private var activeJob: Job? = null

    fun request(nextQuery: Q) {
        if (!scope.isActive) return
        cancelActiveJob()
        val next = state.request(nextQuery)
        state = next
        launchLoad(next.generation, next.query)
    }

    fun reload() {
        if (state.phase is ReadPhase.Idle) return
        request(state.query)
    }

    fun invalidateAndReload() {
        if (!scope.isActive || state.phase is ReadPhase.Idle) return
        cancelActiveJob()
        val next = state.invalidate()
        state = next
        launchLoad(next.generation, next.query)
    }

    fun adopt(nextQuery: Q, value: R) {
        cancelActiveJob()
        if (!scope.isActive) return
        state = state.adopt(nextQuery, value)
    }

    fun revokeFreshness(message: String) {
        cancelActiveJob()
        if (!scope.isActive || state.phase is ReadPhase.Idle) return
        state = state.revokeFreshness(message)
    }

    fun clear(nextQuery: Q) {
        cancelActiveJob()
        state = state.idle(nextQuery)
    }

    fun dispose() {
        cancelActiveJob()
        state = state.idle(state.query)
    }

    private fun cancelActiveJob() {
        val job = activeJob
        activeJob = null
        job?.cancel()
    }

    private fun launchLoad(ticket: Long, targetQuery: Q) {
        val job = scope.launch {
            try {
                val result = load(targetQuery)
                currentCoroutineContext().ensureActive()
                val before = state
                val after = before.complete(ticket, result)
                if (after != before) {
                    state = after
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                val readFailure = classifyFailure(failure) ?: return@launch
                val before = state
                val after = before.fail(ticket, readFailure.message, readFailure.notFound)
                if (after != before) {
                    state = after
                    if (readFailure.notFound) {
                        onNotFound(targetQuery, readFailure.message)
                    } else {
                        onError(targetQuery, readFailure.message)
                    }
                }
            } finally {
                val self = this@launch.coroutineContext[Job]
                if (activeJob === self) {
                    activeJob = null
                }
            }
        }
        if (state.generation == ticket && job.isActive) {
            activeJob = job
        }
    }
}

internal fun <K : Any, R> ReadSlot<K?, R>.select(id: K?) {
    if (id == null) clear(null) else request(id)
}

@Composable
internal fun <Q, R> rememberReadSlot(
    initialQuery: Q,
    key: Any? = Unit,
    initialPhase: ReadPhase = ReadPhase.Loading,
    load: suspend (Q) -> R,
    classifyFailure: (Exception) -> ReadFailure? = {
        ReadFailure(it.message?.takeIf(String::isNotBlank) ?: "读取失败，请重试。")
    },
    onNotFound: (query: Q, message: String) -> Unit = { _, _ -> },
    onError: (query: Q, message: String) -> Unit = { _, _ -> },
): ReadSlot<Q, R> {
    val scope = rememberCoroutineScope()
    val currentLoad = rememberUpdatedState(load)
    val currentClassifyFailure = rememberUpdatedState(classifyFailure)
    val currentOnNotFound = rememberUpdatedState(onNotFound)
    val currentOnError = rememberUpdatedState(onError)

    val slot = remember(key, scope) {
        ReadSlot(
            initialQuery = initialQuery,
            scope = scope,
            load = { query -> currentLoad.value(query) },
            initialPhase = initialPhase,
            classifyFailure = { failure -> currentClassifyFailure.value(failure) },
            onNotFound = { query, message -> currentOnNotFound.value(query, message) },
            onError = { query, message -> currentOnError.value(query, message) },
        )
    }

    DisposableEffect(slot) {
        onDispose { slot.dispose() }
    }

    return slot
}
