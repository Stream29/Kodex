package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.contract.createRecentDirectoriesRegistry
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginDependencies
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.createAccessSettingsViewModel
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.rpc.RpcAccessSettingsDataSource
import io.github.stream29.kodex.cli.rpc.RpcCatalogPaginationClient
import io.github.stream29.kodex.cli.rpc.RpcDirectoryPickerBrowser
import io.github.stream29.kodex.cli.rpc.RpcGlobalEditor
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.projectState
import io.github.stream29.kodex.cli.rpc.rpcReconnectNotifications
import io.github.stream29.kodex.cli.rpc.runtimeNewLineKey
import io.github.stream29.kodex.cli.settings.ResourcesTab
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.cli.settings.SettingsSectionId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationTabSelection
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.createOpenAiLoginViewModel
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AccountEmailStatus
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalCoroutinesApi::class)
public actual suspend fun FrontendApplicationContext.openFrontendGlobalDomains(
    global: GlobalBusiness,
    onAccountEmailStatus: (UserContext, AccountEmailStatus?) -> Unit,
    runPasswordChange: (suspend (suspend () -> AccessPasswordChangeResult) -> AccessPasswordChangeResult)?,
    startLogin: suspend (OAuthTarget, CoroutineScope, ResourceScope) -> KodexAuthLoginAttempt,
): FrontendGlobalDomains = openFrontendGlobalDomainsWithWorkspace(
    global = global,
    acpResourceInvalidations = emptyFlow(),
    onAccountEmailStatus = onAccountEmailStatus,
    runPasswordChange = runPasswordChange,
    startLogin = startLogin,
)

/**
 * Opens global frontend domains wired strictly to orthogonal G168 ACP resource invalidations
 * ([acpResourceInvalidations]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun FrontendApplicationContext.openFrontendGlobalDomainsWithWorkspace(
    global: GlobalBusiness,
    acpResourceInvalidations: Flow<Unit>,
    onAccountEmailStatus: (UserContext, AccountEmailStatus?) -> Unit = { _, _ -> },
    runPasswordChange: (suspend (suspend () -> AccessPasswordChangeResult) -> AccessPasswordChangeResult)? = null,
    startLogin: suspend (OAuthTarget, CoroutineScope, ResourceScope) -> KodexAuthLoginAttempt,
): FrontendGlobalDomains {
    val notifications = rpcReconnectNotifications()
    val acpClientInvalidations = acpClientsDemandFlow(application)
        .flatMapLatest { needed ->
            if (needed) acpResourceInvalidations else emptyFlow()
        }
    val captureAcpPageRefresh: (() -> Unit) -> ((List<AcpClientConfig>?) -> Unit)? = { requestRefresh ->
        val popup = application.value?.popup?.value as? ApplicationPopupState.Settings
        if (popup != null && popup.viewModel.navigation.value.isAcpResourcesTab()) {
            popup.viewModel.global.providersSettings.captureAcpMembershipRefresh {
                if (isSameAcpSettingsPopup(application, popup)) {
                    requestRefresh()
                }
            }?.let { deliver ->
                { fetched ->
                    if (isSameAcpSettingsPopup(application, popup)) {
                        deliver(fetched)
                    }
                }
            }
        } else {
            null
        }
    }
    val pagination = RpcCatalogPaginationClient(global)
    val (settings, initialGroupHeads) = coroutineScope {
        val settingsDeferred = async {
            RpcGlobalSettings.open(
                global,
                scope,
                applicationWidth ?: 0,
                notifications,
                reportUnhandledError,
                acpInvalidations = acpClientInvalidations,
                captureAcpPageRefresh = captureAcpPageRefresh,
            )
        }
        val groupHeadsDeferred = async {
            try {
                (pagination.readCatalog(CatalogReadQuery.GroupsOnly) as CatalogReadResult.GroupsOnly).groups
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
        editAccess = {
            createAccessSettingsViewModel(
                RpcAccessSettingsDataSource({ global }, runPasswordChange),
                scope,
                accessBackendUrl,
                onAccountEmailStatus,
            )
        },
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
        recentDirectories = recentDirectories,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun acpClientsDemandFlow(
    application: StateFlow<ApplicationViewModel?>,
): Flow<Boolean> = application
    .flatMapLatest { root ->
        if (root == null) {
            flowOf(false)
        } else {
            root.popup.flatMapLatest { popup ->
                when (popup) {
                    ApplicationPopupState.Closed -> root.navigation.map { nav ->
                        nav.selection == ApplicationTabSelection.NewSession
                    }
                    is ApplicationPopupState.Settings -> popup.viewModel.navigation.map { nav ->
                        nav.section == SettingsSectionId.SharedSettings || nav.isAcpResourcesTab()
                    }
                    else -> flowOf(false)
                }
            }
        }
    }
    .distinctUntilChanged()

private fun SettingsNavState.isAcpResourcesTab(): Boolean =
    section == SettingsSectionId.Resources && resourcesTab == ResourcesTab.Acp

private fun isSameAcpSettingsPopup(
    application: StateFlow<ApplicationViewModel?>,
    expected: ApplicationPopupState.Settings,
): Boolean {
    val current = application.value?.popup?.value as? ApplicationPopupState.Settings ?: return false
    return current === expected && current.viewModel.navigation.value.isAcpResourcesTab()
}
