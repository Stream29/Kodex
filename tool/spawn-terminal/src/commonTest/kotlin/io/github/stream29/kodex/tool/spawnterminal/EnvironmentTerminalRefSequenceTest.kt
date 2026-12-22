package io.github.stream29.kodex.tool.spawnterminal

import de.infix.testBalloon.framework.core.testSuite
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

val environmentTerminalRefSequenceTest by testSuite {
    test("UUIDv8 sequence encoding round-trips positive 63-bit boundaries and sets RFC 9562 version/variant") {
        val boundaryValues = listOf(
            1L,
            2L,
            42L,
            (1L shl 32) - 1L,
            1L shl 32,
            (1L shl 62) - 1L,
            1L shl 62,
            (1L shl 62) + 1L,
            Long.MAX_VALUE - 1L,
            Long.MAX_VALUE,
        )
        for (seq in boundaryValues) {
            val ref = EnvironmentTerminalRef.fromSequence(seq)
            assertTrue(EnvironmentTerminalRef.isValid(ref.value), "Invalid base64url ref for $seq: ${ref.value}")
            assertEquals(seq, ref.decodeSequenceOrNull())
            assertEquals(seq, EnvironmentTerminalRef.decodeSequence(ref))

            val bytes = Base64.UrlSafe.decode("${ref.value}==")
            val uuid = Uuid.fromByteArray(bytes)
            // Version nibble (bits 48..51) must be 8; RFC 9562 variant bits (64..65) must be 0b10.
            assertEquals(0x80, bytes[6].toInt() and 0xF0, "Version nibble mismatch for $seq ($uuid)")
            assertEquals(0x80, bytes[8].toInt() and 0xC0, "Variant bits mismatch for $seq ($uuid)")
        }
    }

    test("fromSequence rejects non-positive sequence values") {
        assertFailsWith<IllegalArgumentException> { EnvironmentTerminalRef.fromSequence(0L) }
        assertFailsWith<IllegalArgumentException> { EnvironmentTerminalRef.fromSequence(-1L) }
        assertFailsWith<IllegalArgumentException> { EnvironmentTerminalRef.fromSequence(Long.MIN_VALUE) }
    }

    test("decodeSequence ignores legacy UUIDv4 random refs and zero-payload UUIDv8") {
        repeat(64) {
            assertNull(EnvironmentTerminalRef.random().decodeSequenceOrNull())
        }
        val zeroSeqUuid = Uuid.fromLongs(0x4b445854_00008000L, Long.MIN_VALUE)
        val zeroRef = EnvironmentTerminalRef(Base64.UrlSafe.encode(zeroSeqUuid.toByteArray()).trimEnd('='))
        assertNull(zeroRef.decodeSequenceOrNull())
    }

    test("parseAgentAddressOrNull round-trips canonical AGENT:LOCAL and is disjoint from cli and 22-char domains") {
        val cases = listOf(
            0 to 1L,
            1 to 2L,
            42 to (1L shl 53) + 7L,
            Int.MAX_VALUE to Long.MAX_VALUE,
        )
        for ((agentId, seq) in cases) {
            val ref = EnvironmentTerminalRef.forAgent(agentId, seq)
            assertEquals(AgentTerminalAddress(agentId, seq), ref.parseAgentAddressOrNull())
            assertNull(ref.decodeSequenceOrNull())
        }
        for (seq in listOf(1L, 42L, Long.MAX_VALUE)) {
            assertNull(EnvironmentTerminalRef.forCli(seq).parseAgentAddressOrNull())
            assertNull(EnvironmentTerminalRef.fromSequence(seq).parseAgentAddressOrNull())
        }
        repeat(64) {
            assertNull(EnvironmentTerminalRef.random().parseAgentAddressOrNull())
        }
    }
}
