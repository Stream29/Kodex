package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.eventbus.contract.EventAwaitService
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

public class ManagedEventWaits(
    private val store: EventAwaitService,
    private val turns: TurnStore,
    private val acpBridges: AcpBridgeRegistry?,
    private val isAcpRunner: suspend (AgentId) -> Boolean,
) {
    public suspend fun prompt(host: AgentCliHostKey?): AcpPromptScope? {
        if (host == null || host.terminalId != null) return null
        val generation = host.connectionGeneration ?: return null
        if (!isAcpRunner(host.agentId)) return null
        val live = acpBridges?.currentLiveAttachment(
            host.agentId, host.invocationId, host.environmentId.value, generation.value,
        ) ?: rejectBusiness(BusinessErrorCode.FORBIDDEN)
        val (scope, status) = turns.inspectCurrentAcpPromptScope(host.agentId)
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        if (status != AcpScopeStatus.Open || scope.invocationId != host.invocationId ||
            scope.attachmentGeneration != live.attachmentGeneration
        ) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        return scope
    }

    public suspend fun arm(
        agent: AgentId, scope: AcpPromptScope, awaitId: AwaitId, ticket: AcpWaitTicket, remainingActiveMs: Long,
    ): Unit {
        val started = TimeSource.Monotonic.markNow()
        suspend fun arm(ms: Long) = turns.armOrResumeAcpWait(agent, scope, awaitId, ticket, ms)
        val status = try {
            arm(remainingActiveMs)
        } catch (lost: Exception) {
            currentCoroutineContext().ensureActive()
            // A lost Redis reply is ambiguous. Only retry this exact, still-active PG ticket;
            // Redis confirms a matching live ticket without extending it or reviving a pause.
            val current = store.readWaitRecord(awaitId)
            val left = remainingActiveMs - started.elapsedNow().inWholeMilliseconds
            if (current == null || current.consumedAt != null || current.attachVersion != ticket.attachVersion ||
                current.attachSeq != ticket.attachSeq || current.attachHandle != ticket.attachHandle || left <= 0L
            ) rejectBusiness(BusinessErrorCode.CURSOR_EXPIRED)
            arm(left)
        }
        when (status) {
            AcpWaitArmResult.Armed, AcpWaitArmResult.AlreadyLiveSameTicket -> Unit
            else -> rejectBusiness(BusinessErrorCode.CURSOR_EXPIRED)
        }
    }
}
