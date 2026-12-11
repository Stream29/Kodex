@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.providerssettings

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.settings.admitBooleanWrite
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.app.settings.contract.UsageResetState
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.usagereset.contract.UsageResetDependencies
import io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel
import io.github.stream29.kodex.app.usagereset.createUsageResetViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.openai.CustomModelSpec
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createProvidersSettingsViewModel(
    dataSource: ProvidersSettingsDataSource,
    ownerScope: CoroutineScope,
): ProvidersSettingsViewModel = DefaultProvidersSettingsViewModel(dataSource, ownerScope)

private class DefaultProvidersSettingsViewModel(
    private val dataSource: ProvidersSettingsDataSource,
    ownerScope: CoroutineScope,
) : ProvidersSettingsViewModel {
    private val owner = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var nextToken: Long = 1L
    private var usageObservationJob: Job? = null
    private var usageObservationProviderId: String? = null
    private val observedProviderUsage = MutableStateFlow<SettingsAccountUsageState>(SettingsAccountUsageState.Unavailable)
    private var acpRefreshJob: Job? = null

    private val mutableState = MutableStateFlow(
        ProvidersSettingsState(
            providerCatalogs = dataSource.providerCatalogs.value,
            environments = dataSource.environments.value,
            toolRouting = dataSource.toolRouting.value,
            operationFailure = dataSource.operationFailure.value,
        ),
    )
    private val mutableUsageReset = MutableStateFlow<UsageResetViewModel?>(null)

    override val state: StateFlow<ProvidersSettingsState> = mutableState.asStateFlow()
    override val usageReset: StateFlow<UsageResetViewModel?> = mutableUsageReset.asStateFlow()

    private val active: Boolean
        get() = owner.isActive && !mutableState.value.closed

    init {
        scope.launch {
            dataSource.providerCatalogs.collect { catalogs ->
                if (!active) return@collect
                mutableState.value = mutableState.value.copy(providerCatalogs = catalogs)
            }
        }
        scope.launch {
            dataSource.toolRouting.collect { routing ->
                if (!active) return@collect
                mutableState.value = mutableState.value.copy(toolRouting = routing)
            }
        }
        scope.launch {
            dataSource.environments.collect { envs ->
                if (!active) return@collect
                val updatedClients = syncClientOnlineFlags(mutableState.value.acpClients, envs)
                mutableState.value = mutableState.value.copy(
                    environments = envs,
                    acpClients = updatedClients,
                )
            }
        }
        scope.launch {
            dataSource.operationFailure.collect { failed ->
                if (!active) return@collect
                mutableState.value = mutableState.value.copy(operationFailure = failed)
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    override fun showPage() {
        if (!active) return
        refreshAcpClients()
    }

    override fun hidePage() {
        if (!active) return
        stopUsageObservation()
        dismissUsageReset()
        mutableState.value = mutableState.value.copy(dialog = ProvidersSettingsDialog.Hidden)
    }

    override fun dismissDialog(token: Long) {
        if (!active) return
        if (currentDialogToken() != token) return
        stopUsageObservation()
        dismissUsageReset()
        mutableState.value = mutableState.value.copy(dialog = ProvidersSettingsDialog.Hidden)
    }

    override fun dismissFailure() {
        if (!active) return
        dataSource.dismissFailure()
    }

    // --- Cloud Providers ---

    override fun requestAddChatGptOAuth(label: String?) {
        if (!active) return
        val normalized = label?.trim()?.takeIf(String::isNotEmpty)
        deliverOpenLogin(OpenAiOAuthTarget.CreateNew(normalized))
    }

    override fun requestReloginProvider(providerId: String) {
        if (!active || providerId.isBlank()) return
        deliverOpenLogin(OpenAiOAuthTarget.Relogin(providerId))
    }

    private fun deliverOpenLogin(target: OpenAiOAuthTarget) {
        try {
            dataSource.openChatGptOAuthLogin(target)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dataSource.reportFailure(failure)
        }
    }

    override fun openAddCodexApi() {
        if (!active) return
        stopUsageObservation()
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.EditProvider(
                token = token,
                draft = ProviderEditorDraft(
                    providerId = null,
                    protocol = ProviderProtocol.CodexApi,
                    capabilities = setOf(ProviderCapability.Llm),
                    compactionKind = CompactionStrategyKind.LocalSummary,
                ),
            ),
        )
    }

    override fun openProviderDetails(providerId: String) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        stopUsageObservation()
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.ProviderDetails(
                token = token,
                providerId = provider.id,
                usage = if (provider.protocol == ProviderProtocol.ChatGptOAuth) {
                    SettingsAccountUsageState.Loading()
                } else {
                    SettingsAccountUsageState.Unavailable
                },
            ),
        )
        if (provider.protocol == ProviderProtocol.ChatGptOAuth) {
            startUsageObservation(token, provider.id)
            refreshProviderUsage(provider.id)
        }
    }

    override fun openEditProvider(providerId: String) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        stopUsageObservation()
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.EditProvider(
                token = token,
                draft = provider.toEditorDraft(),
            ),
        )
    }

    override fun updateProviderDraft(
        token: Long,
        transform: (ProviderEditorDraft) -> ProviderEditorDraft,
    ) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersSettingsDialog.EditProvider ?: return
        if (current.token != token || current.saving) return
        val nextDraft = transform(current.draft)
        val boundedCaps = nextDraft.capabilities.intersect(nextDraft.protocol.maxCapabilities())
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(
                draft = nextDraft.copy(capabilities = boundedCaps),
                error = null,
            ),
        )
    }

    override fun saveProviderDraft(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersSettingsDialog.EditProvider ?: return
        if (current.token != token || current.saving) return
        val draft = current.draft
        val label = draft.label.trim()
        if (label.isEmpty()) {
            setEditProviderError(token, "Provider label is required.")
            return
        }
        val maxCaps = draft.protocol.maxCapabilities()
        val capabilities = draft.capabilities.intersect(maxCaps)
        if (capabilities.isEmpty()) {
            setEditProviderError(token, "Select at least one capability.")
            return
        }
        val baseUrl = draft.baseUrl.trim()
        val apiKey = draft.apiKey.trim()
        if (draft.protocol == ProviderProtocol.CodexApi) {
            if (baseUrl.isEmpty()) {
                setEditProviderError(token, "Base URL is required.")
                return
            }
            if (draft.isNew && apiKey.isEmpty()) {
                setEditProviderError(token, "API key is required.")
                return
            }
        }
        val parsedCustomModels = parseCustomModels(draft.customModelsText)
            .getOrElse { failure ->
                setEditProviderError(token, failure.message ?: "Invalid custom models format.")
                return
            }
        val compactionStrategy = buildCompactionStrategy(draft.compactionKind, draft.summaryModel)
        val imageModel = draft.imageModel.trim().takeIf(String::isNotEmpty)

        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null),
        )
        scope.launch {
            try {
                val saved = if (draft.isNew) {
                    dataSource.upsertCodexApiProvider(
                        UpsertCodexApiProviderRequest(
                            id = null,
                            label = label,
                            baseUrl = baseUrl,
                            apiKey = apiKey,
                            capabilities = capabilities,
                            compactionStrategy = compactionStrategy,
                            imageModel = imageModel,
                            customModels = parsedCustomModels,
                        ),
                    )
                } else {
                    val providerId = draft.providerId!!
                    dataSource.updateProvider(
                        UpdateProviderRequest(
                            id = providerId,
                            label = label,
                            baseUrl = if (draft.protocol == ProviderProtocol.CodexApi) baseUrl else null,
                            apiKey = if (draft.protocol == ProviderProtocol.CodexApi) apiKey.takeIf(String::isNotEmpty) else null,
                            capabilities = capabilities,
                            compactionStrategy = compactionStrategy,
                            imageModel = imageModel,
                            clearImageModel = imageModel == null,
                            customModels = if (draft.protocol == ProviderProtocol.CodexApi) parsedCustomModels else null,
                        ),
                    )
                }
                if (!active) return@launch
                if (currentDialogToken() == token) {
                    if (draft.isNew) {
                        mutableState.value = mutableState.value.copy(dialog = ProvidersSettingsDialog.Hidden)
                    } else {
                        openProviderDetails(saved.id)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    setEditProviderError(token, failure.message?.takeIf(String::isNotBlank) ?: "Could not save provider.")
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun toggleProviderCapability(
        providerId: String,
        capability: ProviderCapability,
        enabled: Boolean,
    ) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        if (capability !in provider.protocol.maxCapabilities()) {
            setDetailsError(providerId, "Capability is not supported by ${provider.protocol.displayLabel()}.")
            return
        }
        val nextCaps = if (enabled) provider.capabilities + capability else provider.capabilities - capability
        if (nextCaps.isEmpty()) {
            setDetailsError(providerId, "At least one capability must remain enabled.")
            return
        }
        if (nextCaps == provider.capabilities) return
        updateProviderInline(providerId, UpdateProviderRequest(id = providerId, capabilities = nextCaps))
    }

    override fun setProviderCompactionStrategy(
        providerId: String,
        strategy: ProviderCompactionStrategy,
    ) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        if (provider.compactionStrategy == strategy) return
        updateProviderInline(providerId, UpdateProviderRequest(id = providerId, compactionStrategy = strategy))
    }

    private fun updateProviderInline(providerId: String, request: UpdateProviderRequest) {
        val currentDetails = (mutableState.value.dialog as? ProvidersSettingsDialog.ProviderDetails)
            ?.takeIf { it.providerId == providerId }
        if (currentDetails?.updating == true) return
        if (currentDetails != null) {
            mutableState.value = mutableState.value.copy(
                dialog = currentDetails.copy(updating = true, error = null),
            )
        }
        scope.launch {
            try {
                dataSource.updateProvider(request)
                if (!active) return@launch
                val after = (mutableState.value.dialog as? ProvidersSettingsDialog.ProviderDetails)
                    ?.takeIf { it.providerId == providerId }
                if (after != null) {
                    mutableState.value = mutableState.value.copy(
                        dialog = after.copy(updating = false, error = null),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    val after = (mutableState.value.dialog as? ProvidersSettingsDialog.ProviderDetails)
                        ?.takeIf { it.providerId == providerId }
                    if (after != null) {
                        mutableState.value = mutableState.value.copy(
                            dialog = after.copy(
                                updating = false,
                                error = failure.message?.takeIf(String::isNotBlank) ?: "Could not update provider.",
                            ),
                        )
                    }
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun testProviderConnection(providerId: String) {
        if (!active || providerId.isBlank()) return
        if (mutableState.value.testStates[providerId] == ProviderConnectionTestState.Testing) return
        mutableState.value = mutableState.value.copy(
            testStates = mutableState.value.testStates + (providerId to ProviderConnectionTestState.Testing),
        )
        scope.launch {
            try {
                val result = dataSource.testProviderConnection(providerId)
                if (!active) return@launch
                mutableState.value = mutableState.value.copy(
                    testStates = mutableState.value.testStates + (providerId to ProviderConnectionTestState.Completed(result)),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    val message = failure.message?.takeIf(String::isNotBlank) ?: "Connection test failed."
                    mutableState.value = mutableState.value.copy(
                        testStates = mutableState.value.testStates + (providerId to ProviderConnectionTestState.Failed(message)),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun refreshProviderModels(providerId: String) {
        if (!active || providerId.isBlank()) return
        if (mutableState.value.catalogRefreshStates[providerId]?.refreshing == true) return
        mutableState.value = mutableState.value.copy(
            catalogRefreshStates = mutableState.value.catalogRefreshStates +
                (providerId to ProviderModelRefreshState(refreshing = true)),
        )
        scope.launch {
            try {
                val result = dataSource.refreshProviderModelCatalog(providerId)
                if (!active) return@launch
                mutableState.value = mutableState.value.copy(
                    catalogRefreshStates = mutableState.value.catalogRefreshStates + (
                        providerId to ProviderModelRefreshState(
                            refreshing = false,
                            lastOutcome = result.outcome,
                            retryAfterAt = result.retryAfterAt,
                            error = null,
                        )
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    mutableState.value = mutableState.value.copy(
                        catalogRefreshStates = mutableState.value.catalogRefreshStates + (
                            providerId to ProviderModelRefreshState(
                                refreshing = false,
                                error = "Could not refresh model catalog: ${formatMcpDiagnostic(failure)}",
                            )
                        ),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun refreshProviderUsage(providerId: String) {
        if (!active || providerId.isBlank()) return
        scope.launch {
            try {
                dataSource.refreshProviderAccountUsage(providerId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun requestProviderUsageReset(providerId: String) {
        if (!active || providerId.isBlank()) return
        val provider = findProvider(providerId) ?: return
        if (provider.protocol != ProviderProtocol.ChatGptOAuth) return
        val existing = mutableUsageReset.value
        if (existing != null && usageObservationProviderId == providerId) {
            existing.show()
            return
        }
        closeUsageResetChild()
        val usageSource = if (usageObservationProviderId == providerId) {
            observedProviderUsage
        } else {
            MutableStateFlow<SettingsAccountUsageState>(SettingsAccountUsageState.Unavailable)
        }
        val child = createUsageResetViewModel(
            dependencies = object : UsageResetDependencies {
                override val usage: StateFlow<SettingsAccountUsageState> = usageSource
                override suspend fun consume(creditId: String) =
                    dataSource.consumeProviderUsageReset(providerId, creditId)
                override suspend fun refreshUsage() =
                    dataSource.refreshProviderAccountUsage(providerId)
            },
            ownerScope = scope,
        )
        mutableUsageReset.value = child
        child.show()
    }

    override fun dismissUsageReset() {
        val child = mutableUsageReset.value ?: return
        child.dismiss()
        if (child.state.value == UsageResetState.Hidden) {
            closeUsageResetChild()
        }
    }

    override fun requestDeleteProvider(providerId: String) {
        if (!active) return
        val provider = findProvider(providerId) ?: return
        stopUsageObservation()
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.DeleteProvider(token = token, provider = provider),
        )
    }

    override fun confirmDeleteProvider(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersSettingsDialog.DeleteProvider ?: return
        if (current.token != token || current.deleting) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(deleting = true, error = null),
        )
        scope.launch {
            try {
                dataSource.deleteProvider(current.provider.id)
                if (!active) return@launch
                if (currentDialogToken() == token) {
                    mutableState.value = mutableState.value.copy(dialog = ProvidersSettingsDialog.Hidden)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    mutableState.value = mutableState.value.copy(
                        dialog = current.copy(
                            deleting = false,
                            error = failure.message?.takeIf(String::isNotBlank) ?: "Could not delete provider.",
                        ),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    // --- ACP Clients ---

    override fun refreshAcpClients() {
        if (!active) return
        acpRefreshJob?.cancel()
        mutableState.value = mutableState.value.copy(acpClientsLoading = true, acpClientsError = null)
        acpRefreshJob = scope.launch {
            try {
                val listed = dataSource.listAcpClientConfigs()
                if (!active) return@launch
                mutableState.value = mutableState.value.copy(
                    acpClients = syncClientOnlineFlags(listed, mutableState.value.environments),
                    acpClientsLoading = false,
                    acpClientsError = null,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    mutableState.value = mutableState.value.copy(
                        acpClientsLoading = false,
                        acpClientsError = failure.message?.takeIf(String::isNotBlank) ?: "Could not load ACP clients.",
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun openAddAcpClient(defaultEnvironmentId: String?) {
        if (!active) return
        stopUsageObservation()
        dismissUsageReset()
        val envs = mutableState.value.environments
        val suggestedEnv = defaultEnvironmentId?.takeIf(String::isNotBlank)
            ?: envs.firstOrNull { it.status == EnvironmentStatus.Online }?.environmentId?.value
            ?: envs.firstOrNull()?.environmentId?.value
            ?: ""
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.EditAcpClient(
                token = token,
                draft = AcpClientEditorDraft(
                    clientId = null,
                    environmentId = suggestedEnv,
                ),
            ),
        )
    }

    override fun openAcpClientDetails(clientId: String) {
        if (!active) return
        val client = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        stopUsageObservation()
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.AcpClientDetails(
                token = token,
                clientId = client.id,
            ),
        )
    }

    override fun openEditAcpClient(clientId: String) {
        if (!active) return
        val client = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        stopUsageObservation()
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.EditAcpClient(
                token = token,
                draft = AcpClientEditorDraft(
                    clientId = client.id,
                    name = client.name,
                    environmentId = client.environmentId,
                    command = client.command,
                    argsText = client.args.joinToString(" "),
                    defaults = client.defaults,
                    cachedConfigOptions = client.cachedConfigOptions,
                ),
            ),
        )
    }

    override fun updateAcpClientDraft(
        token: Long,
        transform: (AcpClientEditorDraft) -> AcpClientEditorDraft,
    ) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersSettingsDialog.EditAcpClient ?: return
        if (current.token != token || current.saving) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(draft = transform(current.draft), error = null),
        )
    }

    override fun saveAcpClientDraft(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersSettingsDialog.EditAcpClient ?: return
        if (current.token != token || current.saving) return
        val draft = current.draft
        val name = draft.name.trim()
        val environmentId = draft.environmentId.trim()
        val command = draft.command.trim()
        if (name.isEmpty()) {
            setEditAcpError(token, "ACP client name is required.")
            return
        }
        if (environmentId.isEmpty()) {
            setEditAcpError(token, "Select an execution environment.")
            return
        }
        if (command.isEmpty()) {
            setEditAcpError(token, "Command is required.")
            return
        }
        val args = draft.argsText.trim().takeIf(String::isNotEmpty)?.split(Regex("\\s+")).orEmpty()
        val defaults = draft.defaults
            .mapNotNull { (k, v) ->
                val key = k.trim()
                val value = v.trim()
                if (key.isEmpty() || value.isEmpty()) null else key to value
            }
            .toMap()
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(saving = true, error = null),
        )
        scope.launch {
            try {
                val saved = dataSource.upsertAcpClientConfig(
                    id = draft.clientId,
                    name = name,
                    environmentId = environmentId,
                    command = command,
                    args = args,
                    defaults = defaults,
                )
                if (!active) return@launch
                val synced = syncClientOnlineFlags(
                    upsertClientInList(mutableState.value.acpClients, saved),
                    mutableState.value.environments,
                )
                mutableState.value = mutableState.value.copy(acpClients = synced)
                if (currentDialogToken() == token) {
                    if (draft.isNew) {
                        mutableState.value = mutableState.value.copy(dialog = ProvidersSettingsDialog.Hidden)
                    } else {
                        openAcpClientDetails(saved.id)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    setEditAcpError(token, failure.message?.takeIf(String::isNotBlank) ?: "Could not save ACP client.")
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun probeAcpClientOptions(clientId: String) {
        if (!active || clientId.isBlank()) return
        val currentDetails = (mutableState.value.dialog as? ProvidersSettingsDialog.AcpClientDetails)
            ?.takeIf { it.clientId == clientId }
        if (currentDetails?.probing == true) return
        if (currentDetails != null) {
            mutableState.value = mutableState.value.copy(
                dialog = currentDetails.copy(probing = true, probeError = null, probedOptionNames = null),
            )
        }
        scope.launch {
            try {
                val probed = dataSource.probeAcpClientConfigOptions(clientId)
                if (!active) return@launch
                val synced = syncClientOnlineFlags(
                    upsertClientInList(mutableState.value.acpClients, probed),
                    mutableState.value.environments,
                )
                val dlg = mutableState.value.dialog
                val nextDialog = if (dlg is ProvidersSettingsDialog.AcpClientDetails && dlg.token == currentDetails?.token) {
                    dlg.copy(probing = false, probeError = null,
                        probedOptionNames = probed.cachedConfigOptions.map { it.name.ifBlank { it.id } })
                } else {
                    dlg
                }
                mutableState.value = mutableState.value.copy(
                    acpClients = synced,
                    dialog = nextDialog,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    val message = "Could not probe ACP options: ${formatMcpDiagnostic(failure)}"
                    val dlg = mutableState.value.dialog
                    val nextDialog = if (dlg is ProvidersSettingsDialog.AcpClientDetails && dlg.token == currentDetails?.token) {
                        dlg.copy(probing = false, probeError = message)
                    } else {
                        dlg
                    }
                    mutableState.value = mutableState.value.copy(dialog = nextDialog)
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    override fun requestDeleteAcpClient(clientId: String) {
        if (!active) return
        val client = mutableState.value.acpClients.firstOrNull { it.id == clientId } ?: return
        stopUsageObservation()
        dismissUsageReset()
        val token = nextToken++
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.DeleteAcpClient(token = token, client = client),
        )
    }

    override fun confirmDeleteAcpClient(token: Long) {
        if (!active) return
        val current = mutableState.value.dialog as? ProvidersSettingsDialog.DeleteAcpClient ?: return
        if (current.token != token || current.deleting) return
        mutableState.value = mutableState.value.copy(
            dialog = current.copy(deleting = true, error = null),
        )
        scope.launch {
            try {
                dataSource.deleteAcpClientConfig(current.client.id)
                if (!active) return@launch
                val remaining = mutableState.value.acpClients.filterNot { it.id == current.client.id }
                val nextDialog = if (currentDialogToken() == token) ProvidersSettingsDialog.Hidden else mutableState.value.dialog
                mutableState.value = mutableState.value.copy(
                    acpClients = remaining,
                    dialog = nextDialog,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active && currentDialogToken() == token) {
                    mutableState.value = mutableState.value.copy(
                        dialog = current.copy(
                            deleting = false,
                            error = failure.message?.takeIf(String::isNotBlank) ?: "Could not delete ACP client.",
                        ),
                    )
                }
                dataSource.reportFailure(failure)
            }
        }
    }

    // --- Tool Routing ---

    override fun setWebSearchProvider(providerId: String?) {
        if (!active) return
        val normalized = providerId?.trim()?.takeIf(String::isNotEmpty)
        val expected = dataSource.toolRouting.value
        val requested = expected.copy(webSearchProviderId = normalized)
        admitBooleanWrite(dataSource::reportFailure, "Tool routing update rejected.") {
            dataSource.admitToolRouting(expected, requested)
        }
    }

    override fun setImageProvider(providerId: String?) {
        if (!active) return
        val normalized = providerId?.trim()?.takeIf(String::isNotEmpty)
        val expected = dataSource.toolRouting.value
        val requested = expected.copy(imageProviderId = normalized)
        admitBooleanWrite(dataSource::reportFailure, "Tool routing update rejected.") {
            dataSource.admitToolRouting(expected, requested)
        }
    }

    override fun close() {
        if (mutableState.value.closed) return
        stopUsageObservation()
        closeUsageResetChild()
        acpRefreshJob?.cancel()
        mutableState.value = mutableState.value.copy(
            dialog = ProvidersSettingsDialog.Hidden,
            closed = true,
        )
        owner.cancel()
    }

    private fun startUsageObservation(token: Long, providerId: String) {
        usageObservationProviderId = providerId
        observedProviderUsage.value = SettingsAccountUsageState.Loading()
        usageObservationJob = scope.launch {
            try {
                dataSource.observeProviderAccountUsage(providerId).collect { usage ->
                    if (!active) return@collect
                    observedProviderUsage.value = usage
                    val dlg = mutableState.value.dialog as? ProvidersSettingsDialog.ProviderDetails
                    if (dlg != null && dlg.token == token && dlg.providerId == providerId) {
                        mutableState.value = mutableState.value.copy(dialog = dlg.copy(usage = usage))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    val failed = SettingsAccountUsageState.Failed(
                        failure.message?.takeIf(String::isNotBlank) ?: "Could not load account usage.",
                    )
                    observedProviderUsage.value = failed
                    val dlg = mutableState.value.dialog as? ProvidersSettingsDialog.ProviderDetails
                    if (dlg != null && dlg.token == token && dlg.providerId == providerId) {
                        mutableState.value = mutableState.value.copy(dialog = dlg.copy(usage = failed))
                    }
                }
            }
        }
    }

    private fun stopUsageObservation() {
        usageObservationJob?.cancel()
        usageObservationJob = null
        usageObservationProviderId = null
        observedProviderUsage.value = SettingsAccountUsageState.Unavailable
    }

    private fun closeUsageResetChild() {
        mutableUsageReset.value?.close()
        mutableUsageReset.value = null
    }

    private fun findProvider(providerId: String): ProviderSummary? =
        mutableState.value.providerCatalogs.firstOrNull { it.provider.id == providerId }?.provider

    private fun currentDialogToken(): Long? = when (val dlg = mutableState.value.dialog) {
        ProvidersSettingsDialog.Hidden -> null
        is ProvidersSettingsDialog.ProviderDetails -> dlg.token
        is ProvidersSettingsDialog.EditProvider -> dlg.token
        is ProvidersSettingsDialog.DeleteProvider -> dlg.token
        is ProvidersSettingsDialog.AcpClientDetails -> dlg.token
        is ProvidersSettingsDialog.EditAcpClient -> dlg.token
        is ProvidersSettingsDialog.DeleteAcpClient -> dlg.token
    }

    private fun setEditProviderError(token: Long, message: String) {
        val current = mutableState.value.dialog as? ProvidersSettingsDialog.EditProvider ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(dialog = current.copy(saving = false, error = message))
    }

    private fun setEditAcpError(token: Long, message: String) {
        val current = mutableState.value.dialog as? ProvidersSettingsDialog.EditAcpClient ?: return
        if (current.token != token) return
        mutableState.value = mutableState.value.copy(dialog = current.copy(saving = false, error = message))
    }

    private fun setDetailsError(providerId: String, message: String) {
        val current = (mutableState.value.dialog as? ProvidersSettingsDialog.ProviderDetails)
            ?.takeIf { it.providerId == providerId } ?: return
        mutableState.value = mutableState.value.copy(dialog = current.copy(error = message))
    }
}

private fun ProviderSummary.toEditorDraft(): ProviderEditorDraft {
    val (compactionKind, summaryModel) = when (val strategy = compactionStrategy) {
        ProviderCompactionStrategy.RemoteV2 -> CompactionStrategyKind.RemoteV2 to ""
        is ProviderCompactionStrategy.LocalSummary ->
            CompactionStrategyKind.LocalSummary to (strategy.summaryModel?.value.orEmpty())
        ProviderCompactionStrategy.Disabled -> CompactionStrategyKind.Disabled to ""
    }
    return ProviderEditorDraft(
        providerId = id,
        protocol = protocol,
        label = label,
        baseUrl = baseUrl.orEmpty(),
        apiKey = "",
        capabilities = capabilities,
        compactionKind = compactionKind,
        summaryModel = summaryModel,
        imageModel = imageModel.orEmpty(),
        customModelsText = customModels.joinToString(", ") { spec ->
            if (spec.contextWindowTokens != null) "${spec.id}:${spec.contextWindowTokens}" else spec.id
        },
    )
}

private fun buildCompactionStrategy(
    kind: CompactionStrategyKind,
    summaryModel: String,
): ProviderCompactionStrategy = when (kind) {
    CompactionStrategyKind.RemoteV2 -> ProviderCompactionStrategy.RemoteV2
    CompactionStrategyKind.LocalSummary -> ProviderCompactionStrategy.LocalSummary(
        summaryModel = summaryModel.trim().takeIf(String::isNotEmpty)?.let(::OpenAiModelId),
    )
    CompactionStrategyKind.Disabled -> ProviderCompactionStrategy.Disabled
}

private fun parseCustomModels(raw: String): Result<List<CustomModelSpec>> {
    val tokens = raw.split(',', '\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val seen = LinkedHashSet<String>()
    val parsed = mutableListOf<CustomModelSpec>()
    for (token in tokens) {
        val colonIndex = token.lastIndexOf(':')
        val spec = if (colonIndex > 0) {
            val id = token.substring(0, colonIndex).trim()
            val windowRaw = token.substring(colonIndex + 1).trim()
            val window = windowRaw.toLongOrNull()
            if (id.isEmpty()) {
                return Result.failure(IllegalArgumentException("Custom model id must not be blank."))
            }
            if (window == null || window <= 0L) {
                return Result.failure(
                    IllegalArgumentException("Custom model '$id' context window must be a positive integer."),
                )
            }
            CustomModelSpec(id = id, contextWindowTokens = window)
        } else {
            CustomModelSpec(id = token)
        }
        if (seen.add(spec.id)) {
            parsed += spec
        }
    }
    return Result.success(parsed)
}

private fun syncClientOnlineFlags(
    clients: List<AcpClientConfig>,
    environments: List<EnvironmentDescriptor>,
): List<AcpClientConfig> {
    if (environments.isEmpty()) return clients
    val byId = environments.associateBy { it.environmentId.value }
    return clients.map { client ->
        val env = byId[client.environmentId]
        if (env == null) client
        else client.copy(
            online = env.status == EnvironmentStatus.Online,
            environmentName = env.displayName.ifBlank { client.environmentName.ifBlank { client.environmentId } },
        )
    }
}

private fun upsertClientInList(
    clients: List<AcpClientConfig>,
    saved: AcpClientConfig,
): List<AcpClientConfig> {
    val index = clients.indexOfFirst { it.id == saved.id }
    return if (index >= 0) {
        clients.toMutableList().apply { set(index, saved) }
    } else {
        clients + saved
    }
}

private fun ProviderProtocol.displayLabel(): String = when (this) {
    ProviderProtocol.ChatGptOAuth -> "ChatGPT OAuth"
    ProviderProtocol.CodexApi -> "Codex API"
}
