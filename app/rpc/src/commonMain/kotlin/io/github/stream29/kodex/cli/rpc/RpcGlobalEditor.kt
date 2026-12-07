@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.accountusage.*
import io.github.stream29.kodex.app.applicationpreferences.*
import io.github.stream29.kodex.app.authenticationsettings.*
import io.github.stream29.kodex.app.contextsourcesettings.*
import io.github.stream29.kodex.app.environmentsettings.*
import io.github.stream29.kodex.app.hooksettings.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.modelcatalog.*
import io.github.stream29.kodex.app.sessiontitlesettings.*
import io.github.stream29.kodex.app.settings.SettingsUpdateQueue
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.usagereset.contract.*
import io.github.stream29.kodex.app.usagereset.createUsageResetViewModel
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

public actual class RpcGlobalEditor internal constructor(
    private val global: RpcGlobalSettings,
    private val rpc: GlobalRpc,
    applicationScope: CoroutineScope,
    launchBaseDirectory: String,
    startLogin: suspend (OAuthTarget, CoroutineScope) -> KodexAuthLoginAttempt,
) : GlobalSettingsViewModel {
    public actual constructor(
        global: RpcGlobalSettings,
        rpc: GlobalRpc,
        applicationScope: CoroutineScope,
        launchBaseDirectory: String,
        oauthRpc: () -> GlobalRpc,
    ) : this(global, rpc, applicationScope, launchBaseDirectory, { target, scope ->
        startRpcOAuth(oauthRpc(), target, scope)
    })

    private val owner = Job(applicationScope.coroutineContext[Job])
    private val scope: CoroutineScope = CoroutineScope(applicationScope.coroutineContext + owner)
    private val updates = SettingsUpdateQueue(applicationScope, defaultReportError = global::reportOperationFailure)
    private val writes = RpcConfigurationWrites(global, ::acceptWrite)
    private val mcp: RpcMcpSettings = RpcMcpSettings(global, rpc, applicationScope)
    private val effectsChannel = Channel<GlobalSettingsEffect>(Channel.BUFFERED)
    private var closed = false
    actual override val effects: Flow<GlobalSettingsEffect> = effectsChannel.receiveAsFlow()
    actual override val operationFailure: StateFlow<Boolean> = global.operationFailure
    actual override fun dismissOperationFailure() { global.dismissOperationFailure() }

    actual override val environmentSettings: EnvironmentSettingsViewModel = createEnvironmentSettingsViewModel(
        object : EnvironmentSettingsDependencies {
            override val environments = global.environments
            override val operationFailure = global.operationFailure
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
            override fun reportFailure(failure: Throwable) { global.reportOperationFailure(failure) }
            override fun dismissFailure() { global.dismissOperationFailure() }
        },
        scope,
    )
    actual override val contextSourceSettings: ContextSourceSettingsViewModel = createContextSourceSettingsViewModel(
        RpcContextSourceSettingsDependencies(
            global,
            global.settings.projectState { it.contextSources },
            writes,
            RpcContextSourcePathPolicy(rpc, launchBaseDirectory),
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
    actual override val usageReset: UsageResetViewModel = createUsageResetViewModel(
        object : UsageResetDependencies {
            override val usage = global.usage
            override suspend fun consume(creditId: String): CodexRateLimitResetOutcome = rpc.consumeUsageReset(creditId)
            override suspend fun refreshUsage() { rpc.refreshAccountUsage() }
        }, scope,
    )
    actual override val authenticationSettings: AuthenticationSettingsViewModel = createAuthenticationSettingsViewModel(
        object : AuthenticationSettingsDependencies {
            override val activeCredentialId = global.settings.projectState { it.activeCredentialId }
            override val credentials = global.credentials
            override val authentication = global.authentication
            override val operationFailure = global.operationFailure
            override fun selectCredential(credentialId: String?): Boolean {
                usageReset.dismiss()
                return writes.edit(global.settings.value.activeCredentialId, { it.activeCredentialId }) {
                    it.copy(activeCredentialId = credentialId)
                }
            }
            override suspend fun renameCredential(id: String, label: String): CloudOpenAiCredentialSummary =
                rpc.renameOpenAiCredential(id, label)
            override suspend fun remove(credentialId: String) { rpc.removeAuthentication(credentialId) }
            override fun openLogin(target: OpenAiOAuthTarget) {
                if (!owner.isActive) return
                // Preserve the old buffered intent. The host captures target when it creates Login.
                scope.launch { effectsChannel.send(GlobalSettingsEffect.OpenLogin(target)) }
            }
            override fun reportFailure(failure: Throwable) { global.reportOperationFailure(failure) }
            override fun dismissFailure() { global.dismissOperationFailure() }
        }, scope,
    )
    actual override val accountUsage: AccountUsageViewModel = createAccountUsageViewModel(
        object : AccountUsageDependencies {
            override val usage = global.usage
            override val operationFailure = global.operationFailure
            override suspend fun refresh() { rpc.refreshAccountUsage() }
            override fun requestReset() { usageReset.show() }
            override fun reportFailure(failure: Throwable) { global.reportOperationFailure(failure) }
            override fun dismissFailure() { global.dismissOperationFailure() }
        }, scope,
    )
    actual override val modelCatalog: ModelCatalogSettingsViewModel = createModelCatalogSettingsViewModel(
        object : ModelCatalogSettingsDependencies {
            override suspend fun getStatus() = rpc.getModelCatalogStatus()
            override suspend fun refresh() = rpc.refreshModelCatalog()
            override fun reportFailure(failure: Throwable) { global.reportOperationFailure(failure) }
            override fun dismissFailure() { global.dismissOperationFailure() }
        }, scope,
    )
    actual override val mcpSettings: McpSettingsViewModel = createMcpSettingsViewModel(
        RpcMcpSettingsDependencies(global, startLogin, mcp, ::acceptWrite), scope,
    )
    actual override val hookSettings: HookSettingsViewModel = createHookSettingsViewModel(
        RpcHookSettingsDependencies(global, global.settings.projectState { it.hooks }, backend = true, accept = ::acceptWrite), scope,
    )
    actual override val frontendErrorHooks: HookSettingsViewModel = createHookSettingsViewModel(
        RpcHookSettingsDependencies(global, global.frontend.settings.projectState { it.hooks }, backend = false, accept = ::acceptWrite), scope,
    )

    /** Admission only. Frozen closures drain after child close and preserve original queue order. */
    private fun acceptWrite(action: suspend () -> Unit): Boolean {
        if (!owner.isActive) return false
        return updates.submit { action(); global.dismissOperationFailure() }
    }

    actual override fun close() {
        if (closed) return
        closed = true
        environmentSettings.close()
        contextSourceSettings.close()
        sessionTitleSettings.close()
        applicationPreferences.close()
        authenticationSettings.close()
        accountUsage.close()
        modelCatalog.close()
        usageReset.close()
        mcpSettings.close()
        hookSettings.close()
        frontendErrorHooks.close()
        owner.cancel()
        effectsChannel.close()
        updates.close { mcp.close() }
    }
}
