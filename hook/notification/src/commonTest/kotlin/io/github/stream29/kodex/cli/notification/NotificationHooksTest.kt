@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.notification

import io.github.stream29.kodex.utils.shellclient.default

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.rpc.models.Notification.AcpSessionStopped
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Instant

private val event = Notification.Stop.UnhandledError(AgentId(4), "literal $(touch unwanted)\n\"JSON\"")
private fun hook(name: String, command: String = name) = NotificationHook(
    name, setOf(NotificationHookType.StopUnhandledError, NotificationHookType.StopAssistantMessage), command, "env-1",
)

val notificationHookControlTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("an undispatched business consumer subscribes before readiness publication") {
        runTest {
            val notifications = MutableSharedFlow<Notification>(extraBufferCapacity = 1)
            val settings = MutableStateFlow(CliFrontendSettings(hooks = listOf(hook("business"))))
            val received = CompletableDeferred<Unit>()
            val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
                collectNotificationHooks(notifications, { settings.value.hooks }, Path("."), { _, _ ->
                    received.complete(Unit)
                }) { _, failure -> throw failure }
            }
            assertEquals(1, notifications.subscriptionCount.value)
            assertTrue(notifications.tryEmit(event))
            received.await()
            consumer.cancelAndJoin()
        }
    }
    test("each concrete notification branch selects exactly its explicit type without interpreting payload text") {
        runTest {
            val events = listOf(
                Notification.Stop.AssistantMessage(AgentId(4), StableAssistantMessage(listOf(ContentItem.OutputText("stop_unhandled_error")))),
                Notification.AskUserCreated(
                    AgentId(4),
                    AskUserEntry(
                        askId = AskId(1),
                        questions = RequestUserInputArgs(
                            questions = listOf(
                                RequestUserInputQuestion("scope", "Scope", "stop_assistant_message"),
                            ),
                        ),
                        createdAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                    ),
                ),
                event,
            )
            val settings = MutableStateFlow(CliFrontendSettings(hooks = NotificationHookType.entries.map {
                NotificationHook(it.name, setOf(it), it.name, "env-1")
            }))
            val seen = mutableListOf<Pair<String, String>>()
            collectNotificationHooks(events.asFlow(), { settings.value.hooks }, Path("."), { command, input ->
                seen += command.command to input
            }) { _, failure -> throw failure }
            assertEquals(
                NotificationHookType.entries.zip(events).map { (type, notification) ->
                    type.name to Json.encodeToString<Notification>(notification)
                },
                seen,
            )
        }
    }
    test("one match per multi-type hook preserves order and captures configuration once per event") {
        runTest {
            val settings = MutableStateFlow(CliFrontendSettings(hooks = listOf(hook("first"), hook("second"))))
            val commands = mutableListOf<ShellProcessCommand>()
            val inputs = mutableListOf<String>()
            collectNotificationHooks(flowOf(event, event), { settings.value.hooks }, Path("/frontend"), { command, input ->
                commands += command
                inputs += input
                settings.value = CliFrontendSettings(hooks = listOf(hook("next")))
            }) { _, failure -> throw failure }
            assertEquals(listOf("first", "second", "next"), commands.map { it.command })
            assertTrue(commands.all { it.workingDirectory == Path("/frontend") && !it.login && !it.tty && it.environment.isEmpty() })
            assertTrue(commands.all { it.shell == Shell.default })
            assertEquals(List(3) { Json.encodeToString<Notification>(event) }, inputs)
        }
    }
    test("ACP outcomes select existing hooks and send ACP identity and outcome fields on stdin") {
        runTest {
            val notifications = flowOf(
                AcpSessionStopped(7, "turn-1", AcpSessionStopped.Outcome.TurnCompleted("end_turn", "Done")),
                AcpSessionStopped(7, "turn-2", AcpSessionStopped.Outcome.AwaitingAnswer(listOf("Which scope?"))),
                AcpSessionStopped(7, "turn-3", AcpSessionStopped.Outcome.TurnFailed("Connection lost")),
            )
            val hooks = NotificationHookType.entries.map { NotificationHook(it.name, setOf(it), it.name, "env-1") }
            val seen = mutableListOf<Pair<String, String>>()
            val failures = mutableListOf<Throwable>()
            collectNotificationHooks(notifications, { hooks }, Path("."), { command, input ->
                seen += command.command to input
            }) { _, failure -> failures += failure }

            assertTrue(failures.isEmpty())
            assertEquals(
                listOf(
                    NotificationHookType.StopAssistantMessage.name to
                        """{"type":"acp_session_stopped","acp_session_id":7,"turn_id":"turn-1","outcome":{"type":"turn_completed","stop_reason":"end_turn","last_assistant_text":"Done"}}""",
                    NotificationHookType.AskUserCreated.name to
                        """{"type":"acp_session_stopped","acp_session_id":7,"turn_id":"turn-2","outcome":{"type":"awaiting_answer","questions":["Which scope?"]}}""",
                    NotificationHookType.StopUnhandledError.name to
                        """{"type":"acp_session_stopped","acp_session_id":7,"turn_id":"turn-3","outcome":{"type":"turn_failed","message":"Connection lost"}}""",
                ).map { (command, payload) -> command to Json.parseToJsonElement(payload) },
                seen.map { (command, payload) -> command to Json.parseToJsonElement(payload) },
            )
        }
    }
    test("unmatched hooks do not run and ordinary failures do not stop later commands") {
        runTest {
            val settings = MutableStateFlow(CliFrontendSettings(hooks = listOf(
                NotificationHook("skip", setOf(NotificationHookType.AskUserCreated), "skip", "env-1"),
                hook("bad"), hook("good"),
            )))
            val commands = mutableListOf<String>()
            val failures = mutableListOf<String>()
            collectNotificationHooks(flowOf(event), { settings.value.hooks }, Path("."), { command, _ ->
                commands += command.command
                if (command.command == "bad") error("failed")
            }) { name, _ -> failures += name }
            assertEquals(listOf("bad", "good"), commands)
            assertEquals(listOf("bad"), failures)
        }
    }
    test("outer cancellation propagates instead of draining the remaining hooks") {
        runTest {
            val settings = MutableStateFlow(CliFrontendSettings(hooks = listOf(hook("first"), hook("second"))))
            val entered = CompletableDeferred<Unit>()
            val seen = mutableListOf<String>()
            val work = launch {
                collectNotificationHooks(flowOf(event), { settings.value.hooks }, Path("."), { command, _ ->
                    seen += command.command
                    entered.complete(Unit)
                    awaitCancellation()
                }) { _, _ -> error("Cancellation is not a local diagnostic") }
            }
            entered.await()
            work.cancelAndJoin()
            assertEquals(listOf("first"), seen)
        }
    }
    test("the ten-second budget includes blocked stdin and waits for termination") {
        runTest {
            val process = FakeNotificationProcess(backgroundScope, bufferedInput = false)
            val operation = async {
                assertFailsWith<TimeoutCancellationException> {
                    executeNotificationProcess(ShellProcessCommand("test", shell = Shell.default), "input") { process }
                }
            }
            runCurrent()
            advanceTimeBy(9_999)
            assertEquals(0, process.closes)
            advanceTimeBy(1)
            runCurrent()
            operation.await()
            assertEquals(1, process.closes)
            assertTrue(process.exitCode.isCompleted)
        }
    }
    test("completed nonzero commands fail but still clean resources") {
        runTest {
            val process = FakeNotificationProcess(backgroundScope)
            process.exitCode.complete(17)
            assertFailsWith<IllegalStateException> {
                executeNotificationProcess(ShellProcessCommand("test", shell = Shell.default), "json") { process }
            }
            assertEquals("json", process.stdin.receive())
            assertTrue(process.stdin.receiveCatching().isClosed)
            assertEquals(1, process.closes)
        }
    }
    test("cleanup failure is suppressed behind the primary command failure") {
        runTest {
            val process = FakeNotificationProcess(backgroundScope)
            process.exitCode.complete(4)
            process.closeFailure = IllegalStateException("cleanup")
            val failed = assertFailsWith<IllegalStateException> {
                executeNotificationProcess(ShellProcessCommand("test", shell = Shell.default), "json") { process }
            }
            assertEquals("Notification command exited with code 4.", failed.message)
            assertEquals("cleanup", failed.suppressedExceptions.single().message)
        }
    }
    test("start failures do not attempt cleanup through an unacquired handle") {
        runTest {
            val failure = IllegalStateException("start")
            val actual = assertFailsWith<IllegalStateException> {
                executeNotificationProcess(ShellProcessCommand("test", shell = Shell.default), "json") { throw failure }
            }
            assertEquals(failure.message, actual.message)
        }
    }
    test("a command timeout is diagnosed and the next hook still runs") {
        runTest {
            val settings = MutableStateFlow(CliFrontendSettings(hooks = listOf(hook("slow"), hook("next"))))
            val seen = mutableListOf<String>()
            val failed = mutableListOf<String>()
            collectNotificationHooks(flowOf(event), { settings.value.hooks }, Path("."), { command, input ->
                seen += command.command
                if (command.command == "slow") {
                    executeNotificationProcess(command, input) { FakeNotificationProcess(backgroundScope, false) }
                }
            }) { name, _ -> failed += name }
            assertEquals(listOf("slow", "next"), seen)
            assertEquals(listOf("slow"), failed)
        }
    }
    test("notifyUnhandledErrorHooks selects stop_unhandled_error hooks and formats unhandled_error payload") {
        runTest {
            val hooks = listOf(
                NotificationHook("skip", setOf(NotificationHookType.StopAssistantMessage), "skip", "env-1"),
                hook("report"),
            )
            val seen = mutableListOf<Pair<String, String>>()
            notifyUnhandledErrorHooks("boom", hooks, Path("/home"), { command, input ->
                seen += command.command to input
            }) { _, failure -> throw failure }
            assertEquals(
                listOf("report" to """{"type":"unhandled_error","message":"boom"}"""),
                seen,
            )
        }
    }
}

val notificationHookProcessTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("real command receives unchanged JSON on stdin in the frontend directory") {
        val root = Path(SystemTemporaryDirectory, "kodex-notification-${Random.nextLong()}")
        SystemCoroutineFileSystem.createDirectories(root)
        try {
            val settings = MutableStateFlow(CliFrontendSettings(hooks = listOf(hook("capture", "cat > received.json"))))
            collectNotificationHooks(flowOf(event), { settings.value.hooks }, root)
            assertEquals(
                Json.encodeToString<Notification>(event),
                SystemCoroutineFileSystem.readString(Path(root, "received.json")),
            )
            assertFalse(SystemCoroutineFileSystem.exists(Path(root, "unwanted")))
        } finally {
            SystemCoroutineFileSystem.list(root).forEach { SystemCoroutineFileSystem.delete(it) }
            SystemCoroutineFileSystem.delete(root)
        }
    }
    test("real process cancellation requests termination and observes its exit") {
        coroutineScope {
            val client = ShellClient()
            val entered = CompletableDeferred<ProcessSession>()
            try {
                val operation = launch {
                    executeNotificationProcess(
                        ShellProcessCommand("read first; read second; read third", shell = Shell.default), "one\n",
                    ) {
                        client.start(it).also { process -> entered.complete(process) }
                    }
                }
                val process = entered.await()
                operation.cancelAndJoin()
                assertTrue(process.exitCode.isCompleted)
            } finally {
                client.close()
                client.coroutineContext.job.join()
            }
        }
    }
}

private class FakeNotificationProcess(
    override val scope: CoroutineScope,
    bufferedInput: Boolean = true,
) : ProcessSession {
    override val stdin = Channel<String>(if (bufferedInput) 1 else 0)
    override val exitCode = CompletableDeferred<Int>()
    override val stdout: StdoutBuffer = object : StdoutBuffer {
        override val totalByteCount: kotlinx.coroutines.flow.StateFlow<ULong> =
            kotlinx.coroutines.flow.MutableStateFlow(0uL)
        override suspend fun read(offset: ULong, limit: UInt): StdoutSlice =
            error("Hook output must not be read as control data")
    }
    override val standardOutput: StdoutBuffer get() = stdout
    override val standardError: StdoutBuffer get() = stdout
    var closes = 0
    var closeFailure: Throwable? = null
    override fun close() {
        closes++
        exitCode.complete(0)
        closeFailure?.let { throw it }
    }
}
