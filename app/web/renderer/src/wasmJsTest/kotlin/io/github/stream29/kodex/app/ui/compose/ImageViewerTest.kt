@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private suspend fun awaitImageViewerWasmReady() {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
}

private suspend fun ImageComposeScene.pumpViewerFrames(count: Int = 8, startNanos: Long = 0L) {
    for (i in 0 until count) {
        render(startNanos + i * 16_000_000L).close()
        yield()
    }
}

private fun ImageComposeScene.viewerMergedNodes(): List<SemanticsNode> =
    semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }

private fun ImageComposeScene.viewerUnmergedNodes(): List<SemanticsNode> =
    semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }

private fun List<SemanticsNode>.viewerTexts(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
}

private fun List<SemanticsNode>.findButton(text: String): SemanticsNode = first { node ->
    node.config.getOrNull(SemanticsActions.OnClick) != null &&
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
}

val imageViewerTest by testSuite {
    test("toolbar exposes shared controls, focuses Close once, enforces OpenFile busy guard and safe OpenExternalUrl") {
        withContext(Dispatchers.Default) {
            awaitImageViewerWasmReady()
            val fileLocation = EnvironmentFileLocation("env-1", "/repo/assets/diagram.png")
            val htmlLocation = EnvironmentFileLocation("env-1", "/repo/report.html")
            val openedFiles = mutableListOf<Pair<EnvironmentFileLocation, String?>>()
            val openedUrls = mutableListOf<String>()
            var closed = 0
            var canOpenFile by mutableStateOf(false)
            var enabled by mutableStateOf(true)

            val viewer = EnlargedImage(
                bitmap = ImageBitmap(800, 600),
                title = "diagram.png",
                actions = listOf(
                    EnlargedImageAction.OpenFile("Open file preview", fileLocation, "/repo"),
                    EnlargedImageAction.OpenFile("Open link", htmlLocation, "/repo"),
                    EnlargedImageAction.OpenExternalUrl("Open external image", "https://example.test/diagram.png"),
                    EnlargedImageAction.OpenExternalUrl("Bad link", "javascript:alert(1)"),
                ),
                triggerFocus = FocusRequester(),
                origin = EnlargedPreviewOrigin.Conversation(GraphicalRootOwnerKey(Any())),
            )

            val scene = ImageComposeScene(width = 640, height = 480, density = Density(1f)) {
                MaterialTheme {
                    DirectionalFocusBoundary {
                        CompositionLocalProvider(
                            LocalUriHandler provides object : UriHandler {
                                override fun openUri(uri: String) {
                                    openedUrls += uri
                                }
                            },
                        ) {
                            ImageViewer(
                                viewer = viewer,
                                enabled = enabled,
                                onClose = { closed++ },
                                canOpenFile = canOpenFile,
                                onOpenFile = { loc, root -> openedFiles += loc to root },
                            )
                        }
                    }
                }
            }
            try {
                scene.pumpViewerFrames(10)
                val merged = scene.viewerMergedNodes()
                val texts = merged.viewerTexts()
                assertTrue("Close" in texts)
                assertTrue("Fit" in texts)
                assertTrue("100%" in texts)
                assertTrue("Zoom out" in texts)
                assertTrue("Zoom in" in texts)
                assertFalse("Source" in texts)
                assertFalse("Copy source" in texts)
                assertTrue(texts.none { '\u00B7' in it })
                assertTrue(
                    scene.viewerUnmergedNodes().any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("diagram.png") == true
                    },
                )

                // Close receives initial focus once
                val closeBtn = merged.findButton("Close")
                assertEquals(true, closeBtn.config.getOrNull(SemanticsProperties.Focused))
                assertFalse(viewer.needsFocus)

                // Toolbar zoom buttons work on viewport
                val fitScale = assertNotNull(viewer.viewport.currentTransform()).scale
                merged.findButton("100%").config[SemanticsActions.OnClick].action?.invoke()
                scene.pumpViewerFrames(4, 200_000_000L)
                assertEquals(1.0, assertNotNull(viewer.viewport.currentTransform()).scale, 1e-9)

                merged.findButton("Zoom in").config[SemanticsActions.OnClick].action?.invoke()
                scene.pumpViewerFrames(4, 300_000_000L)
                assertEquals(1.25, assertNotNull(viewer.viewport.currentTransform()).scale, 1e-9)

                merged.findButton("Zoom out").config[SemanticsActions.OnClick].action?.invoke()
                scene.pumpViewerFrames(4, 400_000_000L)
                assertEquals(1.0, assertNotNull(viewer.viewport.currentTransform()).scale, 1e-9)

                merged.findButton("Fit").config[SemanticsActions.OnClick].action?.invoke()
                scene.pumpViewerFrames(4, 500_000_000L)
                assertEquals(fitScale, assertNotNull(viewer.viewport.currentTransform()).scale, 1e-9)

                // OpenFile disabled while canOpenFile == false (edit busy / pending replacement)
                val openPreviewBtn = scene.viewerMergedNodes().findButton("Open file preview")
                assertNotNull(openPreviewBtn.config.getOrNull(SemanticsProperties.Disabled))
                openPreviewBtn.config[SemanticsActions.OnClick].action?.invoke()
                assertTrue(openedFiles.isEmpty())
                assertEquals(0, closed)

                // Enabling canOpenFile allows OpenFile with exact htmlBundleRoot
                canOpenFile = true
                scene.pumpViewerFrames(6, 600_000_000L)
                scene.viewerMergedNodes().findButton("Open link").config[SemanticsActions.OnClick].action?.invoke()
                assertEquals<List<Pair<EnvironmentFileLocation, String?>>>(listOf(htmlLocation to "/repo"), openedFiles)

                // Safe OpenExternalUrl invokes UriHandler and keeps viewer open; unsafe URL is disabled & ignored
                scene.viewerMergedNodes().findButton("Open external image").config[SemanticsActions.OnClick].action?.invoke()
                assertEquals(listOf("https://example.test/diagram.png"), openedUrls)
                assertEquals(0, closed)

                val badLinkBtn = scene.viewerMergedNodes().findButton("Bad link")
                assertNotNull(badLinkBtn.config.getOrNull(SemanticsProperties.Disabled))
                badLinkBtn.config[SemanticsActions.OnClick].action?.invoke()
                assertEquals(listOf("https://example.test/diagram.png"), openedUrls)

                // Close callback fires when enabled
                scene.viewerMergedNodes().findButton("Close").config[SemanticsActions.OnClick].action?.invoke()
                assertEquals(1, closed)

                // When disabled, Close does not fire
                enabled = false
                scene.pumpViewerFrames(4, 700_000_000L)
                scene.viewerMergedNodes().findButton("Close").config[SemanticsActions.OnClick].action?.invoke()
                assertEquals(1, closed)
            } finally {
                scene.close()
            }
        }
    }

    test("canvas handles wheel zoom, primary mouse drag, secondary button rejection, multi-touch pinch, and density 2x scaling") {
        withContext(Dispatchers.Default) {
            awaitImageViewerWasmReady()
            val viewer = EnlargedImage(
                bitmap = ImageBitmap(800, 600),
                title = "canvas-test",
                actions = emptyList(),
                triggerFocus = FocusRequester(),
                origin = EnlargedPreviewOrigin.Conversation(GraphicalRootOwnerKey(Any())),
            )
            var enabled by mutableStateOf(true)
            val scene = ImageComposeScene(width = 800, height = 880, density = Density(2f)) {
                MaterialTheme {
                    ImageViewer(viewer = viewer, enabled = enabled, onClose = {})
                }
            }
            try {
                scene.pumpViewerFrames(8)
                val canvasNode = scene.viewerUnmergedNodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("canvas-test") == true
                }
                val bounds = canvasNode.boundsInRoot
                assertTrue(bounds.width > 0f && bounds.height > 0f)
                // At density=2f, CSS viewport width is 800 / 2 = 400.0
                val cssSize = assertNotNull(viewer.viewport.lastValidViewportCssSize)
                assertEquals(400.0, cssSize.width, 1.0)

                val centerPos = Offset(bounds.left + bounds.width / 2f, bounds.top + bounds.height / 2f)
                // Wheel zoom in with nativeEvent == null (scrollDelta.y treated as CSS px, u=1)
                val beforeWheel = assertNotNull(viewer.viewport.currentTransform())
                scene.sendPointerEvent(
                    eventType = PointerEventType.Scroll,
                    position = centerPos,
                    scrollDelta = Offset(0f, -100f),
                    type = PointerType.Mouse,
                )
                scene.pumpViewerFrames(4, 200_000_000L)
                val afterWheel = assertNotNull(viewer.viewport.currentTransform())
                assertTrue(afterWheel.scale > beforeWheel.scale, "Wheel zoom in must increase scale")

                // Horizontal wheel (deltaY == 0) does not alter scale
                val beforeZeroWheel = assertNotNull(viewer.viewport.currentTransform())
                scene.sendPointerEvent(
                    eventType = PointerEventType.Scroll,
                    position = centerPos,
                    scrollDelta = Offset(50f, 0f),
                    type = PointerType.Mouse,
                )
                scene.pumpViewerFrames(2, 260_000_000L)
                assertEquals(beforeZeroWheel, viewer.viewport.currentTransform())

                // Secondary mouse button drag must be ignored
                val beforeRightDrag = assertNotNull(viewer.viewport.currentTransform())
                scene.sendPointerEvent(
                    eventType = PointerEventType.Press,
                    position = centerPos,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isSecondaryPressed = true),
                )
                scene.sendPointerEvent(
                    eventType = PointerEventType.Move,
                    position = centerPos + Offset(60f, 40f),
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isSecondaryPressed = true),
                )
                scene.sendPointerEvent(
                    eventType = PointerEventType.Release,
                    position = centerPos + Offset(60f, 40f),
                    type = PointerType.Mouse,
                    buttons = PointerButtons(),
                )
                assertEquals(beforeRightDrag, viewer.viewport.currentTransform())

                // Primary mouse drag pans by delta / density (60px / 2 = 30 CSS px, 40px / 2 = 20 CSS px)
                val beforePrimaryDrag = assertNotNull(viewer.viewport.currentTransform())
                scene.sendPointerEvent(
                    eventType = PointerEventType.Press,
                    position = centerPos,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isPrimaryPressed = true),
                )
                scene.sendPointerEvent(
                    eventType = PointerEventType.Move,
                    position = centerPos + Offset(60f, 40f),
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isPrimaryPressed = true),
                )
                scene.sendPointerEvent(
                    eventType = PointerEventType.Release,
                    position = centerPos + Offset(60f, 40f),
                    type = PointerType.Mouse,
                    buttons = PointerButtons(),
                )
                scene.pumpViewerFrames(4, 340_000_000L)
                val afterPrimaryDrag = assertNotNull(viewer.viewport.currentTransform())
                assertTrue(abs((afterPrimaryDrag.tx - beforePrimaryDrag.tx) - 30.0) < 1e-6)
                assertTrue(abs((afterPrimaryDrag.ty - beforePrimaryDrag.ty) - 20.0) < 1e-6)

                // Multi-touch 2-finger pinch doubles scale
                val beforePinch = assertNotNull(viewer.viewport.currentTransform())
                val p1Start = centerPos + Offset(-50f, 0f)
                val p2Start = centerPos + Offset(50f, 0f)
                scene.sendPointerEvent(
                    eventType = PointerEventType.Press,
                    pointers = listOf(
                        ComposeScenePointer(PointerId(10L), p1Start, pressed = true, type = PointerType.Touch),
                        ComposeScenePointer(PointerId(11L), p2Start, pressed = true, type = PointerType.Touch),
                    ),
                )
                scene.sendPointerEvent(
                    eventType = PointerEventType.Move,
                    pointers = listOf(
                        ComposeScenePointer(PointerId(10L), centerPos + Offset(-100f, 0f), pressed = true, type = PointerType.Touch),
                        ComposeScenePointer(PointerId(11L), centerPos + Offset(100f, 0f), pressed = true, type = PointerType.Touch),
                    ),
                )
                val afterPinch = assertNotNull(viewer.viewport.currentTransform())
                assertEquals(beforePinch.scale * 2.0, afterPinch.scale, 1e-6)

                // Disabling clears active pointers immediately
                assertEquals(2, viewer.viewport.activePointerCount)
                enabled = false
                scene.pumpViewerFrames(4, 460_000_000L)
                assertEquals(0, viewer.viewport.activePointerCount)
            } finally {
                scene.close()
            }
        }
    }
}
