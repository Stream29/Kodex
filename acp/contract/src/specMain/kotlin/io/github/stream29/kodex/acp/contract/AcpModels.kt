@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlin.jvm.JvmInline
import kotlin.time.Instant

/** Canonical JSON codec for ACP contract models and wire payloads. */
public val AcpContractJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** Stable positive integer identifier for a Kodex-tracked ACP session. */
@JvmInline
@Serializable
public value class AcpSessionId(public val value: Int) {
    init {
        require(value >= 1) { "AcpSessionId must be >= 1, got $value." }
    }
}

/** Supported ACP source / provider identifier. */
@Serializable
public enum class AcpProvider(public val wireName: String) {
    @SerialName("agy")
    Agy("agy");

    public companion object {
        public fun fromWireNameOrNull(raw: String): AcpProvider? =
            entries.firstOrNull { it.wireName == raw }
    }
}

/** Persisted per-source default `configOptions` stored in PostgreSQL `acp_configs`. */
@Serializable
public data class AcpSourceConfig(
    public val provider: AcpProvider,
    public val defaults: Map<String, String> = emptyMap(),
    public val updatedAt: Instant,
)

/** An operator-managed ACP executable and its last observed session options. */
@Serializable
public data class AcpClientConfig(
    public val id: String,
    public val name: String,
    public val environmentId: String,
    public val environmentName: String = "",
    public val command: String,
    public val args: List<String> = emptyList(),
    public val defaults: Map<String, String> = emptyMap(),
    public val cachedConfigOptions: List<AcpConfigOption> = emptyList(),
    public val online: Boolean = false,
    public val updatedAt: Instant,
)

/** Selectable choice within an [AcpConfigOption]. */
@Serializable
public data class AcpConfigChoice(
    public val value: String,
    public val name: String,
    public val description: String? = null,
)

/** Dynamic ACP session config option (e.g. `model`, `thought_level`, `mode`). */
@Serializable
public data class AcpConfigOption(
    public val id: String,
    public val name: String,
    public val category: String? = null,
    public val type: String = "select",
    public val currentValue: String,
    public val options: List<AcpConfigChoice> = emptyList(),
)

/** Context window usage snapshot reported by ACP `usage_update` or turn result. */
@Serializable
public data class AcpContextUsage(
    public val used: Long,
    public val size: Long,
) {
    init {
        require(used >= 0L) { "used must be >= 0, got $used." }
        require(size >= 0L) { "size must be >= 0, got $size." }
    }
}

/** One question entry surfaced by ACP `ask_question` pending tool call. */
@Serializable
public data class AcpQuestion(
    public val question: String,
    public val options: List<String> = emptyList(),
    @SerialName("is_multi_select")
    public val isMultiSelect: Boolean = false,
)

/** Reason an ACP session is currently in [AcpSessionStateValue.Detached]. */
@Serializable
public enum class AcpDetachReason {
    @SerialName("never_attached")
    NeverAttached,

    @SerialName("idle_evicted")
    IdleEvicted,

    @SerialName("explicitly_closed")
    ExplicitlyClosed,

    @SerialName("disconnected")
    Disconnected,

    @SerialName("external_missing")
    ExternalMissing,
}

/** Sub-phase while an ACP session is in [AcpSessionStateValue.Running]. */
@Serializable
public enum class AcpRunningPhase {
    @SerialName("started")
    Started,

    @SerialName("streaming")
    Streaming,

    @SerialName("cancelling")
    Cancelling,
}

@Serializable
public data class AcpActiveToolCall(
    public val toolCallId: String,
    public val title: String,
    public val status: String,
    public val kind: String? = null,
    public val inputSummary: String? = null,
)

/**
 * 5-state admissibility state machine for an ACP session.
 *
 * Environment reachability (`online: Boolean`) is an independent external projection
 * obeying the invariant `!online => Detached`.
 * An online session can report [AwaitingAnswer] even when no ACP bridge is attached.
 */
@Serializable
public sealed interface AcpSessionStateValue {
    @Serializable
    @SerialName("detached")
    public data class Detached(
        public val reason: AcpDetachReason = AcpDetachReason.NeverAttached,
    ) : AcpSessionStateValue

    @Serializable
    @SerialName("attaching")
    public data object Attaching : AcpSessionStateValue

    @Serializable
    @SerialName("idle")
    public data object Idle : AcpSessionStateValue

    @Serializable
    @SerialName("awaiting_answer")
    public data class AwaitingAnswer(
        public val questions: List<AcpQuestion>,
    ) : AcpSessionStateValue {
        init {
            require(questions.isNotEmpty()) { "AwaitingAnswer requires at least one question." }
        }
    }

    @Serializable
    @SerialName("running")
    public data class Running(
        public val turnId: String,
        public val phase: AcpRunningPhase,
        public val activeTextKey: String? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val activeThoughtKey: String? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val activeToolCalls: List<AcpActiveToolCall> = emptyList(),
    ) : AcpSessionStateValue {
        init {
            require(turnId.isNotBlank()) { "Running turnId must not be blank." }
        }
    }
}

/**
 * Linear event projection used by readEvents and the ACP session stream.
 *
 * Directly aligns with ACP v1 `sessionUpdate` types plus turn lifecycle terminals.
 */
@Serializable
public enum class AcpEventType(public val wireName: String) {
    @SerialName("user_message")
    UserMessage("user_message"),

    @SerialName("agent_thought")
    AgentThought("agent_thought"),

    @SerialName("agent_message")
    AgentMessage("agent_message"),

    @SerialName("tool_call")
    ToolCall("tool_call"),

    @SerialName("plan")
    Plan("plan"),

    @SerialName("usage_update")
    UsageUpdate("usage_update"),

    @SerialName("session_info_update")
    SessionInfoUpdate("session_info_update"),

    @SerialName("config_option_update")
    ConfigOptionUpdate("config_option_update"),

    @SerialName("available_commands_update")
    AvailableCommandsUpdate("available_commands_update"),

    @SerialName("turn_finished")
    TurnFinished("turn_finished"),

    @SerialName("ask_user_snapshot")
    AskUserSnapshot("ask_user_snapshot"),

    @SerialName("error")
    Error("error");

    public companion object {
        private val byWireName: Map<String, AcpEventType> = entries.associateBy { it.wireName }

        public fun fromWireNameOrNull(raw: String): AcpEventType? = byWireName[raw]
    }
}

/** One committed record in the linear read projection. [seq] is its commit index. */
@Serializable
public data class AcpRecord(
    public val seq: Int,
    public val type: AcpEventType,
    public val createdAt: Instant,
    public val payloadJson: String,
) {
    init {
        require(seq >= 0) { "AcpRecord.seq must be >= 0, got $seq." }
    }
}

/** Projection view density for `kodex acp read` and event list queries. */
@Serializable
public enum class AcpReadView {
    @SerialName("summary")
    Summary,

    @SerialName("messages")
    Messages,

    @SerialName("full")
    Full,
}

/** One input content block submitted to an ACP session. */
@Serializable
public sealed interface AcpPromptPart {
    @Serializable
    @SerialName("text")
    public data class Text(public val text: String) : AcpPromptPart

    @Serializable
    @SerialName("image")
    public data class Image(
        public val dataBase64: String,
        public val mimeType: String,
    ) : AcpPromptPart
}

/** Queued input item held in Redis `:queue` while an ACP session is `Running` or `Attaching`. */
@Serializable
public data class QueuedAcpPrompt(
    public val messageId: String,
    public val parts: List<AcpPromptPart>,
    public val submittedAtEpochMs: Long,
) {
    init {
        require(messageId.isNotBlank()) { "messageId must not be blank." }
        require(parts.isNotEmpty()) { "QueuedAcpPrompt requires at least one part." }
    }
}

/** Catalog + live-state projection of one ACP session (never exposes internal `environment_id`). */
@Serializable
public data class AcpSessionSummary(
    public val sessionId: AcpSessionId,
    public val provider: AcpProvider,
    public val environmentName: String,
    public val cwd: String,
    public val title: String,
    public val archived: Boolean = false,
    public val online: Boolean,
    public val state: AcpSessionStateValue,
    public val latestSeq: Int = -1,
    public val pendingInputCount: Int = 0,
    public val configOptions: List<AcpConfigOption> = emptyList(),
    public val usage: AcpContextUsage? = null,
    public val createdAt: Instant,
    public val updatedAt: Instant,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val clientConfigId: String? = null,
    public val pendingInputs: List<QueuedAcpPrompt> = emptyList(),
    public val pendingAsk: AcpAskUserEntry? = null,
)

/** Online environment entry advertising ACP capability. */
@Serializable
public data class AcpEnvironmentSummary(
    public val environmentName: String,
    public val provider: AcpProvider,
    public val online: Boolean,
)

/** Level-triggered wait anchor stored in `PendingAwait.acpTargets`. */
@Serializable
public data class AcpAwaitTarget(
    public val acpSessionId: AcpSessionId,
    public val expectedTurnId: String,
) {
    init {
        require(expectedTurnId.isNotBlank()) { "expectedTurnId must not be blank." }
    }
}

/** Terminal turn event emitted when an ACP session leaves [AcpSessionStateValue.Running]. */
@Serializable
public sealed interface AcpStopEvent {
    public val sessionId: AcpSessionId
    public val turnId: String

    @Serializable
    @SerialName("turn_completed")
    public data class TurnCompleted(
        override val sessionId: AcpSessionId,
        override val turnId: String,
        public val stopReason: String,
        public val lastAssistantText: String? = null,
        public val usage: AcpContextUsage? = null,
    ) : AcpStopEvent

    @Serializable
    @SerialName("awaiting_answer")
    public data class AwaitingAnswer(
        override val sessionId: AcpSessionId,
        override val turnId: String,
        public val questions: List<AcpQuestion>,
    ) : AcpStopEvent

    @Serializable
    @SerialName("turn_cancelled")
    public data class TurnCancelled(
        override val sessionId: AcpSessionId,
        override val turnId: String,
    ) : AcpStopEvent

    @Serializable
    @SerialName("turn_failed")
    public data class TurnFailed(
        override val sessionId: AcpSessionId,
        override val turnId: String,
        public val message: String,
    ) : AcpStopEvent
}

/** Incremental SSE frame emitted by `GET /acp/sessions/{acpSessionId}/events/stream`. */
@Serializable
public sealed interface AcpSessionStreamEvent {
    @Serializable
    @SerialName("snapshot")
    public data class Snapshot(
        public val summary: AcpSessionSummary,
    ) : AcpSessionStreamEvent

    @Serializable
    @SerialName("record")
    public data class RecordAppended(
        public val record: AcpRecord,
    ) : AcpSessionStreamEvent

    @Serializable
    @SerialName("state_changed")
    public data class StateChanged(
        public val state: AcpSessionStateValue,
        public val online: Boolean,
        public val latestSeq: Int,
        public val pendingInputCount: Int,
        public val configOptions: List<AcpConfigOption>? = null,
        public val usage: AcpContextUsage? = null,
        public val title: String? = null,
        public val pendingInputs: List<QueuedAcpPrompt> = emptyList(),
        public val pendingAsk: AcpAskUserEntry? = null,
    ) : AcpSessionStreamEvent
}
