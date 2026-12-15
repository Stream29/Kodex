@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpUsageEligibility
import io.github.stream29.kodex.acp.contract.classifyAcpUsageEligibility
import io.github.stream29.kodex.agentcontext.contract.ContextPathComparison
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import kotlinx.datetime.TimeZone
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.normalizePathForPlatform
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import io.github.stream29.kodex.utils.shellclient.ShellName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal class FakeGlobalBackend(
    defaults: BackendSettings,
    private val models: List<ModelInfo>,
    private val home: Path?,
) {
    internal val backendSettings = MutableStateFlow(defaults)
    internal val acpClientsFlow = MutableStateFlow<List<AcpClientConfig>>(emptyList())
    internal val environmentsFlow = MutableStateFlow(
        listOf(
            EnvironmentDescriptor(
                EnvironmentId(FakeDaemonId), "Fixture daemon", OsPlatform.Linux, "fixture",
                EnvironmentCapabilities(), EnvironmentStatus.Online, ConnectionGeneration(1),
            ),
        ),
    )
    private val providersFlow = MutableStateFlow(
        listOf(
            ProviderSummary(
                id = "fixture-provider",
                label = "Fixture Provider",
                protocol = ProviderProtocol.CodexApi,
                capabilities = setOf(ProviderCapability.Llm),
                compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
                baseUrl = "https://fixture.invalid/v1",
                apiKeyMasked = "sk-...0000",
                updatedAt = Clock.System.now(),
            ),
        ),
    )

    private val frontendSettings = MutableStateFlow(CliFrontendSettings())
    private val mcpServers = MutableStateFlow<List<McpManagedServerState>>(emptyList())
    private val providerUsage = MutableStateFlow<SettingsAccountUsageState>(SettingsAccountUsageState.Unavailable)
    private val workspaceEntries = MutableStateFlow<Map<Pair<String, String>, WorkspaceEntriesResult>>(emptyMap())
    private val workspaceFiles = MutableStateFlow<Map<Pair<String, String>, WorkspaceFileReadResult>>(emptyMap())
    private val shellCatalogs = MutableStateFlow<Map<EnvironmentId, EnvironmentShellCatalog>>(emptyMap())
    private val registryMutex = Mutex()
    private var nextProviderSeq = 1
    private var nextAcpClientSeq = 1

    fun upsertEnvironment(descriptor: EnvironmentDescriptor) {
        environmentsFlow.update { current -> current.filterNot { it.environmentId == descriptor.environmentId } + descriptor }
    }

    fun seedWorkspaceEntries(environmentId: String, result: WorkspaceEntriesResult) {
        workspaceEntries.update { it + ((environmentId to result.directory) to result) }
    }

    fun seedWorkspaceFile(environmentId: String, result: WorkspaceFileReadResult) {
        workspaceFiles.update { it + ((environmentId to result.canonicalPath) to result) }
    }

    // The seeded fixture does lexical lookup only; it never consults the host filesystem.
    private fun workspaceTarget(environmentId: String, path: String, workingDirectory: String?): Pair<String, String> {
        val environment = environmentsFlow.value.firstOrNull {
            it.environmentId.value == environmentId && it.status == EnvironmentStatus.Online
        } ?: rejectFakeRoute(BusinessErrorCode.UNAVAILABLE)
        val base = workingDirectory ?: home?.toString() ?: "~"
        val resolved = try {
            val normalized = normalizePathForPlatform(path, environment.osPlatform)
            val absolute = normalized.startsWith('/') || environment.osPlatform == OsPlatform.Windows &&
                (normalized.startsWith('\\') || normalized.getOrNull(1) == ':')
            val separator = if (environment.osPlatform == OsPlatform.Windows) '\\' else '/'
            when {
                absolute -> normalized
                normalized == "~" || normalized.startsWith("~$separator") ->
                    home?.let { normalizePathForPlatform("$it${normalized.drop(1)}", environment.osPlatform) }
                        ?: normalized
                else -> normalizePathForPlatform("$base$separator$normalized", environment.osPlatform)
            }
        } catch (_: IllegalArgumentException) {
            rejectFakeRoute(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
        }
        return environmentId to resolved
    }

    private fun activeEnvironmentOrReject(environmentId: EnvironmentId): EnvironmentDescriptor =
        environmentsFlow.value.firstOrNull { it.environmentId == environmentId && it.status != EnvironmentStatus.Revoked }
            ?: rejectFakeRoute(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)

    private fun defaultFakeCatalog(env: EnvironmentDescriptor): EnvironmentShellCatalog {
        val builtIn = when (env.osPlatform) {
            OsPlatform.Windows -> listOf(
                EnvironmentShellDescriptor(
                    name = "pwsh",
                    kind = ShellKind.PowerShell,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "pwsh.exe"),
                    version = "7.4.0",
                    isDefault = true,
                ),
                EnvironmentShellDescriptor(
                    name = "cmd",
                    kind = ShellKind.Cmd,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "cmd.exe"),
                    version = "10.0",
                ),
            )
            OsPlatform.Macos -> listOf(
                EnvironmentShellDescriptor(
                    name = "zsh",
                    kind = ShellKind.Zsh,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/zsh"),
                    version = "5.9",
                    isDefault = true,
                ),
                EnvironmentShellDescriptor(
                    name = "bash",
                    kind = ShellKind.Bash,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/bash"),
                    version = "3.2",
                ),
            )
            OsPlatform.Linux -> listOf(
                EnvironmentShellDescriptor(
                    name = "bash",
                    kind = ShellKind.Bash,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/bash"),
                    version = "5.2",
                    isDefault = true,
                ),
                EnvironmentShellDescriptor(
                    name = "sh",
                    kind = ShellKind.Sh,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/sh"),
                    version = "ok",
                ),
            )
        }
        val hostDefault = builtIn.firstOrNull()?.name
        return EnvironmentShellCatalog(
            environmentId = env.environmentId,
            osPlatform = env.osPlatform,
            defaultShell = hostDefault,
            hostDefaultShell = hostDefault,
            defaultShellOverride = null,
            shells = builtIn,
        )
    }

    private fun projectFakeCatalog(catalog: EnvironmentShellCatalog): EnvironmentShellCatalog {
        val effectiveDefault = catalog.defaultShellOverride
            ?: catalog.hostDefaultShell?.takeIf { host -> catalog.shells.any { it.name == host && it.available } }
            ?: catalog.shells.firstOrNull { it.source == EnvironmentShellSource.AutoDetected && it.available }?.name
        val auto = catalog.shells.filter { it.source == EnvironmentShellSource.AutoDetected }
        val registered = catalog.shells.filter { it.source == EnvironmentShellSource.Registered }.sortedBy { it.name }
        return catalog.copy(
            defaultShell = effectiveDefault,
            shells = (auto + registered).map { it.copy(isDefault = it.name == effectiveDefault) },
        )
    }

    private suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog = registryMutex.withLock {
        val env = activeEnvironmentOrReject(environmentId)
        val existing = shellCatalogs.value[environmentId] ?: defaultFakeCatalog(env).also { created ->
            shellCatalogs.update { it + (environmentId to created) }
        }
        projectFakeCatalog(existing)
    }

    private suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog = registryMutex.withLock {
        val env = activeEnvironmentOrReject(request.environmentId)
        val current = shellCatalogs.value[request.environmentId] ?: defaultFakeCatalog(env)
        try { ShellName(request.name) } catch (_: IllegalArgumentException) {
            rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
        }
        val existing = current.shells.firstOrNull { it.name == request.name }
        if (existing?.source == EnvironmentShellSource.AutoDetected) {
            rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
        }
        when (request.mode) {
            UpsertEnvironmentShellMode.CreateOnly -> if (existing != null) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            UpsertEnvironmentShellMode.UpdateOnly -> if (existing == null) rejectFakeRoute(BusinessErrorCode.SHELL_NOT_REGISTERED)
        }
        when (val spec = request.spec) {
            is ShellLaunchSpec.Direct -> if (spec.executable.isBlank()) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            is ShellLaunchSpec.Derived -> {
                if (spec.script.isBlank()) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
                val base = current.shells.firstOrNull { it.name == spec.base }
                    ?: rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
                if (base.kind == ShellKind.Python && request.kind != ShellKind.Python) {
                    rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
                }
            }
        }
        val descriptor = EnvironmentShellDescriptor(
            name = request.name,
            kind = request.kind,
            source = EnvironmentShellSource.Registered,
            spec = request.spec,
            description = request.description,
        )
        val updated = projectFakeCatalog(
            current.copy(shells = current.shells.filterNot { it.name == request.name } + descriptor),
        )
        shellCatalogs.update { it + (request.environmentId to updated) }
        updated
    }

    private suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog = registryMutex.withLock {
        val env = activeEnvironmentOrReject(request.environmentId)
        val current = shellCatalogs.value[request.environmentId] ?: defaultFakeCatalog(env)
        val target = current.shells.firstOrNull { it.name == request.name }
            ?: rejectFakeRoute(BusinessErrorCode.SHELL_NOT_REGISTERED)
        if (target.source == EnvironmentShellSource.AutoDetected) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
        if (current.shells.any { (it.spec as? ShellLaunchSpec.Derived)?.base == request.name }) {
            rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
        }
        val nextOverride = if (current.defaultShellOverride == request.name) null else current.defaultShellOverride
        val updated = projectFakeCatalog(
            current.copy(
                defaultShellOverride = nextOverride,
                shells = current.shells.filterNot { it.name == request.name },
            ),
        )
        shellCatalogs.update { it + (request.environmentId to updated) }
        updated
    }

    private suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog = registryMutex.withLock {
        val env = activeEnvironmentOrReject(request.environmentId)
        val current = shellCatalogs.value[request.environmentId] ?: defaultFakeCatalog(env)
        val targetName = request.name
        if (targetName != null) {
            val target = current.shells.firstOrNull { it.name == targetName }
                ?: rejectFakeRoute(BusinessErrorCode.SHELL_NOT_REGISTERED)
            if (!target.available) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
        }
        val updated = projectFakeCatalog(current.copy(defaultShellOverride = targetName))
        shellCatalogs.update { it + (request.environmentId to updated) }
        updated
    }

    private suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog = registryMutex.withLock {
        val env = activeEnvironmentOrReject(environmentId)
        if (env.status != EnvironmentStatus.Online) rejectFakeRoute(BusinessErrorCode.UNAVAILABLE)
        val existing = shellCatalogs.value[environmentId] ?: defaultFakeCatalog(env)
        val updated = projectFakeCatalog(existing)
        shellCatalogs.update { it + (environmentId to updated) }
        updated
    }

    fun registerGlobalRoutes(routes: FakeBusinessRoutes, kernel: FakeAgentBackend) = with(routes) {
        kernel.responsesCatalogs = { providerCatalogs(providersFlow.value) }
        kernel.defaultResponsesProviderId = {
            providersFlow.value.firstOrNull { ProviderCapability.Llm in it.capabilities }?.id
        }

        unary(G.listDeviceTokens) { _, _ -> emptyList() }
        unary(G.createDeviceToken) { _, _ -> rejectFakeRoute(BusinessErrorCode.UNAVAILABLE) }
        unary(G.revokeDeviceToken) { _, _ -> false }
        unary(G.listPasskeys) { _, _ -> emptyList() }
        unary(G.deletePasskey) { _, _ -> false }
        unary(G.changeAccessPassword) { _, _ -> AccessPasswordChangeResult.Uninitialized }
        unary(G.logoutAllBrowserSessions) { _, _ -> }
        unary(G.reportFrontendError) { _, _ -> FrontendErrorAdmission.Admitted }

        unary(G.validateDirectory) { _, query -> validateDirectory(query) }
        unary(G.listDirectories) { _, query -> listDirectories(query) }
        unary(G.listWorkspaceEntries) { _, query ->
            val result = workspaceEntries.value[workspaceTarget(query.environmentId, query.directory, query.workingDirectory)]
                ?: rejectFakeRoute(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
            val cap = query.maxEntries.coerceIn(1, 2000)
            result.copy(entries = result.entries.take(cap), truncated = result.truncated || result.entries.size > cap)
        }
        unary(G.readWorkspaceFile) { _, query ->
            val result = workspaceFiles.value[workspaceTarget(query.environmentId, query.path, query.workingDirectory)]
                ?: rejectFakeRoute(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
            if (query.maxBytes <= 0) rejectFakeRoute(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
            if (result.sizeBytes <= query.maxBytes) result else result.copy(
                kind = WorkspaceFileKind.TooLarge, textContent = null, dataBase64 = null,
                imageWidth = null, imageHeight = null, reason = "Fixture preview exceeds the requested byte limit.",
                contentSha256 = null,
            )
        }
        unary(G.openWorkspaceFileLocally) { _, query ->
            if (workspaceTarget(query.environmentId, query.path, query.workingDirectory) !in workspaceFiles.value) {
                rejectFakeRoute(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
            }
            WorkspaceFileOpenLocalResult(started = false, message = "The test fixture does not launch a desktop application.")
        }
        unary(G.evaluateContextPaths) { _, query ->
            ContextPathEvaluation.Evaluated(
                candidate = contextPathComparison(query.candidate),
                originalPaths = query.originalPaths.map(::contextPathComparison),
            )
        }

        unary(G.getFrontendSettings) { _, _ -> frontendSettings.value }
        stream(G.getFrontendSettingsFlow) { _, _ -> frontendSettings }
        unary(G.compareAndSetFrontendSettings) { _, b -> frontendSettings.compareAndSet(b.expect, b.update) }
        unary(G.getSettings) { _, _ -> backendSettings.value }
        stream(G.getSettingsFlow) { _, _ -> backendSettings }
        unary(G.compareAndSetSettings) { _, b -> backendSettings.compareAndSet(b.expect, b.update) }

        unary(G.listProviders) { _, _ -> providersFlow.value }
        stream(G.getProvidersFlow) { _, _ -> providersFlow }
        unary(G.upsertApiKeyProvider) { _, b -> upsertApiKeyProvider(b) }
        unary(G.updateProvider) { _, b -> updateProvider(b) }
        unary(G.deleteProvider) { _, b ->
            providersFlow.getAndUpdate { list -> list.filterNot { it.id == b.providerId } }.any { it.id == b.providerId }
        }
        unary(G.testProviderConnection) { _, _ ->
            TestProviderConnectionResult(ok = true, modelCount = models.size, latencyMs = 1L)
        }
        unary(G.getProviderCatalogs) { _, _ -> providerCatalogs(providersFlow.value) }
        stream(G.getProviderCatalogsFlow) { _, _ -> providersFlow.map(::providerCatalogs) }
        unary(G.refreshProviderModelCatalog) { _, b ->
            if (b.providerId.isBlank()) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            ModelCatalogRefreshResult(ModelCatalogRefreshOutcome.Succeeded, builtInCatalogStatus(models.size))
        }
        unary(G.getProviderAccountUsage) { _, _ -> providerUsage.value }
        stream(G.getProviderAccountUsageFlow) { _, _ -> providerUsage }
        unary(G.refreshProviderAccountUsage) { _, _ -> }
        unary(G.consumeProviderUsageReset) { _, _ -> rejectFakeRoute(BusinessErrorCode.UNAVAILABLE) }

        unary(G.listAcpClientConfigs) { _, _ -> acpClientsFlow.value }
        unary(G.upsertAcpClientConfig) { _, b -> upsertAcpClientConfig(b) }
        unary(G.deleteAcpClientConfig) { _, b -> deleteAcpClientConfig(b.id, kernel) }
        unary(G.probeAcpClientConfigOptions) { _, b ->
            registryMutex.withLock {
                acpClientsFlow.value.firstOrNull { it.id == b.id } ?: rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            }
        }
        unary(G.getAcpClientAccountUsage) { p, _ -> fakeUsage(requireAcpClient(p.clientId)) }
        stream(G.getAcpClientAccountUsageFlow) { p, _ ->
            val initial = requireAcpClient(p.clientId)
            val initialKey = Triple(initial.environmentId, initial.command, initial.args)
            acpClientsFlow.transformWhile { clients ->
                val client = clients.firstOrNull { it.id == p.clientId }
                val matches = client != null && Triple(client.environmentId, client.command, client.args) == initialKey
                if (matches) emit(fakeUsage(client))
                matches
            }.distinctUntilChanged()
        }
        unary(G.refreshAcpClientAccountUsage) { p, b ->
            if (b.maxAgeSeconds?.let { it < 0 } == true) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            requireAcpClient(p.clientId)
        }

        unary(G.getEnvironments) { _, _ -> environmentsFlow.value }
        stream(G.getEnvironmentsFlow) { _, _ -> environmentsFlow }
        unary(G.revokeEnvironment) { _, b -> revokeEnvironment(b.environmentId) }
        unary(G.renameEnvironment) { _, b -> renameEnvironment(b.environmentId, b.displayName) }
        unary(G.createEnvironmentConnectCommand) { _, _ -> rejectFakeRoute(BusinessErrorCode.UNAVAILABLE) }
        unary(G.listEnvironmentShells) { p, _ -> listEnvironmentShells(p.environmentId) }
        unary(G.upsertEnvironmentShell) { _, b -> upsertEnvironmentShell(b) }
        unary(G.deleteEnvironmentShell) { _, b -> deleteEnvironmentShell(b) }
        unary(G.setEnvironmentDefaultShell) { _, b -> setEnvironmentDefaultShell(b) }
        unary(G.refreshEnvironmentShells) { p, _ -> refreshEnvironmentShells(p.environmentId) }
        // No terminals are registered in this fixture.
        unary(G.listEnvironmentTerminals) { _, _ -> emptyList() }
        stream(G.listEnvironmentTerminalsFlow) { _, _ -> flow { emit(emptyList()); awaitCancellation() } }
        stream(G.followEnvironmentTerminalOutput) { _, _ -> rejectFakeRoute(BusinessErrorCode.SHELL_NOT_REGISTERED) }
        unary(G.killEnvironmentTerminal) { _, _ -> rejectFakeRoute(BusinessErrorCode.SHELL_NOT_REGISTERED) }

        unary(G.getMcpServers) { _, _ -> mcpServers.value }
        stream(G.getMcpServersFlow) { _, _ -> mcpServers }
        unary(G.setMcpServerEnabled) { _, _ -> rejectFakeRoute(BusinessErrorCode.MCP_SERVER_NOT_FOUND) }
        unary(G.reconnectMcpServer) { _, _ -> }
        unary(G.logoutMcpServer) { _, _ -> }

        unary(G.queryAgentSql) { _, _ ->
            AgentSqlQueryResult(
                elapsedMillis = 0L,
                error = AgentSqlDiagnostic(AgentSqlError.UNAVAILABLE, "Unavailable in fake backend"),
            )
        }
        unary(G.getAgentSqlSchema) { _, _ ->
            AgentSqlSchemaResult(
                relations = emptyList(),
                functions = emptyList(),
                payloadPaths = emptyMap(),
                examples = emptyList(),
            )
        }

        Sessions(kernel).register(routes)
    }

    private fun requireAcpClient(id: String): AcpClientConfig =
        acpClientsFlow.value.firstOrNull { it.id == id } ?: rejectFakeRoute(BusinessErrorCode.ACP_CLIENT_NOT_FOUND)

    private fun fakeUsage(client: AcpClientConfig): AcpAccountUsageState =
        when (val eligibility = classifyAcpUsageEligibility(client.command, client.args)) {
            is AcpUsageEligibility.Unsupported -> AcpAccountUsageState.Unavailable(eligibility.reason)
            AcpUsageEligibility.SupportedAgyCli -> if (client.online) AcpAccountUsageState.Idle
            else AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.EnvironmentOffline)
        }

    private fun contextPathComparison(path: String) = ContextPathComparison(path.trim().takeIf(String::isNotEmpty), false)

    private fun directoryFailure(environmentId: String): DirectoryQueryFailure? =
        when (environmentsFlow.value.firstOrNull { it.environmentId.value == environmentId }?.status) {
            null -> DirectoryQueryFailure.UnknownEnvironment
            EnvironmentStatus.Online -> null
            EnvironmentStatus.Offline -> DirectoryQueryFailure.EnvironmentOffline
            EnvironmentStatus.Revoked -> DirectoryQueryFailure.EnvironmentRevoked
        }

    private fun resolvePath(raw: String, launchBase: String): Path? {
        val candidate = when {
            raw == "~" -> home ?: return null
            raw.startsWith("~/") -> home?.let { Path(it, raw.removePrefix("~/")) } ?: return null
            raw.startsWith("/") -> Path(raw)
            launchBase.isNotBlank() -> Path(Path(launchBase), raw)
            else -> return null
        }
        return runCatching { SystemFileSystem.resolve(candidate) }.getOrElse { candidate }
    }

    internal fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult {
        val envId = query.environmentId ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
        directoryFailure(envId)?.let { return DirectoryValidationResult.Failure(it) }
        val raw = query.path.trim()
        if (raw.isEmpty() || '\u0000' in raw) return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidPath)
        val path = resolvePath(raw, query.launchBaseDirectory)
            ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidPath)
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            return DirectoryValidationResult.Directory(path.toString())
        }
        val parent = path.parent?.takeIf { SystemFileSystem.metadataOrNull(it)?.isDirectory == true }
        return DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, parent?.toString())
    }

    private fun listDirectories(query: DirectoryQuery): DirectoryListResult {
        val envId = query.environmentId ?: return DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
        directoryFailure(envId)?.let { return DirectoryListResult.Failure(it) }
        val path = resolvePath(query.path.trim(), query.launchBaseDirectory)
            ?: return DirectoryListResult.Failure(DirectoryQueryFailure.InvalidPath)
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory != true) {
            return DirectoryListResult.Failure(DirectoryQueryFailure.NotDirectory)
        }
        val children = SystemFileSystem.list(path)
            .filter { SystemFileSystem.metadataOrNull(it)?.isDirectory == true }
            .sortedBy { it.name }
            .map { BackendChildDirectory(it.toString(), it.name) }
        return DirectoryListResult.Directories(path.toString(), path.parent?.toString(), children)
    }

    private fun builtInCatalogStatus(modelCount: Int) = ModelCatalogStatus(ModelCatalogSource.BuiltIn, modelCount = modelCount)

    private fun providerCatalogs(providers: List<ProviderSummary>): List<ProviderCatalogEntry> = providers.map { provider ->
        val availableModels = when {
            ProviderCapability.Llm !in provider.capabilities -> emptyList()
            provider.protocol == ProviderProtocol.DeepSeekResponses -> provider.protocol.responsesProtocol.builtInCatalog
            else -> models
        }
        ProviderCatalogEntry(provider, availableModels, builtInCatalogStatus(availableModels.size))
    }

    private suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary =
        registryMutex.withLock {
            val existing = request.id?.let { id -> providersFlow.value.firstOrNull { it.id == id } }
            if (request.id != null) {
                if (existing == null) rejectFakeRoute(BusinessErrorCode.CREDENTIAL_NOT_FOUND)
                if (existing.protocol != request.protocol) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
                if (existing.generation != request.expectedGeneration) {
                    rejectFakeRoute(BusinessErrorCode.PROVIDER_GENERATION_CONFLICT)
                }
            }
            val id = request.id ?: "fixture-codex-${nextProviderSeq++}"
            val summary = ProviderSummary(
                id = id,
                label = request.label,
                protocol = request.protocol,
                capabilities = request.capabilities,
                compactionStrategy = request.compactionStrategy,
                baseUrl = request.resolvedBaseUrl,
                apiKeyMasked = request.apiKey?.let { "sk-...${it.takeLast(4)}" } ?: existing?.apiKeyMasked,
                imageModel = request.imageModel,
                extraModelIds = request.extraModelIds,
                modelOverrides = request.modelOverrides,
                generation = (existing?.generation?.plus(1L)) ?: 0L,
                updatedAt = Clock.System.now(),
            )
            providersFlow.update { list -> list.filterNot { it.id == id } + summary }
            summary
        }

    private fun updateProvider(request: UpdateProviderRequest): ProviderSummary {
        val current = providersFlow.value.firstOrNull { it.id == request.id }
            ?: rejectFakeRoute(BusinessErrorCode.CREDENTIAL_NOT_FOUND)
        if (current.generation != request.expectedGeneration) {
            rejectFakeRoute(BusinessErrorCode.PROVIDER_GENERATION_CONFLICT)
        }
        return providersFlow.updateAndGet { list ->
            list.map { existing ->
                if (existing.id != request.id) existing
                else existing.copy(
                    label = request.label ?: existing.label,
                    baseUrl = request.baseUrl ?: existing.baseUrl,
                    capabilities = request.capabilities ?: existing.capabilities,
                    compactionStrategy = request.compactionStrategy ?: existing.compactionStrategy,
                    imageModel = when (val patch = request.imageModel) {
                        null -> existing.imageModel
                        else -> patch.value
                    },
                    extraModelIds = request.extraModelIds ?: existing.extraModelIds,
                    modelOverrides = request.modelOverrides ?: existing.modelOverrides,
                    generation = existing.generation + 1L,
                    updatedAt = Clock.System.now(),
                )
            }
        }.firstOrNull { it.id == request.id } ?: rejectFakeRoute(BusinessErrorCode.CREDENTIAL_NOT_FOUND)
    }

    private suspend fun upsertAcpClientConfig(request: BusinessRequests.UpsertAcpClientConfig): AcpClientConfig =
        registryMutex.withLock {
            if (request.name.isBlank() || request.command.isBlank() ||
                '\u0000' in request.command || request.args.any { '\u0000' in it }
            ) {
                rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            }
            val id = request.id?.takeIf(String::isNotBlank) ?: "fixture-acp-${nextAcpClientSeq++}"
            val existing = acpClientsFlow.value.firstOrNull { it.id == id }
            if (existing != null && existing.environmentId != request.environmentId) {
                rejectFakeRoute(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT)
            }
            val env = environmentsFlow.value.firstOrNull {
                it.environmentId.value == request.environmentId && it.status != EnvironmentStatus.Revoked
            } ?: rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            val sameLaunchKey = existing != null &&
                existing.environmentId == request.environmentId &&
                existing.command == request.command &&
                existing.args == request.args
            val config = AcpClientConfig(
                id = id,
                name = request.name.trim(),
                environmentId = request.environmentId,
                environmentName = env.displayName.ifBlank { request.environmentId },
                command = request.command,
                args = request.args.toList(),
                defaults = request.defaults.toMap(),
                cachedConfigOptions = if (sameLaunchKey) existing.cachedConfigOptions.toList() else emptyList(),
                online = env.status == EnvironmentStatus.Online,
                updatedAt = Clock.System.now(),
            )
            acpClientsFlow.update { list -> list.filterNot { it.id == id } + config }
            config
        }

    private suspend fun deleteAcpClientConfig(id: String, kernel: FakeAgentBackend): Boolean =
        registryMutex.withLock {
            if (kernel.hasAcpClientReference(id)) {
                rejectFakeRoute(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT)
            }
            acpClientsFlow.getAndUpdate { list -> list.filterNot { it.id == id } }.any { it.id == id }
        }

    private fun revokeEnvironment(id: EnvironmentId): Boolean = environmentsFlow.getAndUpdate { current ->
        current.map { descriptor ->
            if (descriptor.environmentId == id && descriptor.status != EnvironmentStatus.Revoked) {
                descriptor.copy(status = EnvironmentStatus.Revoked, connectionGeneration = null)
            } else descriptor
        }
    }.any { it.environmentId == id && it.status != EnvironmentStatus.Revoked }

    private fun renameEnvironment(id: EnvironmentId, displayName: String): EnvironmentDescriptor {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty() || trimmed.length > 128) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
        return environmentsFlow.updateAndGet { current ->
            current.map {
                if (it.environmentId == id && it.status != EnvironmentStatus.Revoked) it.copy(displayName = trimmed)
                else it
            }
        }.firstOrNull { it.environmentId == id && it.status != EnvironmentStatus.Revoked }
            ?: rejectFakeRoute(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
    }

    private inner class Sessions(private val kernel: FakeAgentBackend) {
        // The kernel mutex protects schedules together with the session tree.
        private val schedules = linkedMapOf<Long, ScheduleRecord>()
        private val schedulesNonce = MutableStateFlow(0L)
        private var nextScheduleId = 1L

        fun register(routes: FakeBusinessRoutes) = with(routes) {
            kernel.hasSchedules = { agentId -> schedules.values.any { it.agentId == agentId } }
            unary(G.listSessionGroupHeads) { _, _ -> listSessionGroupHeads() }
            unary(G.listUnifiedSessionsInGroup) { _, b -> listUnifiedSessionsInGroup(b) }
            unary(G.listTaskSessions) { _, b ->
                val limit = b.idleLimit ?: 20
                if (limit < 0) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
                val rows = unifiedEntries()
                    .filter { (b.includeArchived || !it.lifecycle.isArchived) && (b.includeScheduled || !it.lifecycle.isScheduled) }
                    .sortedWith(
                        compareBy<UnifiedSessionEntry> { it.taskStatus }
                            .thenByDescending { it.updatedAt }
                            .thenByDescending { it.rootAgentId },
                    )
                var idle = 0
                val page = rows.filter { it.taskStatus != TaskSessionStatus.Idle || idle++ < limit }
                UnifiedTasksSnapshot(page, (idle - limit).coerceAtLeast(0))
            }
            stream(G.unifiedSessionCatalogNonce) { _, _ -> observeSessionCatalog() }
            unary(G.listSubagents) { p, query -> listSubagents(p.agentId, query) }

            unary(G.isRootAgent) { p, _ -> kernel.mutex.withLock { kernel.agents[p.agentId]?.rootAgentId == p.agentId } }
            unary(G.spawnSession) { _, b -> spawnSession(b) }
            unary(G.forkAgentHistory) { p, b -> forkAgent(p.agentId, b) }
            unary(G.deleteSession) { p, _ -> deleteSession(p.rootAgentId) }
            unary(G.archiveSession) { p, _ -> archiveSession(p.rootAgentId) }
            unary(G.unarchiveSession) { p, _ -> unarchiveSession(p.rootAgentId) }

            unary(G.deleteSchedule) { _, b -> deleteSchedule(b.scheduleId) }
            unary(G.listAllSchedules) { _, _ -> listAllSchedules() }
            stream(G.getSchedulesFlow) { _, _ -> observeSessionCatalog().map { listAllSchedules() }.distinctUntilChanged() }
            unary(G.updateSchedule) { _, b -> updateSchedule(b) }
        }

        private fun observeSessionCatalog(): Flow<Long> = flow {
            var nonce = 0L
            combine(kernel.groupsNonce, schedulesNonce, environmentsFlow) { _, _, _ -> Unit }
                .collect { emit(++nonce) }
        }

        private suspend fun sessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> = kernel.mutex.withLock {
            rootEntriesLocked().filter { includeArchived || !it.lifecycle.isArchived }
                .sortedWith(compareByDescending<SessionCatalogEntry> { it.updatedAt }.thenByDescending { it.rootAgentId })
        }

        private suspend fun rootEntriesLocked(): List<SessionCatalogEntry> = kernel.agents.values
            .filter { it.agentId == it.rootAgentId }.map { kernel.catalogEntry(it) }

        private suspend fun listSessionGroups(): List<SessionGroupSummary> = kernel.mutex.withLock {
            rootEntriesLocked().groupBy { it.cwd }.map { (cwd, rows) ->
                SessionGroupSummary(
                    cwd = cwd,
                    latestUpdatedAt = rows.mapNotNull { it.updatedAt }.maxOrNull(),
                    hasRunning = rows.any { it.running },
                    hasUnarchived = rows.any { !it.lifecycle.isArchived },
                )
            }
        }

        private suspend fun listSessionsInGroup(query: BusinessRequests.SessionGroupQuery): SessionGroupPage {
            val cwd = AgentCwd(query.environmentId.trim(), requireNotNull(query.cwd))
            val entries = sessionCatalog(query.includeArchived).filter { it.cwd == cwd }
            val shown = query.limit?.takeIf { it >= 0 }?.let(entries::take) ?: entries
            return SessionGroupPage(cwd, shown, entries.size - shown.size)
        }

        private suspend fun unifiedEntries(): List<UnifiedSessionEntry> = kernel.mutex.withLock { unifiedEntriesLocked() }

        private suspend fun unifiedEntriesLocked(): List<UnifiedSessionEntry> {
            val scheduled = schedules.values.mapTo(hashSetOf()) { it.agentId }
            val online = onlineEnvironmentIds()
            return rootEntriesLocked().map { entry ->
                val agent = kernel.agents.getValue(entry.rootAgentId)
                val acp = entry.providerConfig as? AgentProviderConfig.Acp
                val frontier = agent.storage.currentFrontierKind()
                val ask = agent.storage.hasPendingAsk()
                val wait = frontier.isAwaitPending
                val hasError = frontier.isError
                val lifecycle = SessionLifecycle.fromFacts(agent.archivedAt, entry.rootAgentId in scheduled)
                UnifiedSessionEntry(
                    rootAgentId = entry.rootAgentId,
                    runnerKind = if (acp != null) SessionRunnerKind.Acp else SessionRunnerKind.Responses,
                    name = entry.name,
                    cwd = entry.cwd.path,
                    environmentId = entry.cwd.environmentId,
                    lifecycle = lifecycle,
                    running = entry.running,
                    hasPendingAsk = ask,
                    awaitingEvent = wait,
                    hasError = hasError,
                    environmentOnline = entry.cwd.environmentId in online,
                    createdAt = entry.createdAt,
                    updatedAt = entry.updatedAt,
                    clientConfigId = acp?.clientConfigId,
                )
            }.sortedWith(compareByDescending<UnifiedSessionEntry> { it.updatedAt }.thenByDescending { it.rootAgentId })
        }

        private fun onlineEnvironmentIds(): Set<String> = environmentsFlow.value
            .filter { it.status == EnvironmentStatus.Online }.mapTo(hashSetOf()) { it.environmentId.value }

        private suspend fun listSessionGroupHeads(): List<UnifiedSessionGroupSummary> = unifiedEntries()
            .groupBy { it.environmentId to it.cwd }.map { (key, rows) ->
                val partitions = rows.groupBy { it.lifecycle.kind }.mapValues { (_, matches) ->
                    UnifiedSessionGroupPartition(
                        hasRunning = matches.any { it.running },
                        hasError = matches.any { it.hasError },
                        latestUpdatedAt = matches.mapNotNull { it.updatedAt }.maxOrNull(),
                    )
                }
                UnifiedSessionGroupSummary(
                    environmentId = key.first,
                    cwd = key.second,
                    partitions = partitions,
                )
            }.sortedWith(
                compareByDescending<UnifiedSessionGroupSummary> { summary ->
                    summary.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()
                }.thenBy { it.environmentId }.thenBy { it.cwd },
            )

        private suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
            val env = query.environmentId.trim()
            val limit = query.limit
            if (limit != null && limit < 0) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            val matches = unifiedEntries().filter {
                it.environmentId == env && it.cwd == query.cwd &&
                    (query.includeArchived || !it.lifecycle.isArchived) &&
                    (query.includeScheduled || !it.lifecycle.isScheduled)
            }
            val page = matches.take(limit ?: 5)
            return UnifiedSessionGroupPage(env, page, matches.size - page.size)
        }

        private suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery):
            SubagentsSnapshot = kernel.mutex.withLock {
            val limit = query.idleLimit ?: 20
            if (limit < 0) rejectFakeRoute(BusinessErrorCode.INVALID_REQUEST)
            val selected = kernel.agents[agentId] ?: rejectFakeRoute(BusinessErrorCode.AGENT_NOT_FOUND)
            val online = onlineEnvironmentIds()
            val selectedLifecycle = if (selected.parentAgentId == null) {
                SessionLifecycle.fromFacts(
                    archivedAt = selected.archivedAt,
                    hasSchedule = schedules.values.any { it.agentId == selected.rootAgentId },
                )
            } else {
                null
            }
            suspend fun summary(agent: FakeAgent): SubagentSummary {
                val entry = kernel.catalogEntry(agent)
                val frontier = agent.storage.currentFrontierKind()
                val ask = agent.storage.hasPendingAsk()
                val wait = frontier.isAwaitPending
                val hasError = frontier.isError
                return SubagentSummary(
                    agentId = agent.agentId,
                    parentAgentId = agent.parentAgentId,
                    rootAgentId = agent.rootAgentId,
                    name = entry.name,
                    cwd = entry.cwd,
                    providerConfig = entry.providerConfig,
                    running = entry.running,
                    completionStatus = agent.completionStatus,
                    updatedAt = entry.updatedAt,
                    online = entry.cwd.environmentId in online,
                    createdAt = entry.createdAt,
                    hasPendingAsk = ask,
                    awaitingEvent = wait,
                    hasError = hasError,
                )
            }
            val parent = selected.parentAgentId?.let(kernel.agents::get)?.let { summary(it) }
            if (query.metadataOnly) {
                return@withLock SubagentsSnapshot(
                    children = emptyList(),
                    parent = parent,
                    selected = summary(selected),
                    selectedSessionLifecycle = selectedLifecycle,
                )
            }
            val children = kernel.agents.values.filter {
                it.parentAgentId == agentId && (query.includeCompleted || !it.completed)
            }.map { summary(it) }
                .sortedWith(
                    compareBy<SubagentSummary> { it.status }
                        .thenByDescending { it.updatedAt }
                        .thenByDescending { it.agentId },
                )
            var idle = 0
            val page = children.filter { it.status != TaskSessionStatus.Idle || idle++ < limit }
            SubagentsSnapshot(
                children = page,
                parent = parent,
                hiddenIdleCount = (idle - limit).coerceAtLeast(0),
                selectedSessionLifecycle = selectedLifecycle,
            )
        }

        private suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult = kernel.mutex.withLock {
            val owner = request.source?.let { source ->
                kernel.agents[source.agentId]?.takeIf { it.invocationId == source.invocationId }
                    ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
            }
            val defaults = backendSettings.value.newSession
            val inherited = owner?.storage?.getSettingsAtOrNull(Int.MAX_VALUE)
            val cwd = request.cwd ?: inherited?.cwd ?: AgentCwd(
                defaults.defaultEnvironmentId ?: environmentsFlow.value.singleOrNull { it.status == EnvironmentStatus.Online }
                    ?.environmentId?.value ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRequired),
                home?.toString() ?: "~",
            )
            val rejection = when (directoryFailure(cwd.environmentId)) {
                DirectoryQueryFailure.UnknownEnvironment -> SessionSpawnRejection.UnknownEnvironment
                DirectoryQueryFailure.EnvironmentOffline -> SessionSpawnRejection.EnvironmentOffline
                DirectoryQueryFailure.EnvironmentRevoked -> SessionSpawnRejection.EnvironmentRevoked
                else -> null
            }
            if (rejection != null) return@withLock SessionSpawnResult.Rejected(rejection)
            val provider = kernel.creationProvider(request.providerConfig, inherited?.runner?.providerConfig)
                ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.ProviderUnavailable)
            if (!kernel.providerMatchesEnvironment(provider, cwd)) {
                return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
            }
            val created = kernel.createRootLocked(
                KodexAgentSettings(
                    cwd = cwd,
                    runner = AgentRunnerSettings.fresh(provider),
                    requestUserInputMode = request.requestUserInputMode ?: inherited?.requestUserInputMode
                        ?: defaults.requestUserInputMode,
                ),
                cwd.environmentId,
            )
            SessionSpawnResult.Created(created.rootAgentId, created.invocationId)
        }

        private suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt = kernel.mutex.withLock {
            val root = kernel.agents[rootAgentId]?.takeIf { it.agentId == it.rootAgentId }
                ?: rejectFakeRoute(BusinessErrorCode.SESSION_NOT_FOUND)
            if (schedules.values.any { it.agentId == rootAgentId }) {
                rejectFakeRoute(BusinessErrorCode.SESSION_HAS_SCHEDULES)
            }
            val existing = root.archivedAt
            if (existing != null) {
                SessionArchiveReceipt(rootAgentId, SessionLifecycle.Archived(existing), changed = false)
            } else {
                val now = Clock.System.now()
                root.archivedAt = now
                bumpAgentGroupLocked(root)
                SessionArchiveReceipt(rootAgentId, SessionLifecycle.Archived(now), changed = true)
            }
        }

        private suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt = kernel.mutex.withLock {
            val root = kernel.agents[rootAgentId]?.takeIf { it.agentId == it.rootAgentId }
                ?: rejectFakeRoute(BusinessErrorCode.SESSION_NOT_FOUND)
            val changed = root.archivedAt != null
            root.archivedAt = null
            if (changed) bumpAgentGroupLocked(root)
            val lifecycle = SessionLifecycle.fromFacts(
                archivedAt = null,
                hasSchedule = schedules.values.any { it.agentId == rootAgentId },
            )
            SessionArchiveReceipt(rootAgentId, lifecycle, changed = changed)
        }

        private suspend fun forkAgent(agentId: AgentId, boundary: BusinessRequests.HistoryBoundary?): AgentId {
            val source = kernel.requireAgent(agentId)
            // Use the same lock order as turn mutations that invalidate catalog groups.
            return source.turnMutex.withLock {
                val head = source.storage.currentHead()
                if (boundary != null && head.revertClock.value != boundary.expectedCacheNonce) {
                    rejectFakeRoute(BusinessErrorCode.CACHE_NONCE_MISMATCH)
                }
                if (source.running.value) rejectFakeRoute(BusinessErrorCode.TURN_BUSY)
                val upper = if (boundary == null) {
                    if (head.headIndex < 0) rejectFakeRoute(BusinessErrorCode.FORK_NOT_ALLOWED)
                    head.headIndex
                } else {
                    if (boundary.untilExclusive <= 0 || boundary.untilExclusive - 1 > head.headIndex) {
                        rejectFakeRoute(BusinessErrorCode.INVALID_HISTORY_BOUNDARY)
                    }
                    boundary.untilExclusive - 1
                }
                val commits = source.storage.getFirstCommitsIn(0..upper, expectedRevertClock = head.revertClock)
                val settings = commits.lastOrNull { it.commit is KodexAgentSettings }?.commit as? KodexAgentSettings
                    ?: rejectFakeRoute(if (boundary == null) BusinessErrorCode.FORK_NOT_ALLOWED else BusinessErrorCode.INVALID_HISTORY_BOUNDARY)
                val cwd = settings.cwd
                kernel.mutex.withLock {
                    if (kernel.agents[agentId] !== source) rejectFakeRoute(BusinessErrorCode.AGENT_NOT_FOUND)
                    val id = AgentId(kernel.nextAgentId++)
                    val sourceTitle = kernel.displayNameLocked(source)
                        ?: if (source.parentAgentId == null) "Session $agentId" else "Agent #$agentId"
                    val storage = InMemoryKodexAgentStorage.importCommits(id, commits.map { row ->
                        val commit = row.commit as? KodexAgentSettings
                        if (commit == null) row else row.copy(commit = commit.copy(name = ""))
                    })
                    kernel.agents[id] = FakeAgent(
                        id, id, null, "inv-${id.value}", storage, Clock.System.now(), cwd.environmentId,
                        sessionName = "[fork] $sourceTitle",
                    )
                    kernel.bumpGroupLocked(cwd.environmentId, cwd.path)
                    id
                }
            }
        }

        private suspend fun deleteSession(rootAgentId: AgentId): Boolean {
            val removed = kernel.mutex.withLock {
                val root = kernel.agents[rootAgentId] ?: return false
                if (root.agentId != root.rootAgentId) rejectFakeRoute(BusinessErrorCode.SESSION_NOT_FOUND)
                val tree = kernel.agents.values.filter { it.rootAgentId == rootAgentId }
                if (tree.any { it.agentId != rootAgentId && it.running.value }) {
                    rejectFakeRoute(BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS)
                }
                val ids = tree.mapTo(hashSetOf()) { it.agentId }
                kernel.agents.keys.removeAll(ids)
                if (schedules.values.removeAll { it.agentId in ids }) schedulesNonce.update { it + 1 }
                bumpAgentGroupLocked(root)
                tree
            }
            withContext(NonCancellable) { removed.forEach { kernel.retire(it) } }
            return true
        }

        private suspend fun bumpAgentGroupLocked(agent: FakeAgent) {
            val cwd = agent.storage.getSettingsAtOrNull(Int.MAX_VALUE)?.cwd
            kernel.bumpGroupLocked(cwd?.environmentId ?: agent.environmentId, cwd?.path)
        }

        private suspend fun createSchedule(agentId: AgentId, request: BusinessRequests.CreateSchedule): ScheduleRecord =
            kernel.mutex.withLock {
                val agent = kernel.agents[agentId] ?: rejectFakeRoute(BusinessErrorCode.AGENT_NOT_FOUND)
                if (agent.parentAgentId != null) rejectFakeRoute(BusinessErrorCode.INVALID_SCHEDULE)
                val now = Clock.System.now()
                val (triggerAt, cron) = resolveTrigger(request.trigger, now)
                val record = ScheduleRecord(
                    scheduleId = nextScheduleId++,
                    agentId = agentId,
                    triggerAt = triggerAt,
                    cron = cron,
                    description = request.description,
                    createdAt = now,
                )
                if (agent.archivedAt != null) {
                    agent.archivedAt = null
                    bumpAgentGroupLocked(agent)
                }
                schedules[record.scheduleId] = record
                schedulesNonce.update { it + 1 }
                record
            }

        private fun resolveTrigger(trigger: ScheduleTriggerSpec, now: Instant): Pair<Instant, String?> = try {
            when (trigger) {
                is ScheduleTriggerSpec.At -> trigger.triggerAt to null
                is ScheduleTriggerSpec.DelaySeconds -> (now + trigger.seconds.seconds) to null
                is ScheduleTriggerSpec.Cron ->
                    nextCronTriggerAt(CronExpression(trigger.expression), now, TimeZone.UTC) to trigger.expression
            }
        } catch (_: IllegalArgumentException) {
            rejectFakeRoute(BusinessErrorCode.INVALID_SCHEDULE)
        }

        private suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> = kernel.mutex.withLock {
            if (kernel.agents[agentId]?.parentAgentId != null) rejectFakeRoute(BusinessErrorCode.INVALID_SCHEDULE)
            schedules.values.filter { it.agentId == agentId }.sortedBy { it.triggerAt }
        }

        private suspend fun deleteSchedule(scheduleId: Long): Boolean = kernel.mutex.withLock {
            if (schedules.remove(scheduleId) == null) return@withLock false
            schedulesNonce.update { it + 1 }
            true
        }

        private suspend fun listAllSchedules(): List<ManagedScheduleEntry> = kernel.mutex.withLock {
            val sessions = unifiedEntriesLocked().associateBy { it.rootAgentId }
            schedules.values.sortedWith(compareBy({ it.triggerAt }, { it.scheduleId })).mapNotNull { record ->
                val session = sessions[record.agentId] ?: return@mapNotNull null
                ManagedScheduleEntry(record).copy(
                    sessionName = session.name,
                    cwd = session.cwd,
                    environmentId = session.environmentId,
                    createdAt = session.createdAt,
                    updatedAt = session.updatedAt,
                    sessionRunning = session.running,
                    sessionHasPendingAsk = session.hasPendingAsk,
                    sessionAwaitingEvent = session.awaitingEvent,
                    sessionHasError = session.hasError,
                    environmentOnline = session.environmentOnline,
                )
            }
        }

        private suspend fun updateSchedule(request: BusinessRequests.UpdateSchedule): ScheduleRecord = kernel.mutex.withLock {
            if (request.trigger == null && request.description == null) rejectFakeRoute(BusinessErrorCode.INVALID_SCHEDULE)
            val existing = schedules[request.scheduleId] ?: rejectFakeRoute(BusinessErrorCode.SCHEDULE_NOT_FOUND)
            val (at, cron) = request.trigger?.let { resolveTrigger(it, Clock.System.now()) } ?: (existing.triggerAt to existing.cron)
            existing.copy(triggerAt = at, cron = cron, description = request.description ?: existing.description).also {
                schedules[request.scheduleId] = it
                schedulesNonce.update { nonce -> nonce + 1 }
            }
        }
    }
}
