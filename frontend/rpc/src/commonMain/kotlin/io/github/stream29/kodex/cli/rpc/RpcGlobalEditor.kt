@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.applicationpreferences.*
import io.github.stream29.kodex.app.environmentsettings.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.providerssettings.*
import io.github.stream29.kodex.frontend.rpc.settings.SettingsUpdateQueue
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

public actual class RpcGlobalEditor actual constructor(
    private val global: RpcGlobalSettings,
    private val rpc: GlobalBusiness,
    applicationScope: CoroutineScope,
    startLogin: (suspend (OAuthTarget, CoroutineScope, ResourceScope) -> KodexAuthLoginAttempt)?,
) : GlobalSettingsViewModel {
    private val loginStarter: suspend (OAuthTarget, CoroutineScope, ResourceScope) -> KodexAuthLoginAttempt =
        startLogin ?: { target, scope, resourceScope -> startHttpOAuth(rpc, target, scope, resourceScope) }

    private val owner = Job(applicationScope.coroutineContext[Job])
    private val scope: CoroutineScope = CoroutineScope(applicationScope.coroutineContext + owner)
    private val updates = SettingsUpdateQueue(applicationScope, global::reportUnhandledMcpWrite)
    private val effectsChannel = Channel<GlobalSettingsEffect>(Channel.BUFFERED)
    private var closed = false
    actual override val effects: Flow<GlobalSettingsEffect> = effectsChannel.receiveAsFlow()
    actual override val operationFailure: StateFlow<io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure?> =
        global.operationFailure
    actual override fun dismissOperationFailure() { global.dismissOperationFailure() }

    actual override suspend fun transferResourceScope(
        target: SettingsTransferTarget,
        targetScope: ResourceScope,
    ): ResourceOwner {
        val ref = when (target) {
            is SettingsTransferTarget.Provider -> ResourceRef.Provider(target.providerId)
            is SettingsTransferTarget.Environment -> ResourceRef.Environment(target.environmentId)
            is SettingsTransferTarget.McpServer -> ResourceRef.McpServer(target.serverName)
            is SettingsTransferTarget.AcpClient -> ResourceRef.AcpClient(target.clientId)
        }
        return rpc.transferResourceScope(ref, targetScope).also {
            if (target is SettingsTransferTarget.AcpClient) {
                global.refreshAcpClientsAsync(rpc)
            }
        }
    }
    private fun reportOperationFailure(operation: String, failure: Throwable) {
        global.reportOperationFailure(operation, failure, visible = !closed, fallbackToUnhandled = closed)
    }

    actual override val environmentSettings: EnvironmentSettingsViewModel = createEnvironmentSettingsViewModel(
        object : EnvironmentSettingsDependencies {
            override val environments = global.environments
            override suspend fun revoke(environmentId: EnvironmentId, scope: ResourceScope): Boolean =
                rpc.revokeEnvironment(environmentId, scope)
            override suspend fun rename(environmentId: EnvironmentId, displayName: String, scope: ResourceScope): EnvironmentDescriptor =
                rpc.renameEnvironment(environmentId, displayName, scope)
            override suspend fun createConnectCommand(
                displayName: String?,
                foreground: Boolean,
                scope: ResourceScope,
            ): EnvironmentConnectCommand =
                rpc.createEnvironmentConnectCommand(
                    EnvironmentConnectRequest(
                        displayName = displayName,
                        foreground = foreground,
                        scope = scope,
                    ),
                )
            override suspend fun listShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
                rpc.listEnvironmentShells(environmentId)
            override suspend fun upsertShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
                rpc.upsertEnvironmentShell(request)
            override suspend fun deleteShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog =
                rpc.deleteEnvironmentShell(request)
            override suspend fun refreshShells(environmentId: EnvironmentId, scope: ResourceScope): EnvironmentShellCatalog =
                rpc.refreshEnvironmentShells(environmentId, scope)
        },
        scope,
    )
    actual override val applicationPreferences: ApplicationPreferencesViewModel = createApplicationPreferencesViewModel(
        object : ApplicationPreferencesDependencies {
            override val widths = global.sidebarWidths
            override fun setLeftWidth(columns: Int) = global.resizeSidebar(ToolWindowSide.Left, columns.toDouble())
            override fun setRightWidth(columns: Int) = global.resizeSidebar(ToolWindowSide.Right, columns.toDouble())
            override fun reportFailure(failure: Throwable) = reportOperationFailure("Sidebar resize failed", failure)
        },
        scope,
    )
    actual override val providersSettings: ProvidersSettingsViewModel = createProvidersSettingsViewModel(
        object : ProvidersSettingsDataSource {
            override val providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = global.providerCatalogs
            override val environments: StateFlow<List<EnvironmentDescriptor>> = global.environments

            override fun openChatGptOAuthLogin(target: OpenAiOAuthTarget, resourceScope: ResourceScope) {
                if (!owner.isActive) return
                scope.launch { effectsChannel.send(GlobalSettingsEffect.OpenLogin(target, resourceScope)) }
            }

            override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary =
                rpc.upsertApiKeyProvider(request)

            override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
                rpc.updateProvider(request)

            override suspend fun deleteProvider(providerId: String, scope: ResourceScope): Boolean =
                rpc.deleteProvider(providerId, scope)

            override suspend fun testProviderConnection(providerId: String, scope: ResourceScope): TestProviderConnectionResult =
                rpc.testProviderConnection(providerId, scope)

            override suspend fun refreshProviderModelCatalog(providerId: String, scope: ResourceScope): ModelCatalogRefreshResult =
                rpc.refreshProviderModelCatalog(providerId, scope)

            override suspend fun getProviderAccountUsage(providerId: String) =
                rpc.getProviderAccountUsage(providerId)

            override suspend fun refreshProviderAccountUsage(providerId: String, scope: ResourceScope) =
                rpc.refreshProviderAccountUsage(providerId, scope)

            override suspend fun consumeProviderUsageReset(
                providerId: String,
                creditId: String,
                scope: ResourceScope,
            ): CodexRateLimitResetOutcome = rpc.consumeProviderUsageReset(providerId, creditId, scope)

            override suspend fun listAcpClientConfigs(): List<AcpClientConfig> =
                global.listAcpClientConfigs(rpc)

            override suspend fun getAcpClientAccountUsage(clientId: String) = rpc.getAcpClientAccountUsage(clientId)

            override suspend fun refreshAcpClientAccountUsage(clientId: String, scope: ResourceScope, maxAgeSeconds: Long?) =
                rpc.refreshAcpClientAccountUsage(clientId, maxAgeSeconds, scope)

            override suspend fun upsertAcpClientConfig(
                id: String?,
                name: String,
                environmentId: String,
                command: String,
                args: List<String>,
                defaults: Map<String, String>,
                scope: ResourceScope,
            ): AcpClientConfig = rpc.upsertAcpClientConfig(id, name, environmentId, command, args, defaults, scope).also { saved ->
                global.applySavedAcpClient(saved)
                global.refreshAcpClientsAsync(rpc)
            }

            override suspend fun deleteAcpClientConfig(id: String, scope: ResourceScope): Boolean =
                rpc.deleteAcpClientConfig(id, scope).also {
                    global.applyDeletedAcpClient(id)
                    global.refreshAcpClientsAsync(rpc)
                }

            override suspend fun probeAcpClientConfigOptions(id: String, scope: ResourceScope): AcpClientConfig =
                rpc.probeAcpClientConfigOptions(id, scope = scope).also { probed ->
                    global.applyProbedAcpClient(probed)
                }

            override fun reportFailure(failure: Throwable) { reportOperationFailure("Provider settings operation failed", failure) }
        },
        scope,
    )
    actual override val mcpSettings: McpSettingsViewModel = createMcpSettingsViewModel(
        RpcMcpSettingsDependencies(global, loginStarter, rpc, ::write), scope,
    )

    private suspend fun write(action: suspend () -> Unit) {
        check(owner.isActive) { "The Settings editor is closed." }
        updates.write(action)
    }

    actual override fun close() {
        if (closed) return
        closed = true
        global.dismissOperationFailure()
        environmentSettings.close()
        applicationPreferences.close()
        providersSettings.close()
        mcpSettings.close()
        owner.cancel()
        effectsChannel.close()
        updates.close()
    }
}
