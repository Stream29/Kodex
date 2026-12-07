package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public actual fun createAcpCatalogViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    onOpenSession: (AcpSessionId) -> Unit,
    onNewSession: () -> Unit,
    onNewSessionForClient: (clientConfigId: String, cwd: String?) -> Unit,
): AcpCatalogViewModel = AcpCatalogViewModelImpl(scope, business, onOpenSession, onNewSession, onNewSessionForClient)

private class AcpCatalogViewModelImpl(
    scope: CoroutineScope,
    private val business: AcpBusiness,
    private val onOpenSession: (AcpSessionId) -> Unit,
    private val onNewSession: () -> Unit,
    private val onNewSessionForClient: (String, String?) -> Unit,
) : AcpViewModelOwner(scope), AcpCatalogViewModel {
    private val model = MutableStateFlow(AcpCatalogState())
    private val mutations = Mutex()
    private var read: Job? = null
    private var loadedGroups = emptyList<AcpEnvironmentGroup>()
    private val groupsShowingArchived = mutableSetOf<String>()
    override val state = model.asStateFlow()

    init {
        refresh()
        this.scope.launch { observeCatalog() }
    }

    private suspend fun observeCatalog() {
        var lastNonce: Long? = null
        while (active) {
            try {
                business.streamCatalogNonce().collect { nonce ->
                    val previous = lastNonce
                    lastNonce = nonce
                    if (previous != null && previous != nonce) {
                        // Don't cancel an initial, manual, or post-mutation read for an invalidation.
                        while (true) {
                            val pending = read?.takeUnless { it.isCompleted } ?: break
                            pending.join()
                        }
                        refresh(silent = true)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the last catalog visible while reconnecting.
            }
            delay(1_000L)
        }
    }

    override fun refresh() = refresh(silent = false)

    private fun refresh(silent: Boolean) {
        if (!active) return
        read?.cancel()
        model.update { it.copy(loading = !silent || it.groups.isEmpty(), loadError = null) }
        read = scope.launch {
            reportAcpFailure({ error -> model.update { it.copy(loading = false, loadError = error) } }) {
                val (sessions, clients) = coroutineScope {
                    val sessionsDeferred = async { business.listSessions(includeArchived = true) }
                    val clientsDeferred = async { business.listClientConfigs() }
                    sessionsDeferred.await() to clientsDeferred.await()
                }
                ensureActive()
                loadedGroups = buildAcpGroups(sessions, clients)
                model.update { it.copy(groups = visibleGroups(), loading = false) }
            }
        }
    }

    override fun toggleGroupArchived(groupId: String) {
        if (!active || loadedGroups.none { it.groupId == groupId }) return
        if (!groupsShowingArchived.add(groupId)) groupsShowingArchived.remove(groupId)
        model.update { it.copy(groups = visibleGroups()) }
    }

    private fun visibleGroups(): List<AcpEnvironmentGroup> = loadedGroups.map { group ->
        if (group.groupId in groupsShowingArchived) group.copy(showArchived = true)
        else group.copy(directories = group.directories.mapNotNull { directory ->
            val sessions = directory.sessions.filterNot { it.archived }
            if (sessions.isEmpty()) null else directory.copy(sessions = sessions)
        })
    }

    override fun openSession(sessionId: AcpSessionId) {
        if (active && find(sessionId) != null) onOpenSession(sessionId)
    }

    override fun requestNewSession() {
        if (active) onNewSession()
    }

    override fun requestNewSessionForClient(clientConfigId: String, cwd: String?) {
        if (!active) return
        val group = model.value.groups.firstOrNull { it.clientConfigId == clientConfigId } ?: return
        if (cwd != null && group.directories.none { it.cwd == cwd }) return
        onNewSessionForClient(clientConfigId, cwd)
    }

    override fun stopSession(sessionId: AcpSessionId) = mutate(sessionId) { session ->
        val running = session.state as? AcpSessionStateValue.Running
        if (session.online &&
            (session.pendingInputCount > 0 || running != null && running.phase != AcpRunningPhase.Cancelling)
        ) {
            business.stopSession(sessionId)
        }
    }

    override fun renameSession(sessionId: AcpSessionId, title: String) = mutate(sessionId) { session ->
        if (title.isNotBlank() && session.title != title.trim()) business.renameSession(sessionId, title.trim())
    }

    override fun setArchived(sessionId: AcpSessionId, archived: Boolean) = mutate(sessionId) { session ->
        if (session.archived != archived) business.setArchived(sessionId, archived)
    }

    override fun deleteSession(sessionId: AcpSessionId) = mutate(sessionId) { session ->
        check(session.state !is AcpSessionStateValue.Running) { "Stop the ACP session before deleting it." }
        check(business.deleteSession(sessionId)) { "ACP session was not deleted." }
    }

    private fun find(sessionId: AcpSessionId): AcpSessionSummary? =
        model.value.groups.asSequence()
            .flatMap { it.directories.asSequence() }
            .flatMap { it.sessions.asSequence() }
            .firstOrNull { it.sessionId == sessionId }

    private fun mutate(sessionId: AcpSessionId, action: suspend (AcpSessionSummary) -> Unit) {
        if (!active || find(sessionId) == null) return
        scope.launch {
            mutations.withLock {
                val session = find(sessionId) ?: return@withLock
                model.update { it.copy(actionError = null) }
                reportAcpFailure({ error -> model.update { it.copy(actionError = error) } }) {
                    action(session)
                    ensureActive()
                    // Re-read under the same mutation lock so a queued action sees the result.
                    refresh()
                    read?.join()
                }
            }
        }
    }
}

private fun buildAcpGroups(
    sessions: List<AcpSessionSummary>,
    clients: List<AcpClientConfig>,
): List<AcpEnvironmentGroup> {
    val clientsById = clients.associateBy { it.id }
    val sessionsByClient = sessions.groupBy { it.clientConfigId }
    return (sessionsByClient.keys + clientsById.keys).map { clientId ->
        val client = clientsById[clientId]
        val entries = sessionsByClient[clientId].orEmpty()
        // The lists are fetched independently. A session still identifies its client if the
        // config list was read before that client appeared.
        val session = entries.firstOrNull()
        val environmentName = client?.environmentName?.takeIf { it.isNotBlank() }
            ?: session?.environmentName.orEmpty()
        val byCwd = entries.groupBy { it.cwd }
        val disambiguations = acpDirectoryDisambiguations(byCwd.keys.toList())
        AcpEnvironmentGroup(
            clientConfigId = clientId,
            environmentName = environmentName,
            online = client?.online ?: entries.any { it.online },
            directories = byCwd.map { (cwd, inDirectory) ->
                AcpDirectoryGroup(
                    cwd = cwd,
                    sessions = inDirectory,
                    title = acpDirectoryBasename(cwd),
                    disambiguation = disambiguations[cwd],
                )
            },
            displayName = (client?.name ?: session?.clientName).orEmpty().ifBlank { environmentName },
        )
    }
}

private val AcpPathSegment = Regex("[^/\\\\]+")

private fun acpDirectoryDisambiguations(cwds: List<String>): Map<String, String?> {
    val byTitle = cwds.groupBy(::acpDirectoryBasename)
    return buildMap {
        byTitle.forEach { (_, paths) ->
            if (paths.size == 1) {
                put(paths.single(), null)
                return@forEach
            }
            val candidates = paths.associateWith(::acpParentSuffixes)
            val frequencies = mutableMapOf<String, Int>()
            candidates.values.forEach { suffixes ->
                suffixes.forEach { suffix -> frequencies[suffix] = frequencies.getOrElse(suffix) { 0 } + 1 }
            }
            paths.forEach { path ->
                put(path, candidates.getValue(path).firstOrNull { frequencies[it] == 1 } ?: path)
            }
        }
    }
}

private fun acpParentSuffixes(path: String): Set<String> {
    val trimmed = path.trimEnd('/', '\\')
    val basename = AcpPathSegment.findAll(trimmed).lastOrNull() ?: return emptySet()
    val parentWithSeparator = trimmed.substring(0, basename.range.first)
    val parent = parentWithSeparator.trimEnd('/', '\\')
    return buildSet {
        AcpPathSegment.findAll(parent).toList().asReversed().forEach { add(parent.substring(it.range.first)) }
        if (parentWithSeparator.isNotEmpty()) {
            val driveRoot = parent.length == 2 && parent[0].isLetter() && parent[1] == ':'
            add(if (parent.isEmpty() || driveRoot) parentWithSeparator else parent)
        }
    }
}
