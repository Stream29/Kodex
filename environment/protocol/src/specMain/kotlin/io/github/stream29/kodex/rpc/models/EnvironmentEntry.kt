package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.Serializable

/** Metadata for a child of the listed directory; [path] addresses the child by its listed name. */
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
