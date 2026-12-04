package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.settings.createOpenAiLoginViewModel
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.local.ActiveRpcPeer
import io.github.stream29.kodex.rpc.local.ManagedFrontendRpcConnection
import io.github.stream29.kodex.rpc.models.OAuthAuthorization
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.rpc.RpcCall
import kotlinx.rpc.RpcClient
import kotlin.test.*

val rpcOAuthTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("frontend uses one collection for authorization and even an immediately delivered result") {
        frontend {
            var collections = 0
            val rpc = object : GlobalRpc by services.global {
                override fun startOAuthLogin(target: OAuthTarget) = flow {
                    assertEquals(Target, target)
                    collections++
                    emit(OAuthLoginEvent.Authorization(Prepared))
                    emit(OAuthLoginEvent.Committed)
                }
                override suspend fun cancelOAuthLogin(attemptId: Long): Unit = error("not an explicit cancel")
            }
            val attempt = startRpcOAuth(rpc, Target, this)
            assertEquals(Prepared.challenge, attempt.challenge)
            attempt.awaitCompletion()
            assertEquals(1, collections)
        }
    }

    test("cancelling an observer releases pending work without exact cancellation") {
        frontend {
            val released = CompletableDeferred<Unit>()
            val rpc = object : GlobalRpc by services.global {
                override fun startOAuthLogin(target: OAuthTarget) = flow<OAuthLoginEvent> {
                    emit(OAuthLoginEvent.Authorization(Prepared))
                    awaitCancellation()
                }.onCompletion { released.complete(Unit) }
                override suspend fun cancelOAuthLogin(attemptId: Long): Unit = error("not an explicit cancel")
            }
            val attempt = startRpcOAuth(rpc, Target, this)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { attempt.awaitCompletion() }
            waiter.cancelAndJoin()
            released.await()
        }
    }

    test("explicit cancel uses the exact returned identity and also releases local observation") {
        frontend {
            val cancelled = CompletableDeferred<Long>()
            val allowedToFinish = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val rpc = object : GlobalRpc by services.global {
                override fun startOAuthLogin(target: OAuthTarget) = flow<OAuthLoginEvent> {
                    emit(OAuthLoginEvent.Authorization(Prepared))
                    awaitCancellation()
                }.onCompletion { released.complete(Unit) }
                override suspend fun cancelOAuthLogin(attemptId: Long) {
                    cancelled.complete(attemptId)
                    allowedToFinish.await()
                }
            }
            val attempt = startRpcOAuth(rpc, Target, this)
            attempt.cancel()
            assertEquals(Prepared.attemptId, cancelled.await())
            assertFalse(released.isCompleted)
            allowedToFinish.complete(Unit)
            assertFailsWith<CancellationException> { attempt.awaitCompletion() }
            released.await()
        }
    }

    test("an already cancelled owner never starts a login") {
        frontend {
            var starts = 0
            val deadOwner = SupervisorJob().also { it.cancel() }
            val rpc = object : GlobalRpc by services.global {
                override fun startOAuthLogin(target: OAuthTarget) = flow<OAuthLoginEvent> {
                    starts++
                    emit(OAuthLoginEvent.Authorization(Prepared))
                }
            }
            assertFailsWith<CancellationException> { startRpcOAuth(rpc, Target, CoroutineScope(coroutineContext + deadOwner)) }
            assertEquals(0, starts)
        }
    }

    test("lost start reply never guesses an attempt identity or retries") {
        frontend {
            var starts = 0
            val rpc = object : GlobalRpc by services.global {
                override fun startOAuthLogin(target: OAuthTarget) = flow<OAuthLoginEvent> {
                    starts++
                    error("private provider value")
                }
                override suspend fun cancelOAuthLogin(attemptId: Long): Unit = error("no identity delivered")
            }
            val failure = assertFailsWith<IllegalStateException> { startRpcOAuth(rpc, Target, this) }
            assertEquals("Unable to prepare sign-in.", failure.message)
            assertEquals(1, starts)
        }
    }

    test("lost operation after authorization is sanitized and not replayed") {
        frontend {
            var starts = 0
            val rpc = object : GlobalRpc by services.global {
                override fun startOAuthLogin(target: OAuthTarget) = flow<OAuthLoginEvent> {
                    starts++
                    emit(OAuthLoginEvent.Authorization(Prepared))
                    error("private provider value")
                }
                override suspend fun cancelOAuthLogin(attemptId: Long): Unit = error("unknown is not cancellation")
            }
            val attempt = startRpcOAuth(rpc, Target, this)
            val failure = assertFailsWith<IllegalStateException> { attempt.awaitCompletion() }
            assertEquals("Sign-in failed. Check the current authentication state before trying again.", failure.message)
            assertEquals(1, starts)
        }
    }

    test("transport replacement cancels the old operation and cannot replay it or cancel on a new peer") {
        coroutineScope {
            val stopped = CompletableDeferred<Unit>()
            val connection = ManagedFrontendRpcConnection()
            var firstCollections = 0
            var replacementCalls = 0
            val original = ActiveRpcPeer(object : RpcClient {
                override suspend fun <T> call(call: RpcCall): T = error("No unary call on the detached peer.")
                @Suppress("UNCHECKED_CAST")
                override fun <T> callServerStreaming(call: RpcCall): Flow<T> = flow {
                    firstCollections++
                    try {
                        emit(OAuthLoginEvent.Authorization(Prepared) as T)
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }
            }) { true }
            val replacement = ActiveRpcPeer(object : RpcClient {
                override suspend fun <T> call(call: RpcCall): T {
                    replacementCalls++
                    error("Exact cancellation must not target a replacement peer.")
                }
                override fun <T> callServerStreaming(call: RpcCall): Flow<T> = flow {
                    replacementCalls++
                    error("An OAuth operation must not be recollected on a replacement peer.")
                }
            }) { true }
            connection.install(original)
            val rpc = RpcServices(connection.bindOperation()).global
            val attempt = startRpcOAuth(rpc, Target, this)
            connection.detach(original)
            connection.install(replacement)
            assertFailsWith<IllegalStateException> { attempt.awaitCompletion() }
            stopped.await()
            assertFailsWith<IllegalStateException> { rpc.cancelOAuthLogin(Prepared.attemptId) }
            assertEquals(1, firstCollections)
            assertEquals(0, replacementCalls)
        }
    }

    test("closing frontend after accepted device code authorization preserves backend commit without selecting") {
        acceptedFrontendLifetime(explicitCancel = false)
    }

    test("explicit frontend cancel stops device code exchange cleanly") {
        acceptedFrontendLifetime(explicitCancel = true)
    }
}

private suspend fun acceptedFrontendLifetime(explicitCancel: Boolean) {
    val login = GatedBackendLogin()
    frontend(login = login) {
        val released = CompletableDeferred<Unit>()
        val rpc = object : GlobalRpc by services.global {
            override fun startOAuthLogin(target: OAuthTarget) =
                services.global.startOAuthLogin(target).onCompletion { released.complete(Unit) }
        }
        val vm = createOpenAiLoginViewModel(
            dependencies = io.github.stream29.kodex.app.settings.contract.OpenAiLoginDependencies {
                startRpcOAuth(rpc, OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("work")), this)
            },
            ownerScope = this,
        )
        try {
            vm.start()
            val waiting = vm.state.first { it is OpenAiLoginState.WaitingForDeviceCode }
            assertIs<OpenAiLoginState.WaitingForDeviceCode>(waiting)
            assertEquals("https://auth.openai.com/codex/device", waiting.verificationUrl)
            assertEquals("DEV-CODE-99", waiting.userCode)
            login.entered.await()
            assertTrue(services.global.listOpenAiCredentials().isEmpty())
            if (explicitCancel) vm.cancel() else vm.close()
            released.await()
            if (explicitCancel) {
                login.cancelled.await()
                assertTrue(services.global.listOpenAiCredentials().isEmpty())
            } else {
                assertFalse(login.cancelled.isCompleted)
                login.proceed.complete(Unit)
                val created = services.global.getOpenAiCredentialsFlow().first { it.isNotEmpty() }.single()
                assertEquals("work", created.label)
                assertNull(services.global.getSettings().activeCredentialId)
                val current = services.global.getSettings()
                assertTrue(services.global.compareAndSetSettings(current, current.copy(activeCredentialId = created.id)))
                services.global.getAuthenticationFlow().first { it is SettingsAuthenticationState.Authenticated }
            }
            assertEquals(1, login.exchanges)
        } finally {
            login.proceed.complete(Unit)
            vm.close()
        }
    }
}

private val Prepared = OAuthAuthorization(
    9,
    OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "DEV-CODE-99"),
)
private val Target = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew())

private class GatedBackendLogin : OpenAiLoginClient {
    val entered = CompletableDeferred<Unit>()
    val proceed = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()
    var exchanges = 0

    override fun authorizationUrl(request: OpenAiLoginAuthorization): String =
        error("OpenAI uses Device Code Flow.")

    override suspend fun requestDeviceCode(): OpenAiLoginResult<OpenAiDeviceCodeChallenge> =
        OpenAiResult.Success(
            OpenAiDeviceCodeChallenge(
                deviceAuthId = "dev-auth-1",
                userCode = "DEV-CODE-99",
                verificationUrl = "https://auth.openai.com/codex/device",
                callbackRedirectUri = "https://auth.openai.com/deviceauth/callback",
                intervalSeconds = 1L,
            ),
        )

    override suspend fun pollDeviceCodeAuthorization(
        challenge: OpenAiDeviceCodeChallenge,
    ): OpenAiLoginResult<OpenAiDeviceCodePoll> =
        OpenAiResult.Success(
            OpenAiDeviceCodePoll.Authorized(
                OpenAiDeviceCodeAuthorization("auth-code", "chal", "verif"),
            ),
        )

    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> {
        exchanges++
        entered.complete(Unit)
        try {
            proceed.await()
        } catch (failure: CancellationException) {
            cancelled.complete(Unit)
            throw failure
        }
        return OpenAiResult.Success(OpenAiSubscriptionTokens("fake-id", "fake-access", "fake-refresh", "fake-account"))
    }

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Fresh fixture credentials must not refresh.")
}
