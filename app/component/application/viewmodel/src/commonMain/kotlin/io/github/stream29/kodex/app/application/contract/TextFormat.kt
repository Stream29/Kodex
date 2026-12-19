package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.backend.http.EnvironmentTextMaxBytes
import org.kotlincrypto.hash.sha2.SHA256

internal enum class LineEnding { LF, CRLF }

internal data class TextFormat(val hasUtf8Bom: Boolean, val lineEnding: LineEnding) {
    fun editableText(rawText: String): String {
        val withoutBom = if (hasUtf8Bom) rawText.drop(1) else rawText
        return if (lineEnding == LineEnding.CRLF) withoutBom.replace("\r\n", "\n") else withoutBom
    }

    fun rawText(editableText: String): String {
        val body = if (lineEnding == LineEnding.CRLF) editableText.replace("\n", "\r\n") else editableText
        return if (hasUtf8Bom) "\uFEFF$body" else body
    }

    companion object {
        /** The textarea accepts only LF; mixed endings and bare CR are not reversible. */
        fun detect(rawText: String): TextFormat? {
            var ending: LineEnding? = null
            var i = 0
            while (i < rawText.length) {
                val next = when (rawText[i++]) {
                    '\n' -> LineEnding.LF
                    '\r' -> {
                        if (rawText.getOrNull(i++) != '\n') return null
                        LineEnding.CRLF
                    }
                    '\u0000' -> return null
                    else -> continue
                }
                if (ending != null && ending != next) return null
                ending = next
            }
            return TextFormat(rawText.startsWith('\uFEFF'), ending ?: LineEnding.LF)
        }
    }
}

internal fun ByteArray.environmentSha256(): String = SHA256().digest(this).toHexString()

internal const val EnvironmentTextLimitMessage = "Text exceeds the 512 KiB editing limit after UTF-8 encoding."

internal data class LoadedTextSnapshot(
    val identity: FileIdentity,
    val format: TextFormat,
    val baseText: String,
    val baseSha256: String,
)

internal sealed interface EnvironmentTextAdmission {
    data class Editable(val snapshot: LoadedTextSnapshot) : EnvironmentTextAdmission

    /** An unverified read cannot establish a disk conflict. */
    data class ReadOnly(val reason: String, val verified: Boolean = true) : EnvironmentTextAdmission
}

internal fun EnvironmentFilePayload.textAdmission(environmentId: String): EnvironmentTextAdmission {
    fun readOnly(message: String) = EnvironmentTextAdmission.ReadOnly(message)
    fun unverified(message: String) = EnvironmentTextAdmission.ReadOnly(message, verified = false)
    if (kind == EnvironmentFileKind.TooLarge || sizeBytes > EnvironmentTextMaxBytes) {
        return readOnly(reason ?: EnvironmentTextLimitMessage)
    }
    if ((kind != EnvironmentFileKind.Text && kind != EnvironmentFileKind.Markdown) || binaryContent != null) {
        return readOnly(reason ?: "Only plain UTF-8 text and Markdown files can be edited.")
    }
    val raw = textContent ?: return unverified("Complete file text is unavailable.")
    val digest = contentSha256 ?: return unverified("The original file checksum is unavailable.")
    if (raw.length > EnvironmentTextMaxBytes || sizeBytes < raw.length) {
        return unverified("The preview does not match the complete file.")
    }
    val bytes = try {
        raw.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return unverified("The preview is not valid UTF-8 text.")
    }
    if (bytes.size.toLong() != sizeBytes || bytes.environmentSha256() != digest) {
        return unverified("The preview does not match the original file bytes.")
    }
    if ('\u0000' in raw) return readOnly("Text containing NUL cannot be edited safely.")
    val format = TextFormat.detect(raw)
        ?: return readOnly("Mixed line endings or bare carriage returns cannot be edited safely.")
    return EnvironmentTextAdmission.Editable(
        LoadedTextSnapshot(FileIdentity(environmentId, canonicalPath), format, format.editableText(raw), digest),
    )
}
