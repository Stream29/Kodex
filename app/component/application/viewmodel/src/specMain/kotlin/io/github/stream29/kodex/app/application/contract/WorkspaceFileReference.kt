package io.github.stream29.kodex.app.application.contract

/**
 * Resolves a conversation link (relative path, absolute path, or hostless `file:///` URI) against
 * its originating absolute workspace root. Explicitly opened conversation links may point outside
 * that root. External URLs, remote-host and invalid `file:` URIs are rejected. HTML asset
 * resolution is separate and remains confined to the preview root.
 */
public expect fun resolveWorkspaceFileReference(rootDirectory: String, reference: String): String?
