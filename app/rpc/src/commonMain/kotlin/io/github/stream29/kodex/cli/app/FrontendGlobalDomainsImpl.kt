package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginDependencies
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.createAccessSettingsViewModel
import io.github.stream29.kodex.app.settings.createOpenAiLoginViewModel
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.cli.rpc.RpcAccessSettingsDataSource
import io.github.stream29.kodex.cli.rpc.RpcDirectoryPickerBrowser
import io.github.stream29.kodex.cli.rpc.RpcGlobalEditor
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.projectState
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope

public actual suspend fun FrontendApplicationContext.openFrontendGlobalDomains(
    global: GlobalBusiness,
    startLogin: suspend (OAuthTarget, CoroutineScope) -> KodexAuthLoginAttempt,
): FrontendGlobalDomains {
    val port = globalBusinessViewPort(global)
    val settings = RpcGlobalSettings.open(port, scope, applicationWidth ?: 0)
    onClose { settings.close() }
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
    val recent = if (onlineIds.isEmpty()) null else try {
        global.listSessionGroups().filter { it.environmentId in onlineIds }
            .maxByOrNull { it.latestUpdatedAt?.toEpochMilliseconds() ?: Long.MIN_VALUE }?.environmentId
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    return FrontendGlobalDomains(
        global = global,
        settings = settings,
        directoryPicker = { path, environmentId ->
            val normalized = environmentId.trim()
            val env = settings.environments.value.firstOrNull { it.environmentId.value == normalized }
            val label = env?.displayName?.takeIf(String::isNotBlank)
                ?: env?.hostname?.takeIf(String::isNotBlank)
                ?: normalized.takeIf(String::isNotBlank)
            val deps = object : DirectoryPickerDependencies {
                override val browser = RpcDirectoryPickerBrowser(port, path, normalized)
            }
            createDirectoryPickerViewModel(path, deps, scope, normalized, label)
        },
        editSettings = { RpcGlobalEditor(settings, port, scope, workingDirectory, startLogin) },
        editAccess = { createAccessSettingsViewModel(RpcAccessSettingsDataSource { port }, scope, accessBackendUrl) },
        login = OpenAiLoginViewModelFactory {
            val target = OAuthTarget.OpenAi(settings.settings.value.authSource)
            createOpenAiLoginViewModel(OpenAiLoginDependencies { startLogin(target, scope) }, scope)
        },
        newLineKey = settings.frontend.settings.projectState { it.newLineKey },
        sidebarSettings = createSidebarSettingsViewModel(settings, scope, applicationWidth != null),
        recentEnvironment = recent.orEmpty(),
        catalog = { openEntry, renameEntry ->
            object : ApplicationSessionCatalog {
                override val environments = settings.environments
                override fun getSessionGroupsNonceFlow() = global.getSessionGroupsNonceFlow()
                override suspend fun listSessionGroups() = global.listSessionGroups()
                override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String) =
                    global.getSessionGroupNonceFlow(cwd, environmentId)
                override suspend fun listSessionsInGroup(cwd: String?, includeArchived: Boolean, limit: Int?, environmentId: String) =
                    global.listSessionsInGroup(cwd, includeArchived, limit, environmentId)
                override suspend fun isCurrentRoot(entry: SessionCatalogEntry) = global.isRootAgent(entry.rootAgentId)
                override suspend fun open(entry: SessionCatalogEntry) = openEntry(entry)
                override suspend fun rename(entry: SessionCatalogEntry, name: String) = renameEntry(entry, name)
            }
        },
    )
}
