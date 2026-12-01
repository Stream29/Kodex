package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.java.Java
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

public actual fun createPlatformHttpClient(
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient {
    val vtExecutor = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("kodex-http-vt-", 0).factory(),
    )
    return try {
        HttpClient(Java) {
            engine {
                dispatcher = vtExecutor.asCoroutineDispatcher()
                config {
                    executor(vtExecutor)
                }
            }
            block()
        }.also { client ->
            client.engine.coroutineContext[Job]?.invokeOnCompletion {
                vtExecutor.shutdown()
            }
        }
    } catch (failure: Throwable) {
        vtExecutor.shutdown()
        throw failure
    }
}
