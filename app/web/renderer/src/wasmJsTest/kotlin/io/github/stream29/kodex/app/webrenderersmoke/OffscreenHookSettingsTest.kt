package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.hooksettings.*
import io.github.stream29.kodex.app.ui.compose.rememberComposeHookDialogRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRenderer
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenHookSettingsTest by testSuite {
    test("hook delete initially focuses Cancel and Escape only dismisses confirmation") { hookScene { ports, _ ->
        var dismissals = 0
        var deletes = 0
        val visible = mutableStateOf(true)
        val scene = OffscreenScene.create {
            if (visible.value) rememberComposeHookDialogRenderer().Deleting(ports.hooks.value.single(), null, false,
                { dismissals++; visible.value = false }, { deletes++ })
        }
        try {
            scene.settle { scene.overlayTextFocused("Cancel") }
            scene.key(Key.Tab)
            scene.settle { scene.overlayTextFocused("Delete") }
            scene.key(Key.Tab, shift = true)
            scene.settle { scene.overlayTextFocused("Cancel") }
            scene.escape()
            scene.settle { dismissals == 1 && !scene.hasText("Cancel") }
            assertEquals(0, deletes)
        } finally { scene.close() }
    } }

    test("Hook form keeps exact rejected draft and scrollable actions at tight viewport and enlarged font") { hookScene { ports, child ->
        child.add()
        val token = assertIs<HookSettingsDialog.Editing>(child.state.value.dialog).token
        val rejection = "Synthetic Hook queue rejection with a complete explanation. ".repeat(12)
        ports.failure = IllegalStateException(rejection)
        val scene = OffscreenScene.create(width = 320, height = 240) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                HookSettingsDialogHost(child, rememberComposeHookDialogRenderer())
            }
        }
        try {
            scene.settle { scene.hasText("Add Hook") && scene.hasText("Name") }
            assertTrue(scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Name") == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            }, "The original editor focus remains on Name.")
            scene.editHookField(0, "synthetic-hook")
            scene.editHookField(1, "echo fixture-only")
            scene.scrollToVisibleText("Save")
            scene.click("Save")
            scene.settle { scene.hasText("Save Hook: $rejection") }
            val rejected = assertIs<HookSettingsDialog.Editing>(child.state.value.dialog)
            assertSame(token, rejected.token)
            assertEquals("synthetic-hook", rejected.draft.name)
            assertEquals("echo fixture-only", rejected.draft.command)
            assertTrue(ports.saved.isEmpty())
            scene.scrollToVisibleText("Cancel")
            assertTrue(scene.text("Cancel").boundsInWindow.bottom <= 240)
            scene.click("Cancel")
            scene.settle { child.state.value.dialog == HookSettingsDialog.Hidden }
            assertEquals(1, ports.releases)
            val longName = "完整 Hook target ".repeat(25)
            ports.hooks.value = listOf(NotificationHook(longName, NotificationHookType.entries.toSet(), "private-command", "env-local"))
            scene.settle { child.state.value.hooks.single().name == longName }
            child.details(longName)
            scene.settle { scene.hasText(longName) }
            assertTrue(scene.paneHeight(longName) <= 240)
            assertTrue(scene.hasText("Command: private-command"))
            scene.scrollToVisibleText("Close")
            assertTrue(scene.text("Close").boundsInWindow.bottom <= 240)
            scene.click("Close")
            scene.settle { child.state.value.dialog == HookSettingsDialog.Hidden }
            scene.frame()
        } finally { scene.close() }
    } }

    test("shared Hook details show commands and same-frame edits preserve latest draft fields") { hookScene { ports, child ->
        val scene = OffscreenScene.create {
            HookSettingsPage(child, rememberComposeSettingsRenderer())
            HookSettingsDialogHost(child, rememberComposeHookDialogRenderer())
        }
        try {
            scene.settle { scene.hasText("notify Assistant message") }
            assertFalse(scene.hasText("notify-command"))
            scene.click("notify Assistant message")
            scene.settle { scene.hasText("Edit") }
            assertTrue(scene.hasText("Command: notify-command"))
            scene.click("Edit")
            scene.settle { scene.hasText("Edit Hook") }
            scene.editHookField(0, " New name ")
            scene.editHookField(1, "echo value")
            scene.click("Ask user created")
            scene.click("Assistant message")
            scene.click("Save")
            scene.settle { child.state.value.dialog == HookSettingsDialog.Hidden }
            assertEquals(listOf(NotificationHook(
                "New name", setOf(NotificationHookType.AskUserCreated), "echo value", "env-local",
            )), ports.saved)
            assertEquals("notify", ports.hooks.value.single().name)
            assertEquals(1, ports.releases)
            scene.frame()
        } finally { scene.close() }
        assertFalse(child.state.value.closed)
    } }

    test("Hook confirmation submits the frozen original once and close removes page controls") { hookScene { ports, child ->
        val original = ports.hooks.value.single()
        child.details(original.name)
        child.requestDelete((child.state.value.dialog as HookSettingsDialog.Details).token)
        val scene = OffscreenScene.create {
            HookSettingsPage(child, rememberComposeSettingsRenderer())
            HookSettingsDialogHost(child, rememberComposeHookDialogRenderer())
        }
        try {
            scene.settle { scene.hasText("Delete 'notify'?") }
            ports.hooks.value = listOf(original.copy(command = "changed-command"))
            scene.settle { child.state.value.hooks.single().command == "changed-command" }
            assertEquals(original, (child.state.value.dialog as HookSettingsDialog.Deleting).original)
            scene.click("Delete")
            scene.settle { ports.deleted.size == 1 && child.state.value.dialog == HookSettingsDialog.Hidden }
            assertEquals(listOf(original), ports.deleted)
            assertEquals("changed-command", ports.hooks.value.single().command)
            child.close()
            scene.settle { !scene.hasText("Add") }
            assertFalse(scene.hasText("Add"))
            assertTrue(ports.saved.isEmpty())
        } finally { scene.close() }
    } }
}

private fun OffscreenScene.editHookField(index: Int, text: String) {
    val edits = nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
    assertEquals(2, edits.size)
    assertTrue(edits[index](AnnotatedString(text)))
}

private suspend fun hookScene(
    supportedTypes: Set<NotificationHookType> = NotificationHookType.entries.toSet(),
    block: suspend (HookPorts, HookSettingsViewModel) -> Unit,
) = offscreenTest {
    val ports = HookPorts(supportedTypes)
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val child = createHookSettingsViewModel(ports, owner)
    try { block(ports, child) } finally { child.close(); owner.coroutineContext.job.cancelAndJoin() }
}

internal class HookPorts(override val supportedTypes: Set<NotificationHookType>) : HookSettingsDependencies {
    override val hooks = MutableStateFlow(listOf(NotificationHook(
        "notify", setOf(NotificationHookType.StopAssistantMessage), "notify-command", "env-local",
    )))
    override val environments = MutableStateFlow(listOf(
        io.github.stream29.kodex.env.protocol.EnvironmentDescriptor(
            environmentId = io.github.stream29.kodex.env.protocol.EnvironmentId("env-local"),
            displayName = "Workshop",
            osPlatform = io.github.stream29.kodex.env.protocol.OsPlatform.Linux,
            hostname = "workshop.local",
            capabilities = io.github.stream29.kodex.env.protocol.EnvironmentCapabilities(),
            status = io.github.stream29.kodex.env.protocol.EnvironmentStatus.Online,
        ),
    ))
    var failure: Exception? = null
    val saved = mutableListOf<NotificationHook>()
    val deleted = mutableListOf<NotificationHook>()
    var releases = 0
    override fun captureEditor(name: String?): HookEditHandle = object : HookEditHandle {
        override val original = hooks.value.firstOrNull { it.name == name }
        private var released = false
        override suspend fun save(updated: NotificationHook) {
            failure?.let { throw it }
            saved += updated
        }
        override fun release() { if (!released) { released = true; releases++ } }
    }
    override suspend fun delete(original: NotificationHook) {
        failure?.let { throw it }
        deleted += original
    }
    override fun reportFailure(failure: Throwable) { throw AssertionError("Unexpected global Hook failure", failure) }
}
