@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.Foundation.NSBundle
import platform.posix.gethostname

public actual fun currentOsPlatform(): OsPlatform = OsPlatform.Macos

public actual fun defaultHostname(): String {
    val posixHost = memScoped {
        val buffer = allocArray<ByteVar>(256)
        if (gethostname(buffer, 255.convert()) == 0) {
            buffer.toKString().trim().takeIf(String::isNotEmpty)
        } else {
            null
        }
    }
    return posixHost
        ?: environmentVariable("HOSTNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: "localhost"
}

internal actual fun currentExecutableDirectory(): String? {
    val exePath = NSBundle.mainBundle.executablePath?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val lastSlash = exePath.lastIndexOf('/')
    return if (lastSlash > 0) exePath.substring(0, lastSlash) else null
}
