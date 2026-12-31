package io.github.stream29.kodex.frontend.rpc.cache

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock

/**
 * Internal typed partition contract shared by all structured cache projections inside
 * `:frontend-rpc`. Keeps admission rules and structured codecs strictly internal so callers never
 * obtain an arbitrary raw-byte KV write surface.
 */
internal interface ClientCacheEntryCodec<K : Any, V : Any> {
    val projectionKind: String
    val formatVersion: Int

    fun recordKeyFor(key: K): String

    fun encode(
        scopeKey: String,
        businessProtocol: String,
        agentId: AgentId,
        revertClock: RevertClock,
        value: V,
        maxEntryBytes: Long,
    ): EncodedCacheEntry?
}

internal data class EncodedCacheEntry(
    val projectionKind: String,
    val formatVersion: Int,
    val recordKey: String,
    val anchorCommitIndex: Long,
    val anchorPartIndex: Int,
    val logicalBytes: Long,
    val valuePayload: String,
    val checksum: String,
)

private const val Crc32IeeePoly: UInt = 0xEDB88320u
private const val Crc32CastagnoliPoly: UInt = 0x82F63B78u
private const val HexDigits: String = "0123456789abcdef"

/**
 * Non-cryptographic 64-bit dual-CRC local integrity checksum (IEEE CRC-32 + Castagnoli CRC-32C)
 * covering all identifying record fields and payload bytes. Detects accidental corruption or row
 * mismatch only; never serves as an authorization credential.
 */
internal fun computeCacheEntryChecksum(
    scopeKey: String,
    businessProtocol: String,
    projectionKind: String,
    formatVersion: Int,
    agentId: AgentId,
    revertClock: RevertClock,
    recordKey: String,
    anchorCommitIndex: Long,
    anchorPartIndex: Int,
    valuePayload: String,
): String {
    val canonical = encodeLengthPrefixedFields(
        scopeKey,
        businessProtocol,
        projectionKind,
        formatVersion.toString(),
        agentId.value.toString(),
        revertClock.value.toString(),
        recordKey,
        anchorCommitIndex.toString(),
        anchorPartIndex.toString(),
        valuePayload,
    )
    val bytes = canonical.encodeToByteArray(throwOnInvalidSequence = true)
    val high = crc32(bytes, Crc32IeeePoly)
    val low = crc32(bytes, Crc32CastagnoliPoly)
    return buildString(16) {
        appendUIntHex(high)
        appendUIntHex(low)
    }
}

private fun crc32(bytes: ByteArray, reversedPoly: UInt): UInt {
    var crc = 0xFFFFFFFFu
    for (byte in bytes) {
        crc = crc xor (byte.toInt() and 0xFF).toUInt()
        repeat(8) {
            crc = if ((crc and 1u) != 0u) {
                (crc shr 1) xor reversedPoly
            } else {
                crc shr 1
            }
        }
    }
    return crc xor 0xFFFFFFFFu
}

private fun StringBuilder.appendUIntHex(value: UInt) {
    for (shift in 28 downTo 0 step 4) {
        append(HexDigits[((value shr shift) and 0xFu).toInt()])
    }
}
