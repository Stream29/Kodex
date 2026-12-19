package io.github.stream29.kodex.app.application.contract

public actual fun resolveEnvironmentFileReference(rootDirectory: String, reference: String): String? =
    EnvironmentPath.parse(rootDirectory)?.resolveConversationLink(reference)

internal data class EnvironmentPath(
    val anchor: String,
    val segments: List<String>,
    val windows: Boolean,
) {
    private val separator get() = if (windows) "\\" else "/"

    operator fun contains(other: EnvironmentPath): Boolean =
        anchor.equals(other.anchor, ignoreCase = windows) && segments.size <= other.segments.size &&
            segments.indices.all { segments[it].equals(other.segments[it], ignoreCase = windows) }

    fun resolveConversationLink(reference: String): String? {
        val urlPath = reference.urlPath()
        val resolved = if (urlPath.startsWith("file:", ignoreCase = true)) {
            if (!urlPath.startsWith("file:///", ignoreCase = true) || '\\' in urlPath) return null
            val decoded = localPath(urlPath.drop(7).withoutLineNumber()) ?: return null
            val absolute = if (windows && decoded.length >= 4 &&
                decoded[0] == '/' && decoded[1].isAsciiLetter() && decoded[2] == ':' && decoded[3] == '/'
            ) decoded.drop(1) else decoded
            parse(absolute)
        } else {
            val pathWithoutLine = urlPath.withoutLineNumber()
            // A bare "Main.kt:42" looks like a URI scheme. Admit only that filename form;
            // for an ambiguous literal colon in a relative filename, use "./" or "%3A".
            val bareFilenameWithLine = pathWithoutLine != urlPath && '.' in pathWithoutLine &&
                !pathWithoutLine.hasUriScheme()
            if (urlPath.hasUriScheme() && !urlPath.hasDrivePrefix() && !bareFilenameWithLine) return null
            val path = localPath(pathWithoutLine) ?: return null
            parse(path) ?: resolveRelative(path, segments, floor = 0, allowColon = !windows)
        }
        return resolved?.takeIf {
            it.windows == windows && it.segments.isNotEmpty() && !it.toString().equals(toString(), ignoreCase = windows)
        }?.toString()
    }

    /** Untrusted HTML assets may only resolve relative to a file strictly inside this root. */
    fun resolve(reference: String, referencingFile: String): String? {
        val path = localPath(reference.urlPath()) ?: return null
        if (parse(path) != null) return null
        val file = parse(referencingFile) ?: return null
        if (!contains(file) || file.segments.size <= segments.size) return null
        return resolveRelative(path, file.segments.dropLast(1), floor = segments.size)
            ?.takeIf { it.segments.size > segments.size }?.toString()
    }

    private fun resolveRelative(path: String, base: List<String>, floor: Int, allowColon: Boolean = false): EnvironmentPath? {
        if (path.startsWith('/') || path.startsWith('\\') || (!allowColon && ':' in path) || (!windows && '\\' in path)) return null
        val resolved = normalize(base, if (windows) path.replace('\\', '/') else path, floor) ?: return null
        return copy(segments = resolved)
    }

    private fun String.urlPath() = trim().substringBefore('#').substringBefore('?')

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
                    normalize(emptyList(), slashPath.drop(3), 0) ?: return null,
                    windows = true,
                )
                unc -> {
                    val chunks = slashPath.drop(2).split('/')
                    if (chunks.size < 2 || chunks.take(2).any { it.isBlank() || it in listOf(".", "..", "?") }) return null
                    EnvironmentPath(
                        "\\\\${chunks[0]}\\${chunks[1]}\\",
                        normalize(emptyList(), chunks.drop(2).joinToString("/"), 0) ?: return null,
                        windows = true,
                    )
                }
                path.startsWith('/') && '\\' !in path ->
                    EnvironmentPath("/", normalize(emptyList(), path, 0) ?: return null, windows = false)
                else -> null
            }
        }

        private fun normalize(base: List<String>, path: String, floor: Int): List<String>? {
            val parts = base.toMutableList()
            for (segment in path.split('/')) when (segment) {
                "", "." -> Unit
                ".." -> if (parts.size > floor) parts.removeAt(parts.lastIndex) else return null
                else -> parts.add(segment)
            }
            return parts
        }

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

        private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'
    }
}
