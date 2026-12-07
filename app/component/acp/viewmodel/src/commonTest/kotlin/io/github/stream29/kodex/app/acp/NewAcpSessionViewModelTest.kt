@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.acp

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val newAcpSessionViewModelTest by testSuite {
    test("launch uses cached options immediately, probes uncached profiles, and sends only explicit overrides") {
        runTest {
            val options = acpSession().configOptions
            val model = options.first()
            val mode = options[1]
            val offline = client("offline").copy(online = false)
            val cached = client("desktop").copy(cachedConfigOptions = options)
            val uncached = client("custom").copy(defaults = mapOf(model.id to "other"))
            val result = CompletableDeferred<Unit>()
            val business = FakeAcpBusiness().apply {
                listOf(offline, cached, uncached).forEach { clients[it.id] = it }
                probeOptions = { _, _ -> result.await(); options }
            }
            val created = mutableListOf<AcpSessionId>()
            createNewAcpSessionViewModel(
                backgroundScope, business, { "/home/${it.environmentId}" }, { created += it },
            ).use { vm ->
                runCurrent()
                assertEquals(listOf(offline, cached, uncached), vm.state.value.clients)
                assertEquals(cached, vm.state.value.selectedClient)
                assertEquals(options, vm.state.value.configOptions)
                assertEquals("/home/desktop-id", vm.state.value.cwd)
                assertTrue(business.probes.isEmpty())
                vm.setConfigOverride(model.id, "old override")

                vm.selectClient(uncached)
                assertEquals(uncached, vm.state.value.selectedClient)
                assertTrue(vm.state.value.configOverrides.isEmpty())
                assertTrue(vm.state.value.configOptions.isEmpty())
                assertTrue(vm.state.value.probingOptions)
                runCurrent()
                assertEquals("/home/custom-id", vm.state.value.cwd)
                assertEquals<Pair<String, String?>>(uncached.id to "/home/custom-id", business.probes.single())
                result.complete(Unit)
                runCurrent()
                assertFalse(vm.state.value.probingOptions)
                assertEquals(options, vm.state.value.configOptions)
                assertEquals(options, vm.state.value.selectedClient?.cachedConfigOptions)
                assertEquals("other", vm.effectiveOptionValue(model))
                assertEquals(mode.currentValue, vm.effectiveOptionValue(mode))
                vm.setConfigOverride(model.id, "default")
                assertEquals("default", vm.effectiveOptionValue(model))
                vm.setConfigOverride(model.id, null)
                assertEquals("other", vm.effectiveOptionValue(model))
                vm.setConfigOverride(mode.id, "other")
                vm.setInitialPrompt("First prompt")
                assertTrue(vm.state.value.canSend)
                vm.submit(vm.state.value.revision)
                runCurrent()
                assertEquals(FakeAcpBusiness.Spawn(
                    uncached.id, "/home/custom-id", mapOf(mode.id to "other"),
                    listOf(AcpPromptPart.Text("First prompt")),
                ), business.spawns.single())
                assertEquals(listOf(AcpSessionId(2)), created)
            }
        }
    }

    test("a late probe cannot replace the next client's cached options") {
        runTest {
            val uncached = client("first")
            val cached = client("second").copy(cachedConfigOptions = acpSession().configOptions.drop(1))
            val result = CompletableDeferred<Unit>()
            val business = FakeAcpBusiness().apply {
                clients[uncached.id] = uncached
                clients[cached.id] = cached
                probeOptions = { _, _ ->
                    withContext(NonCancellable) { result.await() }
                    acpSession().configOptions
                }
            }
            createNewAcpSessionViewModel(backgroundScope, business, { null }, {}).use { vm ->
                runCurrent()
                assertEquals<Pair<String, String?>>(uncached.id to null, business.probes.single())
                assertTrue(vm.state.value.probingOptions)
                vm.selectClient(cached)
                result.complete(Unit)
                runCurrent()
                assertFalse(vm.state.value.probingOptions)
                assertEquals(cached, vm.state.value.selectedClient)
                assertEquals(cached.cachedConfigOptions, vm.state.value.configOptions)
            }
        }
    }

    test("offline profiles do not fall back or probe, and a probe failure does not block launch") {
        runTest {
            val offline = client("offline").copy(online = false)
            val online = client("online")
            val business = FakeAcpBusiness().apply {
                clients[offline.id] = offline
                probeOptions = { _, _ -> error("Probe failed") }
            }
            createNewAcpSessionViewModel(backgroundScope, business, { "/workspace" }, {}).use { vm ->
                runCurrent()
                assertNull(vm.state.value.selectedClient)
                assertTrue(business.probes.isEmpty())
                vm.setWorkingDirectory("/workspace")
                vm.setInitialPrompt("Launch")
                assertFalse(vm.state.value.canSend)

                business.clients[online.id] = online
                vm.refresh()
                runCurrent()
                assertEquals(online, vm.state.value.selectedClient)
                assertFalse(vm.state.value.probingOptions)
                assertEquals("Probe failed", vm.state.value.probeError)
                assertTrue(vm.state.value.canSend)
            }
        }
    }

    test("an online environment alone never admits a new session") {
        runTest {
            val business = FakeAcpBusiness()
            createNewAcpSessionViewModel(backgroundScope, business, { error("No client selected") }, {}).use { vm ->
                runCurrent()
                vm.setWorkingDirectory("/workspace")
                vm.setInitialPrompt("Start anyway")
                assertFalse(vm.state.value.canStart)
                assertFalse(vm.state.value.canSend)
                vm.submit(vm.state.value.revision)
                runCurrent()
                assertTrue(business.spawns.isEmpty())
                assertEquals(0, business.environmentLists)
            }
        }
    }
}

private fun client(id: String) = AcpClientConfig(
    id = id,
    name = id,
    environmentId = "$id-id",
    environmentName = id,
    command = "client",
    online = true,
    updatedAt = testTime,
)
