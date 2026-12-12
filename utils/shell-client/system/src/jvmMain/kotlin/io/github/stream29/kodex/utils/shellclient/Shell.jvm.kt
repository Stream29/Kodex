package io.github.stream29.kodex.utils.shellclient

internal actual val shellHostPlatform: ShellHostPlatform
    get() {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            "win" in osName -> ShellHostPlatform.Windows
            "mac" in osName || "darwin" in osName -> ShellHostPlatform.Macos
            else -> ShellHostPlatform.Linux
        }
    }
