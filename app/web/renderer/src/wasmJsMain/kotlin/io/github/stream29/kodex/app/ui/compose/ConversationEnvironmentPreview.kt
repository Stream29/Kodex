package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitleOrFallback
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileLocation
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileRead
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileReader
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentReviewPatch
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FileReadCondition
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.resolveEnvironmentFileReference
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemTarget
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Immutable
internal data class ReferenceEnvironment(
    val environmentId: String,
    val displayName: String,
    val osPlatform: OsPlatform,
)

internal fun List<ReferenceEnvironment>.resolveReference(
    defaultEnvironmentId: String,
    baseDirectory: String,
    reference: String,
): EnvironmentFileLocation? = resolveEnvironmentFileReference(
    environments = this,
    defaultEnvironmentId = defaultEnvironmentId,
    baseDirectory = baseDirectory,
    reference = reference,
    environmentId = ReferenceEnvironment::environmentId,
    displayName = ReferenceEnvironment::displayName,
    osPlatform = ReferenceEnvironment::osPlatform,
)

/**
 * @param sourceRoot null when the Markdown source has no resource root.
 * @return null to omit the root across environments or when the source has no root.
 */
internal fun EnvironmentFileLocation.markdownHtmlBundleRoot(sourceEnvironmentId: String, sourceRoot: String?): String? =
    if (environmentId == sourceEnvironmentId) sourceRoot else null

internal val LocalEnvironmentConversationPreview = staticCompositionLocalOf<ConversationEnvironmentPreview?> { null }
internal val LocalEnvironmentHistoryGeneration = compositionLocalOf<Long?> { null }
/** `null` when no file link action is provided in this composition scope. */
internal val LocalMarkdownLinkOpener = compositionLocalOf<((String) -> Unit)?> { null }
internal val LocalMarkdownImageEnvironment = compositionLocalOf<MarkdownImageEnvironment?> { null }
internal val LocalMarkdownRecordedImages = compositionLocalOf<MarkdownRecordedImages?> { null }

internal class MarkdownImageEnvironment(
    val readerOwner: Any,
    val resolve: (String) -> EnvironmentFileLocation?,
    val read: suspend (EnvironmentFileLocation, FileReadCondition) -> EnvironmentFileRead,
    val open: (EnvironmentFileLocation) -> Unit,
    val refreshVisibleImages: Boolean,
    val htmlBundleRootFor: (EnvironmentFileLocation) -> String? = { null },
)

/**
 * @param htmlBundleRoot null when the Markdown source has no resource root.
 * @param openFile A null second argument opens the target without a resource root.
 */
internal fun markdownImageEnvironment(
    reader: EnvironmentFileReader,
    environments: List<ReferenceEnvironment>,
    defaultEnvironmentId: String,
    baseDirectory: String,
    htmlBundleRoot: String?,
    openFile: (EnvironmentFileLocation, String?) -> Unit,
    refreshVisibleImages: Boolean = false,
): MarkdownImageEnvironment {
    val rootFor = { location: EnvironmentFileLocation ->
        location.markdownHtmlBundleRoot(defaultEnvironmentId, htmlBundleRoot)
    }
    return MarkdownImageEnvironment(
        readerOwner = reader,
        resolve = { reference -> environments.resolveReference(defaultEnvironmentId, baseDirectory, reference) },
        read = { location, condition -> reader.read(location, condition = condition) },
        open = { location -> openFile(location, rootFor(location)) },
        refreshVisibleImages = refreshVisibleImages,
        htmlBundleRootFor = rootFor,
    )
}

internal data class MarkdownRecordedImages(
    val owner: Any,
    val generation: Long,
    val read: suspend (Long, Long, Int?) -> String?,
)

@Stable
internal class ConversationEnvironmentPreview(
    val review: (Long, PatchHistoryItemViewModel) -> Unit,
    private val pendingState: State<Pair<Long, Any>?>,
    private val failureState: State<Pair<Long, String>?>,
    private val busyState: State<Boolean>,
) {
    val loadingPatchIndex: Long? get() = pendingState.value?.first
    val failure: Pair<Long, String>? get() = failureState.value
    val busy: Boolean get() = busyState.value
}

@Composable
internal fun WithEnvironmentConversationPreview(
    viewModel: ApplicationViewModel,
    tab: AgentTabViewModel,
    agent: AgentViewModel,
    environments: List<ReferenceEnvironment>,
    previewBusy: Boolean,
    content: @Composable () -> Unit,
) {
    val preview = viewModel.environmentPreview
    if (preview == null) {
        content()
        return
    }
    val reader = viewModel.environmentFileReader
    val title = readSummary(tab.agentId).displayTitleOrFallback(tab.agentId)
    val settings by agent.settings.collectAsState()
    val latestEnvironments = rememberUpdatedState(environments)
    val latestTitle = rememberUpdatedState(title)
    val latestBusy = rememberUpdatedState(previewBusy)
    val scope = rememberCoroutineScope()
    val requestState = remember(agent, preview, tab.agentId) { mutableStateOf<Job?>(null) }
    val pendingState = remember(agent, preview, tab.agentId) { mutableStateOf<Pair<Long, Any>?>(null) }
    val failureState = remember(agent, preview, tab.agentId) { mutableStateOf<Pair<Long, String>?>(null) }
    fun committedEnvironmentName(id: String): String? =
        latestEnvironments.value.firstOrNull { it.environmentId == id }?.displayName
            ?: agent.environment.value?.takeIf { it.environmentId.value == id }?.displayName
    val openReference: (String) -> Unit = remember(agent, preview) {
        open@{ reference ->
            val captured = agent.settings.value.cwd
            val location = latestEnvironments.value.resolveReference(
                defaultEnvironmentId = captured.environmentId,
                baseDirectory = captured.path,
                reference = reference,
            ) ?: return@open
            preview.openFile(location, location.markdownHtmlBundleRoot(captured.environmentId, captured.path))
        }
    }
    val actions = remember(agent, preview, tab.agentId) {
        ConversationEnvironmentPreview(
            review = review@{ generation, item ->
                if (preview.pendingReplacement.value || preview.state.value.isSavingOrReconciling()) return@review
                val patchIndex = item.index
                val clickedState = item.state.value
                val clickedCallId = (clickedState as? PatchHistoryItemState.Expanded)?.event?.callId
                val clickedFilename = when (clickedState) {
                    is PatchHistoryItemState.Collapsed -> (clickedState.header.target as? PatchHistoryItemTarget.SingleFile)?.filename
                    is PatchHistoryItemState.Expanded -> (clickedState.header.target as? PatchHistoryItemTarget.SingleFile)?.filename
                    is PatchHistoryItemState.Failed -> null
                }
                requestState.value?.cancel()
                val previousActivation = preview.activationRequests.value
                val active = patchIndex to Any()
                pendingState.value = active
                failureState.value = null
                val envName = committedEnvironmentName(agent.settings.value.cwd.environmentId)
                val sourceTitle = latestTitle.value
                requestState.value = scope.launch {
                    try {
                        val patches = agent.history.readTurnPatches(generation, patchIndex)
                            .filter { it.result is StablePatchToolExecutionResult.Success }
                        val files = patches.flatMap { event ->
                            event.diff.hunks.map { it.path }.distinct().map { path -> path to event }
                        }.groupBy({ it.first }, { it.second }).map { (path, changes) ->
                            EnvironmentReviewPatch(path, changes)
                        }
                        if (pendingState.value !== active || preview.activationRequests.value != previousActivation) return@launch
                        if (files.isEmpty()) {
                            failureState.value = patchIndex to "No file changes were recorded for this turn."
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
                        if (pendingState.value === active) {
                            failureState.value = patchIndex to (error.message ?: "Could not load the recorded turn.")
                        }
                    } finally {
                        if (pendingState.value === active) pendingState.value = null
                    }
                }
            },
            pendingState = pendingState,
            failureState = failureState,
            busyState = latestBusy,
        )
    }
    DisposableEffect(requestState) {
        onDispose { requestState.value?.cancel() }
    }
    val cwd = settings.cwd
    val images = remember(reader, preview, environments, cwd) {
        reader?.let {
            markdownImageEnvironment(
                reader = it,
                environments = environments,
                defaultEnvironmentId = cwd.environmentId,
                baseDirectory = cwd.path,
                htmlBundleRoot = cwd.path,
                openFile = preview::openFile,
                refreshVisibleImages = true,
            )
        }
    }
    CompositionLocalProvider(
        LocalEnvironmentConversationPreview provides actions,
        LocalMarkdownLinkOpener provides openReference,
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
        enabled = !loading && !actions.busy,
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
