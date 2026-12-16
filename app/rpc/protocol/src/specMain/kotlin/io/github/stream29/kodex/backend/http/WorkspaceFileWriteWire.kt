package io.github.stream29.kodex.backend.http

import kotlinx.serialization.Serializable

/** Maximum size of an editable workspace document, measured in original UTF-8 bytes. */
public const val WorkspaceTextMaxBytes: Long = 512L * 1024

@Serializable
public data class WorkspaceFileWrittenWire(
    public val canonicalPath: String,
    public val bytesWritten: Long,
    public val contentSha256: String,
)

@Serializable
public data class WorkspaceFileConflictWire(
    public val reason: WorkspaceFileConflictReasonWire,
    public val actualStat: WorkspaceFileStatWire? = null,
)

@Serializable
public enum class WorkspaceFileConflictReasonWire { NotFound, RevisionMismatch }

@Serializable
public data class WorkspaceFileStatWire(
    public val exists: Boolean,
    public val kind: WorkspaceFileKindWire?,
    public val sizeBytes: Long?,
    public val sha256: String?,
)

@Serializable
public enum class WorkspaceFileKindWire { File, Directory, Other }
