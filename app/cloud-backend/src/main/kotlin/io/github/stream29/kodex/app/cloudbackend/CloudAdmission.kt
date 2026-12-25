package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.userContextElement
import kotlin.coroutines.EmptyCoroutineContext
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

/** Writes survive client disconnect; only cancellable reads follow the request lifetime. */
internal class CloudAdmission(private val scope: CoroutineScope, private val checkAdmission: () -> Unit) {
    private val operations: CoroutineScope = scope.supervisorChildScope()

    fun ensureAdmission() {
        if (!scope.isActive) throw BackendStopping()
        checkAdmission()
    }

    inline fun <T> read(block: () -> T): T {
        ensureAdmission()
        return block()
    }

    suspend fun <T> run(cancelWithCaller: Boolean = false, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        ensureOperationAdmission()
        val agentCaller = currentCoroutineContext()[AuthenticatedAgentCaller] ?: EmptyCoroutineContext
        val operation = operations.async(userContextElement(currentUser()) + agentCaller) {
            ensureOperationAdmission()
            block()
        }
        try {
            return operation.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            // The owner can stop after the first check but before scheduling, or during work.
            if (!scope.isActive) throw BackendStopping()
            throw cancelled
        } finally {
            if (cancelWithCaller) operation.cancel()
        }
    }

    private fun ensureOperationAdmission() {
        try {
            ensureAdmission()
        } catch (failure: BackendStopping) {
            // The operation body has not begun. A later rejection inside it cannot make this claim.
            throw failure.beforeOperation()
        }
    }

}
