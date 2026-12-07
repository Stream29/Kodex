package io.github.stream29.kodex.cli.settings

import com.charleskorn.kaml.Yaml
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ToolWindowIdYamlTest {
    @Test
    fun legacySidebarPreferenceReadsAsSessionsAndDoesNotWriteLegacyName() {
        val serializer = ToolWindowId.serializer()
        val id = Yaml.default.decodeFromString(serializer, "acp_sessions")
        assertEquals(ToolWindowId.Sessions, id)
        val saved = Yaml.default.encodeToString(serializer, id)
        assertFalse("acp_sessions" in saved)
        assertEquals(ToolWindowId.Sessions, Yaml.default.decodeFromString(serializer, saved))
    }
}
