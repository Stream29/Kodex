package io.github.stream29.kodex.app.mcpsettings

import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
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
    private val mutable = MutableStateFlow(McpSettingsState(servers = dependencies.servers.value))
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
    private fun detail(token: McpDialogToken): McpSettingsDialog.Details? =
        (mutable.value.dialog as? McpSettingsDialog.Details)
            ?.takeIf { active && it.token === token }

    private fun updateDetails(token: McpDialogToken, transform: (McpSettingsDialog.Details) -> McpSettingsDialog.Details) {
        val current = detail(token) ?: return
        mutable.value = mutable.value.copy(dialog = transform(current))
    }

    override fun edit(token: McpDialogToken) {
        detail(token)?.takeUnless { it.settingEnabled }?.let { openEditor(it.server.serverName, token) }
    }
    private fun openEditor(name: String?, token: McpDialogToken? = null) {
        val handle = capture(token, "Edit MCP server") {
            checkNotNull(dependencies.captureEditor(name)) { "MCP server '$name' is no longer available." }
        } ?: return
        if (!active) { handle.release(); return }
        clearDialog()
        editor = handle
        mutable.value = mutable.value.copy(dialog = McpSettingsDialog.Editing(
            McpDialogToken(), handle.originalName, handle.initialDraft.editorFields(),
        ))
    }
    override fun requestDelete(token: McpDialogToken) {
        val server = detail(token)?.takeUnless { it.settingEnabled }?.server ?: return
        val handle = captureServer(token, server.serverName, "Delete MCP server") ?: return
        if (!active) { handle.release(); return }
        clearDialog()
        deletion = handle
        mutable.value = mutable.value.copy(dialog = McpSettingsDialog.Deleting(McpDialogToken(), server))
    }
    override fun updateDraft(token: McpDialogToken, update: (McpEditorDraft) -> McpEditorDraft) {
        val current = mutable.value.dialog as? McpSettingsDialog.Editing ?: return
        if (active && current.token === token && !current.saving) {
            mutable.value = mutable.value.copy(dialog = current.copy(draft = update(current.draft), error = null))
        }
    }
    override fun save(token: McpDialogToken, environments: List<EnvironmentDescriptor>) {
        val current = mutable.value.dialog as? McpSettingsDialog.Editing ?: return
        if (!active || current.token !== token || current.saving) return
        val handle = editor ?: return
        val draft = try {
            current.draft.validatedDraft().also { draft ->
                require(draft.serverName == current.originalName ||
                    dependencies.servers.value.none { it.serverName == draft.serverName }) {
                    "An MCP server named '${draft.serverName}' already exists."
                }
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
        mutable.value = mutable.value.copy(dialog = current.copy(saving = true, error = null))
        write(token, "Save MCP server", { error -> current.copy(error = error) }) {
            handle.save(draft)
        }
    }
    override fun confirmDelete(token: McpDialogToken) {
        val current = mutable.value.dialog as? McpSettingsDialog.Deleting ?: return
        if (!active || current.token !== token || current.deleting) return
        val handle = deletion ?: return
        mutable.value = mutable.value.copy(dialog = current.copy(deleting = true, error = null))
        write(token, "Delete MCP server", { error -> current.copy(error = error) }) {
            handle.delete()
        }
    }
    private fun write(
        token: McpDialogToken,
        operation: String,
        restore: (String?) -> McpSettingsDialog,
        action: suspend () -> Unit,
    ) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var error: String? = null
            try {
                action()
                ensureActive()
                if (active && mutable.value.dialog.tokenOrNull() === token) clearDialog()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ensureActive()
                error = failure.settingsDiagnostic(operation)
            } finally {
                if (active && mutable.value.dialog.tokenOrNull() === token) {
                    mutable.value = mutable.value.copy(dialog = restore(error))
                }
            }
        }
    }
    private fun captureServer(token: McpDialogToken, name: String, operation: String): McpServerHandle? =
        capture(token, operation) {
            checkNotNull(dependencies.captureServer(name)) { "MCP server '$name' is no longer available." }
        }

    override fun setEnabled(token: McpDialogToken, enabled: Boolean) {
        val current = detail(token) ?: return
        if (current.settingEnabled || current.server.enabled == enabled) return
        val operation = if (enabled) "Enable MCP server" else "Disable MCP server"
        val handle = captureServer(token, current.server.serverName, operation) ?: return
        if (detail(token) == null) { handle.release(); return }
        updateDetails(token) { it.copy(settingEnabled = true, error = null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                handle.setEnabled(enabled)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ensureActive()
                updateDetails(token) { it.copy(error = failure.settingsDiagnostic(operation)) }
            } finally {
                handle.release()
                updateDetails(token) { it.copy(settingEnabled = false) }
            }
        }
    }
    override fun reconnect(token: McpDialogToken) {
        val name = detail(token)?.server?.serverName ?: return
        command(token, "Reconnect MCP server") { dependencies.reconnect(name) }
    }
    override fun logout(token: McpDialogToken) {
        val name = detail(token)?.server?.serverName ?: return
        command(token, "Log out of MCP server") { dependencies.logout(name) }
    }
    private fun command(token: McpDialogToken, operation: String, action: suspend () -> Unit) {
        updateDetails(token) { it.copy(error = null) }
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) {
                ensureActive()
                updateDetails(token) { it.copy(error = failure.settingsDiagnostic(operation)) }
            }
        }
    }
    override fun login(token: McpDialogToken) {
        val name = detail(token)?.server?.serverName ?: return
        if (logins[name] != null || sharedLogin(name) != null) return
        updateDetails(token) { it.copy(error = null) }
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
                ensureActive()
                updateDetails(token) { it.copy(error = failure.settingsDiagnostic("Log in to MCP server")) }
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
        val registration = ActiveMcpLogin(dependencies.loginOwner, name, login)
        activeMcpLogins.update { it + registration }
        work.invokeOnCompletion {
            if (logins[name] === login) logins.remove(name)
            activeMcpLogins.update { it - registration }
        }
        work.start()
    }

    private fun sharedLogin(name: String): LoginWork? =
        activeMcpLogins.value.firstOrNull { it.application === dependencies.loginOwner && it.name == name }?.work

    override fun cancelLogin(token: McpDialogToken) {
        val server = detail(token)?.server ?: return
        val login = sharedLogin(server.serverName)
        if (login != null) {
            login.cancelExplicitly()
        } else if (server.authentication == McpAuthenticationState.Authorizing) {
            updateDetails(token) {
                it.copy(error = "The sign-in attempt for MCP server '${server.serverName}' is not available in this client. Cancel it from the client that started it.")
            }
        }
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
    private fun clearDialog() {
        mutable.value = mutable.value.copy(dialog = McpSettingsDialog.Hidden)
        editor?.release()
        editor = null
        deletion?.release()
        deletion = null
    }
    private inline fun <T> capture(token: McpDialogToken?, operation: String, action: () -> T): T? = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        if (active && token == null) dependencies.reportFailure(failure)
        if (token != null) updateDetails(token) { it.copy(error = failure.settingsDiagnostic(operation)) }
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

// The exact application identity scopes an OAuth attempt, independently of diagnostics.
private class ActiveMcpLogin(val application: Any, val name: String, val work: LoginWork)
private val activeMcpLogins = MutableStateFlow<List<ActiveMcpLogin>>(emptyList())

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
