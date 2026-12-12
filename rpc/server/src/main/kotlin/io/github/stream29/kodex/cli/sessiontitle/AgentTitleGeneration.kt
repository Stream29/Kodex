package io.github.stream29.kodex.cli.sessiontitle

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Generates titles from the first accepted text without writing the agent timeline. */
public class BackendSessionTitleService internal constructor(
    private val backgroundScope: CoroutineScope,
    private val readStorage: suspend (AgentId) -> KodexAgentStorage?,
    private val isRootAgent: suspend (AgentId) -> Boolean,
    private val getSessionName: suspend (AgentId) -> String?,
    private val readControls: suspend (AgentId) -> ControlsSnapshot,
    private val compareAndSetDefaultSessionName: suspend (AgentId, String) -> Boolean,
    private val settings: () -> SessionTitleSettings,
    private val generator: SessionTitleGenerator,
) {
    internal data class PreparedTitle(
        val agentId: AgentId,
        val epoch: RevertClock,
        val userText: String,
        val settings: SessionTitleSettings,
    )

    private val inFlight = mutableSetOf<Pair<AgentId, RevertClock>>()

    /** Runs before submit; a rejected submit must leave no in-flight reservation. */
    internal suspend fun prepareSubmitTitle(
        agentId: AgentId,
        targetEpoch: RevertClock?,
        content: List<ContentItem>,
    ): PreparedTitle? = try {
        readCandidate(agentId, targetEpoch, content)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null // Title eligibility must not prevent an otherwise valid submit.
    }

    private suspend fun readCandidate(
        agentId: AgentId,
        targetEpoch: RevertClock?,
        content: List<ContentItem>,
    ): PreparedTitle? {
        val currentSettings = settings()
        if (currentSettings.providerId == null) return null
        val text = content.firstNonblankInputText() ?: return null
        if (!isRootAgent(agentId) || getSessionName(agentId) != null) return null
        val storage = readStorage(agentId) ?: return null
        val head = storage.currentHead()
        if (targetEpoch != null && targetEpoch != head.revertClock) return null
        val key = agentId to head.revertClock
        if (synchronized(inFlight) { key in inFlight }) return null

        // Read pending messages before taking the history bound, so messages
        // moving from the queue into history are considered on either side.
        val hasPendingText = readControls(agentId).commands
            .filterIsInstance<TurnControl.Steer>()
            .any { control ->
                control.events.any { (it as? StableUserMessage)?.content?.firstNonblankInputText() != null }
            }
        if (hasPendingText) return null
        val historyHead = storage.currentHead()
        if (historyHead.revertClock != head.revertClock) return null
        if (historyHead.headIndex >= 0 && storage
                .getCommitsIn(0..historyHead.headIndex, setOf(AgentCommitType.UserMessage))
                .any { (it.commit as? StableUserMessage)?.content?.firstNonblankInputText() != null }
        ) return null
        return PreparedTitle(agentId, head.revertClock, text, currentSettings)
    }

    internal fun launchPreparedTitle(prepared: PreparedTitle?) {
        if (prepared == null) return
        val key = prepared.agentId to prepared.epoch
        if (!synchronized(inFlight) { inFlight.add(key) }) return
        backgroundScope.launch {
            try {
                val result = generator.generateTitle(
                    userText = prepared.userText,
                    model = prepared.settings.model,
                    reasoningEffort = prepared.settings.reasoningEffort,
                )
                if (result is SessionTitleGenerationResult.Generated) {
                    compareAndSetDefaultSessionName(prepared.agentId, result.title)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An optional title request must never fail the session or turn.
            }
        }.invokeOnCompletion {
            // Also release if the owner was cancelled before the coroutine started.
            synchronized(inFlight) { inFlight.remove(key) }
        }
    }
}

private fun List<ContentItem>.firstNonblankInputText(): String? =
    firstNotNullOfOrNull { (it as? ContentItem.InputText)?.text?.takeIf(String::isNotBlank) }
