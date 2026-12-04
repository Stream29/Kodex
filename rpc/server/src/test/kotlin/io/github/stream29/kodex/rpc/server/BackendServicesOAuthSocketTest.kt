package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.rpc.withService
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

val backendServicesOAuthSocketTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("real RPC and Device Code OAuth persist credentials, require explicit activation, and retain usage behavior") {
        val pollGate = CompletableDeferred<Unit>()
        withServices { services, login ->
            login.devicePollGate = { pollGate.await() }
            withInMemoryRpc(services::register) { raw ->
                val global = RestoringRpcClient(raw).withService<GlobalRpc>()
                assertIs<SettingsAuthenticationState.Unavailable>(global.getAuthentication())
                val observation = observeOAuth(global.startOAuthLogin(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("work"))))
                val authorization = observation.authorization
                val deviceChallenge = assertIs<OAuthChallenge.DeviceCode>(authorization.challenge)
                assertEquals("https://auth.openai.com/codex/device", deviceChallenge.verificationUrl)
                assertEquals("ABCD-1234", deviceChallenge.userCode)
                pollGate.complete(Unit)
                observation.awaitCommitted()
                // Creating a new credential does not implicitly set activeCredentialId.
                val creds = global.listOpenAiCredentials()
                assertEquals(1, creds.size)
                val created = creds.single()
                assertEquals("work", created.label)
                assertEquals(null, global.getSettings().activeCredentialId)
                assertIs<SettingsAuthenticationState.Unavailable>(global.getAuthentication())

                val old = global.getSettings()
                assertTrue(global.compareAndSetSettings(old, old.copy(activeCredentialId = created.id)))
                val summary = global.getAuthenticationFlow().filterIsInstance<SettingsAuthenticationState.Authenticated>().first()
                assertEquals("account", summary.accountId)
                assertEquals(1, login.exchanges)
                global.getModelsFlow().first { models -> models.any { it.slug == OpenAiModelId("test-model") } }
                global.getAccountUsageFlow().filterIsInstance<SettingsAccountUsageState.Available>().first()
                global.refreshAccountUsage()
                assertEquals(CodexRateLimitResetOutcome.NoCredit, global.consumeUsageReset("specific"))
                global.cancelOAuthLogin(authorization.attemptId)
                global.removeAuthentication(created.id)
                global.getAuthenticationFlow().filterIsInstance<SettingsAuthenticationState.Unavailable>().first()
                assertTrue(global.listOpenAiCredentials().isEmpty())
            }
        }
    }
}
