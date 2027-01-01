package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.EnvironmentCliTargetLabels
import io.github.stream29.kodex.env.protocol.NormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.OfficialKodexStaticOrigin
import io.github.stream29.kodex.env.protocol.environmentCliBinaryName
import io.github.stream29.kodex.env.protocol.environmentCliBinaryPath
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.ktor.utils.io.ByteReadChannel
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.TimeSource

internal const val KodexDistributionManifestTimeoutMillis: Long = 5_000L
internal const val KodexDistributionStaticDownloadTimeoutMillis: Long = 30_000L
internal const val KodexDistributionDownloadBudgetMillis: Long = 90_000L
internal const val KodexDistributionUpdateBudgetMillis: Long = 120_000L
internal const val KodexDistributionConnectTimeoutMillis: Long = 5_000L

internal const val KodexDistributionMaxManifestBytes: Int = 64 * 1024
internal const val KodexDistributionMaxBinaryBytes: Long = 256L * 1024L * 1024L
internal const val KodexDistributionGzipOverheadAllowanceBytes: Long = 1024L * 1024L
internal const val KodexDistributionBinaryHeaderCaptureBytes: Int = 64 * 1024

internal val KodexDistributionSha256Pattern: Regex = Regex("[0-9a-f]{64}")
internal const val KodexDistributionMaxEtagLength: Int = 256
internal val KodexDistributionEtagPattern: Regex = Regex("""(?:W/)?"[!#-~]*"""")

internal fun isValidKodexDistributionEtag(raw: String): Boolean =
    raw.length <= KodexDistributionMaxEtagLength && KodexDistributionEtagPattern.matches(raw)

private val KodexDistributionSemVerPattern: Regex = Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
private val KodexDistributionProtocolPattern: Regex = Regex("[0-9A-Za-z][0-9A-Za-z._-]{0,63}")
private val KodexDistributionHostLabelPattern: Regex = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val KodexDistributionNumericHostSuffixPattern: Regex = Regex("[0-9]+|0x[0-9a-f]*")
private val KodexDistributionIpv6GroupPattern: Regex = Regex("0|[1-9a-f][0-9a-f]{0,3}")

@OptIn(ExperimentalSerializationApi::class)
private val StrictDistributionManifestJson: Json = Json {
    ignoreUnknownKeys = false
    isLenient = false
    coerceInputValues = false
    exceptionsWithDebugInfo = false
}

@OptIn(ExperimentalSerializationApi::class)
private val DistributionManifestDiagnosticFields: Set<String> by lazy {
    diagnosticFieldNames(EnvironmentCliManifest.serializer().descriptor)
}

/**
 * Unified timeout budgets for single-binary manifest checks, OSS-first downloads, backend fallback,
 * and the enclosing update phase (§1: 5s manifest, 30s OSS within 90s total download, 120s update).
 */
internal data class KodexDistributionBudgets(
    val manifestTimeoutMillis: Long = KodexDistributionManifestTimeoutMillis,
    val staticDownloadTimeoutMillis: Long = KodexDistributionStaticDownloadTimeoutMillis,
    val totalDownloadBudgetMillis: Long = KodexDistributionDownloadBudgetMillis,
    val totalUpdateBudgetMillis: Long = KodexDistributionUpdateBudgetMillis,
    val connectTimeoutMillis: Long = KodexDistributionConnectTimeoutMillis,
) {
    init {
        require(manifestTimeoutMillis > 0L) { "manifestTimeoutMillis must be positive." }
        require(staticDownloadTimeoutMillis > 0L) { "staticDownloadTimeoutMillis must be positive." }
        require(totalDownloadBudgetMillis > 0L) { "totalDownloadBudgetMillis must be positive." }
        require(totalUpdateBudgetMillis > 0L) { "totalUpdateBudgetMillis must be positive." }
        require(connectTimeoutMillis > 0L) { "connectTimeoutMillis must be positive." }
        require(staticDownloadTimeoutMillis <= totalDownloadBudgetMillis) {
            "staticDownloadTimeoutMillis must not exceed totalDownloadBudgetMillis."
        }
        require(totalDownloadBudgetMillis <= totalUpdateBudgetMillis) {
            "totalDownloadBudgetMillis must not exceed totalUpdateBudgetMillis."
        }
    }
}

/** Monotonic budget tracker for one bounded update window (default 120s). */
internal class KodexDistributionBudgetWindow(
    val budgets: KodexDistributionBudgets = KodexDistributionBudgets(),
    private val elapsedMillis: () -> Long = defaultMonotonicElapsedMillis(),
) {
    fun remainingUpdateMillis(): Long =
        (budgets.totalUpdateBudgetMillis - elapsedMillis().coerceAtLeast(0L)).coerceAtLeast(0L)

    fun nextManifestTimeoutMillis(): Long =
        minOf(budgets.manifestTimeoutMillis, remainingUpdateMillis())

    fun beginDownloadWindow(): KodexDistributionDownloadWindow {
        val startedAt = elapsedMillis().coerceAtLeast(0L)
        val cap = minOf(budgets.totalDownloadBudgetMillis, remainingUpdateMillis())
        return KodexDistributionDownloadWindow(
            parent = this,
            startedAtMillis = startedAt,
            downloadCapMillis = cap,
            elapsedMillis = elapsedMillis,
        )
    }
}

/** Monotonic sub-window for one binary download sequence (OSS up to 30s + single backend retry within 90s). */
internal class KodexDistributionDownloadWindow internal constructor(
    private val parent: KodexDistributionBudgetWindow,
    private val startedAtMillis: Long,
    private val downloadCapMillis: Long,
    private val elapsedMillis: () -> Long,
) {
    fun remainingDownloadMillis(): Long {
        val elapsedInDownload = (elapsedMillis().coerceAtLeast(0L) - startedAtMillis).coerceAtLeast(0L)
        val remainingLocal = (downloadCapMillis - elapsedInDownload).coerceAtLeast(0L)
        return minOf(remainingLocal, parent.remainingUpdateMillis())
    }

    fun nextStaticTimeoutMillis(): Long =
        minOf(parent.budgets.staticDownloadTimeoutMillis, remainingDownloadMillis())

    fun nextBackendTimeoutMillis(): Long = remainingDownloadMillis()
}

private fun defaultMonotonicElapsedMillis(): () -> Long {
    val mark = TimeSource.Monotonic.markNow()
    return { mark.elapsedNow().inWholeMilliseconds }
}

/** The four single-binary distribution targets sharing the canonical `EnvironmentCliTargetLabels`. */
internal enum class KodexDistributionTarget(
    val label: String,
    val isWindows: Boolean,
) {
    LinuxX64("linux-x64", isWindows = false),
    LinuxArm64("linux-arm64", isWindows = false),
    MacosArm64("macos-arm64", isWindows = false),
    WindowsX64("windows-x64", isWindows = true),
    ;

    fun binaryName(version: String): String = environmentCliBinaryName(version, label)

    fun binaryPath(version: String): String = environmentCliBinaryPath(version, label)

    fun staticGzipObjectPath(version: String): String = "/cli/$version/${binaryName(version)}.gz"

    companion object {
        val requiredLabels: List<String> = EnvironmentCliTargetLabels
        val requiredLabelSet: Set<String> = EnvironmentCliTargetLabels.toSet()

        fun fromLabel(label: String): KodexDistributionTarget? = entries.firstOrNull { it.label == label }
    }
}

internal fun currentKodexDistributionTarget(): KodexDistributionTarget? =
    currentLauncherTarget()?.let(KodexDistributionTarget::fromLabel)

/** Strict canonical `X.Y.Z` numeric release version tuple for monotonic comparison (§2). */
internal data class KodexDistributionVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<KodexDistributionVersion> {
    init {
        require(major >= 0 && minor >= 0 && patch >= 0) { "Version components must be non-negative." }
    }

    val raw: String get() = "$major.$minor.$patch"

    override fun compareTo(other: KodexDistributionVersion): Int {
        val majorCmp = major.compareTo(other.major)
        if (majorCmp != 0) return majorCmp
        val minorCmp = minor.compareTo(other.minor)
        if (minorCmp != 0) return minorCmp
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = raw

    companion object {
        fun parseOrNull(raw: String): KodexDistributionVersion? {
            if (raw.length > 64) return null
            val match = KodexDistributionSemVerPattern.matchEntire(raw) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            return KodexDistributionVersion(major, minor, patch)
        }
    }
}

/**
 * Caller-supplied bound distribution source (§1).
 *
 * This module only consumes an already-bound canonical origin/base URL and never selects
 * install directories, reads environment overrides, or rebinds from CLI arguments.
 */
@ConsistentCopyVisibility
internal data class KodexDistributionSource private constructor(
    val backend: NormalizedBackendEndpoint,
    val allowInsecureLoopback: Boolean,
) {
    val httpBaseUrl: String get() = backend.httpBaseUrl
    val isOfficial: Boolean get() = backend.httpBaseUrl == OfficialKodexBackendOrigin
    val manifestUrl: String get() = "${backend.httpBaseUrl}$EnvironmentCliManifestPath"

    fun backendBinaryUrl(targetPath: String): String {
        require(targetPath.startsWith("$EnvironmentCliDownloadPrefix/")) {
            "Distribution target path must start with '$EnvironmentCliDownloadPrefix/'."
        }
        require(".." !in targetPath && targetPath.none { it.isWhitespace() || it.isISOControl() || it == '?' || it == '#' }) {
            "Distribution target path contains forbidden characters."
        }
        return "${backend.httpBaseUrl}$targetPath"
    }

    companion object {
        fun official(): KodexDistributionSource = KodexDistributionSource(
            backend = validateBackendEndpoint(OfficialKodexBackendOrigin, allowInsecureLoopback = false),
            allowInsecureLoopback = false,
        )

        /**
         * Wraps an already-canonical bound backend base URL (e.g. from an installation receipt).
         * Rejects non-canonical URLs, credentials, query/fragment, non-loopback HTTP, and
         * unconsented loopback HTTP.
         */
        fun fromBoundBackendUrl(
            boundBackendUrl: String,
            allowInsecureLoopback: Boolean = false,
        ): KodexDistributionSource {
            val endpoint = validateBackendEndpoint(
                rawUrl = boundBackendUrl,
                allowInsecureLoopback = allowInsecureLoopback,
                stripAgentConnectSuffix = false,
            )
            require(endpoint.httpBaseUrl == boundBackendUrl) {
                "Bound distribution source must already be a canonical backend base URL."
            }
            return KodexDistributionSource(
                backend = endpoint,
                allowInsecureLoopback = allowInsecureLoopback && !endpoint.isSecure,
            )
        }

        /** Wraps a normalized backend endpoint after enforcing transport policy. */
        fun fromBoundEndpoint(
            endpoint: NormalizedBackendEndpoint,
            allowInsecureLoopback: Boolean = false,
        ): KodexDistributionSource {
            val validated = validateBackendEndpoint(
                rawUrl = endpoint.httpBaseUrl,
                allowInsecureLoopback = allowInsecureLoopback,
                stripAgentConnectSuffix = false,
            )
            return KodexDistributionSource(
                backend = validated,
                allowInsecureLoopback = allowInsecureLoopback && !validated.isSecure,
            )
        }
    }
}

/** Strictly validated manifest v2 bound to [source] with complete four-target metadata. */
internal data class KodexDistributionManifest(
    val source: KodexDistributionSource,
    val raw: EnvironmentCliManifest,
    val version: KodexDistributionVersion,
    val businessProtocol: String,
    val targets: Map<KodexDistributionTarget, EnvironmentCliTarget>,
    val staticOrigin: String?,
    val etag: String?,
) {
    fun target(target: KodexDistributionTarget): EnvironmentCliTarget = targets.getValue(target)

    fun matchesCommitCandidate(
        other: KodexDistributionManifest,
        target: KodexDistributionTarget,
    ): Boolean =
        source == other.source &&
            version == other.version &&
            businessProtocol == other.businessProtocol &&
            target(target) == other.target(target)

    fun candidate(target: KodexDistributionTarget): KodexDistributionCandidate = KodexDistributionCandidate(
        source = source,
        target = target,
        version = version,
        businessProtocol = businessProtocol,
        artifact = targets.getValue(target),
        staticOrigin = staticOrigin,
    )
}

/** Single-target validated download descriptor derived from a [KodexDistributionManifest]. */
internal data class KodexDistributionCandidate(
    val source: KodexDistributionSource,
    val target: KodexDistributionTarget,
    val version: KodexDistributionVersion,
    val businessProtocol: String,
    val artifact: EnvironmentCliTarget,
    val staticOrigin: String?,
) {
    val backendBinaryUrl: String get() = source.backendBinaryUrl(artifact.path)

    /**
     * Static OSS bare-gzip URL (`https://assets.kodex.stream0.top/cli/<version>/<file>.gz`),
     * populated only for the official bound source when the manifest declares `static_base_url`
     * and the target publishes a gzip object.
     */
    val staticGzipUrl: String?
        get() = if (staticOrigin != null && artifact.gzipAvailable) {
            "$staticOrigin${target.staticGzipObjectPath(version.raw)}"
        } else {
            null
        }

    val maxGzipWireBytes: Long get() = artifact.size + KodexDistributionGzipOverheadAllowanceBytes
}

internal enum class KodexDistributionManifestInvalidKind {
    BadUtf8,
    BadJson,
    UnsupportedSchema,
    InvalidVersion,
    InvalidBusinessProtocol,
    InvalidStaticOrigin,
    IncompleteTargets,
    InvalidTargetMetadata,
}

internal sealed interface KodexDistributionManifestParseResult {
    data class Valid(val manifest: KodexDistributionManifest) : KodexDistributionManifestParseResult
    data class Invalid(
        val kind: KodexDistributionManifestInvalidKind,
        val reason: String,
    ) : KodexDistributionManifestParseResult
}

internal fun parseAndValidateKodexDistributionManifest(
    source: KodexDistributionSource,
    rawBytes: ByteArray,
    etag: String? = null,
): KodexDistributionManifestParseResult {
    if (rawBytes.size > KodexDistributionMaxManifestBytes) {
        return KodexDistributionManifestParseResult.Invalid(
            KodexDistributionManifestInvalidKind.BadJson,
            "CLI manifest exceeds the $KodexDistributionMaxManifestBytes-byte limit.",
        )
    }
    val text = try {
        rawBytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return KodexDistributionManifestParseResult.Invalid(
            KodexDistributionManifestInvalidKind.BadUtf8,
            "CLI manifest is not valid UTF-8.",
        )
    }
    val parsed = try {
        StrictDistributionManifestJson.decodeFromString<EnvironmentCliManifest>(text)
    } catch (failure: SerializationException) {
        val safe = safeClientAgentJsonCause(failure, DistributionManifestDiagnosticFields)
        return KodexDistributionManifestParseResult.Invalid(
            KodexDistributionManifestInvalidKind.BadJson,
            safe.safeClientAgentCause(),
        )
    } catch (failure: IllegalArgumentException) {
        return KodexDistributionManifestParseResult.Invalid(
            KodexDistributionManifestInvalidKind.BadJson,
            failure.safeClientAgentCause(),
        )
    }
    return validateKodexDistributionManifest(source, parsed, etag)
}

internal fun validateKodexDistributionManifest(
    source: KodexDistributionSource,
    manifest: EnvironmentCliManifest,
    etag: String? = null,
): KodexDistributionManifestParseResult {
    if (manifest.schemaVersion != EnvironmentCliManifestSchemaVersion) {
        return KodexDistributionManifestParseResult.Invalid(
            KodexDistributionManifestInvalidKind.UnsupportedSchema,
            "Unsupported CLI manifest schema_version ${manifest.schemaVersion} (expected $EnvironmentCliManifestSchemaVersion).",
        )
    }
    val parsedVersion = KodexDistributionVersion.parseOrNull(manifest.version)
        ?: return KodexDistributionManifestParseResult.Invalid(
            KodexDistributionManifestInvalidKind.InvalidVersion,
            "CLI manifest version must be a canonical X.Y.Z release version.",
        )
    if (!KodexDistributionProtocolPattern.matches(manifest.businessProtocol) || ".." in manifest.businessProtocol) {
        return KodexDistributionManifestParseResult.Invalid(
            KodexDistributionManifestInvalidKind.InvalidBusinessProtocol,
            "CLI manifest business_protocol is invalid.",
        )
    }
    val staticBase = manifest.staticBaseUrl
    if (staticBase != null) {
        if (!isCanonicalHttpsOrigin(staticBase)) {
            return KodexDistributionManifestParseResult.Invalid(
                KodexDistributionManifestInvalidKind.InvalidStaticOrigin,
                "CLI manifest static_base_url must be a canonical HTTPS origin.",
            )
        }
        if (!source.isOfficial || staticBase != OfficialKodexStaticOrigin) {
            return KodexDistributionManifestParseResult.Invalid(
                KodexDistributionManifestInvalidKind.InvalidStaticOrigin,
                "CLI manifest static_base_url is permitted only as $OfficialKodexStaticOrigin on $OfficialKodexBackendOrigin.",
            )
        }
    }
    if (manifest.targets.keys != KodexDistributionTarget.requiredLabelSet) {
        return KodexDistributionManifestParseResult.Invalid(
            KodexDistributionManifestInvalidKind.IncompleteTargets,
            "CLI manifest targets must match the complete four-platform set ${KodexDistributionTarget.requiredLabels}.",
        )
    }
    val orderedTargets = linkedMapOf<KodexDistributionTarget, EnvironmentCliTarget>()
    val normalizedRawTargets = linkedMapOf<String, EnvironmentCliTarget>()
    for (target in KodexDistributionTarget.entries) {
        val entry = manifest.targets[target.label]
            ?: return KodexDistributionManifestParseResult.Invalid(
                KodexDistributionManifestInvalidKind.IncompleteTargets,
                "CLI manifest is missing target '${target.label}'.",
            )
        val expectedPath = target.binaryPath(parsedVersion.raw)
        if (entry.path != expectedPath) {
            return KodexDistributionManifestParseResult.Invalid(
                KodexDistributionManifestInvalidKind.InvalidTargetMetadata,
                "CLI manifest path for '${target.label}' does not match '$expectedPath'.",
            )
        }
        if (entry.size !in 1L..KodexDistributionMaxBinaryBytes) {
            return KodexDistributionManifestParseResult.Invalid(
                KodexDistributionManifestInvalidKind.InvalidTargetMetadata,
                "CLI manifest size for '${target.label}' is outside 1..$KodexDistributionMaxBinaryBytes.",
            )
        }
        if (!KodexDistributionSha256Pattern.matches(entry.sha256)) {
            return KodexDistributionManifestParseResult.Invalid(
                KodexDistributionManifestInvalidKind.InvalidTargetMetadata,
                "CLI manifest SHA-256 for '${target.label}' is invalid.",
            )
        }
        orderedTargets[target] = entry
        normalizedRawTargets[target.label] = entry
    }
    val normalizedEtag = etag?.takeIf(::isValidKodexDistributionEtag)
    return KodexDistributionManifestParseResult.Valid(
        KodexDistributionManifest(
            source = source,
            raw = manifest.copy(targets = normalizedRawTargets),
            version = parsedVersion,
            businessProtocol = manifest.businessProtocol,
            targets = orderedTargets,
            staticOrigin = staticBase,
            etag = normalizedEtag,
        ),
    )
}

internal fun isCanonicalHttpsOrigin(value: String): Boolean {
    val endpoint = try {
        parseNormalizedBackendEndpoint(value)
    } catch (_: IllegalArgumentException) {
        return false
    }
    if (!endpoint.isSecure || endpoint.origin != value) return false
    val host = endpoint.host
    if (host.startsWith('[')) return isCanonicalIpv6Literal(host.substring(1, host.lastIndex))
    val labels = host.split('.')
    if (host.length > 253 || !labels.all(KodexDistributionHostLabelPattern::matches)) return false
    if (!KodexDistributionNumericHostSuffixPattern.matches(labels.last())) return true
    return labels.size == 4 && labels.all { label ->
        val octet = label.toIntOrNull()
        octet != null && octet in 0..255 && octet.toString() == label
    }
}

private fun isCanonicalIpv6Literal(address: String): Boolean {
    val sides = address.split("::")
    if (sides.size > 2) return false
    fun groups(side: String): List<String> = if (side.isEmpty()) emptyList() else side.split(':')
    val left = groups(sides.first())
    val right = groups(sides.getOrNull(1).orEmpty())
    if (!(left + right).all(KodexDistributionIpv6GroupPattern::matches)) return false
    fun longestZeroRun(groups: List<String>): Int {
        var longest = 0
        var run = 0
        for (group in groups) {
            run = if (group == "0") run + 1 else 0
            longest = maxOf(longest, run)
        }
        return longest
    }
    if (sides.size == 1) return left.size == 8 && longestZeroRun(left) < 2
    val omitted = 8 - left.size - right.size
    return omitted >= 2 &&
        left.lastOrNull() != "0" &&
        right.firstOrNull() != "0" &&
        longestZeroRun(left) < omitted &&
        longestZeroRun(right) <= omitted
}

/**
 * Validates that the decoded binary prefix and total byte length match the expected native
 * executable format and CPU architecture for [target] (ELF64 LE x86_64/AArch64, Mach-O 64 ARM64,
 * or PE32+ AMD64 non-DLL).
 */
internal fun isValidKodexDistributionExecutableHeader(
    target: KodexDistributionTarget,
    header: ByteArray,
    headerLength: Int = header.size,
    totalSize: Long,
): Boolean {
    val clampedLength = minOf(headerLength, header.size)
    return when (target) {
        KodexDistributionTarget.LinuxX64 ->
            isValidElf64Le(header, clampedLength, totalSize, expectedMachine = 0x003E)
        KodexDistributionTarget.LinuxArm64 ->
            isValidElf64Le(header, clampedLength, totalSize, expectedMachine = 0x00B7)
        KodexDistributionTarget.MacosArm64 ->
            isValidMachO64Arm64(header, clampedLength, totalSize)
        KodexDistributionTarget.WindowsX64 ->
            isValidPe32PlusAmd64(header, clampedLength, totalSize)
    }
}

private fun isValidElf64Le(
    header: ByteArray,
    headerLength: Int,
    totalSize: Long,
    expectedMachine: Int,
): Boolean {
    if (totalSize < 64L || headerLength < 20) return false
    if (header[0] != 0x7F.toByte() || header[1] != 0x45.toByte() ||
        header[2] != 0x4C.toByte() || header[3] != 0x46.toByte()
    ) return false
    if (header[4] != 0x02.toByte() || header[5] != 0x01.toByte() || header[6] != 0x01.toByte()) return false
    val eType = readUInt16Le(header, 16)
    if (eType != 0x0002 && eType != 0x0003) return false
    val eMachine = readUInt16Le(header, 18)
    return eMachine == expectedMachine
}

private fun isValidMachO64Arm64(header: ByteArray, headerLength: Int, totalSize: Long): Boolean {
    if (totalSize < 32L || headerLength < 16) return false
    if (readUInt32Le(header, 0) != 0xFEEDFACFL) return false
    if (readUInt32Le(header, 4) != 0x0100000CL) return false
    return readUInt32Le(header, 12) == 0x00000002L
}

private fun isValidPe32PlusAmd64(header: ByteArray, headerLength: Int, totalSize: Long): Boolean {
    if (totalSize < 64L || headerLength < 64) return false
    if (header[0] != 0x4D.toByte() || header[1] != 0x5A.toByte()) return false
    val peOffsetLong = readUInt32Le(header, 0x3C)
    if (peOffsetLong < 0x40L || peOffsetLong + 26L > headerLength.toLong() || peOffsetLong + 26L > totalSize) {
        return false
    }
    val peOffset = peOffsetLong.toInt()
    if (header[peOffset] != 0x50.toByte() || header[peOffset + 1] != 0x45.toByte() ||
        header[peOffset + 2] != 0x00.toByte() || header[peOffset + 3] != 0x00.toByte()
    ) return false
    val machine = readUInt16Le(header, peOffset + 4)
    if (machine != 0x8664) return false
    val optionalHeaderSize = readUInt16Le(header, peOffset + 20)
    if (optionalHeaderSize < 2 || peOffsetLong + 24L + optionalHeaderSize.toLong() > totalSize) return false
    val characteristics = readUInt16Le(header, peOffset + 22)
    if ((characteristics and 0x0002) == 0 || (characteristics and 0x2000) != 0) return false
    val optionalMagic = readUInt16Le(header, peOffset + 24)
    return optionalMagic == 0x020B
}

private fun readUInt16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readUInt32Le(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFFL) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

internal enum class KodexDistributionVerificationFailureKind {
    SizeExceeded,
    SizeMismatch,
    Sha256Mismatch,
    InvalidExecutableHeader,
}

internal sealed interface KodexDistributionVerificationResult {
    data class Verified(val sha256: String, val size: Long) : KodexDistributionVerificationResult
    data class Failed(
        val kind: KodexDistributionVerificationFailureKind,
        val reason: String,
    ) : KodexDistributionVerificationResult
}

/**
 * Incremental raw-executable verifier checking decoded byte count, lowercase SHA-256 digest,
 * and native ELF/Mach-O/PE architecture header against a bound manifest entry.
 *
 * Authenticates content integrity against the TLS-fetched manifest (not an independent signature).
 */
internal class KodexDistributionBinaryVerifier(
    val target: KodexDistributionTarget,
    val expectedSize: Long,
    val expectedSha256: String,
) {
    init {
        require(expectedSize in 1L..KodexDistributionMaxBinaryBytes) {
            "Expected binary size must be in 1..$KodexDistributionMaxBinaryBytes."
        }
        require(KodexDistributionSha256Pattern.matches(expectedSha256)) {
            "Expected binary SHA-256 must be a 64-character lowercase hex digest."
        }
    }

    private val digest: SHA256 = SHA256()
    private val headerPrefix: ByteArray = ByteArray(KodexDistributionBinaryHeaderCaptureBytes)
    private var headerLength: Int = 0
    private var overflowed: Boolean = false

    var decodedBytes: Long = 0L
        private set

    /**
     * Feeds a bounded decoded chunk into the incremental SHA-256 and header capture buffer.
     *
     * @return `false` if appending [length] bytes would exceed [expectedSize].
     */
    fun update(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Boolean {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length) {
            "Invalid chunk slice offset=$offset length=$length size=${buffer.size}."
        }
        if (overflowed) return false
        if (length == 0) return true
        val remaining = expectedSize - decodedBytes
        if (length.toLong() > remaining) {
            overflowed = true
            return false
        }
        decodedBytes += length.toLong()
        digest.update(buffer, offset, length)
        if (headerLength < headerPrefix.size) {
            val copyCount = minOf(length, headerPrefix.size - headerLength)
            buffer.copyInto(
                destination = headerPrefix,
                destinationOffset = headerLength,
                startIndex = offset,
                endIndex = offset + copyCount,
            )
            headerLength += copyCount
        }
        return true
    }

    /** Finalizes integrity and architecture header authentication after EOF. */
    fun finish(): KodexDistributionVerificationResult {
        if (overflowed || decodedBytes > expectedSize) {
            return KodexDistributionVerificationResult.Failed(
                KodexDistributionVerificationFailureKind.SizeExceeded,
                "Downloaded binary exceeds manifest size ($expectedSize bytes).",
            )
        }
        if (decodedBytes != expectedSize) {
            return KodexDistributionVerificationResult.Failed(
                KodexDistributionVerificationFailureKind.SizeMismatch,
                "Downloaded binary size ($decodedBytes bytes) does not match manifest size ($expectedSize bytes).",
            )
        }
        val actualSha256 = digest.digest().toHexString()
        if (actualSha256 != expectedSha256) {
            return KodexDistributionVerificationResult.Failed(
                KodexDistributionVerificationFailureKind.Sha256Mismatch,
                "Downloaded binary SHA-256 does not match manifest digest.",
            )
        }
        if (!isValidKodexDistributionExecutableHeader(target, headerPrefix, headerLength, decodedBytes)) {
            return KodexDistributionVerificationResult.Failed(
                KodexDistributionVerificationFailureKind.InvalidExecutableHeader,
                "Downloaded binary header does not match executable architecture '${target.label}'.",
            )
        }
        return KodexDistributionVerificationResult.Verified(sha256 = actualSha256, size = decodedBytes)
    }
}

/**
 * Exclusive same-directory staging port provided by the installation transaction (§1 / §2).
 *
 * The distribution fetcher never chooses target paths, acquires installation locks, or replaces
 * installed executables; it opens one fresh exclusive stage per attempt, streams bounded decoded
 * chunks, and calls [KodexDistributionWriteSession.finish] only after full verification or
 * [KodexDistributionWriteSession.discard] before any fallback or failure return.
 */
internal interface KodexDistributionWritePort<T> {
    suspend fun openExclusiveStage(expectedSize: Long): KodexDistributionWriteSession<T>
}

internal interface KodexDistributionWriteSession<T> {
    suspend fun write(buffer: ByteArray, offset: Int, length: Int)
    suspend fun finish(): T
    suspend fun discard()
}

internal enum class KodexDistributionStreamMode {
    /** Stream wire bytes directly without decompression. */
    RawOnly,

    /** Require an RFC 1952 single-member gzip stream (bare OSS `.gz` object). */
    RequireGzip,

    /**
     * Detect gzip magic (`1F 8B`) vs raw executable bytes so engines that transparently inflate
     * `Content-Encoding: gzip` (Curl/Darwin/OkHttp) and engines that return wire bytes (WinHTTP)
     * are both handled identically before manifest size/SHA-256/header authentication.
     */
    AutoDetectGzip,
}

internal enum class KodexDistributionStreamFailureKind {
    WireSizeExceeded,
    DecodedSizeExceeded,
    MissingGzipHeader,
    CorruptGzipStream,
    TrailingBytes,
    TruncatedGzipStream,
}

internal class KodexDistributionStreamException(
    val kind: KodexDistributionStreamFailureKind,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal expect suspend fun streamKodexDistributionBytes(
    channel: ByteReadChannel,
    mode: KodexDistributionStreamMode,
    maxWireBytes: Long,
    maxDecodedBytes: Long,
    consume: suspend (ByteArray, Int) -> Unit,
)
