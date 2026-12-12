package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable

@Serializable
public data class WorkspaceEntryMetadata(
    public val name: String,
    public val path: String,
    public val kind: WorkspaceEntryKind,
    public val sizeBytes: Long? = null,
    public val isSymlink: Boolean = false,
    public val readable: Boolean = true,
)

@Serializable
public enum class WorkspaceEntryKind {
    Directory,
    File,
    Other,
}

@Serializable
public enum class WorkspaceFilePreviewKind {
    Text,
    Markdown,
    Html,
    Image,
    TooLarge,
    UnsupportedBinary,
}
