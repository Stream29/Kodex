package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIO
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

private val jvmShutdownRequested: AtomicBoolean = AtomicBoolean(false)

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

internal actual fun currentLauncherTarget(): String? {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val arch = System.getProperty("os.arch").orEmpty().lowercase()
    val x64 = arch == "amd64" || arch == "x86_64"
    val arm64 = arch == "aarch64" || arch == "arm64"
    return when {
        os == "linux" && x64 -> "linux-x64"
        os == "linux" && arm64 -> "linux-arm64"
        (os.startsWith("mac") || os == "darwin") && arm64 -> "macos-arm64"
        os.startsWith("windows") && x64 -> "windows-x64"
        else -> null
    }
}

internal actual fun installDaemonShutdownSignalHandler(): AutoCloseable {
    jvmShutdownRequested.set(false)
    val hook = Thread { jvmShutdownRequested.set(true) }
    runCatching { Runtime.getRuntime().addShutdownHook(hook) }
    return AutoCloseable {
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
    }
}

internal actual fun isDaemonShutdownSignalRequested(): Boolean = jvmShutdownRequested.get()

internal actual fun createPlatformClientAgentHttpClient(
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient = HttpClient(CIO) {
    block()
}

internal actual fun acpExecutableAccessError(path: String): String? = null
