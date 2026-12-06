package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpSourceConfig
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AcpBusinessRoutes as Acp
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as Global
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val httpFrontendAcpTest by testSuite {
    test("the HTTP application binds ACP catalog, creation, and independent Settings to the client") {
        val provider = AcpProvider.Agy
        val environment = AcpEnvironmentSummary("desktop", provider, online = true)
        val requests = mutableListOf<String>()
        var config = AcpSourceConfig(provider, mapOf("model" to "initial"), Instant.fromEpochMilliseconds(0))
        val client = object : BusinessHttpClient {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
            ): R = when (route) {
                Global.getFrontendSettings -> CliFrontendSettings()
                Global.getSettings -> defaultBackendSettings()
                Global.getAuthentication -> SettingsAuthenticationState.Authenticated()
                Global.getAccountUsage -> SettingsAccountUsageState.Unavailable
                Global.getModels, Global.listOpenAiCredentials, Global.getMcpServers, Global.getEnvironments -> emptyList<Nothing>()
                Acp.listSessions -> {
                    requests += "catalog"
                    emptyList<Nothing>()
                }
                Acp.listEnvironments -> listOf(environment)
                Acp.listConfigs -> listOf(config)
                Acp.upsertConfig -> {
                    val update = body as BusinessRequests.UpsertAcpConfig
                    assertEquals(provider, update.provider)
                    config.copy(defaults = update.defaults).also { config = it }
                }
                else -> error("Unexpected call ${route.id}")
            } as R

            override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> =
                flow { awaitCancellation() }

            override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
            override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
                error("Unexpected output request")
        }

        withFrontendApplication(httpFrontendServices(client), workingDirectory = "/workspace") { app ->
            val root = app.viewModel
            val catalog = assertNotNull(root.acpCatalog).state.first { !it.loading }
            assertEquals(listOf("catalog"), requests)
            assertTrue(catalog.groups.isEmpty())

            root.openNewAcpSession()
            val creation = assertNotNull(root.newAcpSession).state.first { !it.loading }
            assertEquals(listOf(environment), creation.environments)
            assertEquals(config, creation.sourceConfigs[provider])

            val popup = root.openSettingsPopup(null, SettingsPage.Acp)
            val child = assertNotNull(popup.viewModel.acp)
            val initial = child.state.first { !it.loading }.providers.getValue(provider)
            assertEquals(config, initial.saved)
            child.setDefault(provider, "model", "updated")
            child.save(provider, child.state.value.providers.getValue(provider).revision)
            child.state.first { it.providers[provider]?.saved?.defaults?.get("model") == "updated" }
            assertEquals(mapOf("model" to "updated"), config.defaults)
            assertTrue(root.dismissPopup(popup))
        }
    }
}
