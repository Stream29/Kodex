package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.backend.persistence.CloudNotificationHookEvent
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.cli.server.core.createCliCoreEngine
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val cloudHookIsolationAndCliTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    fun baseSettings(
        hooks: List<NotificationHook> = emptyList(),
        frontendErrorHooks: List<NotificationHook> = emptyList(),
    ) = BackendSettings(
        contextSources = AgentContextSourceSettings(),
        newSession = KodexNewSessionSettings(),
        sessionTitle = SessionTitleSettings(),
        mcpServers = emptyMap(),
        hooks = hooks,
        newLineKey = NewLineKey.ShiftEnter,
        frontendErrorHooks = frontendErrorHooks,
    )

    test("frontend errors dispatch only to frontendErrorHooks and agent failures dispatch only to backend hooks") {
        val agentId = AgentId(1)
        val cwd = AgentCwd("env-1", "/work")
        val storage = InMemoryKodexAgentStorage(
            KodexAgentSettings(
                cwd = cwd,
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p1", OpenAiModelId("gpt-5"))),
            ),
            agentId = agentId,
        )
        val agents = object : AgentReadService {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
                if (agentId == AgentId(1)) StoredAgent(agentId, agentId, null) else null
            override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? =
                if (agentId == AgentId(1)) cwd else null
            override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? =
                if (agentId == AgentId(1)) storage else null
        }

        val backendHook = NotificationHook(
            name = "shared-alert",
            types = setOf(NotificationHookType.StopUnhandledError, NotificationHookType.StopAssistantMessage),
            command = "echo backend-only",
            environmentId = "env-1",
        )
        val frontendHook = NotificationHook(
            name = "shared-alert",
            types = setOf(NotificationHookType.StopUnhandledError),
            command = "echo frontend-only",
            environmentId = "env-1",
        )
        var settings = baseSettings(
            hooks = listOf(backendHook),
            frontendErrorHooks = listOf(frontendHook),
        )

        val frontendDispatched = mutableListOf<Pair<NotificationHook, String>>()
        reportFrontendError({ settings }, "ui-unhandled-boom") { hook, payload ->
            frontendDispatched += hook to payload
        }
        assertEquals(1, frontendDispatched.size)
        assertEquals(frontendHook, frontendDispatched.single().first)
        val fePayload = Json.parseToJsonElement(frontendDispatched.single().second).jsonObject
        assertEquals("unhandled_error", fePayload.getValue("type").jsonPrimitive.content)
        assertEquals("ui-unhandled-boom", fePayload.getValue("message").jsonPrimitive.content)

        // 8,192-byte constraint remains enforced.
        assertFailsWith<IllegalArgumentException> {
            reportFrontendError({ settings }, "x".repeat(8193)) { _, _ ->
                error("Oversized payload must not dispatch")
            }
        }

        coroutineScope {
            val backendDispatched = Channel<Pair<NotificationHook, String>>(Channel.UNLIMITED)
            val dispatcher = CloudNotificationHookDispatcher(
                parentScope = this,
                hooksProvider = { settings.hooks },
                agents = agents,
                executeHook = { hook, payload -> backendDispatched.send(hook to payload) },
            )
            dispatcher.start()
            try {
                val failed = CloudNotificationHookEvent.TurnFailed(
                    agentId = agentId,
                    revertClock = storage.currentHead().revertClock,
                    error = TurnError("cmd-1", "submit", "PROVIDER_ERROR", "agent boom"),
                )
                assertTrue(dispatcher.submit(failed))
                val (hook, payload) = withTimeout(5.seconds) { backendDispatched.receive() }
                assertEquals(backendHook, hook)
                assertEquals(
                    Notification.Stop.UnhandledError(agentId, "agent boom", agentId),
                    Json.decodeFromString(Notification.serializer(), payload),
                )
                assertTrue(backendDispatched.tryReceive().isFailure)

                // Clearing backend hooks while retaining frontendErrorHooks must not fire on TurnFailed.
                settings = settings.copy(hooks = emptyList())
                assertFalse(dispatcher.submit(failed))
            } finally {
                dispatcher.closeAndJoin()
            }
        }
    }

    test("kodex hook add list remove --scope frontend reads and writes BackendSettings.frontendErrorHooks") {
        val env = EnvironmentDescriptor(
            EnvironmentId("env-local"),
            "local",
            OsPlatform.Linux,
            "host",
            EnvironmentStatus.Online,
        )
        var current = baseSettings()
        val backend = object : CliCoreBackend by unusedPorts {
            override suspend fun getEnvironments() = listOf(env)
            override suspend fun getSettings() = current
            override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
                if (current != expect) return false
                current = update
                return true
            }
        }
        val cli = createCliCoreEngine(backend)

        val addFrontendOut = Json.parseToJsonElement(
            cli.runCliText("hook", "add", "--scope", "frontend", "--name", "shared", "--env", "local", "--command", "echo fe"),
        ).jsonObject
        assertEquals("frontend", addFrontendOut.getValue("scope").jsonPrimitive.content)
        assertEquals("shared", addFrontendOut.getValue("name").jsonPrimitive.content)
        assertEquals("local", addFrontendOut.getValue("env_name").jsonPrimitive.content)
        assertEquals(1, current.frontendErrorHooks.size)
        assertEquals(
            NotificationHook("shared", setOf(NotificationHookType.StopUnhandledError), "echo fe", "env-local"),
            current.frontendErrorHooks.single(),
        )
        assertTrue(current.hooks.isEmpty())

        // Unsupported type for frontend scope rejected cleanly.
        val badTypeOut = cli.runCliText(
            "hook", "add", "--scope", "frontend", "--name", "bad", "--env", "local",
            "--command", "echo bad", "--type", "stop_assistant_message",
            exit = 1,
        )
        assertTrue("stop_unhandled_error" in badTypeOut)

        // Duplicate name within frontend scope rejected cleanly.
        val dupFrontendOut = cli.runCliText(
            "hook", "add", "--scope", "frontend", "--name", "shared", "--env", "local", "--command", "echo dup",
            exit = 1,
        )
        assertTrue("already exists" in dupFrontendOut)

        // Same name in backend scope is allowed independently.
        val addBackendOut = Json.parseToJsonElement(
            cli.runCliText(
                "hook", "add", "--scope", "backend", "--name", "shared", "--env", "local",
                "--command", "echo be", "--type", "stop_unhandled_error",
            ),
        ).jsonObject
        assertEquals("backend", addBackendOut.getValue("scope").jsonPrimitive.content)
        assertEquals(1, current.hooks.size)
        assertEquals(1, current.frontendErrorHooks.size)

        val listFrontend = Json.parseToJsonElement(cli.runCliText("hook", "list", "--scope", "frontend")).jsonArray
        assertEquals(1, listFrontend.size)
        assertEquals("frontend", listFrontend.single().jsonObject.getValue("scope").jsonPrimitive.content)
        assertEquals("echo fe", listFrontend.single().jsonObject.getValue("command").jsonPrimitive.content)

        val listAll = Json.parseToJsonElement(cli.runCliText("hook", "list", "--scope", "all")).jsonArray
        assertEquals(listOf("backend", "frontend"), listAll.map { it.jsonObject.getValue("scope").jsonPrimitive.content })

        val removeFrontendOut = Json.parseToJsonElement(
            cli.runCliText("hook", "remove", "--scope", "frontend", "--name", "shared"),
        ).jsonObject
        assertEquals("frontend", removeFrontendOut.getValue("scope").jsonPrimitive.content)
        assertEquals("shared", removeFrontendOut.getValue("name").jsonPrimitive.content)
        assertTrue(removeFrontendOut.getValue("removed").jsonPrimitive.boolean)
        assertTrue(current.frontendErrorHooks.isEmpty())
        assertEquals(1, current.hooks.size)

        val missingOut = cli.runCliText("hook", "remove", "--scope", "frontend", "--name", "shared", exit = 1)
        assertTrue("No frontend hook" in missingOut)
    }
}
