package io.github.stream29.kodex.cli.app

internal actual val defaultLocalAppEngine: LocalAppEngine = LocalAppEngine.System
internal actual val chromeAppSupported: Boolean = false
internal actual suspend fun withChromeApp(
    stopRequested: () -> Boolean, block: suspend (suspend (String) -> Int) -> Int,
): Int =
    error("The Chrome application engine is supported only on Linux.")
