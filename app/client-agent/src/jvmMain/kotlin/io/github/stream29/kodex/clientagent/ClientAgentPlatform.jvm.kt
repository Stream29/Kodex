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
