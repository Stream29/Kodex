package io.github.stream29.kodex.app.application.contract

public actual fun resolveWorkspaceFileReference(rootDirectory: String, reference: String): String? =
    WorkspacePath.parse(rootDirectory)?.resolve(reference, allowAbsolute = true, allowFileUri = true)

internal data class WorkspacePath(
    val anchor: String,
    val segments: List<String>,
    val windows: Boolean,
) {
    private val separator get() = if (windows) "\\" else "/"

    operator fun contains(other: WorkspacePath): Boolean =
        anchor.equals(other.anchor, ignoreCase = windows) && segments.size <= other.segments.size &&
            segments.indices.all { segments[it].equals(other.segments[it], ignoreCase = windows) }

    fun resolve(
        reference: String,
        referencingFile: String? = null,
        allowAbsolute: Boolean = false,
        allowFileUri: Boolean = false,
    ): String? {
        val urlPath = reference.trim().substringBefore('#').substringBefore('?')
        if (urlPath.isBlank()) return null
        if (urlPath.startsWith("file:", ignoreCase = true)) {
            if (!allowFileUri || !allowAbsolute) return null
            if (!urlPath.startsWith("file:///", ignoreCase = true) ||
                urlPath.startsWith("file:////", ignoreCase = true) ||
                '\\' in urlPath
            ) return null
            val decoded = decodePath(urlPath.drop(7)) ?: return null
            if (decoded.any { it.isISOControl() } || decoded.startsWith("//") || decoded.startsWith("\\\\")) return null
            val filePath = if (windows && decoded.length >= 4 &&
                decoded[0] == '/' && decoded[1].isAsciiLetter() && decoded[2] == ':' && decoded[3] == '/'
            ) decoded.drop(1) else decoded
            val absolute = parse(filePath) ?: return null
            return absolute.takeIf { contains(it) && it.segments.size > segments.size }?.toString()
        }
        if (urlPath.startsWith("//") || urlPath.startsWith("\\\\")) return null
        val path = decodePath(urlPath) ?: return null
        if (path.any { it.isISOControl() } || path.startsWith("//") || path.startsWith("\\\\")) return null
        val absolute = parse(path)
        if (absolute != null) {
            return absolute.takeIf { allowAbsolute && contains(it) && it.segments.size > segments.size }?.toString()
        }
        if (path.startsWith('/') || path.startsWith('\\') || ':' in path || (!windows && '\\' in path)) return null
        val base = if (referencingFile == null) segments else {
            val file = parse(referencingFile) ?: return null
            if (!contains(file) || file.segments.size <= segments.size) return null
            file.segments.dropLast(1)
        }
        val resolved = normalize(base, if (windows) path.replace('\\', '/') else path, segments.size) ?: return null
        return copy(segments = resolved).takeIf { resolved.size > segments.size }?.toString()
    }

    override fun toString(): String =
        if (segments.isEmpty()) anchor else anchor + segments.joinToString(separator)

    companion object {
        fun parse(path: String): WorkspacePath? {
            if (path.any { it.isISOControl() }) return null
            val slashPath = path.replace('\\', '/')
            val drive = slashPath.length >= 3 && slashPath[0].isAsciiLetter() && slashPath.substring(1, 3) == ":/"
            val unc = slashPath.startsWith("//") && !slashPath.startsWith("///")
            return when {
                drive -> WorkspacePath(
                    slashPath.take(2) + "\\",
                    normalize(emptyList(), slashPath.drop(3), 0) ?: return null,
                    windows = true,
                )
                unc -> {
                    val chunks = slashPath.drop(2).split('/')
                    if (chunks.size < 2 || chunks.take(2).any { it.isBlank() || it in listOf(".", "..", "?") }) return null
                    WorkspacePath(
                        "\\\\${chunks[0]}\\${chunks[1]}\\",
                        normalize(emptyList(), chunks.drop(2).joinToString("/"), 0) ?: return null,
                        windows = true,
                    )
                }
                path.startsWith('/') && '\\' !in path ->
                    WorkspacePath("/", normalize(emptyList(), path, 0) ?: return null, windows = false)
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
