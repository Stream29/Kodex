@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.browser.BrowserInputFontFamily
import io.github.stream29.kodex.app.ui.browser.BrowserMonoInputFontFamily
import io.github.stream29.kodex.app.ui.browser.MiSansRegularWeight
import io.github.stream29.kodex.app.ui.compose.renderOffscreen
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import kotlin.coroutines.resume
import kotlin.js.js
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val browserEditorMetricsTest by testSuite {
    test("computed styles match desktop and relaxed profiles for main and file editors") {
        withMountedHost(widthPx = 280) { host ->
            val main = createBrowserUiEditorElement(BrowserDensity.Desktop)
            val file = createBrowserEnvironmentDocumentEditorElement(BrowserDensity.Desktop)
            host.appendChild(main)
            host.appendChild(file)

            val mainFamilies = parseFontFamilyList(BrowserInputFontFamily)
            val monoFamilies = parseFontFamilyList(BrowserMonoInputFontFamily)
            assertTrue(mainFamilies.isNotEmpty(), "BrowserInputFontFamily must declare primary SC family")
            assertTrue(monoFamilies.size >= 2, "BrowserMonoInputFontFamily must declare monospace and SC fallback")
            assertEquals("monospace", monoFamilies[0].lowercase())
            assertNotEquals(
                mainFamilies[0],
                monoFamilies[1],
                "File editor must use a dedicated Regular-locked SC fallback alias rather than the variable SC family",
            )

            assertComputedEditorStyle(
                input = main,
                expectedFontSize = "14px",
                expectedLineHeight = "20px",
                expectedWeight = MiSansRegularWeight.toString(),
                expectWghtVariation = true,
                expectedPrimaryFamily = mainFamilies[0],
            )
            assertComputedEditorStyle(
                input = file,
                expectedFontSize = "14px",
                expectedLineHeight = "20px",
                expectedWeight = "400",
                expectWghtVariation = false,
                expectedPrimaryFamily = "monospace",
            )
            val fileComputed = window.getComputedStyle(file)
            assertEquals("pre", fileComputed.getPropertyValue("white-space"))
            assertEquals("8px", fileComputed.getPropertyValue("padding-top"))
            assertEquals("10px", fileComputed.getPropertyValue("padding-right"))
            assertEquals("8px", fileComputed.getPropertyValue("padding-bottom"))
            assertEquals("10px", fileComputed.getPropertyValue("padding-left"))
            assertEquals("off", file.wrap)
            assertEquals("auto", fileComputed.getPropertyValue("overflow-x"))
            assertEquals("auto", fileComputed.getPropertyValue("overflow-y"))
            assertTrue(
                parseFontFamilyList(fileComputed.getPropertyValue("font-family")).contains(monoFamilies[1]),
                "Computed file editor font-family should retain mono SC alias ${monoFamilies[1]}: ${fileComputed.getPropertyValue("font-family")}",
            )

            applyBrowserEditorTypography(main, BrowserDensity.Relaxed)
            applyBrowserEnvironmentDocumentEditorTypography(file, BrowserDensity.Relaxed)

            assertComputedEditorStyle(
                input = main,
                expectedFontSize = "16px",
                expectedLineHeight = "24px",
                expectedWeight = MiSansRegularWeight.toString(),
                expectWghtVariation = true,
                expectedPrimaryFamily = mainFamilies[0],
            )
            assertComputedEditorStyle(
                input = file,
                expectedFontSize = "16px",
                expectedLineHeight = "24px",
                expectedWeight = "400",
                expectWghtVariation = false,
                expectedPrimaryFamily = "monospace",
            )
            assertEquals("pre", window.getComputedStyle(file).getPropertyValue("white-space"))
            assertEquals("off", file.wrap)
        }
    }

    test("registers primary SC variable range and locked-Regular mono SC fallback in document.fonts") {
        renderOffscreen { Box(Modifier.size(1.dp)) }
        if (!isDomFontApiAvailable()) return@test

        val primaryScFamily = parseFontFamilyList(BrowserInputFontFamily).first()
        val monoFamilies = parseFontFamilyList(BrowserMonoInputFontFamily)
        assertEquals("monospace", monoFamilies.first().lowercase())
        val monoScFamily = monoFamilies[1]
        assertNotEquals(primaryScFamily, monoScFamily)

        withTimeout(10_000L) {
            while (loadedFontFaceWeight(primaryScFamily) == null || loadedFontFaceWeight(monoScFamily) == null) {
                delay(25)
            }
        }

        val primaryWeight = loadedFontFaceWeight(primaryScFamily)
        assertEquals(
            "150 700",
            primaryWeight,
            "Primary DOM SC face '$primaryScFamily' should cover MiSans wght range 150 700; fonts=${describeDomFonts()}",
        )
        val monoWeight = loadedFontFaceWeight(monoScFamily)
        assertEquals(
            "400",
            monoWeight,
            "Mono SC fallback alias '$monoScFamily' should register at CSS weight 400; fonts=${describeDomFonts()}",
        )
        val monoVariation = loadedFontFaceVariationSettings(monoScFamily)
        if (monoVariation != null) {
            assertTrue(
                monoVariation.contains("wght") && monoVariation.contains(MiSansRegularWeight.toString()),
                "Mono SC fallback variationSettings should lock wght $MiSansRegularWeight, got: $monoVariation",
            )
        }
        assertTrue(
            checkDomFont("$MiSansRegularWeight 14px '$primaryScFamily'", "你好"),
            "Primary DOM SC family should satisfy document.fonts.check at weight $MiSansRegularWeight",
        )
        assertTrue(
            checkDomFont("400 14px '$monoScFamily'", "你好"),
            "Mono SC fallback alias should satisfy document.fonts.check at weight 400",
        )
    }

    test("mirror measures wrapping, trailing empty lines, and cleans up temporary nodes") {
        withMountedHost(widthPx = 140) { host ->
            val input = createBrowserUiEditorElement(BrowserDensity.Desktop)
            host.appendChild(input)
            syncOverlayElement(
                input = input,
                singleLine = false,
                adaptive = true,
                maximumLines = 8,
                lineHeightPx = BrowserDensity.Desktop.lineHeightPx,
            )

            input.value = ""
            assertNear(20.0, measureEditorHeight(input), 0.5, "Empty desktop input height")
            assertEquals(1, host.children.length, "Mirror node must be removed after empty measurement")

            input.value = "第一行"
            assertNear(20.0, measureEditorHeight(input), 0.5, "Single-line desktop height")

            input.value = "第一行\n"
            assertNear(40.0, measureEditorHeight(input), 0.5, "Trailing newline adds one empty desktop line")

            input.value = "第一行\n\n"
            assertNear(60.0, measureEditorHeight(input), 0.5, "Two trailing newlines add two empty desktop lines")

            input.value = "中文自动换行测试文本需要超过一百四十像素宽度从而折成多行显示"
            val desktopWrapped = measureEditorHeight(input)
            assertTrue(desktopWrapped >= 40.0 - 0.5, "Long CJK text must wrap in 140px desktop mirror: $desktopWrapped")
            assertEquals(1, host.children.length, "Mirror node must be removed after wrapped measurement")

            applyBrowserEditorTypography(input, BrowserDensity.Relaxed)
            syncOverlayElement(
                input = input,
                singleLine = false,
                adaptive = true,
                maximumLines = 8,
                lineHeightPx = BrowserDensity.Relaxed.lineHeightPx,
            )

            input.value = ""
            assertNear(24.0, measureEditorHeight(input), 0.5, "Empty relaxed input height")

            input.value = "第一行\n"
            assertNear(48.0, measureEditorHeight(input), 0.5, "Trailing newline adds one empty relaxed line")

            input.value = "中文自动换行测试文本需要超过一百四十像素宽度从而折成多行显示"
            val relaxedWrapped = measureEditorHeight(input)
            assertTrue(
                relaxedWrapped > desktopWrapped,
                "Relaxed 16px/24px wrapped height ($relaxedWrapped) must exceed desktop 14px/20px ($desktopWrapped)",
            )
            assertEquals(1, host.children.length, "Mirror node must be removed after relaxed measurement")
        }
    }

    test("clamps adaptive height between minimum and maximum lines and toggles overflow-y at threshold") {
        assertEquals("hidden", adaptiveOverflowY(119, 120))
        assertEquals("hidden", adaptiveOverflowY(120, 120))
        assertEquals("auto", adaptiveOverflowY(121, 120))
        assertEquals("hidden", adaptiveOverflowY(144, 144))
        assertEquals("auto", adaptiveOverflowY(145, 144))

        withMountedHost(widthPx = 320) { host ->
            val input = createBrowserUiEditorElement(BrowserDensity.Desktop)
            host.appendChild(input)

            syncOverlayElement(
                input = input,
                singleLine = true,
                adaptive = false,
                maximumLines = 1,
                lineHeightPx = BrowserDensity.Desktop.lineHeightPx,
            )
            assertEquals("pre", input.style.whiteSpace)
            assertEquals("hidden", input.style.getPropertyValue("overflow-y"))

            syncOverlayElement(
                input = input,
                singleLine = false,
                adaptive = false,
                maximumLines = 3,
                lineHeightPx = BrowserDensity.Desktop.lineHeightPx,
            )
            assertEquals("pre-wrap", input.style.whiteSpace)
            assertEquals("auto", input.style.getPropertyValue("overflow-y"))

            for (profile in listOf(BrowserDensity.Desktop, BrowserDensity.Relaxed)) {
                val lh = profile.lineHeightPx
                applyBrowserEditorTypography(input, profile)
                syncOverlayElement(
                    input = input,
                    singleLine = false,
                    adaptive = true,
                    maximumLines = 4,
                    lineHeightPx = lh,
                )

                input.value = "line1"
                assertNear(2.0 * lh, measureAdaptiveEditorHeight(input, maximumLines = 4, lineHeightPx = lh, minimumLines = 2), 0.5, "$profile below min")
                assertEquals("hidden", input.style.getPropertyValue("overflow-y"))

                input.value = "line1\nline2"
                assertNear(2.0 * lh, measureAdaptiveEditorHeight(input, maximumLines = 4, lineHeightPx = lh, minimumLines = 2), 0.5, "$profile at min")
                assertEquals("hidden", input.style.getPropertyValue("overflow-y"))

                input.value = "line1\nline2\nline3\nline4"
                assertNear(4.0 * lh, measureAdaptiveEditorHeight(input, maximumLines = 4, lineHeightPx = lh, minimumLines = 2), 0.5, "$profile at max")
                assertEquals("hidden", input.style.getPropertyValue("overflow-y"))

                input.value = "line1\nline2\nline3\nline4\nline5"
                assertNear(4.0 * lh, measureAdaptiveEditorHeight(input, maximumLines = 4, lineHeightPx = lh, minimumLines = 2), 0.5, "$profile above max")
                assertEquals("auto", input.style.getPropertyValue("overflow-y"))
            }
        }
    }

    test("converts CSS px to dp after clamping with consistent scaling for fixed and adaptive editors") {
        assertEquals(40f, estimateEditorHeightDp(adaptive = true, minimumAdaptiveLines = 2, rows = 6, lineHeightPx = 20))
        assertEquals(60f, estimateEditorHeightDp(adaptive = false, minimumAdaptiveLines = 1, rows = 3, lineHeightPx = 20))
        assertEquals(48f, estimateEditorHeightDp(adaptive = true, minimumAdaptiveLines = 2, rows = 6, lineHeightPx = 24))
        assertEquals(72f, estimateEditorHeightDp(adaptive = false, minimumAdaptiveLines = 1, rows = 3, lineHeightPx = 24))

        assertNear(50.0, editorCssPxToDp(40.0, editorWidthPx = 500, cssWidthPx = 200.0, density = 2f).toDouble(), 0.01, "1.25x scale")
        assertNear(38.4, editorCssPxToDp(48.0, editorWidthPx = 200, cssWidthPx = 250.0, density = 1f).toDouble(), 0.01, "0.8x scale")
        assertNear(40.0, editorCssPxToDp(40.0, editorWidthPx = 0, cssWidthPx = 200.0, density = 2f).toDouble(), 0.01, "Fallback without editorWidth")

        withMountedHost(widthPx = 200) { host ->
            val input = createBrowserUiEditorElement(BrowserDensity.Desktop)
            host.appendChild(input)
            syncOverlayElement(
                input = input,
                singleLine = false,
                adaptive = true,
                maximumLines = 6,
                lineHeightPx = BrowserDensity.Desktop.lineHeightPx,
            )
            input.value = "one line"

            assertNull(
                resolveMeasuredEditorHeightDp(
                    input = input,
                    adaptive = true,
                    minimumAdaptiveLines = 2,
                    rows = 6,
                    lineHeightPx = BrowserDensity.Desktop.lineHeightPx,
                    editorWidthPx = 0,
                    density = 2f,
                ),
            )

            val adaptiveZoomed = assertNotNull(
                resolveMeasuredEditorHeightDp(
                    input = input,
                    adaptive = true,
                    minimumAdaptiveLines = 2,
                    rows = 6,
                    lineHeightPx = BrowserDensity.Desktop.lineHeightPx,
                    editorWidthPx = 500,
                    density = 2f,
                ),
            )
            val fixedZoomed = assertNotNull(
                resolveMeasuredEditorHeightDp(
                    input = input,
                    adaptive = false,
                    minimumAdaptiveLines = 1,
                    rows = 2,
                    lineHeightPx = BrowserDensity.Desktop.lineHeightPx,
                    editorWidthPx = 500,
                    density = 2f,
                ),
            )
            assertNear(50.0, adaptiveZoomed.toDouble(), 0.5, "Adaptive min clamps in CSS px then scales by 1.25x")
            assertNear(50.0, fixedZoomed.toDouble(), 0.5, "Fixed 2 rows uses the same CSS-to-dp ratio")

            applyBrowserEditorTypography(input, BrowserDensity.Relaxed)
            val adaptiveShrunk = assertNotNull(
                resolveMeasuredEditorHeightDp(
                    input = input,
                    adaptive = true,
                    minimumAdaptiveLines = 2,
                    rows = 6,
                    lineHeightPx = BrowserDensity.Relaxed.lineHeightPx,
                    editorWidthPx = 160,
                    density = 1f,
                ),
            )
            val fixedShrunk = assertNotNull(
                resolveMeasuredEditorHeightDp(
                    input = input,
                    adaptive = false,
                    minimumAdaptiveLines = 1,
                    rows = 2,
                    lineHeightPx = BrowserDensity.Relaxed.lineHeightPx,
                    editorWidthPx = 160,
                    density = 1f,
                ),
            )
            assertNear(38.4, adaptiveShrunk.toDouble(), 0.5, "Sub-1x scale must not re-clamp in unscaled dp")
            assertNear(38.4, fixedShrunk.toDouble(), 0.5, "Fixed rows match adaptive min at sub-1x scale")
        }
    }

    test("switches density in-place and remeasures via scheduler with clean disposal") {
        withMountedHost(widthPx = 240) { host ->
            val input = createBrowserUiEditorElement(BrowserDensity.Desktop)
            host.appendChild(input)
            input.value = "第一行\n第二行\n第三行"
            var activeProfile = BrowserDensity.Desktop
            var measuredDp = estimateEditorHeightDp(
                adaptive = true,
                minimumAdaptiveLines = 1,
                rows = 6,
                lineHeightPx = activeProfile.lineHeightPx,
            )
            var measureCount = 0

            val scheduler = BrowserEditorMeasureScheduler {
                measureCount++
                val resolved = resolveMeasuredEditorHeightDp(
                    input = input,
                    adaptive = true,
                    minimumAdaptiveLines = 1,
                    rows = 6,
                    lineHeightPx = activeProfile.lineHeightPx,
                    editorWidthPx = 240,
                    density = 1f,
                )
                if (resolved != null) measuredDp = resolved
            }
            val detach = scheduler.attach()
            try {
                syncOverlayElement(
                    input = input,
                    singleLine = false,
                    adaptive = true,
                    maximumLines = 6,
                    lineHeightPx = activeProfile.lineHeightPx,
                )
                scheduler.schedule()
                scheduler.schedule()
                awaitAnimationFrame()
                awaitAnimationFrame()
                assertEquals(1, measureCount, "Multiple schedules in one frame must coalesce to one RAF")
                assertNear(60.0, measuredDp.toDouble(), 0.5, "Desktop 3-line height")

                activeProfile = BrowserDensity.Relaxed
                applyBrowserEditorTypography(input, activeProfile)
                syncOverlayElement(
                    input = input,
                    singleLine = false,
                    adaptive = true,
                    maximumLines = 6,
                    lineHeightPx = activeProfile.lineHeightPx,
                )
                window.dispatchEvent(Event(BrowserDomFontsUpdatedEvent))
                awaitAnimationFrame()
                awaitAnimationFrame()
                assertEquals(2, measureCount, "DOM font update event must trigger remeasurement")
                assertNear(72.0, measuredDp.toDouble(), 0.5, "Relaxed 3-line height after profile switch")

                activeProfile = BrowserDensity.Desktop
                applyBrowserEditorTypography(input, activeProfile)
                syncOverlayElement(
                    input = input,
                    singleLine = false,
                    adaptive = true,
                    maximumLines = 6,
                    lineHeightPx = activeProfile.lineHeightPx,
                )
                scheduler.schedule()
                awaitAnimationFrame()
                awaitAnimationFrame()
                assertEquals(3, measureCount)
                assertNear(60.0, measuredDp.toDouble(), 0.5, "Desktop 3-line height restored after switch back")

                scheduler.schedule()
                detach()
                awaitAnimationFrame()
                awaitAnimationFrame()
                assertEquals(3, measureCount, "Disposing scheduler must cancel pending RAF")

                window.dispatchEvent(Event(BrowserDomFontsUpdatedEvent))
                awaitAnimationFrame()
                awaitAnimationFrame()
                assertEquals(3, measureCount, "Disposing scheduler must remove window event listeners")
            } finally {
                detach()
            }
        }
    }
}

private inline fun withMountedHost(widthPx: Int, block: (HTMLDivElement) -> Unit) {
    val body = checkNotNull(document.body) { "document.body is unavailable" }
    val host = (document.createElement("div") as HTMLDivElement).apply {
        style.cssText = "position:fixed;left:-10000px;top:0;width:${widthPx}px;height:200px;box-sizing:border-box;"
    }
    body.appendChild(host)
    try {
        block(host)
    } finally {
        host.remove()
    }
}

private fun assertComputedEditorStyle(
    input: HTMLTextAreaElement,
    expectedFontSize: String,
    expectedLineHeight: String,
    expectedWeight: String,
    expectWghtVariation: Boolean,
    expectedPrimaryFamily: String,
) {
    val computed = window.getComputedStyle(input)
    assertEquals(expectedFontSize, computed.getPropertyValue("font-size"))
    assertEquals(expectedLineHeight, computed.getPropertyValue("line-height"))
    assertEquals(expectedWeight, computed.getPropertyValue("font-weight"))
    val variation = computed.getPropertyValue("font-variation-settings")
    if (expectWghtVariation) {
        assertTrue(
            variation.contains("wght") && variation.contains(expectedWeight),
            "Expected wght $expectedWeight in font-variation-settings, got: $variation",
        )
    } else {
        assertEquals("normal", variation)
    }
    val families = parseFontFamilyList(computed.getPropertyValue("font-family"))
    assertTrue(families.isNotEmpty(), "Computed font-family should not be empty")
    assertEquals(
        expectedPrimaryFamily.lowercase(),
        families.first().lowercase(),
        "Expected first computed font family $expectedPrimaryFamily, got: $families",
    )
}

private fun parseFontFamilyList(raw: String): List<String> =
    raw.split(',').mapNotNull { entry ->
        entry.trim().trim('"', '\'').takeIf { it.isNotEmpty() }
    }

private fun assertNear(expected: Double, actual: Double, tolerance: Double, label: String) {
    assertTrue(
        abs(actual - expected) <= tolerance,
        "$label: expected $expected +/- $tolerance, got $actual",
    )
}

private suspend fun awaitAnimationFrame() {
    suspendCancellableCoroutine { continuation ->
        val id = window.requestAnimationFrame {
            if (continuation.isActive) continuation.resume(Unit)
        }
        continuation.invokeOnCancellation { window.cancelAnimationFrame(id) }
    }
}

private fun isDomFontApiAvailable(): Boolean = js(
    """Boolean(typeof FontFace === "function" && typeof document !== "undefined" && document.fonts && typeof document.fonts.add === "function")""",
)

private fun loadedFontFaceWeight(family: String): String? = js("""(() => {
    const fonts = typeof document !== "undefined" ? document.fonts : null;
    if (!fonts) return null;
    const target = family.replace(/^["']|["']$/g, "");
    for (const face of fonts) {
        const faceFamily = String(face?.family ?? "").replace(/^["']|["']$/g, "");
        if (faceFamily === target && face.status === "loaded") {
            return String(face.weight ?? "");
        }
    }
    return null;
})()""")

private fun loadedFontFaceVariationSettings(family: String): String? = js("""(() => {
    const fonts = typeof document !== "undefined" ? document.fonts : null;
    if (!fonts) return null;
    const target = family.replace(/^["']|["']$/g, "");
    for (const face of fonts) {
        const faceFamily = String(face?.family ?? "").replace(/^["']|["']$/g, "");
        if (faceFamily === target && face.status === "loaded") {
            return typeof face.variationSettings === "string" ? face.variationSettings : null;
        }
    }
    return null;
})()""")

private fun checkDomFont(font: String, text: String): Boolean = js("""(() => {
    const fonts = typeof document !== "undefined" ? document.fonts : null;
    if (!fonts || typeof fonts.check !== "function") return false;
    return Boolean(fonts.check(font, text));
})()""")

private fun describeDomFonts(): String = js("""(() => {
    const fonts = typeof document !== "undefined" ? document.fonts : null;
    if (!fonts) return "<no document.fonts>";
    const items = [];
    for (const face of fonts) {
        const vs = typeof face.variationSettings === "string" ? face.variationSettings : "<unsupported>";
        items.push(String(face.family) + "[status=" + face.status + ",weight=" + face.weight + ",vs=" + vs + "]");
    }
    return items.join("; ");
})()""")
