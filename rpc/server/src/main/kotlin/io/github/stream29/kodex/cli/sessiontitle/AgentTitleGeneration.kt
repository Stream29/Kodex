package io.github.stream29.kodex.cli.sessiontitle

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

internal fun attachSessionTitleGeneration(
    scope: CoroutineScope,
    agentState: KodexAgentState,
    settings: () -> SessionTitleSettings,
    generator: SessionTitleGenerator,
    manuallyRenamed: suspend () -> Boolean = { false },
): Job {
    val controller = SessionTitleGenerationController(
        scope = scope,
        agentState = agentState,
        settings = settings,
        generator = generator,
        manuallyRenamed = manuallyRenamed,
    )
    return controller.attach()
}

private class SessionTitleGenerationController(
    private val scope: CoroutineScope,
    private val agentState: KodexAgentState,
    private val settings: () -> SessionTitleSettings,
    private val generator: SessionTitleGenerator,
    private val manuallyRenamed: suspend () -> Boolean,
) {
    private val observableStorage = agentState.storage as? ObservableKodexAgentStorage
    private val mutex = Mutex()
    private val attachNonce: Long = observableStorage?.cacheNonce?.value ?: 0L
    private val attachIndex: Int = agentState.latestIndex.value
    private var initialized = false
    private var observedNonce: Long = attachNonce
    private var scannedIndex: Int = -1
    private var consumed: Boolean = false
    private var consumedSource: ConsumedTextSource? = null
    private var nextAttemptId: Long = 1L
    private var activeAttemptId: Long? = null
    private var activeJob: Job? = null

    fun attach(): Job {
        val nonceFlow = observableStorage?.cacheNonce ?: flowOf(0L)
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                combine(nonceFlow, agentState.latestIndex, agentState.subscribePendingSteer()) { nonce, latest, pendingSteer ->
                    Triple(nonce, latest, pendingSteer)
                }.collect { (nonce, latest, pendingSteer) ->
                    onStorageState(nonce, latest, pendingSteer)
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
    }

    private suspend fun onStorageState(nonce: Long, latest: Int, pendingSteer: List<AgentCommit.Steerable>) {
        mutex.withLock {
            if (!initialized) {
                initialized = true
                observedNonce = attachNonce
                if (nonce == attachNonce) {
                    val existing = findFirstCommittedUserMessageText(0..attachIndex.coerceAtMost(latest))
                    if (existing != null) {
                        consumed = true
                        consumedSource = existing.source
                    }
                    scannedIndex = attachIndex.coerceAtMost(latest)
                } else {
                    scannedIndex = attachIndex
                }
            }

            if (nonce != observedNonce || latest < scannedIndex) {
                observedNonce = nonce
                invalidateAttemptLocked()
                val actualLatest = agentState.storage.latestIndex()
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
                    expectedNonce = nonce,
                    latestIndex = actualLatest,
                )
                return
            }

            if (latest > scannedIndex) {
                val fromIndex = scannedIndex + 1
                scannedIndex = latest
                if (consumed) {
                    if (consumedSource is ConsumedTextSource.Steer) {
                        findFirstCommittedUserMessageText(fromIndex..latest)?.let { committed ->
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
                    expectedNonce = nonce,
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
                    expectedNonce = nonce,
                    latestIndex = latest,
                )
            }
        }
    }

    private suspend fun maybeStartGenerationLocked(
        userText: String,
        expectedNonce: Long,
        latestIndex: Int,
    ) {
        if (latestIndex < 0) return
        val currentSettings = settings()
        if (!currentSettings.enabled) return
        if (manuallyRenamed()) return
        val index = agentState.storage.latestIndex()
        if (index < 0) return
        val latest = agentState.storage.getSettingsAt(index)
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
                    expectedNonce = expectedNonce,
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
        expectedNonce: Long,
        expectedName: String,
        title: String,
    ) {
        mutex.withLock {
            if (activeAttemptId != attemptId || observedNonce != expectedNonce) return
            while (true) {
                if (observableStorage != null && observableStorage.cacheNonce.value != expectedNonce) return
                val latest = agentState.storage.latestIndex()
                if (latest < 0) return
                if (manuallyRenamed()) return
                val current = agentState.storage.getSettingsAt(latest)
                if (current.runner is AgentRunnerSettings.Acp || current.name != expectedName) return
                if (agentState.compareAndSetSettings(current, current.copy(name = title))) return
                yield()
            }
        }
    }

    private fun invalidateAttemptLocked() {
        activeAttemptId = null
        activeJob?.cancel()
        activeJob = null
    }

    private suspend fun findFirstCommittedUserMessageText(range: IntRange): FoundUserText? {
        if (range.isEmpty() || range.last < 0) return null
        val bounded = range.first.coerceAtLeast(0)..range.last
        if (bounded.isEmpty()) return null
        val commits = agentState.storage.getCommitsIn(bounded, setOf(AgentCommitType.UserMessage))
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

    private suspend fun findFirstNonblankUserText(
        range: IntRange,
        pendingSteer: List<AgentCommit.Steerable>,
    ): FoundUserText? =
        findFirstCommittedUserMessageText(range) ?: findFirstPendingSteerUserText(pendingSteer)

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
