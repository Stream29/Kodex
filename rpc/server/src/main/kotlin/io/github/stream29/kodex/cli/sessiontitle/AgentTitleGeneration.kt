package io.github.stream29.kodex.cli.sessiontitle

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/**
 * Stateless application service for automatic root-session title generation.
 * Never opens or retains resident sessions; observes durable [TimelineHead] and
 * [ControlsSnapshot] streams or evaluates one-shot eligibility on demand.
 */
public class BackendSessionTitleService internal constructor(
    private val readStorage: suspend (AgentId) -> KodexAgentStorage?,
    private val isRootAgent: suspend (AgentId) -> Boolean,
    private val isManuallyRenamed: suspend (AgentId) -> Boolean,
    private val observeHead: (AgentId) -> Flow<TimelineHead>,
    private val observeControls: (AgentId) -> Flow<ControlsSnapshot>,
    private val compareAndSetAutoTitle: suspend (AgentId, KodexAgentSettings, KodexAgentSettings) -> Boolean,
    private val settings: () -> SessionTitleSettings,
    private val generator: SessionTitleGenerator,
    private val checkAdmission: () -> Unit,
) {
    /** Attaches a Generation/Head/Steer observer for [agentId] owned by [scope]. */
    public fun attach(scope: CoroutineScope, agentId: AgentId): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            checkAdmission()
            if (!isRootAgent(agentId)) return@launch
            val storage = readStorage(agentId) ?: return@launch
            val initialHead = storage.currentHead()
            val pendingSteer = observeControls(agentId).map { snapshot ->
                snapshot.commands.filterIsInstance<TurnControl.Steer>().flatMap { it.events }
            }
            attachSessionTitleGeneration(
                scope = this,
                storage = storage,
                headFlow = observeHead(agentId),
                pendingSteerFlow = pendingSteer,
                compareAndSetSettings = { expect, update -> compareAndSetAutoTitle(agentId, expect, update) },
                settings = settings,
                generator = generator,
                manuallyRenamed = { isManuallyRenamed(agentId) },
                initialHead = initialHead,
            ).join()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            // Automatic title generation is optional and never fails the session or turn.
        }
    }

    /**
     * Stateless one-shot title generation for [agentId]. Safe to invoke from turn hooks
     * without retaining per-agent memory state. Returns `true` if a title was committed.
     */
    public suspend fun generateIfEligible(agentId: AgentId): Boolean {
        checkAdmission()
        val currentSettings = settings()
        if (!currentSettings.enabled) return false
        if (!isRootAgent(agentId) || isManuallyRenamed(agentId)) return false
        val storage = readStorage(agentId) ?: return false
        val head = storage.currentHead()
        if (head.headIndex < 0) return false
        val latest = storage.getSettingsAtOrNull(head.headIndex) ?: return false
        if (latest.runner is AgentRunnerSettings.Acp || !latest.name.isDefaultSessionTitle()) return false
        val firstUserText = findFirstCommittedUserMessageText(storage, 0..head.headIndex)?.text ?: return false
        val generated = try {
            generator.generateTitle(
                userText = firstUserText,
                model = currentSettings.model ?: DefaultSessionTitleModel,
                reasoningEffort = currentSettings.reasoningEffort,
            ) as? SessionTitleGenerationResult.Generated ?: return false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            return false
        }
        while (true) {
            val currentHead = storage.currentHead()
            if (currentHead.revertClock != head.revertClock || currentHead.headIndex < 0) return false
            if (isManuallyRenamed(agentId)) return false
            val current = storage.getSettingsAtOrNull(currentHead.headIndex) ?: return false
            if (current.runner is AgentRunnerSettings.Acp || current.name != latest.name) return false
            if (compareAndSetAutoTitle(agentId, current, current.copy(name = generated.title))) return true
            yield()
        }
    }
}

internal fun attachSessionTitleGeneration(
    scope: CoroutineScope,
    storage: KodexAgentStorage,
    headFlow: Flow<TimelineHead>,
    pendingSteerFlow: Flow<List<AgentCommit.Steerable>> = flowOf(emptyList()),
    compareAndSetSettings: suspend (KodexAgentSettings, KodexAgentSettings) -> Boolean,
    settings: () -> SessionTitleSettings,
    generator: SessionTitleGenerator,
    manuallyRenamed: suspend () -> Boolean = { false },
    initialHead: TimelineHead? = null,
): Job {
    val controller = SessionTitleGenerationController(
        scope = scope,
        storage = storage,
        headFlow = headFlow,
        pendingSteerFlow = pendingSteerFlow,
        compareAndSetSettings = compareAndSetSettings,
        settings = settings,
        generator = generator,
        manuallyRenamed = manuallyRenamed,
        initialHead = initialHead,
    )
    return controller.attach()
}

private class SessionTitleGenerationController(
    private val scope: CoroutineScope,
    private val storage: KodexAgentStorage,
    private val headFlow: Flow<TimelineHead>,
    private val pendingSteerFlow: Flow<List<AgentCommit.Steerable>>,
    private val compareAndSetSettings: suspend (KodexAgentSettings, KodexAgentSettings) -> Boolean,
    private val settings: () -> SessionTitleSettings,
    private val generator: SessionTitleGenerator,
    private val manuallyRenamed: suspend () -> Boolean,
    private val initialHead: TimelineHead?,
) {
    private val mutex = Mutex()
    private var attachClock: RevertClock = initialHead?.revertClock ?: RevertClock(0L)
    private var attachIndex: Int = initialHead?.headIndex ?: -1
    private var initialized = false
    private var observedClock: RevertClock = attachClock
    private var scannedIndex: Int = -1
    private var consumed: Boolean = false
    private var consumedSource: ConsumedTextSource? = null
    private var nextAttemptId: Long = 1L
    private var activeAttemptId: Long? = null
    private var activeJob: Job? = null

    fun attach(): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            if (initialHead == null) {
                val head = storage.currentHead()
                attachClock = head.revertClock
                attachIndex = head.headIndex
                observedClock = attachClock
            }
            combine(headFlow, pendingSteerFlow) { head, pendingSteer ->
                head to pendingSteer
            }.collect { (head, pendingSteer) ->
                onStorageState(head.revertClock, head.headIndex, pendingSteer)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            // Automatic title generation is optional and never fails the session or turn.
        } finally {
            activeJob?.cancel()
        }
    }

    private suspend fun onStorageState(
        clock: RevertClock,
        latest: Int,
        pendingSteer: List<AgentCommit.Steerable>,
    ) {
        mutex.withLock {
            if (!initialized) {
                initialized = true
                observedClock = attachClock
                if (clock == attachClock) {
                    val existing = findFirstCommittedUserMessageText(storage, 0..attachIndex.coerceAtMost(latest))
                    if (existing != null) {
                        consumed = true
                        consumedSource = existing.source
                    }
                    scannedIndex = attachIndex.coerceAtMost(latest)
                } else {
                    scannedIndex = attachIndex
                }
            }

            if (clock != observedClock || latest < scannedIndex) {
                observedClock = clock
                invalidateAttemptLocked()
                val actualLatest = storage.currentHead().headIndex
                val retainedOrReplacement = findFirstNonblankUserText(0..actualLatest, pendingSteer)
                scannedIndex = actualLatest
                if (retainedOrReplacement == null) {
                    consumed = false
                    consumedSource = null
                    return
                }
                if (consumed && retainedOrReplacement.source.matchesRetained(consumedSource)) {
                    return
                }
                consumed = true
                consumedSource = retainedOrReplacement.source
                maybeStartGenerationLocked(
                    userText = retainedOrReplacement.text,
                    expectedClock = clock,
                    latestIndex = actualLatest,
                )
                return
            }

            if (latest > scannedIndex) {
                val fromIndex = scannedIndex + 1
                scannedIndex = latest
                if (consumed) {
                    if (consumedSource is ConsumedTextSource.Steer) {
                        findFirstCommittedUserMessageText(storage, fromIndex..latest)?.let { committed ->
                            consumedSource = committed.source
                        }
                    }
                    return
                }
                val candidate = findFirstNonblankUserText(fromIndex..latest, pendingSteer) ?: return
                consumed = true
                consumedSource = candidate.source
                maybeStartGenerationLocked(
                    userText = candidate.text,
                    expectedClock = clock,
                    latestIndex = latest,
                )
                return
            }

            if (!consumed) {
                val candidate = findFirstPendingSteerUserText(pendingSteer) ?: return
                consumed = true
                consumedSource = candidate.source
                maybeStartGenerationLocked(
                    userText = candidate.text,
                    expectedClock = clock,
                    latestIndex = latest,
                )
            }
        }
    }

    private suspend fun maybeStartGenerationLocked(
        userText: String,
        expectedClock: RevertClock,
        latestIndex: Int,
    ) {
        if (latestIndex < 0) return
        val currentSettings = settings()
        if (!currentSettings.enabled) return
        if (manuallyRenamed()) return
        val head = storage.currentHead()
        if (head.headIndex < 0 || head.revertClock != expectedClock) return
        val latest = storage.getSettingsAt(head.headIndex)
        if (latest.runner is AgentRunnerSettings.Acp) return
        val expectedName = latest.name
        if (!expectedName.isDefaultSessionTitle()) return

        val attemptId = nextAttemptId++
        activeAttemptId = attemptId
        activeJob = scope.launch {
            try {
                val result = generator.generateTitle(
                    userText = userText,
                    model = currentSettings.model ?: DefaultSessionTitleModel,
                    reasoningEffort = currentSettings.reasoningEffort,
                )
                val generated = result as? SessionTitleGenerationResult.Generated ?: return@launch
                persistIfCurrent(
                    attemptId = attemptId,
                    expectedClock = expectedClock,
                    expectedName = expectedName,
                    title = generated.title,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Automatic title generation is optional and never fails the session or turn.
            } finally {
                mutex.withLock {
                    if (activeAttemptId == attemptId) {
                        activeAttemptId = null
                        activeJob = null
                    }
                }
            }
        }
    }

    private suspend fun persistIfCurrent(
        attemptId: Long,
        expectedClock: RevertClock,
        expectedName: String,
        title: String,
    ) {
        mutex.withLock {
            if (activeAttemptId != attemptId || observedClock != expectedClock) return
            while (true) {
                val head = storage.currentHead()
                if (head.revertClock != expectedClock || head.headIndex < 0) return
                if (manuallyRenamed()) return
                val current = storage.getSettingsAt(head.headIndex)
                if (current.runner is AgentRunnerSettings.Acp || current.name != expectedName) return
                if (compareAndSetSettings(current, current.copy(name = title))) return
                yield()
            }
        }
    }

    private fun invalidateAttemptLocked() {
        activeAttemptId = null
        activeJob?.cancel()
        activeJob = null
    }

    private suspend fun findFirstNonblankUserText(
        range: IntRange,
        pendingSteer: List<AgentCommit.Steerable>,
    ): FoundUserText? =
        findFirstCommittedUserMessageText(storage, range) ?: findFirstPendingSteerUserText(pendingSteer)

    private fun findFirstPendingSteerUserText(pendingSteer: List<AgentCommit.Steerable>): FoundUserText? {
        for (steerable in pendingSteer) {
            val message = steerable as? StableUserMessage ?: continue
            val text = message.content.firstNonblankInputText() ?: continue
            return FoundUserText(
                text = text,
                source = ConsumedTextSource.Steer(message),
            )
        }
        return null
    }
}

private suspend fun findFirstCommittedUserMessageText(
    storage: KodexAgentStorage,
    range: IntRange,
): FoundUserText? {
    if (range.isEmpty() || range.last < 0) return null
    val bounded = range.first.coerceAtLeast(0)..range.last
    if (bounded.isEmpty()) return null
    val commits = storage.getCommitsIn(bounded, setOf(AgentCommitType.UserMessage))
    for (indexed in commits) {
        val message = indexed.commit as? StableUserMessage ?: continue
        val text = message.content.firstNonblankInputText() ?: continue
        return FoundUserText(
            text = text,
            source = ConsumedTextSource.CommittedMessage(indexed.index, message),
        )
    }
    return null
}

private data class FoundUserText(
    val text: String,
    val source: ConsumedTextSource,
)

private sealed interface ConsumedTextSource {
    data class CommittedMessage(
        val index: Int,
        val message: StableUserMessage,
    ) : ConsumedTextSource

    data class Steer(
        val message: StableUserMessage,
    ) : ConsumedTextSource

    fun matchesRetained(previous: ConsumedTextSource?): Boolean =
        when (this) {
            is CommittedMessage -> previous is CommittedMessage &&
                previous.index == index &&
                previous.message == message

            is Steer -> previous is Steer && previous.message == message
        }
}

private fun List<ContentItem>.firstNonblankInputText(): String? {
    for (item in this) {
        val text = (item as? ContentItem.InputText)?.text
        if (!text.isNullOrBlank()) return text
    }
    return null
}

private fun String.isDefaultSessionTitle(): Boolean = DefaultSessionTitlePattern.matches(this)

private val DefaultSessionTitlePattern: Regex = Regex("Session [0-9]+")
