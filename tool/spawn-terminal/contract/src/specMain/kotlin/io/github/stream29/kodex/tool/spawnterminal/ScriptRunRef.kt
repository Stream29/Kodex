package io.github.stream29.kodex.tool.spawnterminal

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.jvm.JvmInline
import kotlin.uuid.Uuid

private const val V8_HI_PREFIX: Long = 0x4b445854_00008000L
private const val V8_LO_VARIANT_BITS: Long = Long.MIN_VALUE
private const val V8_LO_VALUE_MASK: Long = 0x3fff_ffff_ffff_ffffL

private const val TerminalExitedPrefix = "terminal:"
private const val ScriptRunExitedPrefix = "script:"
private const val ExitedSuffix = ":exited"

public fun terminalExitedEventId(ref: ScriptRunRef): String = "$TerminalExitedPrefix${ref.value}$ExitedSuffix"

public fun scriptRunExitedEventId(ref: ScriptRunRef): String = "$ScriptRunExitedPrefix${ref.value}$ExitedSuffix"

/**
 * Projects a recognized internal `terminal:<ref>:exited` event ID to `script:<ref>:exited`,
 * reusing [ScriptRunRef.isValid]. All other event IDs pass through unchanged.
 */
public fun publicScriptEventId(eventId: String): String {
    if (!eventId.startsWith(TerminalExitedPrefix) || !eventId.endsWith(ExitedSuffix)) return eventId
    if (eventId.length <= TerminalExitedPrefix.length + ExitedSuffix.length) return eventId
    val rawRef = eventId.substring(TerminalExitedPrefix.length, eventId.length - ExitedSuffix.length)
    return if (ScriptRunRef.isValid(rawRef)) scriptRunExitedEventId(ScriptRunRef(rawRef)) else eventId
}

/** Canonical parsed `(agentId, sequence)` identity from an `AGENT:LOCAL` terminal reference. */
public data class AgentScriptRunAddress(
    public val agentId: Int,
    public val sequence: Long,
)

/**
 * A Home-global terminal address: `AGENT:LOCAL` or `cli:LOCAL`.
 * V11's canonical base64url references form a separate, opaque namespace. Read them verbatim;
 * they are also exact lookup keys in the exit ledger, terminal store and environment daemon.
 */
@JvmInline
@Serializable
@SerialName("io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef")
public value class ScriptRunRef(public val value: String) {
    init {
        require(isValid(value)) { "Invalid environment terminal reference" }
    }

    /**
     * Parses a canonical `AGENT:LOCAL` address, returning `null` for `cli:LOCAL` and opaque
     * 22-character legacy references (UUIDv4 / UUIDv8).
     */
    public fun parseAgentAddressOrNull(): AgentScriptRunAddress? {
        val separator = value.indexOf(':')
        if (separator <= 0) return null
        val owner = value.substring(0, separator)
        if (owner == "cli") return null
        val agentId = owner.toIntOrNull()?.takeIf { it >= 0 && it.toString() == owner } ?: return null
        val local = value.substring(separator + 1)
        val sequence = local.toLongOrNull()?.takeIf { it > 0L && it.toString() == local } ?: return null
        return AgentScriptRunAddress(agentId, sequence)
    }

    /**
     * Decodes the positive 63-bit sequence number if this reference belongs to the reversible
     * Kodex UUIDv8 issuance domain, or returns `null` for other domains (such as legacy UUIDv4).
     */
    public fun decodeSequenceOrNull(): Long? = decodeSequence(this)

    public companion object {
        public fun forAgent(agentId: Int, sequence: Long): ScriptRunRef =
            ScriptRunRef("$agentId:$sequence")

        public fun forCli(sequence: Long): ScriptRunRef =
            ScriptRunRef("cli:$sequence")

        /** Allocates an opaque random reference (used by legacy tests and non-sequenced stubs). */
        public fun random(): ScriptRunRef =
            ScriptRunRef(Base64.UrlSafe.encode(Uuid.random().toByteArray()).trimEnd('='))

        /**
         * Encodes a positive 63-bit `terminal_ref_seq` value into a reversible RFC 9562 UUIDv8
         * reference (`version = 8`, `variant = 10`, disjoint from legacy UUIDv4).
         */
        public fun fromSequence(sequence: Long): ScriptRunRef {
            require(sequence > 0L) { "Terminal reference sequence must be positive: $sequence" }
            val hi = V8_HI_PREFIX or (sequence ushr 62)
            val lo = V8_LO_VARIANT_BITS or (sequence and V8_LO_VALUE_MASK)
            return ScriptRunRef(Base64.UrlSafe.encode(Uuid.fromLongs(hi, lo).toByteArray()).trimEnd('='))
        }

        /** Decodes a reference produced by [fromSequence], or returns `null` if outside that domain. */
        public fun decodeSequence(ref: ScriptRunRef): Long? {
            if (':' in ref.value) return null
            val uuid = Uuid.fromByteArray(Base64.UrlSafe.decode("${ref.value}=="))
            return uuid.toLongs { hi, lo ->
                if ((hi and -2L) != V8_HI_PREFIX) return@toLongs null
                if ((lo ushr 62) != 2L) return@toLongs null
                val sequence = ((hi and 1L) shl 62) or (lo and V8_LO_VALUE_MASK)
                sequence.takeIf { it > 0L }
            }
        }

        public fun isValid(text: String): Boolean {
            val separator = text.indexOf(':')
            if (separator >= 0) {
                val owner = text.substring(0, separator)
                val local = text.substring(separator + 1)
                return (owner == "cli" || owner.toIntOrNull()?.let { it >= 0 && it.toString() == owner } == true) &&
                    local.toLongOrNull()?.let { it > 0L && it.toString() == local } == true
            }
            return text.length == 22 && text.last() in "AQgw" &&
                text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
        }
    }
}
