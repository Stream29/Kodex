package io.github.stream29.kodex.app.application.contract

/**
 * Read-only workspace queries and an explicit request to open an original on its own device.
 * All operations use the specified environment and root. The receiving environment must resolve
 * and validate each target, including symlinks; offline or rejected requests must not fall back
 * to a different environment.
 */
public interface WorkspaceFilesPort {
    public suspend fun listEntries(
        environmentId: String,
        rootDirectory: String,
        directory: String,
        maxEntries: Int = 500,
    ): WorkspaceDirectoryPage

    /** Null selects the receiver's normal preview budget. An explicit budget cannot raise its limits. */
    public suspend fun readFile(
        environmentId: String,
        rootDirectory: String,
        path: String,
        maxBytes: Long? = null,
    ): WorkspaceFilePayload

    /** Dispatches once on user request; a started result does not mean the file was displayed. */
    public suspend fun openLocally(
        environmentId: String,
        rootDirectory: String,
        path: String,
    ): WorkspaceOpenLocalResult
}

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
    val rootDirectory: String,
    val directory: String,
    val entries: List<WorkspaceEntry>,
    val truncated: Boolean,
    /** Null when the receiver stopped scanning at its bound. */
    val totalCount: Int?,
)

public enum class WorkspaceFileKind { Text, Markdown, Html, Image, TooLarge, UnsupportedBinary }

public data class WorkspaceFilePayload(
    val canonicalPath: String,
    val mimeType: String?,
    val kind: WorkspaceFileKind,
    val sizeBytes: Long,
    val textContent: String? = null,
    val dataBase64: String? = null,
    val imageWidth: Int? = null,
    val imageHeight: Int? = null,
    val reason: String? = null,
)

public data class WorkspaceOpenLocalResult(val started: Boolean, val message: String?)

public data class HtmlPreviewBundle(val srcdoc: String, val warnings: List<String>)
