package io.github.stream29.kodex.acp.contract

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * Layer 0: raw stdio byte-stream JSON-RPC transport bound to one device daemon bridge.
 *
 * Enters terminal closed state on WSS disconnect or child exit; never silently reconnects or replays.
 */
public interface AcpTransport : AutoCloseable {
    public val bridgeId: String? get() = null
    public val isOpen: Boolean
    public val incomingLines: Flow<String>
    public suspend fun sendLine(jsonRpcLine: String)
}

/** Result of reading a bounded linear page from ACP session commits. */
@Serializable
public data class AcpReadPage(
    public val sessionId: AcpSessionId,
    public val records: List<AcpCommitRecord>,
    public val latestSeq: Int,
    public val hasMore: Boolean,
)

/** Layer 2: strict 5-state admissibility controller for one ACP session. */
public interface AcpSessionState {
    public val sessionId: AcpSessionId
    public val state: StateFlow<AcpSessionStateValue>
    public val latestSeq: StateFlow<Int>
}

/** Layer 3: multi-instance-ready command router for environment-bound ACP write/control operations. */
public interface AcpEnvironmentCommandRouter {
    public suspend fun spawnSession(
        clientConfigId: String,
        cwd: String,
        configOverrides: Map<String, String> = emptyMap(),
        initialParts: List<AcpPromptPart>? = null,
    ): AcpSessionSummary

    /** Enqueues a prompt. Retry the same request with the same caller-generated ID. */
    public suspend fun submitPrompt(
        sessionId: AcpSessionId,
        parts: List<AcpPromptPart>,
        commandId: String,
    ): AcpSubmitReceipt

    /** Discards queued inputs and parks the session, preserving any unanswered ask. */
    public suspend fun stopSession(sessionId: AcpSessionId): AcpSessionStateValue

    public suspend fun setConfigOption(
        sessionId: AcpSessionId,
        configId: String,
        value: String,
    ): List<AcpConfigOption>
}
