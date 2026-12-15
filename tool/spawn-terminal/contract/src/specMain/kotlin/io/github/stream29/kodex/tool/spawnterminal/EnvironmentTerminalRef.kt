package io.github.stream29.kodex.tool.spawnterminal

import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.jvm.JvmInline
import kotlin.uuid.Uuid

private const val V8_HI_PREFIX: Long = 0x4b445854_00008000L
private const val V8_LO_VARIANT_BITS: Long = Long.MIN_VALUE
private const val V8_LO_VALUE_MASK: Long = 0x3fff_ffff_ffff_ffffL

/** Canonical unpadded base64url representation of a 128-bit terminal identifier. */
@JvmInline
@Serializable
public value class EnvironmentTerminalRef(public val value: String) {
    init {
        require(isValid(value)) { "Invalid environment terminal reference" }
    }

    /**
     * Decodes the positive 63-bit sequence number if this reference belongs to the reversible
     * Kodex UUIDv8 issuance domain, or returns `null` for other domains (such as legacy UUIDv4).
     */
    public fun decodeSequenceOrNull(): Long? = decodeSequence(this)

    public companion object {
        /** Allocates an opaque random reference (used by legacy tests and non-sequenced stubs). */
        public fun random(): EnvironmentTerminalRef =
            EnvironmentTerminalRef(Base64.UrlSafe.encode(Uuid.random().toByteArray()).trimEnd('='))

        /**
         * Encodes a positive 63-bit `terminal_ref_seq` value into a reversible RFC 9562 UUIDv8
         * reference (`version = 8`, `variant = 10`, disjoint from legacy UUIDv4).
         */
        public fun fromSequence(sequence: Long): EnvironmentTerminalRef {
            require(sequence > 0L) { "Terminal reference sequence must be positive: $sequence" }
            val hi = V8_HI_PREFIX or (sequence ushr 62)
            val lo = V8_LO_VARIANT_BITS or (sequence and V8_LO_VALUE_MASK)
            return EnvironmentTerminalRef(Base64.UrlSafe.encode(Uuid.fromLongs(hi, lo).toByteArray()).trimEnd('='))
        }

        /** Decodes a reference produced by [fromSequence], or returns `null` if outside that domain. */
        public fun decodeSequence(ref: EnvironmentTerminalRef): Long? {
            val uuid = Uuid.fromByteArray(Base64.UrlSafe.decode("${ref.value}=="))
            return uuid.toLongs { hi, lo ->
                if ((hi and -2L) != V8_HI_PREFIX) return@toLongs null
                if ((lo ushr 62) != 2L) return@toLongs null
                val sequence = ((hi and 1L) shl 62) or (lo and V8_LO_VALUE_MASK)
                sequence.takeIf { it > 0L }
            }
        }

        public fun isValid(text: String): Boolean =
            text.length == 22 && text.last() in "AQgw" &&
                text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
    }
}
