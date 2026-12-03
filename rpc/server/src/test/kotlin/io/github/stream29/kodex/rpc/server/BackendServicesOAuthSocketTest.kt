package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.cli.settings.KodexAuthSource
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.rpc.withService
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

val backendServicesOAuthSocketTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("real RPC and injected OAuth callback listener persist credentials and retain usage behavior") {
        val deliveredCallback = CompletableDeferred<String>()
        val armedState = CompletableDeferred<Pair<String, suspend () -> Boolean>>()
        withServices(
            openOAuthListener = { _, _, candidates ->
                object : OAuthLoopbackListener {
                    override val redirectUri: String = candidates.first()
                    override suspend fun armStateWithAdmission(state: String, admit: suspend () -> Boolean) {
                        armedState.complete(state to admit)
                    }
                    override suspend fun awaitCallback(): String = deliveredCallback.await()
                    override suspend fun closeAndJoin() {
                        deliveredCallback.cancel()
                    }
                }
            },
        ) { services, login ->
            withInMemoryRpc(services::register) { raw ->
                val global = RestoringRpcClient(raw).withService<GlobalRpc>()
                assertIs<SettingsAuthenticationState.Unavailable>(global.getAuthentication())
                val old = global.getSettings()
                assertTrue(global.compareAndSetSettings(old, old.copy(authSource = KodexAuthSource.Kodex)))
                val observation = observeOAuth(global.startOAuthLogin(OAuthTarget.OpenAi(KodexAuthSource.Kodex)))
                val authorization = observation.authorization
                val url = Url(authorization.url)
                val redirect = requireNotNull(url.parameters["redirect_uri"])
                val (expectedState, admit) = armedState.await()
                assertEquals(requireNotNull(url.parameters["state"]), expectedState)
                assertTrue(admit())
                val callback = URLBuilder(redirect).apply {
                    parameters.append("state", expectedState)
                    parameters.append("code", "one-code")
                }.buildString()
                deliveredCallback.complete(callback)
                observation.awaitCommitted()
                val summary = global.getAuthenticationFlow().filterIsInstance<SettingsAuthenticationState.Authenticated>().first()
                assertEquals("account", summary.accountId)
                assertEquals(1, login.exchanges)
                global.getModelsFlow().first { models -> models.any { it.slug == OpenAiModelId("test-model") } }
                global.getAccountUsageFlow().filterIsInstance<SettingsAccountUsageState.Available>().first()
                global.refreshAccountUsage()
                assertEquals(CodexRateLimitResetOutcome.NoCredit, global.consumeUsageReset("specific"))
                global.cancelOAuthLogin(authorization.attemptId)
                global.removeAuthentication(KodexAuthSource.Kodex)
                global.getAuthenticationFlow().filterIsInstance<SettingsAuthenticationState.Unavailable>().first()
            }
        }
    }
}
