package io.github.stream29.kodex.app.mcpsettings

import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.SettingsWriteAdmission
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

public actual fun createMcpSettingsViewModel(
    dependencies: McpSettingsDependencies,
    ownerScope: CoroutineScope,
): McpSettingsViewModel = DefaultMcpSettingsViewModel(dependencies, ownerScope)

private class DefaultMcpSettingsViewModel(
    private val dependencies: McpSettingsDependencies,
    ownerScope: CoroutineScope,
) : McpSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val mutable = MutableStateFlow(McpSettingsState(
        servers = dependencies.servers.value,
        operationFailure = dependencies.operationFailure.value,
    ))
    override val state: StateFlow<McpSettingsState> = mutable.asStateFlow()
    // Rendezvous: one Settings-lifetime consumer, no global replay or durable URL queue.
    private val effectChannel = Channel<McpSettingsEffect>()
    override val effects: Flow<McpSettingsEffect> = effectChannel.receiveAsFlow()
    private var editor: McpEditHandle? = null
    private var deletion: McpServerHandle? = null
    private val logins = mutableMapOf<String, LoginWork>()

    init {
        scope.launch {
            dependencies.servers.collect { servers ->
                val dialog = mutable.value.dialog
                mutable.value = mutable.value.copy(servers = servers, dialog =
                    if (dialog is McpSettingsDialog.Details) {
                        servers.find { it.serverName == dialog.server.serverName }
                            ?.let { dialog.copy(server = it) } ?: McpSettingsDialog.Hidden
                    } else dialog,
                )
            }
        }
        scope.launch {
            dependencies.operationFailure.collect { mutable.value = mutable.value.copy(operationFailure = it) }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }
    private val active: Boolean get() = owner.isActive && !mutable.value.closed
    override fun add() { if (active) openEditor(null) }
    override fun details(serverName: String) {
        if (!active) return
        val server = mutable.value.servers.find { it.serverName == serverName } ?: return
        clearDialog()
        mutable.value = mutable.value.copy(dialog = McpSettingsDialog.Details(McpDialogToken(), server))
    }
    private fun detail(token: McpDialogToken): McpServerSettingsState? =
        (mutable.value.dialog as? McpSettingsDialog.Details)
            ?.takeIf { active && it.token === token }?.server

    override fun edit(token: McpDialogToken) {
        detail(token)?.let { openEditor(it.serverName) }
    }
    private fun openEditor(name: String?) {
        val handle = safely { dependencies.captureEditor(name) } ?: return
        if (!active) { handle.release(); return }
        clearDialog()
        editor = handle
        mutable.value = mutable.value.copy(dialog = McpSettingsDialog.Editing(
            McpDialogToken(), handle.originalName, handle.initialDraft.editorFields(),
        ))
    }
    override fun requestDelete(token: McpDialogToken) {
        val server = detail(token) ?: return
        val handle = safely { dependencies.captureServer(server.serverName) } ?: return
        if (!active) { handle.release(); return }
        clearDialog()
        deletion = handle
        mutable.value = mutable.value.copy(dialog = McpSettingsDialog.Deleting(McpDialogToken(), server))
    }
    override fun updateDraft(token: McpDialogToken, update: (McpEditorDraft) -> McpEditorDraft) {
        val current = mutable.value.dialog as? McpSettingsDialog.Editing ?: return
        if (active && current.token === token) {
            mutable.value = mutable.value.copy(dialog = current.copy(draft = update(current.draft), error = null))
        }
    }
    override fun save(token: McpDialogToken, environments: List<EnvironmentDescriptor>) {
        val current = mutable.value.dialog as? McpSettingsDialog.Editing ?: return
        if (!active || current.token !== token) return
        val draft = try {
            current.draft.validatedDraft().also { draft ->
                if (draft is McpServerDraft.Stdio) {
                    require(environments.any {
                        it.environmentId.value == draft.configuration.environmentId && it.status != EnvironmentStatus.Revoked
                    }) { "Select an available stdio environment." }
                }
            }
        } catch (failure: IllegalArgumentException) {
            mutable.value = mutable.value.copy(dialog = current.copy(error =
                failure.message ?: "The MCP server configuration is invalid.",
            ))
            return
        }
        val admission = safely { editor?.save(draft) }
            ?: SettingsWriteAdmission.Rejected("The MCP configuration could not be queued.")
        if (!active || mutable.value.dialog.tokenOrNull() !== token) return
        when (admission) {
            SettingsWriteAdmission.Accepted -> clearDialog()
            is SettingsWriteAdmission.Rejected ->
                mutable.value = mutable.value.copy(dialog = current.copy(error = admission.message))
        }
    }
    override fun confirmDelete(token: McpDialogToken) {
        val current = mutable.value.dialog as? McpSettingsDialog.Deleting ?: return
        if (!active || current.token !== token) return
        val admission = safely { deletion?.delete() }
            ?: SettingsWriteAdmission.Rejected("The MCP deletion could not be queued.")
        if (!active || mutable.value.dialog.tokenOrNull() !== token) return
        when (admission) {
            SettingsWriteAdmission.Accepted -> clearDialog()
            is SettingsWriteAdmission.Rejected ->
                mutable.value = mutable.value.copy(dialog = current.copy(error = admission.message))
        }
    }
    override fun setEnabled(token: McpDialogToken, enabled: Boolean) {
        val server = detail(token) ?: return
        val handle = safely { dependencies.captureServer(server.serverName) } ?: return
        try {
            if (!active) return
            when (val admission = safely { handle.setEnabled(enabled) }) {
                is SettingsWriteAdmission.Rejected ->
                    dependencies.reportFailure(IllegalStateException(admission.message))
                else -> Unit
            }
        } finally {
            handle.release()
        }
    }
    override fun reconnect(token: McpDialogToken) {
        val name = detail(token)?.serverName ?: return
        command { dependencies.reconnect(name) }
    }
    override fun logout(token: McpDialogToken) {
        val name = detail(token)?.serverName ?: return
        command { dependencies.logout(name) }
    }
    private fun command(action: suspend () -> Unit) {
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { dependencies.reportFailure(failure) }
        }
    }
    override fun login(token: McpDialogToken) {
        val name = detail(token)?.serverName ?: return
        if (logins[name] != null) return
        val login = LoginWork()
        val work = scope.launch(start = CoroutineStart.LAZY) {
            var attempt: McpSettingsLogin? = null
            try {
                attempt = dependencies.startLogin(name, scope) ?: return@launch
                login.attempt = attempt
                if (login.explicitlyCancelled) {
                    attempt.cancel()
                    return@launch
                }
                if (!active) return@launch
                val redirectUrl = attempt.authorizationUrl
                effectChannel.send(McpSettingsEffect.OpenAuthorizationUrl(
                    name, redirectUrl,
                    // Host effect disposal/failure is release, not an explicit user cancel.
                    cancel = { login.work.cancel() },
                    isActive = { active && logins[name] === login && login.work.isActive },
                    onLaunchFailed = { diagnostic ->
                        if (active && logins[name] === login && login.work.isActive) {
                            login.manual = McpManualAuthorization(
                                name, redirectUrl,
                                isActive = { active && logins[name] === login && login.work.isActive },
                                cancel = {
                                    if (active && logins[name] === login && login.work.isActive) {
                                        login.cancelExplicitly()
                                    }
                                },
                                launchDiagnostic = diagnostic,
                            )
                            bumpAuthorizationRevision()
                        }
                    },
                ))
                attempt.awaitCompletion()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                dependencies.reportFailure(failure)
            } finally {
                if (login.manual != null) {
                    login.manual = null
                    bumpAuthorizationRevision()
                }
                attempt?.release()
            }
        }
        login.work = work
        logins[name] = login
        work.invokeOnCompletion { if (logins[name] === login) logins.remove(name) }
        work.start()
    }
    override fun cancelLogin(token: McpDialogToken) {
        detail(token)?.let { logins[it.serverName]?.cancelExplicitly() }
    }
    override fun manualAuthorizations(): List<McpManualAuthorization> =
        if (active) logins.values.mapNotNull { it.manual } else emptyList()

    private fun bumpAuthorizationRevision() {
        mutable.value = mutable.value.copy(authorizationRevision = mutable.value.authorizationRevision + 1)
    }
    override fun dismiss(token: McpDialogToken) {
        if (active && mutable.value.dialog.tokenOrNull() === token) clearDialog()
    }
    override fun hidePage() { if (active) clearDialog() }
    override fun dismissFailure() { if (active) dependencies.dismissFailure() }
    private fun clearDialog() {
        mutable.value = mutable.value.copy(dialog = McpSettingsDialog.Hidden)
        editor?.release()
        editor = null
        deletion?.release()
        deletion = null
    }
    private inline fun <T> safely(action: () -> T): T? = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        dependencies.reportFailure(failure)
        null
    }
    override fun close() {
        if (mutable.value.closed) return
        clearDialog()
        mutable.value = mutable.value.copy(closed = true)
        effectChannel.close()
        owner.cancel()
    }
}

private class LoginWork {
    lateinit var work: Job
    var attempt: McpSettingsLogin? = null
    var explicitlyCancelled = false
    var manual: McpManualAuthorization? = null

    fun cancelExplicitly() {
        if (explicitlyCancelled) return
        explicitlyCancelled = true
        attempt?.cancel()
        work.cancel()
    }
}

private fun McpSettingsDialog.tokenOrNull(): McpDialogToken? = when (this) {
    McpSettingsDialog.Hidden -> null
    is McpSettingsDialog.Details -> token
    is McpSettingsDialog.Editing -> token
    is McpSettingsDialog.Deleting -> token
}
