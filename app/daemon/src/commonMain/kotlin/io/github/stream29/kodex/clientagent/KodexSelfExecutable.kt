package io.github.stream29.kodex.clientagent

/**
 * Returns the host platform's strict self-executable stream opener for private temporary
 * install-only self-copy (`#11315:513`), or `null` when the host does not support verified
 * running-image self-copy (such as JVM).
 *
 * Implementations must only supply bytes from a verified running executable image and must
 * fail closed when running-image identity cannot be established.
 */
internal expect fun kodexInstallSelfOpener(): KodexSelfExecutableOpener?
