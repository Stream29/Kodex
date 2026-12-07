package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public actual fun createAcpConfigViewModel(scope: CoroutineScope, business: AcpBusiness): AcpConfigViewModel =
    AcpConfigViewModelImpl(scope, business)

private class AcpConfigViewModelImpl(
    scope: CoroutineScope,
    private val business: AcpBusiness,
) : AcpViewModelOwner(scope), AcpConfigViewModel {
    private val model = MutableStateFlow(AcpConfigState())
    private val requests = Mutex()
    private var read: Job? = null
    private var environmentObservation: Job? = null
    private var nextToken = 0L
    override val state = model.asStateFlow()

    init {
        refresh()
    }

    override fun observeEnvironments(environments: StateFlow<List<EnvironmentDescriptor>>) {
        if (!active) return
        environmentObservation?.cancel()
        fun publish(rows: List<EnvironmentDescriptor>) {
            model.update { it.copy(environments = rows.filter { row -> row.status != EnvironmentStatus.Revoked }) }
        }
        publish(environments.value)
        environmentObservation = scope.launch { environments.collect { publish(it) } }
    }

    override fun refresh() {
        if (!active) return
        read?.cancel()
        model.update { it.copy(loading = true, loadError = null) }
        read = scope.launch {
            requests.withLock {
                reportAcpFailure({ error -> model.update { it.copy(loading = false, loadError = error) } }) {
                    val clients = business.listClientConfigs()
                    ensureActive()
                    model.update { current ->
                        val details = current.dialog as? AcpClientDialog.Details
                        current.copy(
                            clients = clients,
                            loading = false,
                            dialog = if (details == null) current.dialog else {
                                clients.find { it.id == details.client.id }?.let { details.copy(client = it) }
                                    ?: AcpClientDialog.Hidden
                            },
                        )
                    }
                }
            }
        }
    }

    override fun add(defaultEnvironmentId: String) {
        if (!active || model.value.dialog.writing) return
        openDialog(AcpClientDialog.Editing(
            token = ++nextToken,
            isNew = true,
            clientId = null,
            name = "",
            environmentId = defaultEnvironmentId,
            command = "agy",
            argsText = "acp --process-per-session --dangerously-skip-permissions",
        ))
    }

    override fun details(clientId: String) {
        if (!active || model.value.dialog.writing) return
        val client = model.value.clients.find { it.id == clientId } ?: return
        openDialog(AcpClientDialog.Details(++nextToken, client))
    }

    override fun edit(token: Long) {
        val current = dialog<AcpClientDialog.Details>(token) ?: return
        val client = current.client
        openDialog(AcpClientDialog.Editing(
            token = ++nextToken,
            isNew = false,
            clientId = client.id,
            name = client.name,
            environmentId = client.environmentId,
            command = client.command,
            argsText = formatAcpArguments(client.args),
            defaults = client.defaults,
            cachedConfigOptions = client.cachedConfigOptions,
        ))
    }

    override fun updateDraft(
        token: Long, name: String, environmentId: String, command: String, argsText: String,
        defaults: Map<String, String>,
    ) {
        val current = dialog<AcpClientDialog.Editing>(token) ?: return
        if (current.saving || current.probing) return
        val draft = current.copy(
            name = name,
            environmentId = if (current.isNew) environmentId else current.environmentId,
            command = if (current.isNew) command else current.command,
            argsText = if (current.isNew) argsText else current.argsText,
            defaults = defaults.toMap(), error = null, probeError = null,
        )
        val saved = model.value.clients.find { it.id == draft.clientId }
        openDialog(draft.copy(cachedConfigOptions = saved?.takeIf { draft.matchesLaunch(it) }?.cachedConfigOptions.orEmpty()))
    }

    override fun save(token: Long) {
        val draft = dialog<AcpClientDialog.Editing>(token) ?: return
        if (draft.saving || draft.probing) return
        val args = try {
            require(draft.name.isNotBlank()) { "Client name cannot be blank." }
            require(draft.environmentId.isNotBlank()) { "Select an environment." }
            require(draft.command.isNotBlank()) { "Command cannot be blank." }
            parseAcpArguments(draft.argsText)
        } catch (failure: IllegalArgumentException) {
            openDialog(draft.copy(error = failure.message))
            return
        }
        openDialog(draft.copy(saving = true, error = null, probeError = null))
        scope.launch {
            requests.withLock {
                reportAcpFailure({ error ->
                    updateDialog<AcpClientDialog.Editing>(token) { it.copy(saving = false, error = error) }
                }) {
                    val saved = business.upsertClientConfig(
                        draft.clientId, draft.name.trim(), draft.environmentId, draft.command, args, draft.defaults,
                    )
                    ensureActive()
                    storeClient(saved)
                    updateDialog<AcpClientDialog.Editing>(token) { AcpClientDialog.Hidden }
                    refresh()
                }
            }
        }
    }

    override fun probeOptions(token: Long) {
        val client = when (val current = model.value.dialog) {
            is AcpClientDialog.Details -> {
                if (!active || current.token != token || current.probing) return
                openDialog(current.copy(probing = true, probeError = null))
                current.client
            }
            is AcpClientDialog.Editing -> {
                if (!active || current.token != token || current.saving || current.probing) return
                val saved = model.value.clients.find { it.id == current.clientId }
                if (saved == null || !current.matchesLaunch(saved)) {
                    openDialog(current.copy(probeError = "Save the ACP client before probing."))
                    return
                }
                openDialog(current.copy(probing = true, probeError = null))
                saved
            }
            else -> return
        }
        scope.launch {
            requests.withLock {
                reportAcpFailure({ error ->
                    updateDialog<AcpClientDialog.Details>(token) { it.copy(probing = false, probeError = error) }
                    updateDialog<AcpClientDialog.Editing>(token) { it.copy(probing = false, probeError = error) }
                }) {
                    val probed = business.probeClientConfigOptions(client.id)
                    ensureActive()
                    storeClient(probed)
                    updateDialog<AcpClientDialog.Details>(token) { it.copy(client = probed, probing = false) }
                    updateDialog<AcpClientDialog.Editing>(token) {
                        it.copy(cachedConfigOptions = probed.cachedConfigOptions, probing = false)
                    }
                }
            }
        }
    }

    override fun requestDelete(token: Long) {
        val current = dialog<AcpClientDialog.Details>(token) ?: return
        openDialog(AcpClientDialog.Deleting(++nextToken, current.client))
    }

    override fun confirmDelete(token: Long) {
        val current = dialog<AcpClientDialog.Deleting>(token) ?: return
        if (current.deleting) return
        openDialog(current.copy(deleting = true, error = null))
        scope.launch {
            requests.withLock {
                reportAcpFailure({ error ->
                    updateDialog<AcpClientDialog.Deleting>(token) { it.copy(deleting = false, error = error) }
                }) {
                    check(business.deleteClientConfig(current.client.id)) { "The ACP client no longer exists." }
                    ensureActive()
                    model.update { state -> state.copy(clients = state.clients.filterNot { it.id == current.client.id }) }
                    updateDialog<AcpClientDialog.Deleting>(token) { AcpClientDialog.Hidden }
                    refresh()
                }
            }
        }
    }

    override fun dismiss(token: Long) {
        val current = dialog<AcpClientDialog>(token) ?: return
        if (!current.writing) openDialog(AcpClientDialog.Hidden)
    }

    private fun storeClient(client: AcpClientConfig) {
        model.update { state ->
            val clients = if (state.clients.none { it.id == client.id }) state.clients + client
            else state.clients.map { if (it.id == client.id) client else it }
            state.copy(clients = clients)
        }
    }

    private fun openDialog(dialog: AcpClientDialog) {
        model.update { it.copy(dialog = dialog) }
    }

    private inline fun <reified T : AcpClientDialog> dialog(token: Long): T? =
        (model.value.dialog as? T)?.takeIf { active && it.tokenOrNull == token }

    private inline fun <reified T : AcpClientDialog> updateDialog(token: Long, change: (T) -> AcpClientDialog) {
        model.update { state ->
            val dialog = state.dialog
            if (active && dialog is T && dialog.tokenOrNull == token) state.copy(dialog = change(dialog)) else state
        }
    }
}

private val AcpClientDialog.tokenOrNull: Long? get() = when (this) {
    AcpClientDialog.Hidden -> null
    is AcpClientDialog.Details -> token
    is AcpClientDialog.Editing -> token
    is AcpClientDialog.Deleting -> token
}

private val AcpClientDialog.writing: Boolean get() = when (this) {
    is AcpClientDialog.Editing -> saving
    is AcpClientDialog.Deleting -> deleting
    else -> false
}

private fun AcpClientDialog.Editing.matchesLaunch(saved: AcpClientConfig): Boolean =
    environmentId == saved.environmentId && command == saved.command &&
        runCatching { parseAcpArguments(argsText) }.getOrNull() == saved.args
