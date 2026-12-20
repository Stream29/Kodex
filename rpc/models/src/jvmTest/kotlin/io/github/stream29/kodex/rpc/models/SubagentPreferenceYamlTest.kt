package io.github.stream29.kodex.rpc.models

import com.charleskorn.kaml.Yaml
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowPreferenceSerializer
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Serializable
private data class SidebarPreferenceYamlFixture(
    val newLineKey: NewLineKey = NewLineKey.ShiftEnter,
    @Serializable(with = ToolWindowPreferenceSerializer::class)
    val activeLeft: ToolWindowId? = null,
    @Serializable(with = ToolWindowPreferenceSerializer::class)
    val activeRight: ToolWindowId? = null,
)

class SubagentPreferenceYamlTest {
    @Test
    fun newAndUnknownPreferencesInToolWindowSerializer() {
        val serializer = SidebarPreferenceYamlFixture.serializer()
        val yaml = Yaml.default
        val selected = SidebarPreferenceYamlFixture(
            newLineKey = NewLineKey.Enter,
            activeLeft = ToolWindowId.Sessions,
            activeRight = ToolWindowId.Subagents,
        )
        val encoded = yaml.encodeToString(serializer, selected)
        assertEquals(selected, yaml.decodeFromString(serializer, encoded))
        val unknown = yaml.decodeFromString(serializer, encoded.replace("subagents", "future_window"))
        assertNull(unknown.activeRight)
        assertEquals(selected.copy(activeRight = null), unknown)
    }
}
