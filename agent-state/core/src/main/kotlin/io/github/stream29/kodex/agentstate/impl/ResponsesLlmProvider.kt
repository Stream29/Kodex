package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderCompaction
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

/**
 * The built-in Responses protocol adapter.
 *
 * The callbacks deliberately keep the adapter independent from state ownership: the provider can
 * be tested or injected independently, while KodexAgentStateImpl supplies the existing Responses
 * stream and compaction implementation.
 */
public class ResponsesLlmProvider(
    override val switchCodec: SwitchCodec,
    private val request: suspend (
        ProviderHost,
        ProviderTurn,
        suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ) -> RequestFinish,
    private val compact: suspend (
        ProviderHost,
        ProviderTurn,
        CompactionTrigger,
        CompactionReason,
        CompactionPhase,
    ) -> Int,
    private val completeTool: suspend (ProviderHost, AgentCommit.CompletedTool) -> Int,
    private val clear: suspend (ProviderHost, String, Boolean, (Int) -> Unit) -> Int,
) : AgentLlmProvider {
    override suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish = coroutineScope {
        val inFlight = async { observeTurnWork { request(host, turn, prefix) } }
        val leadingSteer = async { host.observeLeadingSteer().first() }
        select {
            // Put completion first so an already-completed response wins a simultaneous signal.
            inFlight.onAwait { result ->
                leadingSteer.cancel()
                result
            }
            leadingSteer.onAwait {
                inFlight.cancel(LeadingSteerCancellation())
                inFlight.join()
                RequestFinish.Continue
            }
        }
    }

    override suspend fun compact(
        host: ProviderHost,
        turn: ProviderTurn,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int = compact.invoke(host, turn, trigger, reason, phase)

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        completeTool(host, completed)

    override suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int = clear(host, message, includeAwaits, onCommitted)

    override fun supportsAutoCompaction(settings: KodexAgentSettings): Boolean =
        settings.runner is io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings.Responses
}

private class LeadingSteerCancellation : CancellationException(
    "Responses request cancelled to consume the leading steer at a safe point.",
)
