package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.normalizePathForPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.files.FileNotFoundException
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.Path

/** Follows links. Only a missing path or non-directory ancestor returns null. */
internal expect fun hostContextMetadataOrNull(path: Path): FileMetadata?

internal class MissingWorkingDirectoryException(val logicalPath: String) :
    IllegalArgumentException("Working directory does not exist or is not a directory: $logicalPath")

internal data class ResolvedEnvironmentPath(
    val physical: Path,
    val logical: String,
    val existsInVirtualFs: Boolean = true,
    val nearestExistingVirtualAncestor: String? = null,
)

/**
 * Resolves paths strictly according to this environment's [osPlatform] and [fileSystem].
 *
 * When [virtualRootDirectory] is `null` (production), all paths resolve directly against the host
 * filesystem. When [virtualRootDirectory] is provided (multi-environment simulation tests), logical
 * paths (such as `/workspace/app` or `C:\workspace\app`) map deterministically inside the isolated
 * sandbox root while preserving platform-specific lexical formatting and Windows case-insensitivity.
 */
internal class ClientAgentPathResolver(
    val osPlatform: OsPlatform,
    val fileSystem: CoroutineFileSystem,
    private val userHomeOverride: Path? = null,
    private val defaultWorkingDirectory: Path? = null,
    private val virtualRootDirectory: Path? = null,
) {
    fun effectiveUserHomePhysical(): Path? = userHomeOverride ?: userHomeDirectory()

    fun defaultWorkingDirectoryPhysical(): Path =
        defaultWorkingDirectory ?: (if (virtualRootDirectory == null) effectiveUserHomePhysical() else userHomeOverride)
        ?: virtualRootDirectory ?: Path(".")

    suspend fun resolveWorkingDirectory(rawWorkingDirectory: String): ResolvedEnvironmentPath {
        val requested = resolveEntry(rawWorkingDirectory)
        fun missing() = MissingWorkingDirectoryException(requested.logical)
        if (!requested.existsInVirtualFs || contextMetadataOrNull(requested.physical)?.isDirectory != true) throw missing()
        val physical = try {
            fileSystem.resolve(requested.physical)
        } catch (failure: FileNotFoundException) {
            // Some filesystem implementations also use this exception for inaccessible paths.
            if (contextMetadataOrNull(requested.physical)?.isDirectory != true) throw missing()
            throw failure
        }
        return ResolvedEnvironmentPath(physical, physicalAsLogical(physical))
    }

    suspend fun contextMetadataOrNull(path: Path): FileMetadata? =
        if (fileSystem === SystemCoroutineFileSystem) withContext(Dispatchers.IO) { hostContextMetadataOrNull(path) }
        else fileSystem.metadataOrNull(path)

    suspend fun resolvePath(rawPath: String): ResolvedEnvironmentPath {
        val requested = resolveEntry(rawPath)
        if (!requested.existsInVirtualFs || contextMetadataOrNull(requested.physical) == null) return requested
        val canonical = fileSystem.resolve(requested.physical)
        return ResolvedEnvironmentPath(canonical, physicalAsLogical(canonical))
    }

    /** Resolve the final directory entry without following its last symlink. */
    suspend fun resolveEntry(rawPath: String?, workingDirectory: String? = null): ResolvedEnvironmentPath {
        val expandedWorkdir = workingDirectory?.let { expandTilde(it) }
        val expanded = rawPath?.let { expandTilde(it) }
        val combined = if (expanded != null && isLogicalAbsolute(expanded, osPlatform)) expanded else {
            val base = if (expandedWorkdir != null && isLogicalAbsolute(expandedWorkdir, osPlatform)) expandedWorkdir else {
                val default = formatPhysicalAsLogical(defaultWorkingDirectoryPhysical())
                expandedWorkdir?.let { joinLogical(default, it, osPlatform) } ?: default
            }
            expanded?.let { joinLogical(base, it, osPlatform) } ?: base
        }
        val normalized = normalizePathForPlatform(combined, osPlatform)
        virtualRootDirectory?.let { return resolveVirtualHostPath(it, normalized) }
        return ResolvedEnvironmentPath(Path(normalized), normalized)
    }

    suspend fun resolveKodexHome(overridePath: String?): String {
        val raw = overridePath?.takeUnless(String::isBlank) ?: "~/.kodex"
        return resolvePath(raw).logical
    }

    suspend fun formatPhysicalAsLogical(physical: Path): String =
        physicalAsLogical(if (fileSystem.exists(physical)) fileSystem.resolve(physical) else physical)

    suspend fun physicalAsLogical(physical: Path): String {
        val virtualRoot = virtualRootDirectory
            ?: return normalizePathForPlatform(physical.toString(), osPlatform)
        val resolvedRoot = fileSystem.resolve(virtualRoot)
        val segments = canonicalPathRelativeTo(resolvedRoot, physical)
            ?: return normalizePathForPlatform(physical.toString(), osPlatform)
        return when (osPlatform) {
            OsPlatform.Linux, OsPlatform.Macos -> "/${segments.joinToString("/")}"
            OsPlatform.Windows -> {
                val first = segments.firstOrNull()
                if (first != null && first.length == 1 && first[0].isAsciiLetter()) {
                    val drive = "${first[0].uppercaseChar()}:"
                    val rest = segments.drop(1)
                    if (rest.isEmpty()) "$drive\\" else "$drive\\${rest.joinToString("\\")}"
                } else {
                    "\\${segments.joinToString("\\")}"
                }
            }
        }
    }

    suspend fun nearestExistingDirectory(path: ResolvedEnvironmentPath): String? {
        if (!path.existsInVirtualFs) return path.nearestExistingVirtualAncestor
        val physical = path.physical
        var cursor = physical.parent
        while (cursor != null) {
            if (contextMetadataOrNull(cursor)?.isDirectory == true) return formatPhysicalAsLogical(cursor)
            val next = cursor.parent
            if (next == null || next == cursor) break
            cursor = next
        }
        return null
    }

    private suspend fun resolveVirtualHostPath(
        virtualRoot: Path,
        normalized: String,
    ): ResolvedEnvironmentPath {
        val resolvedRoot = fileSystem.resolve(virtualRoot)
        val (drivePrefix, rawSegments) = splitVirtualSegments(normalized, osPlatform)
        val collapsed = mutableListOf<String>()
        for (segment in rawSegments) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (collapsed.isNotEmpty()) collapsed.removeAt(collapsed.lastIndex)
                else -> collapsed += segment
            }
        }

        val physicalSegments = buildList {
            if (drivePrefix != null) add(drivePrefix.first().uppercaseChar().toString())
            addAll(collapsed)
        }

        var current = resolvedRoot
        var allMatched = fileSystem.metadataOrNull(current)?.isDirectory == true
        var lastExistingVirtualPhysical: Path? = if (allMatched) current else null
        val matchedLogicalSegments = mutableListOf<String>()
        for ((index, segment) in physicalSegments.withIndex()) {
            val isDriveSlot = drivePrefix != null && index == 0
            val matchedChild = if (allMatched) {
                resolveSegmentUnder(
                    parent = current,
                    segment = segment,
                    caseInsensitive = osPlatform == OsPlatform.Windows,
                )
            } else {
                null
            }
            if (matchedChild == null) {
                allMatched = false
            }
            current = matchedChild ?: Path(current, segment)
            if (allMatched && fileSystem.metadataOrNull(current)?.isDirectory == true) {
                lastExistingVirtualPhysical = current
            }
            if (!isDriveSlot) {
                matchedLogicalSegments += current.name
            }
        }

        val canonicalLogical = when (osPlatform) {
            OsPlatform.Linux, OsPlatform.Macos -> {
                if (matchedLogicalSegments.isEmpty()) "/" else "/${matchedLogicalSegments.joinToString("/")}"
            }
            OsPlatform.Windows -> {
                if (drivePrefix != null) {
                    val drive = "${drivePrefix.first().uppercaseChar()}:"
                    if (matchedLogicalSegments.isEmpty()) "$drive\\" else "$drive\\${matchedLogicalSegments.joinToString("\\")}"
                } else {
                    if (matchedLogicalSegments.isEmpty()) "\\" else "\\${matchedLogicalSegments.joinToString("\\")}"
                }
            }
        }
        val nearestAncestorLogical = if (!allMatched) {
            lastExistingVirtualPhysical?.let { formatPhysicalAsLogical(it) }
        } else {
            null
        }
        return ResolvedEnvironmentPath(
            physical = current,
            logical = canonicalLogical,
            existsInVirtualFs = allMatched,
            nearestExistingVirtualAncestor = nearestAncestorLogical,
        )
    }

    private suspend fun resolveSegmentUnder(
        parent: Path,
        segment: String,
        caseInsensitive: Boolean,
    ): Path? {
        if (fileSystem.metadataOrNull(parent)?.isDirectory != true) return null
        return fileSystem.list(parent).firstOrNull { child ->
            if (caseInsensitive) {
                child.name.equals(segment, ignoreCase = true)
            } else {
                child.name == segment
            }
        }
    }

    private suspend fun expandTilde(rawPath: String): String {
        require(rawPath.isNotBlank() && '\u0000' !in rawPath) { "Path must be non-blank and contain no NUL characters" }
        val windows = osPlatform == OsPlatform.Windows
        if (rawPath != "~" && !rawPath.startsWith("~/") && !(windows && rawPath.startsWith("~\\"))) {
            return rawPath
        }
        val homePhysical = if (virtualRootDirectory == null) effectiveUserHomePhysical() else userHomeOverride ?: virtualRootDirectory
        val homeLogical = homePhysical?.let { formatPhysicalAsLogical(it) }
            ?: throw IllegalArgumentException("User home directory is unavailable for path expansion: $rawPath")
        if (rawPath == "~") return homeLogical
        val suffix = rawPath.substring(2)
        return joinLogical(homeLogical, suffix, osPlatform)
    }
}

/** Both paths must already be canonical. Compare physical segments using the actual host OS. */
internal fun canonicalPathRelativeTo(root: Path, target: Path): List<String>? {
    val windows = currentOsPlatform() == OsPlatform.Windows
    val separator = if (windows) '\\' else '/'
    val prefix = root.toString().trimEnd(separator)
    val candidate = target.toString()
    if (candidate.equals(root.toString(), ignoreCase = windows)) return emptyList()
    if (!candidate.startsWith("$prefix$separator", ignoreCase = windows)) return null
    return candidate.substring(prefix.length + 1).split(separator)
}

internal fun parentLogicalPath(logicalPath: String, platform: OsPlatform): String? {
    val normalized = normalizePathForPlatform(logicalPath, platform)
    return when (platform) {
        OsPlatform.Linux, OsPlatform.Macos -> {
            if (normalized == "/" || normalized == ".") return null
            val lastSlash = normalized.lastIndexOf('/')
            when {
                lastSlash < 0 -> null
                lastSlash == 0 -> "/"
                else -> normalized.substring(0, lastSlash)
            }
        }
        OsPlatform.Windows -> {
            if (normalized == "\\" || normalized == "." || normalized == "\\\\") return null
            if (normalized.length == 3 && normalized[0].isAsciiLetter() && normalized[1] == ':' && normalized[2] == '\\') {
                return null
            }
            val lastSep = normalized.lastIndexOf('\\')
            when {
                lastSep < 0 -> null
                lastSep == 0 -> "\\"
                lastSep == 2 && normalized[0].isAsciiLetter() && normalized[1] == ':' -> normalized.substring(0, 3)
                normalized.startsWith("\\\\") -> {
                    val parts = normalized.substring(2).split('\\').filter(String::isNotEmpty)
                    if (parts.size <= 2) null else "\\\\${parts.dropLast(1).joinToString("\\")}"
                }
                else -> normalized.substring(0, lastSep)
            }
        }
    }
}

private fun isLogicalAbsolute(path: String, platform: OsPlatform): Boolean = when (platform) {
    OsPlatform.Linux, OsPlatform.Macos -> path.startsWith("/")
    OsPlatform.Windows -> {
        (path.length >= 3 && path[0].isAsciiLetter() && path[1] == ':' && (path[2] == '\\' || path[2] == '/')) ||
            path.startsWith("\\\\") ||
            path.startsWith("\\") ||
            path.startsWith("/")
    }
}

internal fun joinLogical(base: String, relative: String, platform: OsPlatform): String =
    if (platform == OsPlatform.Windows) "${base.trimEnd('/', '\\')}\\$relative" else "${base.trimEnd('/')}/$relative"

private fun splitVirtualSegments(normalized: String, platform: OsPlatform): Pair<String?, List<String>> = when (platform) {
    OsPlatform.Linux, OsPlatform.Macos -> {
        null to normalized.trimStart('/').split('/').filter(String::isNotEmpty)
    }
    OsPlatform.Windows -> {
        if (normalized.length >= 2 && normalized[0].isAsciiLetter() && normalized[1] == ':') {
            val drive = normalized.substring(0, 2)
            val tail = normalized.substring(2).trimStart('\\').split('\\').filter(String::isNotEmpty)
            drive to tail
        } else {
            null to normalized.trimStart('\\').split('\\').filter(String::isNotEmpty)
        }
    }
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
