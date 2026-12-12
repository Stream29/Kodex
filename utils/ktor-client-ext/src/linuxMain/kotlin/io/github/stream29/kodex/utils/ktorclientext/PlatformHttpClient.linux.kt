package io.github.stream29.kodex.utils.ktorclientext

import io.github.stream29.kodex.utils.ktorclientext.kodexcurl.KodexCurl
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

public actual fun createPlatformHttpClient(
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient = HttpClient(KodexCurl, block)
