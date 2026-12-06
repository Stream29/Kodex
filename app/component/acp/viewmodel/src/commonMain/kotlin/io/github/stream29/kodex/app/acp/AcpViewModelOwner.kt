package io.github.stream29.kodex.app.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive

internal abstract class AcpViewModelOwner(parent: CoroutineScope) : AutoCloseable {
    private val job = SupervisorJob(parent.coroutineContext[Job])
    protected val scope: CoroutineScope = CoroutineScope(parent.coroutineContext + job)
    protected val active: Boolean get() = scope.isActive

    final override fun close() = job.cancel()
}

internal suspend fun reportAcpFailure(onFailure: (String) -> Unit, action: suspend () -> Unit) {
    try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        onFailure(failure.message ?: "ACP request failed")
    }
}
