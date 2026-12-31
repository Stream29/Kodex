package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.env.protocol.OfficialKodexBackendOrigin
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlinx.coroutines.CancellationException

internal const val InstallOnlyNamespaceToken: String = "launcher"
internal const val InstallOnlyModeFlag: String = "--install-only-v1"
internal const val InstallOnlyConfirmationPrefix: String = "KODEX-INSTALLED-V1"

private const val InstallOnlyExpectedArgCount: Int = 7
private const val InstallOnlySha256HexLength: Int = 64
private const val LowerHexDigits: String = "0123456789abcdef"

private val Sha256RoundConstants: IntArray = intArrayOf(
    0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
    0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
    0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
    0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
    0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
    0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
    0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
    0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
    0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
    0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
)

/**
 * Validated private `launcher --install-only-v1` argv binding.
 *
 * Carries the exact five approved input strings without platform rewriting. This request model
 * never produces a confirmation line on its own; confirmation requires a lock-verified
 * [InstallOnlyWriterOutcome.Verified] receipt from the single installer writer.
 */
internal data class InstallOnlyInvocation(
    val installDirectory: String,
    val releaseOrigin: String,
    val applicationVersion: String,
    val binarySha256: String,
    val allowInsecureLoopback: Boolean,
) {
    val allowLoopbackFlag: String
        get() = if (allowInsecureLoopback) "1" else "0"

    val bindingPayloadBytes: ByteArray
        get() = buildInstallOnlyBindingPayloadBytes(
            installDirectory = installDirectory,
            releaseOrigin = releaseOrigin,
            applicationVersion = applicationVersion,
            binarySha256 = binarySha256,
            allowInsecureLoopback = allowInsecureLoopback,
        )

    val expectedBindingSha256: String
        get() = computeInstallOnlyBindingSha256(
            installDirectory = installDirectory,
            releaseOrigin = releaseOrigin,
            applicationVersion = applicationVersion,
            binarySha256 = binarySha256,
            allowInsecureLoopback = allowInsecureLoopback,
        )
}

internal sealed interface InstallOnlyArgvParseResult {
    data object NotInstallOnly : InstallOnlyArgvParseResult
    data class Parsed(val invocation: InstallOnlyInvocation) : InstallOnlyArgvParseResult
    data class Rejected(val reason: String, val exitCode: Int = 2) : InstallOnlyArgvParseResult
}

internal enum class InstallOnlyCommitDisposition {
    Installed,
    AlreadyInstalledVerified,
}

/**
 * Post-commit attestation produced exclusively by the single install writer while holding
 * the installation lock and after rereading both the official entry binary and the install receipt.
 */
internal data class InstallOnlyVerifiedReceipt(
    val disposition: InstallOnlyCommitDisposition,
    val installDirectory: String,
    val releaseOrigin: String,
    val applicationVersion: String,
    val binarySha256: String,
    val allowInsecureLoopback: Boolean,
    val lockHeldAtVerification: Boolean,
    val officialEntryRereadVerified: Boolean,
    val receiptRereadVerified: Boolean,
)

internal sealed interface InstallOnlyWriterOutcome {
    data class Verified(val receipt: InstallOnlyVerifiedReceipt) : InstallOnlyWriterOutcome
    data class Failed(val reason: String, val exitCode: Int = 1) : InstallOnlyWriterOutcome
    data class Unknown(val reason: String, val exitCode: Int = 1) : InstallOnlyWriterOutcome
}

internal sealed interface InstallOnlyConfirmationResult {
    data class Confirmed(
        val disposition: InstallOnlyCommitDisposition,
        val bindingSha256: String,
        val confirmationLine: String,
    ) : InstallOnlyConfirmationResult

    data class Failed(
        val reason: String,
        val exitCode: Int = 1,
    ) : InstallOnlyConfirmationResult
}

internal fun isInstallOnlyInvocationPrefix(arguments: List<String>): Boolean =
    arguments.size >= 2 &&
        arguments[0] == InstallOnlyNamespaceToken &&
        arguments[1] == InstallOnlyModeFlag

@OptIn(ExperimentalNativeApi::class)
private fun isWindowsHost(): Boolean = Platform.osFamily == OsFamily.WINDOWS

internal fun parseInstallOnlyArguments(
    arguments: List<String>,
    isWindows: Boolean = isWindowsHost(),
): InstallOnlyArgvParseResult {
    if (!isInstallOnlyInvocationPrefix(arguments)) {
        return InstallOnlyArgvParseResult.NotInstallOnly
    }
    if (arguments.size != InstallOnlyExpectedArgCount) {
        return InstallOnlyArgvParseResult.Rejected(
            reason = "Private install-only mode requires exactly 5 positional arguments: " +
                "<install-dir> <release-origin> <version> <sha256> <0|1>.",
            exitCode = 2,
        )
    }

    val rawInstallDir = arguments[2]
    val rawReleaseOrigin = arguments[3]
    val rawVersion = arguments[4]
    val rawSha256 = arguments[5]
    val rawLoopbackFlag = arguments[6]

    val allowInsecureLoopback = when (rawLoopbackFlag) {
        "0" -> false
        "1" -> true
        else -> return InstallOnlyArgvParseResult.Rejected(
            reason = "Install-only loopback flag must be exact '0' or '1'.",
            exitCode = 2,
        )
    }

    validateInstallDirectoryField(rawInstallDir, isWindows)?.let { error ->
        return InstallOnlyArgvParseResult.Rejected(reason = error, exitCode = 2)
    }
    validateReleaseOriginField(rawReleaseOrigin, allowInsecureLoopback)?.let { error ->
        return InstallOnlyArgvParseResult.Rejected(reason = error, exitCode = 2)
    }
    validateStrictApplicationVersionField(rawVersion)?.let { error ->
        return InstallOnlyArgvParseResult.Rejected(reason = error, exitCode = 2)
    }
    validateLowerHexSha256Field(rawSha256)?.let { error ->
        return InstallOnlyArgvParseResult.Rejected(reason = error, exitCode = 2)
    }

    return InstallOnlyArgvParseResult.Parsed(
        InstallOnlyInvocation(
            installDirectory = rawInstallDir,
            releaseOrigin = rawReleaseOrigin,
            applicationVersion = rawVersion,
            binarySha256 = rawSha256,
            allowInsecureLoopback = allowInsecureLoopback,
        ),
    )
}

internal fun buildInstallOnlyBindingPayloadBytes(
    installDirectory: String,
    releaseOrigin: String,
    applicationVersion: String,
    binarySha256: String,
    allowInsecureLoopback: Boolean,
): ByteArray {
    val loopbackFlag = if (allowInsecureLoopback) "1" else "0"
    val fields = listOf(installDirectory, releaseOrigin, applicationVersion, binarySha256, loopbackFlag)
    for (field in fields) {
        require(field.isNotEmpty()) { "Install-only binding field must not be empty." }
        require(!field.startsWith('\uFEFF')) { "Install-only binding field must not start with UTF-8 BOM." }
        require(field.none { ch -> ch == '\r' || ch == '\n' || ch == '\u0000' }) {
            "Install-only binding field must not contain CR, LF, or NUL."
        }
    }
    val payload = buildString {
        append(InstallOnlyConfirmationPrefix)
        append('\n')
        append(installDirectory)
        append('\n')
        append(releaseOrigin)
        append('\n')
        append(applicationVersion)
        append('\n')
        append(binarySha256)
        append('\n')
        append(loopbackFlag)
        append('\n')
    }
    val utf8 = payload.encodeToByteArray(throwOnInvalidSequence = true)
    require(!(utf8.size >= 3 && utf8[0] == 0xEF.toByte() && utf8[1] == 0xBB.toByte() && utf8[2] == 0xBF.toByte())) {
        "Install-only binding payload must not carry a UTF-8 BOM."
    }
    return utf8
}

internal fun computeInstallOnlyBindingSha256(
    installDirectory: String,
    releaseOrigin: String,
    applicationVersion: String,
    binarySha256: String,
    allowInsecureLoopback: Boolean,
): String = sha256LowerHex(
    buildInstallOnlyBindingPayloadBytes(
        installDirectory = installDirectory,
        releaseOrigin = releaseOrigin,
        applicationVersion = applicationVersion,
        binarySha256 = binarySha256,
        allowInsecureLoopback = allowInsecureLoopback,
    ),
)

internal fun parseInstallOnlyConfirmationLine(rawStdout: String): String? {
    if (rawStdout.isEmpty() || rawStdout.startsWith('\uFEFF')) return null
    if ('\r' in rawStdout || '\u0000' in rawStdout) return null
    val firstLf = rawStdout.indexOf('\n')
    if (firstLf != rawStdout.lastIndex) return null
    val line = rawStdout.substring(0, firstLf)
    val prefixWithSpace = "$InstallOnlyConfirmationPrefix "
    if (!line.startsWith(prefixWithSpace)) return null
    val digest = line.substring(prefixWithSpace.length)
    return digest.takeIf { validateLowerHexSha256Field(it) == null }
}

internal fun verifyInstallOnlyConfirmation(
    invocation: InstallOnlyInvocation,
    outcome: InstallOnlyWriterOutcome,
    currentBinaryVersion: String = GeneratedKodexApplicationVersion,
    isWindows: Boolean = isWindowsHost(),
): InstallOnlyConfirmationResult {
    validateStrictApplicationVersionField(currentBinaryVersion)?.let { error ->
        return InstallOnlyConfirmationResult.Failed(
            reason = "Compiled binary version is invalid: $error",
            exitCode = 1,
        )
    }
    if (invocation.applicationVersion != currentBinaryVersion) {
        return InstallOnlyConfirmationResult.Failed(
            reason = "Install-only version binding mismatch: requested '${invocation.applicationVersion}' " +
                "does not match running binary version '$currentBinaryVersion'.",
            exitCode = 1,
        )
    }

    val receipt = when (outcome) {
        is InstallOnlyWriterOutcome.Verified -> outcome.receipt
        is InstallOnlyWriterOutcome.Failed -> {
            return InstallOnlyConfirmationResult.Failed(
                reason = outcome.reason.ifBlank { "Install-only transaction failed." },
                exitCode = normalizeFailureExitCode(outcome.exitCode),
            )
        }
        is InstallOnlyWriterOutcome.Unknown -> {
            return InstallOnlyConfirmationResult.Failed(
                reason = outcome.reason.ifBlank { "Install-only transaction outcome is unknown; refusing confirmation." },
                exitCode = normalizeFailureExitCode(outcome.exitCode),
            )
        }
    }

    if (!receipt.lockHeldAtVerification) {
        return InstallOnlyConfirmationResult.Failed(
            reason = "Refusing install confirmation: writer did not attest lock-held verification.",
            exitCode = 1,
        )
    }
    if (!receipt.officialEntryRereadVerified) {
        return InstallOnlyConfirmationResult.Failed(
            reason = "Refusing install confirmation: official installed entry was not reread and verified.",
            exitCode = 1,
        )
    }
    if (!receipt.receiptRereadVerified) {
        return InstallOnlyConfirmationResult.Failed(
            reason = "Refusing install confirmation: persisted install receipt was not reread and verified.",
            exitCode = 1,
        )
    }

    validateInstallDirectoryField(receipt.installDirectory, isWindows)?.let { error ->
        return InstallOnlyConfirmationResult.Failed(reason = "Verified receipt invalid: $error", exitCode = 1)
    }
    validateReleaseOriginField(receipt.releaseOrigin, receipt.allowInsecureLoopback)?.let { error ->
        return InstallOnlyConfirmationResult.Failed(reason = "Verified receipt invalid: $error", exitCode = 1)
    }
    validateStrictApplicationVersionField(receipt.applicationVersion)?.let { error ->
        return InstallOnlyConfirmationResult.Failed(reason = "Verified receipt invalid: $error", exitCode = 1)
    }
    validateLowerHexSha256Field(receipt.binarySha256)?.let { error ->
        return InstallOnlyConfirmationResult.Failed(reason = "Verified receipt invalid: $error", exitCode = 1)
    }

    if (
        receipt.installDirectory != invocation.installDirectory ||
        receipt.releaseOrigin != invocation.releaseOrigin ||
        receipt.applicationVersion != invocation.applicationVersion ||
        receipt.applicationVersion != currentBinaryVersion ||
        receipt.binarySha256 != invocation.binarySha256 ||
        receipt.allowInsecureLoopback != invocation.allowInsecureLoopback
    ) {
        return InstallOnlyConfirmationResult.Failed(
            reason = "Refusing install confirmation: writer receipt binding does not match requested install-only parameters.",
            exitCode = 1,
        )
    }

    val verifiedBindingSha256 = computeInstallOnlyBindingSha256(
        installDirectory = receipt.installDirectory,
        releaseOrigin = receipt.releaseOrigin,
        applicationVersion = receipt.applicationVersion,
        binarySha256 = receipt.binarySha256,
        allowInsecureLoopback = receipt.allowInsecureLoopback,
    )
    if (verifiedBindingSha256 != invocation.expectedBindingSha256) {
        return InstallOnlyConfirmationResult.Failed(
            reason = "Refusing install confirmation: computed binding digest mismatch.",
            exitCode = 1,
        )
    }

    val confirmationLine = "$InstallOnlyConfirmationPrefix $verifiedBindingSha256"
    return InstallOnlyConfirmationResult.Confirmed(
        disposition = receipt.disposition,
        bindingSha256 = verifiedBindingSha256,
        confirmationLine = confirmationLine,
    )
}

/**
 * Internal `app-cli` entry for `launcher --install-only-v1`.
 *
 * Returns `null` when [arguments] is not an install-only invocation so normal CLI dispatch runs
 * untouched. Requires an explicit [install] writer callback (never defaults to success) and emits
 * `KODEX-INSTALLED-V1 <bindingSha256>\n` on stdout only after lock-verified receipt confirmation.
 */
internal suspend fun executeInstallOnlyArguments(
    arguments: List<String>,
    writeStdout: (String) -> Boolean,
    writeStderr: (String) -> Unit,
    currentBinaryVersion: String = GeneratedKodexApplicationVersion,
    isWindows: Boolean = isWindowsHost(),
    install: suspend (InstallOnlyInvocation) -> InstallOnlyWriterOutcome,
): Int? {
    val parsed = parseInstallOnlyArguments(arguments, isWindows = isWindows)
    val invocation = when (parsed) {
        InstallOnlyArgvParseResult.NotInstallOnly -> return null
        is InstallOnlyArgvParseResult.Rejected -> {
            writeStderr(ensureTrailingLf(parsed.reason))
            return normalizeFailureExitCode(parsed.exitCode, fallback = 2)
        }
        is InstallOnlyArgvParseResult.Parsed -> parsed.invocation
    }

    validateStrictApplicationVersionField(currentBinaryVersion)?.let { error ->
        writeStderr(ensureTrailingLf("Compiled binary version is invalid: $error"))
        return 1
    }
    if (invocation.applicationVersion != currentBinaryVersion) {
        writeStderr(
            ensureTrailingLf(
                "Install-only version binding mismatch: requested '${invocation.applicationVersion}' " +
                    "does not match running binary version '$currentBinaryVersion'.",
            ),
        )
        return 1
    }

    val outcome = try {
        install(invocation)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        InstallOnlyWriterOutcome.Unknown(
            reason = "Install-only transaction threw an unexpected error; outcome is unknown.",
            exitCode = 1,
        )
    }

    return when (
        val confirmation = verifyInstallOnlyConfirmation(
            invocation = invocation,
            outcome = outcome,
            currentBinaryVersion = currentBinaryVersion,
            isWindows = isWindows,
        )
    ) {
        is InstallOnlyConfirmationResult.Confirmed -> {
            val payload = "${confirmation.confirmationLine}\n"
            if (writeStdout(payload)) {
                0
            } else {
                writeStderr("Failed to write install-only confirmation line to stdout.\n")
                1
            }
        }
        is InstallOnlyConfirmationResult.Failed -> {
            writeStderr(ensureTrailingLf(confirmation.reason))
            normalizeFailureExitCode(confirmation.exitCode)
        }
    }
}

private fun validateRawFieldNoLineBreaksOrBom(value: String, fieldName: String): String? {
    if (value.isEmpty()) return "$fieldName must not be empty."
    if (value.startsWith('\uFEFF')) return "$fieldName must not start with UTF-8 BOM."
    for (ch in value) {
        if (ch == '\r' || ch == '\n' || ch == '\u0000') {
            return "$fieldName must not contain CR, LF, or NUL."
        }
        if (ch.code < 0x20 || ch.code == 0x7F) {
            return "$fieldName must not contain ASCII control characters."
        }
    }
    return try {
        value.encodeToByteArray(throwOnInvalidSequence = true)
        null
    } catch (_: CharacterCodingException) {
        "$fieldName must be valid UTF-8."
    }
}

private fun validateInstallDirectoryField(rawInstallDir: String, isWindows: Boolean): String? {
    validateRawFieldNoLineBreaksOrBom(rawInstallDir, "Install directory")?.let { return it }
    return if (isWindows) {
        if (rawInstallDir.startsWith("\\\\")) {
            "Windows install directory must be a local drive path, not a UNC path."
        } else if (
            rawInstallDir.length <= 3 ||
            !isAsciiLetter(rawInstallDir[0]) ||
            rawInstallDir[1] != ':' ||
            rawInstallDir[2] != '\\'
        ) {
            "Windows install directory must be an absolute local drive directory (e.g. C:\\...)."
        } else if (rawInstallDir.split('\\', '/').any { it == ".." }) {
            "Install directory must not contain '..' segments."
        } else {
            null
        }
    } else {
        if (!rawInstallDir.startsWith("/")) {
            "POSIX install directory must be an absolute path starting with '/'."
        } else if (rawInstallDir == "/") {
            "POSIX install directory must not be '/'."
        } else if (rawInstallDir.split('/').any { it == ".." }) {
            "Install directory must not contain '..' segments."
        } else {
            null
        }
    }
}

private fun validateReleaseOriginField(rawReleaseOrigin: String, allowInsecureLoopback: Boolean): String? {
    validateRawFieldNoLineBreaksOrBom(rawReleaseOrigin, "Release origin")?.let { return it }
    if (rawReleaseOrigin.any(Char::isWhitespace)) {
        return "Release origin must not contain whitespace."
    }
    val endpoint = try {
        validateBackendEndpoint(
            rawUrl = rawReleaseOrigin,
            allowInsecureLoopback = allowInsecureLoopback,
            stripAgentConnectSuffix = false,
        )
    } catch (failure: IllegalArgumentException) {
        return failure.message ?: "Release origin failed endpoint transport validation."
    }
    if (rawReleaseOrigin != endpoint.httpBaseUrl) {
        return "Release origin must already be canonical (expected '${endpoint.httpBaseUrl}')."
    }
    val isLoopback = isAllowedLoopbackHost(endpoint.host)
    if (allowInsecureLoopback) {
        if (!isLoopback) {
            return "Loopback consent '1' is only permitted for allowed loopback origins (localhost, 127.0.0.1, [::1])."
        }
        if (rawReleaseOrigin == OfficialKodexBackendOrigin) {
            return "Official release origin must use loopback flag '0'."
        }
    }
    return null
}

private fun validateStrictApplicationVersionField(rawVersion: String): String? {
    validateRawFieldNoLineBreaksOrBom(rawVersion, "Application version")?.let { return it }
    var segmentIndex = 0
    var segmentLength = 0
    var firstDigit = -1
    var accumulator = 0L

    for (ch in rawVersion) {
        if (ch == '.') {
            if (segmentLength == 0 || segmentIndex >= 2) {
                return "Application version must be strict ASCII major.minor.patch."
            }
            segmentIndex += 1
            segmentLength = 0
            firstDigit = -1
            accumulator = 0L
        } else if (ch in '0'..'9') {
            val digit = ch.code - '0'.code
            if (segmentLength == 0) {
                firstDigit = digit
            } else if (firstDigit == 0) {
                return "Application version must not contain leading zeros."
            }
            accumulator = accumulator * 10L + digit.toLong()
            if (accumulator > Int.MAX_VALUE.toLong()) {
                return "Application version segment overflows Int32."
            }
            segmentLength += 1
        } else {
            return "Application version must be strict ASCII major.minor.patch without prefix, suffix, or whitespace."
        }
    }
    if (segmentLength == 0 || segmentIndex != 2) {
        return "Application version must contain exactly three dot-separated numeric segments."
    }
    return null
}

private fun validateLowerHexSha256Field(rawSha256: String): String? {
    if (rawSha256.length != InstallOnlySha256HexLength) {
        return "Binary SHA-256 must be exactly 64 lowercase hexadecimal characters."
    }
    for (ch in rawSha256) {
        if (ch !in '0'..'9' && ch !in 'a'..'f') {
            return "Binary SHA-256 must contain only lowercase ASCII hexadecimal characters [0-9a-f]."
        }
    }
    return null
}

private fun isAllowedLoopbackHost(host: String): Boolean =
    host == "localhost" || host == "127.0.0.1" || host == "[::1]"

private fun isAsciiLetter(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z'

private fun normalizeFailureExitCode(exitCode: Int, fallback: Int = 1): Int =
    if (exitCode == 0) fallback else exitCode

private fun ensureTrailingLf(message: String): String =
    if (message.endsWith('\n')) message else "$message\n"

private fun sha256LowerHex(bytes: ByteArray): String {
    val length = bytes.size
    val bitLength = length.toLong() shl 3
    val paddedLength = ((length + 9 + 63) / 64) * 64
    val padded = ByteArray(paddedLength)
    bytes.copyInto(padded, destinationOffset = 0, startIndex = 0, endIndex = length)
    padded[length] = 0x80.toByte()
    for (i in 0 until 8) {
        padded[paddedLength - 8 + i] = ((bitLength ushr (56 - i * 8)) and 0xFFL).toByte()
    }

    var h0 = 0x6a09e667
    var h1 = 0xbb67ae85.toInt()
    var h2 = 0x3c6ef372
    var h3 = 0xa54ff53a.toInt()
    var h4 = 0x510e527f
    var h5 = 0x9b05688c.toInt()
    var h6 = 0x1f83d9ab
    var h7 = 0x5be0cd19

    val w = IntArray(64)
    var offset = 0
    while (offset < paddedLength) {
        for (i in 0 until 16) {
            val base = offset + i * 4
            w[i] = ((padded[base].toInt() and 0xFF) shl 24) or
                ((padded[base + 1].toInt() and 0xFF) shl 16) or
                ((padded[base + 2].toInt() and 0xFF) shl 8) or
                (padded[base + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val w15 = w[i - 15]
            val w2 = w[i - 2]
            val s0 = w15.rotateRight(7) xor w15.rotateRight(18) xor (w15 ushr 3)
            val s1 = w2.rotateRight(17) xor w2.rotateRight(19) xor (w2 ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }

        var a = h0
        var b = h1
        var c = h2
        var d = h3
        var e = h4
        var f = h5
        var g = h6
        var h = h7

        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = h + s1 + ch + Sha256RoundConstants[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj

            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }

        h0 += a
        h1 += b
        h2 += c
        h3 += d
        h4 += e
        h5 += f
        h6 += g
        h7 += h
        offset += 64
    }

    val state = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
    val hexChars = CharArray(InstallOnlySha256HexLength)
    for (wordIndex in 0 until 8) {
        val word = state[wordIndex]
        val charBase = wordIndex * 8
        for (nibble in 0 until 8) {
            hexChars[charBase + nibble] = LowerHexDigits[(word ushr (28 - nibble * 4)) and 0x0F]
        }
    }
    return hexChars.concatToString()
}
