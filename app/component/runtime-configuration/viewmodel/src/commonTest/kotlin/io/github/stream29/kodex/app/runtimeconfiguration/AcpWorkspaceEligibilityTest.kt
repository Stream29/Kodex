package io.github.stream29.kodex.app.runtimeconfiguration

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

val acpWorkspaceEligibilityTest by testSuite {
    test("covers full truth table of client online, host status, environmentId, and clientConfigId") {
        val hostStatuses: List<EnvironmentStatus?> = listOf(
            EnvironmentStatus.Online,
            EnvironmentStatus.Offline,
            EnvironmentStatus.Revoked,
            null,
        )
        val onlineFlags = listOf(true, false)
        val queryEnvs = listOf("env-host", "env-other-online")
        val queryClientIds = listOf("acp-1", "acp-other")

        for (clientOnline in onlineFlags) {
            for (hostStatus in hostStatuses) {
                val environments = buildList {
                    if (hostStatus != null) {
                        add(envDescriptor("env-host", hostStatus))
                    }
                    add(envDescriptor("env-other-online", EnvironmentStatus.Online))
                }
                val client = acpClient(
                    id = "acp-1",
                    environmentId = "env-host",
                    online = clientOnline,
                )
                val expectedWorkspaceOnline = clientOnline && hostStatus == EnvironmentStatus.Online

                assertEquals(
                    expectedWorkspaceOnline,
                    client.isWorkspaceOnline(environments),
                    "isWorkspaceOnline mismatch for clientOnline=$clientOnline, hostStatus=$hostStatus",
                )

                val projected = listOf(client).withWorkspaceOnlineStatus(environments)
                assertEquals(1, projected.size)
                assertEquals(expectedWorkspaceOnline, projected.single().online)

                for (targetEnvId in queryEnvs) {
                    for (targetClientId in queryClientIds) {
                        val expectedEligible =
                            expectedWorkspaceOnline && targetEnvId == "env-host" && targetClientId == "acp-1"
                        val direct = listOf(client).hasOnlineAcpClient(environments, targetEnvId, targetClientId)
                        val found = projected.findOnlineAcpClient(targetEnvId, targetClientId)

                        assertEquals(
                            expectedEligible,
                            direct,
                            "hasOnlineAcpClient mismatch for clientOnline=$clientOnline, hostStatus=$hostStatus, env=$targetEnvId, id=$targetClientId",
                        )
                        assertEquals(
                            expectedEligible,
                            found != null,
                            "findOnlineAcpClient mismatch for clientOnline=$clientOnline, hostStatus=$hostStatus, env=$targetEnvId, id=$targetClientId",
                        )
                        if (expectedEligible) {
                            assertNotNull(found)
                            assertEquals(projected.single(), found)
                            assertTrue(found.online)
                        } else {
                            assertNull(found)
                        }
                    }
                }
            }
        }
    }

    test("withWorkspaceOnlineStatus preserves order, all other fields, offline/missing entries, and reuses unchanged elements") {
        val option = AcpConfigOption(
            id = "model",
            name = "Model",
            category = "model",
            currentValue = "fast",
            options = listOf(
                AcpConfigChoice(value = "fast", name = "Fast", description = "Low latency"),
                AcpConfigChoice(value = "deep", name = "Deep", description = "High quality"),
            ),
        )
        val environments = listOf(
            envDescriptor("env-online", EnvironmentStatus.Online),
            envDescriptor("env-offline", EnvironmentStatus.Offline),
            envDescriptor("env-revoked", EnvironmentStatus.Revoked),
        )
        val c1OnlineHostOnline = acpClient(
            id = "c1",
            name = "Client One",
            environmentId = "env-online",
            environmentName = "Alpha",
            command = "acp-one",
            args = listOf("--mode", "fast"),
            defaults = mapOf("model" to "fast"),
            cachedConfigOptions = listOf(option),
            online = true,
            updatedAt = Instant.parse("2026-12-21T01:00:00Z"),
        )
        val c2OnlineHostOffline = acpClient(
            id = "c2",
            name = "Client Two",
            environmentId = "env-offline",
            environmentName = "Beta",
            command = "acp-two",
            args = listOf("--flag"),
            defaults = mapOf("model" to "deep"),
            cachedConfigOptions = listOf(option),
            online = true,
            updatedAt = Instant.parse("2026-12-21T02:00:00Z"),
        )
        val c3OnlineHostRevoked = acpClient(
            id = "c3",
            name = "Client Three",
            environmentId = "env-revoked",
            environmentName = "Gamma",
            command = "acp-three",
            args = listOf("--revoked"),
            defaults = mapOf("k" to "v"),
            cachedConfigOptions = emptyList(),
            online = true,
            updatedAt = Instant.parse("2026-12-21T03:00:00Z"),
        )
        val c4OnlineHostMissing = acpClient(
            id = "c4",
            name = "Client Four",
            environmentId = "env-missing",
            environmentName = "Delta",
            command = "acp-four",
            args = listOf("--missing"),
            defaults = mapOf("a" to "b"),
            cachedConfigOptions = listOf(option),
            online = true,
            updatedAt = Instant.parse("2026-12-21T04:00:00Z"),
        )
        val c5OfflineHostOnline = acpClient(
            id = "c5",
            name = "Client Five",
            environmentId = "env-online",
            environmentName = "Alpha",
            command = "acp-five",
            args = emptyList(),
            defaults = emptyMap(),
            cachedConfigOptions = listOf(option),
            online = false,
            updatedAt = Instant.parse("2026-12-21T05:00:00Z"),
        )
        val c6OfflineHostMissing = acpClient(
            id = "c6",
            name = "Client Six",
            environmentId = "env-missing",
            environmentName = "Delta",
            command = "acp-six",
            args = listOf("--off"),
            defaults = emptyMap(),
            cachedConfigOptions = emptyList(),
            online = false,
            updatedAt = Instant.parse("2026-12-21T06:00:00Z"),
        )

        val catalog = listOf(
            c1OnlineHostOnline,
            c2OnlineHostOffline,
            c3OnlineHostRevoked,
            c4OnlineHostMissing,
            c5OfflineHostOnline,
            c6OfflineHostMissing,
        )
        val projected = catalog.withWorkspaceOnlineStatus(environments)

        assertEquals(listOf("c1", "c2", "c3", "c4", "c5", "c6"), projected.map { it.id })
        assertSame(c1OnlineHostOnline, projected[0])
        assertTrue(projected[0].online)

        assertEquals(c2OnlineHostOffline.copy(online = false), projected[1])
        assertFalse(projected[1].online)

        assertEquals(c3OnlineHostRevoked.copy(online = false), projected[2])
        assertFalse(projected[2].online)

        assertEquals(c4OnlineHostMissing.copy(online = false), projected[3])
        assertFalse(projected[3].online)

        assertSame(c5OfflineHostOnline, projected[4])
        assertFalse(projected[4].online)

        assertSame(c6OfflineHostMissing, projected[5])
        assertFalse(projected[5].online)

        assertEquals(emptyList(), emptyList<AcpClientConfig>().withWorkspaceOnlineStatus(environments))
    }

    test("projected findOnlineAcpClient is algebraically equivalent to direct hasOnlineAcpClient") {
        val scenarios = listOf(
            emptyList<AcpClientConfig>() to emptyList<EnvironmentDescriptor>(),
            listOf(
                acpClient("shared", "env-a", online = true),
                acpClient("shared", "env-b", online = true),
                acpClient("only-offline", "env-a", online = false),
                acpClient("host-revoked", "env-c", online = true),
                acpClient("host-missing", "env-d", online = true),
            ) to listOf(
                envDescriptor("env-a", EnvironmentStatus.Online),
                envDescriptor("env-b", EnvironmentStatus.Offline),
                envDescriptor("env-c", EnvironmentStatus.Revoked),
            ),
            listOf(
                acpClient("dup", "env-a", online = false),
                acpClient("dup", "env-a", online = true),
            ) to listOf(
                envDescriptor("env-a", EnvironmentStatus.Online),
            ),
            listOf(
                acpClient("dup", "env-a", online = true),
                acpClient("dup", "env-a", online = false),
            ) to listOf(
                envDescriptor("env-a", EnvironmentStatus.Offline),
                envDescriptor("env-a", EnvironmentStatus.Online),
            ),
            listOf(
                acpClient("dup", "env-a", online = true),
            ) to listOf(
                envDescriptor("env-a", EnvironmentStatus.Offline),
                envDescriptor("env-a", EnvironmentStatus.Revoked),
            ),
        )
        val envIds = listOf("env-a", "env-b", "env-c", "env-d", "env-unknown")
        val clientIds = listOf("shared", "only-offline", "host-revoked", "host-missing", "dup", "unknown")

        for ((clients, environments) in scenarios) {
            val projected = clients.withWorkspaceOnlineStatus(environments)
            for (envId in envIds) {
                for (clientId in clientIds) {
                    val found = projected.findOnlineAcpClient(envId, clientId)
                    val direct = clients.hasOnlineAcpClient(environments, envId, clientId)
                    assertEquals(
                        direct,
                        found != null,
                        "Algebraic equivalence violated for envId=$envId, clientId=$clientId",
                    )
                    if (found != null) {
                        assertEquals(envId, found.environmentId)
                        assertEquals(clientId, found.id)
                        assertTrue(found.online)
                    }
                }
            }
        }
    }
}

private fun envDescriptor(id: String, status: EnvironmentStatus): EnvironmentDescriptor =
    EnvironmentDescriptor(
        environmentId = EnvironmentId(id),
        displayName = "Host-$id",
        osPlatform = OsPlatform.Linux,
        hostname = "$id.local",
        status = status,
    )

private fun acpClient(
    id: String,
    environmentId: String,
    online: Boolean,
    name: String = "ACP-$id",
    environmentName: String = "Host-$environmentId",
    command: String = "acp-bin",
    args: List<String> = emptyList(),
    defaults: Map<String, String> = emptyMap(),
    cachedConfigOptions: List<AcpConfigOption> = emptyList(),
    updatedAt: Instant = Instant.parse("2026-12-21T00:00:00Z"),
): AcpClientConfig = AcpClientConfig(
    id = id,
    name = name,
    environmentId = environmentId,
    environmentName = environmentName,
    command = command,
    args = args,
    defaults = defaults,
    cachedConfigOptions = cachedConfigOptions,
    online = online,
    updatedAt = updatedAt,
)
