package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.Serializable

/** Lists [directory] on exactly [environmentId]; relative paths use [workingDirectory] when supplied. */
@Serializable
public data class WorkspaceEntriesQuery(
    public val environmentId: String,
    public val directory: String,
    public val workingDirectory: String? = null,
    public val maxEntries: Int = 500,
)

/** Canonical directory and its parent, with directories first and names sorted case-insensitively. */
@Serializable
public data class WorkspaceEntriesResult(
    public val directory: String,
    public val parentPath: String?,
    public val entries: List<WorkspaceEntry>,
    public val truncated: Boolean,
    public val totalCount: Int,
)

@Serializable
public data class WorkspaceEntry(
    public val name: String,
    public val path: String,
    public val kind: WorkspaceEntryKind,
    public val sizeBytes: Long? = null,
    public val isSymlink: Boolean = false,
    public val readable: Boolean = true,
)

@Serializable
public enum class WorkspaceEntryKind { Directory, File, Other }

/** Targets [path] on exactly [environmentId]; relative paths use [workingDirectory] when supplied. */
@Serializable
public data class WorkspaceFileQuery(
    public val environmentId: String,
    public val path: String,
    public val workingDirectory: String? = null,
    /** Requested preview byte cap; ignored when opening the original file locally. */
    public val maxBytes: Long = 2L * 1024 * 1024,
)

@Serializable
public data class WorkspaceFileReadResult(
    public val canonicalPath: String,
    public val mimeType: String,
    public val kind: WorkspaceFileKind,
    public val sizeBytes: Long,
    public val textContent: String? = null,
    public val dataBase64: String? = null,
    public val imageWidth: Int? = null,
    public val imageHeight: Int? = null,
    public val reason: String? = null,
    /** SHA-256 of the original full-file bytes in lowercase hex, when available. */
    public val contentSha256: String? = null,
)

@Serializable
public enum class WorkspaceFileKind { Text, Markdown, Html, Image, TooLarge, UnsupportedBinary }

/** [started] confirms launcher admission, not that the destination application loaded the file. */
@Serializable
public data class WorkspaceFileOpenLocalResult(
    public val started: Boolean,
    public val message: String? = null,
)
