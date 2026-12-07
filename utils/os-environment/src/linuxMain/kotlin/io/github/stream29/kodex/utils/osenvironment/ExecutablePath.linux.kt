package io.github.stream29.kodex.utils.osenvironment

public actual fun currentNativeExecutablePath(): String? = canonicalExecutablePath("/proc/self/exe")
