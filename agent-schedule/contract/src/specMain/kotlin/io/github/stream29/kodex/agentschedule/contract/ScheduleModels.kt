@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.time.Instant

@Serializable
public sealed interface ScheduleTarget {
    @Serializable
    @SerialName("agent")
    public data class BuiltInAgent(@SerialName("agent_id") public val agentId: AgentId) : ScheduleTarget

    @Serializable
    @SerialName("acp_session")
    public data class AcpSession(@SerialName("acp_session_id") public val acpSessionId: AcpSessionId) : ScheduleTarget
}

/** Persisted one-shot timer (`cron == null`) or recurring 5-field cron schedule. */
@Serializable(with = ScheduleRecordSerializer::class)
public data class ScheduleRecord(
    public val scheduleId: Long,
    public val target: ScheduleTarget,
    public val triggerAt: Instant,
    public val cron: String? = null,
    public val description: String,
    public val createdAt: Instant,
) {
    public constructor(
        scheduleId: Long,
        agentId: AgentId,
        triggerAt: Instant,
        cron: String? = null,
        description: String,
        createdAt: Instant,
    ) : this(scheduleId, ScheduleTarget.BuiltInAgent(agentId), triggerAt, cron, description, createdAt)

    /** The legacy agent ID, or `null` for an ACP schedule. */
    public val agentId: AgentId?
        get() = (target as? ScheduleTarget.BuiltInAgent)?.agentId
}

// Keep the legacy built-in wire shape for G48/G49 and CLI consumers.
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("io.github.stream29.kodex.agentschedule.contract.ScheduleRecord")
private data class ScheduleRecordWire(
    @SerialName("schedule_id")
    val scheduleId: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("agent_id")
    val agentId: AgentId? = null,
    @SerialName("trigger_at")
    val triggerAt: Instant,
    val cron: String? = null,
    val description: String,
    @SerialName("created_at")
    val createdAt: Instant,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("acp_session_id")
    val acpSessionId: AcpSessionId? = null,
)

public object ScheduleRecordSerializer : KSerializer<ScheduleRecord> {
    private val serializer = ScheduleRecordWire.serializer()
    override val descriptor: SerialDescriptor = serializer.descriptor

    override fun serialize(encoder: Encoder, value: ScheduleRecord) {
        encoder.encodeSerializableValue(
            serializer,
            ScheduleRecordWire(
                scheduleId = value.scheduleId,
                agentId = value.agentId,
                triggerAt = value.triggerAt,
                cron = value.cron,
                description = value.description,
                createdAt = value.createdAt,
                acpSessionId = (value.target as? ScheduleTarget.AcpSession)?.acpSessionId,
            ),
        )
    }

    override fun deserialize(decoder: Decoder): ScheduleRecord {
        val wire = decoder.decodeSerializableValue(serializer)
        val target = when {
            wire.agentId != null && wire.acpSessionId == null -> ScheduleTarget.BuiltInAgent(wire.agentId)
            wire.acpSessionId != null && wire.agentId == null -> ScheduleTarget.AcpSession(wire.acpSessionId)
            else -> throw SerializationException("Schedule record must have exactly one of agent_id and acp_session_id.")
        }
        return ScheduleRecord(wire.scheduleId, target, wire.triggerAt, wire.cron, wire.description, wire.createdAt)
    }
}

/** An active schedule with session metadata for grouping and navigation. */
@Serializable
public data class ManagedScheduleEntry(
    public val record: ScheduleRecord,
    @SerialName("root_agent_id")
    public val rootAgentId: AgentId? = null,
    @SerialName("session_name")
    public val sessionName: String? = null,
    public val cwd: String? = null,
    @SerialName("environment_id")
    public val environmentId: String = "",
    @SerialName("is_subagent")
    public val isSubagent: Boolean = false,
) {
    init {
        require((rootAgentId != null) == (record.target is ScheduleTarget.BuiltInAgent))
    }
}
