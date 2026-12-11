package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.session.contract.AgentSessionSubscriptions
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

private val DisplayInvalidatingTypes = AgentCommitType.All.filterTo(mutableSetOf()) {
    it.track.invalidatesDisplayStream
}

/** One owner, one active subscription, and one immutable typed preview at any point in time. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun CoroutineScope.projectOutput(
    subscriptions: AgentSessionSubscriptions,
    storage: ObservableKodexAgentStorage,
    head: StateFlow<TimelineHead>,
    turnState: StateFlow<TurnState>,
): StateFlow<HistoryStreamingOutput?> {
    val result = MutableStateFlow<HistoryStreamingOutput?>(null)
    launch {
        try {
            turnState.map { it.displayStream() }.distinctUntilChanged()
                .transformLatest {
                    // Do not retain the old flow while verifying a replacement's storage anchor.
                    emit(null)
                    if (it != null) emitAll(head.streamAtHead(storage, it))
                }.distinctUntilChanged().collectLatest { stream ->
                    result.value = null
                    if (stream != null) {
                        stream.collectHttpOutput(subscriptions::observeStreamingContent) { output ->
                            // A late frame must not be published while replacement is being scheduled.
                            if (head.value.revertClock == stream.revertClock &&
                                turnState.value.displayStream() == stream
                            ) {
                                result.value = output
                            }
                        }
                    }
                }
        } finally {
            result.value = null
        }
    }
    return result.asStateFlow()
}

private fun TurnState.displayStream(): TurnStream? =
    ((this as? TurnState.Active)?.phase as? TurnPhase.RequestLlm)?.stream

@OptIn(ExperimentalCoroutinesApi::class)
private fun StateFlow<TimelineHead>.streamAtHead(
    storage: ObservableKodexAgentStorage,
    stream: TurnStream,
): Flow<TurnStream?> =
    flow {
        var checkedThrough = stream.mainTrackIndex
        var retired = false
        emitAll(this@streamAtHead.transformLatest { head ->
            if (head.revertClock != stream.revertClock || retired) {
                emit(null)
                return@transformLatest
            }
            // A and O can both advance Head, so equality with the anchor is not a fence.
            while (checkedThrough < head.headIndex) {
                try {
                    retired = storage.countCommitsIn(
                        (checkedThrough + 1)..head.headIndex, DisplayInvalidatingTypes, stream.revertClock,
                    ) > 0
                    checkedThrough = head.headIndex
                } catch (mismatch: RevertClockMismatchException) {
                    // The storage cache may observe the new epoch before or after Head.
                    if (mismatch.actual.value > stream.revertClock.value) retired = true
                    else delay(OutputRetryDelayMillis)
                } catch (_: CacheNonceMismatch) {
                    // The storage binding changed during the query; Head still owns its generation.
                    delay(OutputRetryDelayMillis)
                } catch (failure: BusinessCallException) {
                    if (failure.isRetryableOutputRead) delay(OutputRetryDelayMillis)
                    else return@transformLatest
                }
                if (retired) break
            }
            emit(stream.takeUnless { retired })
        })
    }
