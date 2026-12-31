package io.github.stream29.kodex.cli.settings

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

public enum class ToolWindowSide {
    Left,
    Right;

    /**
     * Canonical sidebar rail order for this side.
     *
     * Hosts filter this order to their supported tools without changing relative placement
     * ([ToolWindowId.ContextInspection] immediately follows [ToolWindowId.HistoryIndex]).
     */
    public val canonicalOrder: List<ToolWindowId>
        get() = when (this) {
            Left -> ToolWindowRailOrder.Left
            Right -> ToolWindowRailOrder.Right
        }
}

/** A tool's side determines its layout, not its state owner. */
@OptIn(ExperimentalSerializationApi::class)
@KeepGeneratedSerializer
@Serializable(with = ToolWindowIdSerializer::class)
public enum class ToolWindowId(public val side: ToolWindowSide) {
    @SerialName("sessions")
    Sessions(ToolWindowSide.Left),
    @SerialName("history_index")
    HistoryIndex(ToolWindowSide.Right),
    @SerialName("context_inspection")
    ContextInspection(ToolWindowSide.Right),
    @SerialName("terminal_sessions")
    TerminalSessions(ToolWindowSide.Right),
    @SerialName("tasks")
    Tasks(ToolWindowSide.Left),
    @SerialName("schedules")
    Schedules(ToolWindowSide.Left),
    @SerialName("session_config")
    SessionConfig(ToolWindowSide.Right),
    @SerialName("subagents")
    Subagents(ToolWindowSide.Right),
    @SerialName("files")
    Files(ToolWindowSide.Left),
    @SerialName("preview")
    Preview(ToolWindowSide.Right);

    /** Clicking the active tool closes its own side; selecting another leaves that side open. */
    public fun toggle(current: ToolWindowId?): ToolWindowId? {
        require(current == null || current.side == side)
        return if (current == this) null else this
    }
}

/** Settings are persisted in YAML and also travel over JSON. Both use the same legacy alias. */
@OptIn(ExperimentalSerializationApi::class)
public object ToolWindowIdSerializer : KSerializer<ToolWindowId> {
    private val names = ToolWindowId.generatedSerializer().descriptor
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(names.serialName, PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ToolWindowId): Unit =
        encoder.encodeString(names.getElementName(value.ordinal))

    override fun deserialize(decoder: Decoder): ToolWindowId {
        val name = decoder.decodeString()
        return find(name) ?: throw SerializationException("Unknown tool window: $name")
    }

    internal fun find(name: String): ToolWindowId? {
        if (name == "acp_sessions") return ToolWindowId.Sessions
        return ToolWindowId.entries.getOrNull(names.getElementIndex(name))
    }
}

/** An unrecognized preference closes just that sidebar; other settings still load. */
public object ToolWindowPreferenceSerializer : KSerializer<ToolWindowId?> {
    private val wire = String.serializer().nullable
    override val descriptor: SerialDescriptor = wire.descriptor

    override fun serialize(encoder: Encoder, value: ToolWindowId?) {
        if (value != null) ToolWindowIdSerializer.serialize(encoder, value)
        else wire.serialize(encoder, null)
    }

    override fun deserialize(decoder: Decoder): ToolWindowId? =
        wire.deserialize(decoder)?.let(ToolWindowIdSerializer::find)
}

private object ToolWindowRailOrder {
    val Left: List<ToolWindowId> = listOf(
        ToolWindowId.Sessions,
        ToolWindowId.Tasks,
        ToolWindowId.Schedules,
        ToolWindowId.Files,
    )
    val Right: List<ToolWindowId> = listOf(
        ToolWindowId.SessionConfig,
        ToolWindowId.HistoryIndex,
        ToolWindowId.ContextInspection,
        ToolWindowId.Subagents,
        ToolWindowId.TerminalSessions,
        ToolWindowId.Preview,
    )
}
