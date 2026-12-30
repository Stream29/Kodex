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

/** Follows links. Only a missing path or non-directory ancestor returns null; [beforeRead] enables ReadFile preflight classification. */
internal expect fun hostContextMetadataOrNull(path: Path, beforeRead: Boolean = false): FileMetadata?

internal class MissingWorkingDirectoryException(val logicalPath: String) :
    IllegalArgumentException("Working directory does not exist or is not a directory: $logicalPath")

internal data class ResolvedEnvironmentPath(
    val physical: Path,
    val logical: String,
)

/**
 * Resolves paths strictly according to this environment's [osPlatform] and [fileSystem].
 */
internal class ClientAgentPathResolver(
    val osPlatform: OsPlatform,
    val fileSystem: CoroutineFileSystem,
    private val userHomeOverride: Path? = null,
    private val defaultWorkingDirectory: Path? = null,
) {
    fun effectiveUserHomePhysical(): Path? = userHomeOverride ?: userHomeDirectory()

    fun defaultWorkingDirectoryPhysical(): Path =
        defaultWorkingDirectory ?: effectiveUserHomePhysical() ?: Path(".")

    suspend fun resolveWorkingDirectory(rawWorkingDirectory: String): ResolvedEnvironmentPath {
        val requested = resolveEntry(rawWorkingDirectory)
        fun missing() = MissingWorkingDirectoryException(requested.logical)
        if (contextMetadataOrNull(requested.physical)?.isDirectory != true) throw missing()
        val physical = try {
            fileSystem.resolve(requested.physical)
        } catch (failure: FileNotFoundException) {
            // Some filesystem implementations also use this exception for inaccessible paths.
            if (contextMetadataOrNull(requested.physical)?.isDirectory != true) throw missing()
            throw failure
        }
        return ResolvedEnvironmentPath(physical, physicalAsLogical(physical))
    }

    suspend fun contextMetadataOrNull(path: Path, beforeRead: Boolean = false): FileMetadata? =
        if (fileSystem === SystemCoroutineFileSystem) {
            withContext(Dispatchers.IO) { hostContextMetadataOrNull(path, beforeRead) }
        } else fileSystem.metadataOrNull(path)

    suspend fun resolvePath(rawPath: String): ResolvedEnvironmentPath {
        val requested = resolveEntry(rawPath)
        if (fileSystem.isDescriptor(requested.physical)) descriptorRejected()
        val metadata = contextMetadataOrNull(requested.physical) ?: return requested
        if (!metadata.isRegularFile && !metadata.isDirectory) return requested
        val canonical = fileSystem.resolve(requested.physical)
        return ResolvedEnvironmentPath(canonical, physicalAsLogical(canonical))
    }

    internal fun isSelfContainedPath(rawPath: String): Boolean {
        require(rawPath.isNotBlank() && '\u0000' !in rawPath) { "Path must be non-blank and contain no NUL characters" }
        return isHomePath(rawPath) || isLogicalAbsolute(rawPath, osPlatform)
    }

    /**
     * Resolves the final directory entry without following its last symlink, canonicalizing
     * the parent directory when it exists and is a directory while propagating permission or
     * I/O errors.
     */
    internal suspend fun canonicalEntry(rawPath: String, workingDirectory: String? = null): ResolvedEnvironmentPath {
        val entry = resolveEntry(rawPath, workingDirectory)
        val parent = entry.physical.parent ?: return entry
        if (contextMetadataOrNull(parent)?.isDirectory != true) return entry
        return entry.copy(physical = Path(fileSystem.resolve(parent), entry.physical.name))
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
        return ResolvedEnvironmentPath(Path(normalized), normalized)
    }

    suspend fun resolveKodexHome(overridePath: String?): String {
        val raw = overridePath?.takeUnless(String::isBlank) ?: "~/.kodex"
        return resolvePath(raw).logical
    }

    suspend fun formatPhysicalAsLogical(physical: Path): String =
        physicalAsLogical(if (fileSystem.exists(physical)) fileSystem.resolve(physical) else physical)

    fun physicalAsLogical(physical: Path): String =
        normalizePathForPlatform(physical.toString(), osPlatform)

    suspend fun nearestExistingDirectory(path: ResolvedEnvironmentPath): String? {
        var cursorLogical = parentLogicalPath(path.logical, osPlatform)
        while (cursorLogical != null) {
            val candidate = Path(cursorLogical)
            if (contextMetadataOrNull(candidate)?.isDirectory == true) return formatPhysicalAsLogical(candidate)
            cursorLogical = parentLogicalPath(cursorLogical, osPlatform)
        }
        return null
    }

    private suspend fun expandTilde(rawPath: String): String {
        require(rawPath.isNotBlank() && '\u0000' !in rawPath) { "Path must be non-blank and contain no NUL characters" }
        if (!isHomePath(rawPath)) {
            return rawPath
        }
        val homePhysical = effectiveUserHomePhysical()
        val homeLogical = homePhysical?.let { formatPhysicalAsLogical(it) }
            ?: throw IllegalArgumentException("User home directory is unavailable for path expansion: $rawPath")
        if (rawPath == "~") return homeLogical
        val suffix = rawPath.substring(2)
        return joinLogical(homeLogical, suffix, osPlatform)
    }

    private fun isHomePath(rawPath: String): Boolean =
        rawPath == "~" ||
            rawPath.startsWith("~/") ||
            (osPlatform == OsPlatform.Windows && rawPath.startsWith("~\\"))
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

internal fun isLogicalAbsolute(path: String, platform: OsPlatform): Boolean = when (platform) {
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

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
