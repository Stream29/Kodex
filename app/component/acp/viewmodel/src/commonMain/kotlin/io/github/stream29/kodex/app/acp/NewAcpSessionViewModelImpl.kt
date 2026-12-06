package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

public actual fun createNewAcpSessionViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    resolveDefaultDirectory: suspend (AcpEnvironmentSummary) -> String?,
    onCreated: (AcpSessionId) -> Unit,
    resolveClientDefaultDirectory: (suspend (AcpClientConfig) -> String?)?,
): NewAcpSessionViewModel =
    NewAcpSessionViewModelImpl(scope, business, resolveDefaultDirectory, onCreated, resolveClientDefaultDirectory)

private class NewAcpSessionViewModelImpl(
    scope: CoroutineScope,
    private val business: AcpBusiness,
    private val resolveDefaultDirectory: suspend (AcpEnvironmentSummary) -> String?,
    private val onCreated: (AcpSessionId) -> Unit,
    private val resolveClientDefaultDirectory: (suspend (AcpClientConfig) -> String?)?,
) : AcpViewModelOwner(scope), NewAcpSessionViewModel {
    private val model = MutableStateFlow(NewAcpSessionState())
    private var read: Job? = null
    private var resolveDirectory: Job? = null
    private var probe: Job? = null
    private var requestedTarget: RequestedNewAcpTarget? = null
    override val state = model.asStateFlow()

    init {
        refresh()
    }

    override fun refresh() {
        if (!active) return
        read?.cancel()
        resolveDirectory?.cancel()
        probe?.cancel()
        model.update { it.copy(loading = true, loadError = null, actionError = null, probingOptions = false, probeError = null) }
        read = scope.launch {
            reportAcpFailure({ error -> model.update { it.copy(loading = false, loadError = error) } }) {
                coroutineScope {
                    val environments = async { business.listEnvironments().filter { it.online } }
                    val clients = try {
                        business.listClientConfigs()
                    } catch (_: UnsupportedOperationException) {
                        emptyList() // Legacy AcpBusiness implementations only expose the provider launcher.
                    }
                    val defaults = if (clients.isEmpty()) business.listConfigs().associateBy { it.provider } else emptyMap()
                    val available = environments.await()
                    ensureActive()
                    val requested = requestedTarget
                    val current = model.value
                    val previousClient = clients.find { it.id == current.selectedClient?.id }
                    val client = when {
                        requested == null -> previousClient ?: clients.firstOrNull { it.online }
                        requested.clientConfigId != null -> clients.find { it.id == requested.clientConfigId }
                        requested.environmentName != null ->
                            previousClient?.takeIf { it.online && it.environmentName == requested.environmentName }
                                ?: clients.firstOrNull { it.online && it.environmentName == requested.environmentName }
                        else -> previousClient ?: clients.firstOrNull { it.online }
                    }
                    val selected = when {
                        client != null -> client.environmentSummary()
                        clients.isNotEmpty() -> null
                        requested?.environmentName != null ->
                            available.firstOrNull { it.environmentName == requested.environmentName }
                        current.selectedClient == null && current.environment != null -> current.environment
                        else -> available.firstOrNull()
                    }
                    if (selected != null) requestedTarget = null
                    val previousSelection = current.selectedClient
                    val sameTarget = if (client != null) {
                        previousSelection != null && client.id == previousSelection.id && client.environmentId == previousSelection.environmentId
                    } else previousSelection == null && selected == current.environment
                    edit {
                        it.copy(
                            environments = available,
                            sourceConfigs = defaults,
                            clients = clients,
                            selectedClient = client,
                            environment = selected,
                            cwd = when {
                                requested?.cwd != null -> requested.cwd.takeIf { selected != null }.orEmpty()
                                requested != null -> ""
                                sameTarget -> it.cwd
                                else -> ""
                            },
                            configOverrides = if (sameTarget) it.configOverrides else emptyMap(),
                            configOptions = client?.cachedConfigOptions.orEmpty(),
                            loading = false,
                            actionError = when {
                                requested != null && selected == null ->
                                    "${requested.environmentName ?: requested.clientConfigId ?: "ACP client"} is not available for ACP."
                                client?.online == false -> "${client.name} is offline."
                                client == null && selected != null && selected !in available ->
                                    "${selected.environmentName} is not available for ACP."
                                else -> null
                            },
                        )
                    }
                    resolveWorkingDirectory()
                    probeSelectedOptions()
                }
            }
        }
    }

    override fun openInDirectory(environmentName: String, cwd: String) {
        requestedTarget = RequestedNewAcpTarget(clientConfigId = null, environmentName = environmentName, cwd = cwd)
        refresh()
    }

    override fun openForClient(clientConfigId: String, cwd: String?) {
        requestedTarget = RequestedNewAcpTarget(clientConfigId = clientConfigId, environmentName = null, cwd = cwd)
        refresh()
    }

    override fun selectEnvironment(environment: AcpEnvironmentSummary, cwd: String) {
        if (!active || model.value.loading || model.value.clients.isNotEmpty() || environment !in model.value.environments) return
        requestedTarget = null
        edit {
            it.copy(
                environment = environment, cwd = cwd, actionError = null,
                configOverrides = if (environment.provider == it.environment?.provider) it.configOverrides else emptyMap(),
            )
        }
        resolveWorkingDirectory()
    }

    override fun selectClient(client: AcpClientConfig) {
        if (!active || model.value.loading) return
        val selected = model.value.clients.find { it.id == client.id } ?: return
        if (selected.id == model.value.selectedClient?.id) return
        requestedTarget = null
        probe?.cancel()
        edit {
            it.copy(
                selectedClient = selected,
                environment = selected.environmentSummary(),
                cwd = "",
                configOverrides = emptyMap(),
                configOptions = selected.cachedConfigOptions,
                probingOptions = false,
                probeError = null,
                actionError = if (selected.online) null else "${selected.name} is offline.",
            )
        }
        resolveWorkingDirectory()
        probeSelectedOptions()
    }

    override fun setWorkingDirectory(cwd: String) {
        edit { it.copy(cwd = cwd) }
        resolveWorkingDirectory()
    }
    override fun setInitialPrompt(text: String) = edit { it.copy(initialPrompt = text) }
    override fun setConfigOverride(configId: String, value: String?) = edit {
        if (configId.isBlank()) return@edit it
        val overrides = if (value == null) it.configOverrides - configId else it.configOverrides + (configId to value)
        it.copy(configOverrides = overrides)
    }

    override fun effectiveOptionValue(option: AcpConfigOption): String {
        val draft = model.value
        return draft.configOverrides[option.id] ?: draft.selectedClient?.defaults?.get(option.id) ?: option.currentValue
    }

    override fun submit(expectedRevision: Long) {
        val draft = model.value
        if (!active || !draft.canStart || draft.revision != expectedRevision) return
        model.update { it.copy(submitting = true, actionError = null) }
        scope.launch {
            try {
                reportAcpFailure({ error -> model.update { it.copy(actionError = error) } }) {
                    val session = business.spawnSession(
                        environmentName = draft.environment?.environmentName.takeIf { draft.selectedClient == null },
                        provider = draft.environment?.provider ?: AcpProvider.Agy,
                        cwd = draft.cwd,
                        configOverrides = draft.configOverrides,
                        initialParts = draft.initialPrompt.takeIf { it.isNotBlank() }?.let { listOf(AcpPromptPart.Text(it)) },
                        clientConfigId = draft.selectedClient?.id,
                    )
                    ensureActive()
                    edit {
                        if (it.revision == expectedRevision) it.copy(initialPrompt = "", configOverrides = emptyMap())
                        else it
                    }
                    onCreated(session.sessionId)
                }
            } finally {
                model.update { it.copy(submitting = false) }
            }
        }
    }

    private fun edit(change: (NewAcpSessionState) -> NewAcpSessionState) {
        if (!active) return
        model.update { current ->
            val next = change(current)
            if (next == current) current else next.copy(revision = current.revision + 1)
        }
    }

    private fun resolveWorkingDirectory() {
        resolveDirectory?.cancel()
        val draft = model.value
        val environment = draft.environment ?: return
        val client = draft.selectedClient
        if (!active || draft.loading || draft.cwd.isNotBlank() || !(client?.online ?: (environment in draft.environments))) return
        resolveDirectory = scope.launch {
            reportAcpFailure({ /* The picker is still available if a default path couldn't be resolved. */ }) {
                val directory = if (client != null && resolveClientDefaultDirectory != null) {
                    resolveClientDefaultDirectory.invoke(client)
                } else resolveDefaultDirectory(environment)
                if (directory.isNullOrBlank()) return@reportAcpFailure
                ensureActive()
                edit {
                    if (it.selectedClient?.id == client?.id && it.environment == environment && it.cwd.isBlank()) {
                        it.copy(cwd = directory)
                    } else it
                }
            }
        }
    }

    private fun probeSelectedOptions() {
        val client = model.value.selectedClient ?: return
        if (!client.online || client.cachedConfigOptions.isNotEmpty()) return
        model.update { it.copy(probingOptions = true, probeError = null) }
        probe = scope.launch {
            reportAcpFailure({ error ->
                if (isActive) model.update { it.copy(probingOptions = false, probeError = error) }
            }) {
                val probed = business.probeClientConfigOptions(client.id, model.value.cwd.ifBlank { null })
                ensureActive()
                val updated = client.copy(cachedConfigOptions = probed.cachedConfigOptions)
                model.update { current ->
                    if (current.selectedClient?.id != client.id) current else current.copy(
                        selectedClient = updated,
                        clients = current.clients.map { if (it.id == updated.id) updated else it },
                        configOptions = updated.cachedConfigOptions,
                        probingOptions = false,
                    )
                }
            }
        }
    }
}

private data class RequestedNewAcpTarget(
    val clientConfigId: String?,
    val environmentName: String?,
    val cwd: String?,
)

private fun AcpClientConfig.environmentSummary() =
    AcpEnvironmentSummary(environmentName, AcpProvider.Agy, online)
