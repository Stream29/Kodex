@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.*
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.BrowserDensity
import io.github.stream29.kodex.app.ui.BrowserUiTheme
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.js.js
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.*

// FontFace.load completes after each supplemental buffer has been parsed and published to Compose.
private fun fallbacksReady(): Boolean = js("""
    ['Kodex Browser Math', 'Kodex Symbols', 'Kodex Symbols 2', 'Kodex Emoji'].every(
        name => Array.from(document.fonts).some(face => face.family === name && face.status === 'loaded'))
""")

internal suspend fun renderOffscreen(
    density: Density = Density(1f),
    profile: BrowserDensity = BrowserDensity.Desktop,
    width: Int = 900,
    height: Int = 1200,
    content: @Composable () -> Unit,
) {
    renderScene(density, profile, width, height, content) {}
}

private suspend fun renderScene(
    density: Density,
    profile: BrowserDensity,
    width: Int,
    height: Int,
    content: @Composable () -> Unit,
    inspect: (ImageBitmap) -> Unit,
) = withContext(Dispatchers.Default) {
    val ready = CompletableDeferred<Unit>()
    onWasmReady { ready.complete(Unit) }
    withTimeout(15_000L) { ready.await() }
    val image = ImageBitmap(width, height)
    val canvas = Canvas(image)
    val scene = CanvasLayersComposeScene(density = density, size = IntSize(width, height))
    try {
        var mounted = false
        scene.setContent {
            BrowserUiTheme(profile) {
                SideEffect { mounted = true }
                content()
            }
        }
        var time = 0L
        fun frame() {
            time += 16_666_667L
            scene.render(canvas, time)
        }
        withTimeout(15_000L) {
            do {
                frame()
                delay(16)
            } while (!mounted || !fallbacksReady())
        }
        // Deliver the final font-family invalidation and any placement-triggered recomposition.
        frame()
        delay(16)
        frame()
        inspect(image)
    } finally {
        scene.close()
        image.asSkiaBitmap().close()
    }
}

private data class Role(val name: String, val style: TextStyle, val size: Float, val step: Float, val weight: Int)

@Composable
private fun measuredRoles(): List<Role> {
    val t = MaterialTheme.typography
    val md = assistantMarkdownTypography(t.bodyLarge)
    val reasoning = assistantMarkdownTypography(t.bodyMedium)
    val mono = browserMonospaceFontFamily()
    assertEquals(mono, md.code.fontFamily)
    assertEquals(mono, md.inlineCode.fontFamily)
    assertNotEquals(mono, md.table.fontFamily)
    return listOf(
        Role("displayLarge", t.displayLarge, 24f, 30f, 600),
        Role("displayMedium", t.displayMedium, 22f, 27.5f, 600),
        Role("displaySmall", t.displaySmall, 18f, 22.5f, 600),
        Role("headlineLarge", t.headlineLarge, 24f, 30f, 600),
        Role("headlineMedium", t.headlineMedium, 22f, 27.5f, 500),
        Role("headlineSmall", t.headlineSmall, 18f, 22.5f, 600),
        Role("titleLarge", t.titleLarge, 16f, 20f, 600),
        Role("titleMedium", t.titleMedium, 15f, 19f, 600),
        Role("titleSmall", t.titleSmall, 14f, 17.5f, 600),
        Role("bodyLarge", t.bodyLarge, 14f, 19f, 400),
        Role("bodyMedium", t.bodyMedium, 13f, 17.5f, 400),
        Role("bodySmall", t.bodySmall, 12f, 16f, 400),
        Role("labelLarge", t.labelLarge, 13f, 17.5f, 500),
        Role("labelMedium", t.labelMedium, 12f, 16f, 500),
        Role("labelSmall", t.labelSmall, 11f, 15f, 500),
        Role("h1", md.h1, 18f, 22.5f, 700),
        Role("h2", md.h2, 16f, 20f, 600),
        Role("h3", md.h3, 15f, 19f, 600),
        Role("h4", md.h4, 15f, 19f, 600),
        Role("h5", md.h5, 15f, 19f, 600),
        Role("h6", md.h6, 15f, 19f, 600),
        Role("code", md.code, 13f, 17.5f, 400),
        Role("inlineCode", md.inlineCode, 13f, 17.5f, 400),
        Role("table", md.table, 13f, 17.5f, 400),
        Role("header", md.table.copy(fontWeight = FontWeight.SemiBold), 13f, 17.5f, 600),
    ) + listOf(md, reasoning).flatMapIndexed { index, body ->
        listOf(body.text, body.paragraph, body.ordered, body.bullet, body.list).mapIndexed { i, style ->
            if (index == 0) Role("body$i", style, 14f, 19f, 400)
            else Role("reasoning$i", style, 13f, 17.5f, 400)
        }
    }
}

private class Probe(val role: Role, val defaultStyle: Boolean) {
    var x = -1
    var y = -1
    val layouts = mutableListOf<TextLayoutResult>()

    fun verify(pixels: PixelMap, lines: Int, density: Density): Float {
        val result = layouts.last()
        val style = result.layoutInput.style
        val name = "${role.name}, default=$defaultStyle, density=$density"
        assertEquals(role.size.sp, style.fontSize, name)
        assertEquals(role.step.sp, style.lineHeight, name)
        assertEquals(role.weight, style.fontWeight?.weight, name)
        assertEquals(0.sp, style.letterSpacing, name)
        assertEquals(lines, result.lineCount, name)
        assertFalse(result.hasVisualOverflow, name)
        if (!defaultStyle) {
            assertEquals(LineHeightStyle.Mode.Fixed, style.lineHeightStyle?.mode, name)
            assertEquals(LineHeightStyle.Alignment.Center, style.lineHeightStyle?.alignment, name)
            assertEquals(LineHeightStyle.Trim.None, style.lineHeightStyle?.trim, name)
            for (previous in layouts) {
                assertEquals(previous.size.height, result.size.height, name)
                assertEquals(previous.firstBaseline, result.firstBaseline, 1f, name)
                assertEquals(previous.lastBaseline, result.lastBaseline, 1f, name)
            }
        }
        val target = with(density) { role.step.sp.toPx() }
        val tightHeading = role.step / role.size < 1.326f
        val allowedOverhang = if (tightHeading) {
            kotlin.math.ceil(((1.326f * role.size - role.step) * density.density * density.fontScale) / 2f).toInt() + 1
        } else {
            0
        }
        fun ink(row: Int) = (x until x + result.size.width).any { pixels[it, y + row].red < 0.85f }
        var lastInk: Int? = null
        for (i in 0 until lines) {
            val top = result.getLineTop(i)
            val bottom = result.getLineBottom(i)
            val baseline = result.getLineBaseline(i)
            assertTrue(baseline in top..bottom, "$name line $i: $top $baseline $bottom")
            if (i > 0 && !defaultStyle) {
                val delta = baseline - result.getLineBaseline(i - 1)
                assertTrue(abs(delta - target) <= 1f, "$name line $i: step $delta vs $target")
            }
            val rows = top.roundToInt() until bottom.roundToInt()
            val first = assertNotNull(rows.firstOrNull(::ink), "$name line $i missing ink")
            val last = rows.last(::ink)
            if (!defaultStyle) {
                val prev = lastInk
                if (prev != null) {
                    val minGap = if (tightHeading) prev - 1 else prev
                    assertTrue(first >= minGap, "$name ink $first..$last overlaps prev=$prev")
                }
                assertTrue(last < result.size.height + allowedOverhang, "$name ink $first..$last exceeds height=${result.size.height}")
                assertTrue(first >= -allowedOverhang && last >= first, name)
            }
            lastInk = last
        }
        if (!defaultStyle && !tightHeading) {
            assertFalse(ink(-2) || ink(result.size.height + 1), "$name ink outside layout")
        }
        return result.lastBaseline - result.firstBaseline
    }
}

val browserTypographyOffscreenTest by testSuite {
    for (density in listOf(Density(1f), Density(1.5f, 1.25f))) {
        for (lines in listOf(1, 3)) {
            test("production type and ink at $density with $lines lines") {
                val probes = mutableMapOf<Pair<String, Boolean>, Probe>()
                val sample = List(lines) { "中文 Ágjŷ 012 …" }.joinToString("\n")
                val scale = density.density * density.fontScale
                val sceneHeight = ((if (lines == 1) 2400 else 5600) * scale).roundToInt()
                // Both columns use the same glyphs and resolver. White gutters expose overdraw.
                renderScene(density, BrowserDensity.Desktop, 1400, sceneHeight, {
                    val roles = measuredRoles()
                    Row(Modifier.fillMaxSize().background(Color.White)) {
                        for (default in listOf(false, true)) {
                            Column(Modifier.weight(1f)) {
                                for (role in roles) {
                                    val probe = probes.getOrPut(role.name to default) { Probe(role, default) }
                                    Text(
                                        sample,
                                        color = Color.Black,
                                        style = if (default) role.style.copy(lineHeightStyle = null) else role.style,
                                        modifier = Modifier.padding(4.dp).onGloballyPositioned {
                                            val pos = it.positionInRoot()
                                            probe.x = pos.x.roundToInt()
                                            probe.y = pos.y.roundToInt()
                                        },
                                        onTextLayout = { probe.layouts.add(it) },
                                    )
                                }
                            }
                        }
                    }
                }) { image ->
                    val pixels = image.toPixelMap()
                    assertEquals(70, probes.size)
                    for ((key, fixed) in probes) {
                        if (key.second) continue
                        val step = fixed.verify(pixels, lines, density)
                        val reference = probes.getValue(key.first to true).verify(pixels, lines, density)
                        if (step != reference) println("${key.first} baseline span: fixed=$step default=$reference")
                    }
                }
            }
        }
    }

    test("fallback fonts render ↳, Math, Symbols, Symbols 2, and Emoji without clipping or overlap") {
        val layouts = mutableMapOf<String, TextLayoutResult>()
        val samples = listOf(
            "arrow" to "中文 ↳… 012\n中文 ↳… 012",
            "math" to "中文 ∭ 012\n中文 ∭ 012",
            "symbols" to "中文 ☤ 012\n中文 ☤ 012",
            "symbols2" to "中文 🂡 012\n中文 🂡 012",
            "emoji" to "中文 😀 012\n中文 😀 012",
        )
        renderScene(Density(1f), BrowserDensity.Desktop, 900, 1200, {
            val style = MaterialTheme.typography.bodyLarge
            Column(Modifier.fillMaxSize().background(Color.White).padding(8.dp)) {
                for ((label, text) in samples) {
                    Text(
                        text,
                        color = Color.Black,
                        style = style,
                        onTextLayout = { layouts[label] = it },
                    )
                }
            }
        }) { image ->
            val pixels = image.toPixelMap()
            assertEquals(samples.size, layouts.size)
            for ((label, _) in samples) {
                val layout = layouts.getValue(label)
                assertEquals(2, layout.lineCount, label)
                assertFalse(layout.hasVisualOverflow, label)
                val step = layout.getLineBaseline(1) - layout.getLineBaseline(0)
                println("fallback[$label] bodyLarge height=${layout.size.height} step=$step top1=${layout.getLineTop(1)} bottom0=${layout.getLineBottom(0)}")
                assertTrue(step >= 18f, "$label step too small: $step")
                assertTrue(layout.size.height >= 36, "$label height too small: ${layout.size.height}")
            }
            assertTrue((0 until pixels.width).any { x -> (0 until pixels.height).any { y -> pixels[x, y].red < 0.5f } })
        }
    }
}
