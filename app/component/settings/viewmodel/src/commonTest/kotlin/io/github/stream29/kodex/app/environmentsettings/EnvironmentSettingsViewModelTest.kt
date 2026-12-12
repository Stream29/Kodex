@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.environmentsettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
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
import kotlin.test.assertNull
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
            vm.close()
        }
    }

    test("failed revocation keeps its diagnostic in the originating dialog") {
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

            vm.details(targetId)
            runCurrent()
            vm.requestDelete(assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog).token)
            runCurrent()
            vm.confirmDelete(assertIs<EnvironmentSettingsDialog.Deleting>(vm.state.value.dialog).token)
            runCurrent()
            val failed = assertIs<EnvironmentSettingsDialog.Deleting>(vm.state.value.dialog)
            assertFalse(failed.deleting)
            assertEquals("Could not remove environment: backend revoke failed", failed.error)
            assertEquals(listOf(targetId), ports.revokedIds)
            vm.hidePage()
            runCurrent()
            assertEquals(EnvironmentSettingsDialog.Hidden, vm.state.value.dialog)
            vm.close()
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

            // Blank optional display name passes null and failure keeps dialog open with error
            vm.updateConnectDisplayName(done.token, "   ")
            vm.setConnectForeground(done.token, false)
            ports.connectBody = { _, _ -> throw IllegalStateException("rate limited") }
            vm.generateConnectCommand(done.token)
            runCurrent()
            val failed = assertIs<EnvironmentSettingsDialog.Connecting>(vm.state.value.dialog)
            assertFalse(failed.generating)
            assertEquals(null to false, ports.connectRequests.last())
            assertEquals("Could not generate connect command: rate limited", failed.error)

            vm.dismiss(failed.token)
            runCurrent()
            assertEquals(EnvironmentSettingsDialog.Hidden, vm.state.value.dialog)
        }
    }

    test("details loads shell catalog on demand, re-fetches on connectionGeneration change, and refreshes when online") {
        runTest {
            val envId = EnvironmentId("env-linux")
            val env = EnvironmentDescriptor(
                environmentId = envId,
                displayName = "Dev Box",
                osPlatform = OsPlatform.Linux,
                hostname = "dev.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
                connectionGeneration = ConnectionGeneration(1L),
            )
            val initialCatalog = EnvironmentShellCatalog(
                environmentId = envId,
                osPlatform = OsPlatform.Linux,
                defaultShell = "bash",
                hostDefaultShell = "bash",
                shells = listOf(
                    EnvironmentShellDescriptor(
                        name = "bash",
                        kind = ShellKind.Bash,
                        source = EnvironmentShellSource.AutoDetected,
                        spec = ShellLaunchSpec.Direct("/bin/bash"),
                        version = "5.2.26",
                        isDefault = true,
                    ),
                ),
            )
            val reconnectedCatalog = initialCatalog.copy(
                shells = initialCatalog.shells + EnvironmentShellDescriptor(
                    name = "python",
                    kind = ShellKind.Python,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct("/usr/bin/python3"),
                    version = "3.12.3",
                ),
            )
            val refreshedCatalog = reconnectedCatalog.copy(
                defaultShell = "zsh",
                hostDefaultShell = "zsh",
                shells = listOf(
                    EnvironmentShellDescriptor(
                        name = "zsh",
                        kind = ShellKind.Zsh,
                        source = EnvironmentShellSource.AutoDetected,
                        spec = ShellLaunchSpec.Direct("/bin/zsh"),
                        version = "5.9",
                        isDefault = true,
                    ),
                ) + reconnectedCatalog.shells.map { it.copy(isDefault = false) },
            )
            val ports = FakeEnvironmentPorts(listOf(env)).apply {
                shellCatalogs[envId] = initialCatalog
                refreshShellsBody = {
                    shellCatalogs[envId] = refreshedCatalog
                    refreshedCatalog
                }
            }
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            vm.details(envId)
            runCurrent()
            val loaded = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertEquals(listOf(envId), ports.listShellCalls)
            assertFalse(loaded.loadingShells)
            assertEquals(listOf("bash"), loaded.shellCatalog?.shells?.map { it.name })

            // Reconnection with new connectionGeneration automatically re-fetches shell catalog
            ports.shellCatalogs[envId] = reconnectedCatalog
            ports.environments.value = listOf(env.copy(connectionGeneration = ConnectionGeneration(2L)))
            runCurrent()
            val afterReconnect = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertEquals(2, ports.listShellCalls.size)
            assertEquals(listOf("bash", "python"), afterReconnect.shellCatalog?.shells?.map { it.name })

            // Refresh while online updates catalog in place
            vm.refreshShells(afterReconnect.token)
            runCurrent()
            val afterRefresh = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertEquals(listOf(envId), ports.refreshShellCalls)
            assertEquals("zsh", afterRefresh.shellCatalog?.defaultShell)
            assertEquals(listOf("zsh", "bash", "python"), afterRefresh.shellCatalog?.shells?.map { it.name })

            // Refresh while offline is ignored
            ports.environments.value = listOf(env.copy(status = EnvironmentStatus.Offline, connectionGeneration = ConnectionGeneration(2L)))
            runCurrent()
            vm.refreshShells(afterRefresh.token)
            runCurrent()
            assertEquals(1, ports.refreshShellCalls.size)
            vm.close()
        }
    }

    test("addShell and editShell enforce validation, Python kind lock, and minimal Derived spec") {
        runTest {
            val envId = EnvironmentId("env-shells")
            val env = EnvironmentDescriptor(
                environmentId = envId,
                displayName = "ML Host",
                osPlatform = OsPlatform.Linux,
                hostname = "ml.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
                connectionGeneration = ConnectionGeneration(1L),
            )
            val catalog = EnvironmentShellCatalog(
                environmentId = envId,
                osPlatform = OsPlatform.Linux,
                defaultShell = "bash",
                hostDefaultShell = "bash",
                shells = listOf(
                    EnvironmentShellDescriptor(
                        name = "bash",
                        kind = ShellKind.Bash,
                        source = EnvironmentShellSource.AutoDetected,
                        spec = ShellLaunchSpec.Direct("/bin/bash"),
                        version = "5.2",
                        isDefault = true,
                    ),
                    EnvironmentShellDescriptor(
                        name = "python",
                        kind = ShellKind.Python,
                        source = EnvironmentShellSource.AutoDetected,
                        spec = ShellLaunchSpec.Direct("/usr/bin/python3"),
                        version = "3.12",
                    ),
                ),
            )
            val ports = FakeEnvironmentPorts(listOf(env)).apply {
                shellCatalogs[envId] = catalog
            }
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            vm.details(envId)
            runCurrent()
            val details = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            vm.addShell(details.token)
            runCurrent()
            val adding = assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog)

            // Reject shadowing auto-detected shell
            vm.updateShellDraft(adding.token) {
                it.copy(name = "bash", executable = "/usr/local/bin/bash")
            }
            vm.saveShell(adding.token)
            runCurrent()
            assertTrue(assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog).error?.contains("auto-detected") == true)

            // Reject reserved KODEX_* env var on direct shell
            vm.updateShellDraft(adding.token) {
                it.copy(name = "custom-bash", executable = "/usr/local/bin/bash", envText = "KODEX_TOKEN=1")
            }
            vm.saveShell(adding.token)
            runCurrent()
            assertTrue(assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog).error?.contains("KODEX_") == true)

            // Switch to Derived with Python base -> kind is locked to Python even if caller attempts Bash
            vm.updateShellDraft(adding.token) {
                it.copy(
                    name = "py-ml",
                    mode = EnvironmentShellFormMode.Derived,
                    base = "python",
                    kind = ShellKind.Bash,
                    script = "import math",
                    description = "ML python",
                )
            }
            runCurrent()
            val derivedDialog = assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog)
            assertEquals(ShellKind.Python, derivedDialog.draft.kind)

            vm.saveShell(derivedDialog.token)
            runCurrent()
            val savedReq = ports.upsertShellCalls.single()
            assertEquals("py-ml", savedReq.name)
            assertEquals(ShellKind.Python, savedReq.kind)
            assertEquals(UpsertEnvironmentShellMode.CreateOnly, savedReq.mode)
            assertEquals(ShellLaunchSpec.Derived(base = "python", script = "import math"), savedReq.spec)
            val backToDetails = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertTrue(backToDetails.shellCatalog?.shells?.any { it.name == "py-ml" } == true)

            // Edit existing shell keeps name immutable and sends UpdateOnly
            vm.editShell(backToDetails.token, "py-ml")
            runCurrent()
            val editing = assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog)
            assertEquals("py-ml", editing.originalName)
            vm.updateShellDraft(editing.token) { it.copy(name = "ignored-rename", script = "import json") }
            assertEquals("py-ml", assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog).draft.name)
            vm.saveShell(editing.token)
            runCurrent()
            val updateReq = ports.upsertShellCalls.last()
            assertEquals(UpsertEnvironmentShellMode.UpdateOnly, updateReq.mode)
            assertEquals("py-ml", updateReq.name)
            assertEquals(ShellLaunchSpec.Derived(base = "python", script = "import json"), updateReq.spec)

            // Dismissing EditingShell returns to Details without closing Details
            val detailsAfterEdit = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            vm.addShell(detailsAfterEdit.token)
            runCurrent()
            val secondAdd = assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog)
            vm.dismiss(secondAdd.token)
            runCurrent()
            assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            vm.close()
        }
    }

    test("setDefaultShell and deleteShell update Details catalog in place and surface errors cleanly") {
        runTest {
            val envId = EnvironmentId("env-default")
            val env = EnvironmentDescriptor(
                environmentId = envId,
                displayName = "Worker",
                osPlatform = OsPlatform.Linux,
                hostname = "worker.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            )
            val catalog = EnvironmentShellCatalog(
                environmentId = envId,
                osPlatform = OsPlatform.Linux,
                defaultShell = "bash",
                hostDefaultShell = "bash",
                shells = listOf(
                    EnvironmentShellDescriptor(
                        name = "bash",
                        kind = ShellKind.Bash,
                        source = EnvironmentShellSource.AutoDetected,
                        spec = ShellLaunchSpec.Direct("/bin/bash"),
                        isDefault = true,
                    ),
                    EnvironmentShellDescriptor(
                        name = "dev-bash",
                        kind = ShellKind.Bash,
                        source = EnvironmentShellSource.Registered,
                        spec = ShellLaunchSpec.Derived("bash", "export DEV=1"),
                    ),
                ),
            )
            val ports = FakeEnvironmentPorts(listOf(env)).apply {
                shellCatalogs[envId] = catalog
            }
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            vm.details(envId)
            runCurrent()
            val details = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)

            vm.setDefaultShell(details.token, "dev-bash")
            runCurrent()
            val afterOverride = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertEquals("dev-bash", afterOverride.shellCatalog?.defaultShellOverride)
            assertEquals("dev-bash", afterOverride.shellCatalog?.defaultShell)

            vm.setDefaultShell(afterOverride.token, null)
            runCurrent()
            val afterReset = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertNull(afterReset.shellCatalog?.defaultShellOverride)
            assertEquals("bash", afterReset.shellCatalog?.defaultShell)

            vm.requestDeleteShell(afterReset.token, "dev-bash")
            runCurrent()
            val deleting = assertIs<EnvironmentSettingsDialog.DeletingShell>(vm.state.value.dialog)
            ports.deleteShellBody = { throw IllegalStateException("derived shell depends on it") }
            vm.confirmDeleteShell(deleting.token)
            runCurrent()
            val deleteFailed = assertIs<EnvironmentSettingsDialog.DeletingShell>(vm.state.value.dialog)
            assertEquals("Could not remove shell: derived shell depends on it", deleteFailed.error)

            ports.deleteShellBody = null
            vm.confirmDeleteShell(deleteFailed.token)
            runCurrent()
            val afterDelete = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertTrue(afterDelete.shellCatalog?.shells?.none { it.name == "dev-bash" } == true)
            vm.close()
        }
    }
}

private class FakeEnvironmentPorts(
    initial: List<EnvironmentDescriptor>,
) : EnvironmentSettingsDependencies {
    override val environments = MutableStateFlow(initial)
    val revokedIds = mutableListOf<EnvironmentId>()
    val renamed = mutableListOf<Pair<EnvironmentId, String>>()
    val connectRequests = mutableListOf<Pair<String?, Boolean>>()
    val shellCatalogs = mutableMapOf<EnvironmentId, EnvironmentShellCatalog>()
    val listShellCalls = mutableListOf<EnvironmentId>()
    val refreshShellCalls = mutableListOf<EnvironmentId>()
    val upsertShellCalls = mutableListOf<UpsertEnvironmentShellRequest>()
    val deleteShellCalls = mutableListOf<DeleteEnvironmentShellRequest>()
    val setDefaultShellCalls = mutableListOf<SetEnvironmentDefaultShellRequest>()
    var revokeBody: suspend (EnvironmentId) -> Boolean = { true }
    var refreshShellsBody: (suspend (EnvironmentId) -> EnvironmentShellCatalog)? = null
    var deleteShellBody: (suspend (DeleteEnvironmentShellRequest) -> EnvironmentShellCatalog)? = null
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

    override suspend fun listShells(environmentId: EnvironmentId): EnvironmentShellCatalog {
        listShellCalls += environmentId
        return shellCatalogs[environmentId] ?: EnvironmentShellCatalog(
            environmentId = environmentId,
            osPlatform = environments.value.firstOrNull { it.environmentId == environmentId }?.osPlatform ?: OsPlatform.Linux,
        )
    }

    override suspend fun upsertShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog {
        upsertShellCalls += request
        val current = shellCatalogs[request.environmentId] ?: EnvironmentShellCatalog(
            environmentId = request.environmentId,
            osPlatform = OsPlatform.Linux,
        )
        val updatedDescriptor = EnvironmentShellDescriptor(
            name = request.name,
            kind = request.kind,
            source = EnvironmentShellSource.Registered,
            spec = request.spec,
            description = request.description,
            isDefault = current.defaultShell == request.name,
        )
        val next = current.copy(
            shells = current.shells.filterNot { it.name == request.name } + updatedDescriptor,
        )
        shellCatalogs[request.environmentId] = next
        return next
    }

    override suspend fun deleteShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog {
        deleteShellCalls += request
        deleteShellBody?.let { return it(request) }
        val current = shellCatalogs.getValue(request.environmentId)
        val nextOverride = current.defaultShellOverride?.takeUnless { it == request.name }
        val nextDefault = nextOverride ?: current.hostDefaultShell
        val next = current.copy(
            defaultShellOverride = nextOverride,
            defaultShell = nextDefault,
            shells = current.shells.filterNot { it.name == request.name }.map { it.copy(isDefault = it.name == nextDefault) },
        )
        shellCatalogs[request.environmentId] = next
        return next
    }

    override suspend fun setDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog {
        setDefaultShellCalls += request
        val current = shellCatalogs.getValue(request.environmentId)
        val nextDefault = request.name ?: current.hostDefaultShell
        val next = current.copy(
            defaultShellOverride = request.name,
            defaultShell = nextDefault,
            shells = current.shells.map { it.copy(isDefault = it.name == nextDefault) },
        )
        shellCatalogs[request.environmentId] = next
        return next
    }

    override suspend fun refreshShells(environmentId: EnvironmentId): EnvironmentShellCatalog {
        refreshShellCalls += environmentId
        refreshShellsBody?.let { return it(environmentId) }
        return shellCatalogs.getValue(environmentId)
    }
}
