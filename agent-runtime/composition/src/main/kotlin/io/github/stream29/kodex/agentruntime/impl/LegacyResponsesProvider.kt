package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.ProviderContinuation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

/** Only for state implementations that still expose Responses through the legacy state methods. */
internal class LegacyResponsesProvider(private val state: KodexAgentState) : AgentLlmProvider {
    override val switchCodec: SwitchCodec = NoMigrationCodec

    override suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish = coroutineScope {
        host.requireActiveTurn()
        val response = async { state.requestResponseApi() }
        val steer = async { host.observeLeadingSteer().first() }
        try {
            select {
                response.onAwait { it }
                steer.onAwait {
                    response.cancel(SteerPreemption())
                    try {
                        // Preserve the real result if the request finished before cancellation.
                        response.await()
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        if (cancelled !is SteerPreemption) throw cancelled
                        RequestFinish.Continue
                    }
                }
            }
        } finally {
            steer.cancel()
        }
    }

    override suspend fun compact(
        host: ProviderHost,
        turn: ProviderTurn,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int = state.compact(trigger, reason, phase)

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        state.completeToolCall(completed)

    override suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int = state.healOrphanedPendingRecords(message, includeAwaits, onCommitted)

    override fun supportsAutoCompaction(settings: KodexAgentSettings): Boolean = true

    private object NoMigrationCodec : SwitchCodec {
        override suspend fun canReuseContinuation(
            source: KodexAgentSettings,
            continuation: ProviderContinuation,
            target: SwitchLlmRequest,
        ): Boolean = false

        override suspend fun canReplayDirectly(window: List<AgentCommit>, target: SwitchLlmRequest): Boolean = false
        override suspend fun repairForReplay(window: List<AgentCommit>, target: SwitchLlmRequest) = null
        override suspend fun summarize(window: List<AgentCommit>, target: SwitchLlmRequest) = null
    }

    private class SteerPreemption : CancellationException("Preempted by pending steer.")
}
