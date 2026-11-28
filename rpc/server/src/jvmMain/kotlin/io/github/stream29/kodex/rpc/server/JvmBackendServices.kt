package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as Client
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.stream.StreamService
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.files.Path
import kotlin.time.Clock
import kotlin.time.Duration

public actual suspend fun <R> withBackendServices(
    home: Path,
    codexHome: Path,
    agentsHome: Path,
    defaults: BackendSettings,
    createLoginClient: () -> LoginClient,
    createClient: (OpenAiAuthStore) -> Client,
    renewBackend: suspend () -> Unit,
    backendRenewalInterval: () -> Duration,
    checkAdmission: () -> Unit,
    requiresPreparedHome: Boolean,
    clock: Clock,
    broker: MqBroker,
    streamService: StreamService,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R = throw UnsupportedOperationException("Use withBackendServicesWithPersistence on JVM.")
