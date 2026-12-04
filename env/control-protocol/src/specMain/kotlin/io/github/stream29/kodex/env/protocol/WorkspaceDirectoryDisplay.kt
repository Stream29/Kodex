package io.github.stream29.kodex.env.protocol

/** Render a workspace without parsing its path or exposing an internal environment identifier. */
public fun formatWorkspaceDirectory(environmentName: String?, path: String): String {
    if (path.isBlank()) return environmentName.orEmpty()
    return environmentName?.takeIf(String::isNotBlank)?.let { "$it:$path" } ?: path
}
