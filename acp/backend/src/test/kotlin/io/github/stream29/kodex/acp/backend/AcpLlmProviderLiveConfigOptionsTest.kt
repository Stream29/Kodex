package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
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
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLlmProviderLiveConfigOptionsTest {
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
