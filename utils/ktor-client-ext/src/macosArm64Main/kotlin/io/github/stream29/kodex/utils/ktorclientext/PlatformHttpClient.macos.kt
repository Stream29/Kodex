package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.darwin.Darwin

private const val DarwinMaxConnectionsPerHost: Long = 64L

public actual fun createPlatformHttpClient(
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient = HttpClient(Darwin) {
    engine {
        configureSession {
            setHTTPMaximumConnectionsPerHost(DarwinMaxConnectionsPerHost)
        }
    }
    block()
}
