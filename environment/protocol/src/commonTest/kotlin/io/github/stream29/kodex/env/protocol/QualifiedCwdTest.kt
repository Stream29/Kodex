package io.github.stream29.kodex.env.protocol

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun descriptor(
    id: String,
    name: String,
    status: EnvironmentStatus = EnvironmentStatus.Online,
    hostname: String = "$id-host",
): EnvironmentDescriptor = EnvironmentDescriptor(
    environmentId = EnvironmentId(id),
    displayName = name,
    osPlatform = OsPlatform.Linux,
    hostname = hostname,
    status = status,
)

val qualifiedCwdTest by testSuite {
    test("first colon delimits the name and preserves the remote path") {
        assertEquals(QualifiedCwd("win11", "C:\\repo with space\\a"), parseQualifiedCwd("win11:C:\\repo with space\\a"))
        assertEquals(QualifiedCwd("Host A", "/repo:a "), parseQualifiedCwd("Host A:/repo:a "))
        assertEquals(QualifiedCwd("a", " rel"), parseQualifiedCwd("a: rel"))
        assertEquals(QualifiedCwd("a", "~"), parseQualifiedCwd("a:~"))
    }
    test("rejects absent and blank fields and never formats a bare path") {
        for (bad in listOf("", "/repo", ":/repo", " :/repo", "a:", "a: ")) assertNull(parseQualifiedCwd(bad))
        assertNull(qualifiedCwdOrNull(null, "/repo"))
        assertNull(qualifiedCwdOrNull("legacy:name", "/repo"))
    }
    test("exact, unique match on the whole catalog, not on IDs or only online entries") {
        data class Row(val id: String, val display: String, val online: Boolean)
        val first = Row("internal-a", "Host", true)
        val down = Row("internal-b", "Host", false)
        assertEquals(CwdEnvironmentMatch.Unique(first), listOf(first).matchCwdEnvironment("Host", Row::display))
        for (name in listOf("host", "Host ", "internal-a")) {
            assertEquals(CwdEnvironmentMatch.Unknown, listOf(first).matchCwdEnvironment(name, Row::display))
        }
        assertEquals(CwdEnvironmentMatch.Ambiguous, listOf(first, down).matchCwdEnvironment("Host", Row::display))
    }
    test("exact ID wins even after ambiguous aliases, without changing qualified cwd matching") {
        data class Row(val id: String, val display: String)
        val target = Row("dev", "other")
        val aliases = listOf(Row("a", "Dev"), Row("b", "DEV"))
        val catalog = aliases + target
        assertEquals(CwdEnvironmentMatch.Ambiguous, aliases.matchEnvironment("dev", Row::id, true, Row::display))
        assertEquals(CwdEnvironmentMatch.Unique(target), catalog.matchEnvironment("dev", Row::id, true, Row::display))
        assertEquals(CwdEnvironmentMatch.Unknown, catalog.matchCwdEnvironment("dev", Row::display))
    }
    test("isTombstoneEnvironment identifies only revoked records scrubbed to their internal ID") {
        assertTrue(isTombstoneEnvironment(descriptor("env-1", "env-1", EnvironmentStatus.Revoked)))
        assertFalse(isTombstoneEnvironment(descriptor("env-1", "OldBox", EnvironmentStatus.Revoked)))
        assertFalse(isTombstoneEnvironment(descriptor("env-1", "env-1", EnvironmentStatus.Online)))
        assertFalse(isTombstoneEnvironment(descriptor("env-1", "env-1", EnvironmentStatus.Offline)))
    }
    test("matchEnvironmentName enforces exact displayName matching without ID, case, hostname, or trim fallback") {
        val uuidId = "550e8400-e29b-41d4-a716-446655440000"
        val online = descriptor(uuidId, "MacBook", EnvironmentStatus.Online, hostname = "macbook.local")
        val namedAfterOtherId = descriptor("env-b", uuidId, EnvironmentStatus.Online, hostname = "b.local")
        val offlineDuplicate = descriptor("env-c", "MacBook", EnvironmentStatus.Offline, hostname = "c.local")
        val offlineUnique = descriptor("env-d", "OfflineBox", EnvironmentStatus.Offline, hostname = "d.local")

        assertEquals(EnvironmentNameMatch.Unique(online), listOf(online, offlineUnique).matchEnvironmentName("MacBook"))
        assertEquals(EnvironmentNameMatch.Unique(offlineUnique), listOf(online, offlineUnique).matchEnvironmentName("OfflineBox"))
        assertEquals(EnvironmentNameMatch.Ambiguous, listOf(online, offlineDuplicate).matchEnvironmentName("MacBook"))

        // When A's environmentId equals B's displayName, only B is selected and UUID-like display names remain valid.
        assertEquals(
            EnvironmentNameMatch.Unique(namedAfterOtherId),
            listOf(online, namedAfterOtherId).matchEnvironmentName(uuidId),
        )

        val catalog = listOf(online, namedAfterOtherId, offlineUnique)
        for (rejected in listOf("", "   ", "macbook", "MACBOOK", "MacBook ", " MacBook", "macbook.local", "env-b", "env-d")) {
            assertEquals(EnvironmentNameMatch.Unknown, catalog.matchEnvironmentName(rejected), "expected Unknown for '$rejected'")
        }
    }
    test("matchEnvironmentName distinguishes preserved revoked names from active names and tombstones") {
        val activeShared = descriptor("env-active", "Shared", EnvironmentStatus.Online)
        val offlineShared = descriptor("env-offline", "Shared", EnvironmentStatus.Offline)
        val revokedShared = descriptor("env-revoked-shared", "Shared", EnvironmentStatus.Revoked)
        val revokedOnly = descriptor("env-revoked-only", "Retired", EnvironmentStatus.Revoked, hostname = "retired.local")
        val tombstone = descriptor("env-tombstone", "env-tombstone", EnvironmentStatus.Revoked)
        val catalog = listOf(revokedShared, activeShared, revokedOnly, tombstone)

        // Revoked record sharing a real name does not occupy or make ambiguous an active name.
        assertEquals(EnvironmentNameMatch.Unique(activeShared), catalog.matchEnvironmentName("Shared"))
        assertEquals(
            EnvironmentNameMatch.Ambiguous,
            (catalog + offlineShared).matchEnvironmentName("Shared"),
        )

        // Only matching a preserved revoked real name reports Revoked (still exact case-sensitive displayName).
        assertEquals(EnvironmentNameMatch.Revoked, catalog.matchEnvironmentName("Retired"))
        for (rejected in listOf("retired", "Retired ", "env-revoked-only", "retired.local")) {
            assertEquals(EnvironmentNameMatch.Unknown, catalog.matchEnvironmentName(rejected), "expected Unknown for '$rejected'")
        }

        // Tombstones are always Unknown, never Revoked or Unique.
        assertEquals(EnvironmentNameMatch.Unknown, catalog.matchEnvironmentName("env-tombstone"))
    }
}
