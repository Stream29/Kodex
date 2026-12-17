package io.github.stream29.kodex.app.application.contract

/**
 * Workspace previews, conditional text saves and explicit opens on the original device.
 * The specified environment resolves relative targets against the supplied working directory,
 * or its own default when omitted. Requests must not fall back to a different environment.
 */
public interface WorkspaceFilesPort {
    public suspend fun listEntries(
        environmentId: String,
        directory: String,
        workingDirectory: String? = null,
        maxEntries: Int = 500,
    ): WorkspaceDirectoryPage

    /** Null selects the receiver's normal preview budget. An explicit budget cannot raise its limits. */
    public suspend fun readFile(
        environmentId: String,
        path: String,
        workingDirectory: String? = null,
        maxBytes: Long? = null,
    ): WorkspaceFilePayload

    /**
     * Reads an accepted image target. An empty [ifVersion] requests a version; null is a one-off read.
     * A null result means a previously supplied version still matches.
     */
    public suspend fun readInlineImage(
        environmentId: String,
        path: String,
        acceptsCanonicalPath: (String) -> Boolean,
        ifVersion: String?,
    ): WorkspaceInlineImage? = WorkspaceInlineImage(readFile(environmentId, path).also {
        require(acceptsCanonicalPath(it.canonicalPath)) { "The image resolves outside the workspace directory." }
    }, version = null)

    /** Replace the exact file read, only if its original bytes still match [expectedSha256]. */
    public suspend fun writeText(
        environmentId: String,
        canonicalPath: String,
        expectedSha256: String,
        bytes: ByteArray,
        submittedSha256: String,
    ): WorkspaceFileWriteResult

    /** Dispatches once on user request; a started result does not mean the file was displayed. */
    public suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String? = null,
    ): WorkspaceOpenLocalResult
}

public data class WorkspaceInlineImage(val payload: WorkspaceFilePayload, val version: String?)

public sealed interface WorkspaceFileWriteResult {
    public data class Written(
        val canonicalPath: String, val bytesWritten: Long, val contentSha256: String,
    ) : WorkspaceFileWriteResult

    public data class Conflict(
        val reason: WorkspaceFileConflictReason, val actualStat: WorkspaceFileStat?,
    ) : WorkspaceFileWriteResult

    public data class NotApplied(val message: String) : WorkspaceFileWriteResult
    public data class OutcomeUnknown(val message: String) : WorkspaceFileWriteResult
}

public enum class WorkspaceFileConflictReason { NotFound, RevisionMismatch }

public data class WorkspaceFileStat(
    val exists: Boolean, val kind: WorkspaceEntryKind?, val sizeBytes: Long?, val sha256: String?,
)

/** The read receiver proved that the requested path is absent or no longer a readable file. */
public class WorkspaceFileUnavailableException(
    public val reason: WorkspaceFileConflictReason,
    message: String,
) : Exception(message)

public enum class WorkspaceEntryKind { Directory, File, Other }

public data class WorkspaceEntry(
    val name: String,
    val path: String,
    val kind: WorkspaceEntryKind,
    val sizeBytes: Long?,
    val isSymlink: Boolean,
    val readable: Boolean,
)

public data class WorkspaceDirectoryPage(
    public val directory: String,
    /** Null at the environment's filesystem root. */
    public val parentPath: String?,
    public val entries: List<WorkspaceEntry>,
    public val truncated: Boolean,
    public val totalCount: Int,
)

public enum class WorkspaceFileKind { Text, Markdown, Html, Image, TooLarge, UnsupportedBinary }

public data class WorkspaceFilePayload(
    public val canonicalPath: String,
    public val mimeType: String?,
    public val kind: WorkspaceFileKind,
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

public data class WorkspaceOpenLocalResult(val started: Boolean, val message: String?)

public data class HtmlPreviewBundle(val srcdoc: String, val warnings: List<String>)
