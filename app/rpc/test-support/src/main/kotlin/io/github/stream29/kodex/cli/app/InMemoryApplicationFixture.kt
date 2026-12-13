package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.test.inMemoryBackendBusinessTransport
import io.github.stream29.kodex.app.test.withInMemoryBackendServices
import io.github.stream29.kodex.cli.notification.collectNotificationHooks
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path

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
    ) { backend ->
        onPhase(ApplicationStartupPhase.BackendReady)
        val hooksOwner = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        hooksOwner.launch(start = CoroutineStart.UNDISPATCHED) {
            collectNotificationHooks(backend.notifications, { backend.settings.unified.current.backend.hooks }, resolvedHome)
        }
        try {
            val client = businessHttpClient("9.8.7", inMemoryBackendBusinessTransport(backend))
            onPhase(ApplicationStartupPhase.ServicesRegistered)
            withFrontendApplication(
                services = httpFrontendServices(client),
                workingDirectory = cwd.toString(),
                applicationWidth = applicationWidth,
            ) { app ->
                onPhase(ApplicationStartupPhase.FrontendReady)
                onPhase(ApplicationStartupPhase.RendererStarted)
                render(app)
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
