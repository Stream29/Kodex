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

/** Layer 1a: PostgreSQL store for per-source ACP default configurations (`acp_configs`). */
public interface AcpConfigStore {
    public suspend fun listConfigs(): List<AcpSourceConfig>
    public suspend fun getConfig(provider: AcpProvider): AcpSourceConfig?
    public suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>): AcpSourceConfig
}

/** Result of submitting a prompt to an ACP session (always non-blocking accept-and-return). */
@Serializable
public data class AcpSubmitResult(
    public val sessionId: AcpSessionId,
    public val messageId: String,
    public val queued: Boolean,
    public val state: AcpSessionStateValue,
)

/** Result of reading a bounded page of events from PostgreSQL `acp_session_events`. */
@Serializable
public data class AcpEventPage(
    public val sessionId: AcpSessionId,
    public val records: List<AcpRecord>,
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
        environmentId: String? = null,
        provider: AcpProvider,
        cwd: String,
        configOverrides: Map<String, String> = emptyMap(),
        initialParts: List<AcpPromptPart>? = null,
        clientConfigId: String? = null,
    ): AcpSessionSummary

    public suspend fun submitPrompt(
        sessionId: AcpSessionId,
        parts: List<AcpPromptPart>,
    ): AcpSubmitResult

    public suspend fun stopSession(sessionId: AcpSessionId): AcpSessionStateValue

    public suspend fun setConfigOption(
        sessionId: AcpSessionId,
        configId: String,
        value: String,
    ): List<AcpConfigOption>
}
