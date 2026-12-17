package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.WorkspacePreviewState
import io.github.stream29.kodex.app.application.contract.WorkspaceFileTarget
import io.github.stream29.kodex.app.application.contract.WorkspaceInlineImage
import io.github.stream29.kodex.app.application.contract.WorkspaceReviewPatch
import io.github.stream29.kodex.app.application.contract.WorkspaceSaveState
import io.github.stream29.kodex.app.application.contract.resolveWorkspaceFileReference
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemTarget
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal val LocalWorkspaceConversationPreview = staticCompositionLocalOf<ConversationWorkspacePreview?> { null }
internal val LocalWorkspaceHistoryGeneration = compositionLocalOf<Long?> { null }
internal val LocalMarkdownImageWorkspace = compositionLocalOf<MarkdownImageWorkspace?> { null }
internal val LocalMarkdownRecordedImages = compositionLocalOf<MarkdownRecordedImages?> { null }

internal class MarkdownImageWorkspace(
    val owner: Any,
    val resolve: (String) -> WorkspaceFileTarget?,
    val read: suspend (WorkspaceFileTarget, String?) -> WorkspaceInlineImage?,
    val open: (WorkspaceFileTarget) -> Unit,
    val refreshVisibleImages: Boolean,
)

internal fun markdownImageWorkspace(
    owner: Any,
    target: WorkspaceFileTarget,
    read: suspend (WorkspaceFileTarget, String?) -> WorkspaceInlineImage?,
    open: (WorkspaceFileTarget) -> Unit,
    refreshVisibleImages: Boolean = false,
): MarkdownImageWorkspace = MarkdownImageWorkspace(
    owner,
    { reference -> resolveWorkspaceFileReference(target.rootDirectory, reference)?.let { target.copy(path = it) } },
    read,
    open,
    refreshVisibleImages,
)

internal data class MarkdownRecordedImages(
    val owner: Any,
    val generation: Long,
    val read: suspend (Long, Int, Int?) -> String?,
)

internal class ConversationWorkspacePreview(
    val openReference: (String) -> Boolean,
    val review: (Long, PatchHistoryItemViewModel) -> Unit,
    val loadingPatchIndex: Int?,
    val failure: Pair<Int, String>?,
    val saving: Boolean = false,
)

@Composable
internal fun WithWorkspaceConversationPreview(
    viewModel: ApplicationViewModel,
    tab: AgentTabViewModel,
    agent: AgentViewModel,
    environments: List<EnvironmentDescriptor>,
    content: @Composable () -> Unit,
) {
    val preview = viewModel.workspacePreview
    if (preview == null) {
        content()
        return
    }
    val title by tab.name.collectAsState()
    val settings by agent.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var request by remember(agent) { mutableStateOf<Job?>(null) }
    var pending by remember(agent) { mutableStateOf<Pair<Int, Any>?>(null) }
    var failure by remember(agent) { mutableStateOf<Pair<Int, String>?>(null) }
    val previewState by preview.state.collectAsState()
    fun WorkspacePreviewState.isSaving() =
        this is WorkspacePreviewState.File && editSession?.saveState is WorkspaceSaveState.Saving
    fun committedEnvironmentName(id: String): String? =
        environments.firstOrNull { it.environmentId.value == id }?.displayName
            ?: agent.environment.value?.takeIf { it.environmentId.value == id }?.displayName
    val actions = ConversationWorkspacePreview(
        openReference = open@{ reference ->
            val captured = agent.settings.value.cwd
            val path = resolveWorkspaceFileReference(captured.path, reference) ?: return@open false
            preview.openFile(
                captured.environmentId,
                committedEnvironmentName(captured.environmentId),
                captured.path,
                path,
            )
            true
        },
        review = review@{ generation, item ->
            if (preview.state.value.isSaving()) return@review
            val patchIndex = item.index
            val clickedState = item.state.value
            val clickedCallId = (clickedState as? PatchHistoryItemState.Expanded)?.event?.callId
            val clickedFilename = when (clickedState) {
                is PatchHistoryItemState.Collapsed -> (clickedState.header.target as? PatchHistoryItemTarget.SingleFile)?.filename
                is PatchHistoryItemState.Expanded -> (clickedState.header.target as? PatchHistoryItemTarget.SingleFile)?.filename
                is PatchHistoryItemState.Failed -> null
            }
            request?.cancel()
            val previousActivation = preview.activationRequests.value
            val active = patchIndex to Any()
            pending = active
            failure = null
            val envName = committedEnvironmentName(agent.settings.value.cwd.environmentId)
            val sourceTitle = title
            request = scope.launch {
                try {
                    val patches = agent.history.readTurnPatches(generation, patchIndex)
                        .filter { it.result is StablePatchToolExecutionResult.Success }
                    val files = patches.flatMap { event ->
                        event.diff.hunks.map { it.path }.distinct().map { path -> path to event }
                    }.groupBy({ it.first }, { it.second }).map { (path, changes) ->
                        WorkspaceReviewPatch(path, changes)
                    }
                    if (pending !== active || preview.activationRequests.value != previousActivation) return@launch
                    if (files.isEmpty()) {
                        failure = patchIndex to "No file changes were recorded for this turn."
                    } else {
                        val selectedIndex = when {
                            clickedCallId != null -> files.indexOfFirst { entry ->
                                entry.patches.any { it.callId == clickedCallId }
                            }
                            clickedFilename != null -> files.indexOfFirst { entry ->
                                workspaceFileName(entry.path) == clickedFilename
                            }
                            else -> 0
                        }.coerceAtLeast(0)
                        preview.openReview(tab.agentId, sourceTitle, envName, "Turn containing patch #$patchIndex", files, selectedIndex)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (pending === active) failure = patchIndex to (error.message ?: "Could not load the recorded turn.")
                } finally {
                    if (pending === active) pending = null
                }
            }
        },
        loadingPatchIndex = pending?.first,
        failure = failure,
        saving = previewState.isSaving(),
    )
    val cwd = settings.cwd
    val imageTarget = WorkspaceFileTarget(cwd.environmentId, committedEnvironmentName(cwd.environmentId), cwd.path, "")
    val images = remember(agent, preview, imageTarget) {
        markdownImageWorkspace(agent, imageTarget, preview::readInlineImage, preview::openFile, refreshVisibleImages = true)
    }
    CompositionLocalProvider(
        LocalWorkspaceConversationPreview provides actions,
        LocalMarkdownImageWorkspace provides images,
        content = content,
    )
}

@Composable
internal fun WorkspaceReviewButton(item: PatchHistoryItemViewModel) {
    val actions = LocalWorkspaceConversationPreview.current ?: return
    val generation = LocalWorkspaceHistoryGeneration.current ?: return
    val loading = actions.loadingPatchIndex == item.index
    CompactTextButton(
        onClick = { actions.review(generation, item) },
        enabled = !loading && !actions.saving,
        contentPadding = PaddingValues(horizontal = 6.dp),
    ) {
        Text(
            if (loading) "Loading Review…" else "Review",
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
internal fun WorkspaceReviewFailure(item: PatchHistoryItemViewModel) {
    val actions = LocalWorkspaceConversationPreview.current ?: return
    actions.failure?.takeIf { it.first == item.index }?.let {
        Text(
            it.second,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 26.dp, end = 8.dp, bottom = 2.dp),
        )
    }
}
