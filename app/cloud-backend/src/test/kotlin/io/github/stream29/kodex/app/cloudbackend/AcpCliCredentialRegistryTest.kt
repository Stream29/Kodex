package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val acpCliCredentialRegistryTest by testSuite {
    test("a live bridge's credential is no longer valid at expiry") {
        var now = Instant.fromEpochSeconds(100)
        val clock = object : Clock {
            override fun now(): Instant = now
        }
        val registry = AcpCliCredentialRegistry(Any(), clock, ttlSeconds = 10) { true }
        val host = AcpCliHostKey(AcpSessionId(1), "bridge", EnvironmentId("dev"), ConnectionGeneration(1))
        val token = registry.issue(host)
        val credential = assertNotNull(registry.verify(token))
        now += 10.seconds
        assertNull(registry.verify(token))
        assertFalse(registry.isActive(credential))
    }

    test("credential requires a live exact bridge and revocation cannot cross transport generations") {
        val lock = Any()
        val liveBridges = mutableSetOf<AcpCliHostKey>()
        val registry = AcpCliCredentialRegistry(lock) { it in liveBridges }
        val revoked = mutableListOf<String>()
        registry.onRevoked = { revoked.add(it) }
        val first = AcpCliHostKey(AcpSessionId(1), "first", EnvironmentId("dev"), ConnectionGeneration(1))
        val unrelated = first.copy(sessionId = AcpSessionId(2), bridgeId = "unrelated")
        val replacement = first.copy(bridgeId = "replacement", connectionGeneration = ConnectionGeneration(2))

        assertFailsWith<IllegalStateException> { registry.issue(first) }
        liveBridges.addAll(listOf(first, unrelated))
        val token = registry.issue(first)
        val firstCredential = assertNotNull(registry.verify(token))
        val unrelatedToken = registry.issue(unrelated)
        assertEquals(first, firstCredential.hostKey)
        assertEquals(unrelated, registry.verify(unrelatedToken)?.hostKey)
        assertFailsWith<IllegalStateException> { registry.issue(first) }
        assertTrue(token != unrelatedToken)
        assertTrue(registry.isActive(firstCredential))

        liveBridges.remove(first)
        liveBridges.add(replacement)
        val replacementToken = registry.issue(replacement)
        assertNull(registry.verify(token))
        assertFalse(registry.isActive(firstCredential))
        registry.revoke(first)
        registry.revoke(first)
        assertEquals(listOf(firstCredential.credentialId), revoked)
        assertEquals(replacement, registry.verify(replacementToken)?.hostKey)
        assertEquals(unrelated, registry.verify(unrelatedToken)?.hostKey)
    }
}
