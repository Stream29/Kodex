package io.github.stream29.kodex.tool.unifiedexec

internal actual val execCommandHostPlatform: ExecCommandHostPlatform
    get() {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            "win" in osName -> ExecCommandHostPlatform.Windows
            "mac" in osName || "darwin" in osName -> ExecCommandHostPlatform.Macos
            else -> ExecCommandHostPlatform.Linux
        }
    }
