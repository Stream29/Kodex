@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLoadState
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilePayload
import io.github.stream29.kodex.app.application.contract.EnvironmentHtmlBundleState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewViewModel
import io.github.stream29.kodex.app.application.contract.EnvironmentReviewPatch
import io.github.stream29.kodex.app.application.contract.FileIdentity
import io.github.stream29.kodex.app.application.contract.HtmlPreviewBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

private val PreviewValidPng2x1: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg==",
)

private val PreviewValidPng1x1: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8bUAAAAASUVORK5CYII=",
)

private suspend fun awaitPreviewImageWasmReady() {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
}

private suspend fun ImageComposeScene.pumpPreviewFrames(count: Int = 8, startNanos: Long = 0L) {
    for (i in 0 until count) {
        render(startNanos + i * 16_000_000L).close()
        yield()
    }
}

private fun ImageComposeScene.previewMergedNodes(): List<SemanticsNode> =
    semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }

private fun List<SemanticsNode>.previewDescriptions(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
}

private fun List<SemanticsNode>.previewTexts(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
}

val environmentPreviewPaneImageTest by testSuite {
    test("image file mode provides topbar and body dual enlarge entries with distinct FocusRequesters, hides on bad image, and isolates HTML expansion") {
        withContext(Dispatchers.Default) {
            awaitPreviewImageWasmReady()
            val locationA = EnvironmentFileLocation("env-1", "/repo/photo-a.png")
            val locationB = EnvironmentFileLocation("env-1", "/repo/photo-b.png")
            val locationHtml = EnvironmentFileLocation("env-1", "/repo/report.html")
            val validStateA = EnvironmentPreviewState.File(
                location = locationA,
                loadState = EnvironmentFileLoadState.Loaded(
                    EnvironmentFilePayload(
                        canonicalPath = locationA.path,
                        mimeType = "image/png",
                        kind = EnvironmentFileKind.Image,
                        sizeBytes = PreviewValidPng2x1.size.toLong(),
                        binaryContent = PreviewValidPng2x1,
                        imageWidth = 2,
                        imageHeight = 1,
                    ),
                ),
            )
            val validStateB = EnvironmentPreviewState.File(
                location = locationB,
                loadState = EnvironmentFileLoadState.Loaded(
                    EnvironmentFilePayload(
                        canonicalPath = locationB.path,
                        mimeType = "image/png",
                        kind = EnvironmentFileKind.Image,
                        sizeBytes = PreviewValidPng1x1.size.toLong(),
                        binaryContent = PreviewValidPng1x1,
                        imageWidth = 1,
                        imageHeight = 1,
                    ),
                ),
            )
            val badImageState = EnvironmentPreviewState.File(
                location = locationA,
                loadState = EnvironmentFileLoadState.Loaded(
                    EnvironmentFilePayload(
                        canonicalPath = locationA.path,
                        mimeType = "image/png",
                        kind = EnvironmentFileKind.Image,
                        sizeBytes = 4L,
                        binaryContent = byteArrayOf(0, 1, 2, 3),
                    ),
                ),
            )
            val htmlState = EnvironmentPreviewState.File(
                location = locationHtml,
                documentMode = DocumentPreviewMode.Render,
                loadState = EnvironmentFileLoadState.Loaded(
                    EnvironmentFilePayload(
                        canonicalPath = locationHtml.path,
                        mimeType = "text/html",
                        kind = EnvironmentFileKind.Html,
                        sizeBytes = 13L,
                        textContent = "<html></html>",
                    ),
                ),
                htmlBundleState = EnvironmentHtmlBundleState.Loaded(
                    HtmlPreviewBundle(srcdoc = "<html></html>", warnings = emptyList()),
                ),
                expandedInApp = false,
            )

            var state by mutableStateOf<EnvironmentPreviewState>(validStateA)
            val imageEnlargeCalls = mutableListOf<Triple<ImageBitmap, String, FocusRequester>>()
            var htmlToggleCalls = 0
            val fakeVm = StubPreviewPaneViewModel()

            val scene = ImageComposeScene(width = 480, height = 420, density = Density(1f)) {
                MaterialTheme {
                    EnvironmentPreviewPane(
                        state = state,
                        viewModel = fakeVm,
                        fileReader = null,
                        referenceEnvironments = emptyList(),
                        htmlPlacement = EnvironmentHtmlPlacement(),
                        environmentName = "local",
                        onCollapse = {},
                        onToggleExpanded = { htmlToggleCalls++ },
                        focusExpansionButton = false,
                        onExpansionButtonFocused = {},
                        onEnlargeImageFile = { bmp, title, requester ->
                            imageEnlargeCalls += Triple(bmp, title, requester)
                        },
                    )
                }
            }
            try {
                // 1. Valid image A: both topbar Enlarge preview button and body primary click work with distinct FocusRequesters
                scene.pumpPreviewFrames(8)
                val mergedA = scene.previewMergedNodes()
                val topbarBtn = mergedA.first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Enlarge preview") == true
                }
                val bodyBtn = mergedA.first {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label == "Enlarge"
                }
                topbarBtn.config[SemanticsActions.OnClick].action?.invoke()
                bodyBtn.config[SemanticsActions.OnClick].action?.invoke()
                assertEquals(2, imageEnlargeCalls.size)
                assertEquals(0, htmlToggleCalls)
                assertEquals("photo-a.png", imageEnlargeCalls[0].second)
                assertEquals(2, imageEnlargeCalls[0].first.width)
                assertEquals(1, imageEnlargeCalls[0].first.height)
                assertEquals(imageEnlargeCalls[0].first, imageEnlargeCalls[1].first, "Single decode shared between topbar and body")
                assertNotSame(imageEnlargeCalls[0].third, imageEnlargeCalls[1].third, "Topbar and body must hold distinct FocusRequesters")

                // 2. Switching to valid image B decodes B instead of reusing A's bitmap
                imageEnlargeCalls.clear()
                state = validStateB
                scene.pumpPreviewFrames(8, 200_000_000L)
                scene.previewMergedNodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Enlarge preview") == true
                }.config[SemanticsActions.OnClick].action?.invoke()
                assertEquals(1, imageEnlargeCalls.size)
                assertEquals("photo-b.png", imageEnlargeCalls.single().second)
                assertEquals(1, imageEnlargeCalls.single().first.width)
                assertEquals(1, imageEnlargeCalls.single().first.height)

                // 3. Corrupted image hides both enlarge entries and displays error message
                imageEnlargeCalls.clear()
                state = badImageState
                scene.pumpPreviewFrames(8, 400_000_000L)
                val mergedBad = scene.previewMergedNodes()
                assertFalse("Enlarge preview" in mergedBad.previewDescriptions())
                assertTrue(mergedBad.none { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Enlarge" })
                assertTrue(mergedBad.previewTexts().any { "could not be displayed" in it })

                // 4. HTML preview keeps its own expandedInApp toggle path untouched and never invokes onEnlargeImageFile
                state = htmlState
                scene.pumpPreviewFrames(8, 600_000_000L)
                val htmlEnlargeBtns = scene.previewMergedNodes().filter {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Enlarge preview") == true
                }
                assertEquals(1, htmlEnlargeBtns.size)
                htmlEnlargeBtns.single().config[SemanticsActions.OnClick].action?.invoke()
                assertEquals(1, htmlToggleCalls)
                assertTrue(imageEnlargeCalls.isEmpty())

                // Expanded HTML shows Restore preview to sidebar without duplicating image buttons
                state = htmlState.copy(expandedInApp = true)
                scene.pumpPreviewFrames(8, 800_000_000L)
                val restoreBtns = scene.previewMergedNodes().filter {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Restore preview to sidebar") == true
                }
                assertEquals(1, restoreBtns.size)
                restoreBtns.single().config[SemanticsActions.OnClick].action?.invoke()
                assertEquals(2, htmlToggleCalls)
                assertTrue(imageEnlargeCalls.isEmpty())
            } finally {
                scene.close()
            }
        }
    }
}

private class StubPreviewPaneViewModel : EnvironmentPreviewViewModel {
    override val state: StateFlow<EnvironmentPreviewState> = MutableStateFlow(EnvironmentPreviewState.Empty)
    override val activationRequests: StateFlow<Long> = MutableStateFlow(0L)
    override val pendingReplacement: StateFlow<Boolean> = MutableStateFlow(false)
    override fun openFile(location: EnvironmentFileLocation, htmlBundleRoot: String?) = Unit
    override fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<EnvironmentReviewPatch>,
    ) = Unit
    override fun selectReviewPatch(index: Int) = Unit
    override fun setMode(mode: DocumentPreviewMode) = Unit
    override fun toggleExpanded() = Unit
    override fun openHtmlLocally() = Unit
    override fun retryFile() = Unit
    override fun beginEdit() = Unit
    override fun updateDraft(identity: FileIdentity, text: String) = Unit
    override fun saveText(identity: FileIdentity, text: String) = Unit
    override fun exitEdit() = Unit
    override fun resolveReplacement(discard: Boolean) = Unit
    override fun reconcileSave() = Unit
    override fun reloadDiskVersion() = Unit
}
