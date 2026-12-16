package io.github.stream29.kodex.rpc.server


import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val mcpConfigurationAdmissionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("complete RPC settings reject newly added reserved CLI server names while allowing a-b and a_b") {
        withServices { services, _ ->
            val initial = services.global.getSettings()
            val configuration = McpServerConfiguration.Stdio("never-run", "dev", enabled = false)
            val failure = assertFailsWith<IllegalArgumentException> {
                services.global.compareAndSetSettings(
                    initial,
                    initial.copy(mcpServers = mapOf("terminal" to configuration)),
                )
            }
            assertTrue(failure.message.orEmpty().contains("reserved"))
            assertEquals(initial, services.global.getSettings())
            assertTrue(services.global.getMcpServers().isEmpty())

            assertTrue(
                services.global.compareAndSetSettings(
                    initial,
                    initial.copy(mcpServers = mapOf("a-b" to configuration, "a_b" to configuration)),
                ),
            )
            assertEquals(setOf("a-b", "a_b"), services.global.getSettings().mcpServers.keys)
        }
    }

    test("legacy persisted reserved MCP server loads and remains editable while blank names fail startup") {
        val persistence = InMemoryUnifiedSettingsPersistence()
        val store = UnifiedSettingsStore.open(persistence, defaultBackendSettings()).backendStore
        val configuration = McpServerConfiguration.Stdio("never-run", "dev", enabled = false)
        store.update { it.copy(mcpServers = mapOf("terminal" to configuration)) }
        withServices(settingsPersistence = persistence, seedDefaultProvider = false) { services, _ ->
            val loaded = services.global.getSettings()
            assertEquals(setOf("terminal"), loaded.mcpServers.keys)
            assertTrue(services.global.compareAndSetSettings(loaded, loaded.copy(mcpServers = emptyMap())))
            assertTrue(services.global.getSettings().mcpServers.isEmpty())
        }

        val current = assertNotNull(persistence.current)
        val malformed = current.copy(backend = current.backend.copy(mcpServers = mapOf(" " to configuration)))
        assertNotNull(persistence.save(malformed))
        val before = persistence.current
        val failure = assertFailsWith<IllegalArgumentException> {
            withServices(settingsPersistence = persistence, seedDefaultProvider = false) { _, _ ->
                error("blank MCP server name must not admit a backend")
            }
        }
        assertEquals("An MCP server name must not be blank.", failure.message)
        assertEquals(before, persistence.current)
    }
}
