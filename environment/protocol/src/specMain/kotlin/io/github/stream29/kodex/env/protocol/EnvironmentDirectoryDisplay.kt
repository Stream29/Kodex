package io.github.stream29.kodex.env.protocol

/** Display label when the workspace's environment name is not available. */
public const val UnknownEnvironmentLabel: String = "Unknown"

/** Render a workspace without parsing its path or exposing an internal environment identifier. */
public fun formatEnvironmentDirectory(environmentName: String?, path: String): String {
    if (path.isBlank()) return environmentName.orEmpty()
    return environmentName?.takeIf(String::isNotBlank)?.let { "$it:$path" } ?: path
}
