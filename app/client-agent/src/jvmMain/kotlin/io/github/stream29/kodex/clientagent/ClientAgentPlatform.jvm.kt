package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import java.net.InetAddress

public actual fun currentOsPlatform(): OsPlatform {
    val name = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        "mac" in name || "darwin" in name -> OsPlatform.Macos
        "win" in name -> OsPlatform.Windows
        else -> OsPlatform.Linux
    }
}

public actual fun defaultHostname(): String {
    val detected = runCatching { InetAddress.getLocalHost().hostName }
        .getOrNull()
        ?.trim()
        ?.takeIf(String::isNotEmpty)
    return detected
        ?: environmentVariable("HOSTNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: environmentVariable("COMPUTERNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: "localhost"
}

internal actual fun currentExecutableDirectory(): String? = null
