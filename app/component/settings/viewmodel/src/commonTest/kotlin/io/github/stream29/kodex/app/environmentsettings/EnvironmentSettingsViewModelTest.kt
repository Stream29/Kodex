@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.environmentsettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

val environmentSettingsViewModelTest by testSuite {
    test("hides revoked environments and sorts visible entries by displayName") {
        runTest {
            val remoteOnline = EnvironmentDescriptor(
                environmentId = EnvironmentId("env-mac"),
                displayName = "Mac Studio",
                osPlatform = OsPlatform.Macos,
                hostname = "studio.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            )
            val remoteOffline = EnvironmentDescriptor(
                environmentId = EnvironmentId("env-alpha"),
                displayName = "Alpha Box",
                osPlatform = OsPlatform.Linux,
                hostname = "alpha.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Offline,
            )
            val remoteRevoked = EnvironmentDescriptor(
                environmentId = EnvironmentId("env-old"),
                displayName = "Old Laptop",
                osPlatform = OsPlatform.Linux,
                hostname = "old.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Revoked,
            )
            val ports = FakeEnvironmentPorts(listOf(remoteRevoked, remoteOnline, remoteOffline))
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            assertEquals(
                listOf(EnvironmentId("env-alpha"), EnvironmentId("env-mac")),
                vm.environments.value.map { it.environmentId },
            )
            assertEquals(
                listOf(EnvironmentId("env-alpha"), EnvironmentId("env-mac")),
                vm.state.value.environments.map { it.environmentId },
            )
            assertTrue(vm.revokingEnvironmentIds.value.isEmpty())
            vm.close()
        }
    }

    test("details -> edit -> save validates displayName and renames environment") {
        runTest {
            val targetId = EnvironmentId("env-mac")
            val remote = EnvironmentDescriptor(
                environmentId = targetId,
                displayName = "Mac Studio",
                osPlatform = OsPlatform.Macos,
                hostname = "studio.local",
                capabilities = EnvironmentCapabilities(mcpStdio = true),
                status = EnvironmentStatus.Online,
            )
            val ports = FakeEnvironmentPorts(listOf(remote))
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            vm.details(targetId)
            runCurrent()
            val details = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertEquals(targetId, details.environment.environmentId)

            vm.edit(details.token)
            runCurrent()
            val editing = assertIs<EnvironmentSettingsDialog.Editing>(vm.state.value.dialog)
            assertEquals("Mac Studio", editing.displayName)

            // Blank name fails validation without calling backend
            vm.updateDisplayName(editing.token, "   ")
            vm.save(editing.token)
            runCurrent()
            val invalid = assertIs<EnvironmentSettingsDialog.Editing>(vm.state.value.dialog)
            assertEquals("Display name cannot be blank.", invalid.error)
            assertTrue(ports.renamed.isEmpty())

            // Valid name calls rename and closes dialog
            vm.updateDisplayName(invalid.token, "  Work Mac  ")
            vm.save(invalid.token)
            runCurrent()
            assertEquals(listOf(targetId to "Work Mac"), ports.renamed)
            assertEquals("Work Mac", vm.environments.value.single().displayName)
            assertEquals(EnvironmentSettingsDialog.Hidden, vm.state.value.dialog)
            assertEquals(1, ports.dismissals)
            vm.close()
        }
    }

    test("details -> requestDelete -> confirmDelete revokes and removes from visible list") {
        runTest {
            val targetId = EnvironmentId("env-remote")
            val remote = EnvironmentDescriptor(
                environmentId = targetId,
                displayName = "Remote Worker",
                osPlatform = OsPlatform.Linux,
                hostname = "worker-1",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            )
            val gate = CompletableDeferred<Boolean>()
            val ports = FakeEnvironmentPorts(listOf(remote)).apply {
                revokeBody = { id ->
                    val outcome = gate.await()
                    if (outcome) {
                        environments.update { list ->
                            list.map { if (it.environmentId == id) it.copy(status = EnvironmentStatus.Revoked) else it }
                        }
                    }
                    outcome
                }
            }
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            vm.details(targetId)
            runCurrent()
            val details = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            vm.requestDelete(details.token)
            runCurrent()
            val deleting = assertIs<EnvironmentSettingsDialog.Deleting>(vm.state.value.dialog)

            vm.confirmDelete(deleting.token)
            vm.confirmDelete(deleting.token)
            runCurrent()
            assertEquals(listOf(targetId), ports.revokedIds)
            assertTrue(assertIs<EnvironmentSettingsDialog.Deleting>(vm.state.value.dialog).deleting)

            gate.complete(true)
            runCurrent()
            assertTrue(vm.environments.value.isEmpty())
            assertEquals(EnvironmentSettingsDialog.Hidden, vm.state.value.dialog)
            assertEquals(1, ports.dismissals)
            vm.close()
        }
    }

    test("revoking via revokeEnvironment tracks in-flight requests and handles errors cleanly") {
        runTest {
            val targetId = EnvironmentId("env-fail")
            val remote = EnvironmentDescriptor(
                environmentId = targetId,
                displayName = "Failing Env",
                osPlatform = OsPlatform.Linux,
                hostname = "fail.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Offline,
            )
            val expectedError = IllegalStateException("backend revoke failed")
            val ports = FakeEnvironmentPorts(listOf(remote)).apply {
                revokeBody = { throw expectedError }
            }
            val parent = Job()
            val vm = createEnvironmentSettingsViewModel(ports, CoroutineScope(coroutineContext + parent))

            vm.revokeEnvironment(EnvironmentId("unknown"))
            vm.revokeEnvironment(targetId)
            runCurrent()
            assertEquals(listOf<Throwable>(expectedError), ports.failures)
            assertTrue(ports.operationFailure.value)
            assertTrue(vm.revokingEnvironmentIds.value.isEmpty())

            ports.dismissFailure()
            assertFalse(ports.operationFailure.value)

            ports.revokeBody = { throw CancellationException("cancelled") }
            vm.revokeEnvironment(targetId)
            runCurrent()
            assertEquals(1, ports.failures.size)

            vm.close()
            vm.revokeEnvironment(targetId)
            runCurrent()
            assertEquals(2, ports.revokedIds.size)
            parent.cancel()
        }
    }

    test("connect dialog trims optional display name, tracks generating/dismiss, and surfaces errors") {
        runTest {
            val ports = FakeEnvironmentPorts(emptyList())
            val issued = CompletableDeferred<EnvironmentConnectCommand>()
            ports.connectBody = { displayName, foreground ->
                issued.await().copy(displayName = displayName, foreground = foreground)
            }
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            vm.connect()
            runCurrent()
            val opening = assertIs<EnvironmentSettingsDialog.Connecting>(vm.state.value.dialog)
            vm.updateConnectDisplayName(opening.token, "  macbook-pro  ")
            vm.setConnectForeground(opening.token, true)
            vm.generateConnectCommand(opening.token)
            runCurrent()
            val generating = assertIs<EnvironmentSettingsDialog.Connecting>(vm.state.value.dialog)
            assertTrue(generating.generating)

            // Cannot dismiss while generating command
            vm.dismiss(generating.token)
            runCurrent()
            assertIs<EnvironmentSettingsDialog.Connecting>(vm.state.value.dialog)

            val expected = EnvironmentConnectCommand(
                unixCommand = "curl -fsSL https://kodex.example/connect.sh | sh -s -- --token tok1 --foreground",
                windowsCommand = "& ([scriptblock]::Create((irm 'https://kodex.example/connect.ps1'))) -Token 'tok1' -Foreground",
                expiresAt = kotlin.time.Instant.fromEpochSeconds(1_800_000_000),
            )
            issued.complete(expected)
            runCurrent()

            val done = assertIs<EnvironmentSettingsDialog.Connecting>(vm.state.value.dialog)
            assertFalse(done.generating)
            assertEquals("macbook-pro" to true, ports.connectRequests.single())
            assertEquals(expected.unixCommand, done.command?.unixCommand)
            assertEquals(1, ports.dismissals)

            // Blank optional display name passes null and failure keeps dialog open with error
            vm.updateConnectDisplayName(done.token, "   ")
            vm.setConnectForeground(done.token, false)
            ports.connectBody = { _, _ -> throw IllegalStateException("rate limited") }
            vm.generateConnectCommand(done.token)
            runCurrent()
            val failed = assertIs<EnvironmentSettingsDialog.Connecting>(vm.state.value.dialog)
            assertFalse(failed.generating)
            assertEquals(null to false, ports.connectRequests.last())
            assertEquals("rate limited", failed.error)
            assertTrue(ports.operationFailure.value)

            vm.dismiss(failed.token)
            runCurrent()
            assertEquals(EnvironmentSettingsDialog.Hidden, vm.state.value.dialog)
        }
    }
}

private class FakeEnvironmentPorts(
    initial: List<EnvironmentDescriptor>,
) : EnvironmentSettingsDependencies {
    override val environments = MutableStateFlow(initial)
    override val operationFailure = MutableStateFlow(false)
    val revokedIds = mutableListOf<EnvironmentId>()
    val renamed = mutableListOf<Pair<EnvironmentId, String>>()
    val connectRequests = mutableListOf<Pair<String?, Boolean>>()
    val failures = mutableListOf<Throwable>()
    var dismissals = 0
    var revokeBody: suspend (EnvironmentId) -> Boolean = { true }
    var connectBody: suspend (String?, Boolean) -> EnvironmentConnectCommand = { displayName, foreground ->
        EnvironmentConnectCommand(
            unixCommand = "curl -fsSL https://kodex.example/connect.sh | sh -s -- --token tok",
            windowsCommand = "& ([scriptblock]::Create((irm 'https://kodex.example/connect.ps1'))) -Token 'tok'",
            expiresAt = kotlin.time.Instant.fromEpochSeconds(1_800_000_000),
            displayName = displayName,
            foreground = foreground,
        )
    }

    override suspend fun revoke(environmentId: EnvironmentId): Boolean {
        revokedIds += environmentId
        return revokeBody(environmentId)
    }

    override suspend fun rename(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor {
        renamed += environmentId to displayName
        var updated: EnvironmentDescriptor? = null
        environments.update { list ->
            list.map { desc ->
                if (desc.environmentId == environmentId) desc.copy(displayName = displayName).also { updated = it } else desc
            }
        }
        return updated ?: error("Unknown environment: $environmentId")
    }

    override suspend fun createConnectCommand(
        displayName: String?,
        foreground: Boolean,
    ): EnvironmentConnectCommand {
        connectRequests += displayName to foreground
        return connectBody(displayName, foreground)
    }

    override fun reportFailure(failure: Throwable) {
        failures += failure
        operationFailure.value = true
    }

    override fun dismissFailure() {
        dismissals++
        operationFailure.value = false
    }
}
