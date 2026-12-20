package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult

/** Request address of a file on a specific execution environment. */
public data class EnvironmentFileLocation(
    public val environmentId: String,
    public val path: String,
)

/** Validation condition for reading an environment file. */
public sealed interface FileReadCondition {
    /** One-off read without metadata versioning. */
    public data object Once : FileReadCondition

    /** Read full content and request a metadata validator when the environment supplies one. */
    public data object Observe : FileReadCondition

    /** Read only if the environment's current metadata validator differs from [version]. */
    public data class IfChanged(public val version: String) : FileReadCondition {
        init {
            require(version.isNotEmpty()) { "File version must not be empty." }
        }
    }
}

/** Result of reading an environment file through [EnvironmentFileReader]. */
public sealed interface EnvironmentFileRead {
    public data class Content(
        public val payload: EnvironmentFilePayload,
        public val version: String? = null,
    ) : EnvironmentFileRead

    public data object Unchanged : EnvironmentFileRead
}

/** Read-only file access scoped to an authenticated user's registered environments. */
public interface EnvironmentFileReader {
    /**
     * Reads one file at [location]. Null [maxBytes] selects the receiver's normal preview budget;
     * an explicit budget cannot raise its limits.
     */
    public suspend fun read(
        location: EnvironmentFileLocation,
        maxBytes: Long? = null,
        condition: FileReadCondition = FileReadCondition.Once,
    ): EnvironmentFileRead
}

/** Convenience one-off file read using [FileReadCondition.Once]. */
public suspend fun EnvironmentFileReader.readFile(
    location: EnvironmentFileLocation,
    maxBytes: Long? = null,
): EnvironmentFilePayload = when (val result = read(location, maxBytes = maxBytes, condition = FileReadCondition.Once)) {
    is EnvironmentFileRead.Content -> result.payload
    EnvironmentFileRead.Unchanged -> error("Unconditional file read returned Unchanged for ${location.path}.")
}

/**
 * Environment file previews, conditional text saves and explicit opens on the original device.
 * Requests must not fall back to a different environment.
 */
public interface EnvironmentFilesPort : EnvironmentFileReader {
    public suspend fun listEntries(
        environmentId: String,
        directory: String,
        workingDirectory: String? = null,
        maxEntries: Int = 500,
    ): EnvironmentDirectoryPage

    /** Replace the exact file read, only if its original bytes still match [expectedSha256]. */
    public suspend fun writeText(
        environmentId: String,
        canonicalPath: String,
        expectedSha256: String,
        bytes: ByteArray,
        submittedSha256: String,
    ): EnvironmentFileWriteResult

    /** Dispatches once on user request; a started result does not mean the file was displayed. */
    public suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String? = null,
    ): EnvironmentFileOpenLocalResult
}

public sealed interface EnvironmentFileWriteResult {
    public data class Written(
        val canonicalPath: String, val bytesWritten: Long, val contentSha256: String,
    ) : EnvironmentFileWriteResult

    public data class Conflict(
        val reason: EnvironmentFileConflictReason, val actualStat: EnvironmentFileStat?,
    ) : EnvironmentFileWriteResult

    public data class NotApplied(val message: String) : EnvironmentFileWriteResult
    public data class OutcomeUnknown(val message: String) : EnvironmentFileWriteResult
}

public enum class EnvironmentFileConflictReason { NotFound, RevisionMismatch }

public data class EnvironmentFileStat(
    val exists: Boolean, val kind: EnvironmentEntryKind?, val sizeBytes: Long?, val sha256: String?,
)

/** The read receiver proved that the requested path is absent or no longer a readable file. */
public class EnvironmentFileUnavailableException(
    public val reason: EnvironmentFileConflictReason,
    message: String,
) : Exception(message)

public enum class EnvironmentFileKind { Text, Markdown, Html, Image, TooLarge, UnsupportedBinary }

public data class EnvironmentFilePayload(
    public val canonicalPath: String,
    public val mimeType: String?,
    public val kind: EnvironmentFileKind,
    public val sizeBytes: Long,
    public val textContent: String? = null,
    /** Validated raster image or font bytes, never a transport encoding. */
    public val binaryContent: ByteArray? = null,
    public val imageWidth: Int? = null,
    public val imageHeight: Int? = null,
    public val reason: String? = null,
    /** SHA-256 of the original full-file bytes in lowercase hex, when available. */
    public val contentSha256: String? = null,
)

public data class HtmlPreviewBundle(val srcdoc: String, val warnings: List<String>)
