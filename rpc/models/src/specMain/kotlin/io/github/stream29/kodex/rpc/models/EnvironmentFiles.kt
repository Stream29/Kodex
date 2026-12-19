package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The URL selects the environment. Directory filtering precedes sorting and truncation. */
@Serializable
public data class EnvironmentEntriesQuery(
    public val directory: String,
    public val workingDirectory: String? = null,
    public val maxEntries: Int = 500,
    public val directoriesOnly: Boolean = false,
)

/** A directory picker can receive the same structured failure as a validation request. */
@Serializable
public sealed interface EnvironmentEntriesResult

/** Canonical directory and its parent, with directories first and names sorted case-insensitively. */
@Serializable
@SerialName("entries")
public data class EnvironmentDirectoryPage(
    public val directory: String,
    public val parentPath: String?,
    public val entries: List<EnvironmentEntry>,
    public val truncated: Boolean,
    public val totalCount: Int,
) : EnvironmentEntriesResult

@Serializable
public data class EnvironmentEntry(
    public val name: String,
    public val path: String,
    public val kind: EnvironmentEntryKind,
    public val sizeBytes: Long? = null,
    public val isSymlink: Boolean = false,
    public val readable: Boolean = true,
)

@Serializable
public enum class EnvironmentEntryKind { Directory, File, Other }

/** Relative paths use [workingDirectory] on the environment identified by the URL. */
@Serializable
public data class EnvironmentFileQuery(
    public val path: String,
    public val workingDirectory: String? = null,
)

/** [started] confirms launcher admission, not that the destination application loaded the file. */
@Serializable
public data class EnvironmentFileOpenLocalResult(
    public val started: Boolean,
    public val message: String? = null,
)
