package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentturn.contract.TurnState

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.hooksettings.HookEditorDraft
import io.github.stream29.kodex.app.hooksettings.HookSettingsDialog
import io.github.stream29.kodex.app.test.testAnswer
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.io.files.Path
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

val unhandledErrorReportingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("frontend errors and warnings use the same Error Hook consumer without inventing an Agent Stop") {
        val captured = MutableStateFlow<List<String>>(emptyList())
        applicationFixture(
            response = {
                emit(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
                    id = ResponseItemId("answer"), role = MessageRole.Assistant,
                    content = listOf(ContentItem.OutputText("test answer")),
                )))
                emit(ResponsesStreamEvent.Completed(Response(
                    id = "response", endTurn = true, serviceTier = "default", usage = TokenUsage(20, 3, 23),
                )))
            },
            onNotificationHook = { hook, payloadJson ->
                if (hook.name == "failed-local-hook") error("simulated hook exit 17")
                captured.update { it + payloadJson }
            },
        ) { app, home ->
            // Configure global Hooks before the first backend turn, rather than
            // letting a fixture bootstrap run race Hook dispatch during setup.
            val popup = app.viewModel.openSettingsPopup(null, SettingsPage.Hooks)
            val envId = popup.viewModel.global.hookSettings.state.first { it.environments.isNotEmpty() }
                .environments.first().environmentId.value
            val configured = listOf(
                NotificationHook("failed-local-hook", setOf(NotificationHookType.StopUnhandledError), "exit 17", envId),
                NotificationHook("capture", NotificationHookType.entries.toSet(),
                    "cat >> host-errors.jsonl; printf '\\n' >> host-errors.jsonl", envId),
            )
            for (hooks in listOf(popup.viewModel.global.hookSettings, popup.viewModel.global.frontendErrorHooks)) {
                for (configuredHook in configured) {
                    val hook = if (hooks === popup.viewModel.global.frontendErrorHooks) configuredHook.copy(
                        types = setOf(NotificationHookType.StopUnhandledError),
                    ) else configuredHook
                    hooks.add()
                    val editor = assertIs<HookSettingsDialog.Editing>(hooks.state.value.dialog)
                    hooks.updateDraft(editor.token) { HookEditorDraft(hook.name, hook.command, hook.types, hook.environmentId) }
                    hooks.save(editor.token)
                    hooks.state.first { state -> state.hooks.any { it.name == hook.name } }
                }
            }
            app.viewModel.dismissPopup(popup)
            val draft = app.viewModel.newSession
            val model = OpenAiModelId("test-model")
            draft.providerCatalog.first { entries -> entries.any { entry -> entry.baseModels.any { it.slug == model } } }
            draft.updateModel(model)
            draft.settings.first { (it.providerConfig as? AgentProviderSelection.Responses)?.model == model }
            draft.updateServiceTier(ServiceTier.Ultrafast)
            draft.settings.first {
                val selection = it.providerConfig as? AgentProviderSelection.Responses
                selection?.model == model && selection.serviceTier == ServiceTier.Ultrafast
            }
            val session = app.viewModel.submitTestSession("before local errors")
            val agent = assertNotNull(session.rootAgent.value)
            suspend fun lines(count: Int): List<String> = withTimeout(15.seconds) {
                captured.first { it.size >= count }
            }
            // A business Stop is handled by the backend; local errors use the separate frontend owner.
            assertEquals(1, lines(1).size)
            agent.turnState.first { it == TurnState.NotActive }
            app.reportUnhandledError(CancellationException("do not notify cancellation"))
            repeat(2) { app.reportUnhandledError(IOException("literal $(touch unwanted) \"failure\"")) }
            val observed = lines(3)
            assertEquals(3, observed.size)
            for (line in observed.drop(1)) {
                val payload = Json.parseToJsonElement(line).jsonObject
                assertEquals(setOf("type", "message"), payload.keys)
                assertEquals("unhandled_error", payload.getValue("type").jsonPrimitive.content)
                assertEquals("literal $(touch unwanted) \"failure\"", payload.getValue("message").jsonPrimitive.content)
            }
            assertFalse(Fs.exists(Path(home, "unwanted")))
            assertSame(session, app.viewModel.navigation.value.selectedSession)
            // Exercise the real Agent callback, not only the exposed Application reporter.
            agent.confirmHistoryRevert(Long.MAX_VALUE)
            val agentError = Json.parseToJsonElement(lines(4).last()).jsonObject
            assertEquals("unhandled_error", agentError.getValue("type").jsonPrimitive.content)
            assertEquals("No history confirmation is pending.", agentError.getValue("message").jsonPrimitive.content)
            agent.composer.submit(agent.composer.update("after local errors"))
            val resumed = lines(5)
            assertEquals(5, resumed.size, "Local errors and failed Hooks must not kill or recursively notify the host.")
            assertTrue(resumed.last().contains("stop_assistant_message"))
        }
    }

    test("one backend consumer dispatches business Stops without duplicate frontend errors") {
        var fail = false
        val captured = MutableStateFlow<List<String>>(emptyList())
        applicationFixture(
            response = { if (fail) error("test provider failure") else testAnswer() },
            onNotificationHook = { _, payloadJson -> captured.update { it + payloadJson } },
        ) { app, _ ->
            val popup = app.viewModel.openSettingsPopup(null, SettingsPage.Hooks)
            val envId = popup.viewModel.global.hookSettings.state.first { it.environments.isNotEmpty() }
                .environments.first().environmentId.value
            val hook = NotificationHook("capture", NotificationHookType.entries.toSet(),
                "cat >> notification.jsonl; printf '\\n' >> notification.jsonl", envId)
            val hooks = popup.viewModel.global.hookSettings
            hooks.add()
            val editor = hooks.state.value.dialog as HookSettingsDialog.Editing
            hooks.updateDraft(editor.token) { HookEditorDraft(hook.name, hook.command, hook.types, hook.environmentId) }
            hooks.save(editor.token)
            hooks.state.first { it.hooks == listOf(hook) }
            val local = popup.viewModel.global.frontendErrorHooks
            local.add()
            val localEditor = local.state.value.dialog as HookSettingsDialog.Editing
            local.updateDraft(localEditor.token) {
                HookEditorDraft("local-errors", hook.command, setOf(NotificationHookType.StopUnhandledError), envId)
            }
            local.save(localEditor.token)
            local.state.first { it.hooks.size == 1 }
            app.viewModel.dismissPopup(popup) // The single application consumer outlives the editor.
            val session = app.viewModel.submitTestSession("first")
            val agent = requireNotNull(session.rootAgent.value)
            suspend fun lines(count: Int): List<String> = withTimeout(15.seconds) {
                captured.first { it.size >= count }
            }
            val first = lines(1)
            assertEquals(1, first.size)
            assertTrue(first.single().contains("assistant"))
            agent.turnState.first { it == TurnState.NotActive }
            fail = true
            agent.composer.submit(agent.composer.update("second"))
            val both = lines(2)
            assertEquals(2, both.size, both.joinToString("\n"))
            assertTrue(both.last().contains("unhandled"))
            assertTrue(both.last().contains("test provider failure"))
            agent.turnState.first { it == TurnState.NotActive }
            agent.composer.submit(agent.composer.update("same failure in a different run"))
            val repeated = lines(3)
            assertTrue(repeated.last().contains("stop_unhandled_error"),
                "Separate failed runs must each notify, even when their diagnostics match.")
            agent.turnState.first { it == TurnState.NotActive }
            fail = false
            agent.composer.submit(agent.composer.update("after failed run"))
            val after = lines(4)
            assertTrue(after.last().contains("stop_assistant_message"),
                "The failed run must not also emit a local unhandled_error before the next Stop.")
            // Also catch a delayed duplicate after the success notification.
            delay(200)
            assertEquals(4, captured.value.size)
        }
    }
}
