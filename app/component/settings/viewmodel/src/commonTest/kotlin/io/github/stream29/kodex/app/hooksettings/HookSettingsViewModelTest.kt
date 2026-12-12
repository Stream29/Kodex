@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.hooksettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

val hookSettingsViewModelTest by testSuite {
    test("draft updates use current fields once and a failing update leaves validation intact") {
        runTest {
            val vm = createHookSettingsViewModel(HookPorts(), backgroundScope)
            try {
                vm.add()
                val token = vm.editor().token
                vm.save(token)
                val invalid = vm.state.value
                val failure = IllegalArgumentException("injected draft update failure")
                assertSame(failure, assertFailsWith<IllegalArgumentException> {
                    vm.updateDraft(token) { throw failure }
                })
                assertSame(invalid, vm.state.value)
                var updates = 0
                vm.updateDraft(token) { updates++; it.copy(name = "latest") }
                vm.updateDraft(token) { updates++; it.copy(command = "echo latest") }
                assertEquals(2, updates)
                assertEquals("latest", vm.editor().draft.name)
                assertEquals("echo latest", vm.editor().draft.command)
                assertNull(vm.editor().error)
                vm.close()
                vm.updateDraft(token) { error("Closed owner must not invoke update") }
            } finally { vm.close() }
        }
    }
    test("initial ordered list and empty list require no capture or write") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            assertEquals(deps.hooks.value, vm.state.value.hooks)
            assertEquals(HookSettingsDialog.Hidden, vm.state.value.dialog)
            runCurrent()
            deps.hooks.value = emptyList()
            runCurrent()
            assertTrue(vm.state.value.hooks.isEmpty())
            assertEquals(0, deps.handles.size)
            assertTrue(deps.accepted.isEmpty())
            vm.close()
        }
    }
    test("name trim command preservation and exactly once queue admission") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            vm.add()
            val editor = vm.editor()
            assertEquals(NotificationHookType.entries.toSet(), editor.draft.types)
            vm.updateDraft(editor.token) { it.copy(name = "  added  ", command = "  echo notify  ") }
            vm.save(editor.token)
            vm.save(editor.token)
            assertEquals("added", deps.accepted.single().second.name)
            assertEquals("  echo notify  ", deps.accepted.single().second.command)
            assertNull(deps.accepted.single().first)
            assertEquals(1, deps.handles.single().releases)
            assertEquals(HookSettingsDialog.Hidden, vm.state.value.dialog)
            // A successful admission is not a synthetic persisted list update.
            assertFalse(vm.state.value.hooks.any { it.name == "added" })
            vm.close()
            assertEquals(1, deps.accepted.size)
        }
    }
    test("blank name command and empty types retain business draft and display validation") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.save(token)
            assertEquals("Hook name is required.", vm.editor().error)
            vm.updateDraft(token) { HookEditorDraft(name = "name") }
            assertNull(vm.editor().error)
            vm.save(token)
            assertEquals("Target environment is required.", vm.editor().error)
            vm.updateDraft(token) { HookEditorDraft(name = "name", environmentId = "env-1") }
            vm.save(token)
            assertEquals("Command is required.", vm.editor().error)
            vm.updateDraft(token) { HookEditorDraft("name", "echo", emptySet(), "env-1") }
            vm.save(token)
            assertNotNull(vm.editor().error)
            assertTrue(vm.editor().draft.types.isEmpty())
            assertTrue(deps.accepted.isEmpty())
            vm.close()
        }
    }
    test("editing keeps opening baseline while details follows latest named value") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            runCurrent()
            vm.details("existing")
            val original = deps.hooks.value.single()
            deps.hooks.value = listOf(original.copy(command = "new command"))
            runCurrent()
            val details = vm.state.value.dialog as HookSettingsDialog.Details
            assertEquals("new command", details.hook.command)
            vm.edit(details.token)
            val editor = vm.editor()
            val captured = deps.handles.single().original
            deps.hooks.value = listOf(original.copy(command = "third command"))
            runCurrent()
            vm.updateDraft(editor.token) { it.copy(name = "renamed") }
            vm.save(editor.token)
            assertSame(captured, deps.accepted.single().first)
            assertEquals("new command", deps.accepted.single().second.command)
            assertEquals("renamed", deps.accepted.single().second.name)
            vm.close()
        }
    }
    test("known duplicate name or stale baseline rejection keeps exact editor for retry") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            vm.add()
            val editor = vm.editor()
            vm.updateDraft(editor.token) { HookEditorDraft("existing", "echo", environmentId = "env-1") }
            vm.save(editor.token)
            assertSame(editor.token, vm.editor().token)
            assertEquals("A Hook named 'existing' already exists.", vm.editor().error)
            assertTrue(deps.accepted.isEmpty())
            assertEquals("echo", vm.editor().draft.command)
            deps.hooks.value += deps.hooks.value.single().copy(name = "reserved")
            vm.details("existing")
            vm.edit(assertIs<HookSettingsDialog.Details>(vm.state.value.dialog).token)
            val edit = vm.editor()
            vm.updateDraft(edit.token) { it.copy(name = "reserved") }
            vm.save(edit.token)
            assertEquals("A Hook named 'reserved' already exists.", vm.editor().error)
            assertEquals(0, deps.handles.last().releases)
            assertTrue(deps.failures.isEmpty())
            vm.close()
        }
    }
    test("deletion uses confirmation captured original and ignores repeat confirmation") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            runCurrent()
            vm.details("existing")
            vm.requestDelete((vm.state.value.dialog as HookSettingsDialog.Details).token)
            val deletion = vm.state.value.dialog as HookSettingsDialog.Deleting
            deps.hooks.value = listOf(deletion.original.copy(command = "replacement"))
            runCurrent()
            vm.confirmDelete(deletion.token)
            vm.confirmDelete(deletion.token)
            assertSame(deletion.original, deps.deleted.single())
            assertEquals(HookSettingsDialog.Hidden, vm.state.value.dialog)
            vm.close()
        }
    }
    test("cancel replacement hide and late callback never affect newer editor") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            vm.add()
            val old = vm.editor()
            vm.add()
            val next = vm.editor()
            vm.updateDraft(old.token) { error("A stale callback must not execute its update") }
            vm.save(old.token)
            vm.dismiss(old.token)
            assertSame(next.token, vm.editor().token)
            assertEquals("", vm.editor().draft.name)
            assertEquals(1, deps.handles.first().releases)
            vm.hidePage()
            vm.save(next.token)
            assertEquals(1, deps.handles.last().releases)
            assertTrue(deps.accepted.isEmpty())
            vm.close()
        }
    }
    test("missing details target disappears without operating on stale data") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            runCurrent()
            vm.details("missing")
            assertEquals(HookSettingsDialog.Hidden, vm.state.value.dialog)
            vm.details("existing")
            val token = (vm.state.value.dialog as HookSettingsDialog.Details).token
            deps.hooks.value = emptyList()
            runCurrent()
            vm.edit(token)
            vm.requestDelete(token)
            assertEquals(HookSettingsDialog.Hidden, vm.state.value.dialog)
            assertTrue(deps.handles.isEmpty())
            vm.close()
        }
    }
    test("a pending save cannot be repeated and failure stays local with the exact draft") {
        runTest {
            val deps = HookPorts()
            val reply = CompletableDeferred<Unit>()
            deps.onWrite = { reply.await() }
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.updateDraft(token) { HookEditorDraft("name", "echo", environmentId = "env-1") }
            vm.save(token)
            assertTrue(vm.editor().saving)
            vm.save(token)
            reply.completeExceptionally(IllegalStateException("private path and remote details"))
            runCurrent()
            assertTrue(deps.failures.isEmpty())
            assertTrue(vm.editor().error.orEmpty().startsWith("Save Hook: private path and remote details"))
            assertEquals("name", vm.editor().draft.name)
            assertFalse(vm.editor().saving)
            vm.close()
        }
    }
    test("cancellation propagates unchanged without application failure") {
        runTest {
            val deps = HookPorts()
            val cancelled = CancellationException("cancel")
            deps.failure = cancelled
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.updateDraft(token) { HookEditorDraft("name", "echo", environmentId = "env-1") }
            vm.save(token)
            assertTrue(deps.failures.isEmpty())
            assertFalse(vm.editor().saving)
            assertNull(vm.editor().error)
            vm.close()
        }
    }
    test("owner cancellation and close release only local handles and reject new commands") {
        runTest {
            val deps = HookPorts()
            val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val vm = createHookSettingsViewModel(deps, owner)
            vm.add()
            val token = vm.editor().token
            runCurrent()
            owner.cancel()
            runCurrent()
            vm.close()
            vm.save(token)
            vm.add()
            vm.details("existing")
            assertTrue(vm.state.value.closed)
            assertEquals(HookSettingsDialog.Hidden, vm.state.value.dialog)
            assertEquals(1, deps.handles.single().releases)
            assertTrue(deps.accepted.isEmpty())
        }
    }
    test("dependency closing during admission cannot reopen the editor on rejection") {
        runTest {
            val deps = HookPorts()
            val vm = createHookSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.updateDraft(token) { HookEditorDraft("name", "command", environmentId = "env-1") }
            deps.onWrite = { vm.close() }
            deps.failure = IllegalStateException("No longer accepting.")
            vm.save(token)
            assertTrue(vm.state.value.closed)
            assertEquals(HookSettingsDialog.Hidden, vm.state.value.dialog)
            assertEquals(1, deps.handles.single().releases)
        }
    }
}

private fun HookSettingsViewModel.editor(): HookSettingsDialog.Editing =
    state.value.dialog as HookSettingsDialog.Editing

private class HookPorts : HookSettingsDependencies {
    override val hooks = MutableStateFlow(listOf(NotificationHook(
        "existing", setOf(NotificationHookType.StopAssistantMessage), "old command", "env-1",
    )))
    override val environments = MutableStateFlow(listOf(
        EnvironmentDescriptor(
            environmentId = EnvironmentId("env-1"),
            displayName = "Workstation",
            osPlatform = OsPlatform.Linux,
            hostname = "workstation.local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        ),
    ))
    val handles = mutableListOf<Editor>()
    val accepted = mutableListOf<Pair<NotificationHook?, NotificationHook>>()
    val deleted = mutableListOf<NotificationHook>()
    val failures = mutableListOf<Throwable>()
    var failure: Throwable? = null
    var onWrite: (suspend () -> Unit)? = null
    override fun captureEditor(name: String?): HookEditHandle? {
        val original = name?.let { target -> hooks.value.find { it.name == target } ?: return null }
        return Editor(original).also(handles::add)
    }
    inner class Editor(override val original: NotificationHook?) : HookEditHandle {
        var releases = 0
        override suspend fun save(updated: NotificationHook) {
            onWrite?.invoke()
            failure?.let { throw it }
            accepted += original to updated
        }
        override fun release() { releases++ }
    }
    override suspend fun delete(original: NotificationHook) {
        failure?.let { throw it }
        deleted += original
    }
    override fun reportFailure(failure: Throwable) { failures += failure }
}
