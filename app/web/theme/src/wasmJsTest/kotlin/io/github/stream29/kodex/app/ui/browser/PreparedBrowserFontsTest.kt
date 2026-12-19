@file:OptIn(
    org.jetbrains.compose.resources.ExperimentalResourceApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.browser

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.platform.FontLoadResult
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.browser.resources.Res
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import org.jetbrains.skia.Typeface as SkTypeface
import kotlin.js.JsAny
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

val preparedBrowserFontsTest by testSuite {
    test("weight slots, startup constants, input stacks, and browserTypography stay aligned") {
        assertEquals(330, MiSansRegularWeight)
        assertEquals(
            listOf(
                PreparedBrowserWeightSlot(FontWeight.Normal, 330, useBoldMono = false),
                PreparedBrowserWeightSlot(FontWeight.Medium, 380, useBoldMono = true),
                PreparedBrowserWeightSlot(FontWeight.SemiBold, 520, useBoldMono = true),
                PreparedBrowserWeightSlot(FontWeight.Bold, 630, useBoldMono = true),
            ),
            PreparedBrowserWeightSlots,
        )
        assertEquals(
            listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold),
            PreparedBrowserWeights,
        )
        assertEquals(0, matchPreparedWeightSlot(FontWeight(100)))
        assertEquals(0, matchPreparedWeightSlot(FontWeight(MiSansRegularWeight)))
        assertEquals(0, matchPreparedWeightSlot(FontWeight.Normal))
        assertEquals(1, matchPreparedWeightSlot(FontWeight(450)))
        assertEquals(1, matchPreparedWeightSlot(FontWeight.Medium))
        assertEquals(2, matchPreparedWeightSlot(FontWeight(550)))
        assertEquals(2, matchPreparedWeightSlot(FontWeight.SemiBold))
        assertEquals(3, matchPreparedWeightSlot(FontWeight(630)))
        assertEquals(3, matchPreparedWeightSlot(FontWeight.Bold))
        assertEquals(3, matchPreparedWeightSlot(FontWeight.Black))

        assertEquals("font/misans_vf.ttf", StartupFontKind.SC.resourcePath)
        assertTrue(StartupFontKind.SC.logicalPath.endsWith("font/misans_vf.ttf"))
        assertEquals(20_093_424, MISANS_VF_FALLBACK_BYTES)
        assertEquals(MISANS_VF_FALLBACK_BYTES, StartupFontKind.SC.fallbackBytes)
        assertEquals(
            MISANS_VF_FALLBACK_BYTES.toLong() + MONO_REGULAR_FALLBACK_BYTES.toLong() + MONO_BOLD_FALLBACK_BYTES.toLong(),
            TOTAL_STARTUP_FONT_FALLBACK_BYTES,
        )

        assertTrue(BrowserInputFontFamily.startsWith("'$DOM_SC_FONT_FAMILY', "))
        assertTrue(BrowserMonoInputFontFamily.startsWith("monospace, '$DOM_SC_REGULAR_FONT_FAMILY', "))
        assertTrue(browserMiSansLicenseUrl().endsWith("files/fonts/LICENSE-MiSans.txt"))
        for (stack in listOf(BrowserInputFontFamily, BrowserMonoInputFontFamily)) {
            assertTrue(stack.indexOf("Apple Color Emoji") < stack.indexOf("Kodex Emoji"))
            assertTrue(stack.indexOf("Kodex Browser Math") < stack.indexOf("Kodex Symbols"))
            assertTrue(stack.indexOf("Kodex Symbols'") < stack.indexOf("Kodex Symbols 2"))
        }

        val typography = browserTypography(FontFamily.SansSerif)
        val expectedLineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
            mode = LineHeightStyle.Mode.Fixed,
        )
        val roles = listOf(
            Triple(typography.displayLarge, 24.sp to 30.sp, FontWeight.SemiBold),
            Triple(typography.headlineLarge, 24.sp to 30.sp, FontWeight.SemiBold),
            Triple(typography.displayMedium, 22.sp to 27.5.sp, FontWeight.SemiBold),
            Triple(typography.headlineMedium, 22.sp to 27.5.sp, FontWeight.Medium),
            Triple(typography.displaySmall, 18.sp to 22.5.sp, FontWeight.SemiBold),
            Triple(typography.headlineSmall, 18.sp to 22.5.sp, FontWeight.SemiBold),
            Triple(typography.titleLarge, 16.sp to 20.sp, FontWeight.SemiBold),
            Triple(typography.titleMedium, 15.sp to 19.sp, FontWeight.SemiBold),
            Triple(typography.titleSmall, 14.sp to 17.5.sp, FontWeight.SemiBold),
            Triple(typography.bodyLarge, 14.sp to 19.sp, FontWeight.Normal),
            Triple(typography.bodyMedium, 13.sp to 17.5.sp, FontWeight.Normal),
            Triple(typography.bodySmall, 12.sp to 16.sp, FontWeight.Normal),
            Triple(typography.labelLarge, 13.sp to 17.5.sp, FontWeight.Medium),
            Triple(typography.labelMedium, 12.sp to 16.sp, FontWeight.Medium),
            Triple(typography.labelSmall, 11.sp to 15.sp, FontWeight.Medium),
        )
        for ((style, sizeAndLineHeight, weight) in roles) {
            assertEquals(FontFamily.SansSerif, style.fontFamily)
            assertEquals(sizeAndLineHeight.first, style.fontSize)
            assertEquals(sizeAndLineHeight.second, style.lineHeight)
            assertEquals(weight, style.fontWeight)
            assertEquals(0.sp, style.letterSpacing)
            assertEquals(expectedLineHeightStyle, style.lineHeightStyle)
        }
    }

    test("online PreparedBrowserFontSet maps semantic slots to MiSans wght axes, reads default instance, and registers") {
        awaitSkiko.await<JsAny?>()
        val scBytes = Res.readBytes(StartupFontKind.SC.resourcePath)
        val monoRegBytes = Res.readBytes(StartupFontKind.MONO_REGULAR.resourcePath)
        val monoBoldBytes = Res.readBytes(StartupFontKind.MONO_BOLD.resourcePath)
        assertEquals(MISANS_VF_FALLBACK_BYTES, scBytes.size)

        val fontSet = PreparedBrowserFontSet.build(
            sc = validatedBuffer(scBytes, "misansv4009"),
            monoRegularBuffer = validatedBuffer(monoRegBytes, "monoreg"),
            monoBoldBuffer = validatedBuffer(monoBoldBytes, "monobold"),
        )
        try {
            assertEquals(PreparedBrowserWeightSlots.size, fontSet.scFaces.size)
            for ((index, slot) in PreparedBrowserWeightSlots.withIndex()) {
                val face = fontSet.scFaces[index]
                assertTrue(face.variationAxes?.any { it.tag == "wght" } == true)
                val actualWght = assertNotNull(
                    readFaceWghtAxis(face),
                    "Expected readable wght axis for slot=${slot.semanticWeight.weight} (expected ${slot.miSansAxisWeight})",
                )
                assertTrue(
                    abs(actualWght - slot.miSansAxisWeight.toFloat()) <= 0.5f,
                    "Slot ${slot.semanticWeight.weight} expected wght=${slot.miSansAxisWeight}, got $actualWght",
                )

                val sansFaces = fontSet.preparedSans.faces(slot.semanticWeight, FontStyle.Normal)
                assertEquals(1, sansFaces.size)
                assertTrue(sansFaces.single().first.endsWith("-w${slot.semanticWeight.weight}"))
                assertSame(face, sansFaces.single().second)

                val monoFaces = fontSet.preparedMono.faces(slot.semanticWeight, FontStyle.Normal)
                assertEquals(2, monoFaces.size)
                val expectedMono = if (slot.useBoldMono) fontSet.monoBold else fontSet.monoRegular
                assertSame(expectedMono, monoFaces[0].second)
                assertSame(face, monoFaces[1].second)
            }

            val resolver = createFontFamilyResolver()
            fontSet.registerWith(resolver)
            for (slot in PreparedBrowserWeightSlots) {
                val resolvedSans = resolver.resolve(
                    fontFamily = fontSet.sansFamily,
                    fontWeight = slot.semanticWeight,
                    fontStyle = FontStyle.Normal,
                    fontSynthesis = FontSynthesis.All,
                ).value as? FontLoadResult
                assertNotNull(resolvedSans)
                assertEquals(
                    listOf(fontSet.preparedSans.faces(slot.semanticWeight, FontStyle.Normal).single().first),
                    resolvedSans.aliases,
                )
            }
        } finally {
            fontSet.close()
        }

        assertTrue(fontSet.closed)
        assertTrue(fontSet.uniqueOwnedFaces.all { it.isClosed })
        assertFailsWith<IllegalStateException> {
            fontSet.registerWith(createFontFamilyResolver())
        }
    }

    test("rejects static SC font, mismatched axis, missing glyph, and corrupt bytes with full cleanup") {
        awaitSkiko.await<JsAny?>()
        val scBytes = Res.readBytes(StartupFontKind.SC.resourcePath)
        val monoRegBytes = Res.readBytes(StartupFontKind.MONO_REGULAR.resourcePath)
        val monoBoldBytes = Res.readBytes(StartupFontKind.MONO_BOLD.resourcePath)

        // Static font without wght axis passed as SC must fail and release all parsed faces.
        val parsedForStaticTest = mutableListOf<SkTypeface>()
        val staticFailure = assertFailsWith<StartupFontParseException> {
            PreparedBrowserFontSet.build(
                sc = validatedBuffer(monoRegBytes, "wrongstatic"),
                monoRegularBuffer = validatedBuffer(monoRegBytes, "monoreg"),
                monoBoldBuffer = validatedBuffer(monoBoldBytes, "monobold"),
                parse = { buf, len -> parseFace(buf, len).also { parsedForStaticTest += it } },
            )
        }
        assertEquals(StartupFontKind.SC, staticFailure.kind)
        val staticMessage = assertNotNull(staticFailure.message)
        assertTrue(staticMessage.contains("slot=400"))
        assertTrue(staticMessage.contains("wght=330"))
        assertTrue(parsedForStaticTest.isNotEmpty() && parsedForStaticTest.all { it.isClosed })

        // Corrupt bytes passed as Mono Bold must fail with MONO_BOLD and close SC + Mono Regular faces.
        val parsedForCorruptMono = mutableListOf<SkTypeface>()
        val corruptMonoFailure = assertFailsWith<StartupFontParseException> {
            PreparedBrowserFontSet.build(
                sc = validatedBuffer(scBytes, "misans"),
                monoRegularBuffer = validatedBuffer(monoRegBytes, "monoreg"),
                monoBoldBuffer = validatedBuffer(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7), "badbold"),
                parse = { buf, len -> parseFace(buf, len).also { parsedForCorruptMono += it } },
            )
        }
        assertEquals(StartupFontKind.MONO_BOLD, corruptMonoFailure.kind)
        assertTrue(parsedForCorruptMono.isNotEmpty() && parsedForCorruptMono.all { it.isClosed })

        // Direct validateScWeightFace checks: axis mismatch and missing glyph U+21B3.
        val fontSet = PreparedBrowserFontSet.build(
            sc = validatedBuffer(scBytes, "misans"),
            monoRegularBuffer = validatedBuffer(monoRegBytes, "monoreg"),
            monoBoldBuffer = validatedBuffer(monoBoldBytes, "monobold"),
        )
        try {
            val mediumFace = fontSet.scFaces[1] // wght=380
            val axisMismatch = assertFailsWith<StartupFontParseException> {
                validateScWeightFace(mediumFace, semanticSlotWeight = 600, expectedAxisWeight = 520, sampleText = "你好世界A")
            }
            assertEquals(StartupFontKind.SC, axisMismatch.kind)
            val axisMsg = assertNotNull(axisMismatch.message)
            assertTrue(axisMsg.contains("slot=600"))
            assertTrue(axisMsg.contains("520"))
            assertTrue(axisMsg.contains("380"))

            val missingGlyph = assertFailsWith<StartupFontParseException> {
                validateScWeightFace(fontSet.scFaces[0], semanticSlotWeight = 400, expectedAxisWeight = 330, sampleText = "\u21B3")
            }
            assertEquals(StartupFontKind.SC, missingGlyph.kind)
            val glyphMsg = assertNotNull(missingGlyph.message)
            assertTrue(glyphMsg.contains("slot=400"))
            assertTrue(glyphMsg.contains("wght=330"))
            assertTrue(glyphMsg.contains("U+21B3"))
        } finally {
            fontSet.close()
        }
    }

    test("DomFontCoordinator registers variable and Regular-locked MiSans descriptors and tolerates missing API") {
        val fakeOps = RecordingDomFontOps(apiAvailable = true)
        val coordinator = DomFontCoordinator(fakeOps)
        val buffer = byteArrayToArrayBuffer(byteArrayOf(1, 2, 3, 4))

        coordinator.scheduleScRegistration(buffer, "sha-misans-1")
        assertEquals(2, fakeOps.loadCalls.size)

        val variableCall = fakeOps.loadCalls[0]
        assertEquals(DOM_SC_FONT_FAMILY, variableCall.family)
        assertEquals("150 700", variableCall.weightDescriptor)
        assertNull(variableCall.variationSettings)
        assertEquals("sha-misans-1", variableCall.digest)
        assertSame(buffer, variableCall.buffer)

        val regularCall = fakeOps.loadCalls[1]
        assertEquals(DOM_SC_REGULAR_FONT_FAMILY, regularCall.family)
        assertEquals("400", regularCall.weightDescriptor)
        assertEquals("\"wght\" 330", regularCall.variationSettings)
        assertEquals("sha-misans-1", regularCall.digest)
        assertSame(buffer, regularCall.buffer)

        // Same digest while Loading or Loaded must deduplicate without re-registering.
        coordinator.scheduleScRegistration(buffer, "sha-misans-1")
        assertEquals(2, fakeOps.loadCalls.size)

        variableCall.onSuccess()
        regularCall.onSuccess()
        assertEquals(DomFontFamilyState.Loaded("sha-misans-1"), coordinator.stateOf(DOM_SC_FONT_FAMILY))
        assertEquals(DomFontFamilyState.Loaded("sha-misans-1"), coordinator.stateOf(DOM_SC_REGULAR_FONT_FAMILY))
        coordinator.scheduleScRegistration(buffer, "sha-misans-1")
        assertEquals(2, fakeOps.loadCalls.size)

        // Missing DOM FontFace API records Failed cleanly without throwing (system fallback preserved).
        val noDomOps = RecordingDomFontOps(apiAvailable = false)
        val noDomCoordinator = DomFontCoordinator(noDomOps)
        noDomCoordinator.scheduleScRegistration(buffer, "sha-misans-2")
        assertEquals(0, noDomOps.loadCalls.size)
        assertTrue(noDomCoordinator.stateOf(DOM_SC_FONT_FAMILY) is DomFontFamilyState.Failed)
        assertTrue(noDomCoordinator.stateOf(DOM_SC_REGULAR_FONT_FAMILY) is DomFontFamilyState.Failed)
        assertNotNull(noDomCoordinator.diagnosticOf(DOM_SC_FONT_FAMILY))
    }

    test("offline font assembly shares MiSans weight table and hands off raw bytes to DomFontCoordinator") {
        awaitSkiko.await<JsAny?>()
        val scBytes = Res.readBytes(StartupFontKind.SC.resourcePath)
        val monoRegBytes = Res.readBytes(StartupFontKind.MONO_REGULAR.resourcePath)
        val monoBoldBytes = Res.readBytes(StartupFontKind.MONO_BOLD.resourcePath)
        val mathBytes = Res.readBytes(BrowserFallback.MATH.resourcePath)
        val fallbacks = mapOf(BrowserFallback.MATH to mathBytes)

        val (sansFamily, monoFamily) = buildOfflineCompatFontFamilies(
            scBytes = scBytes,
            monoRegBytes = monoRegBytes,
            monoBoldBytes = monoBoldBytes,
            fallbackBytesByKind = fallbacks,
        )
        val resolver = createFontFamilyResolver()
        resolver.preload(sansFamily)
        resolver.preload(monoFamily)
        for (weight in PreparedBrowserWeights) {
            val sansLoaded = resolver.resolve(sansFamily, weight, FontStyle.Normal, FontSynthesis.All).value as? FontLoadResult
            val monoLoaded = resolver.resolve(monoFamily, weight, FontStyle.Normal, FontSynthesis.All).value as? FontLoadResult
            assertNotNull(sansLoaded?.typeface, "Offline sans failed to resolve for weight ${weight.weight}")
            assertNotNull(monoLoaded?.typeface, "Offline mono failed to resolve for weight ${weight.weight}")
        }

        val fakeOps = RecordingDomFontOps(apiAvailable = true)
        val offlineCoordinator = DomFontCoordinator(fakeOps)
        handOffOfflineDomFonts(offlineCoordinator, scBytes, fallbacks)
        assertEquals(
            listOf(DOM_SC_FONT_FAMILY, DOM_SC_REGULAR_FONT_FAMILY, DOM_MATH_FONT_FAMILY),
            fakeOps.loadCalls.map { it.family },
        )
        assertEquals("150 700", fakeOps.loadCalls[0].weightDescriptor)
        assertNull(fakeOps.loadCalls[0].variationSettings)
        assertEquals("400", fakeOps.loadCalls[1].weightDescriptor)
        assertEquals("\"wght\" 330", fakeOps.loadCalls[1].variationSettings)
        assertNull(fakeOps.loadCalls[2].weightDescriptor)
        assertNull(fakeOps.loadCalls[2].variationSettings)

        if (!isDomFontApiAvailableJs()) {
            println("SKIP: real browser FontFace descriptor check skipped because DOM FontFace API is unavailable.")
            return@test
        }
        val liveCoordinator = DomFontCoordinator(BrowserDomFontOps)
        val liveBuffer = byteArrayToArrayBuffer(scBytes)
        liveCoordinator.scheduleScRegistration(liveBuffer, "test-live-misans-${scBytes.size}")
        repeat(500) {
            val varState = liveCoordinator.stateOf(DOM_SC_FONT_FAMILY)
            val regState = liveCoordinator.stateOf(DOM_SC_REGULAR_FONT_FAMILY)
            if (varState !is DomFontFamilyState.Loading && regState !is DomFontFamilyState.Loading) return@repeat
            delay(10)
        }
        assertFalse(
            liveCoordinator.stateOf(DOM_SC_FONT_FAMILY) is DomFontFamilyState.Failed,
            "Live DOM registration failed for $DOM_SC_FONT_FAMILY: ${liveCoordinator.diagnosticOf(DOM_SC_FONT_FAMILY)}",
        )
        assertFalse(
            liveCoordinator.stateOf(DOM_SC_REGULAR_FONT_FAMILY) is DomFontFamilyState.Failed,
            "Live DOM registration failed for $DOM_SC_REGULAR_FONT_FAMILY: ${liveCoordinator.diagnosticOf(DOM_SC_REGULAR_FONT_FAMILY)}",
        )
        assertTrue(liveCoordinator.stateOf(DOM_SC_FONT_FAMILY) is DomFontFamilyState.Loaded)
        assertTrue(liveCoordinator.stateOf(DOM_SC_REGULAR_FONT_FAMILY) is DomFontFamilyState.Loaded)
        assertEquals("150 700", loadedDomFontWeightJs(DOM_SC_FONT_FAMILY))
        val regularWeight = loadedDomFontWeightJs(DOM_SC_REGULAR_FONT_FAMILY)
        assertTrue(
            regularWeight == "400" || regularWeight == "normal",
            "Expected Regular-locked DOM weight 400/normal, got $regularWeight",
        )
    }
}

private fun validatedBuffer(bytes: ByteArray, digest: String): ValidatedFontBuffer =
    ValidatedFontBuffer(
        buffer = byteArrayToArrayBuffer(bytes),
        byteLength = bytes.size,
        digest = digest,
    )

private data class RecordedLoadFaceCall(
    val family: String,
    val buffer: JsAny,
    val weightDescriptor: String?,
    val variationSettings: String?,
    val digest: String,
    val onSuccess: () -> Unit,
    val onError: (String) -> Unit,
)

private class RecordingDomFontOps(
    private val apiAvailable: Boolean,
) : DomFontOps {
    val loadCalls: MutableList<RecordedLoadFaceCall> = mutableListOf()

    override fun isDomFontApiAvailable(): Boolean = apiAvailable
    override fun hasLoadedFontFamily(family: String): Boolean = false

    override fun loadAndAddFontFace(
        family: String,
        buffer: JsAny,
        weightDescriptor: String?,
        variationSettings: String?,
        digest: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        loadCalls += RecordedLoadFaceCall(
            family = family,
            buffer = buffer,
            weightDescriptor = weightDescriptor,
            variationSettings = variationSettings,
            digest = digest,
            onSuccess = onSuccess,
            onError = onError,
        )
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
        onError("Unexpected network fetch in unit test for $family ($url)")
    }
}

@JsFun("""(family) => {
    try {
        const fontSet = typeof document !== "undefined" ? document.fonts : null;
        if (!fontSet) return null;
        const normalized = family.replace(/^["']|["']$/g, "");
        for (const face of fontSet) {
            const faceFamily = String(face?.family ?? "").replace(/^["']|["']$/g, "");
            if (faceFamily === normalized && face.status === "loaded") return String(face.weight ?? "");
        }
    } catch {}
    return null;
}""")
private external fun loadedDomFontWeightJs(family: String): String?
