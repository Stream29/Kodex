package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

/**
 * Creates an [HttpClient] using the `OkHttp` engine on the JVM and the configured
 * native engine on Native targets.
 */
public expect fun createPlatformHttpClient(
    block: HttpClientConfig<*>.() -> Unit = {},
): HttpClient
