@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as Client
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.oauthloopback.OAuthLoopbackListener
import io.github.stream29.kodex.utils.stream.StreamService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.io.files.Path
import kotlinx.rpc.RpcServer
import kotlin.time.Clock

/**
 * Owns a complete backend graph backed by a caller-supplied [BackendPersistence] implementation
 * and optional OAuth callback seam.
 *
 * Works on both JVM and Native targets without coupling the backend graph to any specific database.
 * When [openOAuthListener] is null, OAuth callbacks fall back to loopback listener binding.
 * When [oauthCandidates] is null, default loopback / configured MCP redirect URIs are used.
 *
 * @throws CancellationException if the calling coroutine is cancelled; acquired resources are
 * cleaned before cancellation escapes.
 * @throws Throwable if resource creation, graph initialization or [block] fails, or cleanup fails
 * after normal return.
 */
public expect suspend fun <R> withBackendServicesWithPersistence(
    home: Path,
    codexHome: Path,
    agentsHome: Path,
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: (OpenAiAuthStore) -> Client = { OpenAiClient(it) },
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    broker: MqBroker,
    streamService: StreamService,
    turnStore: TurnStore? = null,
    openOAuthListener: (suspend (CoroutineScope, OAuthTarget, List<String>) -> OAuthLoopbackListener)? = null,
    oauthCandidates: ((OAuthTarget) -> List<String>)? = null,
    createPersistence: suspend (
        owner: CoroutineScope,
        dependencies: KodexAgentDependencies,
        broker: MqBroker,
        checkAdmission: () -> Unit,
    ) -> BackendPersistence,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R

/**
 * Registered exactly once per shared connection; the graph remains owned by
 * [withBackendServicesWithPersistence].
 *
 * This non-owning view of the complete backend service graph must not outlive its
 * [withBackendServicesWithPersistence] callback. [register] installs the Global and AgentRuntime
 * RPC services; call it once per shared RPC connection.
 */
public expect class BackendServices {
    public val global: GlobalRpc
    public val runtime: AgentRuntimeRpc
    public val settings: BackendGlobalState
    public val notifications: Flow<Notification>
    public val sessionRepository: KodexSessionRepository

    /** Closes all open Sessions (draining accepted operations) before network teardown. */
    public suspend fun shutdownSessions(): Unit

    public fun register(server: RpcServer): Unit

    /** [allowAgentSql] must reflect server-side connection admission, not a client claim. */
    public fun register(server: RpcServer, allowAgentSql: Boolean): Unit
}
