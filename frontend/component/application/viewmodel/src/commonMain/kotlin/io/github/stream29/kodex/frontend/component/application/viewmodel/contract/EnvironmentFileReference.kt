package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.env.protocol.CwdEnvironmentMatch
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.matchCwdEnvironment

public actual fun <T> resolveEnvironmentFileReference(
    environments: Iterable<T>,
    defaultEnvironmentId: String,
    baseDirectory: String,
    reference: String,
    environmentId: (T) -> String,
    displayName: (T) -> String,
    osPlatform: (T) -> OsPlatform,
): EnvironmentFileLocation? {
    val urlPath = reference.urlPath()
    if (urlPath.isBlank() || urlPath.any(Char::isISOControl)) return null
    val parsedBase = EnvironmentPath.parse(baseDirectory)
    val defaultEnvironment = environments.firstOrNull { environmentId(it) == defaultEnvironmentId }
    val defaultWindows = defaultEnvironment?.let { osPlatform(it) == OsPlatform.Windows } ?: parsedBase?.windows

    // 1. file: URIs always belong to the default environment and only hostless file:/// is accepted.
    if (urlPath.startsWith("file:", ignoreCase = true)) {
        if (defaultEnvironmentId.isBlank()) return null
        if (!urlPath.startsWith("file:///", ignoreCase = true) || '\\' in urlPath) return null
        val decoded = localPath(urlPath.drop(7).withoutLineNumber()) ?: return null
        if (decoded == "/~" || decoded.startsWith("/~/")) return null
        val windowsDriveInFileUri = decoded.length >= 4 &&
            decoded[0] == '/' && decoded[1].isAsciiLetter() && decoded[2] == ':' && decoded[3] == '/'
        val absolute = if (defaultWindows != false && windowsDriveInFileUri) decoded.drop(1) else decoded
        val resolved = EnvironmentPath.parse(absolute) ?: return null
        val path = resolved.validatedAbsolutePath(defaultWindows, parsedBase) ?: return null
        return EnvironmentFileLocation(defaultEnvironmentId, path)
    }

    // 2. Strip a trailing literal :line before percent-decoding (%3A remains a literal filename colon).
    val pathWithoutLine = urlPath.withoutLineNumber()

    // 3. Recognize <env_name>:<path>, excluding Windows drive prefixes, reserved URI schemes,
    // and prefixes containing path separators.
    val colon = pathWithoutLine.indexOf(':')
    if (colon >= 0) {
        val prefix = pathWithoutLine.substring(0, colon)
        if ('/' !in prefix && '\\' !in prefix && !pathWithoutLine.hasDrivePrefix()) {
            if (prefix.isEmpty()) return null
            if (prefix.lowercase() in ReservedUriSchemes) return null
            val rest = pathWithoutLine.substring(colon + 1)
            if (rest.isBlank()) return null
            val matched = when (val match = environments.matchCwdEnvironment(prefix, displayName)) {
                is CwdEnvironmentMatch.Unique -> match.environment
                CwdEnvironmentMatch.Unknown, CwdEnvironmentMatch.Ambiguous -> return null
            }
            val targetEnvironmentId = environmentId(matched)
            if (targetEnvironmentId.isBlank()) return null
            if (rest.startsWith("file:", ignoreCase = true)) return null
            if (rest.hasUriScheme() && !rest.hasDrivePrefix()) return null
            val targetWindows = osPlatform(matched) == OsPlatform.Windows
            val sameAsDefault = targetEnvironmentId == defaultEnvironmentId
            val resolvedPath = resolveTargetPath(
                targetWindows = targetWindows,
                parsedBase = if (sameAsDefault) parsedBase else null,
                rawPath = rest,
            ) ?: return null
            return EnvironmentFileLocation(targetEnvironmentId, resolvedPath)
        }
    }

    // 4. Default-environment path (relative, absolute, or ~/...).
    if (defaultEnvironmentId.isBlank()) return null
    // A bare "Main.kt:42" looks like a URI scheme before stripping :42. Admit only that filename form;
    // reject bare scheme-like strings such as "tel:12345" or "http:80".
    val bareFilenameWithLine = pathWithoutLine != urlPath && '.' in pathWithoutLine &&
        !pathWithoutLine.hasUriScheme()
    if (urlPath.hasUriScheme() && !urlPath.hasDrivePrefix() && !bareFilenameWithLine) return null
    val resolvedPath = resolveTargetPath(
        targetWindows = defaultWindows,
        parsedBase = parsedBase,
        rawPath = pathWithoutLine,
    ) ?: return null
    return EnvironmentFileLocation(defaultEnvironmentId, resolvedPath)
}

/**
 * Resolves [rawPath] for the selected target environment.
 *
 * @param targetWindows null when the target platform is unknown.
 * @param parsedBase null when the target has no usable base directory.
 * @return null when no acceptable target path is obtained; a rejected absolute target is not
 * reinterpreted as relative.
 */
private fun resolveTargetPath(
    targetWindows: Boolean?,
    parsedBase: EnvironmentPath?,
    rawPath: String,
): String? {
    val decoded = localPath(rawPath) ?: return null
    if (decoded.startsWith('~')) {
        return resolveHomeAnchoredPath(decoded, targetWindows)
    }
    val parsedAbsolute = EnvironmentPath.parse(decoded)
    if (parsedAbsolute != null) return parsedAbsolute.validatedAbsolutePath(targetWindows, parsedBase)
    val base = parsedBase ?: return null
    if (targetWindows != null && base.windows != targetWindows) return null
    val resolved = base.resolveRelativePath(decoded, allowColon = !base.windows) ?: return null
    if (resolved.segments.isEmpty() || resolved.toString().equals(base.toString(), ignoreCase = base.windows)) {
        return null
    }
    return resolved.toString()
}

/**
 * Validates an already parsed absolute target against the target platform, colon rules, and base directory.
 *
 * @param targetWindows null when the target platform is unknown.
 * @param parsedBase null when the target has no usable base directory.
 * @return null when the identified absolute target is rejected, otherwise its normalized path string.
 */
private fun EnvironmentPath.validatedAbsolutePath(
    targetWindows: Boolean?,
    parsedBase: EnvironmentPath?,
): String? {
    if (targetWindows != null && windows != targetWindows) return null
    if (windows && segments.any { ':' in it }) return null
    if (segments.isEmpty()) return null
    val path = toString()
    if (parsedBase != null && windows == parsedBase.windows &&
        path.equals(parsedBase.toString(), ignoreCase = windows)
    ) return null
    return path
}

private fun resolveHomeAnchoredPath(decoded: String, targetWindows: Boolean?): String? {
    if (decoded == "~") return null
    val isPosixHome = decoded.startsWith("~/")
    val isWindowsHome = decoded.startsWith("~\\")
    if (!isPosixHome && !isWindowsHome) return null
    if (isWindowsHome && targetWindows != true) return null
    val useWindows = targetWindows == true
    val suffix = decoded.substring(2)
    if (!useWindows && '\\' in suffix) return null
    if (useWindows && ':' in suffix) return null
    val segments = EnvironmentPath.normalizeSegments(
        base = emptyList(),
        path = if (useWindows) suffix.replace('\\', '/') else suffix,
        floor = 0,
    ) ?: return null
    if (segments.isEmpty()) return null
    return if (useWindows) "~\\" + segments.joinToString("\\") else "~/" + segments.joinToString("/")
}

private val ReservedUriSchemes = setOf(
    "http", "https", "data", "kodex-media", "javascript", "mailto",
    "file", "ftp", "ftps", "ws", "wss", "tel", "blob", "about", "vbscript", "urn",
)

private fun String.urlPath(): String = trim().substringBefore('#').substringBefore('?')

private fun String.withoutLineNumber(): String {
    val colon = lastIndexOf(':')
    // Split the literal location delimiter before decoding: %3A can be part of a filename.
    if (colon <= maxOf(lastIndexOf('/'), lastIndexOf('\\')) + 1 || colon == lastIndex) return this
    return if (substring(colon + 1).all { it in '0'..'9' }) substring(0, colon) else this
}

private fun String.hasUriScheme(): Boolean {
    val colon = indexOf(':')
    return colon > 0 && first().isAsciiLetter() &&
        take(colon).all { it.isAsciiLetter() || it in '0'..'9' || it in "+-." }
}

private fun String.hasDrivePrefix(): Boolean =
    length >= 3 && this[0].isAsciiLetter() && this[1] == ':' && this[2] in "/\\"

private fun localPath(urlPath: String): String? {
    if (urlPath.isBlank() || urlPath.startsWithNetworkPath()) return null
    return decodePath(urlPath)?.takeUnless { it.any(Char::isISOControl) || it.startsWithNetworkPath() }
}

private fun String.startsWithNetworkPath(): Boolean =
    length >= 2 && (this[0] == '/' || this[0] == '\\') && (this[1] == '/' || this[1] == '\\')

private fun decodePath(path: String): String? {
    if ('%' !in path) return path
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < path.length) {
        if (path[i] == '%') {
            val high = path.getOrNull(i + 1)?.digitToIntOrNull(16) ?: return null
            val low = path.getOrNull(i + 2)?.digitToIntOrNull(16) ?: return null
            val byte = (high * 16 + low).toByte()
            if (byte == '/'.code.toByte() || byte == '\\'.code.toByte()) return null
            bytes.add(byte)
            i += 3
        } else {
            val end = path.indexOf('%', i).takeIf { it >= 0 } ?: path.length
            bytes.addAll(path.substring(i, end).encodeToByteArray().toList())
            i = end
        }
    }
    return try {
        bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

internal data class EnvironmentPath(
    val anchor: String,
    val segments: List<String>,
    val windows: Boolean,
) {
    private val separator get() = if (windows) "\\" else "/"

    operator fun contains(other: EnvironmentPath): Boolean =
        anchor.equals(other.anchor, ignoreCase = windows) && segments.size <= other.segments.size &&
            segments.indices.all { segments[it].equals(other.segments[it], ignoreCase = windows) }

    fun resolveRelativePath(path: String, allowColon: Boolean = false): EnvironmentPath? =
        resolveRelative(path, segments, floor = 0, allowColon = allowColon)

    /** Untrusted HTML assets may only resolve relative to a file strictly inside this root. */
    fun resolve(reference: String, referencingFile: String): String? {
        val path = localPath(reference.urlPath()) ?: return null
        if (path == "~" || path.startsWith("~/") || path.startsWith("~\\")) return null
        if (parse(path) != null) return null
        val file = parse(referencingFile) ?: return null
        if (!contains(file) || file.segments.size <= segments.size) return null
        return resolveRelative(path, file.segments.dropLast(1), floor = segments.size)
            ?.takeIf { it.segments.size > segments.size }?.toString()
    }

    private fun resolveRelative(path: String, base: List<String>, floor: Int, allowColon: Boolean = false): EnvironmentPath? {
        if (path.startsWith('/') || path.startsWith('\\') || (!allowColon && ':' in path) || (!windows && '\\' in path)) return null
        val resolved = normalizeSegments(base, if (windows) path.replace('\\', '/') else path, floor) ?: return null
        return copy(segments = resolved)
    }

    override fun toString(): String =
        if (segments.isEmpty()) anchor else anchor + segments.joinToString(separator)

    companion object {
        fun parse(path: String): EnvironmentPath? {
            if (path.any { it.isISOControl() }) return null
            val slashPath = path.replace('\\', '/')
            val drive = slashPath.length >= 3 && slashPath[0].isAsciiLetter() && slashPath.substring(1, 3) == ":/"
            val unc = slashPath.startsWith("//") && !slashPath.startsWith("///")
            return when {
                drive -> EnvironmentPath(
                    slashPath.take(2) + "\\",
                    normalizeSegments(emptyList(), slashPath.drop(3), 0) ?: return null,
                    windows = true,
                )
                unc -> {
                    val chunks = slashPath.drop(2).split('/')
                    if (chunks.size < 2 || chunks.take(2).any { it.isBlank() || it in listOf(".", "..", "?") }) return null
                    EnvironmentPath(
                        "\\\\${chunks[0]}\\${chunks[1]}\\",
                        normalizeSegments(emptyList(), chunks.drop(2).joinToString("/"), 0) ?: return null,
                        windows = true,
                    )
                }
                path.startsWith('/') && '\\' !in path ->
                    EnvironmentPath("/", normalizeSegments(emptyList(), path, 0) ?: return null, windows = false)
                else -> null
            }
        }

        fun normalizeSegments(base: List<String>, path: String, floor: Int): List<String>? {
            val parts = base.toMutableList()
            for (segment in path.split('/')) when (segment) {
                "", "." -> Unit
                ".." -> if (parts.size > floor) parts.removeAt(parts.lastIndex) else return null
                else -> parts.add(segment)
            }
            return parts
        }
    }
}
