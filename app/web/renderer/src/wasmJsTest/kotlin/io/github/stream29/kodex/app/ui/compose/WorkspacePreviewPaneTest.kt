package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.webrenderersmoke.OffscreenScene
import io.github.stream29.kodex.app.webrenderersmoke.offscreenTest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val workspacePreviewPaneTest by testSuite {
    test("Preview shows Refresh file button only for file previews and triggers retryFile") { offscreenTest {
        val target = WorkspaceFileTarget("desk", "Desk", "/repo", "/repo/notes.txt")
        var version = 1
        var refreshCalls = 0
        val states = MutableStateFlow<WorkspacePreviewState>(WorkspacePreviewState.Empty)
        val preview = object : WorkspacePreviewViewModel {
            override val state = states
            override val activationRequests = MutableStateFlow(0L)
            override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) =
                error("Unexpected file open")
            override fun openReview(
                sourceAgentId: AgentId,
                sourceTitle: String,
                environmentName: String?,
                turnLabel: String,
                patches: List<WorkspaceReviewPatch>,
            ) = error("Unexpected review open")
            override fun selectReviewPatch(index: Int) = error("Unexpected review patch")
            override fun setMode(mode: DocumentPreviewMode) = error("Unexpected mode")
            override fun toggleExpanded() = error("Unexpected expand")
            override fun openHtmlLocally() = error("Unexpected open-local")
            override suspend fun saveText(original: WorkspaceFilePayload, text: String) = error("Unexpected save")
            override fun retryFile() {
                refreshCalls++
                version++
                states.value = WorkspacePreviewState.File(
                    target = target,
                    loadState = WorkspaceFileLoadState.Loaded(
                        WorkspaceFilePayload(
                            canonicalPath = target.path,
                            mimeType = "text/plain",
                            kind = WorkspaceFileKind.Text,
                            sizeBytes = 12,
                            textContent = "Content v$version",
                        ),
                    ),
                )
            }
        }

        OffscreenScene.create(width = 360, height = 420) {
            MaterialTheme {
                val current by preview.state.collectAsState()
                WorkspacePreviewPane(
                    state = current,
                    viewModel = preview,
                    htmlPlacement = WorkspaceHtmlPlacement(),
                    environmentName = "Desk",
                    onCollapse = {},
                    onToggleExpanded = {},
                    focusExpansionButton = false,
                    onExpansionButtonFocused = {},
                )
            }
        }.use { scene ->
            scene.settle("empty preview") { scene.hasText("Preview") }
            assertFalse(scene.hasDescription("Refresh file"))

            states.value = WorkspacePreviewState.File(
                target = target,
                loadState = WorkspaceFileLoadState.Loaded(
                    WorkspaceFilePayload(
                        canonicalPath = target.path,
                        mimeType = "text/plain",
                        kind = WorkspaceFileKind.Text,
                        sizeBytes = 12,
                        textContent = "Content v1",
                    ),
                ),
            )
            scene.settle("loaded file preview") {
                scene.hasText("Content v1") && scene.hasDescription("Refresh file")
            }

            scene.clickDescription("Refresh file")
            scene.settle("refreshed file preview") { scene.hasText("Content v2") }
            assertEquals(1, refreshCalls)

            states.value = WorkspacePreviewState.Review(
                sourceAgentId = AgentId(1),
                sourceTitle = "Session",
                environmentName = "Desk",
                turnLabel = "Turn 1",
                patches = listOf(WorkspaceReviewPatch("notes.txt", emptyList())),
                selectedIndex = 0,
            )
            scene.settle("review preview") { scene.hasText("Review") }
            assertFalse(scene.hasDescription("Refresh file"))
        }
    } }
}
