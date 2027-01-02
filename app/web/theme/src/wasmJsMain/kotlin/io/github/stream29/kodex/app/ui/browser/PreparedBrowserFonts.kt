@file:OptIn(
    org.jetbrains.compose.resources.ExperimentalResourceApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.FontLoadResult
import androidx.compose.ui.text.platform.PreparedTypeface
import io.github.stream29.kodex.app.ui.browser.resources.Res
import io.github.stream29.kodex.utils.browser.BrowserStreamLimitExceededException
import io.github.stream29.kodex.utils.browser.abortBrowserController
import io.github.stream29.kodex.utils.browser.browserAbortSignal
import io.github.stream29.kodex.utils.browser.browserArrayBufferLength
import io.github.stream29.kodex.utils.browser.createBrowserAbortController
import io.github.stream29.kodex.utils.browser.isBrowserAbortSignalAborted
import io.github.stream29.kodex.utils.browser.readBoundedBrowserStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.skia.Data
import org.jetbrains.skia.FontMgr
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Uint8Array
import org.w3c.dom.CustomEvent
import org.w3c.dom.CustomEventInit
import org.w3c.dom.Document
import org.w3c.dom.Location
import org.w3c.dom.Window
import org.w3c.dom.events.Event
import org.w3c.dom.url.URL
import org.w3c.fetch.RELOAD
import org.w3c.fetch.RequestCache
import org.w3c.fetch.Response
import kotlin.js.JsAny
import kotlin.js.JsBoolean
import kotlin.js.JsName
import kotlin.js.JsNumber
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toBoolean
import kotlin.js.toDouble
import kotlin.js.unsafeCast
import kotlin.math.abs
import org.jetbrains.skia.FontVariation as SkFontVariation
import org.jetbrains.skia.Typeface as SkTypeface

internal const val NOTO_SC_FALLBACK_BYTES: Int = 17_772_300
internal const val MONO_REGULAR_FALLBACK_BYTES: Int = 264_860
internal const val MONO_BOLD_FALLBACK_BYTES: Int = 268_484
internal const val NOTO_MATH_FALLBACK_BYTES: Int = 1_015_396
internal const val TOTAL_STARTUP_FONT_FALLBACK_BYTES: Long =
    NOTO_SC_FALLBACK_BYTES.toLong() + MONO_REGULAR_FALLBACK_BYTES.toLong() + MONO_BOLD_FALLBACK_BYTES.toLong()

internal const val FONT_PROGRESS_DELAY_MS: Long = 300L
internal const val BROWSER_DOM_FONTS_UPDATED_EVENT: String = "kodex-dom-fonts-updated"
internal const val DOM_SC_FONT_FAMILY: String = "Kodex Browser SC"
internal const val DOM_MATH_FONT_FAMILY: String = "Kodex Browser Math"

private const val THEME_FONT_LOGICAL_PREFIX: String =
    "composeResources/io.github.stream29.kodex.app.ui.browser.resources/"

internal enum class BrowserFallback(val resourcePath: String, val family: String, val bytes: Int) {
    MATH("font/noto_sans_math.ttf", DOM_MATH_FONT_FAMILY, NOTO_MATH_FALLBACK_BYTES),
    SYMBOLS("font/noto_sans_symbols.ttf", "Kodex Symbols", 372_684),
    SYMBOLS_2("font/noto_sans_symbols_2.ttf", "Kodex Symbols 2", 1_233_128),
    EMOJI("font/noto_emoji.ttf", "Kodex Emoji", 1_982_596);

    fun resolve(): ResolvedFontAssetSpec =
        resolveFontAssetSpec(resourcePath, THEME_FONT_LOGICAL_PREFIX + resourcePath, bytes)
}

internal val PreparedBrowserWeights: List<FontWeight> = listOf(
    FontWeight.Normal,
    FontWeight.Medium,
    FontWeight.SemiBold,
    FontWeight.Bold,
)

internal enum class StartupFontKind(
    val resourcePath: String,
    val logicalPath: String,
    val fallbackBytes: Int,
) {
    SC(
        resourcePath = "font/noto_sans_sc.ttf",
        logicalPath = "${THEME_FONT_LOGICAL_PREFIX}font/noto_sans_sc.ttf",
        fallbackBytes = NOTO_SC_FALLBACK_BYTES,
    ),
    MONO_REGULAR(
        resourcePath = "font/jetbrains_mono_regular.ttf",
        logicalPath = "${THEME_FONT_LOGICAL_PREFIX}font/jetbrains_mono_regular.ttf",
        fallbackBytes = MONO_REGULAR_FALLBACK_BYTES,
    ),
    MONO_BOLD(
        resourcePath = "font/jetbrains_mono_bold.ttf",
        logicalPath = "${THEME_FONT_LOGICAL_PREFIX}font/jetbrains_mono_bold.ttf",
        fallbackBytes = MONO_BOLD_FALLBACK_BYTES,
    ),
}

internal data class ResolvedFontAssetSpec(
    val logicalPath: String,
    val url: String,
    val expectedBytes: Int,
    val strictBytes: Boolean,
    val digest: String,
    val fromManifest: Boolean,
)

internal data class ValidatedFontBuffer(
    val buffer: JsAny,
    val byteLength: Int,
    val digest: String,
)

internal class StartupFontParseException(
    val kind: StartupFontKind,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal sealed interface BrowserFontState {
    data object Idle : BrowserFontState
    data class Loading(
        val attempt: Int,
        val loadedBytes: Long,
        val totalBytes: Long,
        val stage: String,
        val progressVisible: Boolean,
    ) : BrowserFontState
    data class Ready(
        val sansFamily: FontFamily,
        val monoFamily: FontFamily,
    ) : BrowserFontState
    data class Failed(
        val attempt: Int,
        val cause: Throwable,
    ) : BrowserFontState
    data class Cancelled(
        val attempt: Int,
    ) : BrowserFontState
}

internal fun shouldShowFontProgress(
    state: BrowserFontState,
    currentAttempt: Int,
    visibleElapsedMs: Long,
    fontsReady: Boolean,
    delayMs: Long = FONT_PROGRESS_DELAY_MS,
): Boolean =
    state is BrowserFontState.Loading &&
        state.attempt == currentAttempt &&
        visibleElapsedMs >= delayMs &&
        !fontsReady

internal sealed interface DomFontFamilyState {
    data object Idle : DomFontFamilyState
    data class Loading(val digest: String) : DomFontFamilyState
    data class Loaded(val digest: String) : DomFontFamilyState
    data class Failed(val digest: String, val diagnostic: String) : DomFontFamilyState
}

private var monotonicFontOwnerId: Long = 0L

internal fun allocateFontOwnerId(): Long = ++monotonicFontOwnerId

/**
 * Matches an arbitrary CSS [FontWeight] (`1..1000`) onto our four prepared weight slots
 * (`0 -> 400`, `1 -> 500`, `2 -> 600`, `3 -> 700`) using CSS Fonts Level 4 weight matching:
 * `< 400` searches down then up (`400`), `400..500` searches up to `500` first, and `> 500`
 * searches up then down (`600` / `700`).
 */
internal fun matchPreparedWeightSlot(weight: FontWeight): Int = when {
    weight.weight <= 400 -> 0
    weight.weight <= 500 -> 1
    weight.weight <= 600 -> 2
    else -> 3
}

internal fun readFaceWghtAxis(face: SkTypeface): Float? =
    face.variations?.firstOrNull { it.tag == "wght" }?.value

internal fun parseFace(bytes: JsAny, n: Int): SkTypeface {
    require(n > 0) { "Font byte length must be positive: $n" }
    val data = Data.makeUninitialized(n)
    try {
        copyFont(loadedWasm, bytes, data.writableData(), n)
        return checkNotNull(FontMgr.default.makeFromData(data, 0)) {
            "FontMgr.default.makeFromData returned null for $n-byte font."
        }
    } finally {
        data.close()
    }
}

internal class PreparedBrowserFontSet private constructor(
    val ownerId: Long,
    val preparedSans: PreparedTypeface,
    val preparedMono: PreparedTypeface,
    val sansFamily: FontFamily,
    val monoFamily: FontFamily,
    val scFaces: List<SkTypeface>,
    val monoRegular: SkTypeface,
    val monoBold: SkTypeface,
    val uniqueOwnedFaces: List<SkTypeface>,
    private val requiredSansSampleText: String,
    private val requiredMonoSampleText: String,
) : AutoCloseable {
    var closed: Boolean = false
        private set

    private val fallbackScope = MainScope()
    private val fallbackFaces = mutableMapOf<BrowserFallback, Pair<String, SkTypeface>>()
    private val loading = mutableSetOf<BrowserFallback>()
    var withFallbacks by mutableStateOf<BrowserFontState.Ready?>(null)
        private set

    fun loadFallbacks(dom: DomFontCoordinator) {
        for (font in BrowserFallback.entries) {
            if (font in fallbackFaces || !loading.add(font)) continue
            fallbackScope.launch {
                try {
                    val spec = font.resolve()
                    val bytes = fetchSupplementalFontDeferred(spec).await()
                    if (closed) return@launch
                    val face = parseFace(bytes, arrayBufferByteLengthJs(bytes))
                    fallbackFaces[font] = "kodex-pf-o$ownerId-${font.name}" to face
                    // New family identities invalidate Compose's cached text layouts. Keep the
                    // alias order independent of download order and reuse every primary face.
                    val extra = BrowserFallback.entries.mapNotNull { fallbackFaces[it] }
                    fun extend(base: PreparedTypeface) = FontFamily(TablePreparedTypeface(
                        Array(PreparedBrowserWeights.size) { slot ->
                            base.faces(PreparedBrowserWeights[slot], FontStyle.Normal) + extra
                        },
                    ))
                    withFallbacks = BrowserFontState.Ready(extend(preparedSans), extend(preparedMono))
                    if (font != BrowserFallback.MATH) dom.scheduleRegistration(font.family, bytes, spec.digest)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    println("Could not load ${font.resourcePath}: ${failure.message}")
                } finally {
                    loading.remove(font)
                }
            }
        }
    }

    fun registerWith(resolver: FontFamily.Resolver) {
        check(!closed) { "Cannot register a closed PreparedBrowserFontSet (ownerId=$ownerId)." }
        for (weight in PreparedBrowserWeights) {
            val expectedSans = preparedSans.faces(weight, FontStyle.Normal)
            val sansLoaded = resolver.resolve(
                fontFamily = sansFamily,
                fontWeight = weight,
                fontStyle = FontStyle.Normal,
                fontSynthesis = FontSynthesis.All,
            ).value as? FontLoadResult
                ?: error("Resolver did not return FontLoadResult for sans weight ${weight.weight}.")
            check(sansLoaded.aliases == expectedSans.map { it.first }) {
                "Unexpected sans aliases for weight ${weight.weight}: ${sansLoaded.aliases}"
            }
            val sansFace = checkNotNull(sansLoaded.typeface) {
                "Resolver returned null sans typeface for weight ${weight.weight}."
            }
            verifyRequiredGlyphs(sansFace, requiredSansSampleText, "registered sans ${weight.weight}")

            val expectedMono = preparedMono.faces(weight, FontStyle.Normal)
            val monoLoaded = resolver.resolve(
                fontFamily = monoFamily,
                fontWeight = weight,
                fontStyle = FontStyle.Normal,
                fontSynthesis = FontSynthesis.All,
            ).value as? FontLoadResult
                ?: error("Resolver did not return FontLoadResult for mono weight ${weight.weight}.")
            check(monoLoaded.aliases == expectedMono.map { it.first }) {
                "Unexpected mono aliases for weight ${weight.weight}: ${monoLoaded.aliases}"
            }
            val monoFace = checkNotNull(monoLoaded.typeface) {
                "Resolver returned null mono typeface for weight ${weight.weight}."
            }
            verifyRequiredGlyphs(monoFace, requiredMonoSampleText, "registered mono ${weight.weight}")
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        fallbackScope.cancel()
        closeOwnedFacesReverse(uniqueOwnedFaces + fallbackFaces.values.map { it.second })
    }

    companion object {
        internal fun build(
            sc: ValidatedFontBuffer,
            monoRegularBuffer: ValidatedFontBuffer,
            monoBoldBuffer: ValidatedFontBuffer,
            ownerId: Long = allocateFontOwnerId(),
            requiredSansSampleText: String = "你好世界A",
            requiredMonoSampleText: String = "A",
            parse: (JsAny, Int) -> SkTypeface = ::parseFace,
        ): PreparedBrowserFontSet {
            val ownedByIdentity = mutableListOf<SkTypeface>()
            fun track(face: SkTypeface): SkTypeface {
                if (ownedByIdentity.none { it === face }) {
                    ownedByIdentity += face
                }
                return face
            }

            try {
                val scBase = try {
                    parse(sc.buffer, sc.byteLength)
                } catch (failure: Throwable) {
                    throw StartupFontParseException(
                        StartupFontKind.SC,
                        "Failed to parse SC font (${sc.byteLength} bytes).",
                        failure,
                    )
                }
                val scClones = try {
                    val weights = intArrayOf(400, 500, 600, 700)
                    val built = ArrayList<SkTypeface>(weights.size)
                    for (w in weights) {
                        val cloned = try {
                            track(scBase.makeClone(SkFontVariation("wght", w.toFloat())))
                        } catch (failure: Throwable) {
                            throw StartupFontParseException(
                                StartupFontKind.SC,
                                "Failed to clone SC font for wght=$w.",
                                failure,
                            )
                        }
                        validateScWeightFace(cloned, w, requiredSansSampleText)
                        built += cloned
                    }
                    built
                } finally {
                    runCatching { scBase.close() }
                }

                val monoReg = try {
                    track(parse(monoRegularBuffer.buffer, monoRegularBuffer.byteLength))
                } catch (failure: Throwable) {
                    throw StartupFontParseException(
                        StartupFontKind.MONO_REGULAR,
                        "Failed to parse monospace regular font (${monoRegularBuffer.byteLength} bytes).",
                        failure,
                    )
                }
                try {
                    verifyRequiredGlyphs(monoReg, requiredMonoSampleText, "mono regular")
                } catch (failure: Throwable) {
                    throw StartupFontParseException(
                        StartupFontKind.MONO_REGULAR,
                        "Monospace regular font failed glyph validation.",
                        failure,
                    )
                }

                val monoBold = try {
                    track(parse(monoBoldBuffer.buffer, monoBoldBuffer.byteLength))
                } catch (failure: Throwable) {
                    throw StartupFontParseException(
                        StartupFontKind.MONO_BOLD,
                        "Failed to parse monospace bold font (${monoBoldBuffer.byteLength} bytes).",
                        failure,
                    )
                }
                try {
                    verifyRequiredGlyphs(monoBold, requiredMonoSampleText, "mono bold")
                } catch (failure: Throwable) {
                    throw StartupFontParseException(
                        StartupFontKind.MONO_BOLD,
                        "Monospace bold font failed glyph validation.",
                        failure,
                    )
                }

                val scTag = sanitizeAliasTag(sc.digest, "sc${sc.byteLength}")
                val monoRegTag = sanitizeAliasTag(monoRegularBuffer.digest, "mr${monoRegularBuffer.byteLength}")
                val monoBoldTag = sanitizeAliasTag(monoBoldBuffer.digest, "mb${monoBoldBuffer.byteLength}")

                val sc400Entry = "kodex-pf-o$ownerId-sc-$scTag-w400" to scClones[0]
                val sc500Entry = "kodex-pf-o$ownerId-sc-$scTag-w500" to scClones[1]
                val sc600Entry = "kodex-pf-o$ownerId-sc-$scTag-w600" to scClones[2]
                val sc700Entry = "kodex-pf-o$ownerId-sc-$scTag-w700" to scClones[3]
                val mono400Entry = "kodex-pf-o$ownerId-mono-$monoRegTag-w400" to monoReg
                val mono700Entry = "kodex-pf-o$ownerId-mono-$monoBoldTag-w700" to monoBold

                val sansTable: Array<List<Pair<String, SkTypeface>>> = arrayOf(
                    listOf(sc400Entry),
                    listOf(sc500Entry),
                    listOf(sc600Entry),
                    listOf(sc700Entry),
                )
                val monoTable: Array<List<Pair<String, SkTypeface>>> = arrayOf(
                    listOf(mono400Entry, sc400Entry),
                    listOf(mono700Entry, sc500Entry),
                    listOf(mono700Entry, sc600Entry),
                    listOf(mono700Entry, sc700Entry),
                )

                val preparedSans = TablePreparedTypeface(sansTable)
                val preparedMono = TablePreparedTypeface(monoTable)
                return PreparedBrowserFontSet(
                    ownerId = ownerId,
                    preparedSans = preparedSans,
                    preparedMono = preparedMono,
                    sansFamily = FontFamily(preparedSans),
                    monoFamily = FontFamily(preparedMono),
                    scFaces = scClones.toList(),
                    monoRegular = monoReg,
                    monoBold = monoBold,
                    uniqueOwnedFaces = ownedByIdentity.toList(),
                    requiredSansSampleText = requiredSansSampleText,
                    requiredMonoSampleText = requiredMonoSampleText,
                )
            } catch (failure: Throwable) {
                runCatching { closeOwnedFacesReverse(ownedByIdentity) }
                throw failure
            }
        }
    }
}

private class TablePreparedTypeface(
    private val table: Array<List<Pair<String, SkTypeface>>>,
) : PreparedTypeface {
    override val fontFamily: FontFamily? = null

    override fun faces(weight: FontWeight, style: FontStyle): List<Pair<String, SkTypeface>> =
        table[matchPreparedWeightSlot(weight)]
}

private fun validateScWeightFace(face: SkTypeface, expectedWeight: Int, sampleText: String) {
    try {
        val hasWghtAxis = face.variationAxes?.any { it.tag == "wght" } == true
        val actualWght = readFaceWghtAxis(face)
        if (hasWghtAxis && actualWght != null) {
            check(abs(actualWght - expectedWeight.toFloat()) <= 0.5f) {
                "Expected SC wght=$expectedWeight, got $actualWght."
            }
        }
        verifyRequiredGlyphs(face, sampleText, "SC $expectedWeight")
    } catch (failure: Throwable) {
        throw StartupFontParseException(
            StartupFontKind.SC,
            "SC font validation failed for weight $expectedWeight: ${failure.message}",
            failure,
        )
    }
}

private fun verifyRequiredGlyphs(face: SkTypeface, sampleText: String, label: String) {
    for (ch in sampleText) {
        val glyph = face.getUTF32Glyph(ch.code)
        check(glyph != 0.toShort()) {
            "$label is missing required glyph U+${ch.code.toString(16).uppercase()} ('$ch')."
        }
    }
}

private fun sanitizeAliasTag(raw: String, fallback: String): String {
    val cleaned = raw.trim().filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }.take(12)
    return cleaned.ifEmpty { fallback }
}

private fun closeOwnedFacesReverse(faces: List<SkTypeface>) {
    var firstFailure: Throwable? = null
    for (index in faces.lastIndex downTo 0) {
        val face = faces[index]
        try {
            if (!face.isClosed) {
                face.close()
            }
        } catch (failure: Throwable) {
            if (firstFailure == null) firstFailure = failure
        }
    }
    if (firstFailure != null) throw firstFailure
}

internal interface DomFontOps {
    fun isDomFontApiAvailable(): Boolean
    fun hasLoadedFontFamily(family: String): Boolean
    fun loadAndAddFontFace(
        family: String,
        buffer: JsAny,
        weightDescriptor: String?,
        digest: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    )
    fun fetchAndLoadFontFace(
        family: String,
        url: String,
        expectedBytes: Int,
        strictBytes: Boolean,
        digest: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    )
}

internal object BrowserDomFontOps : DomFontOps {
    override fun isDomFontApiAvailable(): Boolean = isDomFontApiAvailableImpl()
    override fun hasLoadedFontFamily(family: String): Boolean = hasLoadedDomFontFamilyImpl(family)
    override fun loadAndAddFontFace(
        family: String,
        buffer: JsAny,
        weightDescriptor: String?,
        digest: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        loadAndAddDomFontFace(family, buffer, weightDescriptor, digest, onSuccess, onError)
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
        val request = fetchSupplementalFontDeferred(url, expectedBytes, strictBytes)
        supplementalFontScope.launch {
            try {
                val buffer = request.await()
                loadAndAddFontFace(family, buffer, null, digest, onSuccess, onError)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                onError(failure.message ?: failure.toString())
            }
        }
    }
}

internal class DomFontCoordinator(
    private val ops: DomFontOps = BrowserDomFontOps,
) {
    private val familyStates: MutableMap<String, DomFontFamilyState> = mutableMapOf()

    fun stateOf(family: String): DomFontFamilyState = familyStates[family] ?: DomFontFamilyState.Idle

    fun diagnosticOf(family: String): String? =
        (familyStates[family] as? DomFontFamilyState.Failed)?.diagnostic

    /**
     * Synchronously hands [scBuffer] to `FontFace` construction before returning so callers can
     * immediately drop Compose-side references, while actual font decode/registration runs
     * asynchronously and independently of Math.
     */
    fun scheduleScRegistration(scBuffer: JsAny, digest: String) =
        scheduleRegistration(DOM_SC_FONT_FAMILY, scBuffer, digest, "100 900")

    fun scheduleRegistration(family: String, buffer: JsAny, digest: String, weight: String? = null) {
        scheduleFamilyRegistration(family, digest) { onSuccess, onError ->
            ops.loadAndAddFontFace(
                family = family,
                buffer = buffer,
                weightDescriptor = weight,
                digest = digest,
                onSuccess = onSuccess,
                onError = onError,
            )
        }
    }

    /** Independently fetches and registers the Math DOM font without ever blocking SC or Compose. */
    fun scheduleMathRegistration(spec: ResolvedFontAssetSpec) {
        val digest = spec.digest
        scheduleFamilyRegistration(DOM_MATH_FONT_FAMILY, digest) { onSuccess, onError ->
            ops.fetchAndLoadFontFace(
                family = DOM_MATH_FONT_FAMILY,
                url = spec.url,
                expectedBytes = spec.expectedBytes,
                strictBytes = spec.strictBytes,
                digest = digest,
                onSuccess = onSuccess,
                onError = onError,
            )
        }
    }

    private fun scheduleFamilyRegistration(
        family: String,
        digest: String,
        start: (onSuccess: () -> Unit, onError: (String) -> Unit) -> Unit,
    ) {
        val current = familyStates[family]
        if (current is DomFontFamilyState.Loaded && current.digest == digest) return
        if (current is DomFontFamilyState.Loading && current.digest == digest) return
        if (!ops.isDomFontApiAvailable()) {
            familyStates[family] = DomFontFamilyState.Failed(digest, "DOM FontFace API unavailable.")
            return
        }
        if (ops.hasLoadedFontFamily(family)) {
            familyStates[family] = DomFontFamilyState.Loaded(digest)
            return
        }
        familyStates[family] = DomFontFamilyState.Loading(digest)
        val onSuccess: () -> Unit = {
            familyStates[family] = DomFontFamilyState.Loaded(digest)
        }
        val onError: (String) -> Unit = { reason ->
            familyStates[family] = DomFontFamilyState.Failed(digest, reason)
        }
        start(onSuccess, onError)
    }
}

internal data class SpeculativeStartupFontsSlot(
    val ready: Boolean,
    val buffers: Map<StartupFontKind, ValidatedFontBuffer>?,
    val promise: Promise<JsAny?>?,
)

internal data class AssetRepairOutcome(
    val ok: Boolean,
    val repaired: Boolean,
    val reloadDirect: Boolean,
    val reason: String?,
)

internal interface BrowserFontPlatformOps {
    fun resolveStartupSpec(kind: StartupFontKind): ResolvedFontAssetSpec
    fun resolveMathSpec(): ResolvedFontAssetSpec
    fun isSkikoReadySync(): Boolean
    suspend fun awaitSkikoReady()
    fun takeSpeculativeStartupFonts(specs: Map<StartupFontKind, ResolvedFontAssetSpec>): SpeculativeStartupFontsSlot?
    suspend fun awaitSpeculativeStartupFonts(
        promise: Promise<JsAny?>,
        specs: Map<StartupFontKind, ResolvedFontAssetSpec>,
    ): Map<StartupFontKind, ValidatedFontBuffer>?
    suspend fun fetchStartupFont(
        spec: ResolvedFontAssetSpec,
        cacheReload: Boolean,
        registerController: (JsAny) -> Unit,
        onReceivedBytes: (Int) -> Unit,
    ): ValidatedFontBuffer
    fun abortController(controller: JsAny)
    fun donateStartupFontBuffer(logicalPath: String, buffer: JsAny)
    suspend fun repairAsset(logicalPath: String): AssetRepairOutcome
    fun notifyFontLoadFailed()
    fun scheduleFrame(callback: () -> Unit): Int
    fun cancelFrame(id: Int)
}

internal object LiveBrowserFontPlatformOps : BrowserFontPlatformOps {
    override fun resolveStartupSpec(kind: StartupFontKind): ResolvedFontAssetSpec =
        resolveFontAssetSpec(kind.resourcePath, kind.logicalPath, kind.fallbackBytes)

    override fun resolveMathSpec(): ResolvedFontAssetSpec = BrowserFallback.MATH.resolve()

    override fun isSkikoReadySync(): Boolean = isSkikoReadySyncJs(loadedWasm)

    override suspend fun awaitSkikoReady() {
        awaitSkiko.await<JsAny?>()
        check(isSkikoReadySyncJs(loadedWasm)) { "Skiko runtime resolved without a valid Wasm memory buffer." }
    }

    override fun takeSpeculativeStartupFonts(
        specs: Map<StartupFontKind, ResolvedFontAssetSpec>,
    ): SpeculativeStartupFontsSlot? {
        val raw = takeSpeculativeStartupFontsState() ?: return null
        val rawBuffers = raw.buffers
        if (raw.ready && rawBuffers != null) {
            val extracted = extractSpeculativeBuffers(rawBuffers, specs) ?: return null
            return SpeculativeStartupFontsSlot(ready = true, buffers = extracted, promise = null)
        }
        val promise = raw.promise ?: return null
        return SpeculativeStartupFontsSlot(ready = false, buffers = null, promise = promise)
    }

    override suspend fun awaitSpeculativeStartupFonts(
        promise: Promise<JsAny?>,
        specs: Map<StartupFontKind, ResolvedFontAssetSpec>,
    ): Map<StartupFontKind, ValidatedFontBuffer>? {
        val resolved = try {
            promise.await<JsAny?>()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        } ?: return null
        return extractSpeculativeBuffers(resolved, specs)
    }

    override suspend fun fetchStartupFont(
        spec: ResolvedFontAssetSpec,
        cacheReload: Boolean,
        registerController: (JsAny) -> Unit,
        onReceivedBytes: (Int) -> Unit,
    ): ValidatedFontBuffer {
        val controller = createBrowserAbortController()
        registerController(controller)
        try {
            val buffer = fetchFontArrayBuffer(
                url = spec.url,
                controller = controller,
                expectedDecodedBytes = spec.expectedBytes,
                strictExpectedBytes = spec.strictBytes,
                cacheReload = cacheReload,
                onReceivedBytes = onReceivedBytes,
            )
            val actualLen = arrayBufferByteLengthJs(buffer)
            check(actualLen > 0) { "Empty font buffer received for ${spec.logicalPath}." }
            if (spec.strictBytes) {
                check(actualLen == spec.expectedBytes) {
                    "Decoded byte length mismatch for ${spec.logicalPath}: expected ${spec.expectedBytes}, got $actualLen."
                }
            }
            return ValidatedFontBuffer(buffer = buffer, byteLength = actualLen, digest = spec.digest)
        } finally {
            abortBrowserController(controller)
        }
    }

    override fun abortController(controller: JsAny) {
        abortBrowserController(controller)
    }

    override fun donateStartupFontBuffer(logicalPath: String, buffer: JsAny) {
        donateStartupFontBufferImpl(logicalPath, buffer)
    }

    override suspend fun repairAsset(logicalPath: String): AssetRepairOutcome =
        repairBrowserAsset(logicalPath)

    override fun notifyFontLoadFailed() {
        notifyFontLoadFailedImpl()
    }

    override fun scheduleFrame(callback: () -> Unit): Int = scheduleAnimationFrame(callback)

    override fun cancelFrame(id: Int) {
        cancelAnimationFrame(id)
    }
}

internal fun resolveFontAssetSpec(
    resourcePath: String,
    logicalPath: String,
    fallbackBytes: Int,
): ResolvedFontAssetSpec {
    val meta = resolveBrowserAssetMeta(logicalPath)
    if (meta != null && meta.bytes > 0 && meta.url.isNotEmpty()) {
        return ResolvedFontAssetSpec(
            logicalPath = logicalPath,
            url = meta.url,
            expectedBytes = meta.bytes,
            strictBytes = true,
            digest = meta.sha256,
            fromManifest = true,
        )
    }
    val url = resolveDomResourceUriJs(Res.getUri(resourcePath))
    return ResolvedFontAssetSpec(
        logicalPath = logicalPath,
        url = url,
        expectedBytes = fallbackBytes,
        strictBytes = false,
        digest = "pkg-$fallbackBytes",
        fromManifest = false,
    )
}

private fun extractSpeculativeBuffers(
    rawMap: JsAny,
    specs: Map<StartupFontKind, ResolvedFontAssetSpec>,
): Map<StartupFontKind, ValidatedFontBuffer>? {
    val result = LinkedHashMap<StartupFontKind, ValidatedFontBuffer>(3)
    for (kind in StartupFontKind.entries) {
        val spec = specs.getValue(kind)
        val buf = getBufferFromMapJs(rawMap, spec.logicalPath) ?: return null
        val len = arrayBufferByteLengthJs(buf)
        if (len <= 0 || (spec.strictBytes && len != spec.expectedBytes)) return null
        result[kind] = ValidatedFontBuffer(buffer = buf, byteLength = len, digest = spec.digest)
    }
    return result
}

internal class DocumentBrowserFontOwner(
    private val ops: BrowserFontPlatformOps = LiveBrowserFontPlatformOps,
    val domFonts: DomFontCoordinator = DomFontCoordinator(),
    private val progressDelayMs: Long = FONT_PROGRESS_DELAY_MS,
    private val buildFontSet: (
        sc: ValidatedFontBuffer,
        monoRegular: ValidatedFontBuffer,
        monoBold: ValidatedFontBuffer,
    ) -> PreparedBrowserFontSet = { sc, monoReg, monoBold ->
        PreparedBrowserFontSet.build(sc = sc, monoRegularBuffer = monoReg, monoBoldBuffer = monoBold)
    },
    private val registerFontSet: (PreparedBrowserFontSet, FontFamily.Resolver) -> Unit = { set, resolver ->
        set.registerWith(resolver)
    },
) {
    var publishedFontSet: PreparedBrowserFontSet? = null
        private set

    private val validatedStartupBuffers: MutableMap<String, ValidatedFontBuffer> = mutableMapOf()
    private var pendingSpeculativePromise: Promise<JsAny?>? = null
    private var currentAttempt: Int = 0
    private var currentState: BrowserFontState = BrowserFontState.Idle
    private var inFlightAttempt: Int? = null

    val validatedBufferCount: Int
        get() = validatedStartupBuffers.size

    val state: BrowserFontState
        get() = currentState

    fun activeAttempt(): Int = currentAttempt

    fun canStartRetry(): Boolean = inFlightAttempt == null && currentState is BrowserFontState.Failed

    private fun handOffDomFontsAndReleaseComposeBuffers(scSpec: ResolvedFontAssetSpec) {
        validatedStartupBuffers[scSpec.url]?.let { scBuf ->
            domFonts.scheduleScRegistration(scBuf.buffer, scSpec.digest)
        }
        if (ops === LiveBrowserFontPlatformOps) publishedFontSet?.loadFallbacks(domFonts)
        domFonts.scheduleMathRegistration(ops.resolveMathSpec())
        validatedStartupBuffers.clear()
    }

    /**
     * Fast frame-0 synchronous path:
     * 1. If the document font set is already published, register it on [resolver] without re-reading bytes.
     * 2. If speculative hot preload already resolved during auth and Skiko is ready, parse, publish,
     *    register, hand off SC to DOM, release Compose buffer references, and return [BrowserFontState.Ready]
     *    synchronously so zero loading frames are ever emitted.
     */
    fun tryCompleteSynchronously(resolver: FontFamily.Resolver): BrowserFontState? {
        val existing = publishedFontSet
        if (existing != null && !existing.closed) {
            return try {
                registerFontSet(existing, resolver)
                handOffDomFontsAndReleaseComposeBuffers(ops.resolveStartupSpec(StartupFontKind.SC))
                val ready = BrowserFontState.Ready(existing.sansFamily, existing.monoFamily)
                currentState = ready
                ready
            } catch (failure: Throwable) {
                // Keep the published font set intact for retry with the same aliases.
                ops.notifyFontLoadFailed()
                val attempt = ++currentAttempt
                val failed = BrowserFontState.Failed(attempt, failure)
                currentState = failed
                failed
            }
        }

        val specs = StartupFontKind.entries.associateWith { ops.resolveStartupSpec(it) }
        val slot = ops.takeSpeculativeStartupFonts(specs)
        if (slot != null && !slot.ready) {
            // Preserve the single-flight speculative promise for the immediately following async loadAttempt.
            pendingSpeculativePromise = slot.promise
            return null
        }

        val readyBuffers = slot?.buffers ?: return null
        for ((kind, buffer) in readyBuffers) {
            validatedStartupBuffers[specs.getValue(kind).url] = buffer
        }
        if (!ops.isSkikoReadySync()) {
            return null
        }

        val scSpec = specs.getValue(StartupFontKind.SC)
        val built = try {
            buildFontSet(
                readyBuffers.getValue(StartupFontKind.SC),
                readyBuffers.getValue(StartupFontKind.MONO_REGULAR),
                readyBuffers.getValue(StartupFontKind.MONO_BOLD),
            )
        } catch (parseFailure: StartupFontParseException) {
            // Corrupt speculative cache entry: evict only the offending key and let async loadAttempt repair it.
            validatedStartupBuffers.remove(specs.getValue(parseFailure.kind).url)
            return null
        } catch (_: Throwable) {
            return null
        }

        publishedFontSet = built
        return try {
            registerFontSet(built, resolver)
            // Hand off scBuffer to DOM BEFORE clearing Compose-side buffer references.
            handOffDomFontsAndReleaseComposeBuffers(scSpec)
            val ready = BrowserFontState.Ready(built.sansFamily, built.monoFamily)
            currentState = ready
            ready
        } catch (failure: Throwable) {
            // Registration failed after publish: keep built faces intact for retry with identical aliases.
            ops.notifyFontLoadFailed()
            val attempt = ++currentAttempt
            val failed = BrowserFontState.Failed(attempt, failure)
            currentState = failed
            failed
        }
    }

    /** Continue the shell's visible wait on first mount. A font retry starts a new wait. */
    suspend fun loadInto(
        resolver: FontFamily.Resolver,
        onState: (BrowserFontState) -> Unit,
    ) {
        val attempt = ++currentAttempt
        inFlightAttempt = attempt
        val activeControllers = mutableListOf<JsAny>()
        var pendingFrameId: Int? = null
        var frameDisposed = false

        fun cancelPendingFrame() {
            frameDisposed = true
            pendingFrameId?.let(ops::cancelFrame)
            pendingFrameId = null
        }

        fun emitIfCurrent(next: BrowserFontState) {
            if (attempt != currentAttempt) return
            if (currentState is BrowserFontState.Ready && next !is BrowserFontState.Ready) return
            currentState = next
            onState(next)
        }

        // Fast re-registration path if font set was already published (e.g., retry after partial registration failure).
        val existingPublished = publishedFontSet
        if (existingPublished != null && !existingPublished.closed) {
            try {
                ops.awaitSkikoReady()
                currentCoroutineContext().ensureActive()
                registerFontSet(existingPublished, resolver)
                handOffDomFontsAndReleaseComposeBuffers(ops.resolveStartupSpec(StartupFontKind.SC))
                emitIfCurrent(BrowserFontState.Ready(existingPublished.sansFamily, existingPublished.monoFamily))
            } catch (cancelled: CancellationException) {
                cancelPendingFrame()
                if (attempt == currentAttempt && currentState !is BrowserFontState.Ready) {
                    val cancelledState = BrowserFontState.Cancelled(attempt)
                    currentState = cancelledState
                    onState(cancelledState)
                }
                throw cancelled
            } catch (failure: Throwable) {
                cancelPendingFrame()
                ops.notifyFontLoadFailed()
                emitIfCurrent(BrowserFontState.Failed(attempt, failure))
            } finally {
                if (inFlightAttempt == attempt) inFlightAttempt = null
            }
            return
        }

        val specs = StartupFontKind.entries.associateWith { ops.resolveStartupSpec(it) }
        val totalBytes = specs.values.sumOf { it.expectedBytes.toLong() }.coerceAtLeast(1L)
        val receivedByFile = LongArray(StartupFontKind.entries.size)
        for (kind in StartupFontKind.entries) {
            val cached = validatedStartupBuffers[specs.getValue(kind).url]
            if (cached != null) {
                receivedByFile[kind.ordinal] = cached.byteLength.toLong()
            }
        }
        val revealDelayMs = if (attempt == 1) {
            remainingBootProgressDelayMs(progressDelayMs.toDouble()).toLong()
        } else {
            progressDelayMs
        }
        var progressVisible = revealDelayMs <= 0L
        var stage = "Loading interface fonts…"
        var finishedLoading = false

        fun currentLoadedBytes(): Long = receivedByFile.sum().coerceAtMost(totalBytes)

        fun emitLoadingNow() {
            if (finishedLoading || attempt != currentAttempt || currentState is BrowserFontState.Ready) return
            emitIfCurrent(
                BrowserFontState.Loading(
                    attempt = attempt,
                    loadedBytes = currentLoadedBytes(),
                    totalBytes = totalBytes,
                    stage = stage,
                    progressVisible = progressVisible,
                ),
            )
        }

        fun scheduleProgressEmit() {
            if (finishedLoading || frameDisposed || pendingFrameId != null) return
            pendingFrameId = ops.scheduleFrame {
                pendingFrameId = null
                if (!frameDisposed && !finishedLoading) {
                    emitLoadingNow()
                }
            }
        }

        emitLoadingNow()

        try {
            coroutineScope {
                val visibleDelayJob = if (progressVisible) null else launch {
                    delay(revealDelayMs)
                    if (!finishedLoading && attempt == currentAttempt && currentState !is BrowserFontState.Ready) {
                        progressVisible = true
                        emitLoadingNow()
                    }
                }

                try {
                    // 1. Consume single-flight speculative preload once if available, releasing handle immediately.
                    val speculativePromise = pendingSpeculativePromise.also { pendingSpeculativePromise = null }
                        ?: ops.takeSpeculativeStartupFonts(specs)?.let { slot ->
                            if (slot.ready && slot.buffers != null) {
                                for ((kind, buffer) in slot.buffers) {
                                    validatedStartupBuffers[specs.getValue(kind).url] = buffer
                                    receivedByFile[kind.ordinal] = buffer.byteLength.toLong()
                                }
                                null
                            } else {
                                slot.promise
                            }
                        }

                    if (speculativePromise != null) {
                        val preloaded = ops.awaitSpeculativeStartupFonts(speculativePromise, specs)
                        if (preloaded != null) {
                            for ((kind, buffer) in preloaded) {
                                validatedStartupBuffers[specs.getValue(kind).url] = buffer
                                receivedByFile[kind.ordinal] = buffer.byteLength.toLong()
                            }
                        }
                    }

                    // 2. Parallel read of any startup fonts not yet in validatedStartupBuffers.
                    val repairedThisAttempt = mutableSetOf<StartupFontKind>()
                    val fetchedBuffers = fetchAllMissingStartupFonts(
                        scope = this,
                        specs = specs,
                        repairedThisAttempt = repairedThisAttempt,
                        registerController = { controller -> activeControllers += controller },
                        onProgress = { kind, received ->
                            val clamped = received.toLong().coerceAtLeast(0L)
                            if (clamped != receivedByFile[kind.ordinal]) {
                                receivedByFile[kind.ordinal] = clamped
                                scheduleProgressEmit()
                            }
                        },
                    )

                    currentCoroutineContext().ensureActive()
                    cancelPendingFrame()
                    stage = "Initializing fonts…"
                    emitLoadingNow()

                    // 3. Await Skiko readiness (propagating rejection cleanly instead of hanging).
                    ops.awaitSkikoReady()
                    currentCoroutineContext().ensureActive()

                    // 4. Synchronous build + validation + single publish, with bounded 1-per-key repair on corrupt TTF.
                    val builtSet = buildWithBoundedParseRepair(
                        specs = specs,
                        initialBuffers = fetchedBuffers,
                        repairedThisAttempt = repairedThisAttempt,
                        registerController = { controller -> activeControllers += controller },
                    )

                    if (!currentCoroutineContext().isActive || attempt != currentAttempt) {
                        if (publishedFontSet !== builtSet) {
                            builtSet.close()
                        }
                        throw CancellationException("Font loading attempt $attempt superseded before publish.")
                    }

                    publishedFontSet = builtSet
                    registerFontSet(builtSet, resolver)

                    // 5. Hand off scBuffer to DOM BEFORE clearing Compose-side buffer references.
                    val scSpec = specs.getValue(StartupFontKind.SC)
                    handOffDomFontsAndReleaseComposeBuffers(scSpec)

                    finishedLoading = true
                    cancelPendingFrame()
                    emitIfCurrent(BrowserFontState.Ready(builtSet.sansFamily, builtSet.monoFamily))
                } finally {
                    visibleDelayJob?.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            finishedLoading = true
            cancelPendingFrame()
            abortAll(activeControllers)
            if (attempt == currentAttempt && currentState !is BrowserFontState.Ready) {
                val cancelledState = BrowserFontState.Cancelled(attempt)
                currentState = cancelledState
                onState(cancelledState)
            }
            throw cancelled
        } catch (failure: Throwable) {
            finishedLoading = true
            cancelPendingFrame()
            abortAll(activeControllers)
            if (attempt == currentAttempt && currentState !is BrowserFontState.Ready) {
                ops.notifyFontLoadFailed()
                emitIfCurrent(BrowserFontState.Failed(attempt, failure))
            }
        } finally {
            cancelPendingFrame()
            abortAll(activeControllers)
            if (inFlightAttempt == attempt) inFlightAttempt = null
        }
    }

    private suspend fun fetchAllMissingStartupFonts(
        scope: CoroutineScope,
        specs: Map<StartupFontKind, ResolvedFontAssetSpec>,
        repairedThisAttempt: MutableSet<StartupFontKind>,
        registerController: (JsAny) -> Unit,
        onProgress: (StartupFontKind, Int) -> Unit,
    ): MutableMap<StartupFontKind, ValidatedFontBuffer> {
        val deferredByKind = StartupFontKind.entries.associateWith { kind ->
            scope.async {
                val spec = specs.getValue(kind)
                validatedStartupBuffers[spec.url]?.let { cached ->
                    onProgress(kind, cached.byteLength)
                    return@async cached
                }
                val loaded = fetchWithBoundedRepair(
                    kind = kind,
                    spec = spec,
                    repairedThisAttempt = repairedThisAttempt,
                    registerController = registerController,
                    onProgress = { received -> onProgress(kind, received) },
                )
                validatedStartupBuffers[spec.url] = loaded
                if (spec.fromManifest) {
                    ops.donateStartupFontBuffer(spec.logicalPath, loaded.buffer)
                }
                loaded
            }
        }
        val result = LinkedHashMap<StartupFontKind, ValidatedFontBuffer>(3)
        for (kind in StartupFontKind.entries) {
            result[kind] = deferredByKind.getValue(kind).await()
        }
        return result
    }

    private suspend fun fetchWithBoundedRepair(
        kind: StartupFontKind,
        spec: ResolvedFontAssetSpec,
        repairedThisAttempt: MutableSet<StartupFontKind>,
        registerController: (JsAny) -> Unit,
        onProgress: (Int) -> Unit,
    ): ValidatedFontBuffer {
        return try {
            ops.fetchStartupFont(
                spec = spec,
                cacheReload = false,
                registerController = registerController,
                onReceivedBytes = onProgress,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (firstFailure: Throwable) {
            val cacheReload = repairStartupAssetForRetry(kind, spec, repairedThisAttempt)
                ?: throw IllegalStateException("Could not load ${spec.logicalPath}.", firstFailure)
            try {
                ops.fetchStartupFont(
                    spec = spec,
                    cacheReload = cacheReload,
                    registerController = registerController,
                    onReceivedBytes = onProgress,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (secondFailure: Throwable) {
                throw IllegalStateException("Could not load ${spec.logicalPath} after repair.", secondFailure)
            }
        }
    }

    /**
     * Repairs [spec] at most once for [kind] during this load attempt.
     *
     * @return the `cacheReload` flag for the retrying fetch, or `null` when this attempt must not
     *   refetch because the asset is not manifest-backed, was already repaired for this kind, or
     *   the repair did not succeed.
     */
    private suspend fun repairStartupAssetForRetry(
        kind: StartupFontKind,
        spec: ResolvedFontAssetSpec,
        repairedThisAttempt: MutableSet<StartupFontKind>,
    ): Boolean? {
        if (!spec.fromManifest || !repairedThisAttempt.add(kind)) return null
        val repair = ops.repairAsset(spec.logicalPath)
        if (!repair.ok) return null
        return !repair.repaired
    }

    private suspend fun buildWithBoundedParseRepair(
        specs: Map<StartupFontKind, ResolvedFontAssetSpec>,
        initialBuffers: MutableMap<StartupFontKind, ValidatedFontBuffer>,
        repairedThisAttempt: MutableSet<StartupFontKind>,
        registerController: (JsAny) -> Unit,
    ): PreparedBrowserFontSet {
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return buildFontSet(
                    initialBuffers.getValue(StartupFontKind.SC),
                    initialBuffers.getValue(StartupFontKind.MONO_REGULAR),
                    initialBuffers.getValue(StartupFontKind.MONO_BOLD),
                )
            } catch (parseFailure: StartupFontParseException) {
                val badKind = parseFailure.kind
                val badSpec = specs.getValue(badKind)
                validatedStartupBuffers.remove(badSpec.url)
                val cacheReload = repairStartupAssetForRetry(badKind, badSpec, repairedThisAttempt)
                    ?: throw parseFailure
                val healed = ops.fetchStartupFont(
                    spec = badSpec,
                    cacheReload = cacheReload,
                    registerController = registerController,
                    onReceivedBytes = {},
                )
                validatedStartupBuffers[badSpec.url] = healed
                initialBuffers[badKind] = healed
                ops.donateStartupFontBuffer(badSpec.logicalPath, healed.buffer)
            }
        }
    }

    private fun abortAll(controllers: MutableList<JsAny>) {
        for (controller in controllers) {
            runCatching { ops.abortController(controller) }
        }
        controllers.clear()
    }

    /** Explicit host/test disposal: call ONLY after unmounting Compose scenes & releasing resolver refs. */
    fun closePublishedForShutdown() {
        val current = publishedFontSet
        publishedFontSet = null
        validatedStartupBuffers.clear()
        pendingSpeculativePromise = null
        current?.close()
    }
}

internal val defaultDocumentBrowserFontOwner: DocumentBrowserFontOwner = DocumentBrowserFontOwner()

@JsName("globalThis")
internal external object ThemeGlobalThis : JsAny {
    val window: Window?
    val document: Document?
    val location: Location?
    val kodexBrowserAuth: ThemeBrowserAuthJs?
    val __kodexBootGuard: ThemeBootGuardJs?
    fun fetch(input: String, init: JsAny?): Promise<Response>
    fun requestAnimationFrame(callback: (Double) -> Unit): Int
    fun cancelAnimationFrame(handle: Int)
    fun setTimeout(handler: () -> JsAny?, timeout: Int): Int
    fun clearTimeout(handle: Int)
}

internal external interface ThemeBrowserAuthJs : JsAny {
    fun diagnosticText(text: String): JsAny?
    fun resolveAssetMeta(path: String): JsAny?
    fun takeSpeculativeStartupFontsState(): JsAny?
    fun submitStartupFontBuffer(path: String, buffer: JsAny)
    fun onFontLoadFailed()
    fun repairAsset(path: String): Promise<JsAny?>
    fun fetchFontBytes(
        url: String,
        expectedDecodedBytes: Int,
        strictExpectedBytes: Boolean,
        cacheReload: Boolean,
        signal: JsAny,
        onReceivedBytes: (Int) -> Unit,
    ): Promise<JsAny?>?
}

internal external interface ThemeBootGuardJs : JsAny {
    fun remainingProgressDelayMs(): JsAny?
}

@JsName("Object")
private external class ThemePlainObject : JsAny

@JsName("Reflect")
internal external object ThemeReflect : JsAny {
    fun get(target: JsAny, propertyKey: String): JsAny?
}

@JsName("Function")
internal external class ThemeJsFunction : JsAny

@JsName("String")
private external fun themeJsToString(value: JsAny?): String

private external interface SkikoLoadedWasmJs : JsAny { @JsName("_") val internal: SkikoInternalJs? }
private external interface SkikoInternalJs : JsAny { val memory: SkikoMemoryJs? }
private external interface SkikoMemoryJs : JsAny { val buffer: JsAny? }
private external interface JsArrayBufferSize : JsAny { val byteLength: Double }

@JsName("Uint8Array")
private external class LargeOffsetUint8Array(buffer: ArrayBuffer, byteOffset: Double, length: Int) : JsAny {
    fun set(array: Uint8Array)
}

private external interface SliceableUint8Array : JsAny { fun slice(start: Int, end: Int): Uint8Array }
private external interface ThemeFetchInitJs : JsAny { var signal: JsAny; var cache: RequestCache }
private external interface JsFontFaceDescriptors : JsAny { var weight: String }

@JsName("FontFace")
private external class BrowserFontFace : JsAny {
    constructor(family: String, source: JsAny)
    constructor(family: String, source: JsAny, descriptors: JsFontFaceDescriptors)
    fun load(): Promise<BrowserFontFace>
}

private external interface JsFontFaceSet : JsAny {
    fun add(face: BrowserFontFace)
    fun values(): JsFontFaceIterator?
    fun forEach(callback: (JsAny?) -> Unit)
}
private external interface JsFontFaceIterator : JsAny { fun next(): JsFontFaceIteratorResult }
private external interface JsFontFaceIteratorResult : JsAny { val done: JsBoolean?; val value: JsAny? }
private external interface DomFontsUpdatedDetailJs : JsAny { var family: String; var digest: String }

internal data class BrowserAssetMeta(
    val path: String,
    val url: String,
    val sha256: String,
    val bytes: Int,
    val role: String,
    val mime: String,
)

private data class SpeculativeStartupFontsRawState(
    val ready: Boolean,
    val buffers: JsAny?,
    val promise: Promise<JsAny?>?,
)

private fun remainingBootProgressDelayMs(fallback: Double): Double {
    val guard = ThemeGlobalThis.__kodexBootGuard ?: return fallback
    if (ThemeReflect.get(guard, "remainingProgressDelayMs") !is ThemeJsFunction) return fallback
    val value = runCatching { (guard.remainingProgressDelayMs() as? JsNumber)?.toDouble() }.getOrNull()
    return if (value != null && value.isFinite()) value else fallback
}

private fun skikoMemoryBufferOrNull(api: JsAny?): ArrayBuffer? =
    runCatching { api?.unsafeCast<SkikoLoadedWasmJs>()?.internal?.memory?.buffer as? ArrayBuffer }.getOrNull()

private fun copyFont(api: JsAny, bytes: JsAny, ptr: Int, n: Int) {
    val memBuffer = skikoMemoryBufferOrNull(api)
    val sourceBuffer = bytes as? ArrayBuffer
    val sourceLen = browserArrayBufferLength(bytes)
    val start = ptr.toUInt().toDouble()
    val memByteLength = memBuffer?.unsafeCast<JsArrayBufferSize>()?.byteLength ?: 0.0
    if (memBuffer == null || sourceBuffer == null || n <= 0 || sourceLen != n ||
        start <= 0.0 || !memByteLength.isFinite() || start + n.toDouble() > memByteLength
    ) {
        throw IllegalArgumentException("Invalid font span")
    }
    LargeOffsetUint8Array(memBuffer, start, n).set(Uint8Array(sourceBuffer))
}

internal fun isSkikoReadySyncJs(api: JsAny): Boolean =
    skikoMemoryBufferOrNull(api) != null

internal fun skikoMemoryByteLengthJs(api: JsAny): Int =
    skikoMemoryBufferOrNull(api)?.byteLength ?: 0

internal fun resolveBrowserAssetMeta(path: String): BrowserAssetMeta? {
    val auth = ThemeGlobalThis.kodexBrowserAuth ?: return null
    if (ThemeReflect.get(auth, "resolveAssetMeta") !is ThemeJsFunction) return null
    val raw = runCatching { auth.resolveAssetMeta(path) }.getOrNull() ?: return null
    val url = (ThemeReflect.get(raw, "url") as? JsString)?.toString() ?: return null
    val sha256 = (ThemeReflect.get(raw, "sha256") as? JsString)?.toString() ?: return null
    val bytesNum = (ThemeReflect.get(raw, "bytes") as? JsNumber)?.toDouble() ?: return null
    if (!bytesNum.isFinite() || bytesNum < 0.0 || bytesNum > Int.MAX_VALUE.toDouble()) return null
    val resolvedPath = (ThemeReflect.get(raw, "path") as? JsString)?.toString() ?: path
    val role = (ThemeReflect.get(raw, "role") as? JsString)?.toString().orEmpty()
    val mime = (ThemeReflect.get(raw, "mime") as? JsString)?.toString().orEmpty()
    return BrowserAssetMeta(resolvedPath, url, sha256, bytesNum.toInt(), role, mime)
}

private fun takeSpeculativeStartupFontsState(): SpeculativeStartupFontsRawState? {
    val auth = ThemeGlobalThis.kodexBrowserAuth ?: return null
    if (ThemeReflect.get(auth, "takeSpeculativeStartupFontsState") !is ThemeJsFunction) return null
    val state = runCatching { auth.takeSpeculativeStartupFontsState() }.getOrNull() ?: return null
    val ready = (ThemeReflect.get(state, "ready") as? JsBoolean)?.toBoolean() == true
    val buffers = ThemeReflect.get(state, "buffers")
    val rawPromise = ThemeReflect.get(state, "promise")
    val promise = if (rawPromise is Promise<*>) rawPromise.unsafeCast<Promise<JsAny?>>() else null
    return SpeculativeStartupFontsRawState(ready = ready, buffers = buffers, promise = promise)
}

internal fun getBufferFromMapJs(buffers: JsAny?, key: String): JsAny? =
    if (buffers == null) null else runCatching { ThemeReflect.get(buffers, key) as? ArrayBuffer }.getOrNull()

internal fun arrayBufferByteLengthJs(buffer: JsAny?): Int =
    browserArrayBufferLength(buffer)

internal fun resolveDomResourceUriJs(uri: String): String {
    val locationHref = ThemeGlobalThis.location?.href
    val relative = if (locationHref != null && uri.startsWith(locationHref)) uri.substring(locationHref.length) else uri
    val baseUri = ThemeGlobalThis.document?.baseURI ?: locationHref ?: return uri
    return URL(relative, baseUri).href
}

private fun donateStartupFontBufferImpl(path: String, buffer: JsAny) {
    val auth = ThemeGlobalThis.kodexBrowserAuth ?: return
    if (ThemeReflect.get(auth, "submitStartupFontBuffer") !is ThemeJsFunction) return
    runCatching { auth.submitStartupFontBuffer(path, buffer) }
}

private fun notifyFontLoadFailedImpl() {
    val auth = ThemeGlobalThis.kodexBrowserAuth ?: return
    if (ThemeReflect.get(auth, "onFontLoadFailed") is ThemeJsFunction) runCatching { auth.onFontLoadFailed() }
}

private suspend fun repairBrowserAsset(path: String): AssetRepairOutcome {
    val auth = ThemeGlobalThis.kodexBrowserAuth
    if (auth == null || ThemeReflect.get(auth, "repairAsset") !is ThemeJsFunction) {
        return AssetRepairOutcome(ok = false, repaired = false, reloadDirect = false, reason = "repair-unavailable")
    }
    return try {
        val raw = auth.repairAsset(path).await<JsAny?>()
        if (raw == null) {
            AssetRepairOutcome(ok = false, repaired = false, reloadDirect = false, reason = "repair-empty")
        } else {
            AssetRepairOutcome(
                ok = (ThemeReflect.get(raw, "ok") as? JsBoolean)?.toBoolean() == true,
                repaired = (ThemeReflect.get(raw, "repaired") as? JsBoolean)?.toBoolean() == true,
                reloadDirect = (ThemeReflect.get(raw, "reloadDirect") as? JsBoolean)?.toBoolean() == true,
                reason = (ThemeReflect.get(raw, "reason") as? JsString)?.toString(),
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        AssetRepairOutcome(
            ok = false,
            repaired = false,
            reloadDirect = false,
            reason = failure.message ?: failure.toString(),
        )
    }
}

private fun scheduleAnimationFrame(cb: () -> Unit): Int {
    if (ThemeReflect.get(ThemeGlobalThis, "requestAnimationFrame") is ThemeJsFunction) {
        return ThemeGlobalThis.requestAnimationFrame { cb() }
    }
    return ThemeGlobalThis.setTimeout({ cb(); null }, 16)
}

private fun cancelAnimationFrame(id: Int) {
    if (ThemeReflect.get(ThemeGlobalThis, "cancelAnimationFrame") is ThemeJsFunction) {
        ThemeGlobalThis.cancelAnimationFrame(id)
    } else {
        ThemeGlobalThis.clearTimeout(id)
    }
}

private fun validateFontArrayBufferLength(
    url: String,
    buffer: ArrayBuffer,
    expectedDecodedBytes: Int,
    strictExpectedBytes: Boolean,
): Int {
    val len = browserArrayBufferLength(buffer)
    if (len <= 0) throw IllegalArgumentException("$url: Empty font response.")
    if (strictExpectedBytes && expectedDecodedBytes > 0 && len != expectedDecodedBytes) {
        throw IllegalArgumentException("$url: Font length mismatch (expected $expectedDecodedBytes, got $len).")
    }
    return len
}

private suspend fun fetchFontArrayBuffer(
    url: String,
    controller: JsAny,
    expectedDecodedBytes: Int,
    strictExpectedBytes: Boolean,
    cacheReload: Boolean,
    onReceivedBytes: (Int) -> Unit,
): ArrayBuffer {
    currentCoroutineContext().ensureActive()
    val signal = browserAbortSignal(controller)

    val auth = ThemeGlobalThis.kodexBrowserAuth
    if (auth != null && ThemeReflect.get(auth, "fetchFontBytes") is ThemeJsFunction) {
        val gatePromise = auth.fetchFontBytes(
            url, expectedDecodedBytes, strictExpectedBytes, cacheReload, signal, onReceivedBytes,
        )
        if (gatePromise != null) {
            val raw = gatePromise.await<JsAny?>()
            currentCoroutineContext().ensureActive()
            val buf = raw as? ArrayBuffer
                ?: throw IllegalStateException("$url: Gate font adapter did not return an ArrayBuffer.")
            validateFontArrayBufferLength(url, buf, expectedDecodedBytes, strictExpectedBytes)
            return buf
        }
    }

    val init = ThemePlainObject().unsafeCast<ThemeFetchInitJs>()
    init.signal = signal
    if (cacheReload) init.cache = RequestCache.RELOAD
    val response = ThemeGlobalThis.fetch(url, init).await()
    currentCoroutineContext().ensureActive()
    if (!response.ok) {
        val requestId = response.headers.get("X-Request-Id")
        val summary = buildString {
            append(url)
            append(": HTTP ")
            append(response.status.toInt() and 0xFFFF)
            if (response.statusText.isNotEmpty()) {
                append(' ')
                append(response.statusText)
            }
            if (!requestId.isNullOrEmpty()) {
                append("; requestId: ")
                append(requestId)
            }
        }
        val detail = try {
            response.text().await().toString()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Throwable) {
            throw IllegalStateException("$summary: Could not read response.", cause)
        }
        throw IllegalStateException(if (detail.trim().isNotEmpty()) "$summary: $detail" else summary)
    }

    val body = response.body
    if (body == null || ThemeReflect.get(body, "getReader") !is ThemeJsFunction) {
        val buf = response.arrayBuffer().await()
        currentCoroutineContext().ensureActive()
        if (isBrowserAbortSignalAborted(signal)) throw IllegalStateException("$url: Aborted.")
        val len = validateFontArrayBufferLength(url, buf, expectedDecodedBytes, strictExpectedBytes)
        onReceivedBytes(len)
        return buf
    }

    // Cold streaming read via :utils-browser: allocate a single Uint8Array of the decoded target
    // length and copy chunks via .set() without accumulating chunk arrays. Never let compressed
    // Content-Length overwrite the decoded expected length.
    val encoding = response.headers.get("Content-Encoding").orEmpty().trim().lowercase()
    val isIdentity = encoding.isEmpty() || encoding == "identity"
    val headerLen = if (isIdentity) {
        response.headers.get("Content-Length")?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0
    } else {
        0
    }
    val initialAlloc = when {
        strictExpectedBytes && expectedDecodedBytes > 0 -> expectedDecodedBytes
        headerLen > 0 -> headerLen
        expectedDecodedBytes > 0 -> expectedDecodedBytes
        else -> 0
    }
    val maxBytes = if (strictExpectedBytes && expectedDecodedBytes > 0) {
        expectedDecodedBytes
    } else {
        Int.MAX_VALUE
    }
    var target: Uint8Array? = if (initialAlloc > 0) Uint8Array(initialAlloc) else null
    var received = 0
    try {
        readBoundedBrowserStream(
            stream = body,
            maxBytes = maxBytes,
            abortController = controller,
        ) { chunk, _, nextSize ->
            val chunkView = chunk.unsafeCast<Uint8Array>()
            var currentTarget = target
            if (currentTarget == null) {
                currentTarget = Uint8Array(maxOf(65_536, nextSize))
                target = currentTarget
            } else if (nextSize > currentTarget.byteLength) {
                var cap = currentTarget.byteLength.toLong().coerceAtLeast(1L)
                while (cap < nextSize.toLong()) {
                    cap = maxOf(cap * 2L, nextSize.toLong()).coerceAtMost(Int.MAX_VALUE.toLong())
                }
                val grown = Uint8Array(cap.toInt())
                grown.set(currentTarget.subarray(0, received), 0)
                currentTarget = grown
                target = currentTarget
            }
            currentTarget.set(chunkView, received)
            received = nextSize
            if (!isBrowserAbortSignalAborted(signal)) {
                onReceivedBytes(received)
            }
        }
    } catch (overflow: BrowserStreamLimitExceededException) {
        throw IllegalArgumentException(
            "$url: Font stream exceeded expected decoded length $expectedDecodedBytes.",
            overflow,
        )
    }

    currentCoroutineContext().ensureActive()
    if (isBrowserAbortSignalAborted(signal)) throw IllegalStateException("$url: Aborted.")
    val finalTarget = target
    if (finalTarget == null || received <= 0) {
        throw IllegalArgumentException("$url: Empty font response.")
    }
    if (strictExpectedBytes && expectedDecodedBytes > 0 && received != expectedDecodedBytes) {
        throw IllegalArgumentException(
            "$url: Font length mismatch (expected $expectedDecodedBytes, got $received).",
        )
    }
    val exact = if (
        finalTarget.byteOffset == 0 &&
        finalTarget.byteLength == received &&
        browserArrayBufferLength(finalTarget.buffer) == received
    ) {
        finalTarget
    } else {
        finalTarget.unsafeCast<SliceableUint8Array>().slice(0, received)
    }
    if (
        exact.byteOffset != 0 ||
        exact.byteLength != received ||
        browserArrayBufferLength(exact.buffer) != received
    ) {
        throw IllegalArgumentException("$url: Font buffer span mismatch.")
    }
    return exact.buffer
}

private fun documentFontsOrNull(): JsFontFaceSet? =
    ThemeGlobalThis.document?.let { doc -> runCatching { ThemeReflect.get(doc, "fonts") }.getOrNull() }
        ?.unsafeCast<JsFontFaceSet>()

private fun normalizeFontFamilyName(raw: String): String {
    var start = 0
    var end = raw.length
    if (start < end && (raw[start] == '"' || raw[start] == '\'')) start++
    if (end > start && (raw[end - 1] == '"' || raw[end - 1] == '\'')) end--
    return if (start == 0 && end == raw.length) raw else raw.substring(start, end)
}

private fun isDomFontApiAvailableImpl(): Boolean {
    if (ThemeReflect.get(ThemeGlobalThis, "FontFace") !is ThemeJsFunction) return false
    val fontSet = documentFontsOrNull() ?: return false
    return ThemeReflect.get(fontSet, "add") is ThemeJsFunction
}

private fun isMatchingLoadedFontFace(face: JsAny?, normalizedFamily: String): Boolean {
    if (face == null) return false
    val faceFamily = normalizeFontFamilyName((ThemeReflect.get(face, "family") as? JsString)?.toString().orEmpty())
    return faceFamily == normalizedFamily && (ThemeReflect.get(face, "status") as? JsString)?.toString() == "loaded"
}

private fun hasLoadedDomFontFamilyImpl(family: String): Boolean = try {
    val fontSet = documentFontsOrNull()
    if (fontSet == null) {
        false
    } else {
        val normalized = normalizeFontFamilyName(family)
        var found = false
        if (ThemeReflect.get(fontSet, "values") is ThemeJsFunction) {
            val iterator = fontSet.values()
            if (iterator != null) {
                while (true) {
                    val step = iterator.next()
                    if (step.done?.toBoolean() == true) break
                    if (isMatchingLoadedFontFace(step.value, normalized)) {
                        found = true
                        break
                    }
                }
            }
        } else if (ThemeReflect.get(fontSet, "forEach") is ThemeJsFunction) {
            fontSet.forEach { face ->
                if (!found && isMatchingLoadedFontFace(face, normalized)) found = true
            }
        }
        found
    }
} catch (_: Throwable) {
    false
}

private fun jsErrorMessage(cause: JsAny?, fallback: String): String {
    if (cause == null) return fallback
    if (cause is JsString) return cause.toString().ifEmpty { fallback }
    val message = runCatching { (ThemeReflect.get(cause, "message") as? JsString)?.toString() }.getOrNull()
    if (!message.isNullOrEmpty()) return message
    return runCatching { themeJsToString(cause).ifEmpty { fallback } }.getOrDefault(fallback)
}

private fun loadAndAddDomFontFace(
    family: String,
    buffer: JsAny,
    weightDescriptor: String?,
    digest: String,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
) {
    val loadPromise: Promise<BrowserFontFace> = try {
        val face = if (weightDescriptor != null) {
            val options = ThemePlainObject().unsafeCast<JsFontFaceDescriptors>()
            options.weight = weightDescriptor
            BrowserFontFace(family, buffer, options)
        } else {
            BrowserFontFace(family, buffer)
        }
        face.load()
    } catch (cause: Throwable) {
        onError(cause.message ?: "Could not construct FontFace $family")
        return
    }
    loadPromise.then(
        onFulfilled = { loaded ->
            try {
                val fontSet = documentFontsOrNull()
                if (fontSet == null || ThemeReflect.get(fontSet, "add") !is ThemeJsFunction) {
                    onError("document.fonts is unavailable.")
                    return@then null
                }
                if (!hasLoadedDomFontFamilyImpl(family)) {
                    fontSet.add(loaded)
                }
                val win = ThemeGlobalThis.window
                if (win != null && ThemeReflect.get(win, "dispatchEvent") is ThemeJsFunction) {
                    val evt = if (ThemeReflect.get(ThemeGlobalThis, "CustomEvent") is ThemeJsFunction) {
                        val detail = ThemePlainObject().unsafeCast<DomFontsUpdatedDetailJs>()
                        detail.family = family
                        detail.digest = digest
                        CustomEvent(BROWSER_DOM_FONTS_UPDATED_EVENT, CustomEventInit(detail = detail))
                    } else {
                        Event(BROWSER_DOM_FONTS_UPDATED_EVENT)
                    }
                    win.dispatchEvent(evt)
                }
                onSuccess()
            } catch (cause: Throwable) {
                onError(cause.message ?: "Could not register FontFace $family")
            }
            null
        },
        onRejected = { cause ->
            onError(jsErrorMessage(cause, "Could not load FontFace $family"))
            null
        },
    )
}

// Math is requested independently by the DOM and Skia. Share the in-flight bytes only.
private val supplementalFontScope = MainScope()
private val pendingFonts = mutableMapOf<String, Deferred<ArrayBuffer>>()

private fun fetchSupplementalFontDeferred(spec: ResolvedFontAssetSpec): Deferred<ArrayBuffer> =
    fetchSupplementalFontDeferred(spec.url, spec.expectedBytes, spec.strictBytes)

private fun fetchSupplementalFontDeferred(url: String, bytes: Int, strict: Boolean): Deferred<ArrayBuffer> =
    pendingFonts.getOrPut(url) {
        val deferred = supplementalFontScope.async {
            val controller = createBrowserAbortController()
            try {
                fetchFontArrayBuffer(
                    url = url,
                    controller = controller,
                    expectedDecodedBytes = bytes,
                    strictExpectedBytes = strict,
                    cacheReload = false,
                    onReceivedBytes = {},
                )
            } finally {
                abortBrowserController(controller)
            }
        }
        deferred.invokeOnCompletion {
            if (pendingFonts[url] === deferred) pendingFonts.remove(url)
        }
        deferred
    }
