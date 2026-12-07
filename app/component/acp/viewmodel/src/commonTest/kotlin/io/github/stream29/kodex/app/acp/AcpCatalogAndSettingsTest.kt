@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.acp

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val acpCatalogAndSettingsTest by testSuite {
    test("catalog refreshes silently on a new nonce and unsubscribes on close") {
        runTest {
            val business = FakeAcpBusiness()
            createAcpCatalogViewModel(this, business, {}, {}, { _, _ -> }).use { vm ->
                runCurrent()
                val initial = vm.state.value
                assertFalse(initial.loading)
                assertEquals(listOf(true), business.catalogFilters)
                assertEquals(1, business.catalogNonce.subscriptionCount.value)

                val updated = acpSession().copy(title = "Renamed elsewhere")
                business.sessions[testSessionId] = updated
                val gate = CompletableDeferred<Unit>()
                business.catalogGate = gate
                business.catalogNonce.value++
                runCurrent()
                assertEquals(listOf(true, true), business.catalogFilters)
                assertFalse(vm.state.value.loading)
                assertEquals(initial.groups, vm.state.value.groups)

                gate.complete(Unit)
                runCurrent()
                assertFalse(vm.state.value.loading)
                assertEquals(updated, vm.state.value.groups.single().directories.single().sessions.single())
            }
            runCurrent()
            assertEquals(0, business.catalogNonce.subscriptionCount.value)
        }
    }

    test("catalog catches up after a stream failure and retries while open") {
        runTest {
            val business = FakeAcpBusiness()
            var attempts = 0
            business.catalogStream = {
                when (++attempts) {
                    1 -> flow {
                        emit(business.catalogNonce.value)
                        error("Disconnected")
                    }
                    2 -> flow { emit(business.catalogNonce.value) }
                    else -> error("Disconnected again")
                }
            }
            createAcpCatalogViewModel(this, business, {}, {}, { _, _ -> }).use { vm ->
                runCurrent()
                val updated = acpSession().copy(online = false)
                business.sessions[testSessionId] = updated
                business.catalogNonce.value++
                advanceTimeBy(999)
                runCurrent()
                assertEquals(1, attempts)
                assertEquals(listOf(true), business.catalogFilters)

                advanceTimeBy(1)
                runCurrent()
                assertEquals(2, attempts)
                assertEquals(listOf(true, true), business.catalogFilters)
                assertFalse(vm.state.value.groups.single().online)

                advanceTimeBy(5_000)
                runCurrent()
                assertEquals(7, attempts)
                assertNull(vm.state.value.loadError)
            }
        }
    }

    test("catalog groups by client and cwd, navigates, and refreshes after mutations") {
        runTest {
            val business = FakeAcpBusiness()
            val second = acpSession(2).copy(cwd = "/other", state = testRunning)
            val third = acpSession(3).copy(
                clientConfigId = "cfg-laptop", clientName = "Laptop ACP", environmentName = "laptop", archived = true,
            )
            business.sessions[second.sessionId] = second
            business.sessions[third.sessionId] = third
            val opened = mutableListOf<AcpSessionId>()
            val requested = mutableListOf<Pair<String?, String?>>()
            createAcpCatalogViewModel(
                backgroundScope, business, { opened += it }, { requested += null to null },
                { id, cwd -> requested += id to cwd },
            ).use { vm ->
                runCurrent()
                fun sessions() = vm.state.value.groups.flatMap { it.directories }.flatMap { it.sessions }
                assertEquals(listOf("/workspace", "/other"), vm.state.value.groups.first().directories.map { it.cwd })
                assertTrue(vm.state.value.groups.last().directories.isEmpty())
                vm.openSession(testSessionId)
                vm.openSession(third.sessionId)
                vm.requestNewSession()
                vm.requestNewSessionForClient(testClient.id, "/other")
                vm.requestNewSessionForClient("unknown", "/other")
                assertEquals(listOf(testSessionId), opened)
                assertEquals(listOf(null to null, testClient.id to "/other"), requested)

                vm.deleteSession(second.sessionId)
                runCurrent()
                assertTrue(business.deleted.isEmpty())
                assertTrue(vm.state.value.actionError.orEmpty().contains("Stop"))
                vm.stopSession(second.sessionId)
                vm.renameSession(testSessionId, "  A new title  ")
                runCurrent()
                assertEquals(listOf(second.sessionId), business.stopped)
                assertEquals("A new title", sessions().first().title)

                vm.setArchived(testSessionId, true)
                runCurrent()
                assertEquals(listOf(second), sessions())
                val reads = business.catalogFilters.size
                vm.toggleGroupArchived("client:${testClient.id}")
                runCurrent()
                assertEquals(listOf("desktop", "laptop"), vm.state.value.groups.map { it.environmentName })
                assertEquals(listOf(testSessionId, second.sessionId), sessions().map { it.sessionId })
                vm.toggleGroupArchived("client:${third.clientConfigId}")
                assertEquals(reads, business.catalogFilters.size)
                assertEquals(listOf(testSessionId, second.sessionId, third.sessionId), sessions().map { it.sessionId })
                vm.setArchived(testSessionId, false)
                vm.deleteSession(third.sessionId)
                runCurrent()
                assertFalse(sessions().first().archived)
                assertEquals(listOf(testSessionId to true, testSessionId to false), business.archives)
                assertEquals(listOf(third.sessionId), business.deleted)
                assertEquals(listOf(testSessionId, second.sessionId), sessions().map { it.sessionId })
                assertTrue(business.catalogFilters.last())
            }
        }
    }

    test("catalog preserves client identity during config refresh and disambiguates paths within a client") {
        runTest {
            val business = FakeAcpBusiness()
            val agyClient = testClientConfig(id = "cfg-agy", name = "agy-macbook", environmentName = "macbook-pro", online = true)
            val claudeClient = testClientConfig(id = "cfg-claude", name = "claude-macbook", environmentName = "macbook-pro", online = false)
            business.clients[agyClient.id] = agyClient
            business.clients[claudeClient.id] = claudeClient
            business.sessions.clear()
            business.sessions[AcpSessionId(1)] = acpSession(1).copy(
                environmentName = "macbook-pro",
                cwd = "/Users/stream/push/BuildKodex",
                clientConfigId = agyClient.id,
                clientName = agyClient.name,
            )
            business.sessions[AcpSessionId(2)] = acpSession(2).copy(
                environmentName = "macbook-pro",
                cwd = "/Users/stream/work/BuildKodex",
                clientConfigId = agyClient.id,
                clientName = agyClient.name,
            )
            val archivedClaude = acpSession(3).copy(
                environmentName = "macbook-pro",
                cwd = "/Users/stream/push/BuildKodex",
                clientConfigId = claudeClient.id,
                clientName = claudeClient.name,
                archived = true,
            )
            business.sessions[archivedClaude.sessionId] = archivedClaude
            business.sessions[AcpSessionId(4)] = acpSession(4).copy(
                environmentName = "ubuntu",
                cwd = "/home/stream/playground",
                clientConfigId = "cfg-ubuntu",
                clientName = "Ubuntu ACP",
            )
            val requestedForClient = mutableListOf<Pair<String, String?>>()
            createAcpCatalogViewModel(
                backgroundScope,
                business,
                onOpenSession = {},
                onNewSession = {},
                onNewSessionForClient = { clientId, cwd -> requestedForClient += clientId to cwd },
            ).use { vm ->
                runCurrent()
                val groups = vm.state.value.groups
                assertEquals(listOf("client:cfg-agy", "client:cfg-claude", "client:cfg-ubuntu"), groups.map { it.groupId })
                assertEquals(listOf("agy-macbook", "claude-macbook", "Ubuntu ACP"), groups.map { it.displayName })
                assertEquals(listOf(true, false, true), groups.map { it.online })
                // Duplicate basenames inside agy-macbook disambiguate; claude-macbook has only one BuildKodex so disambiguation is null.
                assertEquals(listOf("push", "work"), groups[0].directories.map { it.disambiguation })
                assertTrue(groups[1].directories.isEmpty())
                vm.toggleGroupArchived(groups[1].groupId)
                assertEquals(groups[0], vm.state.value.groups[0])
                assertEquals(archivedClaude, vm.state.value.groups[1].directories.single().sessions.single())
                assertNull(vm.state.value.groups[1].directories.single().disambiguation)

                vm.requestNewSessionForClient("cfg-agy", null)
                vm.requestNewSessionForClient("cfg-claude", "/Users/stream/push/BuildKodex")
                vm.requestNewSessionForClient("cfg-claude", "/nonexistent")
                assertEquals(
                    listOf("cfg-agy" to null, "cfg-claude" to "/Users/stream/push/BuildKodex"),
                    requestedForClient,
                )
                vm.toggleGroupArchived(groups[1].groupId)
                assertEquals(groups, vm.state.value.groups)

                business.clients["cfg-ubuntu"] = testClientConfig("cfg-ubuntu", "Renamed Ubuntu ACP", "ubuntu")
                vm.refresh()
                runCurrent()
                val refreshed = vm.state.value.groups.last()
                assertEquals(groups.last().groupId, refreshed.groupId)
                assertEquals(groups.last().directories, refreshed.directories)
                assertEquals("Renamed Ubuntu ACP", refreshed.displayName)
            }
        }
    }

    test("new ACP session openForClient selects exact client config and optional directory") {
        runTest {
            val business = FakeAcpBusiness()
            val agyClient = testClientConfig(id = "cfg-agy", name = "agy-macbook", environmentName = "macbook-pro", online = true)
            val claudeClient = testClientConfig(id = "cfg-claude", name = "claude-macbook", environmentName = "macbook-pro", online = true)
            business.clients[agyClient.id] = agyClient
            business.clients[claudeClient.id] = claudeClient
            createNewAcpSessionViewModel(
                backgroundScope,
                business,
                resolveDefaultDirectory = { "/home/${it.name}" },
                onCreated = {},
            ).use { vm ->
                runCurrent()
                assertEquals(agyClient.id, vm.state.value.selectedClient?.id)
                vm.openForClient(claudeClient.id, "/Users/stream/BuildKodex")
                runCurrent()
                assertEquals(claudeClient.id, vm.state.value.selectedClient?.id)
                assertEquals("/Users/stream/BuildKodex", vm.state.value.cwd)

                vm.openForClient(agyClient.id, null)
                runCurrent()
                assertEquals(agyClient.id, vm.state.value.selectedClient?.id)
                assertEquals("/home/agy-macbook", vm.state.value.cwd)
            }
        }
    }

    test("new session only submits the current client draft revision and emits the spawned ID") {
        runTest {
            val business = FakeAcpBusiness()
            val offline = testClientConfig("cfg-offline", "Offline ACP", online = false)
            business.clients[offline.id] = offline
            business.clients[testClient.id] = testClient
            val created = mutableListOf<AcpSessionId>()
            createNewAcpSessionViewModel(backgroundScope, business, { "/home/default" }, { created += it }).use { vm ->
                runCurrent()
                assertEquals(testClient.id, vm.state.value.selectedClient?.id)
                assertEquals("/home/default", vm.state.value.cwd)
                vm.selectClient(offline)
                vm.setWorkingDirectory("/offline")
                assertFalse(vm.state.value.canStart)
                vm.selectClient(testClient)
                vm.setInitialPrompt("First prompt")
                val stale = vm.state.value.revision
                vm.setWorkingDirectory("/another directory")
                vm.setConfigOverride("mode", "other")
                vm.setConfigOverride("model", "other")
                vm.setConfigOverride("model", null)
                vm.submit(stale)
                runCurrent()
                assertTrue(business.spawns.isEmpty())

                val revision = vm.state.value.revision
                business.spawnGate = CompletableDeferred()
                vm.submit(revision)
                vm.submit(revision)
                runCurrent()
                assertEquals(FakeAcpBusiness.Spawn(
                    testClient.id, "/another directory", mapOf("mode" to "other"),
                    listOf(AcpPromptPart.Text("First prompt")),
                ), business.spawns.single())
                assertTrue(created.isEmpty())
                business.spawnGate?.complete(Unit)
                runCurrent()
                assertEquals(listOf(AcpSessionId(2)), created)
                assertEquals("", vm.state.value.initialPrompt)
                assertTrue(vm.state.value.configOverrides.isEmpty())
                vm.submit(vm.state.value.revision)
                runCurrent()
                assertNull(business.spawns.last().prompt)
                assertEquals(listOf(AcpSessionId(2), AcpSessionId(3)), created)
            }
        }
    }

    test("failed spawn preserves its draft and does not navigate or replay") {
        runTest {
            val business = FakeAcpBusiness().apply {
                clients[testClient.id] = testClient
                spawnFailure = IllegalStateException("unavailable")
            }
            createNewAcpSessionViewModel(backgroundScope, business, { null }, { error("No session was created") }).use { vm ->
                runCurrent()
                vm.setWorkingDirectory("/workspace")
                vm.setInitialPrompt("Keep me")
                vm.submit(vm.state.value.revision)
                runCurrent()
                assertEquals("unavailable", vm.state.value.actionError)
                assertEquals("Keep me", vm.state.value.initialPrompt)
                assertFalse(vm.state.value.submitting)
                assertEquals(1, business.spawns.size)
            }
        }
    }

    test("an older default lookup cannot replace a directory selected from the catalog or picker") {
        runTest {
            val business = FakeAcpBusiness()
            val other = testClientConfig("cfg-other", "Other ACP")
            business.clients[testClient.id] = testClient
            business.clients[other.id] = other
            val home = CompletableDeferred<String>()
            createNewAcpSessionViewModel(backgroundScope, business, { home.await() }, {}).use { vm ->
                runCurrent()
                vm.setInitialPrompt("Two lines\nof prompt")
                vm.openForClient(other.id, "/group")
                runCurrent()
                assertEquals(other.id, vm.state.value.selectedClient?.id)
                assertEquals("/group", vm.state.value.cwd)
                vm.selectClient(testClient)
                runCurrent()
                vm.setWorkingDirectory("/picked")
                home.complete("/home/default")
                runCurrent()
                assertEquals("/picked", vm.state.value.cwd)
                assertEquals("Two lines\nof prompt", vm.state.value.initialPrompt)
                assertTrue(vm.state.value.canSend)

                business.clients.remove(other.id)
                vm.openForClient(other.id, "/group")
                runCurrent()
                assertNull(vm.state.value.selectedClient)
                assertFalse(vm.state.value.canSend)
            }
        }
    }

    test("client settings add, probe, edit, and delete through tokenized dialogs") {
        runTest {
            val business = FakeAcpBusiness()
            createAcpConfigViewModel(backgroundScope, business).use { vm ->
                runCurrent()
                assertTrue(vm.state.value.clients.isEmpty())

                vm.add("desktop-id")
                val add = assertIs<AcpClientDialog.Editing>(vm.state.value.dialog)
                assertTrue(add.isNew)
                assertNull(add.clientId)
                assertEquals("desktop-id", add.environmentId)
                assertEquals("agy", add.command)
                assertEquals("acp --process-per-session --dangerously-skip-permissions", add.argsText)
                val defaults = mapOf("model" to "other")
                vm.updateDraft(
                    add.token, "  My client  ", add.environmentId, "client",
                    """acp "two words" 'a "quote"' "" escaped\ space "it's C:\Tools"""", defaults,
                )
                business.saveGate = CompletableDeferred()
                vm.save(add.token)
                vm.save(add.token)
                vm.dismiss(add.token)
                runCurrent()
                assertTrue(assertIs<AcpClientDialog.Editing>(vm.state.value.dialog).saving)
                assertEquals(listOf<String?>(null), business.clientSaves)
                business.saveGate?.complete(Unit)
                runCurrent()
                assertEquals(AcpClientDialog.Hidden, vm.state.value.dialog)
                val created = vm.state.value.clients.single()
                assertEquals("My client", created.name)
                assertEquals(listOf("acp", "two words", "a \"quote\"", "", "escaped space", "it's C:\\Tools"), created.args)
                assertEquals(defaults, created.defaults)
                assertEquals(2, business.clientLists)

                vm.details(created.id)
                val details = assertIs<AcpClientDialog.Details>(vm.state.value.dialog)
                assertEquals(created, details.client)
                vm.probeOptions(details.token)
                vm.probeOptions(details.token)
                assertTrue(assertIs<AcpClientDialog.Details>(vm.state.value.dialog).probing)
                runCurrent()
                val probed = assertIs<AcpClientDialog.Details>(vm.state.value.dialog)
                assertFalse(probed.probing)
                assertEquals<Pair<String, String?>>(created.id to null, business.probes.single())
                assertEquals(acpSession().configOptions, probed.client.cachedConfigOptions)
                assertEquals(probed.client, vm.state.value.clients.single())

                vm.edit(details.token)
                val edit = assertIs<AcpClientDialog.Editing>(vm.state.value.dialog)
                assertFalse(edit.isNew)
                assertEquals(created.id, edit.clientId)
                assertNotEquals(details.token, edit.token)
                vm.dismiss(details.token)
                vm.updateDraft(edit.token, "Renamed", "another-daemon", "another-command", "'invalid", emptyMap())
                vm.probeOptions(edit.token)
                runCurrent()
                val refreshedEditor = assertIs<AcpClientDialog.Editing>(vm.state.value.dialog)
                assertEquals("Renamed", refreshedEditor.name)
                assertEquals(edit.environmentId, refreshedEditor.environmentId)
                assertEquals(edit.command, refreshedEditor.command)
                assertEquals(edit.argsText, refreshedEditor.argsText)
                assertTrue(refreshedEditor.defaults.isEmpty())
                assertEquals(acpSession().configOptions, refreshedEditor.cachedConfigOptions)
                assertEquals(2, business.probes.size)
                vm.save(edit.token)
                runCurrent()
                assertEquals(AcpClientDialog.Hidden, vm.state.value.dialog)
                val updated = vm.state.value.clients.single()
                assertEquals(created.id, updated.id)
                assertEquals("Renamed", updated.name)
                assertEquals(created.args, updated.args)
                assertEquals(listOf(null, created.id), business.clientSaves)

                vm.details(updated.id)
                val updatedDetails = assertIs<AcpClientDialog.Details>(vm.state.value.dialog)
                vm.requestDelete(updatedDetails.token)
                val delete = assertIs<AcpClientDialog.Deleting>(vm.state.value.dialog)
                assertEquals(updated, delete.client)
                vm.confirmDelete(updatedDetails.token)
                vm.confirmDelete(delete.token)
                vm.confirmDelete(delete.token)
                assertTrue(assertIs<AcpClientDialog.Deleting>(vm.state.value.dialog).deleting)
                runCurrent()
                assertEquals(listOf(created.id), business.deletedClients)
                assertEquals(4, business.clientLists)
                assertTrue(vm.state.value.clients.isEmpty())
                assertEquals(AcpClientDialog.Hidden, vm.state.value.dialog)
            }
        }
    }

    test("client editor keeps its draft on invalid arguments or failed save and ignores dismissed tokens") {
        runTest {
            val business = FakeAcpBusiness()
            createAcpConfigViewModel(backgroundScope, business).use { vm ->
                runCurrent()
                vm.add("desktop-id")
                val edit = assertIs<AcpClientDialog.Editing>(vm.state.value.dialog)
                vm.updateDraft(edit.token, "Client", edit.environmentId, edit.command, "'unclosed", emptyMap())
                vm.probeOptions(edit.token)
                assertNotNull(assertIs<AcpClientDialog.Editing>(vm.state.value.dialog).probeError)
                vm.save(edit.token)
                assertNotNull(assertIs<AcpClientDialog.Editing>(vm.state.value.dialog).error)
                assertTrue(business.clientSaves.isEmpty())
                assertTrue(business.probes.isEmpty())

                business.saveFailure = IllegalStateException("Save rejected")
                vm.updateDraft(edit.token, "Client", edit.environmentId, edit.command, "acp", emptyMap())
                vm.save(edit.token)
                runCurrent()
                val failed = assertIs<AcpClientDialog.Editing>(vm.state.value.dialog)
                assertFalse(failed.saving)
                assertEquals("Client", failed.name)
                assertEquals("acp", failed.argsText)
                assertEquals("Save rejected", failed.error)

                vm.dismiss(edit.token)
                assertEquals(AcpClientDialog.Hidden, vm.state.value.dialog)
                vm.add()
                val replacement = vm.state.value.dialog
                vm.save(edit.token)
                vm.dismiss(edit.token)
                assertEquals(replacement, vm.state.value.dialog)
                assertEquals(1, business.clientSaves.size)
            }
        }
    }
}
