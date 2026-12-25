package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.env.protocol.OsPlatform

/**
 * Resolves a Markdown link or inline-image reference (relative path, absolute path, Home-anchored
 * `~/...`, hostless `file:///` URI, or `<env_name>:<path>` across non-`Revoked` environments)
 * into an [EnvironmentFileLocation].
 *
 * External URLs, remote-host and invalid `file:` URIs, ambiguous or unknown environment names,
 * relative cross-environment paths, and bare `~`/`~/`/`~user/...`/`file:///~/...` forms are
 * rejected. HTML preview asset resolution is separate and remains confined to its bundle root.
 * A trailing literal `:line` is omitted before percent-decoding; use `%3A` for a literal colon
 * before trailing filename digits.
 */
public expect fun <T> resolveEnvironmentFileReference(
    environments: Iterable<T>,
    defaultEnvironmentId: String,
    baseDirectory: String,
    reference: String,
    environmentId: (T) -> String,
    displayName: (T) -> String,
    osPlatform: (T) -> OsPlatform,
): EnvironmentFileLocation?
