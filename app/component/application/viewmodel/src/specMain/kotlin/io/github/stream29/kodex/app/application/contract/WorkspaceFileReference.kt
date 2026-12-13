package io.github.stream29.kodex.app.application.contract

/**
 * Resolves a conversation link (relative path, absolute path, or hostless `file:///` URI) against
 * its originating absolute workspace root. Returns null for external URLs, remote-host or invalid
 * `file:` URIs, and paths lexically outside that root. This is link classification, not a
 * filesystem access boundary; the device must still check the canonical path when reading.
 */
public expect fun resolveWorkspaceFileReference(rootDirectory: String, reference: String): String?
