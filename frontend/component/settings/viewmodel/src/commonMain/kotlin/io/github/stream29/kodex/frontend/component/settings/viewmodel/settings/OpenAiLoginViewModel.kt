package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.app.settings.contract.OpenAiLoginEffect
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginDependencies
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginState
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** Coordinates one short-lived OpenAI browser sign-in attempt. */
internal class OpenAiLoginViewModelImpl(
    private val dependencies: OpenAiLoginDependencies,
    private val scope: CoroutineScope,
) : OpenAiLoginViewModel {
    private val mutableState = MutableStateFlow<OpenAiLoginState>(OpenAiLoginState.Ready)
    private val effectChannel = Channel<OpenAiLoginEffect>(Channel.BUFFERED)
    private var nextAttemptId: Long = 1L
    private var pendingAttemptId: Long? = null
    private var pendingRequest: LoginRequest? = null
    private var activeLogin: ActiveLogin? = null
    private var loginJob: Job? = null
    private var closed: Boolean = false

    override val state: StateFlow<OpenAiLoginState> = mutableState.asStateFlow()
    override val effects: Flow<OpenAiLoginEffect> = effectChannel.receiveAsFlow()

    override fun start() {
        if (closed || loginJob?.isActive == true) return
        val attemptId = allocateAttemptId()
        val request = LoginRequest().also { pendingRequest = it }
        pendingAttemptId = attemptId
        mutableState.value = OpenAiLoginState.Preparing
        loginJob = scope.launch {
            var attempt: KodexAuthLoginAttempt? = null
            try {
                attempt = dependencies.startLogin()
                if (closed || pendingAttemptId != attemptId) {
                    if (request.explicitlyCancelled) attempt.cancel()
                    return@launch
                }
                val active = ActiveLogin(
                    id = attemptId,
                    attempt = attempt,
                )
                activeLogin = active
                when (val challenge = attempt.challenge) {
                    is OAuthChallenge.BrowserRedirect -> {
                        mutableState.value = OpenAiLoginState.WaitingForAuthorization(attemptId)
                        effectChannel.send(
                            OpenAiLoginEffect.OpenExternalUrl(
                                attemptId = attemptId,
                                url = challenge.url,
                            ),
                        )
                    }
                    is OAuthChallenge.DeviceCode -> {
                        mutableState.value = OpenAiLoginState.WaitingForDeviceCode(
                            attemptId = attemptId,
                            verificationUrl = challenge.verificationUrl,
                            userCode = challenge.userCode,
                        )
                    }
                }
                attempt.awaitCompletion()
                if (
                    !closed &&
                    pendingAttemptId == attemptId &&
                    activeLogin === active
                ) {
                    pendingAttemptId = null
                    activeLogin = null
                    mutableState.value = OpenAiLoginState.Completed
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                if (!closed && pendingAttemptId == attemptId) {
                    pendingAttemptId = null
                    activeLogin = null
                    mutableState.value = OpenAiLoginState.Failed(failure.loginFailureMessage())
                }
            } finally {
                attempt?.release()
                if (pendingRequest === request) pendingRequest = null
            }
        }
    }

    override fun retryBrowser(attemptId: Long) {
        if (closed) return
        val active = activeLogin?.takeIf { candidate -> candidate.id == attemptId } ?: return
        val redirectUrl = (active.attempt.challenge as? OAuthChallenge.BrowserRedirect)?.url ?: return
        val failed = mutableState.value as? OpenAiLoginState.BrowserOpenFailed ?: return
        if (failed.attemptId != attemptId) return
        mutableState.value = OpenAiLoginState.WaitingForAuthorization(attemptId)
        scope.launch {
            effectChannel.send(
                OpenAiLoginEffect.OpenExternalUrl(
                    attemptId = attemptId,
                    url = redirectUrl,
                ),
            )
        }
    }

    override fun cancel() {
        if (closed) return
        pendingRequest?.explicitlyCancelled = true
        pendingAttemptId = null
        activeLogin?.attempt?.cancel()
        activeLogin = null
        loginJob?.cancel()
        loginJob = null
        if (mutableState.value != OpenAiLoginState.Completed) {
            mutableState.value = OpenAiLoginState.Ready
        }
    }

    override fun onBrowserOpened(attemptId: Long) {
        if (closed || activeLogin?.id != attemptId) return
        val failed = mutableState.value as? OpenAiLoginState.BrowserOpenFailed ?: return
        if (failed.attemptId == attemptId) {
            mutableState.value = OpenAiLoginState.WaitingForAuthorization(attemptId)
        }
    }

    override fun onBrowserOpenFailed(attemptId: Long) {
        if (closed || activeLogin?.id != attemptId) return
        val waiting = mutableState.value as? OpenAiLoginState.WaitingForAuthorization ?: return
        if (waiting.attemptId == attemptId) {
            mutableState.value = OpenAiLoginState.BrowserOpenFailed(attemptId)
        }
    }

    override fun isActive(attemptId: Long): Boolean =
        !closed && activeLogin?.id == attemptId

    override fun manualAuthorizationUrl(attemptId: Long): String? {
        if (closed || (mutableState.value as? OpenAiLoginState.BrowserOpenFailed)?.attemptId != attemptId) return null
        val challenge = activeLogin?.takeIf { it.id == attemptId }?.attempt?.challenge
        return (challenge as? OAuthChallenge.BrowserRedirect)?.url
    }

    override fun close() {
        if (closed) return
        closed = true
        pendingAttemptId = null
        activeLogin = null
        loginJob?.cancel()
        loginJob = null
        if (mutableState.value != OpenAiLoginState.Completed) mutableState.value = OpenAiLoginState.Ready
        scope.cancel()
        effectChannel.close()
    }

    private fun allocateAttemptId(): Long {
        check(nextAttemptId < Long.MAX_VALUE) {
            "OpenAI login attempt ids are exhausted."
        }
        return nextAttemptId++
    }
}

private class LoginRequest {
    var explicitlyCancelled = false
}

public actual fun createOpenAiLoginViewModel(
    dependencies: OpenAiLoginDependencies,
    ownerScope: CoroutineScope,
): OpenAiLoginViewModel =
    OpenAiLoginViewModelImpl(dependencies, ownerScope.supervisorChildScope())

private data class ActiveLogin(
    val id: Long,
    val attempt: KodexAuthLoginAttempt,
)

private fun Throwable.loginFailureMessage(): String =
    message?.trim()?.takeIf(String::isNotEmpty)
        ?: "OpenAI sign-in failed."
