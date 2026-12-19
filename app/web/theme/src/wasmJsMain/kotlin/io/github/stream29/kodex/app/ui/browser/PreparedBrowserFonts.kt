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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.math.abs
import org.jetbrains.skia.FontVariation as SkFontVariation
import org.jetbrains.skia.Typeface as SkTypeface

internal const val MISANS_VF_FALLBACK_BYTES: Int = 20_093_424
internal const val MONO_REGULAR_FALLBACK_BYTES: Int = 264_860
internal const val MONO_BOLD_FALLBACK_BYTES: Int = 268_484
internal const val NOTO_MATH_FALLBACK_BYTES: Int = 1_015_396
internal const val TOTAL_STARTUP_FONT_FALLBACK_BYTES: Long =
    MISANS_VF_FALLBACK_BYTES.toLong() + MONO_REGULAR_FALLBACK_BYTES.toLong() + MONO_BOLD_FALLBACK_BYTES.toLong()

internal const val FONT_PROGRESS_DELAY_MS: Long = 300L
internal const val BROWSER_DOM_FONTS_UPDATED_EVENT: String = "kodex-dom-fonts-updated"
internal const val DOM_SC_FONT_FAMILY: String = "Kodex Browser SC"
internal const val DOM_SC_REGULAR_FONT_FAMILY: String = "Kodex Browser SC Regular"
internal const val DOM_SC_WEIGHT_DESCRIPTOR: String = "150 700"
internal const val DOM_SC_REGULAR_WEIGHT_DESCRIPTOR: String = "400"
internal const val DOM_SC_REGULAR_VARIATION_SETTINGS: String = "\"wght\" $MiSansRegularWeight"
internal const val DOM_MATH_FONT_FAMILY: String = "Kodex Browser Math"

private const val THEME_FONT_LOGICAL_PREFIX: String =
    "composeResources/io.github.stream29.kodex.app.ui.browser.resources/"
internal const val MISANS_LICENSE_RESOURCE_PATH: String = "files/fonts/LICENSE-MiSans.txt"
internal const val MISANS_LICENSE_LOGICAL_PATH: String =
    "${THEME_FONT_LOGICAL_PREFIX}${MISANS_LICENSE_RESOURCE_PATH}"

internal enum class BrowserFallback(val resourcePath: String, val family: String, val bytes: Int) {
    MATH("font/noto_sans_math.ttf", DOM_MATH_FONT_FAMILY, NOTO_MATH_FALLBACK_BYTES),
    SYMBOLS("font/noto_sans_symbols.ttf", "Kodex Symbols", 372_684),
    SYMBOLS_2("font/noto_sans_symbols_2.ttf", "Kodex Symbols 2", 1_233_128),
    EMOJI("font/noto_emoji.ttf", "Kodex Emoji", 1_982_596);

    fun resolve(): ResolvedFontAssetSpec =
        resolveFontAssetSpec(resourcePath, THEME_FONT_LOGICAL_PREFIX + resourcePath, bytes)
}

internal data class PreparedBrowserWeightSlot(
    val semanticWeight: FontWeight,
    val miSansAxisWeight: Int,
    val useBoldMono: Boolean,
)

/** Single mapping from Compose semantic weight slots to MiSans VF `wght` axes and JetBrains Mono cuts. */
internal val PreparedBrowserWeightSlots: List<PreparedBrowserWeightSlot> = listOf(
    PreparedBrowserWeightSlot(FontWeight.Normal, MiSansRegularWeight, useBoldMono = false),
    PreparedBrowserWeightSlot(FontWeight.Medium, 380, useBoldMono = true),
    PreparedBrowserWeightSlot(FontWeight.SemiBold, 520, useBoldMono = true),
    PreparedBrowserWeightSlot(FontWeight.Bold, 630, useBoldMono = true),
)

internal val PreparedBrowserWeights: List<FontWeight> =
    PreparedBrowserWeightSlots.map { it.semanticWeight }

internal enum class StartupFontKind(
    val resourcePath: String,
    val logicalPath: String,
    val fallbackBytes: Int,
) {
    SC(
        resourcePath = "font/misans_vf.ttf",
        logicalPath = "${THEME_FONT_LOGICAL_PREFIX}font/misans_vf.ttf",
        fallbackBytes = MISANS_VF_FALLBACK_BYTES,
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
                    val bytes = fetchSupplementalFont(spec).await<JsAny>()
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
                    val built = ArrayList<SkTypeface>(PreparedBrowserWeightSlots.size)
                    for (slot in PreparedBrowserWeightSlots) {
                        val cloned = try {
                            track(scBase.makeClone(SkFontVariation("wght", slot.miSansAxisWeight.toFloat())))
                        } catch (failure: Throwable) {
                            throw StartupFontParseException(
                                StartupFontKind.SC,
                                "Failed to clone SC font for slot=${slot.semanticWeight.weight} wght=${slot.miSansAxisWeight}.",
                                failure,
                            )
                        }
                        validateScWeightFace(
                            face = cloned,
                            semanticSlotWeight = slot.semanticWeight.weight,
                            expectedAxisWeight = slot.miSansAxisWeight,
                            sampleText = requiredSansSampleText,
                        )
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

                val scEntries = PreparedBrowserWeightSlots.mapIndexed { index, slot ->
                    "kodex-pf-o$ownerId-sc-$scTag-w${slot.semanticWeight.weight}" to scClones[index]
                }
                val mono400Entry = "kodex-pf-o$ownerId-mono-$monoRegTag-w400" to monoReg
                val mono700Entry = "kodex-pf-o$ownerId-mono-$monoBoldTag-w700" to monoBold

                val sansTable: Array<List<Pair<String, SkTypeface>>> = Array(PreparedBrowserWeightSlots.size) { index ->
                    listOf(scEntries[index])
                }
                val monoTable: Array<List<Pair<String, SkTypeface>>> = Array(PreparedBrowserWeightSlots.size) { index ->
                    val monoEntry = if (PreparedBrowserWeightSlots[index].useBoldMono) mono700Entry else mono400Entry
                    listOf(monoEntry, scEntries[index])
                }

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

internal fun validateScWeightFace(
    face: SkTypeface,
    semanticSlotWeight: Int,
    expectedAxisWeight: Int,
    sampleText: String,
) {
    try {
        val wghtAxis = face.variationAxes?.firstOrNull { it.tag == "wght" }
        checkNotNull(wghtAxis) {
            "SC slot=$semanticSlotWeight (expected wght=$expectedAxisWeight) is missing required 'wght' variation axis."
        }
        val actualWght = checkNotNull(readFaceWghtAxis(face)) {
            "SC slot=$semanticSlotWeight (expected wght=$expectedAxisWeight) returned unreadable 'wght' axis coordinate."
        }
        check(abs(actualWght - expectedAxisWeight.toFloat()) <= 0.5f) {
            "SC slot=$semanticSlotWeight expected wght=$expectedAxisWeight, got wght=$actualWght."
        }
        verifyRequiredGlyphs(face, sampleText, "SC slot=$semanticSlotWeight wght=$expectedAxisWeight")
    } catch (failure: Throwable) {
        throw StartupFontParseException(
            StartupFontKind.SC,
            "SC font validation failed for slot=$semanticSlotWeight wght=$expectedAxisWeight: ${failure.message}",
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
        variationSettings: String?,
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
    override fun isDomFontApiAvailable(): Boolean = isDomFontApiAvailableJs()
    override fun hasLoadedFontFamily(family: String): Boolean = hasLoadedDomFontFamilyJs(family)
    override fun loadAndAddFontFace(
        family: String,
        buffer: JsAny,
        weightDescriptor: String?,
        variationSettings: String?,
        digest: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        loadAndAddDomFontFaceJs(family, buffer, weightDescriptor, variationSettings, digest, onSuccess, onError)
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
        val request = fetchSupplementalFont(url, expectedBytes, strictBytes)
        onFontBufferJs(request, { buffer ->
            loadAndAddFontFace(family, buffer, null, null, digest, onSuccess, onError)
        }, onError)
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
     * Synchronously hands [scBuffer] to `FontFace` construction for both the variable SC family
     * (`weight: "150 700"`) and the Regular-locked monospace CJK fallback alias
     * (`weight: "400"`, `variationSettings: '"wght" 330'`) before returning so callers can
     * immediately drop Compose-side references without re-downloading.
     */
    fun scheduleScRegistration(scBuffer: JsAny, digest: String) {
        scheduleRegistration(
            family = DOM_SC_FONT_FAMILY,
            buffer = scBuffer,
            digest = digest,
            weight = DOM_SC_WEIGHT_DESCRIPTOR,
        )
        scheduleRegistration(
            family = DOM_SC_REGULAR_FONT_FAMILY,
            buffer = scBuffer,
            digest = digest,
            weight = DOM_SC_REGULAR_WEIGHT_DESCRIPTOR,
            variationSettings = DOM_SC_REGULAR_VARIATION_SETTINGS,
        )
    }

    fun scheduleRegistration(
        family: String,
        buffer: JsAny,
        digest: String,
        weight: String? = null,
        variationSettings: String? = null,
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
        ops.loadAndAddFontFace(
            family = family,
            buffer = buffer,
            weightDescriptor = weight,
            variationSettings = variationSettings,
            digest = digest,
            onSuccess = {
                familyStates[family] = DomFontFamilyState.Loaded(digest)
            },
            onError = { reason ->
                familyStates[family] = DomFontFamilyState.Failed(digest, reason)
            },
        )
    }

    /** Independently fetches and registers the Math DOM font without ever blocking SC or Compose. */
    fun scheduleMathRegistration(spec: ResolvedFontAssetSpec) {
        val digest = spec.digest
        val current = familyStates[DOM_MATH_FONT_FAMILY]
        if (current is DomFontFamilyState.Loaded && current.digest == digest) return
        if (current is DomFontFamilyState.Loading && current.digest == digest) return
        if (!ops.isDomFontApiAvailable()) {
            familyStates[DOM_MATH_FONT_FAMILY] = DomFontFamilyState.Failed(digest, "DOM FontFace API unavailable.")
            return
        }
        if (ops.hasLoadedFontFamily(DOM_MATH_FONT_FAMILY)) {
            familyStates[DOM_MATH_FONT_FAMILY] = DomFontFamilyState.Loaded(digest)
            return
        }
        familyStates[DOM_MATH_FONT_FAMILY] = DomFontFamilyState.Loading(digest)
        ops.fetchAndLoadFontFace(
            family = DOM_MATH_FONT_FAMILY,
            url = spec.url,
            expectedBytes = spec.expectedBytes,
            strictBytes = spec.strictBytes,
            digest = digest,
            onSuccess = {
                familyStates[DOM_MATH_FONT_FAMILY] = DomFontFamilyState.Loaded(digest)
            },
            onError = { reason ->
                familyStates[DOM_MATH_FONT_FAMILY] = DomFontFamilyState.Failed(digest, reason)
            },
        )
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
        val raw = takeSpeculativeStartupFontsStateJs() ?: return null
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
        val controller = newAbortControllerJs()
        registerController(controller)
        try {
            val buffer = fetchFontArrayBufferJs(
                url = spec.url,
                controller = controller,
                expectedDecodedBytes = spec.expectedBytes,
                strictExpectedBytes = spec.strictBytes,
                cacheReload = cacheReload,
                onReceivedBytes = onReceivedBytes,
            ).await<JsAny>()
            val actualLen = arrayBufferByteLengthJs(buffer)
            check(actualLen > 0) { "Empty font buffer received for ${spec.logicalPath}." }
            if (spec.strictBytes) {
                check(actualLen == spec.expectedBytes) {
                    "Decoded byte length mismatch for ${spec.logicalPath}: expected ${spec.expectedBytes}, got $actualLen."
                }
            }
            return ValidatedFontBuffer(buffer = buffer, byteLength = actualLen, digest = spec.digest)
        } finally {
            abortControllerJs(controller)
        }
    }

    override fun abortController(controller: JsAny) {
        abortControllerJs(controller)
    }

    override fun donateStartupFontBuffer(logicalPath: String, buffer: JsAny) {
        donateStartupFontBufferJs(logicalPath, buffer)
    }

    override suspend fun repairAsset(logicalPath: String): AssetRepairOutcome {
        val res = repairBrowserAssetJs(logicalPath).await<BrowserAssetRepairResultJs>()
        return AssetRepairOutcome(
            ok = res.ok,
            repaired = res.repaired,
            reloadDirect = res.reloadDirect,
            reason = res.reason,
        )
    }

    override fun notifyFontLoadFailed() {
        notifyFontLoadFailedJs()
    }

    override fun scheduleFrame(callback: () -> Unit): Int = scheduleAnimationFrameJs(callback)

    override fun cancelFrame(id: Int) {
        cancelAnimationFrameJs(id)
    }
}

internal fun resolveFontAssetSpec(
    resourcePath: String,
    logicalPath: String,
    fallbackBytes: Int,
): ResolvedFontAssetSpec {
    val meta = resolveBrowserAssetMetaJs(logicalPath)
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
            if (!spec.fromManifest || !repairedThisAttempt.add(kind)) {
                throw IllegalStateException("Could not load ${spec.logicalPath}.", firstFailure)
            }
            val repair = ops.repairAsset(spec.logicalPath)
            if (!repair.ok) {
                throw IllegalStateException("Could not load ${spec.logicalPath}.", firstFailure)
            }
            try {
                ops.fetchStartupFont(
                    spec = spec,
                    cacheReload = !repair.repaired,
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
                if (!badSpec.fromManifest || !repairedThisAttempt.add(badKind)) {
                    throw parseFailure
                }
                val repair = ops.repairAsset(badSpec.logicalPath)
                if (!repair.ok) {
                    throw parseFailure
                }
                val healed = ops.fetchStartupFont(
                    spec = badSpec,
                    cacheReload = !repair.repaired,
                    registerController = registerController,
                    onReceivedBytes = {},
                )
                validatedStartupBuffers[badSpec.url] = healed
                initialBuffers[badKind] = healed
                if (badSpec.fromManifest) {
                    ops.donateStartupFontBuffer(badSpec.logicalPath, healed.buffer)
                }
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

@JsFun("(fallback) => globalThis.__kodexBootGuard?.remainingProgressDelayMs?.() ?? fallback")
private external fun remainingBootProgressDelayMs(fallback: Double): Double

private external interface BrowserAssetMetaJs : JsAny {
    val path: String
    val url: String
    val sha256: String
    val bytes: Int
    val role: String
    val mime: String
}

private external interface SpeculativeStartupFontsStateJs : JsAny {
    val ready: Boolean
    val buffers: JsAny?
    val promise: Promise<JsAny?>?
}

private external interface BrowserAssetRepairResultJs : JsAny {
    val ok: Boolean
    val repaired: Boolean
    val reloadDirect: Boolean
    val reason: String?
}

@JsFun("""(api, bytes, ptr, n) => {
    const mem = api?._?.memory;
    const start = ptr >>> 0;
    if (!mem || !(bytes instanceof ArrayBuffer) || bytes.byteLength !== n ||
        !start || start + n > mem.buffer.byteLength) {
        throw new RangeError("Invalid font span");
    }
    new Uint8Array(mem.buffer, start, n).set(new Uint8Array(bytes));
}""")
private external fun copyFont(api: JsAny, bytes: JsAny, ptr: Int, n: Int)

@JsFun("""(api) => Boolean(api && api._ && api._.memory && api._.memory.buffer instanceof ArrayBuffer)""")
internal external fun isSkikoReadySyncJs(api: JsAny): Boolean

@JsFun("""(api) => (api?._?.memory?.buffer instanceof ArrayBuffer) ? (api._.memory.buffer.byteLength | 0) : 0""")
internal external fun skikoMemoryByteLengthJs(api: JsAny): Int

@JsFun("""(path) => {
    const meta = globalThis.kodexBrowserAuth?.resolveAssetMeta?.(path);
    if (!meta || typeof meta.url !== "string" || typeof meta.sha256 !== "string" || typeof meta.bytes !== "number") {
        return null;
    }
    return {
        path: String(meta.path ?? path),
        url: meta.url,
        sha256: meta.sha256,
        bytes: meta.bytes | 0,
        role: String(meta.role ?? ""),
        mime: String(meta.mime ?? "")
    };
}""")
private external fun resolveBrowserAssetMetaJs(path: String): BrowserAssetMetaJs?

@JsFun("""() => {
    const auth = globalThis.kodexBrowserAuth;
    if (!auth) return null;
    if (typeof auth.takeSpeculativeStartupFontsState === "function") {
        const state = auth.takeSpeculativeStartupFontsState();
        if (!state) return null;
        return {
            ready: Boolean(state.ready),
            buffers: state.buffers ?? null,
            promise: state.promise ?? null
        };
    }
    if (typeof auth.takeSpeculativeStartupFonts === "function") {
        const promise = auth.takeSpeculativeStartupFonts();
        if (!promise) return null;
        return { ready: false, buffers: null, promise };
    }
    return null;
}""")
private external fun takeSpeculativeStartupFontsStateJs(): SpeculativeStartupFontsStateJs?

@JsFun("""(buffers, key) => {
    if (!buffers || typeof buffers !== "object") return null;
    const value = buffers[key];
    return value instanceof ArrayBuffer ? value : null;
}""")
internal external fun getBufferFromMapJs(buffers: JsAny?, key: String): JsAny?

@JsFun("""(buffer) => (buffer instanceof ArrayBuffer) ? (buffer.byteLength | 0) : -1""")
internal external fun arrayBufferByteLengthJs(buffer: JsAny?): Int

@JsFun("""(uri) => new URL(uri.startsWith(location.href) ? uri.slice(location.href.length) : uri, document.baseURI).href""")
internal external fun resolveDomResourceUriJs(uri: String): String

@JsFun("() => new AbortController()")
private external fun newAbortControllerJs(): JsAny

@JsFun("(controller) => { try { controller.abort(); } catch {} }")
private external fun abortControllerJs(controller: JsAny)

@JsFun("""(path, buffer) => {
    try {
        globalThis.kodexBrowserAuth?.submitStartupFontBuffer?.(path, buffer);
    } catch {}
}""")
private external fun donateStartupFontBufferJs(path: String, buffer: JsAny)

@JsFun("""() => {
    const auth = globalThis.kodexBrowserAuth;
    if (typeof auth?.onFontLoadFailed === "function") {
        auth.onFontLoadFailed();
    } else if (typeof auth?.invalidateHandoff === "function") {
        auth.invalidateHandoff();
    }
}""")
private external fun notifyFontLoadFailedJs()

@JsFun("""(path) => {
    const repair = globalThis.kodexBrowserAuth?.repairAsset;
    if (typeof repair !== "function") {
        return Promise.resolve({ ok: false, repaired: false, reloadDirect: false, reason: "repair-unavailable" });
    }
    return Promise.resolve(repair(path)).then(
        (res) => ({
            ok: Boolean(res?.ok),
            repaired: Boolean(res?.repaired),
            reloadDirect: Boolean(res?.reloadDirect),
            reason: typeof res?.reason === "string" ? res.reason : null
        }),
        (err) => ({
            ok: false,
            repaired: false,
            reloadDirect: false,
            reason: String(err?.message ?? err ?? "repair-failed")
        })
    );
}""")
private external fun repairBrowserAssetJs(path: String): Promise<BrowserAssetRepairResultJs>

@JsFun("""(cb) => (typeof requestAnimationFrame === "function") ? requestAnimationFrame(() => cb()) : setTimeout(() => cb(), 16)""")
private external fun scheduleAnimationFrameJs(cb: () -> Unit): Int

@JsFun("""(id) => {
    if (typeof cancelAnimationFrame === "function") cancelAnimationFrame(id);
    else clearTimeout(id);
}""")
private external fun cancelAnimationFrameJs(id: Int)

@JsFun("""(url, controller, expectedDecodedBytes, strictExpectedBytes, cacheReload, onReceivedBytes) => (async () => {
    const signal = controller.signal;

    // Hot cache hit fast path: read-only ArrayBuffer from our SW object cache when controlled.
    if (!cacheReload) {
        try {
            const auth = globalThis.kodexBrowserAuth;
            const objCacheName = auth?.shellCacheNames?.objects;
            if (objCacheName && auth?.isControlledByShellSw?.() === true && typeof globalThis.caches?.has === "function") {
                if (await globalThis.caches.has(objCacheName)) {
                    const objCache = await globalThis.caches.open(objCacheName);
                    const cached = await objCache.match(url);
                    if (cached) {
                        const buf = await cached.arrayBuffer();
                        if (signal.aborted) throw new DOMException("Aborted", "AbortError");
                        if (buf.byteLength <= 0) throw new RangeError(url + ": Empty cached font response.");
                        if (strictExpectedBytes && expectedDecodedBytes > 0 && buf.byteLength !== expectedDecodedBytes) {
                            throw new RangeError(
                                url + ": Cached font length mismatch (expected " + expectedDecodedBytes + ", got " + buf.byteLength + ")."
                            );
                        }
                        onReceivedBytes(buf.byteLength | 0);
                        return buf;
                    }
                }
            }
        } catch (err) {
            if (err?.name === "AbortError" || err instanceof RangeError) throw err;
            // CacheStorage unavailable or threw: fall through to network fetch.
        }
    }

    const fetchOptions = cacheReload ? { signal, cache: "reload" } : { signal };
    const response = await fetch(url, fetchOptions);
    if (!response.ok) {
        const requestId = response.headers.get("X-Request-Id");
        const summary = url + ": HTTP " + response.status +
            (response.statusText ? " " + response.statusText : "") +
            (requestId ? "; requestId: " + requestId : "");
        let detail = "";
        try {
            detail = await response.text();
        } catch (cause) {
            throw new Error(summary + ": Could not read response.", { cause });
        }
        throw new Error(detail.trim() ? summary + ": " + detail : summary);
    }

    if (!response.body || typeof response.body.getReader !== "function") {
        const buf = await response.arrayBuffer();
        if (signal.aborted) throw new DOMException("Aborted", "AbortError");
        if (buf.byteLength <= 0) throw new RangeError(url + ": Empty font response.");
        if (strictExpectedBytes && expectedDecodedBytes > 0 && buf.byteLength !== expectedDecodedBytes) {
            throw new RangeError(
                url + ": Font length mismatch (expected " + expectedDecodedBytes + ", got " + buf.byteLength + ")."
            );
        }
        onReceivedBytes(buf.byteLength | 0);
        return buf;
    }

    // Cold streaming read: allocate a single Uint8Array of the decoded target length and copy
    // chunks directly via .set() without accumulating chunk arrays. Never let compressed
    // Content-Length overwrite the decoded expected length.
    const encoding = (response.headers.get("Content-Encoding") || "").trim().toLowerCase();
    const isIdentity = !encoding || encoding === "identity";
    const headerLen = isIdentity ? parseInt(response.headers.get("Content-Length") || "0", 10) : 0;
    const identityLen = Number.isFinite(headerLen) && headerLen > 0 ? headerLen : 0;
    const initialAlloc = strictExpectedBytes && expectedDecodedBytes > 0
        ? expectedDecodedBytes
        : (identityLen > 0 ? identityLen : (expectedDecodedBytes > 0 ? expectedDecodedBytes : 0));

    const reader = response.body.getReader();
    let target = initialAlloc > 0 ? new Uint8Array(initialAlloc) : null;
    let received = 0;
    try {
        while (true) {
            const step = await reader.read();
            if (step.done) break;
            const chunk = step.value;
            if (!chunk || chunk.byteLength === 0) continue;
            const nextSize = received + chunk.byteLength;
            if (strictExpectedBytes && expectedDecodedBytes > 0 && nextSize > expectedDecodedBytes) {
                throw new RangeError(url + ": Font stream exceeded expected decoded length " + expectedDecodedBytes + ".");
            }
            if (!target) {
                target = new Uint8Array(Math.max(65536, nextSize));
            } else if (nextSize > target.byteLength) {
                let cap = target.byteLength;
                while (cap < nextSize) cap = Math.max(cap * 2, nextSize);
                const grown = new Uint8Array(cap);
                grown.set(target.subarray(0, received), 0);
                target = grown;
            }
            target.set(chunk, received);
            received = nextSize;
            if (!signal.aborted) onReceivedBytes(received | 0);
        }
    } catch (err) {
        try { await reader.cancel(); } catch {}
        throw err;
    } finally {
        reader.releaseLock();
    }

    if (signal.aborted) throw new DOMException("Aborted", "AbortError");
    if (!target || received <= 0) throw new RangeError(url + ": Empty font response.");
    if (strictExpectedBytes && expectedDecodedBytes > 0 && received !== expectedDecodedBytes) {
        throw new RangeError(
            url + ": Font length mismatch (expected " + expectedDecodedBytes + ", got " + received + ")."
        );
    }

    const exact = (target.byteOffset === 0 && target.byteLength === received && target.buffer.byteLength === received)
        ? target
        : target.slice(0, received);
    if (exact.byteOffset !== 0 || exact.byteLength !== received || exact.buffer.byteLength !== received) {
        throw new RangeError(url + ": Font buffer span mismatch.");
    }
    return exact.buffer;
})()""")
private external fun fetchFontArrayBufferJs(
    url: String,
    controller: JsAny,
    expectedDecodedBytes: Int,
    strictExpectedBytes: Boolean,
    cacheReload: Boolean,
    onReceivedBytes: (Int) -> Unit,
): Promise<JsAny>

@JsFun("(size) => new ArrayBuffer(size)")
private external fun newJsArrayBuffer(size: Int): JsAny

@JsFun("(buffer) => new DataView(buffer)")
private external fun newJsDataView(buffer: JsAny): JsAny

@JsFun("(view, offset, value) => { view.setInt32(offset, value, true); }")
private external fun putJsInt32Le(view: JsAny, offset: Int, value: Int)

@JsFun("(view, offset, value) => { view.setUint8(offset, value); }")
private external fun putJsUint8(view: JsAny, offset: Int, value: Int)

internal fun byteArrayToArrayBuffer(bytes: ByteArray): JsAny {
    val buffer = newJsArrayBuffer(bytes.size)
    val view = newJsDataView(buffer)
    var offset = 0
    val alignedEnd = bytes.size and 3.inv()
    while (offset < alignedEnd) {
        val word = (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        putJsInt32Le(view, offset, word)
        offset += 4
    }
    while (offset < bytes.size) {
        putJsUint8(view, offset, bytes[offset].toInt() and 0xFF)
        offset++
    }
    return buffer
}

@JsFun("""() => Boolean(typeof FontFace === "function" && typeof document !== "undefined" && document.fonts && typeof document.fonts.add === "function")""")
internal external fun isDomFontApiAvailableJs(): Boolean

@JsFun("""(family) => {
    try {
        const fontSet = typeof document !== "undefined" ? document.fonts : null;
        if (!fontSet) return false;
        const normalized = family.replace(/^["']|["']$/g, "");
        for (const face of fontSet) {
            const faceFamily = String(face?.family ?? "").replace(/^["']|["']$/g, "");
            if (faceFamily === normalized && face.status === "loaded") return true;
        }
    } catch {}
    return false;
}""")
internal external fun hasLoadedDomFontFamilyJs(family: String): Boolean

@JsFun("""(family, buffer, weightDescriptor, variationSettings, digest, onSuccess, onError) => {
    let face;
    try {
        const options = {};
        let hasOptions = false;
        if (weightDescriptor) {
            options.weight = weightDescriptor;
            hasOptions = true;
        }
        if (variationSettings) {
            options.variationSettings = variationSettings;
            hasOptions = true;
        }
        face = hasOptions ? new FontFace(family, buffer, options) : new FontFace(family, buffer);
        buffer = null;
    } catch (cause) {
        buffer = null;
        onError(String(cause?.message ?? cause ?? ("Could not construct FontFace " + family)));
        return;
    }
    face.load().then(
        (loaded) => {
            face = null;
            try {
                const fontSet = typeof document !== "undefined" ? document.fonts : null;
                if (!fontSet || typeof fontSet.add !== "function") {
                    onError("document.fonts is unavailable.");
                    return;
                }
                const normalized = family.replace(/^["']|["']$/g, "");
                let alreadyRegistered = false;
                if (typeof fontSet[Symbol.iterator] === "function") {
                    for (const existing of fontSet) {
                        const existingFamily = String(existing?.family ?? "").replace(/^["']|["']$/g, "");
                        if (existingFamily === normalized && existing.status === "loaded") {
                            alreadyRegistered = true;
                            break;
                        }
                    }
                }
                if (!alreadyRegistered) {
                    fontSet.add(loaded);
                }
                if (typeof window !== "undefined" && typeof window.dispatchEvent === "function") {
                    const evt = typeof CustomEvent === "function"
                        ? new CustomEvent("kodex-dom-fonts-updated", { detail: { family, digest } })
                        : new Event("kodex-dom-fonts-updated");
                    window.dispatchEvent(evt);
                }
                onSuccess();
            } catch (cause) {
                onError(String(cause?.message ?? cause ?? ("Could not register FontFace " + family)));
            }
        },
        (cause) => {
            face = null;
            onError(String(cause?.message ?? cause ?? ("Could not load FontFace " + family)));
        }
    );
}""")
private external fun loadAndAddDomFontFaceJs(
    family: String,
    buffer: JsAny,
    weightDescriptor: String?,
    variationSettings: String?,
    digest: String,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
)

// Math is requested independently by the DOM and Skia. Share the in-flight bytes only.
private val pendingFonts = mutableMapOf<String, Promise<JsAny>>()

private fun fetchSupplementalFont(spec: ResolvedFontAssetSpec): Promise<JsAny> =
    fetchSupplementalFont(spec.url, spec.expectedBytes, spec.strictBytes)

private fun fetchSupplementalFont(url: String, bytes: Int, strict: Boolean): Promise<JsAny> =
    pendingFonts.getOrPut(url) {
        val request = fetchFontArrayBufferJs(url, newAbortControllerJs(), bytes, strict, false) {}
        onFontBufferJs(request, { pendingFonts.remove(url) }, { pendingFonts.remove(url) })
        request
    }

@JsFun("""(request, success, failure) => { request.then(success, e => failure(String(e))); }""")
private external fun onFontBufferJs(request: Promise<JsAny>, success: (JsAny) -> Unit, failure: (String) -> Unit)
