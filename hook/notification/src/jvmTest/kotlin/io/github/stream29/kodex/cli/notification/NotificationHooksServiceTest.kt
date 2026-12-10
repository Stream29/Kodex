@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.notification

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.github.stream29.kodex.utils.shellclient.default
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Direct domain services and real shell commands; no server, transport or user configuration. */
val notificationHooksServiceTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("a committed assistant stop runs local commands in order without steering the Agent") {
        withNotificationServices { root, services ->
            val hooks = listOf(
                NotificationHook("unmatched", setOf(NotificationHookType.StopUnhandledError), "exit 99", "env-1"),
                NotificationHook("failed", setOf(NotificationHookType.StopAssistantMessage), "exit 17", "env-1"),
                NotificationHook("capture", setOf(NotificationHookType.StopAssistantMessage), captureCommand(), "env-1"),
            )
            val collected = async(start = CoroutineStart.UNDISPATCHED) {
                collectNotificationHooks(services.notifications.take(1), { hooks }, root)
            }
            try {
                services.awaitSubscription()
                services.completeTurn()
                val completed = services.storage.currentHead()
                collected.await()
                val stop = assertIs<Notification.Stop.AssistantMessage>(readNotification(root))
                assertEquals(services.agentId, stop.rootAgentId)
                assertEquals(listOf(ContentItem.OutputText("literal answer")), stop.message.content)
                assertEquals(completed, services.storage.currentHead())
                services.assertNoTurnOrControls()
            } finally {
                collected.cancelAndJoin()
            }
        }
    }

    test("a real notification command timeout cleans up before the next command without failing the Agent") {
        withNotificationServices { root, services ->
            val slow = slowCommand()
            val hooks = listOf(
                NotificationHook("slow", setOf(NotificationHookType.StopAssistantMessage), slow, "env-1"),
                NotificationHook("capture", setOf(NotificationHookType.StopAssistantMessage), captureCommand(), "env-1"),
            )
            val failures = mutableListOf<Pair<String, Throwable>>()
            var exitedBeforeCapture = false
            val collected = async(start = CoroutineStart.UNDISPATCHED) {
                val shell = ShellClient()
                try {
                    collectNotificationHooks(
                        services.notifications.take(1), { hooks }, root,
                        execute = { command, input ->
                            if (command.command == slow) {
                                // The common tests cover the production budget; exercise real process cleanup here.
                                withTimeout(300.milliseconds) {
                                    executeNotificationProcess(command, input, shell::start)
                                }
                            } else {
                                val pid = SystemCoroutineFileSystem.readString(Path(root, "slow-pid")).trim().toLong()
                                exitedBeforeCapture = ProcessHandle.of(pid).map { !it.isAlive }.orElse(true)
                                executeNotificationProcess(command, input, shell::start)
                            }
                        },
                        report = { name, failure -> failures.add(name to failure) },
                    )
                } finally {
                    shell.close()
                }
            }
            try {
                services.awaitSubscription()
                services.completeTurn()
                val completed = services.storage.currentHead()
                collected.await()
                val (failedHook, failure) = failures.single()
                assertEquals("slow", failedHook)
                assertIs<TimeoutCancellationException>(failure)
                assertTrue(exitedBeforeCapture, "Timed-out subprocess must exit before the next hook starts.")
                assertEquals(services.agentId, assertIs<Notification.Stop.AssistantMessage>(readNotification(root)).rootAgentId)
                assertEquals(completed, services.storage.currentHead())
                services.assertNoTurnOrControls()
            } finally {
                collected.cancelAndJoin()
            }
        }
    }

    test("createAskUser emits AskUserCreated immediately without stopping or mutating the unanswered entry") {
        val questions = RequestUserInputArgs(questions = listOf(
            RequestUserInputQuestion("scope", "Scope", "Which scope?"),
            RequestUserInputQuestion("target", "Target", "Which target?"),
        ))
        withNotificationServices { root, services ->
            val hooks = listOf(NotificationHook(
                "capture", setOf(NotificationHookType.AskUserCreated),
                captureCommand(append = true),
                "env-1",
            ))
            val collected = async(start = CoroutineStart.UNDISPATCHED) {
                collectNotificationHooks(services.notifications.take(2), { hooks }, root)
            }
            try {
                services.awaitSubscription()
                val frontier = services.storage.currentMainTrackFrontier()
                val created1 = services.createAskUser(questions)
                val created2 = services.createAskUser(questions)
                collected.await()
                val received = SystemCoroutineFileSystem.readString(Path(root, "received.json"))
                    .lineSequence().filter(String::isNotBlank).map { Json.decodeFromString<Notification>(it) }.toList()
                assertEquals(2, received.size)
                val ask1 = assertIs<Notification.AskUserCreated>(received[0])
                val ask2 = assertIs<Notification.AskUserCreated>(received[1])
                assertEquals(services.agentId, ask1.rootAgentId)
                assertEquals(services.agentId, ask2.rootAgentId)
                assertEquals(created1, ask1.entry)
                assertEquals(created2, ask2.entry)
                assertEquals(listOf(created1, created2), services.storage.getAskUsersAt(services.storage.latestIndex()))
                assertEquals(frontier, services.storage.currentMainTrackFrontier())
                services.assertNoTurnOrControls()
            } finally {
                collected.cancelAndJoin()
            }
        }
    }
}

private suspend fun withNotificationServices(
    block: suspend CoroutineScope.(Path, NotificationServicesFixture) -> Unit,
) = withTimeout(45.seconds) {
    val root = Path(SystemTemporaryDirectory, "kodex-hook-services-${Random.nextLong()}")
    try {
        SystemCoroutineFileSystem.createDirectories(root)
        InMemoryTurnStore().use { block(root, NotificationServicesFixture(root, it)) }
    } finally {
        withContext(NonCancellable) { removeNotificationFixture(root) }
    }
}

private class NotificationServicesFixture(root: Path, private val turns: InMemoryTurnStore) {
    val agentId = AgentId(17)
    private val settings = KodexAgentSettings(
        AgentCwd("test-daemon", root.toString()),
        runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
    )
    val storage = InMemoryKodexAgentStorage(settings, agentId)
    private val agents = object : AgentReadService {
        override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
            StoredAgent(agentId, agentId, null, completed = false).takeIf { agentId == this@NotificationServicesFixture.agentId }

        override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? =
            settings.cwd.takeIf { agentId == this@NotificationServicesFixture.agentId }

        override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? =
            storage.takeIf { agentId == this@NotificationServicesFixture.agentId }
    }
    private val eventBus = AgentEventBus(agents, turns, answerTransaction = { _, _, _ ->
        error("Notification hooks must not submit answers")
    })
    private val events = MutableSharedFlow<Notification>()
    val notifications = events.asSharedFlow()

    suspend fun awaitSubscription() {
        events.subscriptionCount.first { it > 0 }
    }

    suspend fun completeTurn() {
        val (_, frontier) = storage.beginTurn()
        val index = storage.commitIfAt(
            frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
            listOf(StableAssistantMessage(listOf(ContentItem.OutputText("literal answer")))),
        )
        val message = assertIs<StableAssistantMessage>(storage.getCommitExact(index).single().commit)
        events.emit(Notification.Stop.AssistantMessage(agentId, message))
    }

    suspend fun createAskUser(questions: RequestUserInputArgs) = eventBus.createAskUser(agentId, questions).also {
        events.emit(Notification.AskUserCreated(agentId, it))
    }

    suspend fun assertNoTurnOrControls() {
        assertEquals(TurnState.NotActive, turns.getTurnState(agentId))
        assertTrue(turns.listControlsWithVersion(agentId).commands.isEmpty())
    }
}

private suspend fun readNotification(root: Path): Notification =
    Json.decodeFromString(SystemCoroutineFileSystem.readString(Path(root, "received.json")))

private fun captureCommand(append: Boolean = false): String = when (Shell.default.type) {
    ShellType.Sh, ShellType.Bash, ShellType.Zsh ->
        if (append) "cat >> received.json; printf '\\n' >> received.json; printf '%s' '{\"action\":\"stop\"}'"
        else "cat > received.json; printf '%s' '{\"action\":\"continue\",\"prompt\":\"must not resume\"}'"
    ShellType.PowerShell ->
        "\$body = [Console]::In.ReadToEnd(); " +
            if (append) "[IO.File]::AppendAllText('received.json', \$body + [Environment]::NewLine); " +
                "[Console]::Out.Write('{\"action\":\"stop\"}')"
            else "[IO.File]::WriteAllText('received.json', \$body); " +
                "[Console]::Out.Write('{\"action\":\"continue\",\"prompt\":\"must not resume\"}')"
    ShellType.Cmd -> error("The isolated JSON command fixture requires POSIX shell or PowerShell")
}

private fun slowCommand(): String = when (Shell.default.type) {
    ShellType.Sh, ShellType.Bash, ShellType.Zsh ->
        "printf '%s' \"\$\$\" > slow-pid; exec sleep 30"
    ShellType.PowerShell ->
        "[IO.File]::WriteAllText('slow-pid', [string]\$PID); Start-Sleep -Seconds 30"
    ShellType.Cmd -> error("The isolated timeout fixture requires POSIX shell or PowerShell")
}

private suspend fun removeNotificationFixture(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { removeNotificationFixture(it) }
    SystemCoroutineFileSystem.delete(path)
}
