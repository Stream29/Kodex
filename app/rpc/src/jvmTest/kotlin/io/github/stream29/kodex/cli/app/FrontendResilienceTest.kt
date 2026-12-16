@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as Global
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class FrontendResilienceTest {
    @Test fun runtimeFailuresRecoverWithoutClosingTheWorkspaceAndAuthStopsSiblingSubscriptions() = runTest {
        val client = FixtureClient()
        lateinit var background: CoroutineScope
        val graph = httpFrontendServices(client)
        withFrontendApplication(FrontendApplicationServices { context ->
            background = context.scope
            graph.open(context)
        }) { app ->
            val draft = app.viewModel.newSession.composer
            val draftRevision = draft.update("keep this draft")
            runCurrent()
            assertTrue(app.toasts.value.isEmpty())
            advanceTimeBy(5_001)
            runCurrent()
            assertTrue(app.toasts.value.isEmpty(), "Recoverable stream disconnects must stay silent without a warning toast.")

            background.launch { error("isolated runtime task") }
            runCurrent()
            assertContains(app.toasts.value.single { it.severity == FrontendToastSeverity.Error }.message, "isolated runtime task")
            assertEquals(1, client.hookReports)

            advanceTimeBy(90_000)
            assertTrue(app.toasts.value.isEmpty())
            assertTrue(client.preferenceAttempts > 5)
            assertTrue(client.modelAttempts > 5)
            assertEquals(NewLineKey.Enter, app.newLineKey.value)
            assertSame(draft, app.viewModel.newSession.composer)
            assertEquals(draftRevision, draft.state.value.revision)
            assertNull(app.authenticationExpired.value)

            client.expire.complete(Unit)
            runCurrent()
            assertContains(assertNotNull(app.authenticationExpired.value), "401 UNAUTHENTICATED")
            val attempts = client.preferenceAttempts + client.modelAttempts
            advanceTimeBy(90_000)
            assertEquals(attempts, client.preferenceAttempts + client.modelAttempts)
            assertTrue(client.preferencesClosed)
            assertEquals(draftRevision, draft.state.value.revision)
        }
    }

    @Test fun initialSnapshotFailureNeverReachesRenderOrRetries() = runTest {
        val client = FixtureClient(failStartup = true)
        val failure = assertFailsWith<BusinessCallException> {
            withFrontendApplication(httpFrontendServices(client)) { error("must not render") }
        }
        assertContains(failure.message.orEmpty(), "503 UNAVAILABLE")
        assertEquals(1, client.settingsReads)
        assertTrue(client.preferenceAttempts <= 1)
    }

    private class FixtureClient(private val failStartup: Boolean = false) : BusinessHttpClient {
        var settingsReads = 0
        var preferenceAttempts = 0
        var modelAttempts = 0
        var hookReports = 0
        var preferencesClosed = false
        val expire = CompletableDeferred<Unit>()

        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
        ): R = when (route) {
            Global.listAcpClientConfigs -> emptyList<Nothing>()
            Global.reportFrontendError -> { hookReports++; FrontendErrorAdmission.Admitted }
            else -> error("Unexpected fixture route ${route.id}")
        } as R

        @Suppress("UNCHECKED_CAST")
        override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
            when (route) {
                Global.getSettingsFlow -> {
                    settingsReads++
                    if (failStartup) throw rejection(route.id, BusinessErrorCode.UNAVAILABLE, "initial")
                    emit(BackendSettings(
                        contextSources = AgentContextSourceSettings(),
                        newSession = KodexNewSessionSettings(),
                        sessionTitle = SessionTitleSettings(),
                        mcpServers = emptyMap(),
                    ) as R)
                    awaitCancellation()
                }
                Global.getProvidersFlow, Global.getMcpServersFlow, Global.getEnvironmentsFlow -> {
                    emit(emptyList<Nothing>() as R)
                    awaitCancellation()
                }
                Global.getFrontendSettingsFlow -> {
                    val attempt = ++preferenceAttempts
                    if (attempt == 1) emit(CliFrontendSettings() as R)
                    if (attempt <= 6) throw rejection(route.id, BusinessErrorCode.UNAVAILABLE, "preferences-$attempt")
                    emit(CliFrontendSettings(newLineKey = NewLineKey.Enter) as R)
                    try { awaitCancellation() } finally { preferencesClosed = true }
                }
                Global.getProviderCatalogsFlow -> {
                    val attempt = ++modelAttempts
                    if (attempt == 1) emit(emptyList<Nothing>() as R)
                    if (attempt <= 6) throw rejection(route.id, BusinessErrorCode.UNAVAILABLE, "models-$attempt")
                    emit(emptyList<Nothing>() as R)
                    expire.await()
                    throw rejection(route.id, BusinessErrorCode.UNAUTHENTICATED, "expiry")
                }
                else -> awaitCancellation()
            }
        }

        override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
            error("Unexpected output request")
    }
}

private fun rejection(route: String, code: BusinessErrorCode, request: String) =
    BusinessCallException(BusinessCallFailure.Reported(BusinessError(code, request)), route,
        cause = IllegalStateException("fixture upstream cause"))
