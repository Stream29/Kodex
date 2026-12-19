package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult

/**
 * Environment file previews, conditional text saves and explicit opens on the original device.
 * The specified environment resolves relative targets against the supplied working directory,
 * or its own default when omitted. Requests must not fall back to a different environment.
 */
public interface EnvironmentFilesPort {
    public suspend fun listEntries(
        environmentId: String,
        directory: String,
        workingDirectory: String? = null,
        maxEntries: Int = 500,
    ): EnvironmentDirectoryPage

    /** Null selects the receiver's normal preview budget. An explicit budget cannot raise its limits. */
    public suspend fun readFile(
        environmentId: String,
        path: String,
        workingDirectory: String? = null,
        maxBytes: Long? = null,
    ): EnvironmentFilePayload

    /**
     * Reads an accepted image target. An empty [ifVersion] requests a version; null is a one-off read.
     * A null result means a previously supplied version still matches.
     */
    public suspend fun readInlineImage(
        environmentId: String,
        path: String,
        acceptsCanonicalPath: (String) -> Boolean,
        ifVersion: String?,
    ): EnvironmentInlineImage? = EnvironmentInlineImage(readFile(environmentId, path).also {
        require(acceptsCanonicalPath(it.canonicalPath)) { "The image resolves outside the selected directory." }
    }, version = null)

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

public data class EnvironmentInlineImage(val payload: EnvironmentFilePayload, val version: String?)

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
