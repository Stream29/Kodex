package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.seconds

internal suspend fun startHttpOAuth(
    business: GlobalBusiness,
    target: OAuthTarget,
    scope: CoroutineScope,
): KodexAuthLoginAttempt = startHttpOAuth(
    port = object : OAuthAttemptPort {
        override suspend fun start(target: OAuthTarget) = business.startOAuthAttempt(target)
        override suspend fun get(ref: AttemptRef) = business.getOAuthAttempt(ref)
        override fun observe(ref: AttemptRef) = business.observeOAuthAttempt(ref)
        override suspend fun releasePending(ref: AttemptRef) = business.releasePendingOAuthAttempt(ref)
        override suspend fun cancel(ref: AttemptRef) = business.cancelOAuthAttempt(ref)
    },
    target = target,
    scope = scope,
)

internal suspend fun startHttpOAuth(
    oauth: OAuthAttemptBusiness,
    target: OAuthTarget,
    scope: CoroutineScope,
): KodexAuthLoginAttempt = startHttpOAuth(
    port = object : OAuthAttemptPort {
        override suspend fun start(target: OAuthTarget) = oauth.startOAuthAttempt(target)
        override suspend fun get(ref: AttemptRef) = oauth.getOAuthAttempt(ref)
        override fun observe(ref: AttemptRef) = oauth.observeOAuthAttempt(ref)
        override suspend fun releasePending(ref: AttemptRef) = oauth.releasePendingOAuthAttempt(ref)
        override suspend fun cancel(ref: AttemptRef) = oauth.cancelOAuthAttempt(ref)
    },
    target = target,
    scope = scope,
)

private interface OAuthAttemptPort {
    suspend fun start(target: OAuthTarget): OAuthAttemptStarted
    suspend fun get(ref: AttemptRef): OAuthAttemptState
    fun observe(ref: AttemptRef): Flow<OAuthAttemptState>
    suspend fun releasePending(ref: AttemptRef)
    suspend fun cancel(ref: AttemptRef)
}

@OptIn(ExperimentalAtomicApi::class)
private suspend fun startHttpOAuth(
    port: OAuthAttemptPort,
    target: OAuthTarget,
    scope: CoroutineScope,
): KodexAuthLoginAttempt {
    currentCoroutineContext().ensureActive()
    scope.coroutineContext.ensureActive()

    val started = try {
        port.start(target)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw IllegalStateException(sanitizeStartFailureMessage(failure))
    }

    val terminalObserved = AtomicBoolean(false)
    val releaseSent = AtomicBoolean(false)
    val cancelSent = AtomicBoolean(false)
    val waitJobRef = AtomicReference<Job?>(null)
    val settledTerminal = AtomicReference<OAuthAttemptState.Terminal?>(null)

    fun launchReleasePending() {
        if (terminalObserved.load() || cancelSent.load()) return
        if (!releaseSent.compareAndSet(false, true)) return
        CoroutineScope(scope.coroutineContext + NonCancellable).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withTimeoutOrNull(5.seconds) { port.releasePending(started.ref) }
            } catch (_: Exception) {
                // Best-effort pending release; never retry or log authorization data.
            }
        }
    }

    return object : KodexAuthLoginAttempt {
        override val challenge: OAuthChallenge = started.challenge

        override suspend fun awaitCompletion() {
            settledTerminal.load()?.let { terminal ->
                resolveTerminalOutcome(terminal)
                return
            }
            if (cancelSent.load()) throw CancellationException("Sign-in was cancelled.")
            currentCoroutineContext().ensureActive()

            try {
                val terminal = coroutineScope {
                    val job = coroutineContext.job
                    waitJobRef.store(job)
                    if (cancelSent.load()) {
                        job.cancel(CancellationException("Sign-in was cancelled."))
                    }
                    var latestTerminal: OAuthAttemptState.Terminal? = null
                    try {
                        port.observe(started.ref).collect { state ->
                            if (state is OAuthAttemptState.Terminal) {
                                terminalObserved.store(true)
                                latestTerminal = state
                            }
                        }
                        if (latestTerminal == null) {
                            val current = port.get(started.ref)
                            if (current is OAuthAttemptState.Terminal) {
                                terminalObserved.store(true)
                                latestTerminal = current
                            }
                        }
                        latestTerminal
                    } finally {
                        waitJobRef.compareAndSet(job, null)
                    }
                }
                if (terminal == null) {
                    throw IllegalStateException("Sign-in failed. Check the current authentication state before trying again.")
                }
                settledTerminal.store(terminal)
                resolveTerminalOutcome(terminal)
            } catch (cancelled: CancellationException) {
                launchReleasePending()
                throw cancelled
            } catch (failure: Exception) {
                val code = ((failure as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error?.code
                if (code != BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE &&
                    code != BusinessErrorCode.UNAUTHENTICATED &&
                    code != BusinessErrorCode.FORBIDDEN
                ) {
                    launchReleasePending()
                }
                throw IllegalStateException("Sign-in failed. Check the current authentication state before trying again.")
            }
        }

        override fun release() {
            if (terminalObserved.load() || cancelSent.load()) {
                waitJobRef.load()?.cancel(CancellationException("Sign-in observation released."))
                return
            }
            launchReleasePending()
            waitJobRef.load()?.cancel(CancellationException("Sign-in observation released."))
        }

        override fun cancel() {
            if (terminalObserved.load()) return
            if (!cancelSent.compareAndSet(false, true)) return
            CoroutineScope(scope.coroutineContext + NonCancellable).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    withTimeoutOrNull(5.seconds) { port.cancel(started.ref) }
                } catch (_: Exception) {
                    // Do not retry an unknown outcome or log authorization data.
                } finally {
                    waitJobRef.load()?.cancel(CancellationException("Sign-in was cancelled."))
                }
            }
        }
    }
}

private fun sanitizeStartFailureMessage(failure: Exception): String {
    val reported = ((failure as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error?.code
    return when (reported) {
        BusinessErrorCode.OAUTH_BUSY -> "Another sign-in for this target is already in progress."
        BusinessErrorCode.INVALID_OAUTH_TARGET -> "OAuth is not configured for this target."
        else -> "Unable to prepare sign-in."
    }
}

private fun resolveTerminalOutcome(terminal: OAuthAttemptState.Terminal) {
    when (terminal) {
        OAuthAttemptState.Committed -> Unit
        OAuthAttemptState.Cancelled -> throw CancellationException("Sign-in was cancelled.")
        OAuthAttemptState.Expired -> throw IllegalStateException("Sign-in expired. Please try again.")
        OAuthAttemptState.OutcomeUnknown ->
            throw IllegalStateException("Sign-in outcome is unknown. Check the current authentication state before trying again.")
        is OAuthAttemptState.Failed -> when (terminal.reason) {
            OAuthAttemptFailureReason.PreparationFailed ->
                throw IllegalStateException("Unable to prepare sign-in.")
            OAuthAttemptFailureReason.ProviderDenied ->
                throw IllegalStateException("Sign-in was denied by the authorization provider.")
            OAuthAttemptFailureReason.ExchangeFailed ->
                throw IllegalStateException("Sign-in failed during authorization exchange.")
            OAuthAttemptFailureReason.PersistenceFailed ->
                throw IllegalStateException("Sign-in failed while saving credentials.")
        }
    }
}
