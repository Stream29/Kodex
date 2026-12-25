package io.github.stream29.kodex.frontend.component.composer.viewmodel.agent


import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerDependencies
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerFailure
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerLifecycle
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerOwnerId
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerSubmissionState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public actual fun createComposerViewModel(
    ownerId: ComposerOwnerId,
    dependencies: ComposerDependencies,
    ownerScope: CoroutineScope,
): ComposerViewModel = ComposerViewModelImpl(ownerId, dependencies, ownerScope)

public actual fun createComposerDraft(ownerId: ComposerOwnerId, ownerScope: CoroutineScope): ComposerViewModel =
    ComposerViewModelImpl(ownerId, null, ownerScope)

@OptIn(ExperimentalUuidApi::class)
private class ComposerViewModelImpl(
    ownerId: ComposerOwnerId,
    private val dependencies: ComposerDependencies?,
    private val ownerScope: CoroutineScope,
) : ComposerViewModel {
    private val mutableState = MutableStateFlow(
        ComposerState(ownerId, submitEnabled = dependencies != null && dependencies.submitEnabled?.value != false),
    )
    override val state: StateFlow<ComposerState> = mutableState.asStateFlow()

    private val observation = dependencies?.submitEnabled?.let { enabled ->
        ownerScope.launch {
            enabled.collect { value -> updateProjection { it.copy(submitEnabled = value) } }
        }
    }

    init {
        ownerScope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    override fun clear(expectedRevision: Long): Boolean =
        updateProjection { current ->
            when {
                current.revision != expectedRevision || current.submission is ComposerSubmissionState.Submitting -> null
                current.text.isEmpty() -> current
                else -> current.copy(
                    text = "", revision = current.nextRevision(), cursorOffset = 0,
                    submission = ComposerSubmissionState.Editing,
                )
            }
        } != null

    override fun update(text: String, cursorOffset: Int): Long {
        require(cursorOffset in 0..text.length) { "Composer cursor offset must be within the draft." }
        return checkNotNull(updateProjection { current ->
            when {
                current.submission is ComposerSubmissionState.Submitting -> current
                current.text == text && current.cursorOffset == cursorOffset &&
                    current.submission !is ComposerSubmissionState.Failed -> current
                else -> current.copy(
                    text = text, cursorOffset = cursorOffset, revision = current.nextRevision(),
                    submission = ComposerSubmissionState.Editing,
                )
            }
        }) { "The Composer is closed." }.revision
    }

    override suspend fun submit(expectedRevision: Long) {
        val ports = dependencies ?: return
        currentCoroutineContext().ensureActive()
        // The renderer awaits the owner job; cancelling that wait cannot cancel the port call.
        ownerScope.async(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().ensureActive()
            val commandId = Uuid.random().toString()
            val admitted = updateProjection { current ->
                if (current.revision != expectedRevision || current.text.isBlank() ||
                    current.submission is ComposerSubmissionState.Submitting || ports.submitEnabled?.value == false
                ) null else current.copy(submission = ComposerSubmissionState.Submitting(commandId))
            } ?: return@async
            val request = TurnControlRequests.Submit(commandId, listOf(ContentItem.InputText(admitted.text.trim())))
            try {
                val receipt = ports.submit.submit(admitted.ownerId, request)
                check(receipt.commandId == commandId) {
                    "Submission receipt ${receipt.commandId} does not match sent command $commandId."
                }
            } catch (cancelled: CancellationException) {
                finishAdmission(commandId) { it.copy(submission = ComposerSubmissionState.Editing) }
                throw cancelled
            } catch (failure: Exception) {
                val diagnostic = ComposerFailure(failure.message?.takeIf(String::isNotBlank) ?: failure.toString(), failure)
                val failed = finishAdmission(commandId) {
                    it.copy(revision = it.nextRevision(), submission = ComposerSubmissionState.Failed(diagnostic))
                }
                if (failed != null) ports.failures.report(failed.ownerId, diagnostic)
                return@async
            }
            finishAdmission(commandId) {
                it.copy(
                    text = "", revision = it.nextRevision(), cursorOffset = 0,
                    submission = ComposerSubmissionState.Editing,
                )
            }
        }.await()
    }

    override fun close() {
        updateProjection {
            it.copy(lifecycle = ComposerLifecycle.Closed, submission = ComposerSubmissionState.Editing)
        } ?: return
        observation?.cancel()
    }

    private fun finishAdmission(commandId: String, transform: (ComposerState) -> ComposerState): ComposerState? =
        updateProjection { current ->
            if ((current.submission as? ComposerSubmissionState.Submitting)?.commandId == commandId) {
                transform(current)
            } else null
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

private fun ComposerState.nextRevision(): Long {
    check(revision < Long.MAX_VALUE) { "Composer revisions are exhausted." }
    return revision + 1
}
