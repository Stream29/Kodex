@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.acp

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

val acpClientSettingsTest by testSuite {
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
                val refreshed = assertIs<AcpClientDialog.Editing>(vm.state.value.dialog)
                assertEquals("Renamed", refreshed.name)
                assertEquals(edit.environmentId, refreshed.environmentId)
                assertEquals(edit.command, refreshed.command)
                assertEquals(edit.argsText, refreshed.argsText)
                assertTrue(refreshed.defaults.isEmpty())
                assertEquals(acpSession().configOptions, refreshed.cachedConfigOptions)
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
