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

internal fun Shell.jvmInvocation(
    command: String,
    login: Boolean,
): ShellInvocation =
    ShellInvocation(
        executable = if (shellHostPlatform == ShellHostPlatform.Windows) {
            path.toString().replace('/', '\\')
        } else {
            path.toString()
        },
        argumentsBeforeCommand = type.argumentsBeforeCommand(login),
        command = command,
    )
