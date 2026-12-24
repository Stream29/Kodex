@file:OptIn(
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.processclient.NativeManagedProcessHandle
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownDecision
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

internal sealed interface ManagedObserveOutcome {
    data class Drained(val code: Int) : ManagedObserveOutcome
    data class Abnormal(val decision: NativeProcessTeardownDecision) : ManagedObserveOutcome
}

// Cancelling the temporary drain waiter never cancels the actual output readers.
internal suspend fun NativeManagedProcessHandle.raceDrainOrAbnormal(
    drain: suspend () -> Int,
): ManagedObserveOutcome = coroutineScope {
    val naturalDrain = async {
        ManagedObserveOutcome.Drained(drain())
    }
    try {
        select<ManagedObserveOutcome> {
            naturalDrain.onAwait { it }
            abnormalDecision.onAwait { ManagedObserveOutcome.Abnormal(it) }
        }
    } finally {
        naturalDrain.cancel()
    }
}

internal sealed interface ManagedNaturalReleaseAdmission {
    data class Reject(val failure: Throwable) : ManagedNaturalReleaseAdmission
    data object Terminate : ManagedNaturalReleaseAdmission
    data object Release : ManagedNaturalReleaseAdmission
}

// The endpoint supplies its own drain check (if any) and delivery confirmation order.
internal suspend fun NativeManagedProcessHandle.admitNaturalRelease(
    closeRequested: Deferred<Unit>,
    readerFailure: Throwable?,
    awaitHandoff: suspend () -> Unit,
    awaitScriptHandoff: suspend () -> Unit = {},
    validateDrain: () -> Throwable? = { null },
): ManagedNaturalReleaseAdmission {
    if (readerFailure != null) return ManagedNaturalReleaseAdmission.Reject(readerFailure)
    if (closeRequested.isCompleted) return ManagedNaturalReleaseAdmission.Terminate
    validateDrain()?.let { return ManagedNaturalReleaseAdmission.Reject(it) }
    awaitHandoff()
    awaitScriptHandoff()
    if (closeRequested.isCompleted) return ManagedNaturalReleaseAdmission.Terminate
    val rejection = checkDeliverable() ?: return ManagedNaturalReleaseAdmission.Release
    return rejection.reason?.let { ManagedNaturalReleaseAdmission.Reject(it) }
        ?: ManagedNaturalReleaseAdmission.Terminate
}

// The reactor evaluates this predicate live; never cache it or use the temporary drain Job.
internal fun managedNaturalReleaseCondition(
    sessionJob: Job,
    observerJob: Job,
    closeRequested: Deferred<Unit>,
): () -> Boolean = {
    sessionJob.isActive && observerJob.isActive && !closeRequested.isCompleted
}
