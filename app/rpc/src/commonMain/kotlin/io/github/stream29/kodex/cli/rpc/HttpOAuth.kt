package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.oshai.kotlinlogging.KotlinLogging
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
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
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
        val code = failure.findBusinessCall()?.reportedError?.code
        val message = when (code) {
            BusinessErrorCode.OAUTH_BUSY -> "Another sign-in for this target is already in progress."
            BusinessErrorCode.INVALID_OAUTH_TARGET -> "OAuth is not configured for this target."
            else -> "Unable to prepare sign-in."
        }
        throw IllegalStateException("$message ${failure.oauthDiagnostic()}")
    }

    val terminalObserved = AtomicBoolean(false)
    val releaseSent = AtomicBoolean(false)
    val cancelSent = AtomicBoolean(false)
    val waitJobRef = AtomicReference<Job?>(null)
    val settledTerminal = AtomicReference<OAuthAttemptState.Terminal?>(null)
    val challengeSecrets = when (val challenge = started.challenge) {
        is OAuthChallenge.BrowserRedirect -> listOf(challenge.url)
        is OAuthChallenge.DeviceCode -> listOf(challenge.verificationUrl, challenge.userCode)
    }

    fun launchReleasePending() {
        if (terminalObserved.load() || cancelSent.load()) return
        if (!releaseSent.compareAndSet(false, true)) return
        CoroutineScope(scope.coroutineContext + NonCancellable).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val released = withTimeoutOrNull(5.seconds) { port.releasePending(started.ref); true }
                if (released == null) OAuthLogger.warn { "Sign-in pending release was not confirmed within 5 seconds." }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                OAuthLogger.warn { "Could not confirm sign-in pending release: ${failure.oauthDiagnostic(challengeSecrets)}" }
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

            val terminal = try {
                coroutineScope {
                    val job = coroutineContext.job
                    waitJobRef.store(job)
                    if (cancelSent.load()) {
                        job.cancel(CancellationException("Sign-in was cancelled."))
                    }
                    try {
                        val observed = port.observe(started.ref).filterIsInstance<OAuthAttemptState.Terminal>().firstOrNull()
                            ?: port.get(started.ref) as? OAuthAttemptState.Terminal
                        observed?.let {
                            terminalObserved.store(true)
                            settledTerminal.store(it)
                        }
                        observed
                    } finally {
                        waitJobRef.compareAndSet(job, null)
                    }
                }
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
                throw IllegalStateException(
                    "Could not observe the sign-in result: ${failure.oauthDiagnostic(challengeSecrets)}",
                )
            }
            if (terminal == null) {
                launchReleasePending()
                throw IllegalStateException("Sign-in observation ended without a terminal result. Check the current authentication state before trying again.")
            }
            resolveTerminalOutcome(terminal)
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
                    val cancelled = withTimeoutOrNull(5.seconds) { port.cancel(started.ref); true }
                    if (cancelled == null) OAuthLogger.warn { "Sign-in cancellation was not confirmed within 5 seconds." }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    OAuthLogger.warn { "Could not confirm sign-in cancellation: ${failure.oauthDiagnostic(challengeSecrets)}" }
                } finally {
                    waitJobRef.load()?.cancel(CancellationException("Sign-in was cancelled."))
                }
            }
        }
    }
}

private val OAuthLogger = KotlinLogging.logger {}

private val OAuthUrl = Regex("""(?i)\bhttps?://[^\s"'<>]+""")
private val OAuthCredential = Regex(
    """(?i)(\b(?:access[_-]?token|refresh[_-]?token|id[_-]?token|client[_-]?secret|code[_-]?verifier|authorization[_-]?code|user[_-]?code|device[_-]?code|password|code)["']?\s*[:=]\s*)(?:"[^"]*"|'[^']*'|[^\s,;&}]+)|\b(?:Bearer|Basic)\s+[^\s,"'}]+""",
)

private fun Throwable.oauthDiagnostic(knownSecrets: List<String> = emptyList()): String {
    var diagnostic = frontendDiagnostic()
    for (secret in knownSecrets.filter(String::isNotBlank).sortedByDescending(String::length)) {
        diagnostic = diagnostic.replace(secret, "[credential]")
    }
    diagnostic = OAuthUrl.replace(diagnostic, "[authorization URL]")
    return OAuthCredential.replace(diagnostic) { match -> "${match.groupValues[1]}[credential]" }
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
