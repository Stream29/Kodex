package io.github.stream29.kodex.app.application.contract

/**
 * Resolves a conversation link (relative path, absolute path, or hostless `file:///` URI) against
 * its originating absolute workspace root. Returns null for external URLs, remote-host or invalid
 * `file:` URIs, and paths outside that root. The device must still check the canonical path
 * (including symlinks) when reading the file.
 */
public expect fun resolveWorkspaceFileReference(rootDirectory: String, reference: String): String?
