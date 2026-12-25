package io.github.stream29.kodex.app.mcpsettings

import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.app.settings.contract.ResourcePageContext
import io.github.stream29.kodex.cli.settings.ResourcesTab
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.isActive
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
    private val lifetime = CoroutineScope(ownerScope.coroutineContext + owner)
    private val scope = CoroutineScope(lifetime.coroutineContext + Job(owner))
    private var context = ResourcePageContext(SettingsNavState(), null)
    private val writeScope get() = context.writeScope.takeIf { context.tab == ResourcesTab.Mcp }
    private val mutable = MutableStateFlow(McpSettingsState(servers = emptyList()))
    override val state: StateFlow<McpSettingsState> = mutable.asStateFlow()
    // Rendezvous: one Settings-lifetime consumer, no global replay or durable URL queue.
    private val effectChannel = Channel<McpSettingsEffect>()
    override val effects: Flow<McpSettingsEffect> = effectChannel.receiveAsFlow()
    private var editor: McpEditHandle? = null
    private var deletion: McpServerHandle? = null
    private var defaultRedirectJob: Job? = null
    private var redirectAutoFillToken: McpDialogToken? = null
    private var oauthRedirectTouched: Boolean = false
    private val logins = mutableMapOf<String, LoginWork>()

    override fun setContext(nav: SettingsNavState, user: UserContext?) {
        val next = ResourcePageContext(nav, user)
        if (!active || context == next) return
        clearDialog()
        scope.coroutineContext.cancelChildren()
        logins.clear()
        context = next
        mutable.value = McpSettingsState(servers = scopedServers(), canWrite = writeScope != null)
    }

    override fun bindingTargets(environments: List<EnvironmentDescriptor>): List<EnvironmentDescriptor> =
        context.bindingTargets(environments)

    private fun scopedServers(): List<McpServerSettingsState> {
        if (context.tab != ResourcesTab.Mcp) return emptyList()
        return dependencies.servers.value.filter { context.owns(it.owner) }.map { server ->
            if (writeScope != null && !server.readOnly && server.serverId != null) return@map server
            val auth = if (server.authentication is McpAuthenticationState.Failed) {
                McpAuthenticationState.Failed("Sign-in failed")
            } else server.authentication
            val status = when (val current = server.status) {
                is McpServerSettingsStatus.AuthenticationBlocked -> McpServerSettingsStatus.AuthenticationBlocked(auth)
                is McpServerSettingsStatus.Failed -> current.copy(diagnostic = null)
                else -> current
            }
            server.copy(readOnly = true, status = status, authentication = auth, streamableHttpUrl = null,
                stdioCommand = null, headerNames = emptyList(), oauth = null, description = "")
        }
    }

    private fun writable(name: String) = mutable.value.servers.firstOrNull {
        it.serverName == name && !it.readOnly && context.owns(it.owner) && writeScope != null
    }

    init {
        lifetime.launch {
            dependencies.servers.collect {
                val servers = scopedServers()
                val byName = servers.associateBy { it.serverName }
                for (old in mutable.value.servers) {
                    val latest = byName[old.serverName]
                    if (old.readOnly || (latest != null && !latest.readOnly && latest.serverId == old.serverId)) continue
                    logins.remove(old.serverName)?.work?.cancel()
                    if (isServerMutatingInDialog(old.serverName)) clearDialog()
                }
                mutable.update { current ->
                    val nextRoute = when (val r = current.route) {
                        McpSettingsRoute.Overview -> McpSettingsRoute.Overview
                        is McpSettingsRoute.Detail ->
                            if (servers.any { it.serverName == r.serverName && it.serverId == r.serverId }) r else McpSettingsRoute.Overview
                    }
                    val nextReturnFocus = current.returnFocusServerName?.takeIf { name ->
                        servers.any { it.serverName == name }
                    }
                    current.copy(
                        servers = servers,
                        route = nextRoute,
                        returnFocusServerName = nextReturnFocus,
                    )
                }
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }
    private val active: Boolean get() = owner.isActive && !mutable.value.closed

    private fun isDialogBusy(): Boolean = when (val d = mutable.value.dialog) {
        McpSettingsDialog.Hidden -> false
        is McpSettingsDialog.Editing -> d.saving
        is McpSettingsDialog.Deleting -> d.deleting
    }

    private fun isServerMutatingInDialog(serverName: String): Boolean = when (val d = mutable.value.dialog) {
        McpSettingsDialog.Hidden -> false
        is McpSettingsDialog.Editing -> d.originalName == serverName
        is McpSettingsDialog.Deleting -> d.server.serverName == serverName
    }

    private fun updateDetailError(serverName: String, error: String?) {
        mutable.update { current ->
            val detail = current.route as? McpSettingsRoute.Detail
            if (detail != null && detail.serverName == serverName) {
                current.copy(route = detail.copy(error = error))
            } else {
                current
            }
        }
    }

    private fun reportServerError(serverName: String, operation: String, failure: Throwable) {
        val detail = mutable.value.route as? McpSettingsRoute.Detail
        if (detail != null && detail.serverName == serverName) {
            updateDetailError(serverName, failure.settingsDiagnostic(operation))
        } else {
            dependencies.reportFailure(failure)
        }
    }

    override fun add() {
        if (!active || isDialogBusy()) return
        openEditor(null)
    }

    override fun openDetail(serverName: String) {
        if (!active || isDialogBusy()) return
        val server = mutable.value.servers.find { it.serverName == serverName } ?: return
        clearDialog()
        mutable.update {
            it.copy(
                route = McpSettingsRoute.Detail(serverName, serverId = server.serverId),
                returnFocusServerName = null,
            )
        }
    }

    override fun navigateToOverview() {
        if (!active || isDialogBusy()) return
        val previous = (mutable.value.route as? McpSettingsRoute.Detail)?.serverName
        clearDialog()
        mutable.update {
            it.copy(
                route = McpSettingsRoute.Overview,
                returnFocusServerName = previous,
            )
        }
    }

    override fun handleEscape(): Boolean {
        if (!active) return false
        val currentDialog = mutable.value.dialog
        if (currentDialog != McpSettingsDialog.Hidden) {
            currentDialog.tokenOrNull()?.let(::dismiss)
            return true
        }
        if (mutable.value.route is McpSettingsRoute.Detail) {
            navigateToOverview()
            return true
        }
        return false
    }

    override fun dismissDetailError() {
        if (!active) return
        val detail = mutable.value.route as? McpSettingsRoute.Detail ?: return
        mutable.update { it.copy(route = detail.copy(error = null)) }
    }

    override fun edit(serverName: String) {
        if (!active || isDialogBusy()) return
        if (serverName in mutable.value.pendingServers) return
        if (mutable.value.servers.none { it.serverName == serverName }) return
        openEditor(serverName)
    }

    private fun openEditor(name: String?) {
        val targetScope = writeScope ?: return
        val target = name?.let { writable(it) ?: return }
        val handle = capture(name, "Edit MCP server") {
            checkNotNull(dependencies.captureEditor(target, targetScope)) { "MCP server '$name' is no longer available." }
        } ?: return
        if (!active) { handle.release(); return }
        clearDialog()
        editor = handle
        val dialogToken = McpDialogToken()
        mutable.update {
            it.copy(
                dialog = McpSettingsDialog.Editing(
                    dialogToken, handle.originalName, handle.initialDraft.editorFields(),
                ),
            )
        }
        val eligible = handle.initialDraft == null ||
            (handle.initialDraft as? McpServerDraft.StreamableHttp)?.configuration?.oauth == null
        if (eligible) {
            redirectAutoFillToken = dialogToken
            oauthRedirectTouched = false
            defaultRedirectJob = scope.launch {
                val resolvedUri = try {
                    dependencies.defaultOAuthRedirectUri()?.trim()?.takeIf(String::isNotEmpty)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                } ?: return@launch
                if (!active || redirectAutoFillToken !== dialogToken || oauthRedirectTouched) return@launch
                mutable.update { state ->
                    val current = state.dialog as? McpSettingsDialog.Editing ?: return@update state
                    if (current.token !== dialogToken || current.saving || current.draft.oauthRedirect.isNotEmpty()) {
                        return@update state
                    }
                    state.copy(
                        dialog = current.copy(
                            draft = current.draft.copy(oauthRedirect = resolvedUri),
                            defaultOAuthRedirectUri = resolvedUri,
                        ),
                    )
                }
            }
        }
    }

    override fun requestDelete(serverName: String) {
        if (!active || isDialogBusy()) return
        if (serverName in mutable.value.pendingServers) return
        val server = mutable.value.servers.find { it.serverName == serverName } ?: return
        val handle = captureServer(server.serverName, "Delete MCP server") ?: return
        if (!active) { handle.release(); return }
        clearDialog()
        deletion = handle
        mutable.update {
            it.copy(dialog = McpSettingsDialog.Deleting(McpDialogToken(), server))
        }
    }

    override fun updateDraft(token: McpDialogToken, update: (McpEditorDraft) -> McpEditorDraft) {
        val current = mutable.value.dialog as? McpSettingsDialog.Editing ?: return
        if (active && current.token === token && !current.saving) {
            val next = update(current.draft)
            if (redirectAutoFillToken === token && next.oauthRedirect != current.draft.oauthRedirect) {
                oauthRedirectTouched = true
            }
            mutable.update { it.copy(dialog = current.copy(draft = next, error = null)) }
        }
    }

    override fun save(token: McpDialogToken, environments: List<EnvironmentDescriptor>) {
        val current = mutable.value.dialog as? McpSettingsDialog.Editing ?: return
        if (!active || current.token !== token || current.saving) return
        val handle = editor ?: return
        val draft = try {
            current.draft.validatedDraft(current.originalName).also { draft ->
                require(draft.serverName == current.originalName ||
                    dependencies.servers.value.none { it.serverName == draft.serverName }) {
                    "An MCP server named '${draft.serverName}' already exists."
                }
                if (draft is McpServerDraft.Stdio) {
                    require(bindingTargets(environments).any {
                        it.environmentId.value == draft.configuration.environmentId
                    }) { "Select an available stdio environment." }
                }
            }
        } catch (failure: IllegalArgumentException) {
            mutable.update {
                it.copy(
                    dialog = current.copy(
                        error = failure.message ?: "The MCP server configuration is invalid.",
                    ),
                )
            }
            return
        }
        val lockedNames = setOfNotNull(current.originalName, draft.serverName)
        mutable.update {
            it.copy(
                pendingServers = it.pendingServers + lockedNames,
                dialog = current.copy(saving = true, error = null),
            )
        }
        write(
            token = token,
            operation = "Save MCP server",
            lockedNames = lockedNames,
            onSuccess = {
                val orig = current.originalName
                if (orig != null && orig != draft.serverName) {
                    mutable.update { state ->
                        val detail = state.route as? McpSettingsRoute.Detail
                        if (detail != null && detail.serverName == orig) {
                            state.copy(route = detail.copy(serverName = draft.serverName, error = null))
                        } else {
                            state
                        }
                    }
                }
            },
            restore = { error -> current.copy(error = error) },
        ) {
            handle.save(draft)
        }
    }

    override fun confirmDelete(token: McpDialogToken) {
        val current = mutable.value.dialog as? McpSettingsDialog.Deleting ?: return
        if (!active || current.token !== token || current.deleting) return
        val handle = deletion ?: return
        val targetName = current.server.serverName
        val lockedNames = setOf(targetName)
        mutable.update {
            it.copy(
                pendingServers = it.pendingServers + lockedNames,
                dialog = current.copy(deleting = true, error = null),
            )
        }
        write(
            token = token,
            operation = "Delete MCP server",
            lockedNames = lockedNames,
            onSuccess = {
                mutable.update { state ->
                    val detail = state.route as? McpSettingsRoute.Detail
                    val nextRoute = if (detail != null && detail.serverName == targetName) {
                        McpSettingsRoute.Overview
                    } else {
                        state.route
                    }
                    state.copy(
                        route = nextRoute,
                        returnFocusServerName = if (state.returnFocusServerName == targetName) null else state.returnFocusServerName,
                    )
                }
            },
            restore = { error -> current.copy(error = error) },
        ) {
            handle.delete()
        }
    }

    private fun write(
        token: McpDialogToken,
        operation: String,
        lockedNames: Set<String>,
        onSuccess: () -> Unit = {},
        restore: (String?) -> McpSettingsDialog,
        action: suspend () -> Unit,
    ) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var error: String? = null
            try {
                action()
                ensureActive()
                if (active) onSuccess()
                if (active && mutable.value.dialog.tokenOrNull() === token) clearDialog()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ensureActive()
                error = failure.settingsDiagnostic(operation)
            } finally {
                if (isActive) mutable.update { state ->
                    val nextDialog = if (active && state.dialog.tokenOrNull() === token) {
                        restore(error)
                    } else {
                        state.dialog
                    }
                    state.copy(
                        pendingServers = state.pendingServers - lockedNames,
                        dialog = nextDialog,
                    )
                }
            }
        }
    }

    private fun captureServer(name: String, operation: String): McpServerHandle? {
        val server = writable(name) ?: return null
        val targetScope = writeScope ?: return null
        return capture(name, operation) {
            checkNotNull(dependencies.captureServer(server, targetScope)) { "MCP server '$name' is no longer available." }
        }
    }

    override fun setEnabled(serverName: String, enabled: Boolean) {
        if (!active) return
        if (serverName in mutable.value.pendingServers || isServerMutatingInDialog(serverName)) return
        val server = mutable.value.servers.find { it.serverName == serverName } ?: return
        if (server.enabled == enabled) return
        val operation = if (enabled) "Enable MCP server" else "Disable MCP server"
        // Bind the original ID and owner before queuing the write.
        val handle = captureServer(serverName, operation) ?: return
        if (!active || serverName in mutable.value.pendingServers || isServerMutatingInDialog(serverName)) {
            handle.release()
            return
        }
        mutable.update { state ->
            val detail = state.route as? McpSettingsRoute.Detail
            val nextRoute = if (detail != null && detail.serverName == serverName) {
                detail.copy(error = null)
            } else {
                state.route
            }
            state.copy(
                pendingServers = state.pendingServers + serverName,
                route = nextRoute,
            )
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                handle.setEnabled(enabled)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ensureActive()
                reportServerError(serverName, operation, failure)
            } finally {
                handle.release()
                if (isActive) mutable.update { it.copy(pendingServers = it.pendingServers - serverName) }
            }
        }
    }

    override fun reconnect(serverName: String) {
        if (!active) return
        if (serverName in mutable.value.reconnectingServers) return
        val server = writable(serverName) ?: return
        val targetScope = writeScope ?: return
        // Independent runtime command: never enters the write queue or pendingServers.
        mutable.update { state ->
            val detail = state.route as? McpSettingsRoute.Detail
            val nextRoute = if (detail != null && detail.serverName == serverName) {
                detail.copy(error = null)
            } else {
                state.route
            }
            state.copy(
                reconnectingServers = state.reconnectingServers + serverName,
                route = nextRoute,
            )
        }
        scope.launch {
            try {
                dependencies.reconnect(server, targetScope)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ensureActive()
                reportServerError(serverName, "Reconnect MCP server", failure)
            } finally {
                if (isActive) mutable.update { it.copy(reconnectingServers = it.reconnectingServers - serverName) }
            }
        }
    }

    override fun logout(serverName: String) {
        if (!active) return
        val server = writable(serverName) ?: return
        val targetScope = writeScope ?: return
        updateDetailError(serverName, null)
        scope.launch {
            try {
                dependencies.logout(server, targetScope)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                ensureActive()
                reportServerError(serverName, "Log out of MCP server", failure)
            }
        }
    }

    override fun login(serverName: String) {
        if (!active) return
        val server = writable(serverName) ?: return
        val targetScope = writeScope ?: return
        if (logins[serverName] != null || sharedLogin(server) != null) return
        updateDetailError(serverName, null)
        val login = LoginWork()
        val work = scope.launch(start = CoroutineStart.LAZY) {
            var attempt: McpSettingsLogin? = null
            try {
                attempt = dependencies.startLogin(server, scope, targetScope) ?: return@launch
                login.attempt = attempt
                if (login.explicitlyCancelled) {
                    attempt.cancel()
                    return@launch
                }
                ensureActive()
                if (!active || logins[serverName] !== login) return@launch
                val redirectUrl = attempt.authorizationUrl
                effectChannel.send(McpSettingsEffect.OpenAuthorizationUrl(
                    serverName, redirectUrl,
                    // Host effect disposal/failure is release, not an explicit user cancel.
                    cancel = { login.work.cancel() },
                    isActive = { active && logins[serverName] === login && login.work.isActive },
                    onLaunchFailed = { diagnostic ->
                        if (active && logins[serverName] === login && login.work.isActive) {
                            login.manual = McpManualAuthorization(
                                serverName, redirectUrl,
                                isActive = { active && logins[serverName] === login && login.work.isActive },
                                cancel = {
                                    if (active && logins[serverName] === login && login.work.isActive) {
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
                reportServerError(serverName, "Log in to MCP server", failure)
            } finally {
                if (login.manual != null) {
                    login.manual = null
                    bumpAuthorizationRevision()
                }
                attempt?.release()
            }
        }
        login.work = work
        logins[serverName] = login
        val registration = ActiveMcpLogin(dependencies.loginOwner, server.owner, server.serverId, login)
        activeMcpLogins.update { it + registration }
        work.invokeOnCompletion {
            if (logins[serverName] === login) logins.remove(serverName)
            activeMcpLogins.update { it - registration }
        }
        work.start()
    }

    private fun sharedLogin(server: McpServerSettingsState): LoginWork? =
        activeMcpLogins.value.firstOrNull {
            it.application === dependencies.loginOwner && it.owner == server.owner && it.id == server.serverId
        }?.work

    override fun cancelLogin(serverName: String) {
        if (!active) return
        val server = writable(serverName) ?: return
        val login = sharedLogin(server)
        if (login != null) {
            login.cancelExplicitly()
        } else if (server.authentication == McpAuthenticationState.Authorizing) {
            updateDetailError(
                server.serverName,
                "The sign-in attempt for MCP server '${server.serverName}' is not available in this client. Cancel it from the client that started it.",
            )
        }
    }

    override fun manualAuthorizations(): List<McpManualAuthorization> =
        if (active) logins.values.mapNotNull { it.manual } else emptyList()

    private fun bumpAuthorizationRevision() {
        mutable.update { it.copy(authorizationRevision = it.authorizationRevision + 1) }
    }

    override fun dismiss(token: McpDialogToken) {
        val current = mutable.value.dialog
        if (!active || current.tokenOrNull() !== token) return
        if ((current as? McpSettingsDialog.Editing)?.saving == true) return
        if ((current as? McpSettingsDialog.Deleting)?.deleting == true) return
        clearDialog()
    }

    override fun hidePage() { if (active) clearDialog() }

    private fun clearDialog() {
        defaultRedirectJob?.cancel()
        defaultRedirectJob = null
        redirectAutoFillToken = null
        oauthRedirectTouched = false
        mutable.update { it.copy(dialog = McpSettingsDialog.Hidden) }
        editor?.release()
        editor = null
        deletion?.release()
        deletion = null
    }

    private inline fun <T> capture(serverName: String?, operation: String, action: () -> T): T? = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        if (active) {
            if (serverName != null) reportServerError(serverName, operation, failure)
            else dependencies.reportFailure(failure)
        }
        null
    }

    override fun close() {
        if (mutable.value.closed) return
        clearDialog()
        mutable.update {
            it.copy(
                closed = true,
                route = McpSettingsRoute.Overview,
                pendingServers = emptySet(),
                reconnectingServers = emptySet(),
            )
        }
        effectChannel.close()
        owner.cancel()
    }
}

// The exact application identity scopes an OAuth attempt, independently of diagnostics.
private class ActiveMcpLogin(val application: Any, val owner: ResourceOwner?, val id: String?, val work: LoginWork)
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
    is McpSettingsDialog.Editing -> token
    is McpSettingsDialog.Deleting -> token
}
