@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentDirectoryState
import io.github.stream29.kodex.app.application.contract.EnvironmentFileConflictReason
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLoadState
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilePayload
import io.github.stream29.kodex.app.application.contract.EnvironmentFileRead
import io.github.stream29.kodex.app.application.contract.EnvironmentFileReader
import io.github.stream29.kodex.app.application.contract.EnvironmentFileUnavailableException
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewViewModel
import io.github.stream29.kodex.app.application.contract.EnvironmentReviewPatch
import io.github.stream29.kodex.app.application.contract.FileIdentity
import io.github.stream29.kodex.app.application.contract.FileReadCondition
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val ValidPngBytes: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg==",
)

private val Version0 = "0".repeat(64)
private val Version1 = "1".repeat(64)

private fun imagePayload(path: String, bytes: ByteArray = ValidPngBytes): EnvironmentFilePayload =
    EnvironmentFilePayload(
        canonicalPath = path,
        mimeType = "image/png",
        kind = EnvironmentFileKind.Image,
        sizeBytes = bytes.size.toLong(),
        binaryContent = bytes,
        imageWidth = 2,
        imageHeight = 1,
    )

private suspend fun awaitWasmReady() {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
}

private suspend fun ImageComposeScene.pumpFrames(count: Int = 8, startNanos: Long = 0L) {
    for (i in 0 until count) {
        render(startNanos + i * 16_000_000L).close()
        yield()
    }
}

private fun ImageComposeScene.mergedNodes(): List<SemanticsNode> =
    semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }

private fun ImageComposeScene.unmergedNodes(): List<SemanticsNode> =
    semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }

private fun List<SemanticsNode>.allTexts(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
}

private fun List<SemanticsNode>.allDescriptions(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
}

private fun List<SemanticsNode>.clickByLabel(label: String) {
    val node = first { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }
    assertTrue(node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true, "Click failed for label '$label'")
}

private fun List<SemanticsNode>.clickButtonWithText(text: String) {
    val node = first { candidate ->
        candidate.config.getOrNull(SemanticsActions.OnClick) != null &&
            candidate.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    }
    assertTrue(node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true, "Click failed for button '$text'")
}

val assistantMarkdownImageTest by testSuite {
    test("decode or classification failure never commits a dangling version and stops polling immediately") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val states = mutableListOf<MarkdownImageLoadState>()
            val conditions = mutableListOf<FileReadCondition>()
            val sleeps = mutableListOf<Long>()
            var call = 0
            val bmp0 = ImageBitmap(4, 2)

            runMarkdownImageObserver(
                isEnvironmentFile = true,
                refreshVisibleImages = true,
                initialPrevious = null,
                forceFreshInitial = false,
                timing = MarkdownImageTiming(),
                readEnvironment = { condition ->
                    conditions += condition
                    when (call++) {
                        0 -> EnvironmentFileRead.Content(imagePayload("/tmp/a.png"), Version0)
                        // Second read returns TooLarge with a new version: must NOT commit Version1 or keep polling.
                        else -> EnvironmentFileRead.Content(
                            EnvironmentFilePayload("/tmp/a.png", "image/png", EnvironmentFileKind.TooLarge, 9_000_000L, reason = "Image too large."),
                            Version1,
                        )
                    }
                },
                loadNonEnvironment = { error("Unused") },
                decodeEnvironmentPayload = { payload ->
                    if (payload.kind != EnvironmentFileKind.Image) decodeEnvironmentImagePayload(payload)
                    bmp0
                },
                onState = { states += it },
                sleep = { sleeps += it },
            )

            assertEquals(listOf(FileReadCondition.Observe, FileReadCondition.IfChanged(Version0)), conditions)
            assertEquals(listOf(3_000L), sleeps)
            val terminal = assertIs<MarkdownImageLoadState.Failed>(states.last())
            assertEquals(MarkdownImageRetryPolicy.None, terminal.retryPolicy)
            assertSame(bmp0, terminal.previous?.bitmap)
            assertEquals(Version0, terminal.previous?.version)
        }
    }

    test("NotFound on refresh drops previous bitmap immediately, while initial NotFound retries boundedly then stops") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val bmp0 = ImageBitmap(4, 2)

            // 1. Refresh NotFound discards previous immediately and stops.
            val refreshStates = mutableListOf<MarkdownImageLoadState>()
            val refreshSleeps = mutableListOf<Long>()
            var refreshCall = 0
            runMarkdownImageObserver(
                isEnvironmentFile = true,
                refreshVisibleImages = true,
                initialPrevious = null,
                forceFreshInitial = false,
                timing = MarkdownImageTiming(),
                readEnvironment = {
                    if (refreshCall++ == 0) EnvironmentFileRead.Content(imagePayload("/tmp/a.png"), Version0)
                    else throw EnvironmentFileUnavailableException(EnvironmentFileConflictReason.NotFound, "Deleted")
                },
                loadNonEnvironment = { error("Unused") },
                decodeEnvironmentPayload = { bmp0 },
                onState = { refreshStates += it },
                sleep = { refreshSleeps += it },
            )
            val deleted = assertIs<MarkdownImageLoadState.Failed>(refreshStates.last())
            assertNull(deleted.previous)
            assertEquals(MarkdownImageRetryPolicy.None, deleted.retryPolicy)
            assertEquals(listOf(3_000L), refreshSleeps)

            // 2. Initial NotFound retries at 3s, 6s then stops.
            val initialStates = mutableListOf<MarkdownImageLoadState>()
            val initialSleeps = mutableListOf<Long>()
            var initialCalls = 0
            runMarkdownImageObserver(
                isEnvironmentFile = true,
                refreshVisibleImages = true,
                initialPrevious = null,
                forceFreshInitial = false,
                timing = MarkdownImageTiming(),
                readEnvironment = {
                    initialCalls++
                    throw EnvironmentFileUnavailableException(EnvironmentFileConflictReason.NotFound, "Still writing")
                },
                loadNonEnvironment = { error("Unused") },
                decodeEnvironmentPayload = { bmp0 },
                onState = { initialStates += it },
                sleep = { initialSleeps += it },
            )
            assertEquals(3, initialCalls)
            assertEquals(listOf(3_000L, 6_000L), initialSleeps)
            val exhausted = assertIs<MarkdownImageLoadState.Failed>(initialStates.last())
            assertNull(exhausted.previous)
            assertEquals(MarkdownImageRetryPolicy.None, exhausted.retryPolicy)
        }
    }

    test("transient failures keep previous bitmap with bounded 3s/6s/12s backoff then stop") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val bmp0 = ImageBitmap(4, 2)
            val states = mutableListOf<MarkdownImageLoadState>()
            val sleeps = mutableListOf<Long>()
            var calls = 0
            val serviceUnavailable = BusinessCallException(
                BusinessCallFailure.Reported(BusinessError(BusinessErrorCode.UNAVAILABLE, "req-1")),
                "/api/environments/files/content",
            )

            runMarkdownImageObserver(
                isEnvironmentFile = true,
                refreshVisibleImages = true,
                initialPrevious = null,
                forceFreshInitial = false,
                timing = MarkdownImageTiming(),
                readEnvironment = {
                    when (calls++) {
                        0 -> EnvironmentFileRead.Content(imagePayload("/tmp/a.png"), Version0)
                        1 -> throw BusinessCallException(BusinessCallFailure.Transient, "/api/environments/files/content")
                        2 -> throw serviceUnavailable
                        3 -> throw MarkdownImageTimeoutException()
                        else -> throw BusinessCallException(BusinessCallFailure.Transient, "/api/environments/files/content")
                    }
                },
                loadNonEnvironment = { error("Unused") },
                decodeEnvironmentPayload = { bmp0 },
                onState = { states += it },
                sleep = { sleeps += it },
            )

            // 1 initial load + 1 poll failure + 3 backoff retries (3s, 6s, 12s) = 5 calls, then stop.
            assertEquals(5, calls)
            assertEquals(listOf(3_000L, 3_000L, 6_000L, 12_000L), sleeps)
            val terminal = assertIs<MarkdownImageLoadState.Failed>(states.last())
            assertSame(bmp0, terminal.previous?.bitmap)
            assertEquals(Version0, terminal.previous?.version)
            assertEquals(MarkdownImageRetryPolicy.None, terminal.retryPolicy)
        }
    }

    test("Ready with null version stops polling and invalid Unchanged fails deterministically") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val bmp0 = ImageBitmap(4, 2)
            val sleeps = mutableListOf<Long>()
            val states = mutableListOf<MarkdownImageLoadState>()

            // 1. version == null -> displays and does not poll again.
            var nullVersionCalls = 0
            runMarkdownImageObserver(
                isEnvironmentFile = true,
                refreshVisibleImages = true,
                initialPrevious = null,
                forceFreshInitial = false,
                timing = MarkdownImageTiming(),
                readEnvironment = {
                    nullVersionCalls++
                    EnvironmentFileRead.Content(imagePayload("/tmp/a.png"), version = null)
                },
                loadNonEnvironment = { error("Unused") },
                decodeEnvironmentPayload = { bmp0 },
                onState = { states += it },
                sleep = { sleeps += it },
            )
            assertEquals(1, nullVersionCalls)
            assertTrue(sleeps.isEmpty())
            val ready = assertIs<MarkdownImageLoadState.Ready>(states.last())
            assertNull(ready.version)

            // 2. Unchanged returned on Observe (no previous) -> contract failure, stops immediately.
            val invalidStates = mutableListOf<MarkdownImageLoadState>()
            var invalidCalls = 0
            runMarkdownImageObserver(
                isEnvironmentFile = true,
                refreshVisibleImages = true,
                initialPrevious = null,
                forceFreshInitial = false,
                timing = MarkdownImageTiming(),
                readEnvironment = {
                    invalidCalls++
                    EnvironmentFileRead.Unchanged
                },
                loadNonEnvironment = { error("Unused") },
                decodeEnvironmentPayload = { bmp0 },
                onState = { invalidStates += it },
                sleep = { sleeps += it },
            )
            assertEquals(1, invalidCalls)
            val failed = assertIs<MarkdownImageLoadState.Failed>(invalidStates.last())
            assertNull(failed.previous)
            assertEquals(MarkdownImageRetryPolicy.None, failed.retryPolicy)
        }
    }

    test("offscreen releases bitmap and validator for Ready, Loading, transient Failed, and bitmap-bearing Failed while keeping bitmap-less deterministic failure") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val ready = MarkdownImageLoadState.Ready(ImageBitmap(2, 1), Version0)
            assertEquals(MarkdownImageLoadState.Idle, ready.onOffscreen())
            assertEquals(MarkdownImageLoadState.Idle, MarkdownImageLoadState.Loading(ready).onOffscreen())
            assertEquals(MarkdownImageLoadState.Idle, MarkdownImageLoadState.Loading(null).onOffscreen())
            assertEquals(
                MarkdownImageLoadState.Idle,
                MarkdownImageLoadState.Failed(ready, "Transient", MarkdownImageRetryPolicy.TransientBackoff).onOffscreen(),
            )
            assertEquals(
                MarkdownImageLoadState.Idle,
                MarkdownImageLoadState.Failed(null, "Missing", MarkdownImageRetryPolicy.InitialNotFoundBackoff).onOffscreen(),
            )
            assertEquals(
                MarkdownImageLoadState.Idle,
                MarkdownImageLoadState.Failed(ready, "Too large", MarkdownImageRetryPolicy.None).onOffscreen(),
            )
            val deterministic = MarkdownImageLoadState.Failed(null, "Too large", MarkdownImageRetryPolicy.None)
            assertSame(deterministic, deterministic.onOffscreen())
            assertFalse(deterministic.canStartLoad())
        }
    }

    test("unrelated recorded.generation changes do not reset EnvironmentFile images, and Retry sends Observe without overriding primary preview click") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val location = EnvironmentFileLocation("env-linux", "/tmp/generated.png")
            val conditions = mutableListOf<FileReadCondition>()
            val opened = mutableListOf<EnvironmentFileLocation>()
            var failFirst = true
            val reader = object : EnvironmentFileReader {
                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead {
                    conditions += condition
                    if (failFirst) {
                        return EnvironmentFileRead.Content(
                            EnvironmentFilePayload(location.path, "image/png", EnvironmentFileKind.TooLarge, 9_000_000L, reason = "Too large"),
                            Version0,
                        )
                    }
                    return EnvironmentFileRead.Content(imagePayload(location.path), version = null)
                }
            }
            val env = MarkdownImageEnvironment(
                readerOwner = reader,
                resolve = { location },
                read = { loc, cond -> reader.read(loc, condition = cond) },
                open = { opened += it },
                refreshVisibleImages = true,
            )
            var recordedGen by mutableStateOf(1L)
            val image = MarkdownImage("img-1", "generated.png", MarkdownImage.Source.EnvironmentFile(location))

            val scene = ImageComposeScene(width = 720, height = 320, density = Density(1f)) {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalMarkdownImageEnvironment provides env,
                        LocalMarkdownRecordedImages provides MarkdownRecordedImages("history", recordedGen) { _, _, _ -> null },
                        LocalMarkdownImageTiming provides MarkdownImageTiming(pollIntervalMs = 5_000L),
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            AssistantMarkdownImage(image, inline = false)
                        }
                    }
                }
            }
            try {
                scene.pumpFrames(8)
                assertEquals<List<FileReadCondition>>(listOf(FileReadCondition.Observe), conditions)
                val merged = scene.mergedNodes()
                assertTrue(merged.allTexts().any { "Too large" in it })

                // Primary click still opens right-hand preview even while in Failed state.
                merged.clickByLabel("Open file preview")
                assertEquals(listOf(location), opened)

                // Changing recorded.generation must NOT reset or re-read the EnvironmentFile image.
                recordedGen = 2L
                scene.pumpFrames(6, startNanos = 200_000_000L)
                assertEquals<List<FileReadCondition>>(listOf(FileReadCondition.Observe), conditions)

                // Clicking independent Retry forces a fresh Observe read and displays the recovered image.
                failFirst = false
                scene.mergedNodes().clickButtonWithText("Retry")
                scene.pumpFrames(8, startNanos = 400_000_000L)
                assertEquals<List<FileReadCondition>>(listOf(FileReadCondition.Observe, FileReadCondition.Observe), conditions)
                assertTrue("generated.png" in scene.unmergedNodes().allDescriptions())

                // Changing recorded.generation while Ready also must NOT reset or re-read the EnvironmentFile image.
                recordedGen = 3L
                scene.pumpFrames(6, startNanos = 600_000_000L)
                assertEquals(2, conditions.size)
            } finally {
                scene.close()
            }
        }
    }

    test("EnvironmentPreviewPane Markdown render loads ../assets and cross-env images via Once and opens local/cross-env links") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val referenceEnvs = listOf(
                ReferenceEnvironment("env-linux", "linux-box", OsPlatform.Linux),
                ReferenceEnvironment("env-win", "win11", OsPlatform.Windows),
            )
            val reads = mutableListOf<Pair<EnvironmentFileLocation, FileReadCondition>>()
            val reader = object : EnvironmentFileReader {
                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead {
                    reads += location to condition
                    return EnvironmentFileRead.Content(imagePayload(location.path), version = Version0)
                }
            }
            val fakeVm = RecordingPreviewViewModel()
            val markdownBody = """
                ![diagram](../assets/diagram.png)

                ![remote](win11:C:/Users/me/pic.png)
            """.trimIndent()
            val previewState = EnvironmentPreviewState.File(
                location = EnvironmentFileLocation("env-linux", "/repo/docs/guide.md"),
                htmlBundleRoot = "/repo",
                documentMode = DocumentPreviewMode.Render,
                loadState = EnvironmentFileLoadState.Loaded(
                    EnvironmentFilePayload(
                        canonicalPath = "/repo/docs/guide.md",
                        mimeType = "text/markdown",
                        kind = EnvironmentFileKind.Markdown,
                        sizeBytes = markdownBody.encodeToByteArray().size.toLong(),
                        textContent = markdownBody,
                    ),
                ),
            )
            val scene = ImageComposeScene(width = 720, height = 640, density = Density(1f)) {
                MaterialTheme {
                    EnvironmentPreviewPane(
                        state = previewState,
                        viewModel = fakeVm,
                        fileReader = reader,
                        referenceEnvironments = referenceEnvs,
                        htmlPlacement = EnvironmentHtmlPlacement(),
                        environmentName = "linux-box",
                        onCollapse = {},
                        onToggleExpanded = {},
                        focusExpansionButton = false,
                        onExpansionButtonFocused = {},
                    )
                }
            }
            try {
                scene.pumpFrames(10)
                // Give a short pause to ensure Once does NOT start polling.
                delay(40)
                scene.pumpFrames(4, startNanos = 300_000_000L)

                assertEquals(2, reads.size)
                assertEquals(
                    setOf(
                        EnvironmentFileLocation("env-linux", "/repo/assets/diagram.png") to FileReadCondition.Once,
                        EnvironmentFileLocation("env-win", "C:\\Users\\me\\pic.png") to FileReadCondition.Once,
                    ),
                    reads.toSet(),
                )
                val descriptions = scene.unmergedNodes().allDescriptions()
                assertTrue("diagram" in descriptions, "$descriptions")
                assertTrue("remote" in descriptions, "$descriptions")

                // Clicking each rendered image opens it with same-env htmlBundleRoot or null for cross-env.
                val openButtons = scene.mergedNodes().filter {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label == "Open file preview"
                }
                assertEquals(2, openButtons.size)
                openButtons.forEach { it.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() }
                assertEquals(2, fakeVm.openedFiles.size)
                assertEquals(
                    setOf(
                        EnvironmentFileLocation("env-linux", "/repo/assets/diagram.png") to "/repo",
                        EnvironmentFileLocation("env-win", "C:\\Users\\me\\pic.png") to null,
                    ),
                    fakeVm.openedFiles.toSet(),
                )
            } finally {
                scene.close()
            }

            // Right-hand Markdown link opener resolves local ../, cross-env, and leaves external https:// to UriHandler.
            val linkVm = RecordingPreviewViewModel()
            val externalOpened = mutableListOf<String>()
            val opener = previewMarkdownLinkOpener(
                referenceEnvironments = referenceEnvs,
                defaultEnvironmentId = "env-linux",
                baseDirectory = environmentDirectoryName("/repo/docs/guide.md"),
                openLocation = previewMarkdownOpenLocation(linkVm, "env-linux", "/repo"),
            )
            val handler = AssistantMarkdownUriHandler(
                delegate = object : UriHandler {
                    override fun openUri(uri: String) {
                        externalOpened += uri
                    }
                },
                environmentReference = opener,
            )
            handler.openUri("../other.md#top")
            handler.openUri("win11:C:/Users/me/notes.md")
            handler.openUri("https://example.invalid/doc")
            assertEquals(
                listOf(
                    EnvironmentFileLocation("env-linux", "/repo/other.md") to "/repo",
                    EnvironmentFileLocation("env-win", "C:\\Users\\me\\notes.md") to null,
                ),
                linkVm.openedFiles,
            )
            assertEquals(listOf("https://example.invalid/doc"), externalOpened)
        }
    }

    test("EnvironmentFilesPane highlights file opened via ~/ or symlink when identity canonicalPath matches tree entry") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val entry = EnvironmentEntry(
                name = "README.md",
                path = "/home/me/repo/README.md",
                kind = EnvironmentEntryKind.File,
                sizeBytes = 12L,
                readable = true,
            )
            val filesState = EnvironmentFilesState(
                location = EnvironmentFilesLocation("env-linux", "linux-box", "/home/me/repo"),
                directories = mapOf(
                    "/home/me/repo" to EnvironmentDirectoryState.Loaded(
                        EnvironmentDirectoryPage("/home/me/repo", null, listOf(entry), truncated = false, totalCount = 1),
                    ),
                ),
            )
            val selectedViaTilde = EnvironmentPreviewState.File(
                location = EnvironmentFileLocation("env-linux", "~/repo/README.md"),
                loadState = EnvironmentFileLoadState.Loaded(
                    EnvironmentFilePayload("/home/me/repo/README.md", "text/markdown", EnvironmentFileKind.Markdown, 12L, textContent = "# hi"),
                ),
            )
            val scene = ImageComposeScene(width = 360, height = 320, density = Density(1f)) {
                MaterialTheme {
                    EnvironmentFilesPane(
                        state = filesState,
                        selectedFile = selectedViaTilde,
                        environmentStatus = EnvironmentStatus.Online,
                        onBrowse = {},
                        onCollapse = {},
                        onToggleDirectory = {},
                        onRefreshDirectory = {},
                        onOpenFile = { _, _ -> },
                        controlInset = 0.dp,
                    )
                }
            }
            try {
                scene.pumpFrames(6)
                val readmeNode = scene.mergedNodes().first { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "README.md" } == true
                }
                assertEquals(true, readmeNode.config.getOrNull(SemanticsProperties.Selected))
            } finally {
                scene.close()
            }
        }
    }

    test("action spec enforces auth-before-bitmap, four-source Enlarge with provider, deduplication, htmlBundleRoot, and no-provider fallback") {
        val envLoc = EnvironmentFileLocation("env-linux", "/repo/assets/thumb.png")
        val htmlLoc = EnvironmentFileLocation("env-linux", "/repo/report.html")
        val crossEnvLoc = EnvironmentFileLocation("env-win", "C:\\out\\report.html")
        val rootResolver: (EnvironmentFileLocation) -> String? = { loc ->
            "/repo".takeIf { loc.environmentId == "env-linux" }
        }

        // 1. HTTPS AwaitingConsent ALWAYS yields LoadExternalImage even if hasBitmap were hypothetically true; Open link kept even on same URL.
        val consentSpec = deriveMarkdownImageActionSpec(
            source = MarkdownImage.Source.Https("https://example.test/same.png"),
            navigationTarget = MarkdownImage.NavigationTarget.ExternalUrl("https://example.test/same.png"),
            allowed = false,
            hasBitmap = true,
            hasFailed = false,
            canLoadSource = true,
            hasSlot = true,
            hasEnlargeProvider = true,
            hasImageEnvironment = false,
        )
        assertEquals(MarkdownImagePrimaryKind.LoadExternalImage, consentSpec.primary)
        assertEquals(listOf(MarkdownImageSecondaryKind.OpenLink), consentSpec.secondaries)
        assertTrue(consentSpec.viewerActions.isEmpty())

        // 2. Authorized HTTPS with bitmap + provider -> primary Enlarge, secondary Open external image, deduplicated same URL, distinct URL kept.
        val httpsSame = deriveMarkdownImageActionSpec(
            source = MarkdownImage.Source.Https("https://example.test/same.png"),
            navigationTarget = MarkdownImage.NavigationTarget.ExternalUrl("https://example.test/same.png"),
            allowed = true,
            hasBitmap = true,
            hasFailed = false,
            canLoadSource = true,
            hasSlot = true,
            hasEnlargeProvider = true,
            hasImageEnvironment = false,
        )
        assertEquals(MarkdownImagePrimaryKind.Enlarge, httpsSame.primary)
        assertEquals(listOf(MarkdownImageSecondaryKind.OpenExternalImage), httpsSame.secondaries)
        assertEquals(
            listOf(EnlargedImageAction.OpenExternalUrl("Open external image", "https://example.test/same.png")),
            httpsSame.viewerActions,
        )

        val httpsDiff = deriveMarkdownImageActionSpec(
            source = MarkdownImage.Source.Https("https://example.test/thumb.png"),
            navigationTarget = MarkdownImage.NavigationTarget.ExternalUrl("https://example.test/full.png"),
            allowed = true,
            hasBitmap = true,
            hasFailed = true,
            canLoadSource = true,
            hasSlot = true,
            hasEnlargeProvider = true,
            hasImageEnvironment = false,
        )
        assertEquals(MarkdownImagePrimaryKind.Enlarge, httpsDiff.primary)
        assertEquals(
            listOf(
                MarkdownImageSecondaryKind.OpenExternalImage,
                MarkdownImageSecondaryKind.OpenLink,
                MarkdownImageSecondaryKind.Retry,
            ),
            httpsDiff.secondaries,
        )
        assertEquals(
            listOf(
                EnlargedImageAction.OpenExternalUrl("Open external image", "https://example.test/thumb.png"),
                EnlargedImageAction.OpenExternalUrl("Open link", "https://example.test/full.png"),
            ),
            httpsDiff.viewerActions,
        )

        // 3. EnvironmentFile with provider preserves htmlBundleRoot on same-env report.html and passes null on cross-env target.
        val envWrappedHtml = deriveMarkdownImageActionSpec(
            source = MarkdownImage.Source.EnvironmentFile(envLoc),
            navigationTarget = MarkdownImage.NavigationTarget.EnvironmentFile(htmlLoc),
            allowed = true,
            hasBitmap = true,
            hasFailed = false,
            canLoadSource = true,
            hasSlot = true,
            hasEnlargeProvider = true,
            hasImageEnvironment = true,
            htmlBundleRootFor = rootResolver,
        )
        assertEquals(MarkdownImagePrimaryKind.Enlarge, envWrappedHtml.primary)
        assertEquals(
            listOf(MarkdownImageSecondaryKind.OpenFilePreview, MarkdownImageSecondaryKind.OpenLink),
            envWrappedHtml.secondaries,
        )
        assertEquals(
            listOf(
                EnlargedImageAction.OpenFile("Open file preview", envLoc, "/repo"),
                EnlargedImageAction.OpenFile("Open link", htmlLoc, "/repo"),
            ),
            envWrappedHtml.viewerActions,
        )

        val envCrossLink = deriveMarkdownImageActionSpec(
            source = MarkdownImage.Source.EnvironmentFile(envLoc),
            navigationTarget = MarkdownImage.NavigationTarget.EnvironmentFile(crossEnvLoc),
            allowed = true,
            hasBitmap = true,
            hasFailed = false,
            canLoadSource = true,
            hasSlot = true,
            hasEnlargeProvider = true,
            hasImageEnvironment = true,
            htmlBundleRootFor = rootResolver,
        )
        assertEquals(
            listOf(
                EnlargedImageAction.OpenFile("Open file preview", envLoc, "/repo"),
                EnlargedImageAction.OpenFile("Open link", crossEnvLoc, null),
            ),
            envCrossLink.viewerActions,
        )

        // 4. Recorded & Embedded with provider -> primary Enlarge and NO fabricated source action.
        for (src in listOf(
            MarkdownImage.Source.Recorded(12L, 0),
            MarkdownImage.Source.Embedded("data:image/png;base64,AA=="),
        )) {
            val spec = deriveMarkdownImageActionSpec(
                source = src,
                navigationTarget = null,
                allowed = true,
                hasBitmap = true,
                hasFailed = false,
                canLoadSource = true,
                hasSlot = true,
                hasEnlargeProvider = true,
                hasImageEnvironment = true,
                htmlBundleRootFor = rootResolver,
            )
            assertEquals(MarkdownImagePrimaryKind.Enlarge, spec.primary)
            assertTrue(spec.secondaries.isEmpty())
            assertTrue(spec.viewerActions.isEmpty())
        }

        // 5. Failed without bitmap does NOT enlarge and falls back to source navigation + Retry + distinct Open link.
        val failedNoBitmap = deriveMarkdownImageActionSpec(
            source = MarkdownImage.Source.EnvironmentFile(envLoc),
            navigationTarget = MarkdownImage.NavigationTarget.EnvironmentFile(htmlLoc),
            allowed = true,
            hasBitmap = false,
            hasFailed = true,
            canLoadSource = true,
            hasSlot = true,
            hasEnlargeProvider = true,
            hasImageEnvironment = true,
            htmlBundleRootFor = rootResolver,
        )
        assertEquals(MarkdownImagePrimaryKind.OpenFilePreview, failedNoBitmap.primary)
        assertEquals(listOf(MarkdownImageSecondaryKind.Retry, MarkdownImageSecondaryKind.OpenLink), failedNoBitmap.secondaries)
        assertTrue(failedNoBitmap.viewerActions.isEmpty())

        // 6. Without provider, loaded image keeps original navigation primary and never emits Enlarge.
        val noProvider = deriveMarkdownImageActionSpec(
            source = MarkdownImage.Source.EnvironmentFile(envLoc),
            navigationTarget = MarkdownImage.NavigationTarget.EnvironmentFile(envLoc),
            allowed = true,
            hasBitmap = true,
            hasFailed = false,
            canLoadSource = true,
            hasSlot = true,
            hasEnlargeProvider = false,
            hasImageEnvironment = true,
            htmlBundleRootFor = rootResolver,
        )
        assertEquals(MarkdownImagePrimaryKind.OpenFilePreview, noProvider.primary)
        assertTrue(noProvider.secondaries.isEmpty())
        assertTrue(noProvider.viewerActions.isEmpty())
    }

    test("with LocalEnlargeImage provider, loaded EnvironmentFile, Recorded, and Embedded images enlarge with htmlBundleRoot and survive offscreen release") {
        withContext(Dispatchers.Default) {
            awaitWasmReady()
            val validDataUrl = "data:image/png;base64,${Base64.encode(ValidPngBytes)}"
            val referenceEnvs = listOf(ReferenceEnvironment("env-linux", "linux-box", OsPlatform.Linux))
            val reader = object : EnvironmentFileReader {
                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead = EnvironmentFileRead.Content(imagePayload(location.path), version = Version0)
            }
            val openedFiles = mutableListOf<EnvironmentFileLocation>()
            val env = markdownImageEnvironment(
                reader = reader,
                environments = referenceEnvs,
                defaultEnvironmentId = "env-linux",
                baseDirectory = "/repo",
                open = { openedFiles += it },
                refreshVisibleImages = true,
                htmlBundleRootFor = { loc -> "/repo".takeIf { loc.environmentId == "env-linux" } },
            )
            val enlarged = mutableListOf<Triple<ImageBitmap, String, List<EnlargedImageAction>>>()
            var viewport: MarkdownViewport? = null
            val md = """
                [![thumb-html](assets/thumb.png)](report.html)

                ![rec](kodex-media:7/0)

                ![emb]($validDataUrl)
            """.trimIndent()

            val scene = ImageComposeScene(width = 720, height = 640, density = Density(1f)) {
                MaterialTheme {
                    val scroll = androidx.compose.foundation.rememberScrollState()
                    val scope = androidx.compose.runtime.rememberCoroutineScope()
                    val vp = androidx.compose.runtime.remember(scroll, scope) { MarkdownViewport(scroll, scope) }
                    viewport = vp
                    CompositionLocalProvider(
                        LocalMarkdownImageEnvironment provides env,
                        LocalMarkdownRecordedImages provides MarkdownRecordedImages("h", 1L) { _, _, _ -> validDataUrl },
                        LocalMarkdownViewport provides vp,
                        LocalMarkdownImageTiming provides MarkdownImageTiming(pollIntervalMs = 60_000L),
                        LocalEnlargeImage provides { bitmap, title, actions, _ ->
                            enlarged += Triple(bitmap, title, actions)
                        },
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            AssistantMarkdownText(md)
                        }
                    }
                }
            }
            try {
                scene.pumpFrames(4)
                viewport!!.clip(androidx.compose.ui.geometry.Rect(0f, 0f, 720f, 640f))
                scene.pumpFrames(12, 100_000_000L)

                val merged = scene.mergedNodes()
                val enlargeButtons = merged.filter { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Enlarge" }
                assertEquals(3, enlargeButtons.size, "All 3 loaded sources must expose Enlarge primary action")
                enlargeButtons.forEach { it.config[SemanticsActions.OnClick].action?.invoke() }

                assertEquals(3, enlarged.size)
                val envCall = enlarged.first { it.second == "thumb-html" }
                assertEquals(
                    listOf(
                        EnlargedImageAction.OpenFile("Open file preview", EnvironmentFileLocation("env-linux", "/repo/assets/thumb.png"), "/repo"),
                        EnlargedImageAction.OpenFile("Open link", EnvironmentFileLocation("env-linux", "/repo/report.html"), "/repo"),
                    ),
                    envCall.third,
                )
                assertTrue(enlarged.first { it.second == "rec" }.third.isEmpty())
                assertTrue(enlarged.first { it.second == "emb" }.third.isEmpty())

                // Secondary actions below EnvironmentFile image still open preview/link directly without enlarging
                merged.clickButtonWithText("Open file preview")
                merged.clickButtonWithText("Open link")
                assertEquals(
                    listOf(
                        EnvironmentFileLocation("env-linux", "/repo/assets/thumb.png"),
                        EnvironmentFileLocation("env-linux", "/repo/report.html"),
                    ),
                    openedFiles,
                )

                // Moving viewport clip offscreen releases MarkdownImageSlot bitmap, while captured EnlargedImage snapshot remains displayable!
                val snapshotBitmap = envCall.first
                viewport.clip(androidx.compose.ui.geometry.Rect(0f, 3000f, 720f, 3640f))
                scene.pumpFrames(8, 350_000_000L)
                assertFalse("thumb-html" in scene.unmergedNodes().allDescriptions())
                snapshotBitmap.requireDisplayable()
                assertEquals(2, snapshotBitmap.width)
                assertEquals(1, snapshotBitmap.height)
            } finally {
                scene.close()
            }
        }
    }
}

private class RecordingPreviewViewModel : EnvironmentPreviewViewModel {
    val openedFiles = mutableListOf<Pair<EnvironmentFileLocation, String?>>()
    override val state: StateFlow<EnvironmentPreviewState> = MutableStateFlow(EnvironmentPreviewState.Empty)
    override val activationRequests: StateFlow<Long> = MutableStateFlow(0L)
    override val pendingReplacement: StateFlow<Boolean> = MutableStateFlow(false)

    override fun openFile(location: EnvironmentFileLocation, htmlBundleRoot: String?) {
        openedFiles += location to htmlBundleRoot
    }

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
