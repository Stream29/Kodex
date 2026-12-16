package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.*
import io.github.stream29.kodex.app.webrenderersmoke.*
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchAffectedPaths
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

val conversationWorkspacePreviewTest by testSuite {
    test("patch Review button stays beside header without overlapping collapsed, expanded, or error content") { offscreenTest {
        val path = "src/alpha.kt"
        val event = succeededPatch("call-alpha", path, "val alpha = 1")
        val header = PatchHistoryItemHeader(
            PatchHistoryItemTarget.SingleFile("alpha.kt"),
            PatchHistoryItemStatus.Completed,
            12.milliseconds,
        )
        val states = MutableStateFlow<PatchHistoryItemState>(PatchHistoryItemState.Collapsed(header))
        val item = object : PatchHistoryItemViewModel {
            override val index = 4
            override val state = states
            override fun expand() { states.value = PatchHistoryItemState.Expanded(header, event) }
            override fun collapse() { states.value = PatchHistoryItemState.Collapsed(header) }
        }
        var reviewCalls = 0
        var failure by mutableStateOf<Pair<Int, String>?>(null)

        OffscreenScene.create(width = 560, height = 420) {
            MaterialTheme {
                val actions = ConversationWorkspacePreview(
                    openReference = { false },
                    review = { _, clicked ->
                        assertSame(item, clicked)
                        reviewCalls++
                    },
                    loadingPatchIndex = null,
                    failure = failure,
                )
                CompositionLocalProvider(
                    LocalWorkspaceConversationPreview provides actions,
                    LocalWorkspaceHistoryGeneration provides 1L,
                ) {
                    val renderer = rememberComposeHistoryItemRenderer()
                    HistoryItemContent(item, renderer)
                }
            }
        }.use { scene ->
            scene.settle("collapsed patch with Review") {
                scene.hasText("Edit alpha.kt") && scene.hasText("Review")
            }
            val collapsedTitle = scene.text("Edit alpha.kt").boundsInRoot
            val collapsedReview = scene.text("Review").boundsInRoot
            assertTrue(
                collapsedTitle.right <= collapsedReview.left,
                "Collapsed title ($collapsedTitle) must not overlap Review button ($collapsedReview)",
            )
            assertTrue(
                collapsedReview.top < collapsedTitle.bottom && collapsedTitle.top < collapsedReview.bottom,
                "Review button ($collapsedReview) should align on the same header row as title ($collapsedTitle)",
            )

            scene.click("Review")
            assertEquals(1, reviewCalls)

            scene.clickDescription("Expand History item: Edit alpha.kt")
            scene.settle("expanded patch with Review") { scene.hasText("+ val alpha = 1") }
            val expandedTitle = scene.text("Edit alpha.kt").boundsInRoot
            val expandedReview = scene.text("Review").boundsInRoot
            val diffLine = scene.text("+ val alpha = 1").boundsInRoot
            assertTrue(
                expandedTitle.right <= expandedReview.left,
                "Expanded title ($expandedTitle) must not overlap Review button ($expandedReview)",
            )
            assertTrue(
                expandedReview.bottom <= diffLine.top,
                "Review button ($expandedReview) must stay above expanded diff ($diffLine)",
            )

            failure = 4 to "Could not load the recorded turn."
            scene.settle("review failure below row") { scene.hasText("Could not load the recorded turn.") }
            val errorBounds = scene.text("Could not load the recorded turn.").boundsInRoot
            assertTrue(
                diffLine.bottom <= errorBounds.top,
                "Review error ($errorBounds) must appear below expanded patch content ($diffLine)",
            )
        }
    } }

    test("failed patch row hides the Review button") { offscreenTest {
        val header = PatchHistoryItemHeader(
            PatchHistoryItemTarget.SingleFile("denied.txt"),
            PatchHistoryItemStatus.Failed,
            8.milliseconds,
        )
        val states = MutableStateFlow<PatchHistoryItemState>(PatchHistoryItemState.Collapsed(header))
        val item = object : PatchHistoryItemViewModel {
            override val index = 2
            override val state = states
            override fun expand() = Unit
            override fun collapse() = Unit
        }
        OffscreenScene.create(width = 560, height = 240) {
            MaterialTheme {
                val actions = ConversationWorkspacePreview(
                    openReference = { false },
                    review = { _, _ -> error("Review should not be clickable on failed patches") },
                    loadingPatchIndex = null,
                    failure = null,
                )
                CompositionLocalProvider(
                    LocalWorkspaceConversationPreview provides actions,
                    LocalWorkspaceHistoryGeneration provides 1L,
                ) {
                    val renderer = rememberComposeHistoryItemRenderer()
                    HistoryItemContent(item, renderer)
                }
            }
        }.use { scene ->
            scene.settle("failed patch rendered") { scene.hasText("Failed to edit denied.txt") }
            assertFalse(scene.hasText("Review"), "Failed patch row must not show a Review button")
        }
    } }

    test("clicking Review excludes failed patches and selects the clicked patch file") { runtimeScene { _, runtime, owner ->
        val failedPatch = StablePatch(
            callId = "call-denied",
            diff = Patch("", listOf(AddFileHunk("/etc/denied.txt", "denied"))),
            result = StablePatchToolExecutionResult.Failure(
                "FAILED_TOOL_ERROR: Remote execution failed on environment 'thinkpad-ubuntu': IOException: mkdir failed: Permission denied",
            ),
        )
        val firstOk = succeededPatch("call-first", "src/first.kt", "val first = 1")
        val secondOk = succeededPatch("call-second", "src/second.kt", "val second = 2")

        val baseAgent = pageAgent("review-filter", runtime, owner)
        val historyWithTurnPatches = object : AgentHistoryViewModel by baseAgent.history {
            override suspend fun readTurnPatches(generation: Long, patchIndex: Int): List<StablePatch> =
                listOf(failedPatch, firstOk, secondOk)
        }
        val agent = object : io.github.stream29.kodex.app.agent.contract.AgentViewModel by baseAgent {
            override val history: AgentHistoryViewModel = historyWithTurnPatches
        }
        val tab = NavigationAgentTab(77, "Review session", agent)
        val preview = object : WorkspacePreviewFixture() {
            override val state = MutableStateFlow<WorkspacePreviewState>(WorkspacePreviewState.Empty)
            override val activationRequests = MutableStateFlow(0L)
            override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) =
                error("Unexpected file open")
            override fun openReview(
                sourceAgentId: AgentId, sourceTitle: String, environmentName: String?, turnLabel: String,
                patches: List<WorkspaceReviewPatch>,
            ) = error("Review must carry the requested selection in its opening command")
            override fun openReview(
                sourceAgentId: AgentId,
                sourceTitle: String,
                environmentName: String?,
                turnLabel: String,
                patches: List<WorkspaceReviewPatch>,
                selectedIndex: Int,
            ) {
                state.value = WorkspacePreviewState.Review(sourceAgentId, sourceTitle, environmentName, turnLabel, patches, selectedIndex)
                activationRequests.value++
            }
            override fun selectReviewPatch(index: Int) = error("Unexpected second Review command")
            override fun setMode(mode: DocumentPreviewMode) = error("Unexpected mode")
            override fun toggleExpanded() = error("Unexpected expand")
            override fun openHtmlLocally() = error("Unexpected open-local")
            override fun retryFile() = error("Unexpected retry")
        }
        val app = object : NavigationApplication(listOf(tab)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override val workspacePreview = preview
        }
        val secondHeader = PatchHistoryItemHeader(
            PatchHistoryItemTarget.SingleFile("second.kt"),
            PatchHistoryItemStatus.Completed,
            5.milliseconds,
        )
        val secondStates = MutableStateFlow<PatchHistoryItemState>(PatchHistoryItemState.Collapsed(secondHeader))
        val secondItem = object : PatchHistoryItemViewModel {
            override val index = 9
            override val state = secondStates
            override fun expand() { secondStates.value = PatchHistoryItemState.Expanded(secondHeader, secondOk) }
            override fun collapse() { secondStates.value = PatchHistoryItemState.Collapsed(secondHeader) }
        }
        try {
            OffscreenScene.create(width = 560, height = 280) {
                MaterialTheme {
                    WithWorkspaceConversationPreview(app, tab, agent, emptyList()) {
                        CompositionLocalProvider(LocalWorkspaceHistoryGeneration provides 1L) {
                            Column(Modifier.fillMaxWidth()) {
                                HistoryItemContent(secondItem, rememberComposeHistoryItemRenderer())
                            }
                        }
                    }
                }
            }.use { scene ->
                scene.settle("patch item ready") {
                    scene.hasText("Edit second.kt") && scene.hasText("Review")
                }
                scene.click("Review")
                scene.settle("review opened") { preview.state.value is WorkspacePreviewState.Review }
                val review = assertIs<WorkspacePreviewState.Review>(preview.state.value)
                assertEquals(listOf("src/first.kt", "src/second.kt"), review.patches.map { it.path })
                assertEquals(1, review.selectedIndex)
            }
        } finally {
            baseAgent.closeFixture()
        }
    } }
}

private fun succeededPatch(callId: String, path: String, contents: String): StablePatch =
    StablePatch(
        callId = callId,
        diff = Patch("", listOf(AddFileHunk(path, contents))),
        result = StablePatchToolExecutionResult.Success(
            PatchApplyResult(PatchAffectedPaths(listOf(path), emptyList(), emptyList())),
        ),
    )
