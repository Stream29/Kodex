@file:OptIn(
    org.jetbrains.compose.resources.ExperimentalResourceApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.browser

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stream29.kodex.app.ui.browser.resources.Res
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import org.khronos.webgl.Int8Array
import org.khronos.webgl.get
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.js.js
import kotlin.math.roundToLong

private val LocalBrowserMonospaceFontFamily = staticCompositionLocalOf<FontFamily> { FontFamily.Monospace }

@Composable
public actual fun browserMonospaceFontFamily(): FontFamily = LocalBrowserMonospaceFontFamily.current

private const val NOTO_SC_BYTES = 17_772_300L
private const val MONO_REG_BYTES = 264_860L
private const val MONO_BOLD_BYTES = 268_484L
private const val NOTO_MATH_BYTES = 1_015_396L
private const val TOTAL_PACKAGED_FONT_BYTES = NOTO_SC_BYTES + MONO_REG_BYTES + MONO_BOLD_BYTES + NOTO_MATH_BYTES
private val successfullyLoadedFontAssets = mutableMapOf<String, LoadedFontBytes>()

@Composable
public actual fun BrowserTheme(content: @Composable () -> Unit) {
    val resolver = LocalFontFamilyResolver.current
    val canFetch = canFetchBrowserResources()
    val expectedBytes = if (canFetch) TOTAL_PACKAGED_FONT_BYTES else TOTAL_PACKAGED_FONT_BYTES - NOTO_MATH_BYTES
    val initial = FontStatus.Loading(0L, expectedBytes, "Loading interface fonts…")
    var attempt by remember { mutableIntStateOf(0) }
    val status by produceState<FontStatus>(
        initial, resolver, attempt,
    ) {
        value = initial
        try {
            var completedBeforeCurrent = 0L
            var totalBytes = expectedBytes

            suspend fun loadAsset(path: String, fallbackSize: Long, stage: String): LoadedFontBytes {
                successfullyLoadedFontAssets[path]?.let { cached ->
                    completedBeforeCurrent += cached.size.toLong()
                    value = FontStatus.Loading(completedBeforeCurrent.coerceAtMost(totalBytes), totalBytes, stage)
                    return cached
                }
                var assetExpected = fallbackSize
                var assetLoaded = 0L
                val bytes = try {
                    if (canFetch) {
                        val controller = newFontFetchController()
                        try {
                            LoadedFontBytes(browser = fetchBytesWithProgress(
                                url = resolveDomResourceUri(Res.getUri(path)),
                                controller = controller,
                                onTotal = { actual ->
                                    totalBytes = (totalBytes - assetExpected + actual.toLong()).coerceAtLeast(1L)
                                    assetExpected = actual.toLong()
                                    value = FontStatus.Loading(
                                        (completedBeforeCurrent + assetLoaded).coerceAtMost(totalBytes),
                                        totalBytes,
                                        stage,
                                    )
                                },
                                onChunk = { delta ->
                                    assetLoaded += delta.toLong()
                                    val loaded = (completedBeforeCurrent + assetLoaded).coerceAtMost(totalBytes)
                                    value = FontStatus.Loading(loaded, totalBytes, stage)
                                },
                            ).await<Int8Array>())
                        } finally {
                            abortFontFetch(controller)
                        }
                    } else {
                        LoadedFontBytes(packaged = Res.readBytes(path))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw IllegalStateException("Could not load $path.", failure)
                }
                if (bytes.size.toLong() != assetExpected) {
                    totalBytes = (totalBytes - assetExpected + bytes.size.toLong()).coerceAtLeast(1L)
                }
                successfullyLoadedFontAssets[path] = bytes
                completedBeforeCurrent += bytes.size.toLong()
                value = FontStatus.Loading(completedBeforeCurrent.coerceAtMost(totalBytes), totalBytes, stage)
                return bytes
            }

            val sc = loadAsset("font/noto_sans_sc.ttf", NOTO_SC_BYTES, "Loading interface fonts…")
            val scBytes = sc.forCompose()
            val scNormal = Font(
                "NotoSansSC", scBytes,
                weight = FontWeight.Normal,
                variationSettings = FontVariation.Settings(FontVariation.weight(400)),
            )
            val scMedium = Font(
                "NotoSansSC", scBytes,
                weight = FontWeight.Medium,
                variationSettings = FontVariation.Settings(FontVariation.weight(500)),
            )
            val scSemiBold = Font(
                "NotoSansSC", scBytes,
                weight = FontWeight.SemiBold,
                variationSettings = FontVariation.Settings(FontVariation.weight(600)),
            )
            val scBold = Font(
                "NotoSansSC", scBytes,
                weight = FontWeight.Bold,
                variationSettings = FontVariation.Settings(FontVariation.weight(700)),
            )
            val sansFamily = FontFamily(scNormal, scMedium, scSemiBold, scBold)
            val monoRegBytes = loadAsset("font/jetbrains_mono_regular.ttf", MONO_REG_BYTES, "Loading monospace fonts…").forCompose()
            val monoBoldBytes = loadAsset("font/jetbrains_mono_bold.ttf", MONO_BOLD_BYTES, "Loading monospace fonts…").forCompose()
            val math = if (canFetch) loadAsset("font/noto_sans_math.ttf", NOTO_MATH_BYTES, "Loading math font…") else null
            val monoFamily = FontFamily(
                Font("JetBrainsMono", monoRegBytes, weight = FontWeight.Normal),
                Font("JetBrainsMono", monoBoldBytes, weight = FontWeight.Medium),
                Font("JetBrainsMono", monoBoldBytes, weight = FontWeight.SemiBold),
                Font("JetBrainsMono", monoBoldBytes, weight = FontWeight.Bold),
                scNormal, scMedium, scSemiBold, scBold,
            )
            value = FontStatus.Loading(totalBytes, totalBytes, "Initializing renderer…")
            resolver.preload(sansFamily)
            resolver.preload(monoFamily)
            if (math != null) loadDomFonts(requireNotNull(sc.browser), requireNotNull(math.browser)).await()
            value = FontStatus.Ready(sansFamily, monoFamily)
            successfullyLoadedFontAssets.clear()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            value = FontStatus.Failed(failure)
        }
    }
    val ready = status as? FontStatus.Ready
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) BrowserDarkColors else BrowserLightColors,
        typography = browserTypography(ready?.sansFamily ?: FontFamily.SansSerif),
    ) {
        CompositionLocalProvider(
            LocalBrowserMonospaceFontFamily provides (ready?.monoFamily ?: FontFamily.Monospace),
        ) {
            Surface(Modifier.fillMaxSize()) {
                when (val current = status) {
                    is FontStatus.Ready -> content()
                    is FontStatus.Loading -> BrowserLoadingProgress(current.loadedBytes, current.totalBytes, current.stage)
                    is FontStatus.Failed -> BrowserFontFailure(current.cause) { attempt++ }
                }
            }
        }
    }
}

@Composable
private fun BrowserFontFailure(cause: Throwable, retry: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 540.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Could not load packaged fonts", style = MaterialTheme.typography.titleMedium)
            Button(onClick = retry) { Text("Retry font loading") }
            SelectionContainer {
                Text(remember(cause) { cause.fontDiagnostic() }, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

private fun Throwable.fontDiagnostic(): String {
    val visited = mutableSetOf<Throwable>()
    val diagnostics = mutableListOf<String>()
    var failure: Throwable? = this
    while (failure != null && visited.add(failure)) {
        diagnostics += protectFontDiagnostic(failure.toString())
        failure = failure.cause
    }
    return diagnostics.joinToString("\nCaused by: ")
}

private fun protectFontDiagnostic(text: String): String = js(
    "globalThis.kodexBrowserAuth?.diagnosticText(text) ?? text",
)

private class LoadedFontBytes(val browser: Int8Array? = null, private val packaged: ByteArray? = null) {
    val size: Int get() = browser?.length ?: requireNotNull(packaged).size
    fun forCompose(): ByteArray = browser?.let { arr -> ByteArray(arr.length) { arr[it] } } ?: requireNotNull(packaged)
}

@Composable
private fun BrowserLoadingProgress(loadedBytes: Long, totalBytes: Long, stage: String) {
    val colors = MaterialTheme.colorScheme
    val safeTotal = totalBytes.coerceAtLeast(1L)
    val progress = (loadedBytes.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f)
    val sizeText = "${formatByteSize(loadedBytes, preferMb = safeTotal >= 1024L * 1024L)} / ${formatByteSize(safeTotal)}"
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Kodex", style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                Text(
                    "$sizeText (${(progress * 100).toInt()}%)",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = colors.primary,
                trackColor = colors.surfaceContainerHighest,
            )
            Text(
                stage,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

private fun formatByteSize(bytes: Long, preferMb: Boolean = false): String {
    val clamped = bytes.coerceAtLeast(0L)
    val mb = 1024.0 * 1024.0
    if (clamped >= 1024L * 1024L || (preferMb && clamped == 0L)) {
        val tenths = ((clamped / mb) * 10.0).roundToLong()
        return "${tenths / 10}.${tenths % 10} MB"
    }
    if (clamped >= 1024L) {
        return "${(clamped / 1024.0).roundToLong()} KB"
    }
    return "$clamped B"
}

private sealed interface FontStatus {
    data class Loading(val loadedBytes: Long, val totalBytes: Long, val stage: String) : FontStatus
    data class Ready(val sansFamily: FontFamily, val monoFamily: FontFamily) : FontStatus
    data class Failed(val cause: Throwable) : FontStatus
}

private val BrowserLightColors = lightColorScheme(
    primary = Color(0xFF315DA8), onPrimary = Color.White,
    primaryContainer = Color(0xFFD9E2FF), onPrimaryContainer = Color(0xFF001A42),
    secondary = Color(0xFF565F71), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDAE2F9), onSecondaryContainer = Color(0xFF131C2C),
    surface = Color(0xFFF9F9FF), onSurface = Color(0xFF191C23),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF2F3FA),
    surfaceContainer = Color(0xFFECEDF4), surfaceContainerHigh = Color(0xFFE6E8EE),
    surfaceContainerHighest = Color(0xFFE1E2E9),
    onSurfaceVariant = Color(0xFF44474F), outline = Color(0xFF74777F), outlineVariant = Color(0xFFC4C6D0),
    background = Color(0xFFF9F9FF), onBackground = Color(0xFF191C23),
)

private val BrowserDarkColors = darkColorScheme(
    primary = Color(0xFFAEC6FF), onPrimary = Color(0xFF002E69),
    primaryContainer = Color(0xFF124584), onPrimaryContainer = Color(0xFFD9E2FF),
    secondary = Color(0xFFBEC6DC), onSecondary = Color(0xFF283141),
    secondaryContainer = Color(0xFF3E4759), onSecondaryContainer = Color(0xFFDAE2F9),
    surface = Color(0xFF111318), onSurface = Color(0xFFE1E2E9),
    surfaceContainerLowest = Color(0xFF0C0E13), surfaceContainerLow = Color(0xFF191C23),
    surfaceContainer = Color(0xFF1D2027), surfaceContainerHigh = Color(0xFF282A31),
    surfaceContainerHighest = Color(0xFF33353C),
    onSurfaceVariant = Color(0xFFC4C6D0), outline = Color(0xFF8E9099), outlineVariant = Color(0xFF44474F),
    background = Color(0xFF111318), onBackground = Color(0xFFE1E2E9),
)

private fun browserTypography(family: FontFamily): Typography {
    val baseline = Typography()
    return baseline.copy(
        displayLarge = baseline.displayLarge.copy(fontFamily = family, fontSize = 24.sp, lineHeight = 32.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        displayMedium = baseline.displayMedium.copy(fontFamily = family, fontSize = 22.sp, lineHeight = 30.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        displaySmall = baseline.displaySmall.copy(fontFamily = family, fontSize = 18.sp, lineHeight = 26.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        headlineLarge = baseline.headlineLarge.copy(fontFamily = family, fontSize = 24.sp, lineHeight = 32.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        headlineMedium = baseline.headlineMedium.copy(fontFamily = family, fontSize = 22.sp, lineHeight = 30.sp,
            fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
        headlineSmall = baseline.headlineSmall.copy(fontFamily = family, fontSize = 18.sp, lineHeight = 25.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleLarge = baseline.titleLarge.copy(fontFamily = family, fontSize = 16.sp, lineHeight = 22.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleMedium = baseline.titleMedium.copy(fontFamily = family, fontSize = 15.sp, lineHeight = 22.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleSmall = baseline.titleSmall.copy(fontFamily = family, fontSize = 14.sp, lineHeight = 20.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        bodyLarge = baseline.bodyLarge.copy(fontFamily = family, fontSize = 14.sp, lineHeight = 21.sp,
            fontWeight = FontWeight.Normal, letterSpacing = 0.sp),
        bodyMedium = baseline.bodyMedium.copy(fontFamily = family, fontSize = 13.sp, lineHeight = 19.sp,
            fontWeight = FontWeight.Normal, letterSpacing = 0.sp),
        bodySmall = baseline.bodySmall.copy(fontFamily = family, fontSize = 12.sp, lineHeight = 17.sp,
            fontWeight = FontWeight.Normal, letterSpacing = 0.sp),
        labelLarge = baseline.labelLarge.copy(fontFamily = family, fontSize = 13.sp, lineHeight = 18.sp,
            fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
        labelMedium = baseline.labelMedium.copy(fontFamily = family, fontSize = 12.sp, lineHeight = 16.sp,
            fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
        labelSmall = baseline.labelSmall.copy(fontFamily = family, fontSize = 11.sp, lineHeight = 15.sp,
            fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
    )
}

// The pinned resource helper appends to location.href, including an explicit index.html.
private fun resolveDomResourceUri(uri: String): String = js("""
    new URL(uri.startsWith(location.href) ? uri.slice(location.href.length) : uri, document.baseURI).href
""")

private fun canFetchBrowserResources(): Boolean = js(
    """typeof fetch === "function" && typeof document !== "undefined" && typeof location !== "undefined"""",
)

private fun newFontFetchController(): JsAny = js("new AbortController()")

private fun abortFontFetch(controller: JsAny): Unit = js("controller.abort()")

private fun fetchBytesWithProgress(
    url: String,
    controller: JsAny,
    onTotal: (Int) -> Unit,
    onChunk: (Int) -> Unit,
): Promise<Int8Array> = js("""
    (async () => {
        const signal = controller.signal;
        const response = await fetch(url, { signal });
        if (!response.ok) {
            const requestId = response.headers.get("X-Request-Id");
            const summary = url + ": HTTP " + response.status +
                (response.statusText ? " " + response.statusText : "") +
                (requestId ? "; requestId: " + requestId : "");
            let detail;
            try {
                detail = await response.text();
            } catch (cause) {
                throw new Error(summary + ": Could not read response.", { cause });
            }
            throw new Error(detail.trim() ? summary + ": " + detail : summary);
        }
        const encoding = response.headers.get("Content-Encoding");
        const header = !encoding || encoding.toLowerCase() === "identity" ? response.headers.get("Content-Length") : null;
        const contentLength = header ? parseInt(header, 10) : 0;
        if (!signal.aborted && contentLength > 0) onTotal(contentLength);
        if (!response.body || typeof response.body.getReader !== "function") {
            const buf = new Int8Array(await response.arrayBuffer());
            if (!signal.aborted) onChunk(buf.length);
            return buf;
        }
        const reader = response.body.getReader();
        const chunks = [];
        let received = 0;
        try {
            while (true) {
                const step = await reader.read();
                if (step.done) break;
                if (step.value && step.value.byteLength > 0) {
                    chunks.push(step.value);
                    received += step.value.byteLength;
                    if (!signal.aborted) onChunk(step.value.byteLength);
                }
            }
        } finally {
            reader.releaseLock();
        }
        const merged = new Uint8Array(received);
        let offset = 0;
        for (const chunk of chunks) {
            merged.set(chunk, offset);
            offset += chunk.byteLength;
        }
        return new Int8Array(merged.buffer);
    })()
""")

private fun loadDomFonts(sc: Int8Array, math: Int8Array): Promise<JsAny?> = js("""
    (async () => {
        async function load(family, bytes, options) {
            try {
                return await new FontFace(family, bytes, options).load();
            } catch (cause) {
                throw new Error("Could not register " + family + ".", { cause });
            }
        }
        const fonts = await Promise.all([
            load("Kodex Browser SC", sc, { weight: "100 900" }),
            load("Kodex Browser Math", math)
        ]);
        for (const font of fonts) {
            if (![...document.fonts].some(registered => registered.family === font.family)) document.fonts.add(font);
        }
        return null;
    })()
""")
