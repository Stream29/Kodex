package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

// Reuse TLS initialization, but share the pool and dispatcher only across one engine's timeout variants.
private val okHttpPrototype: OkHttpClient by lazy { OkHttpClient.Builder().build() }

public actual fun createPlatformHttpClient(
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient = HttpClient(OkHttp) {
    engine {
        preconfigured = okHttpPrototype.newBuilder()
            .connectionPool(ConnectionPool())
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = Int.MAX_VALUE
                    maxRequestsPerHost = Int.MAX_VALUE
                },
            )
            .build()
    }
    block()
}
