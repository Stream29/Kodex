package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.app.ui.readSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitle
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
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import io.github.stream29.kodex.app.application.contract.EnvironmentFileTarget
import io.github.stream29.kodex.app.application.contract.EnvironmentInlineImage
import io.github.stream29.kodex.app.application.contract.EnvironmentReviewPatch
import io.github.stream29.kodex.app.application.contract.EnvironmentSaveState
import io.github.stream29.kodex.app.application.contract.resolveEnvironmentFileReference
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemTarget
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal val LocalEnvironmentConversationPreview = staticCompositionLocalOf<ConversationEnvironmentPreview?> { null }
internal val LocalEnvironmentHistoryGeneration = compositionLocalOf<Long?> { null }
internal val LocalMarkdownImageEnvironment = compositionLocalOf<MarkdownImageEnvironment?> { null }
internal val LocalMarkdownRecordedImages = compositionLocalOf<MarkdownRecordedImages?> { null }

internal class MarkdownImageEnvironment(
    val owner: Any,
    val resolve: (String) -> EnvironmentFileTarget?,
    val read: suspend (EnvironmentFileTarget, String?) -> EnvironmentInlineImage?,
    val open: (EnvironmentFileTarget) -> Unit,
    val refreshVisibleImages: Boolean,
)

internal fun markdownImageEnvironment(
    owner: Any,
    target: EnvironmentFileTarget,
    read: suspend (EnvironmentFileTarget, String?) -> EnvironmentInlineImage?,
    open: (EnvironmentFileTarget) -> Unit,
    refreshVisibleImages: Boolean = false,
): MarkdownImageEnvironment = MarkdownImageEnvironment(
    owner,
    { reference -> resolveEnvironmentFileReference(target.rootDirectory, reference)?.let { target.copy(path = it) } },
    read,
    open,
    refreshVisibleImages,
)

internal data class MarkdownRecordedImages(
    val owner: Any,
    val generation: Long,
    val read: suspend (Long, Long, Int?) -> String?,
)

internal class ConversationEnvironmentPreview(
    val openReference: (String) -> Boolean,
    val review: (Long, PatchHistoryItemViewModel) -> Unit,
    val loadingPatchIndex: Long?,
    val failure: Pair<Long, String>?,
    val saving: Boolean = false,
)

@Composable
internal fun WithEnvironmentConversationPreview(
    viewModel: ApplicationViewModel,
    tab: AgentTabViewModel,
    agent: AgentViewModel,
    environments: List<EnvironmentDescriptor>,
    content: @Composable () -> Unit,
) {
    val preview = viewModel.environmentPreview
    if (preview == null) {
        content()
        return
    }
    val title = readSummary(tab.agentId)?.displayTitle() ?: "Agent #${tab.agentId}"
    val settings by agent.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var request by remember(agent) { mutableStateOf<Job?>(null) }
    var pending by remember(agent) { mutableStateOf<Pair<Long, Any>?>(null) }
    var failure by remember(agent) { mutableStateOf<Pair<Long, String>?>(null) }
    val previewState by preview.state.collectAsState()
    fun EnvironmentPreviewState.isSaving() =
        this is EnvironmentPreviewState.File && editSession?.saveState is EnvironmentSaveState.Saving
    fun committedEnvironmentName(id: String): String? =
        environments.firstOrNull { it.environmentId.value == id }?.displayName
            ?: agent.environment.value?.takeIf { it.environmentId.value == id }?.displayName
    val actions = ConversationEnvironmentPreview(
        openReference = open@{ reference ->
            val captured = agent.settings.value.cwd
            val path = resolveEnvironmentFileReference(captured.path, reference) ?: return@open false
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
                        EnvironmentReviewPatch(path, changes)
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
                                environmentFileName(entry.path) == clickedFilename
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
    val imageTarget = EnvironmentFileTarget(cwd.environmentId, committedEnvironmentName(cwd.environmentId), cwd.path, "")
    val images = remember(agent, preview, imageTarget) {
        markdownImageEnvironment(agent, imageTarget, preview::readInlineImage, preview::openFile, refreshVisibleImages = true)
    }
    CompositionLocalProvider(
        LocalEnvironmentConversationPreview provides actions,
        LocalMarkdownImageEnvironment provides images,
        content = content,
    )
}

@Composable
internal fun EnvironmentReviewButton(item: PatchHistoryItemViewModel) {
    val actions = LocalEnvironmentConversationPreview.current ?: return
    val generation = LocalEnvironmentHistoryGeneration.current ?: return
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
internal fun EnvironmentReviewFailure(item: PatchHistoryItemViewModel) {
    val actions = LocalEnvironmentConversationPreview.current ?: return
    actions.failure?.takeIf { it.first == item.index }?.let {
        Text(
            it.second,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 26.dp, end = 8.dp, bottom = 2.dp),
        )
    }
}
