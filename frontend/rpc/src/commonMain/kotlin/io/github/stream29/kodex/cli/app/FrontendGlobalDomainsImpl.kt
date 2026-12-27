package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.contract.createRecentDirectoriesRegistry
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.cli.rpc.RpcCatalogInvalidations
import io.github.stream29.kodex.cli.rpc.RpcCatalogReads
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginDependencies
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.createAccessSettingsViewModel
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.createOpenAiLoginViewModel
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.rpc.RpcAccessSettingsDataSource
import io.github.stream29.kodex.cli.rpc.RpcDirectoryPickerBrowser
import io.github.stream29.kodex.cli.rpc.RpcGlobalEditor
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.projectState
import io.github.stream29.kodex.cli.rpc.rpcReconnectNotifications
import io.github.stream29.kodex.cli.rpc.runtimeNewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.identity.ResourceScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

public actual suspend fun FrontendApplicationContext.openFrontendGlobalDomains(
    global: GlobalBusiness,
    startLogin: suspend (OAuthTarget, CoroutineScope, ResourceScope) -> KodexAuthLoginAttempt,
): FrontendGlobalDomains {
    val notifications = rpcReconnectNotifications()
    val (settings, initialGroupHeads) = coroutineScope {
        val settingsDeferred = async {
            RpcGlobalSettings.open(global, scope, applicationWidth ?: 0, notifications, reportUnhandledError)
        }
        val groupHeadsDeferred = async {
            try {
                (global.readCatalog(CatalogReadQuery.GroupsOnly) as CatalogReadResult.GroupsOnly).groups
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
    val invalidations = RpcCatalogInvalidations(scope, global, notifications)
    val reads = RpcCatalogReads(global, settings.environments, invalidations)
    val accessBackendUrl = backendUrl?.let { url ->
        try {
            validateBackendEndpoint(url).httpBaseUrl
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
    val recentDirectories = createRecentDirectoriesRegistry(
        initialByEnvironment = initialWorkspaceSeed?.recentDirectories.orEmpty(),
    )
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
            createDirectoryPickerViewModel(path, deps, scope, normalized, label, recentDirectories)
        },
        editSettings = { RpcGlobalEditor(settings, global, scope, startLogin) },
        editAccess = { createAccessSettingsViewModel(RpcAccessSettingsDataSource { global }, scope, accessBackendUrl) },
        login = OpenAiLoginViewModelFactory { target, resourceScope ->
            createOpenAiLoginViewModel(
                OpenAiLoginDependencies { startLogin(OAuthTarget.OpenAi(target), scope, resourceScope) }, scope,
            )
        },
        newLineKey = settings.sharedSnapshots.projectState { it.runtimeNewLineKey },
        sidebarSettings = createSidebarSettingsViewModel(
            settings,
            scope,
            applicationWidth != null,
            initialSidebarSeed,
        ),
        recentEnvironment = recent.orEmpty(),
        catalogChanges = reads.unifiedSessionCatalogNonce(),
        sessionGroups = reads,
        recentDirectories = recentDirectories,
        catalogInvalidations = invalidations,
        tabInvalidations = invalidations.observeTabs(),
    )
}
