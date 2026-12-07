package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

public data class AcpDirectoryGroup(
    public val cwd: String,
    public val sessions: List<AcpSessionSummary>,
    public val title: String = acpDirectoryBasename(cwd),
    public val disambiguation: String? = null,
)

/** Top-level ACP catalog group (`client → path → session`), keyed by [clientConfigId]. */
public data class AcpEnvironmentGroup(
    public val clientConfigId: String,
    public val environmentName: String,
    public val online: Boolean,
    public val directories: List<AcpDirectoryGroup>,
    public val displayName: String = environmentName,
    public val showArchived: Boolean = false,
) {
    public val groupId: String get() = "client:$clientConfigId"
}

public fun acpDirectoryBasename(cwd: String): String {
    val trimmed = cwd.trimEnd('/', '\\')
    if (trimmed.isEmpty() || trimmed.length == 2 && trimmed[0].isLetter() && trimmed[1] == ':' && trimmed != cwd) {
        return cwd
    }
    return trimmed.substring(maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\')) + 1)
}

public data class AcpCatalogState(
    public val groups: List<AcpEnvironmentGroup> = emptyList(),
    public val loading: Boolean = true,
    public val loadError: String? = null,
    public val actionError: String? = null,
)

/**
 * Loads on creation. Archive visibility is local to each group and does not reload the catalog.
 * Mutations target a visible ID and reload after success. The owner, not the renderer,
 * confirms destructive actions before calling [deleteSession].
 */
public interface AcpCatalogViewModel : AutoCloseable {
    public val state: StateFlow<AcpCatalogState>
    public fun refresh()
    public fun toggleGroupArchived(groupId: String)
    public fun openSession(sessionId: AcpSessionId)
    public fun requestNewSession()
    public fun requestNewSessionForClient(clientConfigId: String, cwd: String? = null)
    public fun stopSession(sessionId: AcpSessionId)
    public fun renameSession(sessionId: AcpSessionId, title: String)
    public fun setArchived(sessionId: AcpSessionId, archived: Boolean)
    public fun deleteSession(sessionId: AcpSessionId)
}

/** Call intents on the serial frontend scope. Closing cancels local work, not backend sessions. */
public expect fun createAcpCatalogViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    onOpenSession: (AcpSessionId) -> Unit,
    onNewSession: () -> Unit,
    onNewSessionForClient: (clientConfigId: String, cwd: String?) -> Unit,
): AcpCatalogViewModel
