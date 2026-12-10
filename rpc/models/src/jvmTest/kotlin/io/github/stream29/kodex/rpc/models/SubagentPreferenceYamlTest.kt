package io.github.stream29.kodex.rpc.models

import com.charleskorn.kaml.Yaml
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.ToolWindowId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubagentPreferenceYamlTest {
    @Test
    fun newAndUnknownPreferencesInFrontendSettings() {
        val serializer = CliFrontendSettings.serializer()
        val yaml = Yaml.default
        val selected = CliFrontendSettings(
            newLineKey = NewLineKey.Enter,
            sidebars = CliSidebarSettings(ToolWindowId.Sessions, ToolWindowId.Subagents),
        )
        val encoded = yaml.encodeToString(serializer, selected)
        assertEquals(selected, yaml.decodeFromString(serializer, encoded))
        val unknown = yaml.decodeFromString(serializer, encoded.replace("subagents", "future_window"))
        assertNull(unknown.sidebars.activeRight)
        assertEquals(selected.copy(sidebars = selected.sidebars.copy(activeRight = null)), unknown)
    }
}
