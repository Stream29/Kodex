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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileLocation
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileRead
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileReader
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentReviewChange
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentReviewPatch
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentReviewTurn
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FileReadCondition
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.resolveEnvironmentFileReference
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.applypatch.Hunk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun reviewFileKey(event: StablePatch?, path: String): Pair<String?, String> =
    event?.diff?.environmentId?.takeIf(String::isNotBlank) to path

private fun StablePatch.reviewFileKeys(): Set<Pair<String?, String>> =
    diff.hunks.mapTo(linkedSetOf()) { reviewFileKey(this, it.path) }

private class ReviewSlice(val eventIndex: Int, val event: StablePatch) {
    val hunks = mutableListOf<Hunk>()
}

private fun reviewFiles(patches: Iterable<StablePatch>): List<EnvironmentReviewPatch> {
    val files = linkedMapOf<Pair<String?, String>, MutableList<ReviewSlice>>()
    for ((index, event) in patches.withIndex()) {
        if (event.result !is StablePatchToolExecutionResult.Success) continue
        for (hunk in event.diff.hunks) {
            val slices = files.getOrPut(reviewFileKey(event, hunk.path)) { mutableListOf() }
            val slice = slices.lastOrNull()?.takeIf { it.eventIndex == index }
                ?: ReviewSlice(index, event).also { slices.add(it) }
            slice.hunks.add(hunk)
        }
    }
    return files.map { (fileKey, slices) ->
        EnvironmentReviewPatch(fileKey.second, slices.map { EnvironmentReviewChange(it.event, it.hunks) })
    }
}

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
internal val LocalEnvironmentHistoryRow = compositionLocalOf<CommittedRowKey?> { null }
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

internal class ReviewRequest(
    val row: CommittedRowKey,
    val activation: Long?,
    val error: String? = null,
) {
    inline fun matching(key: CommittedRowKey, currentActivation: () -> Long?): ReviewRequest? =
        takeIf { row == key && activation == currentActivation() }
}

@Stable
internal class ConversationEnvironmentPreview(
    val review: (CommittedRowKey, PatchHistoryItemViewModel) -> Unit,
    private val feedback: State<ReviewRequest?>,
    private val activationState: State<Long?>,
    private val busyState: State<Boolean>,
) {
    fun feedbackFor(row: CommittedRowKey): ReviewRequest? =
        feedback.value?.matching(row) { activationState.value }

    val busy: Boolean get() = busyState.value
}

@Composable
internal fun WithEnvironmentConversationPreview(
    viewModel: ApplicationViewModel,
    tab: AgentTabViewModel,
    agent: AgentViewModel,
    environments: List<ReferenceEnvironment>,
    previewBusy: Boolean,
    previewActivation: Long?,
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
    val latestActivation = rememberUpdatedState(previewActivation)
    val reviewScope = key(agent, preview, tab.agentId) { rememberCoroutineScope() }
    val feedback = remember(reviewScope) { mutableStateOf<ReviewRequest?>(null) }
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
    val actions = remember(reviewScope) {
        ConversationEnvironmentPreview(
            review = review@{ row, item ->
                if (!reviewScope.isActive || agent.head.value.revertClock.value != row.generation) return@review
                if (preview.pendingReplacement.value || preview.state.value.isSavingOrReconciling()) return@review
                val activation = preview.activationRequests.value
                val current = feedback.value?.matching(row) { activation }
                if (current != null && current.error == null) return@review
                val patchIndex = item.index
                val clickedFiles = item.patchEvent?.reviewFileKeys().orEmpty()
                val envName = committedEnvironmentName(agent.settings.value.cwd.environmentId)
                val sourceTitle = latestTitle.value
                val request = ReviewRequest(row, activation)
                feedback.value = request
                reviewScope.coroutineContext.cancelChildren()
                reviewScope.launch {
                    fun canCommit(): Boolean =
                        isActive && feedback.value === request &&
                            agent.head.value.revertClock.value == row.generation &&
                            preview.activationRequests.value == activation

                    var failure: String? = null
                    try {
                        if (!canCommit()) return@launch
                        val result = agent.history.readTurnPatches(row.generation, patchIndex)
                        val files = reviewFiles(result?.patches.orEmpty())
                        if (!canCommit()) return@launch
                        if (result == null || files.isEmpty()) {
                            failure = "No file changes were recorded for this turn."
                        } else {
                            val selectedIndex = files.indexOfFirst {
                                reviewFileKey(it.changes.firstOrNull()?.event, it.path) in clickedFiles
                            }.coerceAtLeast(0)
                            val turn = EnvironmentReviewTurn(tab.agentId, row.generation, result.turnStartIndex)
                            preview.openReview(turn, sourceTitle, envName, "Turn containing patch #$patchIndex", files, selectedIndex)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        val message = error.message ?: "Could not load the recorded turn."
                        val reported = (error as? BusinessCallException)?.failure as? BusinessCallFailure.Reported
                        failure = if (reported?.error?.code == BusinessErrorCode.RESPONSE_LIMIT) {
                            "Review couldn't load the full turn because the response is too large. " +
                                "You can still expand the patch rows already shown in history to see their changes.\n$message"
                        } else message
                    } finally {
                        if (feedback.value === request) {
                            feedback.value = if (failure != null && canCommit()) ReviewRequest(row, activation, failure) else null
                        }
                    }
                }
            },
            feedback = feedback,
            activationState = latestActivation,
            busyState = latestBusy,
        )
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
    val row = LocalEnvironmentHistoryRow.current ?: return
    val request = actions.feedbackFor(row)
    val loading = request != null && request.error == null
    CompactTextButton(
        onClick = { actions.review(row, item) },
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
internal fun EnvironmentReviewFailure() {
    val actions = LocalEnvironmentConversationPreview.current ?: return
    val row = LocalEnvironmentHistoryRow.current ?: return
    actions.feedbackFor(row)?.error?.let {
        Text(
            it,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 26.dp, end = 8.dp, bottom = 2.dp),
        )
    }
}
