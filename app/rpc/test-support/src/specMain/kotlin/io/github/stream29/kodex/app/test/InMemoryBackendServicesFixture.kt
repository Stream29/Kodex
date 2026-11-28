package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.stream.InMemoryStreamService
import io.github.stream29.kodex.utils.stream.StreamService
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.files.Path
import kotlin.time.Clock

/** Creates an in-memory [BackendPersistence] backed by in-memory session and schedule repositories. */
public expect fun createInMemoryBackendPersistence(
    owner: CoroutineScope,
    dependencies: KodexAgentDependencies,
    broker: MqBroker = InMemoryMqBroker(),
    checkAdmission: () -> Unit = {},
): BackendPersistence

/** Runs [withBackendServicesWithPersistence] backed by an in-memory [BackendPersistence]. */
public expect suspend fun <R> withInMemoryBackendServices(
    home: Path,
    codexHome: Path,
    agentsHome: Path,
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: (OpenAiAuthStore) -> ModelClient = { OpenAiClient(it) },
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    broker: MqBroker = InMemoryMqBroker(),
    streamService: StreamService = InMemoryStreamService(),
    seed: suspend CoroutineScope.(KodexSessionRepository) -> Unit = {},
    block: suspend CoroutineScope.(BackendServices) -> R,
): R
