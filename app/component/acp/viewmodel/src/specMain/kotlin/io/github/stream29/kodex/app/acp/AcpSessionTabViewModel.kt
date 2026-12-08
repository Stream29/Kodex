package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

public enum class AcpStreamStatus { Loading, Connecting, Live, Reconnecting, AuthenticationExpired }

public data class AcpSessionTabState(
    public val session: AcpSessionSummary? = null,
    public val streamStatus: AcpStreamStatus = AcpStreamStatus.Loading,
    public val streamError: String? = null,
    public val actionError: String? = null,
    public val stopping: Boolean = false,
    public val configuring: Boolean = false,
) {
    public val awaitingRecovery: Boolean get() = session?.awaitingRecovery == true

    /** Stop is available independently of environment reachability. */
    public val canStop: Boolean
        get() = session?.let { it.state is AcpSessionStateValue.Running || awaitingRecovery || it.pendingInputs.isNotEmpty() } == true
}

/**
 * Owns one session ID and four stable child models. Unmounting a view does not close its model.
 * Opening only reads. Stream reconnection resumes after the last consumed record and never
 * replays writes. Closing releases local work without stopping the remote session.
 */
public interface AcpSessionTabViewModel : AutoCloseable {
    public val sessionId: AcpSessionId
    public val state: StateFlow<AcpSessionTabState>
    public val history: AcpHistoryViewModel
    public val historyIndex: AcpHistoryIndexViewModel
    public val askUser: AcpAskUserViewModel
    public val composer: AcpComposerViewModel
    public fun stopSession()
    /** Selects an advertised value by schema ID (including Model, Mode, and Thought Level). */
    public fun setSessionConfig(configId: String, value: String)
    public fun renameSession(title: String)
    public fun setArchived(archived: Boolean)

    /** Applies fields from a successful metadata write without replacing live runtime state. */
    public fun applySessionMetadata(updatedAt: Instant, title: String? = null, archived: Boolean? = null)
}

/** Call intents on the serial frontend scope, which also owns observation and commands. */
public expect fun createAcpSessionTabViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    sessionId: AcpSessionId,
): AcpSessionTabViewModel
