package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.WorkspaceReviewPatch
import io.github.stream29.kodex.app.application.contract.resolveWorkspaceFileReference
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal val LocalWorkspaceConversationPreview = staticCompositionLocalOf<ConversationWorkspacePreview?> { null }
internal val LocalWorkspaceHistoryGeneration = compositionLocalOf<Long?> { null }

internal class ConversationWorkspacePreview(
    val openReference: (String) -> Boolean,
    val review: (Long, Int) -> Unit,
    val loadingPatchIndex: Int?,
    val failure: Pair<Int, String>?,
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
    val scope = rememberCoroutineScope()
    var request by remember(agent) { mutableStateOf<Job?>(null) }
    var pending by remember(agent) { mutableStateOf<Pair<Int, Any>?>(null) }
    var failure by remember(agent) { mutableStateOf<Pair<Int, String>?>(null) }
    fun committedEnvironmentName(id: String): String? =
        agent.environment.value?.takeIf { it.environmentId.value == id }?.displayName
            ?: environments.firstOrNull { it.environmentId.value == id }?.displayName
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
        review = { generation, patchIndex ->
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
                    val files = patches.flatMap { event ->
                        event.diff.hunks.map { it.path }.distinct().map { path -> path to event }
                    }.groupBy({ it.first }, { it.second }).map { (path, changes) ->
                        WorkspaceReviewPatch(path, changes)
                    }
                    if (pending !== active || preview.activationRequests.value != previousActivation) return@launch
                    if (files.isEmpty()) failure = patchIndex to "No file changes were recorded for this turn."
                    else preview.openReview(tab.agentId, sourceTitle, envName, "Turn containing patch #$patchIndex", files)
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
    )
    CompositionLocalProvider(LocalWorkspaceConversationPreview provides actions, content = content)
}

@Composable
internal fun WorkspaceReviewLaunch(item: PatchHistoryItemViewModel) {
    val actions = LocalWorkspaceConversationPreview.current ?: return
    val generation = LocalWorkspaceHistoryGeneration.current ?: return
    val loading = actions.loadingPatchIndex == item.index
    CompactTextButton(onClick = { actions.review(generation, item.index) }, enabled = !loading) {
        Text(if (loading) "Loading Review…" else "Review")
    }
    actions.failure?.takeIf { it.first == item.index }?.let {
        Text(it.second, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}
