package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

/**
 * Creates a platform-optimal [HttpClient] (JDK 25 HTTP/2 `Java` engine backed by a
 * virtual-thread executor on JVM; configured default native engine on Native targets).
 */
public expect fun createPlatformHttpClient(
    block: HttpClientConfig<*>.() -> Unit = {},
): HttpClient
