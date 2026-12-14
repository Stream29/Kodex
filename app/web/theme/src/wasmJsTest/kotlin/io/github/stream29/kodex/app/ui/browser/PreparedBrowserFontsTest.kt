@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    org.jetbrains.compose.resources.ExperimentalResourceApi::class,
)

package io.github.stream29.kodex.app.ui.browser

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.text.Paragraph
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.platform.FontLoadResult
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.browser.resources.Res
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Data
import org.jetbrains.skia.FontMgrWithFallback
import org.jetbrains.skia.Point
import org.jetbrains.skia.paragraph.TypefaceFontProviderWithFallback
import org.jetbrains.skia.shaper.RunHandler
import org.jetbrains.skia.shaper.RunInfo
import org.jetbrains.skia.shaper.Shaper
import org.jetbrains.skia.shaper.ShapingOptions
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.jetbrains.skia.Font as SkFont
import org.jetbrains.skia.Typeface as SkTypeface

private var cachedPackagedBuffers: Map<StartupFontKind, ValidatedFontBuffer>? = null

private suspend fun loadPackagedStartupBuffers(): Map<StartupFontKind, ValidatedFontBuffer> {
    cachedPackagedBuffers?.let { return it }
    awaitSkiko.await<JsAny?>()
    val result = LinkedHashMap<StartupFontKind, ValidatedFontBuffer>(3)
    for (kind in StartupFontKind.entries) {
        val url = resolveDomResourceUriJs(Res.getUri(kind.resourcePath))
        val buffer = fetchRawArrayBufferJs(url).await<JsAny>()
        val length = arrayBufferByteLengthJs(buffer)
        assertTrue(length > 0, "Expected non-empty packaged font for ${kind.resourcePath}")
        result[kind] = ValidatedFontBuffer(
            buffer = buffer,
            byteLength = length,
            digest = "packaged-${kind.name.lowercase()}-$length",
        )
    }
    cachedPackagedBuffers = result
    return result
}

val preparedBrowserFontsTest by testSuite {
    test("parseFace block-copy survives Data.close and Skiko linear memory growth") {
        withContext(Dispatchers.Default) {
            val buffers = loadPackagedStartupBuffers()
            val scBuf = buffers.getValue(StartupFontKind.SC)
            val monoRegBuf = buffers.getValue(StartupFontKind.MONO_REGULAR)
            val monoBoldBuf = buffers.getValue(StartupFontKind.MONO_BOLD)

            assertFailsWith<IllegalArgumentException> {
                parseFace(scBuf.buffer, 0)
            }
            assertFailsWith<Throwable> {
                parseFace(emptyJsObjectJs(), 16)
            }

            val fontSet = PreparedBrowserFontSet.build(
                sc = scBuf,
                monoRegularBuffer = monoRegBuf,
                monoBoldBuffer = monoBoldBuf,
            )
            val growthHolders = mutableListOf<Data>()
            try {
                val initialMemBytes = skikoMemoryByteLengthJs(loadedWasm)
                assertTrue(initialMemBytes > 0, "Skiko linear memory must be initialized after awaitSkiko.")

                // Allocate multiple large Data slabs simultaneously to exercise Skiko heap growth.
                repeat(8) {
                    growthHolders += Data.makeUninitialized(4 * 1024 * 1024)
                }
                val afterGrowMemBytes = skikoMemoryByteLengthJs(loadedWasm)
                assertTrue(
                    afterGrowMemBytes >= initialMemBytes,
                    "Skiko linear memory must remain valid after large allocations ($initialMemBytes -> $afterGrowMemBytes).",
                )

                // A fresh parseFace call after heap growth must still read the current memory.buffer.
                val postGrowMono = parseFace(monoRegBuf.buffer, monoRegBuf.byteLength)
                try {
                    assertTrue(postGrowMono.getUTF32Glyph('A'.code) > 0)
                } finally {
                    postGrowMono.close()
                }

                // Previously parsed faces (whose Data wrappers were already closed) must still shape & paint.
                val resolver = createFontFamilyResolver()
                fontSet.registerWith(resolver)
                for (face in fontSet.scFaces) {
                    for (ch in "你好世界A") {
                        assertTrue(
                            face.getUTF32Glyph(ch.code) > 0,
                            "SC face lost glyph '$ch' after Data.close() and memory growth.",
                        )
                    }
                }
                val paragraph = layoutParagraph("你好世界A", fontSet.sansFamily, FontWeight.Normal, resolver)
                val pixels = rasterizeParagraph(paragraph, 160, 48)
                assertTrue(countLitPixels(pixels, 0, 160) > 0, "Paragraph must paint ink after Data.close() and grow.")
            } finally {
                for (slab in growthHolders.asReversed()) {
                    slab.close()
                }
                fontSet.close()
            }
        }
    }

    test("four SC wght clones, CSS weight matching, identity-tracked ownership, and shared aliases hold") {
        withContext(Dispatchers.Default) {
            val buffers = loadPackagedStartupBuffers()
            val fontSet = PreparedBrowserFontSet.build(
                sc = buffers.getValue(StartupFontKind.SC),
                monoRegularBuffer = buffers.getValue(StartupFontKind.MONO_REGULAR),
                monoBoldBuffer = buffers.getValue(StartupFontKind.MONO_BOLD),
            )
            try {
                // 4 SC clones + 2 Mono faces = 6 unique owned wrappers; Mono Bold is shared across 500/600/700.
                assertEquals(4, fontSet.scFaces.size)
                assertEquals(6, fontSet.uniqueOwnedFaces.size)
                assertEquals(6, fontSet.uniqueOwnedFaces.map { it.uniqueId }.distinct().size)

                val expectedWeights = listOf(400, 500, 600, 700)
                for ((weight, face) in expectedWeights.zip(fontSet.scFaces)) {
                    // Compatible with nullable Typeface.variations: assert wght value when variations are reported.
                    val variations = face.variations
                    if (variations != null && variations.isNotEmpty()) {
                        val wght = readFaceWghtAxis(face)
                        assertNotNull(wght, "Expected wght variation on SC clone $weight")
                        assertTrue(abs(wght - weight.toFloat()) <= 0.5f, "Expected wght=$weight, got $wght")
                    }
                    for (ch in "你好世界A") {
                        assertTrue(face.getUTF32Glyph(ch.code) > 0, "SC $weight missing glyph '$ch'")
                    }
                }

                // CSS weight matching onto the 4 prepared slots and pre-allocated read-only lists.
                assertEquals(0, matchPreparedWeightSlot(FontWeight(100)))
                assertEquals(0, matchPreparedWeightSlot(FontWeight(300)))
                assertEquals(0, matchPreparedWeightSlot(FontWeight(400)))
                assertEquals(1, matchPreparedWeightSlot(FontWeight(450)))
                assertEquals(1, matchPreparedWeightSlot(FontWeight(500)))
                assertEquals(2, matchPreparedWeightSlot(FontWeight(550)))
                assertEquals(2, matchPreparedWeightSlot(FontWeight(600)))
                assertEquals(3, matchPreparedWeightSlot(FontWeight(650)))
                assertEquals(3, matchPreparedWeightSlot(FontWeight(700)))
                assertEquals(3, matchPreparedWeightSlot(FontWeight(900)))

                for (weight in PreparedBrowserWeights) {
                    val sansNormal = fontSet.preparedSans.faces(weight, FontStyle.Normal)
                    val sansItalic = fontSet.preparedSans.faces(weight, FontStyle.Italic)
                    assertSame(sansNormal, sansItalic, "Prepared sans face table must be pre-allocated.")

                    val monoNormal = fontSet.preparedMono.faces(weight, FontStyle.Normal)
                    val monoItalic = fontSet.preparedMono.faces(weight, FontStyle.Italic)
                    assertSame(monoNormal, monoItalic, "Prepared mono face table must be pre-allocated.")

                    assertEquals(1, sansNormal.size)
                    assertEquals(2, monoNormal.size)
                    // Within one owner, SC shares the exact same alias and SkTypeface across sans and mono.
                    assertEquals(sansNormal.single().first, monoNormal.last().first)
                    assertSame(sansNormal.single().second, monoNormal.last().second)
                }

                // Mono Bold shares one alias and one wrapper instance across 500, 600, and 700.
                val mono400 = fontSet.preparedMono.faces(FontWeight.Normal, FontStyle.Normal).first()
                val mono500 = fontSet.preparedMono.faces(FontWeight.Medium, FontStyle.Normal).first()
                val mono600 = fontSet.preparedMono.faces(FontWeight.SemiBold, FontStyle.Normal).first()
                val mono700 = fontSet.preparedMono.faces(FontWeight.Bold, FontStyle.Normal).first()
                assertNotEquals(mono400.first, mono700.first)
                assertEquals(mono500.first, mono700.first)
                assertEquals(mono600.first, mono700.first)
                assertSame(fontSet.monoRegular, mono400.second)
                assertSame(fontSet.monoBold, mono500.second)
                assertSame(fontSet.monoBold, mono600.second)
                assertSame(fontSet.monoBold, mono700.second)
            } finally {
                fontSet.close()
            }
            assertTrue(fontSet.closed)
            assertTrue(fontSet.uniqueOwnedFaces.all { it.isClosed })
            // Double-close must be an idempotent no-op.
            fontSet.close()
        }
    }

    test("mixed Mono and SC shaping selects real per-run faces, glyphs, widths, pixels, and typography roles") {
        withContext(Dispatchers.Default) {
            val buffers = loadPackagedStartupBuffers()
            val fontSet = PreparedBrowserFontSet.build(
                sc = buffers.getValue(StartupFontKind.SC),
                monoRegularBuffer = buffers.getValue(StartupFontKind.MONO_REGULAR),
                monoBoldBuffer = buffers.getValue(StartupFontKind.MONO_BOLD),
            )
            try {
                val monoGlyphA = fontSet.monoRegular.getUTF32Glyph('A'.code)
                val monoGlyphCjk = fontSet.monoRegular.getUTF32Glyph('中'.code)
                val scGlyphCjk = fontSet.scFaces[0].getUTF32Glyph('中'.code)
                assertTrue(monoGlyphA > 0, "JetBrains Mono must contain ASCII 'A'.")
                assertEquals(0.toShort(), monoGlyphCjk, "JetBrains Mono must lack '中' so SC fallback runs.")
                assertTrue(scGlyphCjk > 0, "Noto Sans SC must contain '中'.")

                val resolver = createFontFamilyResolver()
                fontSet.registerWith(resolver)

                val resolvedMonoNormal = resolver.resolve(
                    fontSet.monoFamily,
                    FontWeight.Normal,
                    FontStyle.Normal,
                    FontSynthesis.All,
                ).value as FontLoadResult
                assertEquals(
                    fontSet.preparedMono.faces(FontWeight.Normal, FontStyle.Normal).map { it.first },
                    resolvedMonoNormal.aliases,
                )

                // Prove real mixed-script shaping runs (not just aliases or .first()).
                val runs = shapeRuns(
                    text = "A中",
                    primaryFace = requireNotNull(resolvedMonoNormal.typeface),
                    faces = fontSet.preparedMono.faces(FontWeight.Normal, FontStyle.Normal),
                    fontSize = 20f,
                )
                assertEquals(2, runs.size, "Mixed script 'A中' must split into two distinct shaping runs: $runs")
                assertEquals(0, runs[0].rangeBegin)
                assertEquals(1, runs[0].rangeSize)
                assertEquals(fontSet.monoRegular.uniqueId, runs[0].typefaceUniqueId)
                assertEquals(listOf(monoGlyphA), runs[0].glyphs)
                assertEquals(1, runs[1].rangeBegin)
                assertEquals(3, runs[1].rangeSize)
                assertEquals(fontSet.scFaces[0].uniqueId, runs[1].typefaceUniqueId)
                assertEquals(listOf(scGlyphCjk), runs[1].glyphs)

                // Verify monospace Latin width parity vs proportional Sans width difference.
                val monoLatin = layoutParagraph("iW", fontSet.monoFamily, FontWeight.Normal, resolver)
                val sansLatin = layoutParagraph("iW", fontSet.sansFamily, FontWeight.Normal, resolver)
                val monoIWidth = monoLatin.getBoundingBox(0).width
                val monoWWidth = monoLatin.getBoundingBox(1).width
                assertTrue(
                    abs(monoIWidth - monoWWidth) <= 0.5f,
                    "Monospace 'i' ($monoIWidth) and 'W' ($monoWWidth) must have equal advance width.",
                )
                val sansIWidth = sansLatin.getBoundingBox(0).width
                val sansWWidth = sansLatin.getBoundingBox(1).width
                assertTrue(
                    sansWWidth > sansIWidth + 3f,
                    "Proportional Sans 'W' ($sansWWidth) must be strictly wider than 'i' ($sansIWidth).",
                )

                // Verify rasterized pixels across Normal and Bold weights in mixed script.
                val monoNormalPara = layoutParagraph("A中", fontSet.monoFamily, FontWeight.Normal, resolver)
                val monoBoldPara = layoutParagraph("A中", fontSet.monoFamily, FontWeight.Bold, resolver)
                val monoNormalImg = rasterizeParagraph(monoNormalPara, 120, 48)
                val monoBoldImg = rasterizeParagraph(monoBoldPara, 120, 48)
                val latinEndX = monoNormalPara.getBoundingBox(0).right.toInt().coerceAtLeast(1)
                val cjkEndX = monoNormalPara.getBoundingBox(1).right.toInt().coerceAtMost(120)
                assertTrue(countLitPixels(monoNormalImg, 0, latinEndX) > 0, "Mono 'A' must paint pixels.")
                assertTrue(countLitPixels(monoNormalImg, latinEndX, cjkEndX) > 0, "SC fallback '中' must paint pixels.")
                assertTrue(
                    countLitPixels(monoBoldImg, 0, 120) > countLitPixels(monoNormalImg, 0, 120),
                    "Bold mixed paragraph must paint more ink than Normal.",
                )

                // Verify typography roles & scene disposal order (close ImageComposeScene BEFORE fontSet).
                var capturedBodyLarge: TextStyle? = null
                var capturedLabelLarge: TextStyle? = null
                var capturedTitleSmall: TextStyle? = null
                var capturedMono: FontFamily? = null
                val scene = ImageComposeScene(320, 120, coroutineContext = Dispatchers.Unconfined) {
                    BrowserThemeScaffold(
                        state = BrowserFontState.Ready(fontSet.sansFamily, fontSet.monoFamily),
                        onRetry = {},
                    ) {
                        val typo = MaterialTheme.typography
                        val mono = browserMonospaceFontFamily()
                        SideEffect {
                            capturedBodyLarge = typo.bodyLarge
                            capturedLabelLarge = typo.labelLarge
                            capturedTitleSmall = typo.titleSmall
                            capturedMono = mono
                        }
                        Text("你好世界A", style = typo.bodyLarge)
                    }
                }
                try {
                    Snapshot.sendApplyNotifications()
                    val rendered = scene.render(16_666_667L)
                    val bitmap = Bitmap()
                    try {
                        bitmap.allocN32Pixels(rendered.width, rendered.height)
                        assertTrue(rendered.readPixels(bitmap))
                    } finally {
                        bitmap.close()
                        rendered.close()
                    }
                } finally {
                    scene.close()
                }
                val body = assertNotNull(capturedBodyLarge)
                assertEquals(14.sp, body.fontSize)
                assertEquals(21.sp, body.lineHeight)
                assertEquals(FontWeight.Normal, body.fontWeight)
                assertEquals(0.sp, body.letterSpacing)
                assertSame(fontSet.sansFamily, body.fontFamily)

                val label = assertNotNull(capturedLabelLarge)
                assertEquals(13.sp, label.fontSize)
                assertEquals(18.sp, label.lineHeight)
                assertEquals(FontWeight.Medium, label.fontWeight)
                assertEquals(0.sp, label.letterSpacing)

                val title = assertNotNull(capturedTitleSmall)
                assertEquals(14.sp, title.fontSize)
                assertEquals(20.sp, title.lineHeight)
                assertEquals(FontWeight.SemiBold, title.fontWeight)
                assertEquals(0.sp, title.letterSpacing)

                assertSame(fontSet.monoFamily, capturedMono)
            } finally {
                fontSet.close()
            }
        }
    }

    test("monotonic owner instance ID prevents FontCache.registered alias collision on a surviving resolver") {
        withContext(Dispatchers.Default) {
            awaitSkiko.await<JsAny?>()
            val survivingResolver = createFontFamilyResolver()
            val sharedDigest = "0123456789abcdef"

            val narrowBytes = buildMinimalTtf(
                familyName = "OwnerOneFont",
                weightClass = 400,
                glyphs = mapOf('A'.code to GlyphSpec(advance = 500, x0 = 60, y0 = 0, x1 = 440, y1 = 700)),
            )
            val wideBytes = buildMinimalTtf(
                familyName = "OwnerTwoFont",
                weightClass = 400,
                glyphs = mapOf('A'.code to GlyphSpec(advance = 1100, x0 = 50, y0 = 0, x1 = 1050, y1 = 700)),
            )
            val narrowBuf = ValidatedFontBuffer(byteArrayToArrayBufferJs(narrowBytes), narrowBytes.size, sharedDigest)
            val wideBuf = ValidatedFontBuffer(byteArrayToArrayBufferJs(wideBytes), wideBytes.size, sharedDigest)

            val owner1 = PreparedBrowserFontSet.build(
                sc = narrowBuf,
                monoRegularBuffer = narrowBuf,
                monoBoldBuffer = narrowBuf,
                requiredSansSampleText = "A",
                requiredMonoSampleText = "A",
            )
            val owner1Alias = owner1.preparedSans.faces(FontWeight.Normal, FontStyle.Normal).single().first
            try {
                owner1.registerWith(survivingResolver)
                val p1 = layoutParagraph("A", owner1.sansFamily, FontWeight.Normal, survivingResolver)
                assertTrue(abs(p1.maxIntrinsicWidth - 10f) <= 0.75f, "Owner 1 narrow 'A' expected ~10px, got ${p1.maxIntrinsicWidth}")
            } finally {
                owner1.close()
            }

            // Rebuild owner #2 with the exact same digest tag on the SAME surviving FontFamily.Resolver.
            val owner2 = PreparedBrowserFontSet.build(
                sc = wideBuf,
                monoRegularBuffer = wideBuf,
                monoBoldBuffer = wideBuf,
                requiredSansSampleText = "A",
                requiredMonoSampleText = "A",
            )
            try {
                val owner2Alias = owner2.preparedSans.faces(FontWeight.Normal, FontStyle.Normal).single().first
                assertTrue(owner2.ownerId > owner1.ownerId, "Owner IDs must be strictly monotonic.")
                assertNotEquals(owner1Alias, owner2Alias, "Aliases must differ across owners even with identical digests.")

                owner2.registerWith(survivingResolver)
                val p2 = layoutParagraph("A", owner2.sansFamily, FontWeight.Normal, survivingResolver)
                assertTrue(abs(p2.maxIntrinsicWidth - 22f) <= 0.75f, "Owner 2 wide 'A' expected ~22px, got ${p2.maxIntrinsicWidth}")
                assertTrue(countLitPixels(rasterizeParagraph(p2, 60, 40), 0, 60) > 0)
            } finally {
                owner2.close()
            }
        }
    }

    test("state machine enforces 300ms visible wait clock, hot frame-0 sync hit, failure slot invalidation, single-flight retry, and cancellation") {
        // 1. Pure progress predicate truth table.
        val loading1 = BrowserFontState.Loading(1, 100L, 1_000L, "Loading…", progressVisible = false)
        assertFalse(shouldShowFontProgress(loading1, currentAttempt = 1, visibleElapsedMs = 0L, fontsReady = false))
        assertFalse(shouldShowFontProgress(loading1, currentAttempt = 1, visibleElapsedMs = 299L, fontsReady = false))
        assertTrue(shouldShowFontProgress(loading1, currentAttempt = 1, visibleElapsedMs = 300L, fontsReady = false))
        assertFalse(shouldShowFontProgress(loading1, currentAttempt = 2, visibleElapsedMs = 500L, fontsReady = false))
        assertFalse(shouldShowFontProgress(loading1, currentAttempt = 1, visibleElapsedMs = 500L, fontsReady = true))
        assertFalse(shouldShowFontProgress(BrowserFontState.Idle, 1, 500L, false))
        assertFalse(shouldShowFontProgress(BrowserFontState.Failed(1, IllegalStateException("x")), 1, 500L, false))
        assertFalse(shouldShowFontProgress(BrowserFontState.Cancelled(1), 1, 500L, false))

        // Prepare real minimal font set so buildFontSet / registerFontSet return genuine FontFamilies.
        withContext(Dispatchers.Default) {
            awaitSkiko.await<JsAny?>()
        }
        val tinyTtf = buildMinimalTtf(
            familyName = "StateMachineFont",
            weightClass = 400,
            glyphs = mapOf('A'.code to GlyphSpec(advance = 600, x0 = 50, y0 = 0, x1 = 550, y1 = 700)),
        )
        val tinyBuf = byteArrayToArrayBufferJs(tinyTtf)
        val resolver = createFontFamilyResolver()

        // 2. Synchronous hot-hit path: speculative preload already ready + Skiko ready -> Ready on frame 0, 0 progress frames.
        run {
            val domOps = FakeDomFontOps()
            val domCoordinator = DomFontCoordinator(domOps)
            var scHandedOffWhileComposeHeldCount = -1
            val platform = FakePlatformOps(tinyBuf, tinyTtf.size).apply {
                skikoReadySync = true
                speculativeReadyBuffers = StartupFontKind.entries.associateWith { kind ->
                    ValidatedFontBuffer(tinyBuf, tinyTtf.size, "spec-${kind.name}")
                }
            }
            lateinit var owner: DocumentBrowserFontOwner
            domOps.onScSchedule = { scHandedOffWhileComposeHeldCount = owner.validatedBufferCount }
            owner = DocumentBrowserFontOwner(
                ops = platform,
                domFonts = domCoordinator,
                buildFontSet = { sc, mr, mb ->
                    PreparedBrowserFontSet.build(sc, mr, mb, requiredSansSampleText = "A", requiredMonoSampleText = "A")
                },
            )
            try {
                val syncState = owner.tryCompleteSynchronously(resolver)
                assertTrue(syncState is BrowserFontState.Ready, "Ready speculative buffers must complete synchronously.")
                assertEquals(3, scHandedOffWhileComposeHeldCount, "SC buffer must be handed off to DOM BEFORE Compose clears references.")
                assertEquals(0, owner.validatedBufferCount, "Compose must release all raw startup buffers after DOM handoff.")
                assertEquals(1, domOps.scCalls)
                assertEquals(1, domOps.mathCalls)
            } finally {
                owner.closePublishedForShutdown()
            }
        }

        // 3. Delayed 300ms visible clock, partial-failure buffer reuse, auth slot invalidation, and single-flight retry.
        run {
            val dispatcher = StandardTestDispatcher()
            val scope = CoroutineScope(dispatcher + SupervisorJob())
            val domOps = FakeDomFontOps()
            val platform = FakePlatformOps(tinyBuf, tinyTtf.size)
            val gate = CompletableDeferred<Unit>()
            var failMonoBoldOnce = true
            platform.fetchHook = { kind ->
                if (kind == StartupFontKind.MONO_BOLD) {
                    gate.await()
                    if (failMonoBoldOnce) {
                        failMonoBoldOnce = false
                        throw IllegalStateException("Transient mono-bold failure")
                    }
                }
            }
            val owner = DocumentBrowserFontOwner(
                ops = platform,
                domFonts = DomFontCoordinator(domOps),
                progressDelayMs = 300L,
                buildFontSet = { sc, mr, mb ->
                    PreparedBrowserFontSet.build(sc, mr, mb, requiredSansSampleText = "A", requiredMonoSampleText = "A")
                },
            )
            try {
                val observed = mutableListOf<BrowserFontState>()
                val job1 = scope.launch {
                    owner.loadInto(resolver) { observed += it }
                }
                dispatcher.scheduler.runCurrent()
                val initial = observed.last() as BrowserFontState.Loading
                assertFalse(initial.progressVisible, "Progress must stay hidden at t_visible = 0ms.")
                assertFalse(owner.canStartRetry(), "Single-flight retry must be disallowed while loading.")

                dispatcher.scheduler.advanceTimeBy(299L)
                dispatcher.scheduler.runCurrent()
                assertFalse((observed.last() as BrowserFontState.Loading).progressVisible, "Progress must stay hidden at 299ms.")

                dispatcher.scheduler.advanceTimeBy(1L)
                dispatcher.scheduler.runCurrent()
                assertTrue((observed.last() as BrowserFontState.Loading).progressVisible, "Progress must appear at 300ms.")

                // Fail MonoBold -> auth slot invalidated, Failed emitted immediately, SC & MonoRegular stay validated.
                gate.complete(Unit)
                dispatcher.scheduler.runCurrent()
                assertTrue(job1.isCompleted, "Attempt 1 job must finish after failure.")
                assertTrue(observed.last() is BrowserFontState.Failed)
                assertEquals(1, platform.fontLoadFailedNotifications, "Font failure must invalidate unconsumed auth handoff slot.")
                assertEquals(2, owner.validatedBufferCount, "Validated SC & MonoRegular buffers must be retained for retry.")
                assertTrue(owner.canStartRetry(), "Retry must be allowed once Failed.")

                // Retry (attempt 2): SC & MonoRegular are reused (0 extra fetches), only MonoBold is fetched, timer resets!
                val observedRetry = mutableListOf<BrowserFontState>()
                val job2 = scope.launch {
                    owner.loadInto(resolver) { observedRetry += it }
                }
                dispatcher.scheduler.runCurrent()
                assertTrue(job2.isCompleted, "Attempt 2 retry job must finish.")
                assertTrue(observedRetry.last() is BrowserFontState.Ready)
                assertTrue(
                    observedRetry.filterIsInstance<BrowserFontState.Loading>().none { it.progressVisible },
                    "Fast retry (<300ms) must show zero progress frames.",
                )
                assertEquals(1, platform.fetchCount(StartupFontKind.SC), "SC buffer must be reused across retry.")
                assertEquals(1, platform.fetchCount(StartupFontKind.MONO_REGULAR), "MonoRegular must be reused across retry.")
                assertEquals(2, platform.fetchCount(StartupFontKind.MONO_BOLD), "Only failed MonoBold must be re-fetched.")
                assertEquals(0, owner.validatedBufferCount, "Compose buffers must be cleared after Ready & DOM handoff.")
            } finally {
                owner.closePublishedForShutdown()
                scope.coroutineContext[Job]?.cancel()
            }
        }

        // 4. Post-publish registration failure keeps the same published font set and aliases across Retry.
        run {
            val dispatcher = StandardTestDispatcher()
            val scope = CoroutineScope(dispatcher + SupervisorJob())
            val platform = FakePlatformOps(tinyBuf, tinyTtf.size)
            var buildCount = 0
            var failRegisterOnce = true
            val seenOwnerIds = mutableListOf<Long>()
            val owner = DocumentBrowserFontOwner(
                ops = platform,
                domFonts = DomFontCoordinator(FakeDomFontOps()),
                buildFontSet = { sc, mr, mb ->
                    buildCount++
                    PreparedBrowserFontSet.build(sc, mr, mb, requiredSansSampleText = "A", requiredMonoSampleText = "A")
                },
                registerFontSet = { set, res ->
                    seenOwnerIds += set.ownerId
                    if (failRegisterOnce) {
                        failRegisterOnce = false
                        throw IllegalStateException("Mid-registration failure")
                    }
                    set.registerWith(res)
                },
            )
            try {
                val firstStates = mutableListOf<BrowserFontState>()
                scope.launch { owner.loadInto(resolver) { firstStates += it } }
                dispatcher.scheduler.runCurrent()
                assertTrue(firstStates.last() is BrowserFontState.Failed)
                assertEquals(1, buildCount)
                assertNotNull(owner.publishedFontSet)
                assertFalse(owner.publishedFontSet!!.closed)

                val retryStates = mutableListOf<BrowserFontState>()
                scope.launch { owner.loadInto(resolver) { retryStates += it } }
                dispatcher.scheduler.runCurrent()
                assertTrue(retryStates.last() is BrowserFontState.Ready)
                assertEquals(1, buildCount, "Retry after post-publish registration failure must NOT rebuild faces.")
                assertEquals(2, seenOwnerIds.size)
                assertEquals(seenOwnerIds[0], seenOwnerIds[1], "Retry must reuse the exact same owner ID and aliases.")
            } finally {
                owner.closePublishedForShutdown()
                scope.coroutineContext[Job]?.cancel()
            }
        }

        // 5. Cancellation aborts controllers, cancels pending RAF, transitions to Cancelled (NEVER Failed), and does NOT invalidate auth.
        run {
            val dispatcher = StandardTestDispatcher()
            val scope = CoroutineScope(dispatcher + SupervisorJob())
            val platform = FakePlatformOps(tinyBuf, tinyTtf.size)
            val neverDone = CompletableDeferred<Unit>()
            platform.fetchHook = { neverDone.await() }
            val owner = DocumentBrowserFontOwner(
                ops = platform,
                domFonts = DomFontCoordinator(FakeDomFontOps()),
                buildFontSet = { sc, mr, mb ->
                    PreparedBrowserFontSet.build(sc, mr, mb, requiredSansSampleText = "A", requiredMonoSampleText = "A")
                },
            )
            try {
                val states = mutableListOf<BrowserFontState>()
                val job = scope.launch {
                    owner.loadInto(resolver) { states += it }
                }
                dispatcher.scheduler.runCurrent()
                assertTrue(states.last() is BrowserFontState.Loading)

                job.cancel()
                dispatcher.scheduler.runCurrent()
                assertTrue(job.isCompleted, "Cancelled font load job must complete.")
                assertTrue(states.last() is BrowserFontState.Cancelled, "Cancellation must end in Cancelled, not Failed.")
                assertEquals(0, platform.fontLoadFailedNotifications, "Cancellation must not invalidate auth handoff.")
                assertTrue(platform.abortedControllers > 0, "Cancellation must abort in-flight fetch controllers.")
            } finally {
                owner.closePublishedForShutdown()
                scope.coroutineContext[Job]?.cancel()
            }
        }
    }

    test("async DOM fonts load SC and Math independently, deduplicate by digest, handle null document.fonts, and dispatch kodex-dom-fonts-updated") {
        val tinyTtf = buildMinimalTtf(
            familyName = "DomCoordFont",
            weightClass = 400,
            glyphs = mapOf('A'.code to GlyphSpec(advance = 600, x0 = 50, y0 = 0, x1 = 550, y1 = 700)),
        )
        val tinyBuf = byteArrayToArrayBufferJs(tinyTtf)
        val mathSpec = ResolvedFontAssetSpec(
            logicalPath = "composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/noto_sans_math.ttf",
            url = "https://example.test/noto_sans_math.ttf",
            expectedBytes = 1024,
            strictBytes = false,
            digest = "math-digest-1",
            fromManifest = false,
        )

        // 1. Math failure must NOT block SC registration; SC deduplicates on (family, digest); failed Math can retry.
        val fakeOps = FakeDomFontOps(failMath = true)
        val coordinator = DomFontCoordinator(fakeOps)
        coordinator.scheduleScRegistration(tinyBuf, "sc-digest-1")
        coordinator.scheduleMathRegistration(mathSpec)
        assertEquals(DomFontFamilyState.Loaded("sc-digest-1"), coordinator.stateOf(DOM_SC_FONT_FAMILY))
        assertTrue(coordinator.stateOf(DOM_MATH_FONT_FAMILY) is DomFontFamilyState.Failed)
        assertNotNull(coordinator.diagnosticOf(DOM_MATH_FONT_FAMILY))

        // Duplicate SC registration with same digest is a no-op.
        coordinator.scheduleScRegistration(tinyBuf, "sc-digest-1")
        assertEquals(1, fakeOps.scCalls)

        // Explicit retry for failed Math succeeds once fault clears.
        fakeOps.failMath = false
        coordinator.scheduleMathRegistration(mathSpec)
        assertEquals(DomFontFamilyState.Loaded("math-digest-1"), coordinator.stateOf(DOM_MATH_FONT_FAMILY))
        assertNull(coordinator.diagnosticOf(DOM_MATH_FONT_FAMILY))
        assertEquals(2, fakeOps.mathCalls)

        // 2. Missing/unavailable document.fonts degrades cleanly without throwing.
        val unavailableOps = FakeDomFontOps(apiAvailable = false)
        val unavailableCoord = DomFontCoordinator(unavailableOps)
        unavailableCoord.scheduleScRegistration(tinyBuf, "sc-digest-1")
        unavailableCoord.scheduleMathRegistration(mathSpec)
        assertTrue(unavailableCoord.stateOf(DOM_SC_FONT_FAMILY) is DomFontFamilyState.Failed)
        assertTrue(unavailableCoord.stateOf(DOM_MATH_FONT_FAMILY) is DomFontFamilyState.Failed)

        // 3. Real browser FontFace registration dispatches window 'kodex-dom-fonts-updated' event.
        withContext(Dispatchers.Default) {
            val probeFamily = "Kodex Browser Probe SC"
            val eventReceived = CompletableDeferred<String>()
            val loadDone = CompletableDeferred<Unit>()
            val listenerHandle = addDomFontsUpdatedListenerJs { detailFamily ->
                if (detailFamily == probeFamily) {
                    eventReceived.complete(detailFamily)
                }
            }
            try {
                BrowserDomFontOps.loadAndAddFontFace(
                    family = probeFamily,
                    buffer = byteArrayToArrayBufferJs(tinyTtf),
                    weightDescriptor = "100 900",
                    digest = "probe-digest",
                    onSuccess = { loadDone.complete(Unit) },
                    onError = { err -> loadDone.completeExceptionally(IllegalStateException(err)) },
                )
                withTimeout(5_000) {
                    loadDone.await()
                    assertEquals(probeFamily, eventReceived.await())
                }
                assertTrue(BrowserDomFontOps.hasLoadedFontFamily(probeFamily))
            } finally {
                removeDomFontsUpdatedListenerJs(listenerHandle)
                removeDomFontFamilyJs(probeFamily)
            }
        }
    }
}

private class FakeDomFontOps(
    var apiAvailable: Boolean = true,
    var failSc: Boolean = false,
    var failMath: Boolean = false,
) : DomFontOps {
    var scCalls: Int = 0
    var mathCalls: Int = 0
    var onScSchedule: (() -> Unit)? = null

    override fun isDomFontApiAvailable(): Boolean = apiAvailable
    override fun hasLoadedFontFamily(family: String): Boolean = false

    override fun loadAndAddFontFace(
        family: String,
        buffer: JsAny,
        weightDescriptor: String?,
        digest: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        scCalls++
        onScSchedule?.invoke()
        if (failSc) onError("Simulated SC DOM failure") else onSuccess()
    }

    override fun fetchAndLoadFontFace(
        family: String,
        url: String,
        expectedBytes: Int,
        strictBytes: Boolean,
        digest: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        mathCalls++
        if (failMath) onError("Simulated Math DOM failure") else onSuccess()
    }
}

private class FakePlatformOps(
    private val defaultBuffer: JsAny,
    private val defaultBytes: Int,
) : BrowserFontPlatformOps {
    var skikoReadySync: Boolean = false
    var speculativeReadyBuffers: Map<StartupFontKind, ValidatedFontBuffer>? = null
    var fetchHook: (suspend (StartupFontKind) -> Unit)? = null
    var fontLoadFailedNotifications: Int = 0
    var abortedControllers: Int = 0
    private val fetchCounts: MutableMap<StartupFontKind, Int> = mutableMapOf()
    private var nextFrameId: Int = 0

    fun fetchCount(kind: StartupFontKind): Int = fetchCounts[kind] ?: 0

    override fun resolveStartupSpec(kind: StartupFontKind): ResolvedFontAssetSpec = ResolvedFontAssetSpec(
        logicalPath = kind.logicalPath,
        url = "https://example.test/${kind.resourcePath}",
        expectedBytes = defaultBytes,
        strictBytes = false,
        digest = "fake-${kind.name.lowercase()}",
        fromManifest = false,
    )

    override fun resolveMathSpec(): ResolvedFontAssetSpec = ResolvedFontAssetSpec(
        logicalPath = "composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/noto_sans_math.ttf",
        url = "https://example.test/font/noto_sans_math.ttf",
        expectedBytes = defaultBytes,
        strictBytes = false,
        digest = "fake-math",
        fromManifest = false,
    )

    override fun isSkikoReadySync(): Boolean = skikoReadySync

    override suspend fun awaitSkikoReady() {
        skikoReadySync = true
    }

    override fun takeSpeculativeStartupFonts(
        specs: Map<StartupFontKind, ResolvedFontAssetSpec>,
    ): SpeculativeStartupFontsSlot? {
        val ready = speculativeReadyBuffers ?: return null
        speculativeReadyBuffers = null
        return SpeculativeStartupFontsSlot(ready = true, buffers = ready, promise = null)
    }

    override suspend fun awaitSpeculativeStartupFonts(
        promise: Promise<JsAny?>,
        specs: Map<StartupFontKind, ResolvedFontAssetSpec>,
    ): Map<StartupFontKind, ValidatedFontBuffer>? = null

    override suspend fun fetchStartupFont(
        spec: ResolvedFontAssetSpec,
        cacheReload: Boolean,
        registerController: (JsAny) -> Unit,
        onReceivedBytes: (Int) -> Unit,
    ): ValidatedFontBuffer {
        val kind = StartupFontKind.entries.first { it.logicalPath == spec.logicalPath }
        fetchCounts[kind] = (fetchCounts[kind] ?: 0) + 1
        val ctrl = emptyJsObjectJs()
        registerController(ctrl)
        try {
            fetchHook?.invoke(kind)
            onReceivedBytes(defaultBytes)
            return ValidatedFontBuffer(defaultBuffer, defaultBytes, spec.digest)
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
    }

    override fun abortController(controller: JsAny) {
        abortedControllers++
    }

    override fun donateStartupFontBuffer(logicalPath: String, buffer: JsAny) = Unit

    override suspend fun repairAsset(logicalPath: String): AssetRepairOutcome =
        AssetRepairOutcome(ok = false, repaired = false, reloadDirect = false, reason = "fake")

    override fun notifyFontLoadFailed() {
        fontLoadFailedNotifications++
    }

    override fun scheduleFrame(callback: () -> Unit): Int = ++nextFrameId

    override fun cancelFrame(id: Int) = Unit
}

private data class ShapedRun(
    val rangeBegin: Int,
    val rangeSize: Int,
    val typefaceUniqueId: Int?,
    val glyphs: List<Short>,
)

private fun shapeRuns(
    text: String,
    primaryFace: SkTypeface,
    faces: List<Pair<String, SkTypeface>>,
    fontSize: Float,
): List<ShapedRun> {
    val provider = TypefaceFontProviderWithFallback()
    for ((alias, face) in faces) {
        provider.registerTypeface(face, alias)
    }
    val fallbackMgr = FontMgrWithFallback(provider)
    val shaper = Shaper.make(fallbackMgr)
    val font = SkFont(primaryFace, fontSize)
    val collected = mutableListOf<ShapedRun>()
    try {
        val handler = object : RunHandler {
            override fun beginLine() = Unit
            override fun runInfo(info: RunInfo?) = Unit
            override fun commitRunInfo() = Unit
            override fun runOffset(info: RunInfo?): Point = Point(0f, 0f)
            override fun commitRun(
                info: RunInfo?,
                glyphs: ShortArray?,
                positions: Array<Point?>?,
                clusters: IntArray?,
            ) {
                val run = requireNotNull(info)
                val runFont = run.font
                val typefaceId = try {
                    val tf = runFont.typeface
                    try {
                        tf?.uniqueId
                    } finally {
                        tf?.close()
                    }
                } finally {
                    runFont.close()
                }
                collected += ShapedRun(
                    rangeBegin = run.rangeBegin,
                    rangeSize = run.rangeSize,
                    typefaceUniqueId = typefaceId,
                    glyphs = glyphs?.toList().orEmpty(),
                )
            }

            override fun commitLine() = Unit
        }
        shaper.shape(text, font, ShapingOptions.DEFAULT.withFontMgr(fallbackMgr), 400f, handler)
    } finally {
        font.close()
        shaper.close()
        fallbackMgr.close()
        provider.close()
    }
    return collected
}

private fun layoutParagraph(
    text: String,
    fontFamily: FontFamily,
    fontWeight: FontWeight,
    resolver: FontFamily.Resolver,
): Paragraph = Paragraph(
    text = text,
    style = TextStyle(
        fontFamily = fontFamily,
        fontWeight = fontWeight,
        fontSize = 20.sp,
    ),
    constraints = Constraints(maxWidth = 400),
    density = Density(1f),
    fontFamilyResolver = resolver,
)

private fun rasterizeParagraph(paragraph: Paragraph, width: Int, height: Int): ImageBitmap {
    val image = ImageBitmap(width, height)
    val canvas = Canvas(image)
    paragraph.paint(canvas, color = Color.Black)
    return image
}

private fun countLitPixels(image: ImageBitmap, startX: Int, endX: Int): Int {
    val pixels = image.toPixelMap()
    val fromX = startX.coerceIn(0, pixels.width)
    val toX = endX.coerceIn(fromX, pixels.width)
    var count = 0
    for (y in 0 until pixels.height) {
        for (x in fromX until toX) {
            if (pixels[x, y].alpha > 0f) count++
        }
    }
    return count
}

private data class GlyphSpec(
    val advance: Int,
    val x0: Int,
    val y0: Int,
    val x1: Int,
    val y1: Int,
)

private class BigEndianBuffer {
    private var data = ByteArray(256)
    var size: Int = 0
        private set

    private fun ensure(extra: Int) {
        if (size + extra <= data.size) return
        var next = data.size
        while (next < size + extra) next *= 2
        data = data.copyOf(next)
    }

    fun writeByte(v: Int) {
        ensure(1)
        data[size++] = (v and 0xFF).toByte()
    }

    fun writeBytes(bytes: ByteArray) {
        ensure(bytes.size)
        bytes.copyInto(data, size)
        size += bytes.size
    }

    fun writeU16(v: Int) {
        ensure(2)
        data[size++] = ((v ushr 8) and 0xFF).toByte()
        data[size++] = (v and 0xFF).toByte()
    }

    fun writeI16(v: Int) = writeU16(v)

    fun writeU32(v: Long) {
        ensure(4)
        data[size++] = ((v ushr 24) and 0xFF).toByte()
        data[size++] = ((v ushr 16) and 0xFF).toByte()
        data[size++] = ((v ushr 8) and 0xFF).toByte()
        data[size++] = (v and 0xFF).toByte()
    }

    fun writeI64(v: Long) {
        writeU32(v ushr 32)
        writeU32(v and 0xFFFFFFFFL)
    }

    fun writeAscii(text: String) {
        for (c in text) writeByte(c.code)
    }

    fun pad4() {
        while (size % 4 != 0) writeByte(0)
    }

    fun toByteArray(): ByteArray = data.copyOf(size)
}

private fun sfntChecksum(bytes: ByteArray): Long {
    var total = 0u
    var offset = 0
    while (offset < bytes.size) {
        val b0 = (bytes[offset].toInt() and 0xFF) shl 24
        val b1 = if (offset + 1 < bytes.size) (bytes[offset + 1].toInt() and 0xFF) shl 16 else 0
        val b2 = if (offset + 2 < bytes.size) (bytes[offset + 2].toInt() and 0xFF) shl 8 else 0
        val b3 = if (offset + 3 < bytes.size) (bytes[offset + 3].toInt() and 0xFF) else 0
        total += (b0 or b1 or b2 or b3).toUInt()
        offset += 4
    }
    return total.toLong() and 0xFFFFFFFFL
}

private fun floorLog2(n: Int): Int {
    var power = 1
    var log = 0
    while (power * 2 <= n) {
        power *= 2
        log++
    }
    return log
}

private fun buildMinimalTtf(
    familyName: String,
    weightClass: Int,
    glyphs: Map<Int, GlyphSpec>,
): ByteArray {
    val sortedItems = glyphs.entries.sortedBy { it.key }
    val allSpecs = buildList {
        add(GlyphSpec(advance = 400, x0 = 40, y0 = 0, x1 = 360, y1 = 400))
        for (entry in sortedItems) add(entry.value)
    }
    val numGlyphs = allSpecs.size

    val glyfBuf = BigEndianBuffer()
    val locaOffsets = mutableListOf<Int>()
    for (spec in allSpecs) {
        locaOffsets += glyfBuf.size
        glyfBuf.writeI16(1)
        glyfBuf.writeI16(spec.x0)
        glyfBuf.writeI16(spec.y0)
        glyfBuf.writeI16(spec.x1)
        glyfBuf.writeI16(spec.y1)
        glyfBuf.writeU16(3)
        glyfBuf.writeU16(0)
        repeat(4) { glyfBuf.writeByte(0x01) }
        glyfBuf.writeI16(spec.x0)
        glyfBuf.writeI16(0)
        glyfBuf.writeI16(spec.x1 - spec.x0)
        glyfBuf.writeI16(0)
        glyfBuf.writeI16(spec.y0)
        glyfBuf.writeI16(spec.y1 - spec.y0)
        glyfBuf.writeI16(0)
        glyfBuf.writeI16(-(spec.y1 - spec.y0))
        glyfBuf.pad4()
    }
    locaOffsets += glyfBuf.size
    val glyf = glyfBuf.toByteArray()
    val loca = BigEndianBuffer().apply {
        for (offset in locaOffsets) writeU32(offset.toLong())
    }.toByteArray()

    val hmtx = BigEndianBuffer().apply {
        for (spec in allSpecs) {
            writeU16(spec.advance)
            writeI16(spec.x0)
        }
    }.toByteArray()

    val segCount = sortedItems.size + 1
    val segCountX2 = segCount * 2
    val cmapEntrySelector = floorLog2(segCount)
    val cmapSearchRange = (1 shl cmapEntrySelector) * 2
    val cmapRangeShift = segCountX2 - cmapSearchRange
    val fmt4 = BigEndianBuffer().apply {
        writeU16(4)
        writeU16(0)
        writeU16(0)
        writeU16(segCountX2)
        writeU16(cmapSearchRange)
        writeU16(cmapEntrySelector)
        writeU16(cmapRangeShift)
        for (entry in sortedItems) writeU16(entry.key)
        writeU16(0xFFFF)
        writeU16(0)
        for (entry in sortedItems) writeU16(entry.key)
        writeU16(0xFFFF)
        for ((index, entry) in sortedItems.withIndex()) {
            val glyphId = index + 1
            writeI16((glyphId - entry.key) and 0xFFFF)
        }
        writeI16(1)
        repeat(segCount) { writeU16(0) }
    }.toByteArray()
    fmt4[2] = ((fmt4.size ushr 8) and 0xFF).toByte()
    fmt4[3] = (fmt4.size and 0xFF).toByte()

    val cmap = BigEndianBuffer().apply {
        writeU16(0)
        writeU16(1)
        writeU16(3)
        writeU16(1)
        writeU32(12)
        writeBytes(fmt4)
    }.toByteArray()

    val maxAdvance = allSpecs.maxOf { it.advance }
    val xMax = allSpecs.maxOf { it.x1 }
    val yMax = allSpecs.maxOf { it.y1 }

    val head = BigEndianBuffer().apply {
        writeU32(0x00010000)
        writeU32(0x00010000)
        writeU32(0)
        writeU32(0x5F0F3CF5)
        writeU16(0x000B)
        writeU16(1000)
        writeI64(0)
        writeI64(0)
        writeI16(0)
        writeI16(0)
        writeI16(xMax)
        writeI16(yMax)
        writeU16(if (weightClass >= 700) 1 else 0)
        writeU16(8)
        writeI16(2)
        writeI16(1)
        writeI16(0)
    }.toByteArray()

    val hhea = BigEndianBuffer().apply {
        writeU32(0x00010000)
        writeI16(850)
        writeI16(-150)
        writeI16(0)
        writeU16(maxAdvance)
        writeI16(0)
        writeI16(0)
        writeI16(xMax)
        writeI16(1)
        writeI16(0)
        writeI16(0)
        repeat(4) { writeI16(0) }
        writeI16(0)
        writeU16(numGlyphs)
    }.toByteArray()

    val maxp = BigEndianBuffer().apply {
        writeU32(0x00010000)
        writeU16(numGlyphs)
        writeU16(4)
        writeU16(1)
        writeU16(0)
        writeU16(0)
        writeU16(2)
        writeU16(0)
        writeU16(0)
        writeU16(0)
        writeU16(0)
        writeU16(0)
        writeU16(0)
        writeU16(0)
        writeU16(0)
    }.toByteArray()

    val os2 = BigEndianBuffer().apply {
        writeU16(4)
        writeI16(maxAdvance)
        writeU16(weightClass)
        writeU16(5)
        writeU16(0)
        writeI16(650)
        writeI16(600)
        writeI16(0)
        writeI16(75)
        writeI16(650)
        writeI16(600)
        writeI16(0)
        writeI16(350)
        writeI16(50)
        writeI16(300)
        writeI16(0)
        repeat(10) { writeByte(0) }
        repeat(4) { writeU32(0) }
        writeAscii("KDXT")
        writeU16(if (weightClass >= 700) 0x0020 else 0x0040)
        writeU16(sortedItems.firstOrNull()?.key ?: 0x20)
        writeU16(sortedItems.lastOrNull()?.key ?: 0x20)
        writeI16(850)
        writeI16(-150)
        writeI16(0)
        writeU16(850)
        writeU16(150)
        writeU32(1)
        writeU32(0)
        writeI16(500)
        writeI16(700)
        writeU16(0)
        writeU16(0x20)
        writeU16(1)
    }.toByteArray()

    val post = BigEndianBuffer().apply {
        writeU32(0x00030000)
        writeU32(0)
        writeI16(-100)
        writeI16(50)
        writeU32(0)
        repeat(4) { writeU32(0) }
    }.toByteArray()

    val styleName = if (weightClass >= 700) "Bold" else "Regular"
    val nameEntries = listOf(
        1 to familyName,
        2 to styleName,
        4 to "$familyName $styleName",
        6 to "$familyName-$styleName",
    )
    val encodedStrings = nameEntries.map { (id, text) ->
        val utf16Be = ByteArray(text.length * 2)
        for (i in text.indices) {
            val code = text[i].code
            utf16Be[i * 2] = ((code ushr 8) and 0xFF).toByte()
            utf16Be[i * 2 + 1] = (code and 0xFF).toByte()
        }
        id to utf16Be
    }
    val nameHeaderSize = 6 + encodedStrings.size * 12
    val nameBuf = BigEndianBuffer().apply {
        writeU16(0)
        writeU16(encodedStrings.size)
        writeU16(nameHeaderSize)
        var strOffset = 0
        for ((id, bytes) in encodedStrings) {
            writeU16(3)
            writeU16(1)
            writeU16(0x0409)
            writeU16(id)
            writeU16(bytes.size)
            writeU16(strOffset)
            strOffset += bytes.size
        }
        for ((_, bytes) in encodedStrings) {
            writeBytes(bytes)
        }
    }.toByteArray()

    val tables = listOf(
        "OS/2" to os2,
        "cmap" to cmap,
        "glyf" to glyf,
        "head" to head,
        "hhea" to hhea,
        "hmtx" to hmtx,
        "loca" to loca,
        "maxp" to maxp,
        "name" to nameBuf,
        "post" to post,
    ).sortedBy { it.first }

    val numTables = tables.size
    val entrySelector = floorLog2(numTables)
    val searchRange = (1 shl entrySelector) * 16
    val rangeShift = numTables * 16 - searchRange

    val out = BigEndianBuffer()
    out.writeU32(0x00010000)
    out.writeU16(numTables)
    out.writeU16(searchRange)
    out.writeU16(entrySelector)
    out.writeU16(rangeShift)

    var dataOffset = 12 + numTables * 16
    var headOffset = -1
    for ((tag, bytes) in tables) {
        if (tag == "head") headOffset = dataOffset
        out.writeAscii(tag)
        out.writeU32(sfntChecksum(bytes))
        out.writeU32(dataOffset.toLong())
        out.writeU32(bytes.size.toLong())
        dataOffset += (bytes.size + 3) and 3.inv()
    }
    for ((_, bytes) in tables) {
        out.writeBytes(bytes)
        out.pad4()
    }
    val font = out.toByteArray()
    val adjustment = (0xB1B0AFBAL - sfntChecksum(font)) and 0xFFFFFFFFL
    font[headOffset + 8] = ((adjustment ushr 24) and 0xFF).toByte()
    font[headOffset + 9] = ((adjustment ushr 16) and 0xFF).toByte()
    font[headOffset + 10] = ((adjustment ushr 8) and 0xFF).toByte()
    font[headOffset + 11] = (adjustment and 0xFF).toByte()
    return font
}

private fun byteArrayToArrayBufferJs(bytes: ByteArray): JsAny {
    val array = allocUint8ArrayJs(bytes.size)
    for (i in bytes.indices) {
        setUint8Js(array, i, bytes[i].toInt() and 0xFF)
    }
    return uint8ArrayBufferJs(array)
}

@JsFun("(n) => new Uint8Array(n)")
private external fun allocUint8ArrayJs(n: Int): JsAny

@JsFun("(arr, i, v) => { arr[i] = v; }")
private external fun setUint8Js(arr: JsAny, i: Int, v: Int)

@JsFun("(arr) => arr.buffer")
private external fun uint8ArrayBufferJs(arr: JsAny): JsAny

@JsFun("() => ({})")
private external fun emptyJsObjectJs(): JsAny

@JsFun("""(url) => fetch(url).then((resp) => {
    if (!resp.ok) throw new Error(url + ": HTTP " + resp.status);
    return resp.arrayBuffer();
})""")
private external fun fetchRawArrayBufferJs(url: String): Promise<JsAny>

@JsFun("""(onFamily) => {
    const listener = (event) => {
        const fam = event?.detail?.family;
        if (typeof fam === "string") onFamily(fam);
    };
    window.addEventListener("kodex-dom-fonts-updated", listener);
    return listener;
}""")
private external fun addDomFontsUpdatedListenerJs(onFamily: (String) -> Unit): JsAny

@JsFun("""(listener) => {
    window.removeEventListener("kodex-dom-fonts-updated", listener);
}""")
private external fun removeDomFontsUpdatedListenerJs(listener: JsAny)

@JsFun("""(family) => {
    const fontSet = typeof document !== "undefined" ? document.fonts : null;
    if (!fontSet || typeof fontSet.delete !== "function") return;
    const normalized = family.replace(/^["']|["']$/g, "");
    for (const face of [...fontSet]) {
        const faceFamily = String(face?.family ?? "").replace(/^["']|["']$/g, "");
        if (faceFamily === normalized) fontSet.delete(face);
    }
}""")
private external fun removeDomFontFamilyJs(family: String)
