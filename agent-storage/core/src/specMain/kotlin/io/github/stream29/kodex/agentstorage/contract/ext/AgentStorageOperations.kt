package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlin.time.Clock
import kotlin.time.Instant

/** Publishes the required snapshot-zero state into an empty AgentStorage. */
public expect suspend fun MutableKodexAgentStorage.initialize(initialSettings: KodexAgentSettings)

/**
 * Reconstructs the model-visible message window at [index].
 *
 * When a compaction checkpoint exists at or before [index], projection starts directly
 * at that self-contained [StableContextCompaction] commit (which already carries its
 * bounded `retainedItems` and encrypted compaction summary) and appends commits after
 * the checkpoint through [index], without scanning commits before the checkpoint.
 * Settings, request metadata and runtime state snapshots are not part of the window.
 */
public expect suspend fun KodexAgentStorage.activeMessageWindowAt(index: Int): List<AgentCommit>

/**
 * Returns the latest active [StableContinuation] visible at [throughIndex] for [revertClock],
 * or `null` if no continuation exists in the active compaction window, if a
 * [StableContinuationInvalid] sentinel supersedes it, if its `revertClock` does not match
 * [revertClock], or if subsequent model-output commits supersede it.
 */
public expect suspend fun KodexAgentStorage.latestActiveContinuation(
    revertClock: Long,
    throughIndex: Int,
): StableContinuation?

/**
 * Appends one self-contained compaction output, updated settings, compaction metadata, and
 * continuation record ([continuation] when preserved, otherwise [StableContinuationInvalid]) at
 * a single commit index.
 */
public expect suspend fun MutableKodexAgentStorage.appendCompaction(
    output: CompactionCheckpoint,
    timestamp: Instant,
    nextWindowId: String,
    previousSettings: KodexAgentSettings,
    continuation: StableContinuation? = null,
): Int

/**
 * Computes the bounded retained prefix (up to the 64,000-token retention budget) for a new
 * compaction checkpoint covering commits through [upToIndex].
 */
public expect suspend fun KodexAgentStorage.buildCompactionRetainedItems(
    upToIndex: Int,
): List<CompactionRetainedItem>

/**
 * Allocates the next agent-local `askId` (`1`-based) and appends an unanswered [AskUserEntry]
 * to `AskUserSnapshot` in this storage.
 */
public expect suspend fun MutableKodexAgentStorage.createAskUser(
    questions: RequestUserInputArgs,
    timestamp: Instant = Clock.System.now(),
    deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
): AskUserEntry

/**
 * Records first-time [response] for [askId] in `AskUserSnapshot`.
 *
 * Callers (`KodexAgentState` / `AgentRuntime`) are responsible for enqueuing the corresponding
 * `StableAskUserEvent` into the Agent's `TurnStore` steer control channel.
 *
 * @throws IllegalArgumentException if [askId] does not exist in the current `AskUserSnapshot`.
 * @throws IllegalStateException if [askId] has already been answered.
 */
public expect suspend fun MutableKodexAgentStorage.answerAskUser(
    askId: AskId,
    response: RequestUserInputResponse,
    timestamp: Instant = Clock.System.now(),
): AskUserEntry

/** Thrown before modifying either ask or steer history. */
public class AskUserEntryNotFound(askId: AskId) : IllegalArgumentException("Unknown ask_user askId: $askId")

/** Thrown before modifying either ask or steer history. */
public class AskUserAlreadyAnswered(askId: AskId) : IllegalStateException("ask_user #$askId has already been answered.")
