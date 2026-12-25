package io.github.stream29.kodex.cli.settings

import com.charleskorn.kaml.Yaml
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ToolWindowIdYamlTest {
    @Test
    fun workspaceToolPreferencesRoundTripInYaml() {
        val serializer = ToolWindowPreferenceSerializer
        for ((id, name) in listOf(ToolWindowId.Files to "files", ToolWindowId.Preview to "preview")) {
            val encoded = Yaml.default.encodeToString(serializer, id)
            assertEquals(name, Yaml.default.decodeFromString(String.serializer(), encoded))
            assertEquals(id, Yaml.default.decodeFromString(serializer, encoded))
        }
    }

    @Test
    fun subagentsAndUnknownPreferencesDecodeInYaml() {
        val serializer = ToolWindowPreferenceSerializer
        val encoded = Yaml.default.encodeToString(serializer, ToolWindowId.Subagents)
        assertEquals("subagents", Yaml.default.decodeFromString(String.serializer(), encoded))
        assertEquals(ToolWindowId.Subagents, Yaml.default.decodeFromString(serializer, encoded))
        assertNull(Yaml.default.decodeFromString(serializer, "future_window"))
    }

    @Test
    fun legacySidebarPreferenceReadsAsSessionsAndDoesNotWriteLegacyName() {
        val serializer = ToolWindowId.serializer()
        val id = Yaml.default.decodeFromString(serializer, "acp_sessions")
        assertEquals(ToolWindowId.Sessions, id)
        val saved = Yaml.default.encodeToString(serializer, id)
        assertFalse("acp_sessions" in saved)
        assertEquals(ToolWindowId.Sessions, Yaml.default.decodeFromString(serializer, saved))
    }

    @Test
    fun sessionConfigPreferenceRoundTripsInYaml() {
        val serializer = ToolWindowId.serializer()
        val encoded = Yaml.default.encodeToString(serializer, ToolWindowId.SessionConfig)
        assertEquals("session_config", Yaml.default.decodeFromString(String.serializer(), encoded))
        assertEquals(ToolWindowId.SessionConfig, Yaml.default.decodeFromString(serializer, encoded))
        assertEquals(ToolWindowId.SessionConfig, Yaml.default.decodeFromString(serializer, "session_config"))
    }
}
