package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

val backendServicesOAuthSocketTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("direct global service and Device Code OAuth persist credentials, expose attempt release, and retain usage behavior") {
        val pollGate = CompletableDeferred<Unit>()
        withServices(seedDefaultProvider = false) { services, login ->
            login.devicePollGate = { pollGate.await() }
            val global = services.global
            assertIs<SettingsAuthenticationState.Unavailable>(global.getAuthentication())
            val observation = observeOAuth(global.startOAuthLogin(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("work"))))
            val authorization = observation.authorization
            val deviceChallenge = assertIs<OAuthChallenge.DeviceCode>(authorization.challenge)
            assertEquals("https://auth.openai.com/codex/device", deviceChallenge.verificationUrl)
            assertEquals("ABCD-1234", deviceChallenge.userCode)
            pollGate.complete(Unit)
            observation.awaitCommitted()

            // Creating the first OAuth provider binds default newSession/toolRouting and activates authentication.
            val providers = global.listProviders()
            assertEquals(1, providers.size)
            val created = providers.single()
            assertEquals("work", created.label)
            assertEquals(created.id, (global.getSettings().newSession.providerConfig as AgentProviderSelection.Responses).providerId)
            val summary = global.getAuthenticationFlow().filterIsInstance<SettingsAuthenticationState.Authenticated>().first()
            assertEquals("account", summary.accountId)
            assertEquals(1, login.exchanges)
            global.getModelsFlow().first { models -> models.any { it.slug == OpenAiModelId("test-model") } }
            global.getAccountUsageFlow().filterIsInstance<SettingsAccountUsageState.Available>().first()
            global.refreshAccountUsage()
            assertEquals(CodexRateLimitResetOutcome.NoCredit, global.consumeUsageReset("specific"))
            global.cancelOAuthLogin(authorization.attemptId)

            // Verify attempt-ref lifecycle including releasePendingOAuthAttempt through BackendGlobalService.
            val holdSecondPoll = CompletableDeferred<Unit>()
            login.devicePollGate = { holdSecondPoll.await() }
            val latestProjection = MutableStateFlow<OAuthAttemptProjection?>(null)
            val sink = OAuthAttemptProjectionSink { projection ->
                latestProjection.value = projection
                true
            }
            val started = global.startOAuthAttempt(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("second")), sink)
            assertEquals(OAuthAttemptState.WaitingForCallback, latestProjection.value?.state)
            global.releasePendingOAuthAttempt(started.ref, sink)
            assertEquals(OAuthAttemptState.Cancelled, latestProjection.value?.state)
            holdSecondPoll.complete(Unit)

            assertTrue(global.deleteProvider(created.id))
            global.getAuthenticationFlow().filterIsInstance<SettingsAuthenticationState.Unavailable>().first()
            assertTrue(global.listProviders().isEmpty())
        }
    }
}
