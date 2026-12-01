package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.test.withInMemoryBackendServices
import io.github.stream29.kodex.cli.notification.collectNotificationHooks
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import io.github.stream29.kodex.utils.stream.InMemoryStreamService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.rpc.RpcClient

private class InMemoryFrontendConnection(private val client: RpcClient) : FrontendRpcConnection, RpcClient by client {
    override val state = MutableStateFlow(BackendConnectionState.Connected)
    override val failureReason = MutableStateFlow<String?>(null)
    override val available: Boolean get() = true
    override fun bindOperation(): RpcClient = client
    override fun onReconnection(handler: suspend (RpcClient, () -> Boolean) -> Unit) {
        // Scoped in-memory transport has no network reconnection. Session recovery remains real.
    }
}

/** A test fixture, not another production backend bootstrap or a selectable deployment mode. */
public suspend fun <R> withKodexApplication(
    home: Path,
    workingDirectory: Path = Path("."),
    codexDirectory: Path = Path(requireUserHomeDirectory(), ".codex"),
    agentsDirectory: Path = Path(requireUserHomeDirectory(), ".agents"),
    applicationWidth: Int? = null,
    createClient: (OpenAiAuthStore) -> ModelClient = { OpenAiClient(it) },
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    onPhase: suspend (ApplicationStartupPhase) -> Unit = {},
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R {
    SystemCoroutineFileSystem.createDirectories(home)
    val resolvedHome = SystemCoroutineFileSystem.resolve(home)
    onPhase(ApplicationStartupPhase.HomePrepared)
    val cwd = SystemCoroutineFileSystem.resolve(workingDirectory)
    return withInMemoryBackendServices(
        home = resolvedHome,
        codexHome = resolveAllowingMissing(codexDirectory),
        agentsHome = resolveAllowingMissing(agentsDirectory),
        createClient = createClient,
        createLoginClient = createLoginClient,
        broker = InMemoryMqBroker(),
        streamService = InMemoryStreamService(),
    ) { backend ->
        onPhase(ApplicationStartupPhase.BackendReady)
        val hooksOwner = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        hooksOwner.launch(start = CoroutineStart.UNDISPATCHED) {
            collectNotificationHooks(backend.notifications, { backend.settings.unified.current.backend.hooks }, resolvedHome)
        }
        try {
            withInMemoryRpc(registerServices = { backend.register(this) }) { client ->
                onPhase(ApplicationStartupPhase.ServicesRegistered)
                withFrontendApplication(
                    InMemoryFrontendConnection(client), cwd, applicationWidth,
                ) { app ->
                    onPhase(ApplicationStartupPhase.FrontendReady)
                    onPhase(ApplicationStartupPhase.RendererStarted)
                    render(app)
                }
            }
        } finally {
            withContext(NonCancellable) { hooksOwner.coroutineContext.job.cancelAndJoin() }
        }
    }
}

private suspend fun resolveAllowingMissing(path: Path): Path {
    if (SystemCoroutineFileSystem.metadataOrNull(path) != null) return SystemCoroutineFileSystem.resolve(path)
    val parent = path.parent
    return Path(if (parent == null) SystemCoroutineFileSystem.resolve(Path(".")) else resolveAllowingMissing(parent), path.name)
}
