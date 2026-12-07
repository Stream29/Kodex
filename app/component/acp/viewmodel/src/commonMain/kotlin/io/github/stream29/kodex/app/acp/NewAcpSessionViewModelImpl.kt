package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

public actual fun createNewAcpSessionViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    resolveDefaultDirectory: suspend (AcpClientConfig) -> String?,
    onCreated: (AcpSessionId) -> Unit,
): NewAcpSessionViewModel =
    NewAcpSessionViewModelImpl(scope, business, resolveDefaultDirectory, onCreated)

private class NewAcpSessionViewModelImpl(
    scope: CoroutineScope,
    private val business: AcpBusiness,
    private val resolveDefaultDirectory: suspend (AcpClientConfig) -> String?,
    private val onCreated: (AcpSessionId) -> Unit,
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
                val clients = business.listClientConfigs()
                ensureActive()
                val requested = requestedTarget
                val previous = model.value.selectedClient
                val client = if (requested != null) clients.find { it.id == requested.clientConfigId }
                else clients.find { it.id == previous?.id } ?: clients.firstOrNull { it.online }
                if (client != null) requestedTarget = null
                val sameTarget = client != null && client.id == previous?.id
                edit {
                    it.copy(
                        clients = clients,
                        selectedClient = client,
                        cwd = when {
                            requested?.cwd != null && client != null -> requested.cwd
                            requested != null -> ""
                            sameTarget -> it.cwd
                            else -> ""
                        },
                        configOverrides = if (sameTarget) it.configOverrides else emptyMap(),
                        configOptions = client?.cachedConfigOptions.orEmpty(),
                        loading = false,
                        actionError = when {
                            requested != null && client == null -> "ACP client ${requested.clientConfigId} is not available."
                            client?.online == false -> "${client.name} is offline."
                            else -> null
                        },
                    )
                }
                resolveWorkingDirectory()
                probeSelectedOptions()
            }
        }
    }

    override fun openForClient(clientConfigId: String, cwd: String?) {
        requestedTarget = RequestedNewAcpTarget(clientConfigId, cwd)
        refresh()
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
        val client = draft.selectedClient ?: return
        model.update { it.copy(submitting = true, actionError = null) }
        scope.launch {
            try {
                reportAcpFailure({ error -> model.update { it.copy(actionError = error) } }) {
                    val session = business.spawnSession(
                        clientConfigId = client.id,
                        cwd = draft.cwd,
                        configOverrides = draft.configOverrides,
                        initialParts = draft.initialPrompt.takeIf { it.isNotBlank() }?.let { listOf(AcpPromptPart.Text(it)) },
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
        val client = draft.selectedClient ?: return
        if (!active || draft.loading || draft.cwd.isNotBlank() || !client.online) return
        resolveDirectory = scope.launch {
            reportAcpFailure({ /* The picker is still available if a default path couldn't be resolved. */ }) {
                val directory = resolveDefaultDirectory(client)
                if (directory.isNullOrBlank()) return@reportAcpFailure
                ensureActive()
                edit {
                    if (it.selectedClient?.id == client.id && it.cwd.isBlank()) {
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
    val clientConfigId: String,
    val cwd: String?,
)
