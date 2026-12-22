package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

private val OwnedHttpClientCloseTimeout = 2.seconds

public actual suspend fun <R> HttpClient.useOwned(block: suspend (HttpClient) -> R): R {
    var primaryFailure: Throwable? = null
    try {
        return block(this)
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        val client = this
        val clientJob = client.coroutineContext[Job]
        val engineJob = client.engine.coroutineContext[Job]
        withContext(NonCancellable) {
            var closeFailure: Throwable? = null
            try {
                client.close()
            } catch (failure: Throwable) {
                closeFailure = failure
                client.cancel()
                engineJob?.cancel()
            }
            val drained = withTimeoutOrNull(OwnedHttpClientCloseTimeout) {
                clientJob?.join()
                engineJob?.join()
                Unit
            }
            if (drained == null) {
                client.cancel()
                engineJob?.cancel()
            }
            if (closeFailure != null) {
                val originalFailure = primaryFailure
                if (originalFailure == null) throw closeFailure
                if (originalFailure !== closeFailure) originalFailure.addSuppressed(closeFailure)
            }
        }
    }
}
