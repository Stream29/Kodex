package io.github.stream29.kodex.utils.osenvironment

import platform.Foundation.NSBundle

public actual fun currentNativeExecutablePath(): String? =
    NSBundle.mainBundle.executablePath?.let(::canonicalExecutablePath)
