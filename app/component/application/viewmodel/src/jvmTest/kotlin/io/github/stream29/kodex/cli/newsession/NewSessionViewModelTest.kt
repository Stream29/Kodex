package io.github.stream29.kodex.cli.newsession

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.test.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.cli.rpc.RpcNewSessionSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

val newSessionViewModelTest by testSuite {
    test("real frontend fixture closeAndJoin closes an unclosed singleton child before returning") {
        withContext(Dispatchers.Default) {
            val fixture = startRpcFrontendFixture(this)
            val model = fixture.draft()
            model.composer.update("local only")
            val closing = async { fixture.closeAndJoin() }
            try {
                withTimeout(10.seconds) { closing.await() }
                assertEquals(ComposerLifecycle.Closed, model.composer.state.value.lifecycle)
                assertTrue(model.runtimeConfiguration.state.value.closed)
                assertFailsWith<IllegalStateException> { model.composer.update("late") }
                assertFailsWith<IllegalStateException> { model.updateModel(OpenAiModelId("late")) }
            } finally {
                model.close()
                withContext(NonCancellable) { closing.await() }
            }
        }
    }
    test("factory parent cancellation closes original children without closing borrowed global or registry") {
        withRpcFrontend {
            val parent = Job(coroutineContext[Job])
            val factory = DefaultNewSessionViewModelFactory(views, sessions, global,
                CoroutineScope(coroutineContext + parent))
            val model = factory.create(NewSessionViewModelArguments(root.toString()))
            model.composer.update("retained")
            parent.cancelAndJoin()
            assertEquals(ComposerLifecycle.Closed, model.composer.state.value.lifecycle)
            assertTrue(model.runtimeConfiguration.state.value.closed)
            assertTrue(parent.children.none())
            assertFailsWith<IllegalStateException> { model.composer.update("late") }
            assertFailsWith<IllegalStateException> { model.updateModel(OpenAiModelId("late")) }
            global.ensureActive()
            assertTrue(services.global.readFixtureSessions().isEmpty())
            val sibling = draft()
            try {
                sibling.composer.update("still usable")
                val persisted = assertNotNull(sibling.submit(sibling.composer.state.value.revision))
                assertSame(persisted, sessions.open(persisted.rootAgentId))
            } finally { sibling.close() }
        }
    }
    test("Agent Composer submit cannot report persistence or consume New Session input") {
        withRpcFrontend {
            val draft = draft()
            try {
                draft.composer.update("keep draft", 10)
                draft.composer.submit(draft.composer.state.value.revision)
                assertIs<ComposerSubmissionState.Editing>(draft.composer.state.value.submission)
                assertEquals("keep draft", draft.composer.state.value.text)
                assertTrue(services.global.readFixtureSessions().isEmpty())
            } finally { draft.close() }
        }
    }
    test("stable runtime child and defaults page edit the same backend fields while cwd stays local") {
        withRpcFrontend {
            val draft = draft()
            val page = RpcNewSessionSettings(global, this)
            val persisted = create()
            val original = persisted.settings.value
            try {
                val cwd = SystemTemporaryDirectory.toString()
                draft.updateWorkingDirectory(cwd)
                draft.composer.update("retained")
                val child = draft.runtimeConfiguration
                assertSame(child, draft.runtimeConfiguration)
                assertSame(global.models, draft.models)
                page.state.first { it.modelOptions.any { it.value == "selected" } }
                child.updateModelConfiguration(null, OpenAiModelId("selected"), ReasoningEffort.Max, ServiceTier.Fast)
                child.updateRequestUserInputMode(RequestUserInputMode.NoQuestion)
                val changed = page.state.first {
                    (it.settings.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("selected") &&
                        it.settings.requestUserInputMode == RequestUserInputMode.NoQuestion
                }
                assertEquals(ReasoningEffort.Max, (changed.settings.providerConfig as AgentProviderSelection.Responses).reasoningEffort)
                assertEquals(ServiceTier.Fast, (changed.settings.providerConfig as AgentProviderSelection.Responses).serviceTier)
                draft.settings.first {
                    (it.providerConfig as? AgentProviderSelection.Responses)?.model == OpenAiModelId("selected") &&
                        it.requestUserInputMode == RequestUserInputMode.NoQuestion && it.cwd?.path == cwd
                }
                assertEquals("retained", draft.composer.state.value.text)
                page.updateModel(changed.revision, OpenAiModelId("from-settings"))
                val afterModel = page.state.first { (it.settings.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("from-settings") }
                page.updateReasoningEffort(afterModel.revision, ReasoningEffort.High)
                val afterEffort = page.state.first { (it.settings.providerConfig as AgentProviderSelection.Responses).reasoningEffort == ReasoningEffort.High }
                page.updateServiceTier(afterEffort.revision, ServiceTier.Ultrafast)
                val afterTier = page.state.first { (it.settings.providerConfig as AgentProviderSelection.Responses).serviceTier == ServiceTier.Ultrafast }
                page.updateRequestUserInputMode(afterTier.revision, RequestUserInputMode.AskUser)
                page.state.first { it.settings.requestUserInputMode == RequestUserInputMode.AskUser }
                draft.settings.first {
                    val runner = it.providerConfig as? AgentProviderSelection.Responses
                    runner?.model == OpenAiModelId("from-settings") && runner.reasoningEffort == ReasoningEffort.High &&
                        runner.serviceTier == ServiceTier.Ultrafast && it.requestUserInputMode == RequestUserInputMode.AskUser
                }
                assertEquals(cwd, draft.settings.value.cwd?.path)
                assertEquals(original, persisted.settings.value)
                assertEquals(1, services.global.readFixtureSessions().size)
                draft.close()
                assertTrue(child.state.value.closed)
                child.updateRequestUserInputMode(RequestUserInputMode.NoQuestion)
                assertEquals(RequestUserInputMode.AskUser, services.global.getSettings().newSession.requestUserInputMode)
                global.ensureActive()
            } finally { draft.close(); page.close() }
        }
    }
    test("success returns a registered persisted handle resets cwd and permits a second creation") {
        withRpcFrontend {
            val draft = draft()
            try {
                val tmpDir = Fs.resolve(SystemTemporaryDirectory).toString()
                draft.updateWorkingDirectory(tmpDir)
                draft.runtimeConfiguration.state.first { it.providerOptions.any { provider -> provider.models.any { it.model.value == "shared-model" } } }
                draft.updateModel(OpenAiModelId("shared-model"))
                global.settings.first { (it.newSession.providerConfig as AgentProviderSelection.Responses).model == OpenAiModelId("shared-model") }
                val revision = draft.composer.update("first message")
                val first = assertNotNull(draft.submit(revision))
                assertSame(first, sessions.open(first.rootAgentId))
                assertEquals("Session ${first.rootAgentId}", first.name.value)
                assertEquals(
                    OpenAiModelId("shared-model"),
                    assertIs<AgentRunnerSettings.Responses>(first.settings.value.runner).providerConfig.model,
                )
                assertEquals(tmpDir, first.settings.value.cwd.path)
                assertEquals("", draft.composer.state.value.text)
                draft.settings.first { it.cwd?.path == root.toString() }
                assertEquals(ComposerLifecycle.Open, draft.composer.state.value.lifecycle)
                assertNull(draft.submit(revision))
                val next = draft.composer.update("second message")
                assertNull(draft.submit(revision))
                assertEquals("second message", draft.composer.state.value.text)
                val second = assertNotNull(draft.submit(next))
                assertNotEquals(first.rootAgentId, second.rootAgentId)
                assertEquals(root.toString(), second.settings.value.cwd.path)
                assertEquals(2, services.global.readFixtureSessions().size)
            } finally { draft.close() }
        }
    }
    test("a draft keeps an unavailable selection and binds the selected online daemon on submit") {
        withRpcFrontend {
            val draft = draft()
            try {
                val fixtureDaemon = "test-daemon"
                assertEquals(fixtureDaemon, draft.environmentId.value)
                assertEquals(listOf(fixtureDaemon), draft.environments.value.map { it.environmentId.value })
                draft.selectEnvironment("unregistered")
                assertEquals("unregistered", draft.environmentId.value)
                val tmpDir = Fs.resolve(SystemTemporaryDirectory).toString()
                draft.updateEnvironmentAndDirectory(fixtureDaemon, tmpDir)
                assertEquals(fixtureDaemon, draft.environmentId.value)
                draft.settings.first { it.cwd?.path == tmpDir }

                val rev = draft.composer.update("run on remote mac")
                val created = assertNotNull(draft.submit(rev))
                assertEquals(fixtureDaemon, created.environmentId.value)
                assertEquals(fixtureDaemon, created.environmentId.value)
                assertEquals(fixtureDaemon, assertNotNull(created.rootAgent.value).environmentId.value)
                assertEquals(tmpDir, created.settings.value.cwd.path)

                assertEquals(fixtureDaemon, draft.environmentId.value)
                draft.settings.first { it.cwd?.path == root.toString() }
            } finally {
                draft.close()
            }
        }
    }
}
