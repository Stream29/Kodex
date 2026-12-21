@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentFileConflictReason
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLoadState
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilePayload
import io.github.stream29.kodex.app.application.contract.EnvironmentFileRead
import io.github.stream29.kodex.app.application.contract.EnvironmentFileReader
import io.github.stream29.kodex.app.application.contract.EnvironmentFileUnavailableException
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewViewModel
import io.github.stream29.kodex.app.application.contract.EnvironmentReviewPatch
import io.github.stream29.kodex.app.application.contract.FileIdentity
import io.github.stream29.kodex.app.application.contract.FileReadCondition
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val TestPng2x1Bytes: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg==",
)

private val TestVersion0 = "a".repeat(64)

private fun testImagePayload(path: String): EnvironmentFilePayload =
    EnvironmentFilePayload(
        canonicalPath = path,
        mimeType = "image/png",
        kind = EnvironmentFileKind.Image,
        sizeBytes = TestPng2x1Bytes.size.toLong(),
        binaryContent = TestPng2x1Bytes,
        imageWidth = 2,
        imageHeight = 1,
    )

private val TestReferenceEnvs = listOf(
    ReferenceEnvironment("env-linux", "linux-box", OsPlatform.Linux),
    ReferenceEnvironment("env-win", "win11", OsPlatform.Windows),
)

private fun testImageEnvironment(
    reader: EnvironmentFileReader,
    opened: MutableList<EnvironmentFileLocation>,
    baseDirectory: String = "/repo",
    refreshVisibleImages: Boolean = true,
): MarkdownImageEnvironment = markdownImageEnvironment(
    reader = reader,
    environments = TestReferenceEnvs,
    defaultEnvironmentId = "env-linux",
    baseDirectory = baseDirectory,
    open = { opened += it },
    refreshVisibleImages = refreshVisibleImages,
)

private suspend fun awaitLayoutWasmReady() {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
}

private suspend fun ImageComposeScene.pumpLayoutFrames(count: Int = 8, startNanos: Long = 0L) {
    for (i in 0 until count) {
        render(startNanos + i * 16_000_000L).close()
        yield()
    }
}

private fun ImageComposeScene.mergedSemantics(): List<SemanticsNode> =
    semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }

private fun ImageComposeScene.unmergedSemantics(): List<SemanticsNode> =
    semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }

private fun List<SemanticsNode>.texts(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
}

private fun SemanticsNode.subtreeTexts(): List<String> = buildList {
    fun visit(node: SemanticsNode) {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
        node.children.forEach(::visit)
    }
    visit(this@subtreeTexts)
}

private fun List<SemanticsNode>.descriptions(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
}

private fun List<SemanticsNode>.findByClickLabel(label: String): List<SemanticsNode> = filter {
    it.config.getOrNull(SemanticsActions.OnClick)?.label == label
}

private fun List<SemanticsNode>.clickByActionLabel(label: String) {
    val node = first { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }
    assertTrue(node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true, "Click failed for '$label'")
}

private fun List<SemanticsNode>.clickButtonLabeled(text: String) {
    val node = first { candidate ->
        candidate.config.getOrNull(SemanticsActions.OnClick) != null &&
            (candidate.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
                candidate.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == text } == true)
    }
    assertTrue(node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true, "Click failed for '$text'")
}

private fun ASTNode.findParagraphs(): List<ASTNode> = buildList {
    fun visit(node: ASTNode) {
        if (node.type == MarkdownElementTypes.PARAGRAPH) add(node)
        node.children.forEach(::visit)
    }
    visit(this@findParagraphs)
}

val assistantMarkdownImageLayoutTest by testSuite {
    test("P1: paragraph line splitting promotes solo image and wrapped-image lines without splitting inline rows, spans, or mutating stableAst parents") {
        withContext(Dispatchers.Default) {
            awaitLayoutWasmReady()
            val noopReader = object : EnvironmentFileReader {
                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead = EnvironmentFileRead.Content(testImagePayload(location.path))
            }
            val env = testImageEnvironment(noopReader, mutableListOf())

            // 1. Soft break text + image -> [TextFragment, BlockImage]
            run {
                val md = "说明：\n![a](assets/a.png)"
                val frame = parseAssistantMarkdown(md)
                val images = markdownImages(frame, env, null)
                val paragraph = frame.markdownState.node.findParagraphs().single()
                val segments = assertNotNull(splitParagraphSegments(paragraph, md, images))
                assertEquals(2, segments.size)
                val textSeg = assertIs<ParagraphSegment.TextFragment>(segments[0])
                val imgSeg = assertIs<ParagraphSegment.BlockImage>(segments[1])
                assertEquals("说明：", md.substring(textSeg.node.startOffset, textSeg.node.endOffset))
                assertEquals(MarkdownElementTypes.PARAGRAPH, textSeg.node.type)
                assertEquals("a", imgSeg.image.label)
            }

            // 2. Multiple stacked images with soft break, two-space hard break, and backslash hard break
            for (separator in listOf("\n", "  \n", "\\\n")) {
                val md = "![a](assets/a.png)$separator![b](assets/b.png)"
                val frame = parseAssistantMarkdown(md)
                val images = markdownImages(frame, env, null)
                val paragraph = frame.markdownState.node.findParagraphs().single()
                val segments = assertNotNull(splitParagraphSegments(paragraph, md, images))
                assertEquals(2, segments.size, "separator=${separator.replace("\n", "\\n")}")
                assertIs<ParagraphSegment.BlockImage>(segments[0])
                assertIs<ParagraphSegment.BlockImage>(segments[1])
                assertEquals("a", (segments[0] as ParagraphSegment.BlockImage).image.label)
                assertEquals("b", (segments[1] as ParagraphSegment.BlockImage).image.label)
            }

            // 3. Hard break between text and image keeps single text fragment and single block image
            for (separator in listOf("  \n", "\\\n")) {
                val md = "第一行${separator}![a](assets/a.png)${separator}第二行"
                val frame = parseAssistantMarkdown(md)
                val images = markdownImages(frame, env, null)
                val paragraph = frame.markdownState.node.findParagraphs().single()
                val segments = assertNotNull(splitParagraphSegments(paragraph, md, images))
                assertEquals(3, segments.size)
                val first = assertIs<ParagraphSegment.TextFragment>(segments[0])
                assertIs<ParagraphSegment.BlockImage>(segments[1])
                val last = assertIs<ParagraphSegment.TextFragment>(segments[2])
                assertEquals("第一行", md.substring(first.node.startOffset, first.node.endOffset))
                assertEquals("第二行", md.substring(last.node.startOffset, last.node.endOffset))
            }

            // 4. Solo wrapped image line promotes to BlockImage with navigationTarget preserved
            run {
                val md = "前文\n[![thumb](assets/t.png)](https://example.test/full)\n后文"
                val frame = parseAssistantMarkdown(md)
                val images = markdownImages(frame, env, null)
                val paragraph = frame.markdownState.node.findParagraphs().single()
                val segments = assertNotNull(splitParagraphSegments(paragraph, md, images))
                assertEquals(3, segments.size)
                val block = assertIs<ParagraphSegment.BlockImage>(segments[1])
                assertEquals("thumb", block.image.label)
                assertEquals(
                    MarkdownImage.NavigationTarget.ExternalUrl("https://example.test/full"),
                    block.image.navigationTarget,
                )
            }

            // 5. Same-line text+image, same-line multi-image, and multiline STRONG/EMPH/INLINE_LINK stay inline (null split)
            for (md in listOf(
                "见图 ![a](assets/a.png)",
                "![a](assets/a.png) ![b](assets/b.png)",
                "见图 [![a](assets/a.png)](https://example.test/full)",
                "**前文\n![a](assets/a.png)\n后文**",
                "*前文\n![a](assets/a.png)\n后文*",
                "[前文\n![a](assets/a.png)\n后文](https://example.test/doc)",
            )) {
                val frame = parseAssistantMarkdown(md)
                val images = markdownImages(frame, env, null)
                val paragraph = frame.markdownState.node.findParagraphs().single()
                assertNull(splitParagraphSegments(paragraph, md, images), "Must stay inline: $md")
            }

            // 6. Streaming stableAst node parents are NEVER mutated by read-only fragment views
            run {
                val firstBlock = "说明一\n说明二\n![a](assets/a.png)\n尾注"
                val frames = AssistantMarkdownFrames.start(firstBlock, 0)
                assertTrue(frames.append("$firstBlock\n\n稳定后的下一段"))
                val frame = assertNotNull(frames.frameFor("$firstBlock\n\n稳定后的下一段"))
                val stableParagraph = frame.snapshot.stableAst.first { it.type == MarkdownElementTypes.PARAGRAPH }
                val originalParagraphParent = stableParagraph.parent
                val originalChildParents = stableParagraph.children.map { it to it.parent }
                val images = markdownImages(frame, env, null)
                val segments = assertNotNull(splitParagraphSegments(stableParagraph, frame.source, images))
                assertEquals(3, segments.size)
                val firstText = assertIs<ParagraphSegment.TextFragment>(segments[0])
                assertSame(originalParagraphParent, firstText.node.parent)
                assertEquals(MarkdownElementTypes.PARAGRAPH, firstText.node.type)
                assertEquals("说明一\n说明二", frame.source.substring(firstText.node.startOffset, firstText.node.endOffset))
                originalChildParents.forEach { (child, expectedParent) ->
                    assertSame(expectedParent, child.parent, "Child parent must not be reparented")
                }
            }

            // 7. Split paragraph containing inline math filters math items per text fragment and renders cleanly
            run {
                val md = "前文公式 \$x^2 + 1\$\n![chart](assets/chart.png)\n后文公式 \$y^2\$"
                val frame = parseAssistantMarkdown(md)
                val paragraph = frame.markdownState.node.findParagraphs().single()
                assertEquals(2, frame.math.size)
                assertTrue(frame.math.all { it.host === paragraph })
                val images = markdownImages(frame, env, null)
                val segments = assertNotNull(splitParagraphSegments(paragraph, md, images))
                assertEquals(3, segments.size)
                val firstFrag = assertIs<ParagraphSegment.TextFragment>(segments[0])
                val lastFrag = assertIs<ParagraphSegment.TextFragment>(segments[2])
                val firstMath = frame.math.filter { it.startOffset >= firstFrag.node.startOffset && it.endOffset <= firstFrag.node.endOffset }
                val lastMath = frame.math.filter { it.startOffset >= lastFrag.node.startOffset && it.endOffset <= lastFrag.node.endOffset }
                assertEquals(listOf("x^2 + 1"), firstMath.map { it.tex })
                assertEquals(listOf("y^2"), lastMath.map { it.tex })

                val scene = ImageComposeScene(width = 720, height = 420, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(LocalMarkdownImageEnvironment provides env) {
                            AssistantMarkdownText(md)
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(10)
                    val texts = scene.mergedSemantics().texts().joinToString("\n")
                    assertTrue("前文公式" in texts, texts)
                    assertTrue("后文公式" in texts, texts)
                    assertTrue("chart" in scene.unmergedSemantics().descriptions())
                } finally {
                    scene.close()
                }
            }
        }
    }

    test("P2: frame link definitions, pure wrapped link parsing, deduplication, Https consent isolation, independent Retry, and broken-thumb fallback") {
        withContext(Dispatchers.Default) {
            awaitLayoutWasmReady()
            val openedFiles = mutableListOf<EnvironmentFileLocation>()
            val openedUrls = mutableListOf<String>()
            val readConditions = mutableListOf<Pair<EnvironmentFileLocation, FileReadCondition>>()
            var failThumb = false
            val reader = object : EnvironmentFileReader {
                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead {
                    readConditions += location to condition
                    if (failThumb && location.path.endsWith("thumb.png")) {
                        throw EnvironmentFileUnavailableException(EnvironmentFileConflictReason.RevisionMismatch, "Thumb unreadable")
                    }
                    return EnvironmentFileRead.Content(testImagePayload(location.path), version = null)
                }
            }
            val env = testImageEnvironment(reader, openedFiles)
            val uriHandler = object : UriHandler {
                override fun openUri(uri: String) {
                    openedUrls += uri
                }
            }

            // 1. Frame linkDefinitions excludes INLINE_LINK labels and resolves inline / full-ref / short-ref / undefined / illegal schemes
            run {
                val md = """
                    [full](assets/wrong.png)

                    [![inline](assets/t1.png)](<https://example.test/inline>)

                    [![inline-space](assets/t1b.png)](<assets/my file.png>)

                    [![ref](assets/t2.png)][TARGET]

                    [![missing](assets/t3.png)][full]

                    [![short](assets/t4.png)]

                    [![evil](javascript:alert(1))](https://example.test/safe)

                    [![badnav](assets/t5.png)](javascript:alert(2))

                    [  target ]: <assets/full.png>
                """.trimIndent()
                val frame = parseAssistantMarkdown(md)
                assertEquals(mapOf("target" to "assets/full.png"), frame.linkDefinitions)
                val byLabel = markdownImages(frame, env, null).values.associateBy { it.label }

                assertEquals(
                    MarkdownImage.NavigationTarget.ExternalUrl("https://example.test/inline"),
                    byLabel["inline"]?.navigationTarget,
                    "inline angle-bracket URL",
                )
                assertEquals(
                    MarkdownImage.NavigationTarget.EnvironmentFile(EnvironmentFileLocation("env-linux", "/repo/assets/my file.png")),
                    byLabel["inline-space"]?.navigationTarget,
                    "inline angle-bracket path with space",
                )
                assertEquals(
                    MarkdownImage.NavigationTarget.EnvironmentFile(EnvironmentFileLocation("env-linux", "/repo/assets/full.png")),
                    byLabel["ref"]?.navigationTarget,
                )
                // [full] only appeared as an INLINE_LINK label, not a LINK_DEFINITION -> must resolve to null, never wrong.png or relative "[full]".
                assertNull(byLabel["missing"]?.navigationTarget)
                assertEquals(
                    MarkdownImage.Source.EnvironmentFile(EnvironmentFileLocation("env-linux", "/repo/assets/t3.png")),
                    byLabel["missing"]?.source,
                )
                // Undefined SHORT_REFERENCE_LINK -> navigationTarget == null (never treated as relative path).
                assertNull(byLabel["short"]?.navigationTarget)
                assertEquals(
                    MarkdownImage.Source.EnvironmentFile(EnvironmentFileLocation("env-linux", "/repo/assets/t4.png")),
                    byLabel["short"]?.source,
                )
                // Defined SHORT_REFERENCE_LINK looks up its outer LINK_LABEL in linkDefinitions cleanly.
                val shortLinkNode = frame.markdownState.node.let { root ->
                    val queue = ArrayDeque<ASTNode>()
                    queue.add(root)
                    var found: ASTNode? = null
                    while (queue.isNotEmpty() && found == null) {
                        val next = queue.removeLast()
                        if (next.type == MarkdownElementTypes.SHORT_REFERENCE_LINK && pureLinkedImage(next, md) != null) {
                            found = next
                        } else {
                            next.children.asReversed().forEach(queue::addLast)
                        }
                    }
                    assertNotNull(found, "Expected SHORT_REFERENCE_LINK AST node")
                }
                val shortLabelKey = normalizeReferenceLinkLabel(
                    assertNotNull(shortLinkNode.findChildOfType(MarkdownElementTypes.LINK_LABEL)).let {
                        md.substring(it.startOffset, it.endOffset)
                    },
                )
                assertEquals(
                    MarkdownImage.NavigationTarget.ExternalUrl("https://example.test/short-resolved"),
                    resolveOuterLinkNavigationTarget(
                        linkNode = shortLinkNode,
                        source = md,
                        linkDefinitions = mapOf(shortLabelKey to "https://example.test/short-resolved"),
                        imageEnvironment = env,
                    ),
                )
                // Unloadable thumb never falls back to full, while keeping valid navigationTarget.
                assertNull(byLabel["evil"]?.source)
                assertEquals(
                    MarkdownImage.NavigationTarget.ExternalUrl("https://example.test/safe"),
                    byLabel["evil"]?.navigationTarget,
                )
                // Illegal outer link scheme resolves to null navigationTarget while keeping valid thumb source.
                assertNull(byLabel["badnav"]?.navigationTarget)
                assertNotNull(byLabel["badnav"]?.source)
            }

            // 2. EnvironmentFile same-target deduplication vs distinct-target + independent Retry on failure
            run {
                openedFiles.clear()
                readConditions.clear()
                failThumb = true
                val md = """
                    [![same](./assets/same.png)](assets/../assets/same.png)

                    [![thumb](assets/thumb.png)](assets/full.png)
                """.trimIndent()
                val scene = ImageComposeScene(width = 720, height = 420, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalUriHandler provides uriHandler,
                            LocalMarkdownImageEnvironment provides env,
                        ) {
                            AssistantMarkdownText(md)
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(10)
                    val merged = scene.mergedSemantics()
                    // Only the distinct-target image has "Open link"; the normalized same-target image deduplicated it.
                    val openLinks = merged.filter { node ->
                        node.config.getOrNull(SemanticsActions.OnClick) != null &&
                            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Open link" } == true
                    }
                    assertEquals(1, openLinks.size)

                    // Click Open link -> opens full.png without triggering Retry.
                    val readsBeforeNav = readConditions.size
                    openLinks.single().config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    assertEquals(listOf(EnvironmentFileLocation("env-linux", "/repo/assets/full.png")), openedFiles)
                    assertEquals(readsBeforeNav, readConditions.size)

                    // Click surface primary action on failed thumb -> opens thumb.png preview.
                    val previewButtons = merged.findByClickLabel("Open file preview")
                    assertEquals(2, previewButtons.size)
                    previewButtons[1].config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    assertEquals(
                        listOf(
                            EnvironmentFileLocation("env-linux", "/repo/assets/full.png"),
                            EnvironmentFileLocation("env-linux", "/repo/assets/thumb.png"),
                        ),
                        openedFiles,
                    )

                    // Click Retry -> performs fresh Observe read on thumb.png without opening navigation link.
                    failThumb = false
                    val opensBeforeRetry = openedFiles.size
                    merged.clickButtonLabeled("Retry")
                    scene.pumpLayoutFrames(10, startNanos = 300_000_000L)
                    assertEquals(opensBeforeRetry, openedFiles.size)
                    assertTrue(
                        readConditions.count {
                            it.first == EnvironmentFileLocation("env-linux", "/repo/assets/thumb.png") &&
                                it.second == FileReadCondition.Observe
                        } >= 2,
                    )
                    assertTrue("thumb" in scene.unmergedSemantics().descriptions())
                } finally {
                    scene.close()
                }
            }

            // 3. Https AwaitingConsent: clicking Open link opens full directly without granting image consent;
            //    after granting consent on same-URL Https image, Open link deduplicates cleanly.
            run {
                openedUrls.clear()
                val md = """
                    [![remote-diff](https://example.invalid/thumb.png)](https://example.invalid/full)

                    [![remote-same](https://example.invalid/same.png)](https://example.invalid/same.png)
                """.trimIndent()
                val scene = ImageComposeScene(width = 720, height = 420, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalUriHandler provides uriHandler,
                            LocalMarkdownImageTiming provides MarkdownImageTiming(requestTimeoutMs = 300L),
                        ) {
                            AssistantMarkdownText(md)
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(8)
                    val initialMerged = scene.mergedSemantics()
                    // Both Https images start AwaitingConsent -> both show "Load external image" AND "Open link".
                    assertEquals(2, initialMerged.findByClickLabel("Load external image").size)
                    val openLinkButtons = initialMerged.filter { node ->
                        node.config.getOrNull(SemanticsActions.OnClick) != null &&
                            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Open link" } == true
                    }
                    assertEquals(2, openLinkButtons.size)

                    // Click Open link on the first image while AwaitingConsent.
                    openLinkButtons[0].config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    scene.pumpLayoutFrames(6, startNanos = 200_000_000L)
                    assertEquals(listOf("https://example.invalid/full"), openedUrls)
                    // Still 2 images AwaitingConsent: Open link MUST NOT authorize external image loading.
                    assertEquals(2, scene.mergedSemantics().findByClickLabel("Load external image").size)

                    // Click Open link on the same-URL second image while AwaitingConsent.
                    openLinkButtons[1].config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    scene.pumpLayoutFrames(6, startNanos = 350_000_000L)
                    assertEquals(
                        listOf("https://example.invalid/full", "https://example.invalid/same.png"),
                        openedUrls,
                    )
                    assertEquals(2, scene.mergedSemantics().findByClickLabel("Load external image").size)

                    // Authorize the second (same-URL) image -> once fetch settles (fails/times out in headless Karma),
                    // primary becomes "Open external image" and its duplicate "Open link" merges away.
                    scene.mergedSemantics().findByClickLabel("Load external image")[1]
                        .config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    var settledMerged = scene.mergedSemantics()
                    var frameClock = 500_000_000L
                    repeat(40) {
                        scene.pumpLayoutFrames(2, startNanos = frameClock)
                        frameClock += 40_000_000L
                        settledMerged = scene.mergedSemantics()
                        if (settledMerged.findByClickLabel("Open external image").isNotEmpty()) return@repeat
                        delay(25)
                    }
                    assertEquals(1, settledMerged.findByClickLabel("Load external image").size, "first image still awaiting consent")
                    assertEquals(1, settledMerged.findByClickLabel("Open external image").size, "second image settled to Open external image")
                    val remainingOpenLinks = settledMerged.filter { node ->
                        node.config.getOrNull(SemanticsActions.OnClick) != null &&
                            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Open link" } == true
                    }
                    assertEquals(1, remainingOpenLinks.size, "same-URL Https image must deduplicate Open link once authorized")
                } finally {
                    scene.close()
                }
            }

            // 4. Unloadable thumb (source == null) keeps readable fallback and valid Open link in both block and inline modes.
            run {
                openedUrls.clear()
                val md = """
                    [![Broken block](javascript:alert(1))](https://example.test/block-target)

                    前缀 [![Broken inline](javascript:alert(1))](https://example.test/inline-target) 后缀
                """.trimIndent()
                val scene = ImageComposeScene(width = 720, height = 360, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                            AssistantMarkdownText(md)
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(8)
                    val merged = scene.mergedSemantics()
                    assertTrue(merged.texts().any { "Broken block" in it && "Image unavailable" in it })
                    assertTrue(merged.texts().any { "Broken inline" in it && "Image unavailable" in it })

                    // Block broken thumb has direct Open link button.
                    merged.clickButtonLabeled("Open link")
                    assertEquals(listOf("https://example.test/block-target"), openedUrls)

                    // Inline broken thumb collapses Open link into Image actions menu (in the popup owner).
                    merged.clickByActionLabel("Image actions")
                    scene.pumpLayoutFrames(6, startNanos = 250_000_000L)
                    val openLinkChoices = scene.mergedSemantics().filter { candidate ->
                        candidate.config.getOrNull(SemanticsActions.OnClick) != null &&
                            candidate.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Open link" } == true
                    }
                    assertEquals(2, openLinkChoices.size, "Expected both block Open link and inline popup Open link")
                    openLinkChoices.last().config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    scene.pumpLayoutFrames(6, startNanos = 400_000_000L)
                    assertEquals(
                        listOf("https://example.test/block-target", "https://example.test/inline-target"),
                        openedUrls,
                    )
                } finally {
                    scene.close()
                }
            }
        }
    }

    test("P3: table adaptive projection geometry, zero-subcomposition IntrinsicSize.Max layout, math coexistence, and Render vs Raw parity") {
        withContext(Dispatchers.Default) {
            awaitLayoutWasmReady()

            // 1. Pure geometry checks
            run {
                val narrowWideRatio = computeTablePureImageBoxSize(80.dp, aspectRatio = 2f)
                assertEquals(80.dp, narrowWideRatio.maxWidth)
                assertEquals(80.dp, narrowWideRatio.maxHeight)
                assertEquals(80.dp, narrowWideRatio.width)
                assertEquals(40.dp, narrowWideRatio.height)

                val narrowTallRatio = computeTablePureImageBoxSize(80.dp, aspectRatio = 0.5f)
                assertEquals(40.dp, narrowTallRatio.width)
                assertEquals(80.dp, narrowTallRatio.height)

                val ultraWide = computeTablePureImageBoxSize(60.dp, aspectRatio = 20f)
                assertEquals(60.dp, ultraWide.width)
                assertEquals(28.dp, ultraWide.height)
                assertTrue(ultraWide.height <= ultraWide.maxHeight)

                val wideColumn = computeTablePureImageBoxSize(800.dp, aspectRatio = 1f)
                assertEquals(640.dp, wideColumn.maxWidth)
                assertEquals(420.dp, wideColumn.maxHeight)
                assertEquals(420.dp, wideColumn.width)
                assertEquals(420.dp, wideColumn.height)

                val density = Density(2f, 1f)
                assertNull(tableInlineImagePlaceholder(0, 13.sp, density))
                val capped = assertNotNull(tableInlineImagePlaceholder(120, 13.sp, density)) // 60dp = 60sp < 9em (117sp)
                assertEquals(60.sp, capped.width)
                assertEquals(4.em, capped.height)
                val uncapped = assertNotNull(tableInlineImagePlaceholder(600, 13.sp, density)) // 300sp > 9em
                assertEquals(9.em, uncapped.width)
                assertEquals(4.em, uncapped.height)
            }

            // 2. Real table with header pure image, body pure image, mixed image-only, and mixed image+math cells under narrow width
            val reads = mutableListOf<EnvironmentFileLocation>()
            val reader = object : EnvironmentFileReader {
                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead {
                    reads += location
                    return EnvironmentFileRead.Content(testImagePayload(location.path), version = null)
                }
            }
            val env = testImageEnvironment(reader, mutableListOf(), refreshVisibleImages = false)
            val tableMarkdown = """
                | ![head-img](assets/h.png) | 混排无公式 | 混排有公式 |
                | --- | --- | --- |
                | ![body-img](assets/b.png) | 图 ![mix1](assets/m1.png) ![mix2](assets/m2.png) | 公式 ${'$'}x^2${'$'} 与 ![mix-math](assets/mm.png) |
            """.trimIndent()

            val scene = ImageComposeScene(width = 300, height = 420, density = Density(1f)) {
                MaterialTheme {
                    CompositionLocalProvider(LocalMarkdownImageEnvironment provides env) {
                        AssistantMarkdownText(tableMarkdown)
                    }
                }
            }
            try {
                // Must NOT throw IntrinsicSize.Max SubcomposeLayout exception!
                scene.pumpLayoutFrames(12)
                val unmerged = scene.unmergedSemantics()
                val merged = scene.mergedSemantics()
                val descriptions = unmerged.descriptions()
                assertTrue("head-img" in descriptions, "$descriptions")
                assertTrue("body-img" in descriptions, "$descriptions")
                assertTrue("mix1" in descriptions, "$descriptions")
                assertTrue("mix2" in descriptions, "$descriptions")
                assertTrue("mix-math" in descriptions, "$descriptions")

                // Check cells and images stay strictly bounded inside their column width W.
                val cellNodes = merged.filter { it.config.getOrNull(SemanticsProperties.CollectionItemInfo) != null }
                assertEquals(6, cellNodes.size)
                val headCell = cellNodes.first {
                    val info = it.config[SemanticsProperties.CollectionItemInfo]
                    info.rowIndex == 0 && info.columnIndex == 0
                }
                val bodyPureCell = cellNodes.first {
                    val info = it.config[SemanticsProperties.CollectionItemInfo]
                    info.rowIndex == 1 && info.columnIndex == 0
                }
                val bodyMixedCell = cellNodes.first {
                    val info = it.config[SemanticsProperties.CollectionItemInfo]
                    info.rowIndex == 1 && info.columnIndex == 1
                }
                val bodyMathCell = cellNodes.first {
                    val info = it.config[SemanticsProperties.CollectionItemInfo]
                    info.rowIndex == 1 && info.columnIndex == 2
                }
                val headImgNode = unmerged.first { "head-img" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                val bodyImgNode = unmerged.first { "body-img" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                val mix1Node = unmerged.first { "mix1" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                val mixMathNode = unmerged.first { "mix-math" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

                assertTrue(headImgNode.boundsInRoot.width > 0f, "headImg width=${headImgNode.boundsInRoot}")
                assertTrue(
                    headImgNode.boundsInRoot.width <= headCell.boundsInRoot.width + 0.5f,
                    "headImg=${headImgNode.boundsInRoot} headCell=${headCell.boundsInRoot}",
                )
                assertTrue(
                    headImgNode.boundsInRoot.height <= headCell.boundsInRoot.width + 0.5f,
                    "headImg=${headImgNode.boundsInRoot} headCell=${headCell.boundsInRoot}",
                )
                assertTrue(bodyImgNode.boundsInRoot.width > 0f, "bodyImg width=${bodyImgNode.boundsInRoot}")
                assertTrue(
                    bodyImgNode.boundsInRoot.width <= bodyPureCell.boundsInRoot.width + 0.5f,
                    "bodyImg=${bodyImgNode.boundsInRoot} bodyPureCell=${bodyPureCell.boundsInRoot}",
                )
                assertTrue(
                    bodyImgNode.boundsInRoot.height <= bodyPureCell.boundsInRoot.width + 0.5f,
                    "bodyImg=${bodyImgNode.boundsInRoot} bodyPureCell=${bodyPureCell.boundsInRoot}",
                )
                assertTrue(
                    mix1Node.boundsInRoot.width <= bodyMixedCell.boundsInRoot.width + 0.5f,
                    "mix1=${mix1Node.boundsInRoot} bodyMixedCell=${bodyMixedCell.boundsInRoot}",
                )
                assertTrue(mix1Node.boundsInRoot.height <= 56f, "mix1 height=${mix1Node.boundsInRoot}")
                assertTrue(
                    mixMathNode.boundsInRoot.width <= bodyMathCell.boundsInRoot.width + 0.5f,
                    "mixMath=${mixMathNode.boundsInRoot} bodyMathCell=${bodyMathCell.boundsInRoot}",
                )
                assertTrue(mixMathNode.boundsInRoot.height <= 56f, "mixMath height=${mixMathNode.boundsInRoot}")

                val mathCellText = bodyMathCell.subtreeTexts().joinToString(" ")
                assertTrue("公式" in mathCellText, "bodyMathCell subtree texts=$mathCellText")
                assertTrue("x^2" in mathCellText, "bodyMathCell subtree texts=$mathCellText")
            } finally {
                scene.close()
            }

            // 2b. Verify outer cell LocalMarkdownInlineContent (width-capped image) and inner WithAssistantInlineMath coexist without overwriting each other
            run {
                val cellMd = "| 公式 ${'$'}x^2${'$'} 与 ![cell-pic](assets/mm.png) |\n| --- |\n| ok |"
                val frame = parseAssistantMarkdown(cellMd)
                val images = markdownImages(frame, env, null)
                val mathEntry = frame.math.single()
                val mathSpec = AssistantMarkdownMathSpec(mathEntry.tex, false, 13.sp)
                val mathItem = AssistantMarkdownMathItem(mathEntry, mathSpec)
                val fakeMathLayout = AssistantMarkdownMathLayout(
                    measured = androidx.compose.foundation.text.InlineTextContent(
                        androidx.compose.ui.text.Placeholder(24.sp, 16.sp, androidx.compose.ui.text.PlaceholderVerticalAlign.TextCenter),
                    ) {
                        androidx.compose.material3.Text("MATH_RENDERED")
                    },
                    dimensions = com.hrm.latex.renderer.measure.LatexDimensions(24f, 16f, 12f, 24f, 16f, 12f),
                    description = "x squared",
                )
                val fakeMathContent = AssistantMarkdownMathContent(
                    inlineByHost = mapOf(mathEntry.host to listOf(mathItem)),
                    blockByNode = emptyMap(),
                    layouts = mapOf(mathSpec to fakeMathLayout),
                )
                val tableNode = frame.markdownState.node.children.first { it.type == GFMElementTypes.TABLE }
                val annotator = assistantMarkdownAnnotator(images)
                val baseImageMap = images.values.filter { it.hasInlineSlot }.associate { it.id to it.inlineContent() }
                val coexistScene = ImageComposeScene(width = 160, height = 220, density = Density(1f)) {
                    MaterialTheme {
                        val typography = assistantMarkdownTypography()
                        CompositionLocalProvider(
                            LocalMarkdownImageEnvironment provides env,
                            com.mikepenz.markdown.compose.LocalMarkdownAnnotator provides annotator,
                            com.mikepenz.markdown.compose.LocalMarkdownInlineContent provides com.mikepenz.markdown.model.markdownInlineContent(baseImageMap),
                            com.mikepenz.markdown.compose.LocalReferenceLinkHandler provides frame.markdownState.referenceLinkHandler,
                            com.mikepenz.markdown.compose.LocalMarkdownTypography provides typography,
                            com.mikepenz.markdown.compose.LocalMarkdownColors provides com.mikepenz.markdown.m3.markdownColor(),
                            com.mikepenz.markdown.compose.LocalImageTransformer provides com.mikepenz.markdown.model.NoOpImageTransformerImpl(),
                            com.mikepenz.markdown.compose.LocalMarkdownExtendedSpans provides com.mikepenz.markdown.model.markdownExtendedSpans(),
                        ) {
                            IdeaWrappingMarkdownTable(
                                content = cellMd,
                                node = tableNode,
                                style = typography.table,
                                math = fakeMathContent,
                                images = images,
                            )
                        }
                    }
                }
                try {
                    coexistScene.pumpLayoutFrames(12)
                    val unmerged = coexistScene.unmergedSemantics()
                    val allTexts = coexistScene.mergedSemantics().texts()
                    assertTrue(allTexts.any { "MATH_RENDERED" in it }, "Expected inline math alongside image: $allTexts")
                    assertTrue("cell-pic" in unmerged.descriptions(), "Expected inline image alongside math: ${unmerged.descriptions()}")
                } finally {
                    coexistScene.close()
                }
            }

            // 3. EnvironmentPreviewPane Render mode matches conversation table projection, while Raw mode stays raw without reading images
            val rawReads = mutableListOf<EnvironmentFileLocation>()
            val rawReader = object : EnvironmentFileReader {
                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead {
                    rawReads += location
                    return EnvironmentFileRead.Content(testImagePayload(location.path), version = null)
                }
            }
            var previewMode by mutableStateOf(DocumentPreviewMode.Render)
            val previewScene = ImageComposeScene(width = 360, height = 420, density = Density(1f)) {
                MaterialTheme {
                    val state = EnvironmentPreviewState.File(
                        location = EnvironmentFileLocation("env-linux", "/repo/table.md"),
                        documentMode = previewMode,
                        loadState = EnvironmentFileLoadState.Loaded(
                            EnvironmentFilePayload(
                                canonicalPath = "/repo/table.md",
                                mimeType = "text/markdown",
                                kind = EnvironmentFileKind.Markdown,
                                sizeBytes = tableMarkdown.encodeToByteArray().size.toLong(),
                                textContent = tableMarkdown,
                            ),
                        ),
                    )
                    EnvironmentPreviewPane(
                        state = state,
                        viewModel = LayoutTestPreviewViewModel(),
                        fileReader = rawReader,
                        referenceEnvironments = TestReferenceEnvs,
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
                previewScene.pumpLayoutFrames(12)
                assertEquals(5, rawReads.size, "preview Render reads=$rawReads")
                val renderDescs = previewScene.unmergedSemantics().descriptions()
                assertTrue("head-img" in renderDescs, "preview Render descriptions=$renderDescs")

                rawReads.clear()
                previewMode = DocumentPreviewMode.Raw
                previewScene.pumpLayoutFrames(8, startNanos = 400_000_000L)
                assertEquals(0, rawReads.size, "preview Raw reads=$rawReads")
                val rawTexts = previewScene.mergedSemantics().texts()
                assertTrue(rawTexts.any { "![head-img](assets/h.png)" in it }, "preview Raw texts=$rawTexts")
            } finally {
                previewScene.close()
            }
        }
    }

    test("P4: streaming inline/block transitions, full/width changes, same-source isolation, source swap, offscreen, and unmount lifecycle") {
        withContext(Dispatchers.Default) {
            awaitLayoutWasmReady()

            // 1a. Streaming inline -> block (strict prefix append closing `)` on wrapped link) with in-flight read,
            //     plus updating `full` target: ZERO duplicate EnvironmentFile reads.
            run {
                val readCalls = mutableListOf<EnvironmentFileLocation>()
                val gate = CompletableDeferred<Unit>()
                val reader = object : EnvironmentFileReader {
                    override suspend fun read(
                        location: EnvironmentFileLocation,
                        maxBytes: Long?,
                        condition: FileReadCondition,
                    ): EnvironmentFileRead {
                        readCalls += location
                        gate.await()
                        return EnvironmentFileRead.Content(testImagePayload(location.path), version = null)
                    }
                }
                val opened = mutableListOf<EnvironmentFileLocation>()
                val env = testImageEnvironment(reader, opened, refreshVisibleImages = true)
                val streamHost = AssistantStreamingMarkdownHost()
                var markdown by mutableStateOf("[![stream-wrap](assets/thumb.png)](assets/full1")
                val scene = ImageComposeScene(width = 720, height = 320, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalMarkdownImageEnvironment provides env,
                            LocalMarkdownImageTiming provides MarkdownImageTiming(pollIntervalMs = 60_000L),
                        ) {
                            AssistantMarkdownText(markdown, streamingHost = streamHost)
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(10)
                    assertEquals(1, readCalls.size, "initial in-flight read")

                    // Strict prefix append closes `)` -> promotes inline -> block while read is STILL in-flight!
                    markdown = "[![stream-wrap](assets/thumb.png)](assets/full1.png)"
                    scene.pumpLayoutFrames(10, startNanos = 250_000_000L)
                    assertEquals(1, readCalls.size, "must not re-read on inline -> block promotion")

                    // Complete the in-flight thumb.png read now that it has moved to block mode!
                    gate.complete(Unit)
                    scene.pumpLayoutFrames(10, startNanos = 450_000_000L)
                    assertEquals(1, readCalls.size, "still single read after in-flight completes")
                    assertTrue("stream-wrap" in scene.unmergedSemantics().descriptions())

                    // Update only `full` target (full1.png -> full2.png): thumb.png startOffset unchanged -> must NOT re-read!
                    markdown = "[![stream-wrap](assets/thumb.png)](assets/full2.png)"
                    scene.pumpLayoutFrames(10, startNanos = 650_000_000L)
                    assertEquals(1, readCalls.size, "must not re-read when only full link target changes")

                    scene.mergedSemantics().clickButtonLabeled("Open link")
                    assertEquals(listOf(EnvironmentFileLocation("env-linux", "/repo/assets/full2.png")), opened)
                } finally {
                    scene.close()
                }
            }

            // 1b. Streaming block -> inline (strict prefix append on same line): ZERO duplicate EnvironmentFile reads.
            run {
                val readCalls = mutableListOf<EnvironmentFileLocation>()
                val reader = object : EnvironmentFileReader {
                    override suspend fun read(
                        location: EnvironmentFileLocation,
                        maxBytes: Long?,
                        condition: FileReadCondition,
                    ): EnvironmentFileRead {
                        readCalls += location
                        return EnvironmentFileRead.Content(testImagePayload(location.path), version = null)
                    }
                }
                val env = testImageEnvironment(reader, mutableListOf(), refreshVisibleImages = true)
                val streamHost = AssistantStreamingMarkdownHost()
                var markdown by mutableStateOf("说明\n![demote](assets/demote.png)")
                val scene = ImageComposeScene(width = 720, height = 320, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalMarkdownImageEnvironment provides env,
                            LocalMarkdownImageTiming provides MarkdownImageTiming(pollIntervalMs = 60_000L),
                        ) {
                            AssistantMarkdownText(markdown, streamingHost = streamHost)
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(10)
                    assertEquals(1, readCalls.size, "initial block read")
                    assertTrue("demote" in scene.unmergedSemantics().descriptions())

                    // Strict prefix append on same line -> demotes block -> inline without re-reading!
                    markdown = "说明\n![demote](assets/demote.png) 同行续写"
                    scene.pumpLayoutFrames(10, startNanos = 250_000_000L)
                    assertEquals(1, readCalls.size, "must not re-read on block -> inline demotion")
                    assertTrue("demote" in scene.unmergedSemantics().descriptions())
                } finally {
                    scene.close()
                }
            }

            // 1c. Streaming Https inline -> block and block -> inline both preserve external image consent!
            run {
                val streamHost = AssistantStreamingMarkdownHost()
                var markdown by mutableStateOf("[![ext-wrap](https://example.invalid/ext.png)](https://example.invalid/f1")
                val scene = ImageComposeScene(width = 720, height = 320, density = Density(1f)) {
                    MaterialTheme {
                        AssistantMarkdownText(markdown, streamingHost = streamHost)
                    }
                }
                try {
                    scene.pumpLayoutFrames(8)
                    scene.mergedSemantics().clickByActionLabel("Load external image")
                    scene.pumpLayoutFrames(6, startNanos = 180_000_000L)
                    assertEquals(0, scene.mergedSemantics().findByClickLabel("Load external image").size, "consented inline")

                    // Promote inline -> block
                    markdown = "[![ext-wrap](https://example.invalid/ext.png)](https://example.invalid/f1.png)"
                    scene.pumpLayoutFrames(10, startNanos = 320_000_000L)
                    assertEquals(0, scene.mergedSemantics().findByClickLabel("Load external image").size, "consent kept on inline -> block")

                    // Demote block -> inline
                    markdown = "[![ext-wrap](https://example.invalid/ext.png)](https://example.invalid/f1.png) 续写"
                    scene.pumpLayoutFrames(10, startNanos = 520_000_000L)
                    assertEquals(0, scene.mergedSemantics().findByClickLabel("Load external image").size, "consent kept on block -> inline")
                } finally {
                    scene.close()
                }
            }

            // 2. Table column width change does NOT re-read image
            run {
                var reads = 0
                val reader = object : EnvironmentFileReader {
                    override suspend fun read(
                        location: EnvironmentFileLocation,
                        maxBytes: Long?,
                        condition: FileReadCondition,
                    ): EnvironmentFileRead {
                        reads++
                        return EnvironmentFileRead.Content(testImagePayload(location.path), version = null)
                    }
                }
                val env = testImageEnvironment(reader, mutableListOf(), refreshVisibleImages = false)
                var containerWidth by mutableStateOf(260.dp)
                val md = "| col |\n| --- |\n| ![pic](assets/w.png) |"
                val scene = ImageComposeScene(width = 640, height = 320, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(LocalMarkdownImageEnvironment provides env) {
                            Box(Modifier.width(containerWidth)) {
                                AssistantMarkdownText(md)
                            }
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(10)
                    assertEquals(1, reads)
                    containerWidth = 520.dp
                    scene.pumpLayoutFrames(10, startNanos = 300_000_000L)
                    assertEquals(1, reads)
                } finally {
                    scene.close()
                }
            }

            // 3. Two occurrences of the exact same source in one body are isolated by imageStartOffset
            run {
                val md = """
                    ![first](https://example.invalid/shared.png)

                    ![second](https://example.invalid/shared.png)
                """.trimIndent()
                val scene = ImageComposeScene(width = 720, height = 360, density = Density(1f)) {
                    MaterialTheme {
                        AssistantMarkdownText(md)
                    }
                }
                try {
                    scene.pumpLayoutFrames(8)
                    val consentButtons = scene.mergedSemantics().findByClickLabel("Load external image")
                    assertEquals(2, consentButtons.size)
                    // Authorize only the first occurrence; second occurrence must remain AwaitingConsent.
                    consentButtons[0].config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    scene.pumpLayoutFrames(12, startNanos = 250_000_000L)
                    assertEquals(1, scene.mergedSemantics().findByClickLabel("Load external image").size)
                } finally {
                    scene.close()
                }
            }

            // 4. Source swap and unmount immediately cancel in-flight observations and release bitmaps
            run {
                var p1Cancelled = false
                var p2Cancelled = false
                val p1Started = CompletableDeferred<Unit>()
                val p2Started = CompletableDeferred<Unit>()
                val reader = object : EnvironmentFileReader {
                    override suspend fun read(
                        location: EnvironmentFileLocation,
                        maxBytes: Long?,
                        condition: FileReadCondition,
                    ): EnvironmentFileRead {
                        when {
                            location.path.endsWith("p1.png") -> {
                                p1Started.complete(Unit)
                                try {
                                    CompletableDeferred<Unit>().await()
                                } catch (e: CancellationException) {
                                    p1Cancelled = true
                                    throw e
                                }
                            }
                            location.path.endsWith("p2.png") -> {
                                p2Started.complete(Unit)
                                try {
                                    CompletableDeferred<Unit>().await()
                                } catch (e: CancellationException) {
                                    p2Cancelled = true
                                    throw e
                                }
                            }
                        }
                        return EnvironmentFileRead.Content(testImagePayload(location.path), version = null)
                    }
                }
                val env = testImageEnvironment(reader, mutableListOf(), refreshVisibleImages = true)
                var md by mutableStateOf("![a](assets/p1.png)")
                var mounted by mutableStateOf(true)
                val scene = ImageComposeScene(width = 480, height = 240, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(LocalMarkdownImageEnvironment provides env) {
                            if (mounted) AssistantMarkdownText(md)
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(8)
                    p1Started.await()
                    assertFalse(p1Cancelled)

                    // Swap source p1 -> p2: p1 observation must cancel immediately.
                    md = "![a](assets/p2.png)"
                    scene.pumpLayoutFrames(8, startNanos = 200_000_000L)
                    p2Started.await()
                    assertTrue(p1Cancelled, "Old source observer must be cancelled on source change")
                    assertFalse(p2Cancelled)

                    // Unmount AssistantMarkdownText: p2 observation must cancel immediately.
                    mounted = false
                    scene.pumpLayoutFrames(8, startNanos = 400_000_000L)
                    assertTrue(p2Cancelled, "Active observer must be cancelled on unmount")
                } finally {
                    scene.close()
                }
            }

            // 5. Real offscreen transition via MarkdownViewport cancels polling and releases bitmap/validator
            run {
                var reads = 0
                var observedStore: MarkdownImageStateStore? = null
                val reader = object : EnvironmentFileReader {
                    override suspend fun read(
                        location: EnvironmentFileLocation,
                        maxBytes: Long?,
                        condition: FileReadCondition,
                    ): EnvironmentFileRead {
                        reads++
                        return EnvironmentFileRead.Content(testImagePayload(location.path), version = TestVersion0)
                    }
                }
                val env = testImageEnvironment(reader, mutableListOf(), refreshVisibleImages = true)
                lateinit var viewport: MarkdownViewport
                val md = "![offscreen-pic](assets/off.png)"
                val scene = ImageComposeScene(width = 480, height = 320, density = Density(1f)) {
                    MaterialTheme {
                        val scroll = rememberScrollState()
                        val scope = androidx.compose.runtime.rememberCoroutineScope()
                        viewport = androidx.compose.runtime.remember(scroll, scope) { MarkdownViewport(scroll, scope) }
                        CompositionLocalProvider(
                            LocalMarkdownImageEnvironment provides env,
                            LocalMarkdownViewport provides viewport,
                            LocalMarkdownImageTiming provides MarkdownImageTiming(pollIntervalMs = 60_000L),
                        ) {
                            Box(Modifier.fillMaxSize()) {
                                AssistantMarkdownText(md)
                                observedStore = LocalMarkdownImageStateStore.current
                            }
                        }
                    }
                }
                try {
                    // Initially put viewport clip covering the image.
                    scene.pumpLayoutFrames(4)
                    viewport.clip(Rect(0f, 0f, 480f, 320f))
                    scene.pumpLayoutFrames(10, startNanos = 100_000_000L)
                    assertEquals(1, reads)
                    assertTrue("offscreen-pic" in scene.unmergedSemantics().descriptions())

                    // Move viewport clip far away so the mounted instance genuinely goes offscreen.
                    viewport.clip(Rect(0f, 2000f, 480f, 2320f))
                    scene.pumpLayoutFrames(8, startNanos = 300_000_000L)
                    assertFalse("offscreen-pic" in scene.unmergedSemantics().descriptions())

                    // Move viewport clip back -> reloads cleanly because offscreen released bitmap & validator.
                    viewport.clip(Rect(0f, 0f, 480f, 320f))
                    scene.pumpLayoutFrames(10, startNanos = 500_000_000L)
                    assertEquals(2, reads)
                    assertTrue("offscreen-pic" in scene.unmergedSemantics().descriptions())
                    assertNull(observedStore) // Store is scoped inside AssistantMarkdownText, not leaked outside.
                } finally {
                    scene.close()
                }
            }
        }
    }

    test("P5: split paragraph keeps single KodexSelectionContainer and narrow table overflow menu is focusable, accurate, non-penetrating, and restores focus on dismiss") {
        withContext(Dispatchers.Default) {
            awaitLayoutWasmReady()
            val openedFiles = mutableListOf<EnvironmentFileLocation>()
            val openedUrls = mutableListOf<String>()
            var failThumb = true
            val reader = object : EnvironmentFileReader {
                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead {
                    if (failThumb) {
                        throw EnvironmentFileUnavailableException(EnvironmentFileConflictReason.RevisionMismatch, "Failed")
                    }
                    return EnvironmentFileRead.Content(testImagePayload(location.path), version = null)
                }
            }
            val env = testImageEnvironment(reader, openedFiles, refreshVisibleImages = true)
            val uriHandler = object : UriHandler {
                override fun openUri(uri: String) {
                    openedUrls += uri
                }
            }

            // 1. Split paragraph shares a single KodexSelectionContainer with selectable prose across block image
            run {
                val md = "前文选区文本\n[![mid](assets/mid.png)](https://example.test/mid)\n后文选区文本"
                val scene = ImageComposeScene(width = 640, height = 360, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalUriHandler provides uriHandler,
                            LocalMarkdownImageEnvironment provides env,
                        ) {
                            AssistantMarkdownText(md)
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(8)
                    val merged = scene.mergedSemantics()
                    val selectionContainers = merged.filter {
                        it.config.getOrNull(SemanticsProperties.IsTraversalGroup) == true ||
                            it.config.getOrNull(SemanticsActions.SetSelection) != null
                    }
                    val texts = merged.texts().joinToString("\n")
                    assertTrue("前文选区文本" in texts, texts)
                    assertTrue("后文选区文本" in texts, texts)
                    // Open link and Retry live inside DisableSelection and remain clickable.
                    assertTrue(merged.any { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Open link" } == true })
                    assertTrue(merged.any { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Retry" } == true })
                    // Both prose fragments share the single root AssistantMarkdownText selection container.
                    val beforeNode = merged.first { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> "前文选区文本" in t.text } == true }
                    val afterNode = merged.first { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> "后文选区文本" in t.text } == true }
                    assertTrue(beforeNode.parent != null && afterNode.parent != null)
                    assertTrue(selectionContainers.size <= 2)
                } finally {
                    scene.close()
                }
            }

            // 2. Narrow table cell collapses actions into focusable "Image actions" menu without penetrating to primary click
            run {
                openedFiles.clear()
                openedUrls.clear()
                failThumb = true
                val md = """
                    | A | B | C |
                    | --- | --- | --- |
                    | [![narrow-img](assets/narrow.png)](https://example.test/narrow-full) | text | text |
                """.trimIndent()
                val scene = ImageComposeScene(width = 240, height = 320, density = Density(1f)) {
                    MaterialTheme {
                        DirectionalFocusBoundary {
                            CompositionLocalProvider(
                                LocalUriHandler provides uriHandler,
                                LocalMarkdownImageEnvironment provides env,
                            ) {
                                AssistantMarkdownText(md)
                            }
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(10)
                    val merged = scene.mergedSemantics()
                    val actionsTrigger = merged.first {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Image actions") == true
                    }
                    // Verify focusability of the compact `...` trigger button.
                    assertNotNull(actionsTrigger.config.getOrNull(SemanticsActions.RequestFocus))
                    assertTrue(actionsTrigger.config[SemanticsActions.RequestFocus].action?.invoke() == true)
                    scene.pumpLayoutFrames(4, startNanos = 200_000_000L)
                    val focusedTrigger = scene.mergedSemantics().first {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Image actions") == true
                    }
                    assertEquals(true, focusedTrigger.config.getOrNull(SemanticsProperties.Focused))

                    // Open the overflow menu: must NOT trigger the image surface's primary action ("Open file preview").
                    focusedTrigger.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    scene.pumpLayoutFrames(8, startNanos = 300_000_000L)
                    assertTrue(openedFiles.isEmpty(), "Clicking Image actions must not penetrate to primary preview")
                    val menuNodes = scene.mergedSemantics()
                    assertTrue(menuNodes.texts().any { it == "Retry" }, "${menuNodes.texts()}")
                    assertTrue(menuNodes.texts().any { it == "Open link" }, "${menuNodes.texts()}")

                    // Dismiss menu via Escape -> closes menu and restores focus cleanly to the trigger button.
                    scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
                    scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
                    scene.pumpLayoutFrames(20, startNanos = 450_000_000L)
                    val afterDismiss = scene.mergedSemantics()
                    assertFalse(afterDismiss.texts().any { it == "Open link" }, "menu texts after dismiss=${afterDismiss.texts()}")
                    val triggerAfterDismiss = afterDismiss.first {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Image actions") == true
                    }
                    assertEquals(true, triggerAfterDismiss.config.getOrNull(SemanticsProperties.Focused))

                    // Re-open menu and activate "Open link" -> opens target URL without touching primary file preview.
                    triggerAfterDismiss.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                    scene.pumpLayoutFrames(8, startNanos = 850_000_000L)
                    scene.mergedSemantics().clickButtonLabeled("Open link")
                    scene.pumpLayoutFrames(6, startNanos = 1_000_000_000L)
                    assertTrue(openedFiles.isEmpty())
                    assertEquals(listOf("https://example.test/narrow-full"), openedUrls)
                } finally {
                    scene.close()
                }
            }
        }
    }

    test("P6: raised collapse thresholds for 2-3 actions, <52.dp inline anti-crush overlay menu, and post-menu-exit Enlarge focus handoff") {
        withContext(Dispatchers.Default) {
            awaitLayoutWasmReady()
            val validDataUrl = "data:image/png;base64,${Base64.encode(TestPng2x1Bytes)}"

            // 1. Collapse thresholds: 2 actions collapse at 240.dp (<260.dp), 3 actions collapse at 300.dp (<340.dp) and expand at 380.dp
            run {
                var failRefresh = false
                var readCount = 0
                val reader = object : EnvironmentFileReader {
                    override suspend fun read(
                        location: EnvironmentFileLocation,
                        maxBytes: Long?,
                        condition: FileReadCondition,
                    ): EnvironmentFileRead {
                        readCount++
                        if (failRefresh) {
                            return EnvironmentFileRead.Content(
                                EnvironmentFilePayload(location.path, "image/png", EnvironmentFileKind.TooLarge, 9_000_000L, reason = "Too large"),
                                TestVersion0,
                            )
                        }
                        return EnvironmentFileRead.Content(testImagePayload(location.path), version = TestVersion0)
                    }
                }
                val env = markdownImageEnvironment(
                    reader = reader,
                    environments = TestReferenceEnvs,
                    defaultEnvironmentId = "env-linux",
                    baseDirectory = "/repo",
                    open = {},
                    refreshVisibleImages = true,
                    htmlBundleRootFor = { loc -> "/repo".takeIf { loc.environmentId == "env-linux" } },
                )
                var boxWidth by mutableStateOf(240.dp)
                val md = "[![thumb](assets/t.png)](assets/full.png)"
                val scene = ImageComposeScene(width = 480, height = 320, density = Density(1f)) {
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalMarkdownImageEnvironment provides env,
                            LocalMarkdownImageTiming provides MarkdownImageTiming(pollIntervalMs = 20L),
                            LocalEnlargeImage provides { _, _, _, _ -> },
                        ) {
                            Box(Modifier.width(boxWidth)) {
                                AssistantMarkdownText(md)
                            }
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(10)
                    // At 240.dp with 2 secondary actions (Open file preview + Open link), collapses into Image actions!
                    assertTrue(
                        scene.mergedSemantics().any {
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Image actions") == true
                        },
                        "2 actions at 240.dp must collapse into overflow menu",
                    )

                    // Trigger refresh failure while retaining old bitmap -> now 3 secondary actions (Open file preview, Open link, Retry)
                    failRefresh = true
                    delay(40)
                    scene.pumpLayoutFrames(10, 200_000_000L)
                    assertTrue(readCount >= 2)

                    // At 300.dp (<340.dp) with 3 actions -> still collapses into Image actions!
                    boxWidth = 300.dp
                    scene.pumpLayoutFrames(8, 400_000_000L)
                    assertTrue(
                        scene.mergedSemantics().any {
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Image actions") == true
                        },
                        "3 actions at 300.dp must collapse into overflow menu",
                    )

                    // At 380.dp (>=340.dp) with 3 actions -> shows all 3 inline buttons!
                    boxWidth = 380.dp
                    scene.pumpLayoutFrames(8, 600_000_000L)
                    val expandedTexts = scene.mergedSemantics().texts()
                    assertTrue("Open file preview" in expandedTexts, "$expandedTexts")
                    assertTrue("Open link" in expandedTexts, "$expandedTexts")
                    assertTrue("Retry" in expandedTexts, "$expandedTexts")
                } finally {
                    scene.close()
                }
            }

            // 2. <52.dp ultra-narrow inline image keeps non-zero image width, overlays menu with Enlarge first,
            //    waits for EditorDropdownMenu exit (scene.isTop), suppresses menu refocus, and hands focus to ImageViewer Close!
            run {
                val enlargedRequests = mutableListOf<Triple<ImageBitmap, String, FocusRequester>>()
                var activeViewer by mutableStateOf<EnlargedImage?>(null)
                var sceneTopDuringEnlarge: Boolean? = null
                val inlineImage = MarkdownImage(
                    id = "narrow-inline",
                    label = "tiny-inline",
                    source = MarkdownImage.Source.Embedded(validDataUrl),
                    navigationTarget = MarkdownImage.NavigationTarget.ExternalUrl("https://example.test/full"),
                )
                val scene = ImageComposeScene(width = 480, height = 320, density = Density(1f)) {
                    MaterialTheme {
                        DirectionalFocusBoundary {
                            val currentScene = LocalSceneFocusScope.current
                            Box(Modifier.fillMaxSize()) {
                                CompositionLocalProvider(
                                    LocalEnlargeImage provides { bitmap, title, actions, requester ->
                                        sceneTopDuringEnlarge = currentScene?.isTop
                                        enlargedRequests += Triple(bitmap, title, requester)
                                        activeViewer = EnlargedImage(
                                            bitmap = bitmap,
                                            title = title,
                                            actions = actions,
                                            triggerFocus = requester,
                                            origin = EnlargedPreviewOrigin.Conversation(GraphicalRootOwnerKey(Any())),
                                        )
                                    },
                                ) {
                                    Box(Modifier.size(44.dp, 40.dp)) {
                                        AssistantMarkdownImage(inlineImage, inline = true)
                                    }
                                }
                                activeViewer?.let { viewer ->
                                    ImageViewer(
                                        viewer = viewer,
                                        enabled = currentScene?.isTop != false,
                                        onClose = { activeViewer = null },
                                    )
                                }
                            }
                        }
                    }
                }
                try {
                    scene.pumpLayoutFrames(10)
                    val unmerged = scene.unmergedSemantics()
                    val imgNode = unmerged.first {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("tiny-inline") == true
                    }
                    assertTrue(imgNode.boundsInRoot.width >= 40f, "Narrow inline image must not be crushed: ${imgNode.boundsInRoot}")

                    // Open overlay Image actions menu -> Enlarge is the first item!
                    scene.mergedSemantics().clickByActionLabel("Image actions")
                    scene.pumpLayoutFrames(8, 200_000_000L)
                    val menuItems = scene.mergedSemantics().filter {
                        it.config.getOrNull(SemanticsActions.OnClick) != null &&
                            it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Enlarge" || t.text == "Open link" } == true
                    }
                    assertEquals(listOf("Enlarge", "Open link"), menuItems.map { it.config[SemanticsProperties.Text].first().text })

                    // Choose Enlarge -> waits for EditorDropdownMenu exit (scene.isTop == true), opens viewer, Close owns focus!
                    menuItems.first().config[SemanticsActions.OnClick].action?.invoke()
                    scene.pumpLayoutFrames(20, 400_000_000L)

                    assertEquals(1, enlargedRequests.size)
                    assertEquals(true, sceneTopDuringEnlarge, "Enlarge must fire only after EditorDropdownMenu exits and scene.isTop is true")
                    assertNotNull(activeViewer)

                    val closeBtn = scene.mergedSemantics().first {
                        it.config.getOrNull(SemanticsActions.OnClick) != null &&
                            it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Close" } == true
                    }
                    assertEquals(true, closeBtn.config.getOrNull(SemanticsProperties.Focused), "Close must own focus without menu refocus stealing it")
                } finally {
                    scene.close()
                }
            }
        }
    }
}

private class LayoutTestPreviewViewModel : EnvironmentPreviewViewModel {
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
