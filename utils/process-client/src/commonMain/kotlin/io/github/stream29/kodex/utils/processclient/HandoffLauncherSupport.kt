@file:OptIn(NativeProcessAdapterApi::class)

package io.github.stream29.kodex.utils.processclient

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal expect fun writeHandoffStderrDiagnostic(line: String)

internal class HandoffCleanupTracker {
    val cleanup = ProcessCleanup()
    var firstStage: String? = null
        private set
    var firstCode: Int? = null
        private set
    var unconfirmed: Boolean = false

    inline fun attempt(stage: String, osCode: Int? = null, action: () -> Unit): Boolean = try {
        action()
        true
    } catch (failure: Throwable) {
        record(stage, failure, osCode)
        false
    }

    fun record(stage: String, failure: Throwable, osCode: Int? = null) {
        if (firstStage == null) firstStage = stage
        if (firstCode == null && osCode != null) firstCode = osCode
        cleanup.record(failure)
    }

    fun markUnconfirmed(stage: String, osCode: Int? = null) {
        unconfirmed = true
        if (firstStage == null) firstStage = stage
        if (firstCode == null && osCode != null) firstCode = osCode
    }

    fun finalizeFailure(primary: Throwable, unconfirmedMessage: String): Throwable =
        finalizeRollbackFailure(
            primary = primary,
            cleanupFailure = cleanup.failure,
            unconfirmed = unconfirmed || cleanup.failure != null,
            unconfirmedMessage = unconfirmedMessage,
        )

    suspend fun finalizeSuccess(observedExit: Int, unconfirmedMessage: String): Int {
        try {
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            if (cleanup.failure != null || unconfirmed) {
                throw finalizeFailure(cancelled, unconfirmedMessage)
            }
            throw cancelled
        }
        emitDiagnosticIfNeeded()
        return observedExit
    }

    private fun emitDiagnosticIfNeeded() {
        val failure = cleanup.failure
        if (failure == null && !unconfirmed) return
        val stage = firstStage ?: "cleanup"
        val type = failure?.let { it::class.simpleName ?: "Throwable" } ?: "unconfirmed"
        val codeSuffix = firstCode?.let { ", code=$it" }.orEmpty()
        writeHandoffStderrDiagnostic("Warning: handoff launcher cleanup failed ($stage: $type$codeSuffix).\n")
    }
}
