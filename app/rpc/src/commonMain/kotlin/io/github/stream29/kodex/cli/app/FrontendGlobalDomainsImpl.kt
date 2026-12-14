package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.cli.rpc.RpcCatalogReads
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginDependencies
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.createAccessSettingsViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.settings.createOpenAiLoginViewModel
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.rpc.RpcAccessSettingsDataSource
import io.github.stream29.kodex.cli.rpc.RpcDirectoryPickerBrowser
import io.github.stream29.kodex.cli.rpc.RpcGlobalEditor
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.projectState
import io.github.stream29.kodex.cli.rpc.rpcReconnectNotifications
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

public actual suspend fun FrontendApplicationContext.openFrontendGlobalDomains(
    global: GlobalBusiness,
    startLogin: suspend (OAuthTarget, CoroutineScope) -> KodexAuthLoginAttempt,
): FrontendGlobalDomains {
    val notifications = rpcReconnectNotifications()
    val (settings, initialGroupHeads) = coroutineScope {
        val settingsDeferred = async {
            RpcGlobalSettings.open(global, scope, applicationWidth ?: 0, notifications)
        }
        val groupHeadsDeferred = async {
            try {
                global.listSessionGroupHeads()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        val opened = settingsDeferred.await()
        onClose { opened.close() }
        opened to groupHeadsDeferred.await()
    }
    val reads = RpcCatalogReads(scope, global, settings.environments, notifications, initialGroupHeads)
    val accessBackendUrl = backendUrl?.let { url ->
        try {
            validateRemoteBackendUrl(url, allowInsecureLoopback = true)
            parseNormalizedBackendEndpoint(url).httpBaseUrl
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    val onlineIds = settings.environments.value.filter { it.status == EnvironmentStatus.Online }
        .mapTo(mutableSetOf()) { it.environmentId.value }
    val recent = if (onlineIds.isEmpty()) null else initialGroupHeads
        ?.filter { it.environmentId in onlineIds }
        ?.maxByOrNull { group ->
            group.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()?.toEpochMilliseconds()
                ?: Long.MIN_VALUE
        }?.environmentId
    return FrontendGlobalDomains(
        global = global,
        settings = settings,
        directoryPicker = { path, environmentId ->
            val normalized = environmentId.trim()
            val env = settings.environments.value.firstOrNull { it.environmentId.value == normalized }
            val label = env?.displayName?.takeIf(String::isNotBlank)
                ?: env?.hostname?.takeIf(String::isNotBlank)
            val deps = object : DirectoryPickerDependencies {
                override val browser = RpcDirectoryPickerBrowser(global, path, normalized)
            }
            createDirectoryPickerViewModel(path, deps, scope, normalized, label)
        },
        editSettings = { RpcGlobalEditor(settings, global, scope, workingDirectory, startLogin) },
        editAccess = { createAccessSettingsViewModel(RpcAccessSettingsDataSource { global }, scope, accessBackendUrl) },
        login = OpenAiLoginViewModelFactory { target ->
            createOpenAiLoginViewModel(OpenAiLoginDependencies { startLogin(OAuthTarget.OpenAi(target), scope) }, scope)
        },
        newLineKey = settings.frontend.settings.projectState { it.newLineKey },
        sidebarSettings = createSidebarSettingsViewModel(settings, scope, applicationWidth != null),
        recentEnvironment = recent.orEmpty(),
        catalogChanges = reads.unifiedSessionCatalogNonce(),
        catalog = { openEntry, renameEntry -> rpcApplicationSessionCatalog(global, reads, openEntry, renameEntry) },
    )
}

internal fun rpcApplicationSessionCatalog(
    global: GlobalBusiness,
    reads: SessionGroupReads,
    openEntry: suspend (AgentId, String?, String, SessionLifecycle?, Boolean) -> PersistedSessionViewModel,
    renameEntry: suspend (AgentId, String) -> Unit,
): ApplicationSessionCatalog = object : ApplicationSessionCatalog, SessionGroupReads by reads {
    override suspend fun isCurrentRoot(id: AgentId) = global.isRootAgent(id)
    override suspend fun open(id: AgentId, name: String?, environmentId: String) =
        openEntry(id, name, environmentId, null, false)
    override suspend fun open(
        id: AgentId,
        name: String?,
        environmentId: String,
        lifecycle: SessionLifecycle?,
        hasError: Boolean,
    ) = openEntry(id, name, environmentId, lifecycle, hasError)
    override suspend fun rename(id: AgentId, name: String) = renameEntry(id, name)
}
