@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.contextsourcesettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.app.settings.contract.BuiltInContextSource
import io.github.stream29.kodex.app.settings.contract.SettingsWriteAdmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

val contextSourceSettingsViewModelTest by testSuite {
    test("invalid drafts and literal built-ins do not reach the settings queue") {
        runTest {
            val deps = ContextPorts()
            val vm = createContextSourceSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            for (input in listOf("", " ", "relative/path", "\$HOME/x", "/a\u0000b", "C:relative")) {
                vm.updateDraft(token, input)
                vm.save(token)
                assertEquals("Enter an absolute path, ~, or ~/path.", vm.editor().error)
                assertEquals(input, vm.editor().draft)
            }
            for (input in listOf("~/.agents", "~/.kodex/", "~/.codex")) {
                vm.updateDraft(token, input)
                assertNull(vm.editor().error)
                vm.save(token)
                assertEquals("This path is already a built-in context source.", vm.editor().error)
            }
            assertTrue(deps.lists.isEmpty())
            assertTrue(deps.failures.isEmpty())
            vm.close()
        }
    }

    test("daemon paths keep their spelling across close and application-owned publication") {
        runTest {
            for (input in listOf(" ~ ", " ~/custom ", "/home/test/.agents", "C:\\tools", "\\\\host\\share")) {
                val deps = ContextPorts()
                val vm = createContextSourceSettingsViewModel(deps, backgroundScope)
                vm.add()
                val token = vm.editor().token
                vm.updateDraft(token, input)
                vm.save(token)
                vm.save(token)
                assertEquals(ContextSourceSettingsDialog.Hidden, vm.state.value.dialog)
                val write = deps.lists.single()
                assertTrue(write.first.isEmpty())
                assertEquals(input.trim(), write.second.single().path)
                assertTrue(vm.state.value.sources.customSources.isEmpty())
                vm.close()
                val reopened = createContextSourceSettingsViewModel(deps, backgroundScope)
                deps.sources.value = deps.sources.value.copy(customSources = write.second, gitRootEnabled = false)
                runCurrent()
                assertEquals(deps.sources.value, reopened.state.value.sources)
                assertTrue(vm.state.value.sources.customSources.isEmpty())
                reopened.close()
            }
        }
    }

    test("only the first matching spelling is enabled without expanding the daemon home") {
        runTest {
            val deps = ContextPorts()
            val original = listOf(
                AgentContextCustomSource("~/same", false),
                AgentContextCustomSource("/home/test/same", false),
                AgentContextCustomSource("/home/test/same", false),
            )
            deps.sources.value = AgentContextSourceSettings(customSources = original)
            val vm = createContextSourceSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.updateDraft(token, " /home/test/same ")
            vm.save(token)
            val (expected, updated) = deps.lists.single()
            assertEquals(original, expected)
            assertEquals(listOf(original[0], original[1].copy(enabled = true), original[2]), updated)
            vm.close()
        }
    }

    test("a delayed write cannot consume a replacement dialog or be admitted twice") {
        runTest {
            val deps = ContextPorts()
            val vm = createContextSourceSettingsViewModel(deps, backgroundScope)
            val gate = CompletableDeferred<Unit>()
            vm.add()
            val token = vm.editor().token
            vm.updateDraft(token, "/old")
            deps.onWrite = { vm.save(token); gate.await() }
            vm.save(token)
            assertTrue(vm.editor().submitting)
            vm.updateDraft(token, "/late")
            assertEquals("/old", vm.editor().draft)
            vm.hidePage()
            vm.add()
            val replacement = vm.editor().token
            vm.updateDraft(replacement, "/new")
            vm.dismiss(token)
            gate.complete(Unit)
            runCurrent()
            assertEquals("/old", deps.lists.single().second.single().path)
            assertSame(replacement, vm.editor().token)
            assertEquals("/new", vm.editor().draft)
            vm.dismiss(replacement)
            assertEquals(ContextSourceSettingsDialog.Hidden, vm.state.value.dialog)
            vm.close()
        }
    }

    test("rejection and cancellation retain the draft for explicit retry with a fresh baseline") {
        runTest {
            val deps = ContextPorts()
            val vm = createContextSourceSettingsViewModel(deps, backgroundScope)
            vm.add()
            val token = vm.editor().token
            vm.updateDraft(token, " ~/draft ")
            deps.onWrite = { throw CancellationException("cancelled") }
            vm.save(token)
            assertNull(vm.editor().error)
            assertFalse(vm.editor().submitting)
            deps.onWrite = { error("Settings changed") }
            vm.save(token)
            assertContains(assertNotNull(vm.editor().error), "Settings changed")
            assertEquals(" ~/draft ", vm.editor().draft)
            assertTrue(deps.lists.isEmpty())
            val newer = listOf(AgentContextCustomSource("/existing"))
            deps.sources.value = AgentContextSourceSettings(customSources = newer)
            deps.onWrite = { vm.close() }
            vm.save(token)
            assertTrue(vm.state.value.closed)
            assertEquals(newer to (newer + AgentContextCustomSource("~/draft")), deps.lists.single())
        }
    }

    test("list actions use the current source baseline and report rejected edits once") {
        runTest {
            val deps = ContextPorts()
            val vm = createContextSourceSettingsViewModel(deps, backgroundScope)
            val source = AgentContextCustomSource("~/custom", false)
            deps.sources.value = AgentContextSourceSettings(customSources = listOf(source))
            vm.setCustomEnabled(source.path, true)
            vm.removeCustom("/home/test/custom")
            assertTrue(deps.removed.isEmpty())
            vm.removeCustom(source.path)
            assertEquals(source to true, deps.custom.single())
            assertEquals(source, deps.removed.single())
            vm.setBuiltInEnabled(BuiltInContextSource.GitRoot, false)
            assertEquals(1, deps.failures.size)
            vm.dismissFailure()
            assertTrue(deps.failures.isEmpty())
            vm.close()
            vm.removeCustom(source.path)
            assertEquals(1, deps.removed.size)
        }
    }
}

private fun ContextSourceSettingsViewModel.editor(): ContextSourceSettingsDialog.Adding =
    state.value.dialog as ContextSourceSettingsDialog.Adding

private class ContextPorts : ContextSourceSettingsDependencies {
    override val sources = MutableStateFlow(AgentContextSourceSettings())
    var onWrite: suspend () -> Unit = {}
    val lists = mutableListOf<Pair<List<AgentContextCustomSource>, List<AgentContextCustomSource>>>()
    val custom = mutableListOf<Pair<AgentContextCustomSource, Boolean>>()
    val removed = mutableListOf<AgentContextCustomSource>()
    val failures = mutableListOf<Throwable>()

    override fun setBuiltInEnabled(source: BuiltInContextSource, expected: Boolean, enabled: Boolean) =
        SettingsWriteAdmission.Rejected("No edits accepted.")

    override suspend fun replaceCustomSources(expected: List<AgentContextCustomSource>, updated: List<AgentContextCustomSource>) {
        onWrite()
        lists += expected to updated
    }

    override fun setCustomEnabled(original: AgentContextCustomSource, enabled: Boolean): SettingsWriteAdmission {
        custom += original to enabled
        return SettingsWriteAdmission.Accepted
    }

    override fun removeCustom(original: AgentContextCustomSource): SettingsWriteAdmission {
        removed += original
        return SettingsWriteAdmission.Accepted
    }

    override fun reportFailure(failure: Throwable) { failures += failure }
    override fun dismissFailure() { failures.clear() }
}
