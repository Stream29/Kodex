package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.AgentStreamKind
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.ProviderCompaction
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.StreamingTurnScope
import io.github.stream29.kodex.agentstate.contract.commitControlEffect
import io.github.stream29.kodex.agentstate.contract.requireControlCommandStorage
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerFence
import io.github.stream29.kodex.agentstorage.contract.requireOwner
import io.github.stream29.kodex.agentstorage.contract.withOwnerFence
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

internal class RuntimeProviderHost(
    private val state: KodexAgentState,
    private val turnStore: TurnStore,
    private val agentId: AgentId,
    private val owner: StorageOwnerFence,
    private val turn: Job,
    private val clock: Clock,
    override val resumeReason: ResumeReason? = null,
    private val settleControlOnCommit: Boolean = true,
) : ProviderHost {
    override val storage get() = state.storage
    private val commands = storage.requireControlCommandStorage()

    fun forSampling(reason: ResumeReason?): RuntimeProviderHost =
        if (reason == resumeReason) this else RuntimeProviderHost(state, turnStore, agentId, owner, turn, clock, reason, settleControlOnCommit)

    fun forIntermediateWrites(): RuntimeProviderHost =
        RuntimeProviderHost(state, turnStore, agentId, owner, turn, clock, resumeReason, settleControlOnCommit = false)

    override suspend fun requireActiveTurn() {
        currentCoroutineContext().ensureActive()
        turn.ensureActive()
        val lease = turnStore.getTurnState(agentId)
        if (lease == null || lease.leaseId != owner.leaseId) {
            throw CancellationException("Provider turn lease ended.", TurnInvalidException())
        }
        if (lease.cancelling) throw CancellationException("Provider turn is stopping.", TurnCancellingException())
        commands.currentOwnerFence().requireOwner(owner)
    }

    override fun observeLeadingSteer(): Flow<Unit> =
        turnStore.subscribeControls(agentId).filter { hasValidLeadingSteer() }.map {}

    override suspend fun hasValidLeadingSteer(): Boolean {
        val head = turnStore.peekHead(agentId)?.control as? TurnControl.Steer ?: return false
        return head.events.isNotEmpty() &&
            (head.expectedEpoch == null || head.expectedEpoch == commands.currentFrontier().epoch) &&
            commands.getControlResult(head.commandId) == null
    }

    override suspend fun <T> withStreamingTurn(
        allowEmpty: Boolean,
        block: suspend StreamingTurnScope.() -> T,
    ): T = owned {
        state.withStreamingTurn(allowEmpty) {
            val scope = FencedStreamingScope(this)
            try {
                scope.block()
            } finally {
                withContext(NonCancellable) { scope.seal() }
            }
        }
    }

    override suspend fun withCompactingTurn(
        produce: suspend (snapshotIndex: Int, settings: KodexAgentSettings) -> ProviderCompaction,
    ): Int = owned {
        state.withProviderCompaction { index, settings ->
            produce(index, settings).also { requireActiveTurn() }
        }
    }

    override suspend fun commit(expected: StorageFrontier, commits: List<AgentCommit>): Int = owned {
        state.modify {
            if (settleControlOnCommit) commands.commitControlEffect(commits, clock.now(), expected)
            else commands.commitIfAt(expected, commits, clock.now())
        }
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = owned { state.createAskUser(questions, deliveryMode) }

    private suspend fun <T> owned(block: suspend () -> T): T {
        requireActiveTurn()
        return commands.withOwnerFence(owner, block)
    }

    private inner class FencedStreamingScope(
        private val delegate: StreamingTurnScope,
    ) : StreamingTurnScope by delegate {
        private val writes = Mutex()
        private val output = Any()
        private var active = true

        override fun startOutput(kind: AgentStreamKind): MutableSharedFlow<AgentStreamEvent> =
            synchronized(output) {
                check(active) { "Streaming provider scope has ended." }
                delegate.startOutput(kind)
            }

        override fun finishOutput() {
            synchronized(output) {
                check(active) { "Streaming provider scope has ended." }
                delegate.finishOutput()
            }
        }

        override suspend fun commitInFlight(commits: List<AgentCommit>): Int =
            write { delegate.commitInFlight(commits) }

        override suspend fun updateSettingsInFlight(
            transform: (KodexAgentSettings) -> KodexAgentSettings,
        ): Int? = write { delegate.updateSettingsInFlight(transform) }

        private suspend fun <T> write(block: suspend () -> T): T = writes.withLock {
            check(active) { "Streaming provider scope has ended." }
            owned(block)
        }

        suspend fun seal() = writes.withLock {
            synchronized(output) { active = false }
        }
    }
}
