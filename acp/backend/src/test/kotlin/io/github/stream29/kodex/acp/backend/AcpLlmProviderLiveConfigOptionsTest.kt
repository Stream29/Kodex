package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLlmProviderLiveConfigOptionsTest {
    @Test
    fun safePointReconcilesOnlyAnAttachedMatchingSessionWithoutWritingHistory() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(openConfigValue = "old", onPrompt = { answer(it, "Ready") })
        withProvider(host, { wire }) { provider ->
            val key = host.bridgeKey()
            val overrides = mapOf("model" to "confirmed")
            assertNull(reconcileLiveConfigOptions(key, "ext-live", overrides))
            assertTrue(wire.methods.isEmpty())
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Prepare"))))
            val before = host.currentFrontier()

            assertNull(reconcileLiveConfigOptions(key, "different-session", overrides))
            assertEquals(0, wire.methods.count { it == "session/set_config_option" })
            val options = reconcileLiveConfigOptions(key, "ext-live", overrides).orEmpty()
            assertEquals("confirmed", options.single().currentValue)
            assertEquals(options, reconcileLiveConfigOptions(key, "ext-live", overrides))
            assertEquals(1, wire.methods.count { it == "session/set_config_option" })
            assertEquals(1, wire.methods.count { it == "session/resume" })
            assertEquals(before, host.currentFrontier())
        }
    }

    @Test
    fun inFlightPromptAcceptsConfigWriteWithAnInterleavedMessageCommit() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            val before = host.currentFrontier()
            val note = host.storage.appendMessageCommit("Check the current model")
            assertEquals(before, host.currentFrontier())
            setConfigOption(host.bridgeKey(), "model", "requested")
            assertTrue(host.currentFrontier().mainTrackIndex > note.index)

            wire.answer(prompt, "Done")
            assertEquals(RequestFinish.Finish, running.await())
            assertTrue(note.commit in host.history())
            val runner = assertIs<AgentRunnerSettings.Acp>(host.settings().runner)
            assertEquals(mapOf("model" to "confirmed"), runner.providerConfig.configOverrides)
        }
    }

    @Test
    fun inFlightToolSettlementIgnoresAnInterleavedMessageCommit() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        val settling = CompletableDeferred<Unit>()
        val allowSettlement = CompletableDeferred<Unit>()
        host.beforeSettlePending = {
            settling.complete(Unit)
            allowSettlement.await()
        }
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            wire.update(prompt.sid, """
                {"sessionUpdate":"tool_call","toolCallId":"shell","title":"Check files","kind":"execute",
                 "status":"in_progress","rawInput":{"command":"ls"}}
            """.trimIndent())
            wire.update(prompt.sid, """
                {"sessionUpdate":"tool_call_update","toolCallId":"shell","status":"completed","rawOutput":{"exitCode":0}}
            """.trimIndent())
            settling.await()
            host.storage.appendMessageCommit("Review the shell result")
            allowSettlement.complete(Unit)
            wire.answer(prompt, "Done")

            assertEquals(RequestFinish.Finish, running.await())
            assertEquals("shell", host.history().filterIsInstance<StableCommandExecution>().single().callId)
            assertEquals(listOf(StableMessageCommit("Review the shell result")), host.history().filterIsInstance<StableMessageCommit>())
            assertTrue(host.storage.getUnstableAtOrNull(host.storage.latestIndex()).orEmpty().isEmpty())
        }
    }

    @Test
    fun configOptionPersistsTheConfirmedValueAndUpdatesObservation() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { _ ->
            val key = host.bridgeKey()
            val options = setConfigOption(key, "model", "requested")
            assertEquals("confirmed", options.single().currentValue)
            val current = assertIs<AgentRunnerSettings.Acp>(host.settings().runner)
            assertEquals(mapOf("model" to "confirmed"), current.providerConfig.configOverrides)
            assertEquals("ext-live", host.externalId())
            assertEquals(options, current.lastKnownConfigOptions)
            assertEquals(options, observeConfigOptions(key).first())
            val index = host.storage.latestIndex()
            setConfigOption(key, "model", "requested")
            assertEquals(index, host.storage.latestIndex())
        }
    }

    @Test
    fun attachAndConfigNotificationPersistSessionObservationWithoutInventingOverrides() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(openConfigValue = "default-model")
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            assertEquals("default-model", assertIs<AgentRunnerSettings.Acp>(host.settings().runner).lastKnownConfigOptions.single().currentValue)
            wire.update(prompt.sid, """{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","currentValue":"remote-model","options":[]}]}""")
            runCurrent()
            val settings = assertIs<AgentRunnerSettings.Acp>(host.settings().runner)
            assertEquals("remote-model", settings.lastKnownConfigOptions.single().currentValue)
            assertTrue(settings.providerConfig.configOverrides.isEmpty())
            val key = host.bridgeKey()
            assertEquals("remote-model", observeConfigOptions(key).first().single().currentValue)
            assertFailsWith<IllegalStateException> {
                setConfigOption(key.copy(cwd = key.cwd.copy(path = "/wrong-binding")), "model", "requested")
            }
            val observed = setConfigOption(key, "model", "requested")
            assertEquals("confirmed", observed.single().currentValue)
            assertEquals(observed, observeConfigOptions(key).first())
            assertFalse(running.isCompleted)
            wire.answer(prompt, "Done")
            running.await()
            assertEquals(observed, assertIs<AgentRunnerSettings.Acp>(host.settings().runner).lastKnownConfigOptions)
        }
    }

    @Test
    fun offlineRegistryShowsSavedOptionsButNeverPersistsAnUnconfirmedChange() = runTest {
        val host = seededHost("ext-live")
        val saved = AcpConfigOption(id = "model", name = "Model", currentValue = "saved")
        val settings = host.settings()
        host.storage.commit(listOf(settings.copy(
            runner = (settings.runner as AgentRunnerSettings.Acp).copy(lastKnownConfigOptions = listOf(saved)),
        )))
        withProvider(host, { error("Offline config must not attach") }, online = { false }) { _ ->
            val key = host.bridgeKey()
            val before = host.currentFrontier()
            assertEquals(listOf(saved), observeConfigOptions(key).first())
            assertFailsWith<AcpEnvironmentOfflineException> { setConfigOption(key, "model", "new") }
            assertEquals(before, host.currentFrontier())
            assertEquals(listOf(saved), observeConfigOptions(key).first())
        }
    }
}
