package io.github.stream29.kodex.app.application.contract

/**
 * Resolves a conversation link against its originating absolute workspace root.
 * Returns null for external URLs and paths outside that root. The device must still
 * check the canonical path (including symlinks) when reading the file.
 */
public expect fun resolveWorkspaceFileReference(rootDirectory: String, reference: String): String?
