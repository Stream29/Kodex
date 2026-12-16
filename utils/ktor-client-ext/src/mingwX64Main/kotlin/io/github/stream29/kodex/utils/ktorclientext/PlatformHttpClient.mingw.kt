package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp.KodexWinHttp

public actual fun createPlatformHttpClient(
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient = HttpClient(KodexWinHttp, block)
