@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.applicationpreferences.*
import io.github.stream29.kodex.app.contextsourcesettings.*
import io.github.stream29.kodex.app.environmentsettings.*
import io.github.stream29.kodex.app.hooksettings.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.providerssettings.*
import io.github.stream29.kodex.app.sessiontitlesettings.*
import io.github.stream29.kodex.app.settings.SettingsUpdateQueue
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

public actual class RpcGlobalEditor actual constructor(
    private val global: RpcGlobalSettings,
    private val rpc: GlobalBusiness,
    applicationScope: CoroutineScope,
    launchBaseDirectory: String,
    startLogin: (suspend (OAuthTarget, CoroutineScope) -> KodexAuthLoginAttempt)?,
) : GlobalSettingsViewModel {
    private val loginStarter: suspend (OAuthTarget, CoroutineScope) -> KodexAuthLoginAttempt =
        startLogin ?: { target, scope -> startHttpOAuth(rpc, target, scope) }

    private val owner = Job(applicationScope.coroutineContext[Job])
    private val scope: CoroutineScope = CoroutineScope(applicationScope.coroutineContext + owner)
    private val updates = SettingsUpdateQueue(applicationScope, defaultReportError = global::reportOperationFailure)
    private val writes = RpcConfigurationWrites(global, ::acceptWrite)
    private val mcp: RpcMcpSettings = RpcMcpSettings(global, rpc, applicationScope)
    private val effectsChannel = Channel<GlobalSettingsEffect>(Channel.BUFFERED)
    private var closed = false
    actual override val effects: Flow<GlobalSettingsEffect> = effectsChannel.receiveAsFlow()
    actual override val operationFailure: StateFlow<io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure?> =
        global.operationFailure
    actual override fun dismissOperationFailure() { global.dismissOperationFailure() }
    private fun reportOperationFailure(operation: String, failure: Throwable) {
        global.reportOperationFailure(operation, failure, visible = !closed)
    }

    actual override val environmentSettings: EnvironmentSettingsViewModel = createEnvironmentSettingsViewModel(
        object : EnvironmentSettingsDependencies {
            override val environments = global.environments
            override suspend fun revoke(environmentId: EnvironmentId): Boolean =
                rpc.revokeEnvironment(environmentId)
            override suspend fun rename(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor =
                rpc.renameEnvironment(environmentId, displayName)
            override suspend fun createConnectCommand(
                displayName: String?,
                foreground: Boolean,
            ): EnvironmentConnectCommand =
                rpc.createEnvironmentConnectCommand(
                    EnvironmentConnectRequest(
                        displayName = displayName,
                        foreground = foreground,
                    ),
                )
            override suspend fun listShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
                rpc.listEnvironmentShells(environmentId)
            override suspend fun upsertShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
                rpc.upsertEnvironmentShell(request)
            override suspend fun deleteShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog =
                rpc.deleteEnvironmentShell(request)
            override suspend fun setDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog =
                rpc.setEnvironmentDefaultShell(request)
            override suspend fun refreshShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
                rpc.refreshEnvironmentShells(environmentId)
        },
        scope,
    )
    actual override val contextSourceSettings: ContextSourceSettingsViewModel = createContextSourceSettingsViewModel(
        RpcContextSourceSettingsDependencies(
            global,
            global.settings.projectState { it.contextSources },
            writes,
            RpcContextSourcePathPolicy(rpc, launchBaseDirectory),
            ::write,
        ),
        scope,
    )
    actual override val sessionTitleSettings: SessionTitleSettingsViewModel = createSessionTitleSettingsViewModel(
        RpcSessionTitleSettingsDependencies(global, global.settings.projectState { it.sessionTitle }, writes),
        scope,
    )
    actual override val applicationPreferences: ApplicationPreferencesViewModel = createApplicationPreferencesViewModel(
        RpcApplicationPreferencesDependencies(global, global.frontend.settings.projectState { it.newLineKey }, ::acceptWrite),
        scope,
    )
    actual override val providersSettings: ProvidersSettingsViewModel = createProvidersSettingsViewModel(
        object : ProvidersSettingsDataSource {
            override val providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = global.providerCatalogs
            override val toolRouting: StateFlow<ToolRoutingSettings> = global.settings.projectState { it.toolRouting }
            override val environments: StateFlow<List<EnvironmentDescriptor>> = global.environments

            override fun openChatGptOAuthLogin(target: OpenAiOAuthTarget) {
                if (!owner.isActive) return
                scope.launch { effectsChannel.send(GlobalSettingsEffect.OpenLogin(target)) }
            }

            override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary =
                rpc.upsertCodexApiProvider(request)

            override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
                rpc.updateProvider(request)

            override suspend fun deleteProvider(providerId: String): Boolean =
                rpc.deleteProvider(providerId)

            override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
                rpc.testProviderConnection(providerId)

            override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
                rpc.refreshProviderModelCatalog(providerId)

            override fun observeProviderAccountUsage(providerId: String): Flow<SettingsAccountUsageState> =
                rpc.getProviderAccountUsageFlow(providerId)

            override suspend fun refreshProviderAccountUsage(providerId: String) {
                rpc.refreshProviderAccountUsage(providerId)
            }

            override suspend fun consumeProviderUsageReset(
                providerId: String,
                creditId: String,
            ): CodexRateLimitResetOutcome = rpc.consumeProviderUsageReset(providerId, creditId)

            override suspend fun listAcpClientConfigs(): List<AcpClientConfig> =
                global.listAcpClientConfigs(rpc)

            override fun observeAcpClientAccountUsage(clientId: String) = rpc.getAcpClientAccountUsageFlow(clientId)

            override suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?) =
                rpc.refreshAcpClientAccountUsage(clientId, maxAgeSeconds)

            override suspend fun upsertAcpClientConfig(
                id: String?,
                name: String,
                environmentId: String,
                command: String,
                args: List<String>,
                defaults: Map<String, String>,
            ): AcpClientConfig = rpc.upsertAcpClientConfig(id, name, environmentId, command, args, defaults).also { saved ->
                global.applySavedAcpClient(saved)
                global.refreshAcpClientsAsync(rpc)
            }

            override suspend fun deleteAcpClientConfig(id: String): Boolean =
                rpc.deleteAcpClientConfig(id).also { deleted ->
                    if (deleted) {
                        global.applyDeletedAcpClient(id)
                        global.refreshAcpClientsAsync(rpc)
                    }
                }

            override suspend fun probeAcpClientConfigOptions(id: String): AcpClientConfig =
                rpc.probeAcpClientConfigOptions(id).also { probed ->
                    global.applyProbedAcpClient(probed)
                }

            override fun admitToolRouting(
                expected: ToolRoutingSettings,
                requested: ToolRoutingSettings,
            ) = writes.edit(expected, { it.toolRouting }) { it.copy(toolRouting = requested) }

            override fun reportFailure(failure: Throwable) { reportOperationFailure("Provider settings operation failed", failure) }
        },
        scope,
    )
    actual override val mcpSettings: McpSettingsViewModel = createMcpSettingsViewModel(
        RpcMcpSettingsDependencies(global, loginStarter, mcp, ::write), scope,
    )
    actual override val hookSettings: HookSettingsViewModel = createHookSettingsViewModel(
        RpcHookSettingsDependencies(global, global.settings.projectState { it.hooks }, backend = true, write = ::write), scope,
    )
    actual override val frontendErrorHooks: HookSettingsViewModel = createHookSettingsViewModel(
        RpcHookSettingsDependencies(global, global.frontend.settings.projectState { it.hooks }, backend = false, write = ::write), scope,
    )

    /** Admission only. Frozen closures drain after child close and preserve original queue order. */
    private fun acceptWrite(action: suspend () -> Unit) {
        check(owner.isActive) { "The Settings editor is closed." }
        updates.enqueue(global.captureFailureReporter(), action)
    }

    private suspend fun write(action: suspend () -> Unit) {
        check(owner.isActive) { "The Settings editor is closed." }
        updates.write(action)
    }

    actual override fun close() {
        if (closed) return
        closed = true
        global.dismissOperationFailure()
        environmentSettings.close()
        contextSourceSettings.close()
        sessionTitleSettings.close()
        applicationPreferences.close()
        providersSettings.close()
        mcpSettings.close()
        hookSettings.close()
        frontendErrorHooks.close()
        owner.cancel()
        effectsChannel.close()
        updates.close { mcp.close() }
    }
}
