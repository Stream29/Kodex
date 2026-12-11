package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailure
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOperation
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerQueueStatus
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public actual fun createComposerViewModel(
    ownerId: ComposerOwnerId,
    dependencies: ComposerDependencies,
    ownerScope: CoroutineScope,
): ComposerViewModel = ComposerViewModelImpl(ownerId, dependencies, ownerScope)

/**
 * Owns the Composer draft and command admission without constructing an Agent or repository.
 *
 * Runtime projections are observed only to publish renderer branches. Every command receives the
 * captured owner id, so a late completion can never select a different current owner.
 */
@OptIn(ExperimentalUuidApi::class)
private class ComposerViewModelImpl(
    ownerId: ComposerOwnerId,
    private val dependencies: ComposerDependencies,
    ownerScope: CoroutineScope,
) : ComposerViewModel {
    private val mutableState = MutableStateFlow(
        ComposerState(
            ownerId = ownerId,
            running = dependencies.runtime.running.value,
            pendingSteer = dependencies.runtime.controlsSnapshot.value.steers(),
            requestInput = dependencies.requestInput.presentation.value,
            submitEnabled = dependencies.runtime.submitEnabled?.value != false,
        ),
    )
    private val submissionMutex = Mutex()
    // Recognize our live errors even after another draft supersedes their UI feedback, without
    // keeping an ever-growing table of commands whose successful outcomes are never acknowledged.
    private val commandPrefix = "${Uuid.random()}:"

    override val state: StateFlow<ComposerState> = mutableState.asStateFlow()

    private val observations = buildList<Job> {
        dependencies.runtime.submitEnabled?.let { enabled ->
            add(ownerScope.launch {
                enabled.collect { updateProjection { state -> state.copy(submitEnabled = it) } }
            })
        }
        add(ownerScope.launch {
            dependencies.runtime.running.collect { running ->
                updateProjection { it.copy(running = running) }
            }
        })
        add(ownerScope.launch {
            dependencies.runtime.controlsSnapshot.collect {
                updateProjection { it.withQueue(dependencies.runtime.controlsSnapshot.value) }
            }
        })
        // An execution rejection can arrive before the HTTP 202 reaches the caller.
        add(ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dependencies.runtime.turnErrors.collect { onTurnError(it) }
        })
        add(ownerScope.launch {
            dependencies.requestInput.presentation.collect { presentation ->
                updateProjection { it.copy(requestInput = presentation) }
            }
        })
    }

    init {
        ownerScope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    override fun clear(expectedRevision: Long): Boolean {
        while (true) {
            val current = mutableState.value
            if (
                current.lifecycle == ComposerLifecycle.Closed ||
                current.revision != expectedRevision ||
                current.submission is ComposerSubmissionState.Submitting
            ) {
                return false
            }
            if (current.text.isEmpty()) return true
            val cleared = current.copy(
                text = "",
                revision = current.nextRevision(),
                cursorOffset = 0,
                submission = current.submission.afterEdit(),
            )
            if (mutableState.compareAndSet(current, cleared)) return true
        }
    }

    override fun update(text: String, cursorOffset: Int): Long {
        require(cursorOffset in 0..text.length) {
            "Composer cursor offset must be within the draft."
        }
        while (true) {
            val current = mutableState.value
            if (current.lifecycle == ComposerLifecycle.Closed) {
                error("The Composer is closed.")
            }
            if (current.submission is ComposerSubmissionState.Submitting) {
                return current.revision
            }
            val changed = current.text != text || current.cursorOffset != cursorOffset
            val clearsFailure = current.submission is ComposerSubmissionState.Failed
            if (!changed && !clearsFailure) return current.revision
            val updated = current.copy(
                text = text,
                cursorOffset = cursorOffset,
                revision = current.nextRevision(),
                submission = current.submission.afterEdit(),
            )
            if (mutableState.compareAndSet(current, updated)) return updated.revision
        }
    }

    override suspend fun submit(expectedRevision: Long) {
        if (!submissionMutex.tryLock()) return
        try {
            // Failure wording reads the fixed runtime, not a possibly delayed UI projection.
            val operation = if (dependencies.runtime.running.value) ComposerOperation.Steer else ComposerOperation.Submit
            val commandId = "$commandPrefix${operation.name}:${Uuid.random()}"
            val admitted = updateProjection { current ->
                if (
                    current.revision != expectedRevision || current.text.isBlank() ||
                    current.submission is ComposerSubmissionState.Submitting ||
                    dependencies.runtime.submitEnabled?.value == false
                ) {
                    null
                } else {
                    current.copy(submission = ComposerSubmissionState.Submitting(commandId))
                }
            } ?: return
            val request = TurnControlRequests.Submit(commandId, listOf(ContentItem.InputText(admitted.text.trim())))
            try {
                val receipt = dependencies.submit.submit(admitted.ownerId, request)
                check(receipt.commandId == commandId) { "Submission receipt does not match the sent command." }
            } catch (cancelled: CancellationException) {
                finishAdmission(commandId) { current, _ ->
                    current.copy(submission = ComposerSubmissionState.Editing)
                }
                throw cancelled
            } catch (failure: Exception) {
                val summary = ComposerFailure(
                    operation = operation,
                    message = failure.message.takeUnless { it.isNullOrBlank() }
                        ?: failure.toString().ifBlank { "Composer command failed." },
                    cause = failure,
                )
                val failed = finishAdmission(commandId) { current, _ -> current.withFailure(summary, retainDraft = true) }
                if (failed != null) dependencies.failures.report(failed.ownerId, summary)
                return
            }
            finishAdmission(commandId) { current, submitting ->
                current.copy(
                    text = "",
                    revision = current.nextRevision(),
                    cursorOffset = 0,
                    submission = ComposerSubmissionState.Accepted(commandId, submitting.queue),
                ).withQueue(dependencies.runtime.controlsSnapshot.value)
            }
        } finally {
            submissionMutex.unlock()
        }
    }

    override fun close() {
        updateProjection {
            it.copy(lifecycle = ComposerLifecycle.Closed, submission = ComposerSubmissionState.Editing)
        } ?: return
        observations.forEach(Job::cancel)
    }

    private fun finishAdmission(
        commandId: String,
        transform: (ComposerState, ComposerSubmissionState.Submitting) -> ComposerState,
    ): ComposerState? = updateProjection { current ->
        val submitting = current.submission as? ComposerSubmissionState.Submitting ?: return@updateProjection null
        if (submitting.commandId == commandId) transform(current, submitting) else null
    }

    private fun onTurnError(error: TurnError) {
        if (!error.commandId.startsWith(commandPrefix)) return
        val operation = when (error.commandId.removePrefix(commandPrefix).substringBefore(':')) {
            ComposerOperation.Submit.name -> ComposerOperation.Submit
            ComposerOperation.Steer.name -> ComposerOperation.Steer
            else -> return
        }
        val failure = ComposerFailure(operation, error.message.ifBlank { "Input rejected (${error.code})." }, error)
        val published = updateProjection { current ->
            when (val submission = current.submission) {
                is ComposerSubmissionState.Submitting -> if (submission.commandId == error.commandId) {
                    current.withFailure(failure, retainDraft = true)
                } else current
                is ComposerSubmissionState.Accepted -> if (submission.commandId == error.commandId) {
                    current.withFailure(failure, retainDraft = false)
                } else current
                else -> current
            }
        } ?: return
        dependencies.failures.report(published.ownerId, failure)
    }

    private fun updateProjection(transform: (ComposerState) -> ComposerState?): ComposerState? {
        while (true) {
            val current = mutableState.value
            if (current.lifecycle == ComposerLifecycle.Closed) return null
            val updated = transform(current) ?: return null
            if (mutableState.compareAndSet(current, updated)) return updated
        }
    }
}

private fun ComposerSubmissionState.afterEdit(): ComposerSubmissionState =
    if (this is ComposerSubmissionState.Failed) ComposerSubmissionState.Editing else this

private fun ComposerState.withFailure(failure: ComposerFailure, retainDraft: Boolean): ComposerState = copy(
    revision = if (retainDraft) nextRevision() else revision,
    submission = ComposerSubmissionState.Failed(failure),
)

private fun ControlsSnapshot.steers(): List<AgentCommit.Steerable> =
    commands.filterIsInstance<TurnControl.Steer>().flatMap { it.events }

private fun ComposerState.withQueue(snapshot: ControlsSnapshot): ComposerState = copy(
    pendingSteer = snapshot.steers(),
    submission = when (val status = submission) {
        is ComposerSubmissionState.Submitting -> status.copy(queue = snapshot.queueStatus(status.commandId, status.queue))
        is ComposerSubmissionState.Accepted -> status.copy(queue = snapshot.queueStatus(status.commandId, status.queue))
        else -> status
    },
)

private fun ControlsSnapshot.queueStatus(commandId: String, previous: ComposerQueueStatus): ComposerQueueStatus = when {
    commands.any { it.commandId == commandId } -> ComposerQueueStatus.Queued
    previous == ComposerQueueStatus.Queued -> ComposerQueueStatus.OutcomeUnknown
    else -> previous
}

private fun ComposerState.nextRevision(): Long {
    check(revision < Long.MAX_VALUE) { "Composer revisions are exhausted." }
    return revision + 1
}
