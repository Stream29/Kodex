@file:OptIn(
    org.jetbrains.compose.resources.ExperimentalResourceApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.browser

import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stream29.kodex.app.ui.browser.resources.Res
import kotlinx.coroutines.CancellationException
import org.jetbrains.compose.resources.configureWebResources
import kotlin.js.js
import kotlin.math.roundToLong

private val LocalBrowserMonospaceFontFamily = staticCompositionLocalOf<FontFamily> { FontFamily.Monospace }

@Composable
public actual fun browserPrimaryFocusColors(): BrowserPrimaryFocusColors {
    val colors = MaterialTheme.colorScheme
    return if (colors.surface.luminance() > colors.primary.luminance()) {
        BrowserPrimaryFocusColors(Color.Black, Color.White)
    } else BrowserPrimaryFocusColors(Color.White, colors.onPrimary)
}

@Composable
public actual fun browserMonospaceFontFamily(): FontFamily = LocalBrowserMonospaceFontFamily.current

public actual fun browserMiSansLicenseUrl(): String {
    ensureWebResourcesConfigured()
    val mapped = resolvePackagedWebResourceUrl(MISANS_LICENSE_LOGICAL_PATH)
    if (mapped.isNotEmpty()) return mapped
    val resourceUri = Res.getUri(MISANS_LICENSE_RESOURCE_PATH)
    return if (canResolveDomResourceUri()) resolveDomResourceUriJs(resourceUri) else resourceUri
}

private var webResourcesConfigured: Boolean = false

private fun ensureWebResourcesConfigured() {
    if (webResourcesConfigured) return
    webResourcesConfigured = true
    configureWebResources {
        resourcePathMapping { path ->
            val mapped = resolvePackagedWebResourceUrl(path)
            if (mapped.isNotEmpty()) {
                mapped
            } else if (path.startsWith("./") || path.startsWith("/") || path.startsWith("http://") || path.startsWith("https://")) {
                path
            } else {
                "./$path"
            }
        }
    }
}

@Composable
public actual fun BrowserTheme(content: @Composable () -> Unit) {
    ensureWebResourcesConfigured()
    val resolver = LocalFontFamilyResolver.current
    if (!canFetchBrowserResources()) {
        OfflineCompatBrowserTheme(resolver, content)
        return
    }
    var attempt by remember { mutableIntStateOf(0) }
    val initialState = remember(resolver, attempt) {
        defaultDocumentBrowserFontOwner.tryCompleteSynchronously(resolver)
            ?: BrowserFontState.Idle
    }
    var state by remember(resolver, attempt) { mutableStateOf(initialState) }

    LaunchedEffect(resolver, attempt) {
        if (state is BrowserFontState.Ready || state is BrowserFontState.Failed) return@LaunchedEffect
        defaultDocumentBrowserFontOwner.loadInto(
            resolver = resolver,
            onState = { next -> state = next },
        )
    }

    BrowserThemeScaffold(
        state = if (state is BrowserFontState.Ready) {
            defaultDocumentBrowserFontOwner.publishedFontSet?.withFallbacks ?: state
        } else state,
        onRetry = {
            if (state is BrowserFontState.Failed && defaultDocumentBrowserFontOwner.canStartRetry()) {
                attempt++
            }
        },
        content = content,
    )
}

@Composable
private fun OfflineCompatBrowserTheme(
    resolver: FontFamily.Resolver,
    content: @Composable () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val initialState: BrowserFontState = remember(attempt) {
        BrowserFontState.Loading(
            attempt = attempt,
            loadedBytes = 0L,
            totalBytes = TOTAL_STARTUP_FONT_FALLBACK_BYTES,
            stage = "Loading interface fonts…",
            progressVisible = false,
        )
    }
    var state by remember(resolver, attempt) { mutableStateOf(initialState) }

    LaunchedEffect(resolver, attempt) {
        try {
            val scBytes = Res.readBytes(StartupFontKind.SC.resourcePath)
            val fallbackBytesByKind = LinkedHashMap<BrowserFallback, ByteArray>(BrowserFallback.entries.size)
            for (font in BrowserFallback.entries) {
                try {
                    fallbackBytesByKind[font] = Res.readBytes(font.resourcePath)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    println("Could not load ${font.resourcePath}: ${failure.message}")
                }
            }
            val monoRegBytes = Res.readBytes(StartupFontKind.MONO_REGULAR.resourcePath)
            val monoBoldBytes = Res.readBytes(StartupFontKind.MONO_BOLD.resourcePath)
            val (sansFamily, monoFamily) = buildOfflineCompatFontFamilies(
                scBytes = scBytes,
                monoRegBytes = monoRegBytes,
                monoBoldBytes = monoBoldBytes,
                fallbackBytesByKind = fallbackBytesByKind,
            )
            resolver.preload(sansFamily)
            resolver.preload(monoFamily)
            handOffOfflineDomFonts(
                domFonts = defaultDocumentBrowserFontOwner.domFonts,
                scBytes = scBytes,
                fallbackBytesByKind = fallbackBytesByKind,
            )
            state = BrowserFontState.Ready(sansFamily, monoFamily)
        } catch (cancelled: CancellationException) {
            state = BrowserFontState.Cancelled(attempt)
            throw cancelled
        } catch (failure: Exception) {
            state = BrowserFontState.Failed(attempt, failure)
        }
    }

    BrowserThemeScaffold(
        state = state,
        onRetry = {
            if (state is BrowserFontState.Failed) {
                attempt++
            }
        },
        content = content,
    )
}

internal fun buildOfflineCompatFontFamilies(
    scBytes: ByteArray,
    monoRegBytes: ByteArray,
    monoBoldBytes: ByteArray,
    fallbackBytesByKind: Map<BrowserFallback, ByteArray>,
): Pair<FontFamily, FontFamily> {
    val scFonts = PreparedBrowserWeightSlots.map { slot ->
        Font(
            "MiSansVF",
            scBytes,
            weight = slot.semanticWeight,
            variationSettings = FontVariation.Settings(FontVariation.weight(slot.miSansAxisWeight)),
        )
    }
    val fallbacks = BrowserFallback.entries.flatMap { font ->
        val bytes = fallbackBytesByKind[font] ?: return@flatMap emptyList()
        PreparedBrowserWeights.map { weight -> Font(font.family, bytes, weight = weight) }
    }
    val sansFamily = FontFamily(scFonts + fallbacks)
    val monoFonts = PreparedBrowserWeightSlots.map { slot ->
        Font(
            "JetBrainsMono",
            if (slot.useBoldMono) monoBoldBytes else monoRegBytes,
            weight = slot.semanticWeight,
        )
    }
    val monoFamily = FontFamily(monoFonts + scFonts + fallbacks)
    return sansFamily to monoFamily
}

internal fun handOffOfflineDomFonts(
    domFonts: DomFontCoordinator,
    scBytes: ByteArray,
    fallbackBytesByKind: Map<BrowserFallback, ByteArray>,
) {
    domFonts.scheduleScRegistration(
        scBuffer = byteArrayToArrayBuffer(scBytes),
        digest = "offline-sc-${scBytes.size}",
    )
    for (font in BrowserFallback.entries) {
        val bytes = fallbackBytesByKind[font] ?: continue
        domFonts.scheduleRegistration(
            family = font.family,
            buffer = byteArrayToArrayBuffer(bytes),
            digest = "offline-${font.name.lowercase()}-${bytes.size}",
        )
    }
}

@Composable
internal fun BrowserThemeScaffold(
    state: BrowserFontState,
    onRetry: () -> Unit,
    content: @Composable () -> Unit,
) {
    val ready = state as? BrowserFontState.Ready
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) BrowserDarkColors else BrowserLightColors,
        typography = browserTypography(ready?.sansFamily ?: FontFamily.SansSerif),
    ) {
        CompositionLocalProvider(
            LocalBrowserMonospaceFontFamily provides (ready?.monoFamily ?: FontFamily.Monospace),
        ) {
            Surface(Modifier.fillMaxSize()) {
                when (state) {
                    is BrowserFontState.Ready -> content()
                    is BrowserFontState.Loading -> if (state.progressVisible) {
                        BrowserLoadingProgress(state.loadedBytes, state.totalBytes, state.stage)
                    }
                    is BrowserFontState.Failed -> BrowserFontFailure(state.cause, onRetry)
                    BrowserFontState.Idle,
                    is BrowserFontState.Cancelled,
                    -> Unit
                }
            }
        }
    }
}

@Composable
private fun BrowserFontFailure(cause: Throwable, retry: () -> Unit) {
    val retryFocus = remember { FocusRequester() }
    var retryFocused by remember { mutableStateOf(false) }
    var diagnosticFocused by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    LaunchedEffect(retryFocus) { retryFocus.requestFocus() }
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 540.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Could not load packaged fonts", style = MaterialTheme.typography.titleMedium)
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides ButtonDefaults.MinHeight) {
                val ring = browserPrimaryFocusColors()
                Button(
                    onClick = retry,
                    shape = androidx.compose.foundation.shape.CircleShape,
                    modifier = Modifier.focusRequester(retryFocus).onFocusChanged { retryFocused = it.isFocused }
                        .drawWithContent {
                            drawContent()
                            if (retryFocused) {
                                fun stroke(color: Color, inset: Float, width: Float) {
                                    drawRoundRect(
                                        color, Offset(inset, inset), Size(size.width - 2 * inset, size.height - 2 * inset),
                                        CornerRadius((size.minDimension / 2 - inset).coerceAtLeast(0f)), style = Stroke(width),
                                    )
                                }
                                stroke(ring.outer, 0.75.dp.toPx(), 1.5.dp.toPx())
                                stroke(ring.inner, 2.dp.toPx(), 1.dp.toPx())
                            }
                        },
                ) { Text("Retry font loading") }
            }
            SelectionContainer(
                Modifier.pointerInput(Unit) {
                    try {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                pressed = event.changes.any {
                                    it.pressed && (it.type == PointerType.Touch || event.buttons.isPrimaryPressed)
                                }
                            }
                        }
                    } finally {
                        pressed = false
                    }
                }.focusProperties { canFocus = pressed || diagnosticFocused }
                    .onFocusChanged { diagnosticFocused = it.isFocused }
                    .then(if (diagnosticFocused) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp)) else Modifier),
            ) {
                Text(
                    remember(cause) { cause.fontDiagnostic() },
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    color = MaterialTheme.colorScheme.error,
                )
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

internal val BrowserLineHeightStyle: LineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
    mode = LineHeightStyle.Mode.Fixed,
)

internal fun browserTypography(family: FontFamily): Typography {
    val baseline = Typography()
    return baseline.copy(
        displayLarge = baseline.displayLarge.copy(
            fontFamily = family, fontSize = 24.sp, lineHeight = 30.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        displayMedium = baseline.displayMedium.copy(
            fontFamily = family, fontSize = 22.sp, lineHeight = 27.5.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        displaySmall = baseline.displaySmall.copy(
            fontFamily = family, fontSize = 18.sp, lineHeight = 22.5.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        headlineLarge = baseline.headlineLarge.copy(
            fontFamily = family, fontSize = 24.sp, lineHeight = 30.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        headlineMedium = baseline.headlineMedium.copy(
            fontFamily = family, fontSize = 22.sp, lineHeight = 27.5.sp,
            fontWeight = FontWeight.Medium, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        headlineSmall = baseline.headlineSmall.copy(
            fontFamily = family, fontSize = 18.sp, lineHeight = 22.5.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        titleLarge = baseline.titleLarge.copy(
            fontFamily = family, fontSize = 16.sp, lineHeight = 20.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        titleMedium = baseline.titleMedium.copy(
            fontFamily = family, fontSize = 15.sp, lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        titleSmall = baseline.titleSmall.copy(
            fontFamily = family, fontSize = 14.sp, lineHeight = 17.5.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        bodyLarge = baseline.bodyLarge.copy(
            fontFamily = family, fontSize = 14.sp, lineHeight = 19.sp,
            fontWeight = FontWeight.Normal, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        bodyMedium = baseline.bodyMedium.copy(
            fontFamily = family, fontSize = 13.sp, lineHeight = 17.5.sp,
            fontWeight = FontWeight.Normal, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        bodySmall = baseline.bodySmall.copy(
            fontFamily = family, fontSize = 12.sp, lineHeight = 16.sp,
            fontWeight = FontWeight.Normal, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        labelLarge = baseline.labelLarge.copy(
            fontFamily = family, fontSize = 13.sp, lineHeight = 17.5.sp,
            fontWeight = FontWeight.Medium, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        labelMedium = baseline.labelMedium.copy(
            fontFamily = family, fontSize = 12.sp, lineHeight = 16.sp,
            fontWeight = FontWeight.Medium, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
        labelSmall = baseline.labelSmall.copy(
            fontFamily = family, fontSize = 11.sp, lineHeight = 15.sp,
            fontWeight = FontWeight.Medium, letterSpacing = 0.sp,
            lineHeightStyle = BrowserLineHeightStyle,
        ),
    )
}

private fun resolvePackagedWebResourceUrl(path: String): String = js("""
    (() => {
        const resolver = globalThis.kodexBrowserAuth?.resolveAssetUrl;
        if (typeof resolver !== "function") return "";
        const resolved = resolver(path);
        if (typeof resolved !== "string") return "";
        return (resolved.startsWith("/") || resolved.startsWith("http://") || resolved.startsWith("https://"))
            ? resolved
            : "";
    })()
""")

private fun canFetchBrowserResources(): Boolean = js(
    """typeof fetch === "function" && typeof document !== "undefined" && typeof location !== "undefined"""",
)

private fun canResolveDomResourceUri(): Boolean = js(
    """typeof document !== "undefined" && typeof location !== "undefined" && typeof URL === "function"""",
)
