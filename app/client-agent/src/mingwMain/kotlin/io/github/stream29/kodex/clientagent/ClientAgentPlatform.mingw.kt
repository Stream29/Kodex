package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable

public actual fun currentOsPlatform(): OsPlatform = OsPlatform.Windows

public actual fun defaultHostname(): String =
    environmentVariable("COMPUTERNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: environmentVariable("HOSTNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: "localhost"

internal actual fun currentExecutableDirectory(): String? = null
