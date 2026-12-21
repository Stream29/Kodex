package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.ImageBitmap
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentEditSession
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLoadState
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilePayload
import io.github.stream29.kodex.app.application.contract.EnvironmentHtmlBundleState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import io.github.stream29.kodex.app.application.contract.HtmlPreviewBundle
import io.github.stream29.kodex.cli.settings.ToolWindowId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private fun testMermaidMedia(
    origin: EnlargedPreviewOrigin,
    triggerFocus: FocusRequester = FocusRequester(),
): EnlargedMermaid = EnlargedMermaid("graph TD\nA-->B", triggerFocus, origin)

private suspend fun awaitControllerWasmReady() {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
}

private fun markdownLoadedState(path: String = "/repo/readme.md") =
    EnvironmentFileLoadState.Loaded(
        EnvironmentFilePayload(
            canonicalPath = path,
            mimeType = "text/markdown",
            kind = EnvironmentFileKind.Markdown,
            sizeBytes = 10L,
            textContent = "# hi",
        ),
    )

private fun imageLoadedState(path: String = "/repo/pic.png") =
    EnvironmentFileLoadState.Loaded(
        EnvironmentFilePayload(
            canonicalPath = path,
            mimeType = "image/png",
            kind = EnvironmentFileKind.Image,
            sizeBytes = 16L,
            binaryContent = byteArrayOf(1, 2, 3),
        ),
    )

private fun htmlLoadedFile(
    location: EnvironmentFileLocation = EnvironmentFileLocation("env-1", "/repo/index.html"),
    expandedInApp: Boolean = false,
): EnvironmentPreviewState.File =
    EnvironmentPreviewState.File(
        location = location,
        documentMode = DocumentPreviewMode.Render,
        loadState = EnvironmentFileLoadState.Loaded(
            EnvironmentFilePayload(
                canonicalPath = location.path,
                mimeType = "text/html",
                kind = EnvironmentFileKind.Html,
                sizeBytes = 20L,
                textContent = "<html></html>",
            ),
        ),
        htmlBundleState = EnvironmentHtmlBundleState.Loaded(
            HtmlPreviewBundle(srcdoc = "<html></html>", warnings = emptyList()),
        ),
        expandedInApp = expandedInApp,
    )

val enlargedPreviewControllerTest by testSuite {
    test("overlayInteractive and canOpen validate live host state, stale loadState/activation, and mutual exclusion") {
        val tab1 = GraphicalRootOwnerKey(Any())
        val tab2 = GraphicalRootOwnerKey(Any())
        val vm1 = GraphicalRootOwnerKey(Any())
        val vm2 = GraphicalRootOwnerKey(Any())
        val mdLoc = EnvironmentFileLocation("env-1", "/repo/doc.md")
        val imgLoc = EnvironmentFileLocation("env-1", "/repo/pic.png")
        val mdLoad = markdownLoadedState(mdLoc.path)
        val mdLoadCopy = markdownLoadedState(mdLoc.path) // structurally equal, distinct instance!
        val imgLoad = imageLoadedState(imgLoc.path)

        val base = EnlargedPreviewHostSnapshot(
            popupClosed = true,
            menuClosed = true,
            pendingPreviewReplacement = false,
            sceneIsTop = true,
            selectedTabOwner = tab1,
            previewVmOwner = vm1,
            activeRightTool = ToolWindowId.Preview,
            rightShown = true,
            previewFile = EnvironmentPreviewState.File(mdLoc, documentMode = DocumentPreviewMode.Render, loadState = mdLoad),
            previewActivation = 3L,
        )

        val controller = EnlargedPreviewController()
        val convOrigin = EnlargedPreviewOrigin.Conversation(tab1)
        val previewMdOrigin = EnlargedPreviewOrigin.Preview(vm1, mdLoc, 3L, PreviewMediaKind.MarkdownRender)
        val previewImgOrigin = EnlargedPreviewOrigin.Preview(vm1, imgLoc, 5L, PreviewMediaKind.DirectImage)

        // overlayInteractive truth table
        assertTrue(base.overlayInteractive)
        assertFalse(base.copy(popupClosed = false).overlayInteractive)
        assertFalse(base.copy(menuClosed = false).overlayInteractive)
        assertFalse(base.copy(pendingPreviewReplacement = true).overlayInteractive)
        assertFalse(base.copy(sceneIsTop = false).overlayInteractive)

        // Conversation canOpen
        assertTrue(controller.canOpen(convOrigin, base))
        assertFalse(controller.canOpen(EnlargedPreviewOrigin.Conversation(tab2), base))
        assertFalse(controller.canOpen(convOrigin, base.copy(selectedTabOwner = null)))
        assertFalse(controller.canOpen(convOrigin, base.copy(popupClosed = false)))
        assertFalse(controller.canOpen(convOrigin, base.copy(menuClosed = false)))
        assertFalse(controller.canOpen(convOrigin, base.copy(pendingPreviewReplacement = true)))
        assertFalse(controller.canOpen(convOrigin, base.copy(sceneIsTop = false)))

        // Preview MarkdownRender canOpen checks identity of loadState, activation, vmOwner, rightShown, Render, Markdown, editSession
        assertTrue(controller.canOpen(previewMdOrigin, base, expectedLoadState = mdLoad))
        assertFalse(controller.canOpen(previewMdOrigin, base, expectedLoadState = mdLoadCopy), "loadState must match by identity")
        assertFalse(controller.canOpen(previewMdOrigin, base.copy(previewActivation = 4L), expectedLoadState = mdLoad))
        assertFalse(controller.canOpen(previewMdOrigin, base.copy(previewVmOwner = vm2), expectedLoadState = mdLoad))
        assertFalse(controller.canOpen(previewMdOrigin, base.copy(rightShown = false), expectedLoadState = mdLoad))
        assertFalse(controller.canOpen(previewMdOrigin, base.copy(activeRightTool = ToolWindowId.HistoryIndex), expectedLoadState = mdLoad))
        val mdFile = base.previewFile!!
        assertFalse(
            controller.canOpen(
                previewMdOrigin,
                base.copy(previewFile = mdFile.copy(documentMode = DocumentPreviewMode.Raw)),
                expectedLoadState = mdLoad,
            ),
        )
        assertFalse(
            controller.canOpen(
                previewMdOrigin,
                base.copy(previewFile = mdFile.copy(editSession = EnvironmentEditSession("draft", 1L, true))),
                expectedLoadState = mdLoad,
            ),
        )

        // Preview DirectImage canOpen requires Image kind and rejects Markdown kind
        val imgSnapshot = base.copy(
            previewFile = EnvironmentPreviewState.File(imgLoc, documentMode = DocumentPreviewMode.Raw, loadState = imgLoad),
            previewActivation = 5L,
        )
        assertTrue(controller.canOpen(previewImgOrigin, imgSnapshot, expectedLoadState = imgLoad))
        assertFalse(controller.canOpen(previewImgOrigin, base, expectedLoadState = mdLoad))

        // Opening once blocks duplicate open while slot is occupied
        val media = testMermaidMedia(convOrigin)
        assertTrue(controller.open(convOrigin, base) { media })
        assertSame(media, controller.media)
        assertFalse(controller.open(convOrigin, base) { testMermaidMedia(convOrigin) })
        assertFalse(controller.open(previewMdOrigin, base, expectedLoadState = mdLoad) { testMermaidMedia(previewMdOrigin) })
    }

    test("Conversation origin clears on tab switch and never resurrects; Preview origin survives tab switch and narrow reflow") {
        val tab1 = GraphicalRootOwnerKey(Any())
        val tab2 = GraphicalRootOwnerKey(Any())
        val vm1 = GraphicalRootOwnerKey(Any())
        val vm2 = GraphicalRootOwnerKey(Any())
        val imgLoc = EnvironmentFileLocation("env-1", "/repo/pic.png")
        val imgLoad = imageLoadedState(imgLoc.path)

        val base = EnlargedPreviewHostSnapshot(
            popupClosed = true,
            menuClosed = true,
            pendingPreviewReplacement = false,
            sceneIsTop = true,
            selectedTabOwner = tab1,
            previewVmOwner = vm1,
            activeRightTool = ToolWindowId.Preview,
            rightShown = true,
            previewFile = EnvironmentPreviewState.File(imgLoc, loadState = imgLoad),
            previewActivation = 1L,
        )

        // 1. Conversation media clears on tab switch and does NOT resurrect when switching back
        val convCtrl = EnlargedPreviewController()
        val convMedia = testMermaidMedia(EnlargedPreviewOrigin.Conversation(tab1))
        assertTrue(convCtrl.open(convMedia.origin, base) { convMedia })
        assertNull(convCtrl.activePreview(base.copy(selectedTabOwner = tab2)))
        assertNull(convCtrl.reconcile(base.copy(selectedTabOwner = tab2)))
        assertNull(convCtrl.media)
        assertNull(convCtrl.activePreview(base), "Must NOT resurrect when switching back to tab1")

        // 2. Preview DirectImage survives tab switch, narrow drawer reflow (rightShown=false), Loading, Failed, and activation drift
        val previewOrigin = EnlargedPreviewOrigin.Preview(vm1, imgLoc, 1L, PreviewMediaKind.DirectImage)
        val previewCtrl = EnlargedPreviewController()
        val previewMedia = testMermaidMedia(previewOrigin)
        assertTrue(previewCtrl.open(previewOrigin, base, expectedLoadState = imgLoad) { previewMedia })

        val otherTab = base.copy(selectedTabOwner = tab2)
        assertSame(previewMedia, previewCtrl.reconcile(otherTab))

        val narrowReflow = otherTab.copy(rightShown = false)
        assertSame(previewMedia, previewCtrl.reconcile(narrowReflow))

        val refreshing = otherTab.copy(previewFile = otherTab.previewFile!!.copy(loadState = EnvironmentFileLoadState.Loading))
        assertSame(previewMedia, previewCtrl.reconcile(refreshing))

        val failedRefresh = otherTab.copy(previewFile = otherTab.previewFile.copy(loadState = EnvironmentFileLoadState.Failed("Offline")))
        assertSame(previewMedia, previewCtrl.reconcile(failedRefresh))

        val reactivated = otherTab.copy(previewActivation = 2L)
        assertTrue(previewCtrl.canRemainOpen(previewOrigin, reactivated))
        assertFalse(previewCtrl.canRestoreExactTrigger(previewOrigin, reactivated))
        assertSame(previewMedia, previewCtrl.reconcile(reactivated))

        // 3. Preview invalidations clear Preview media (file change, Review/Empty, edit mode, tool switch, kind change, VM swap)
        val invalidations = listOf(
            otherTab.copy(previewFile = otherTab.previewFile.copy(location = EnvironmentFileLocation("env-1", "/repo/other.png"))),
            otherTab.copy(previewFile = null),
            otherTab.copy(previewFile = otherTab.previewFile.copy(editSession = EnvironmentEditSession("x", 1L, false))),
            otherTab.copy(activeRightTool = ToolWindowId.SessionConfig),
            otherTab.copy(activeRightTool = null),
            otherTab.copy(previewFile = otherTab.previewFile.copy(loadState = markdownLoadedState(imgLoc.path))),
            otherTab.copy(previewVmOwner = vm2),
        )
        for (invalidSnapshot in invalidations) {
            val c = EnlargedPreviewController()
            val m = testMermaidMedia(previewOrigin)
            assertTrue(c.open(previewOrigin, base, expectedLoadState = imgLoad) { m })
            assertNull(c.reconcile(invalidSnapshot))
            assertNull(c.media)
        }

        // 4. Preview MarkdownRender clears when switching to Raw mode
        val mdLoc = EnvironmentFileLocation("env-1", "/repo/guide.md")
        val mdLoad = markdownLoadedState(mdLoc.path)
        val mdOrigin = EnlargedPreviewOrigin.Preview(vm1, mdLoc, 1L, PreviewMediaKind.MarkdownRender)
        val mdSnap = base.copy(previewFile = EnvironmentPreviewState.File(mdLoc, documentMode = DocumentPreviewMode.Render, loadState = mdLoad))
        val mdCtrl = EnlargedPreviewController()
        val mdMedia = testMermaidMedia(mdOrigin)
        assertTrue(mdCtrl.open(mdOrigin, mdSnap, expectedLoadState = mdLoad) { mdMedia })
        assertNull(mdCtrl.reconcile(mdSnap.copy(previewFile = mdSnap.previewFile!!.copy(documentMode = DocumentPreviewMode.Raw))))
        assertNull(mdCtrl.media)
    }

    test("HTML preemption projects EnlargedHtml, dismisses M permanently, and does not resurrect M after HTML closes") {
        withContext(Dispatchers.Default) {
            awaitControllerWasmReady()
            val tab1 = GraphicalRootOwnerKey(Any())
            val vm1 = GraphicalRootOwnerKey(Any())
            val base = EnlargedPreviewHostSnapshot(
                popupClosed = true,
                menuClosed = true,
                pendingPreviewReplacement = false,
                sceneIsTop = true,
                selectedTabOwner = tab1,
                previewVmOwner = vm1,
                activeRightTool = ToolWindowId.Preview,
                rightShown = true,
                previewFile = htmlLoadedFile(expandedInApp = false),
                previewActivation = 1L,
            )

            val controller = EnlargedPreviewController()
            val convOrigin = EnlargedPreviewOrigin.Conversation(tab1)
            val media = EnlargedImage(ImageBitmap(8, 8), "pic.png", emptyList(), FocusRequester(), convOrigin)
            media.viewport.onViewportChanged(400.0, 400.0)
            media.viewport.pointerDown(1L, 50.0, 50.0)
            assertEquals(1, media.viewport.activePointerCount)
            assertTrue(controller.open(convOrigin, base) { media })

            // External state expands HTML -> projects EnlargedHtml immediately & reconcile dismisses and clears M
            val htmlExpanded = base.copy(previewFile = htmlLoadedFile(expandedInApp = true))
            assertSame(EnlargedHtml, controller.activePreview(htmlExpanded))
            assertSame(EnlargedHtml, controller.reconcile(htmlExpanded))
            assertEquals(0, media.viewport.activePointerCount, "dismiss() must clear active pointers")
            assertNull(controller.media)

            // Closing HTML does NOT resurrect old M
            assertNull(controller.activePreview(base))
            assertNull(controller.media)

            // While HTML is expanded, opening media is rejected
            assertFalse(controller.open(convOrigin, htmlExpanded) { testMermaidMedia(convOrigin) })
        }
    }

    test("close, focus restoration generation validation, activation drift fallback, OpenFile suppression, and dispose") {
        withContext(Dispatchers.Default) {
            awaitControllerWasmReady()
            val tab1 = GraphicalRootOwnerKey(Any())
            val vm1 = GraphicalRootOwnerKey(Any())
            val imgLoc = EnvironmentFileLocation("env-1", "/repo/pic.png")
            val imgLoad = imageLoadedState(imgLoc.path)
            val hostA = Any()
            val hostB = Any()

            val base = EnlargedPreviewHostSnapshot(
                popupClosed = true,
                menuClosed = true,
                pendingPreviewReplacement = false,
                sceneIsTop = true,
                selectedTabOwner = tab1,
                previewVmOwner = vm1,
                activeRightTool = ToolWindowId.Preview,
                rightShown = true,
                previewFile = EnvironmentPreviewState.File(imgLoc, loadState = imgLoad),
                previewActivation = 1L,
            )

            // 1. Normal close calls dismiss() before capturing host and restores exact trigger when generation & host match
            run {
                val controller = EnlargedPreviewController()
                val origin = EnlargedPreviewOrigin.Preview(vm1, imgLoc, 1L, PreviewMediaKind.DirectImage)
                val media = EnlargedImage(ImageBitmap(8, 8), "pic.png", emptyList(), FocusRequester(), origin)
                media.viewport.onViewportChanged(400.0, 400.0)
                media.viewport.pointerDown(1L, 100.0, 100.0)
                assertTrue(controller.open(origin, base, expectedLoadState = imgLoad) { media })

                // Mismatched instance or non-interactive overlay rejects close
                assertFalse(controller.close(testMermaidMedia(origin), base, restoreFocus = true))
                assertFalse(controller.close(media, base.copy(pendingPreviewReplacement = true), restoreFocus = true))
                assertSame(media, controller.media)

                var dismissSeenBeforeHostCapture = false
                assertTrue(
                    controller.close(
                        expected = media,
                        snapshot = base,
                        restoreFocus = true,
                        requireBrowserFocusHost = true,
                        captureFocusHost = {
                            dismissSeenBeforeHostCapture = media.viewport.activePointerCount == 0
                            hostA
                        },
                        captureSceneGeneration = { 10L },
                    ),
                )
                assertTrue(dismissSeenBeforeHostCapture, "dismiss() must run before capturing focus host")
                val req = assertNotNull(controller.pendingRestore)
                assertEquals(
                    EnlargedPreviewRestoreOutcome.ExactTrigger,
                    controller.consumeRestorePlan(
                        request = req,
                        snapshot = base,
                        currentSceneGeneration = 10L,
                        sceneHasFocus = false,
                        currentFocusHost = { hostA },
                        browserHostAllowsRecovery = true,
                    ),
                )
                // One-shot: consuming again returns Skipped
                assertEquals(
                    EnlargedPreviewRestoreOutcome.Skipped,
                    controller.consumeRestorePlan(req, base, 10L, false, { hostA }, true),
                )
            }

            // 2. Activation drift while open -> closes cleanly and falls back to Preview rail (never trusts old trigger)
            run {
                val controller = EnlargedPreviewController()
                val origin = EnlargedPreviewOrigin.Preview(vm1, imgLoc, 1L, PreviewMediaKind.DirectImage)
                val media = testMermaidMedia(origin)
                assertTrue(controller.open(origin, base, expectedLoadState = imgLoad) { media })
                val drifted = base.copy(previewActivation = 2L)
                assertTrue(controller.close(media, drifted, restoreFocus = true, captureSceneGeneration = { 7L }))
                val req = assertNotNull(controller.pendingRestore)
                assertEquals(
                    EnlargedPreviewRestoreOutcome.FallbackPreviewRail,
                    controller.consumeRestorePlan(req, drifted, 7L, false),
                )
            }

            // 3. Scene generation change, new focus, wrong DOM host, disallowed browser recovery, or overlay skips restoration
            val skipCases = listOf<Triple<Long?, Boolean, Pair<Any?, Boolean>>>(
                Triple(11L, false, hostA to true), // generation advanced
                Triple(10L, true, hostA to true),  // scene already has focus
                Triple(10L, false, hostB to true), // DOM host changed
                Triple(10L, false, hostA to false), // browser recovery disallowed (blur/hidden)
            )
            for ((gen, hasFocus, hostPair) in skipCases) {
                val controller = EnlargedPreviewController()
                val origin = EnlargedPreviewOrigin.Conversation(tab1)
                val media = testMermaidMedia(origin)
                assertTrue(controller.open(origin, base) { media })
                assertTrue(
                    controller.close(
                        expected = media,
                        snapshot = base,
                        restoreFocus = true,
                        requireBrowserFocusHost = true,
                        captureFocusHost = { hostA },
                        captureSceneGeneration = { 10L },
                    ),
                )
                val req = assertNotNull(controller.pendingRestore)
                assertEquals(
                    EnlargedPreviewRestoreOutcome.Skipped,
                    controller.consumeRestorePlan(
                        request = req,
                        snapshot = base,
                        currentSceneGeneration = gen,
                        sceneHasFocus = hasFocus,
                        currentFocusHost = { hostPair.first },
                        browserHostAllowsRecovery = hostPair.second,
                    ),
                )
            }

            // 4. OpenFile close (restoreFocus = false) suppresses focus restoration
            run {
                val controller = EnlargedPreviewController()
                val origin = EnlargedPreviewOrigin.Conversation(tab1)
                val media = testMermaidMedia(origin)
                assertTrue(controller.open(origin, base) { media })
                assertTrue(controller.close(media, base, restoreFocus = false))
                assertNull(controller.media)
                assertNull(controller.pendingRestore)
            }

            // 5. Re-opening or dispose invalidates any pending restore request and calls dismiss()
            run {
                val controller = EnlargedPreviewController()
                val origin = EnlargedPreviewOrigin.Conversation(tab1)
                val first = testMermaidMedia(origin)
                assertTrue(controller.open(origin, base) { first })
                assertTrue(controller.close(first, base, restoreFocus = true, captureSceneGeneration = { 1L }))
                val oldReq = assertNotNull(controller.pendingRestore)

                val second = EnlargedImage(ImageBitmap(8, 8), "second.png", emptyList(), FocusRequester(), origin)
                second.viewport.onViewportChanged(400.0, 400.0)
                second.viewport.pointerDown(1L, 100.0, 100.0)
                assertTrue(controller.open(origin, base) { second })
                assertNull(controller.pendingRestore)
                assertEquals(EnlargedPreviewRestoreOutcome.Skipped, controller.consumeRestorePlan(oldReq, base, 1L, false))

                controller.dispose()
                assertEquals(0, second.viewport.activePointerCount)
                assertNull(controller.media)
                assertNull(controller.pendingRestore)
            }
        }
    }
}
