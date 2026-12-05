package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.normalizePathForPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path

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
        defaultWorkingDirectory ?: effectiveUserHomePhysical() ?: virtualRootDirectory ?: Path(".")

    suspend fun resolveWorkingDirectory(rawWorkingDirectory: String): ResolvedEnvironmentPath {
        val resolved = resolvePath(rawWorkingDirectory)
        val metadata = if (resolved.existsInVirtualFs) fileSystem.metadataOrNull(resolved.physical) else null
        require(metadata?.isDirectory == true) {
            "Working directory does not exist or is not a directory: ${resolved.logical}"
        }
        return resolved
    }

    suspend fun resolveFile(workingDirectory: String, rawPath: String): ResolvedEnvironmentPath {
        require(rawPath.isNotBlank() && '\u0000' !in rawPath) { "Path must be non-blank and contain no NUL characters" }
        val expanded = expandTilde(rawPath)
        val combined = if (isLogicalAbsolute(expanded, osPlatform)) {
            expanded
        } else {
            val base = resolvePath(workingDirectory).logical
            joinLogical(base, expanded, osPlatform)
        }
        return resolvePath(combined)
    }

    suspend fun resolvePath(rawPath: String): ResolvedEnvironmentPath {
        require(rawPath.isNotBlank() && '\u0000' !in rawPath) { "Path must be non-blank and contain no NUL characters" }
        val expanded = expandTilde(rawPath)
        val virtualRoot = virtualRootDirectory
        if (virtualRoot == null) {
            val physical = resolveRealHostPath(expanded)
            val logical = normalizePathForPlatform(physical.toString(), osPlatform)
            return ResolvedEnvironmentPath(physical = physical, logical = logical)
        }
        return resolveVirtualHostPath(virtualRoot, expanded)
    }

    suspend fun formatPhysicalAsLogical(physical: Path): String {
        val resolvedPhysical = runCatching { fileSystem.resolve(physical) }.getOrDefault(physical)
        val virtualRoot = virtualRootDirectory
            ?: return normalizePathForPlatform(resolvedPhysical.toString(), osPlatform)
        val resolvedRoot = runCatching { fileSystem.resolve(virtualRoot) }.getOrDefault(virtualRoot)
        val rootPrefix = resolvedRoot.toString().trimEnd('/', '\\')
        val fullString = resolvedPhysical.toString()
        if (!fullString.startsWith(rootPrefix)) {
            return normalizePathForPlatform(fullString, osPlatform)
        }
        val relative = fullString.removePrefix(rootPrefix).trimStart('/', '\\')
        if (relative.isEmpty()) {
            return if (osPlatform == OsPlatform.Windows) "\\" else "/"
        }
        val segments = relative.split('/', '\\').filter(String::isNotEmpty)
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

    suspend fun validateDirectory(rawPath: String): EnvironmentOperationResult.DirectoryValidation {
        if (rawPath.isBlank() || '\u0000' in rawPath) {
            return EnvironmentOperationResult.DirectoryValidation(
                valid = false,
                canonicalPath = null,
                error = "Invalid directory path",
            )
        }
        return try {
            val resolved = resolvePath(rawPath)
            val metadata = if (resolved.existsInVirtualFs) fileSystem.metadataOrNull(resolved.physical) else null
            if (metadata?.isDirectory == true) {
                EnvironmentOperationResult.DirectoryValidation(
                    valid = true,
                    canonicalPath = resolved.logical,
                    error = null,
                    nearestExistingAncestor = null,
                )
            } else {
                val nearestAncestor = if (!resolved.existsInVirtualFs) {
                    resolved.nearestExistingVirtualAncestor
                } else {
                    findNearestExistingAncestor(resolved.physical)
                }
                EnvironmentOperationResult.DirectoryValidation(
                    valid = false,
                    canonicalPath = null,
                    error = "Directory does not exist or is not a directory: $rawPath",
                    nearestExistingAncestor = nearestAncestor,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            EnvironmentOperationResult.DirectoryValidation(
                valid = false,
                canonicalPath = null,
                error = failure.message ?: "Failed to validate directory: $rawPath",
            )
        }
    }

    suspend fun listDirectories(rawPath: String?): EnvironmentOperationResult.DirectoryListing {
        val targetInput = rawPath?.takeIf(String::isNotBlank) ?: defaultLogicalDirectory()
        val resolved = resolvePath(targetInput)
        val metadata = if (resolved.existsInVirtualFs) fileSystem.metadataOrNull(resolved.physical) else null
        require(metadata?.isDirectory == true) {
            "Directory does not exist or is not a directory: $targetInput"
        }
        val children = fileSystem.list(resolved.physical)
            .filter { child -> fileSystem.metadataOrNull(child)?.isDirectory == true }
            .map { child -> formatPhysicalAsLogical(child) }
            .sortedWith(compareBy<String> { it.lowercase() }.thenBy { it })

        return EnvironmentOperationResult.DirectoryListing(
            path = resolved.logical,
            parentPath = parentLogicalPath(resolved.logical, osPlatform),
            entries = children,
        )
    }

    private suspend fun findNearestExistingAncestor(physical: Path): String? {
        val boundary = virtualRootDirectory?.let { root ->
            runCatching { fileSystem.resolve(root) }.getOrDefault(root)
        }
        var cursor = physical.parent
        while (cursor != null) {
            if (fileSystem.metadataOrNull(cursor)?.isDirectory == true) {
                val resolved = runCatching { fileSystem.resolve(cursor) }.getOrDefault(cursor)
                return formatPhysicalAsLogical(resolved)
            }
            if (boundary != null && cursor == boundary) break
            val next = cursor.parent
            if (next == null || next == cursor) break
            cursor = next
        }
        return null
    }

    private suspend fun defaultLogicalDirectory(): String {
        val virtualRoot = virtualRootDirectory
        if (virtualRoot != null) {
            val candidate = defaultWorkingDirectory ?: effectiveUserHomePhysical() ?: virtualRoot
            return formatPhysicalAsLogical(candidate)
        }
        val physical = defaultWorkingDirectory ?: effectiveUserHomePhysical() ?: Path(".")
        val resolved = runCatching { fileSystem.resolve(physical) }.getOrDefault(physical)
        return normalizePathForPlatform(resolved.toString(), osPlatform)
    }

    private suspend fun resolveRealHostPath(expanded: String): Path {
        val normalized = normalizePathForPlatform(expanded, osPlatform)
        val raw = Path(normalized)
        val anchored = if (raw.isAbsolute) {
            raw
        } else {
            val base = defaultWorkingDirectory ?: Path(".")
            Path(base, normalized)
        }
        return if (fileSystem.exists(anchored)) {
            fileSystem.resolve(anchored)
        } else {
            val parent = anchored.parent
            if (parent != null && fileSystem.exists(parent)) {
                Path(fileSystem.resolve(parent), anchored.name)
            } else {
                anchored
            }
        }
    }

    private suspend fun resolveVirtualHostPath(
        virtualRoot: Path,
        expanded: String,
    ): ResolvedEnvironmentPath {
        val normalized = normalizePathForPlatform(expanded, osPlatform)
        val resolvedRoot = runCatching { fileSystem.resolve(virtualRoot) }.getOrDefault(virtualRoot)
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
        if (rawPath != "~" && !rawPath.startsWith("~/") && !rawPath.startsWith("~\\")) {
            return rawPath
        }
        val homePhysical = effectiveUserHomePhysical()
            ?: throw IllegalArgumentException("User home directory is unavailable for path expansion: $rawPath")
        val homeLogical = formatPhysicalAsLogical(homePhysical)
        if (rawPath == "~") return homeLogical
        val suffix = rawPath.substring(2)
        return joinLogical(homeLogical, suffix, osPlatform)
    }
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

private fun joinLogical(base: String, relative: String, platform: OsPlatform): String {
    val sep = if (platform == OsPlatform.Windows) "\\" else "/"
    val cleanBase = base.trimEnd('/', '\\')
    val cleanRel = relative.trimStart('/', '\\')
    val joined = if (cleanBase.isEmpty()) "$sep$cleanRel" else "$cleanBase$sep$cleanRel"
    return normalizePathForPlatform(joined, platform)
}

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
