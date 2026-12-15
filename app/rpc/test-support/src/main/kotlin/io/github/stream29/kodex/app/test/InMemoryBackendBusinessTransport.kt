package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.backend.http.BusinessControlAcceptedStatus
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.contract.http.TurnControlRoute
import io.github.stream29.kodex.rpc.contract.http.decode
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.inmemory.InMemoryBusinessHttpTransport
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.server.AgentAskDisabled
import io.github.stream29.kodex.rpc.server.AgentHistoryBoundaryInvalid
import io.github.stream29.kodex.rpc.server.AgentImageInputUnsupported
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import io.github.stream29.kodex.rpc.server.AgentProviderFailed
import io.github.stream29.kodex.rpc.server.AgentProviderUnavailable
import io.github.stream29.kodex.rpc.server.AgentTurnBusy
import io.github.stream29.kodex.rpc.server.AgentWorkingDirectoryInvalid
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.github.stream29.kodex.rpc.server.OAuthAttemptProjection
import io.github.stream29.kodex.rpc.server.OAuthAttemptProjectionSink
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionHasSchedules
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Wires T16b's stateless [BackendServices] directly onto T14a's [InMemoryBusinessHttpTransport]
 * using the canonical v0.15 JSON/SSE wire protocol and 5 orthogonal Agent subscriptions.
 */
public fun inMemoryBackendBusinessTransport(backend: BackendServices): BusinessHttpTransport {
    val oauthStore = InMemoryOAuthAttemptStore()
    backend.oauthAttempts.attachProjectionSink(oauthStore.sink)
    val router = InMemoryBusinessRouter()
    router.registerGlobalRoutes(backend, oauthStore)
    router.registerStatelessAgentRoutes(backend)
    router.registerSharedAgentRoutes(backend)
    return InMemoryBusinessHttpTransport { request -> router.dispatch(request) }
}

private class InMemoryOAuthAttemptStore {
    private val states = ConcurrentHashMap<AttemptRef, MutableStateFlow<OAuthAttemptState?>>()

    val sink: OAuthAttemptProjectionSink = OAuthAttemptProjectionSink { projection: OAuthAttemptProjection ->
        val slot = states.computeIfAbsent(projection.ref) { MutableStateFlow(null) }
        slot.value = projection.state
        true
    }

    fun get(ref: AttemptRef, fallback: () -> OAuthAttemptProjection?): OAuthAttemptState =
        states[ref]?.value ?: fallback()?.state ?: throw AgentOperationRejected(
            BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE,
            "OAuth attempt ${ref.value} is unavailable.",
        )

    fun observe(ref: AttemptRef, fallback: () -> OAuthAttemptProjection?): Flow<OAuthAttemptState> {
        val initial = get(ref, fallback)
        val slot = states.computeIfAbsent(ref) { MutableStateFlow(initial) }
        if (slot.value == null) slot.value = initial
        return slot.filterNotNull().transformWhile { value ->
            emit(value)
            value !is OAuthAttemptState.Terminal
        }
    }
}

private fun InMemoryBusinessRouter.registerGlobalRoutes(
    backend: BackendServices,
    oauth: InMemoryOAuthAttemptStore,
) {
    val global = backend.global
    // Directories & Context Paths
    unary(G.validateDirectory) { _, body -> global.validateDirectory(body) }
    unary(G.listDirectories) { _, body -> global.listDirectories(body) }
    unary(G.evaluateContextPaths) { _, body -> global.evaluateContextPaths(body) }

    // Use the production route serializers and forward the complete workspace query unchanged.
    unary(G.listWorkspaceEntries) { _, body -> global.listWorkspaceEntries(body) }
    unary(G.readWorkspaceFile) { _, body -> global.readWorkspaceFile(body) }
    unary(G.openWorkspaceFileLocally) { _, body -> global.openWorkspaceFileLocally(body) }

    // Settings
    unary(G.getFrontendSettings) { _, _ -> global.getFrontendSettings() }
    stream(G.getFrontendSettingsFlow) { _, _ -> global.getFrontendSettingsFlow() }
    unary(G.compareAndSetFrontendSettings) { _, body -> global.compareAndSetFrontendSettings(body.expect, body.update) }
    unary(G.getSettings) { _, _ -> global.getSettings() }
    stream(G.getSettingsFlow) { _, _ -> global.getSettingsFlow() }
    unary(G.compareAndSetSettings) { _, body -> global.compareAndSetSettings(body.expect, body.update) }

    // Providers, Catalogs & Account Usage
    unary(G.listProviders) { _, _ -> global.listProviders() }
    stream(G.getProvidersFlow) { _, _ -> global.getProvidersFlow() }
    unary(G.upsertCodexApiProvider) { _, body -> global.upsertCodexApiProvider(body) }
    unary(G.updateProvider) { _, body -> global.updateProvider(body) }
    unary(G.deleteProvider) { _, body -> global.deleteProvider(body.providerId) }
    unary(G.testProviderConnection) { _, body -> global.testProviderConnection(body.providerId) }
    unary(G.getProviderCatalogs) { _, _ -> global.getProviderCatalogs() }
    stream(G.getProviderCatalogsFlow) { _, _ -> global.getProviderCatalogsFlow() }
    unary(G.refreshProviderModelCatalog) { _, body -> global.refreshProviderModelCatalog(body.providerId) }
    unary(G.getProviderAccountUsage) { p, _ -> global.getProviderAccountUsage(p.providerId) }
    stream(G.getProviderAccountUsageFlow) { p, _ -> global.getProviderAccountUsageFlow(p.providerId) }
    unary(G.refreshProviderAccountUsage) { p, _ -> global.refreshProviderAccountUsage(p.providerId) }
    unary(G.consumeProviderUsageReset) { p, body -> global.consumeProviderUsageReset(p.providerId, body.creditId) }

    // ACP Client Profiles
    unary(G.listAcpClientConfigs) { _, _ -> global.listAcpClientConfigs() }
    unary(G.upsertAcpClientConfig) { _, body ->
        global.upsertAcpClientConfig(body.id, body.name, body.environmentId, body.command, body.args, body.defaults)
    }
    unary(G.deleteAcpClientConfig) { _, body -> global.deleteAcpClientConfig(body.id) }
    unary(G.probeAcpClientConfigOptions) { _, body -> global.probeAcpClientConfigOptions(body.id, body.cwd) }
    unary(G.getAcpClientAccountUsage) { p, _ -> global.getAcpClientAccountUsage(p.clientId) }
    stream(G.getAcpClientAccountUsageFlow) { p, _ -> global.getAcpClientAccountUsageFlow(p.clientId) }
    unary(G.refreshAcpClientAccountUsage) { p, body -> global.refreshAcpClientAccountUsage(p.clientId, body.maxAgeSeconds) }

    // OAuth & Frontend Errors
    unary(G.startOAuthAttempt) { _, body -> global.startOAuthAttempt(body.target, oauth.sink) }
    unary(G.getOAuthAttempt) { p, _ -> oauth.get(p.ref) { backend.oauthAttempts.lookupLocal(p.ref) } }
    stream(G.observeOAuthAttempt) { p, _ -> oauth.observe(p.ref) { backend.oauthAttempts.lookupLocal(p.ref) } }
    unary(G.releasePendingOAuthAttempt) { p, _ -> global.releasePendingOAuthAttempt(p.ref, oauth.sink) }
    unary(G.cancelOAuthAttempt) { p, _ -> global.cancelOAuthAttempt(p.ref, oauth.sink) }
    unary(G.reportFrontendError) { _, body -> global.reportFrontendError(body.message) }

    // MCP Servers
    unary(G.getMcpServers) { _, _ -> global.getMcpServers() }
    stream(G.getMcpServersFlow) { _, _ -> global.getMcpServersFlow() }
    unary(G.setMcpServerEnabled) { _, body -> global.setMcpServerEnabled(body.serverName, body.enabled) }
    unary(G.reconnectMcpServer) { _, body -> global.reconnectMcpServer(body.serverName) }
    unary(G.logoutMcpServer) { _, body -> global.logoutMcpServer(body.serverName) }

    // Environments
    unary(G.getEnvironments) { _, _ -> global.getEnvironments() }
    stream(G.getEnvironmentsFlow) { _, _ -> global.getEnvironmentsFlow() }
    unary(G.revokeEnvironment) { _, body -> global.revokeEnvironment(body.environmentId) }
    unary(G.renameEnvironment) { _, body -> global.renameEnvironment(body.environmentId, body.displayName) }
    unary(G.listEnvironmentShells) { p, _ -> global.listEnvironmentShells(p.environmentId) }
    unary(G.upsertEnvironmentShell) { _, body -> global.upsertEnvironmentShell(body) }
    unary(G.deleteEnvironmentShell) { _, body -> global.deleteEnvironmentShell(body) }
    unary(G.setEnvironmentDefaultShell) { _, body -> global.setEnvironmentDefaultShell(body) }
    unary(G.refreshEnvironmentShells) { p, _ -> global.refreshEnvironmentShells(p.environmentId) }

    // Session Catalog & Lifecycle
    stream(G.unifiedSessionCatalogNonce) { _, _ -> global.unifiedSessionCatalogNonce() }
    unary(G.listSessionGroupHeads) { _, _ -> global.listSessionGroupHeads() }
    unary(G.listUnifiedSessionsInGroup) { _, body -> global.listUnifiedSessionsInGroup(body) }
    unary(G.listTaskSessions) { _, body -> global.listTaskSessions(body) }
    unary(G.listSubagents) { p, query -> global.listSubagents(p.agentId, query) }
    unary(G.isRootAgent) { p, _ -> global.isRootAgent(p.agentId) }
    unary(G.spawnSession) { _, body -> global.spawnSession(body) }
    unary(G.forkAgentHistory) { p, body -> global.forkAgentHistory(p.agentId, body.untilExclusive, body.expectedCacheNonce) }
    unary(G.deleteSession) { p, _ -> global.deleteSession(p.rootAgentId) }
    unary(G.archiveSession) { p, _ -> global.archiveSession(p.rootAgentId) }
    unary(G.unarchiveSession) { p, _ -> global.unarchiveSession(p.rootAgentId) }

    // Schedules
    unary(G.deleteSchedule) { _, body -> global.deleteSchedule(body.scheduleId) }
    unary(G.listAllSchedules) { _, _ -> global.listAllSchedules() }
    stream(G.getSchedule) { _, _ -> global.getSchedulesFlow() }
    unary(G.updateSchedule) { _, body -> global.updateSchedule(body.scheduleId, body.trigger, body.description) }

    // Agent SQL
    unary(G.queryAgentSql) { _, body -> global.queryAgentSql(body.sql) }
    unary(G.getAgentSqlSchema) { _, _ -> global.getAgentSqlSchema() }

    // Environment Terminals (empty in the pure in-memory fixture unless overridden)
    unary(G.listEnvironmentTerminals) { _, _ -> emptyList() }
    stream(G.listEnvironmentTerminalsFlow) { _, _ ->
        flow {
            emit(emptyList())
            awaitCancellation()
        }
    }
    stream(G.followEnvironmentTerminalOutput) { _, _ ->
        throw AgentOperationRejected(BusinessErrorCode.SHELL_NOT_REGISTERED, "No fixture terminal is registered.")
    }
    unary(G.killEnvironmentTerminal) { _, _ ->
        throw AgentOperationRejected(BusinessErrorCode.SHELL_NOT_REGISTERED, "No fixture terminal is registered.")
    }

    // Access defaults (unbacked in pure in-memory fixture)
    unary(G.listDeviceTokens) { _, _ -> emptyList() }
    unary(G.listPasskeys) { _, _ -> emptyList() }
}

private fun InMemoryBusinessRouter.registerStatelessAgentRoutes(backend: BackendServices) {
    val agent = backend.agent
    // Stateless reads
    unary(S.head) { p, _ -> agent.getHead(p.agentId) }
    unary(S.stateAt) { p, _ -> agent.getStateAt(p) }

    // 5 orthogonal session-kernel streams
    stream(S.headChanges) { p, _ -> agent.observeHead(p.agentId) }
    stream(S.turnState) { p, _ -> agent.observeTurnState(p.agentId) }
    stream(S.controlsSnapshot) { p, _ -> agent.observeControlsSnapshot(p.agentId) }
    stream(S.streamingContent) { p, cursor -> agent.observeStreamingContent(p.agentId, cursor) }
    stream(S.turnErrors, eagerSubscribe = true) { p, _ -> agent.observeTurnErrors(p.agentId) }

    // 202 Accepted turn controls
    control(S.submit) { p, body -> agent.submit(p.agentId, body) }
    unary(S.submitAskUserAnswer) { p, body -> agent.submitAskUserAnswer(p.agentId, p.askId, body) }
    control(S.resume) { p, body -> agent.resume(p.agentId, body) }
    control(S.compact) { p, body -> agent.compact(p.agentId, body) }
    control(S.switchLlm) { p, body -> agent.switchLlm(p.agentId, body) }
    control(S.revertTo) { p, body -> agent.revertTo(p.agentId, body) }
    control(S.clearPending) { p, body -> agent.clearPending(p.agentId, body) }

    // Entity/lifecycle & stop
    unary(S.completeAgent) { p, body -> agent.completeAgent(p.agentId, body) }
    unary(S.reopenAgent) { p, _ -> agent.reopenAgent(p.agentId) }
    unary(S.stop) { p, body -> agent.stop(p.agentId, body) }
}

private fun InMemoryBusinessRouter.registerSharedAgentRoutes(backend: BackendServices) {
    val agent = backend.agent
    unary(A.countCommitsIn) { p, body -> agent.countCommitsIn(p.agentId, body) }
    unary(A.getFirstCommitsIn) { p, body -> agent.getFirstCommitsIn(p.agentId, body) }
    unary(A.getLastCommitsIn) { p, body -> agent.getLastCommitsIn(p.agentId, body) }
    unary(A.summarizeWorkIntervals) { p, body -> agent.summarizeWorkIntervals(p.agentId, body) }
    unary(A.compareAndSetSettings) { p, body -> agent.compareAndSetSettings(p.agentId, body.expect, body.update) }
    unary(A.getWorkspace) { p, _ -> backend.sessionRepository.getAgentCwd(p.agentId) ?: throw AgentNotFound() }
    unary(A.renameSession) { p, body -> agent.renameSession(p.agentId, body.name) }
    unary(A.getSessionName) { p, _ -> BusinessRequests.SessionName(agent.getSessionName(p.agentId)) }
    unary(A.getAcpConfigOptions) { p, _ -> agent.getAcpConfigOptions(p.agentId) }
    stream(A.getAcpConfigOptionsFlow) { p, _ -> agent.observeAcpConfigOptions(p.agentId) }
}

private class InMemoryBusinessRouter {
    private class Entry(
        val method: BusinessHttpMethod,
        val segments: List<String>,
        val routeId: String,
        val domainErrors: Set<BusinessErrorCode>,
        val handle: suspend (BusinessHttpRequest, Map<String, List<String>>, Map<String, List<String>>) -> InMemoryBusinessHttpTransport.Response,
    )

    private val entries = mutableListOf<Entry>()

    fun <P, B, R> unary(
        spec: BusinessHttpRoute<P, B, R>,
        handler: suspend (P, B) -> R,
    ) {
        add(spec.method, spec.pathTemplate, spec.id, spec.domainErrors) { request, pathParams, queryParams ->
            val params = decodeOrReject { spec.url.decode(pathParams, queryParams) }
            val body = decodeBody(spec.requestSerializer, request.body)
            val result = handler(params, body)
            if (spec.response == BusinessHttpResponse.NoContent) {
                InMemoryBusinessHttpTransport.Response(
                    status = spec.successStatus,
                    contentType = null,
                    requestId = request.requestId,
                    body = emptyFlow(),
                )
            } else {
                val payload = spec.encodeValue(result).encodeToByteArray()
                InMemoryBusinessHttpTransport.Response(
                    status = spec.successStatus,
                    contentType = BusinessJsonContentType,
                    requestId = request.requestId,
                    body = flowOf(payload),
                )
            }
        }
    }

    fun <P, B> control(
        spec: TurnControlRoute<P, B>,
        handler: suspend (P, B) -> TurnControlAccepted,
    ) {
        add(spec.method, spec.pathTemplate, spec.id, spec.domainErrors) { request, pathParams, queryParams ->
            val params = decodeOrReject { spec.url.decode(pathParams, queryParams) }
            val body = decodeBody(spec.requestSerializer, request.body)
            val result = handler(params, body)
            val payload = BusinessJson.encode(spec.responseSerializer, result).encodeToByteArray()
            InMemoryBusinessHttpTransport.Response(
                status = BusinessControlAcceptedStatus,
                contentType = BusinessJsonContentType,
                requestId = request.requestId,
                body = flowOf(payload),
            )
        }
    }

    fun <P, B, R> stream(
        spec: BusinessHttpRoute<P, B, R>,
        eagerSubscribe: Boolean = false,
        handler: suspend (P, B) -> Flow<R>,
    ) {
        val event = checkNotNull(spec.response.event) { "Stream route ${spec.id} must declare an SSE event." }
        add(spec.method, spec.pathTemplate, spec.id, spec.domainErrors) { request, pathParams, queryParams ->
            val params = decodeOrReject { spec.url.decode(pathParams, queryParams) }
            val body = decodeBody(spec.requestSerializer, request.body)
            val source = handler(params, body)
            val streamFlow = if (eagerSubscribe) {
                val buffered = Channel<StreamItem<R>>(Channel.UNLIMITED)
                val ownerScope = kotlinx.coroutines.CoroutineScope(currentCoroutineContext())
                val collector = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        source.collect { buffered.trySend(StreamItem.Value(it)) }
                        buffered.close()
                    } catch (cancelled: CancellationException) {
                        buffered.close()
                        throw cancelled
                    } catch (failure: Exception) {
                        buffered.trySend(StreamItem.Failure(failure))
                        buffered.close()
                    }
                }
                channelFlow {
                    val keepalive = launch {
                        while (true) {
                            delay(BusinessSseKeepaliveInterval)
                            send(BusinessSseKeepalive.encodeToByteArray())
                        }
                    }
                    try {
                        for (item in buffered) {
                            when (item) {
                                is StreamItem.Value -> send(
                                    BusinessSse.frame(event, spec.responseSerializer, item.value).encodeToByteArray(),
                                )
                                is StreamItem.Failure -> {
                                    val error = classifyError(spec.domainErrors, request.requestId, item.error)
                                    send(BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error).encodeToByteArray())
                                    break
                                }
                            }
                        }
                    } finally {
                        keepalive.cancel()
                        collector.cancel()
                    }
                }
            } else {
                channelFlow {
                    val keepalive = launch {
                        while (true) {
                            delay(BusinessSseKeepaliveInterval)
                            send(BusinessSseKeepalive.encodeToByteArray())
                        }
                    }
                    try {
                        source.collect { value ->
                            send(BusinessSse.frame(event, spec.responseSerializer, value).encodeToByteArray())
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        val error = classifyError(spec.domainErrors, request.requestId, failure)
                        send(BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error).encodeToByteArray())
                    } finally {
                        keepalive.cancel()
                    }
                }
            }
            InMemoryBusinessHttpTransport.Response(
                status = spec.successStatus,
                contentType = BusinessSseContentType,
                requestId = request.requestId,
                body = streamFlow,
            )
        }
    }

    private sealed interface StreamItem<out R> {
        data class Value<R>(val value: R) : StreamItem<R>
        data class Failure(val error: Exception) : StreamItem<Nothing>
    }

    private fun add(
        method: BusinessHttpMethod,
        pathTemplate: String,
        routeId: String,
        domainErrors: Set<BusinessErrorCode>,
        handle: suspend (BusinessHttpRequest, Map<String, List<String>>, Map<String, List<String>>) -> InMemoryBusinessHttpTransport.Response,
    ) {
        entries.add(Entry(method, splitSegments(pathTemplate), routeId, domainErrors, handle))
    }

    suspend fun dispatch(request: BusinessHttpRequest): InMemoryBusinessHttpTransport.Response {
        val questionIndex = request.target.indexOf('?')
        val rawPath = if (questionIndex >= 0) request.target.substring(0, questionIndex) else request.target
        val rawQuery = if (questionIndex >= 0) request.target.substring(questionIndex + 1) else ""
        val actualSegments = splitSegments(rawPath)
        val queryParams = parseQuery(rawQuery)
        for (entry in entries) {
            if (entry.method != request.method) continue
            val pathParams = matchPath(entry.segments, actualSegments) ?: continue
            return try {
                entry.handle(request, pathParams, queryParams)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                errorResponse(entry.domainErrors, request.requestId, failure)
            }
        }
        return errorResponse(
            emptySet(),
            request.requestId,
            AgentOperationRejected(BusinessErrorCode.INVALID_REQUEST, "No route matched ${request.method} $rawPath"),
        )
    }

    private fun errorResponse(
        domainErrors: Set<BusinessErrorCode>,
        requestId: String,
        failure: Exception,
    ): InMemoryBusinessHttpTransport.Response {
        val error = classifyError(domainErrors, requestId, failure)
        val payload = BusinessJson.encode(BusinessError.serializer(), error).encodeToByteArray()
        return InMemoryBusinessHttpTransport.Response(
            status = error.code.status,
            contentType = BusinessJsonContentType,
            requestId = requestId,
            body = flowOf(payload),
        )
    }
}

private fun <B> decodeBody(serializer: KSerializer<B>?, raw: String?): B {
    if (serializer == null) {
        @Suppress("UNCHECKED_CAST")
        return Unit as B
    }
    val text = raw ?: throw AgentOperationRejected(BusinessErrorCode.INVALID_REQUEST, "Missing JSON request body.")
    return decodeOrReject { BusinessJson.decode(serializer, text) }
}

private inline fun <T> decodeOrReject(block: () -> T): T = try {
    block()
} catch (failure: IllegalArgumentException) {
    throw AgentOperationRejected(BusinessErrorCode.INVALID_REQUEST, failure.message ?: "Invalid request.")
}

private fun classifyError(
    domainErrors: Set<BusinessErrorCode>,
    requestId: String,
    failure: Exception,
): BusinessError {
    val globalRejection = (failure as? GlobalOperationRejected)
        ?: ((failure as? IllegalArgumentException)?.cause as? GlobalOperationRejected)
    val (rawCode, effect) = when {
        failure is AgentOperationRejected -> failure.code to BusinessEffect.NotApplied
        globalRejection != null -> globalRejection.code to globalRejection.effect
        failure is AgentNotFound -> BusinessErrorCode.AGENT_NOT_FOUND to BusinessEffect.NotApplied
        failure is SessionNotFound -> BusinessErrorCode.SESSION_NOT_FOUND to BusinessEffect.NotApplied
        failure is SessionHasRunningSubagents -> BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS to BusinessEffect.NotApplied
        failure is SessionHasSchedules -> BusinessErrorCode.SESSION_HAS_SCHEDULES to BusinessEffect.NotApplied
        failure is CacheNonceMismatch -> BusinessErrorCode.CACHE_NONCE_MISMATCH to BusinessEffect.NotApplied
        failure is RevertClockMismatchException -> {
            val code = if (BusinessErrorCode.CACHE_NONCE_MISMATCH in domainErrors) {
                BusinessErrorCode.CACHE_NONCE_MISMATCH
            } else {
                BusinessErrorCode.REVERT_CLOCK_MISMATCH
            }
            code to BusinessEffect.NotApplied
        }
        failure is AskAnswerRejected -> {
            val code = when {
                failure.alreadyAnswered -> BusinessErrorCode.ASK_ALREADY_ANSWERED
                failure.alreadyCancelled -> BusinessErrorCode.ASK_ALREADY_CANCELLED
                else -> BusinessErrorCode.ASK_NOT_FOUND
            }
            code to BusinessEffect.NotApplied
        }
        failure is AskUserEntryNotFound -> BusinessErrorCode.ASK_NOT_FOUND to BusinessEffect.NotApplied
        failure is AskUserAlreadyAnswered -> BusinessErrorCode.ASK_ALREADY_ANSWERED to BusinessEffect.NotApplied
        failure is AskUserAlreadyCancelled -> BusinessErrorCode.ASK_ALREADY_CANCELLED to BusinessEffect.NotApplied
        failure is IllegalStateException && failure.message?.startsWith("GENERATION_EXHAUSTED:") == true ->
            BusinessErrorCode.GENERATION_EXHAUSTED to BusinessEffect.NotApplied
        failure is AgentAskDisabled -> BusinessErrorCode.ASK_DISABLED to BusinessEffect.NotApplied
        failure is AgentTurnBusy -> BusinessErrorCode.TURN_BUSY to BusinessEffect.NotApplied
        failure is AgentHistoryBoundaryInvalid -> BusinessErrorCode.INVALID_HISTORY_BOUNDARY to BusinessEffect.NotApplied
        failure is AgentWorkingDirectoryInvalid -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY to BusinessEffect.NotApplied
        failure is AgentProviderUnavailable -> BusinessErrorCode.PROVIDER_UNAVAILABLE to BusinessEffect.NotApplied
        failure is AgentProviderFailed -> BusinessErrorCode.PROVIDER_FAILED to BusinessEffect.NotApplied
        failure is AgentImageInputUnsupported -> BusinessErrorCode.UNSUPPORTED_IMAGE_INPUT to BusinessEffect.NotApplied
        failure is IllegalArgumentException -> {
            val code = if (BusinessErrorCode.INVALID_SETTINGS in domainErrors) {
                BusinessErrorCode.INVALID_SETTINGS
            } else {
                BusinessErrorCode.INVALID_REQUEST
            }
            code to BusinessEffect.NotApplied
        }
        else -> BusinessErrorCode.INTERNAL to null
    }
    val code = if (rawCode in CommonBusinessErrorCodes || rawCode in domainErrors) rawCode else BusinessErrorCode.INTERNAL
    return BusinessError(code = code, requestId = requestId, effect = effect)
}

private val CommonBusinessErrorCodes: Set<BusinessErrorCode> = setOf(
    BusinessErrorCode.INVALID_REQUEST,
    BusinessErrorCode.UNAUTHENTICATED,
    BusinessErrorCode.FORBIDDEN,
    BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
    BusinessErrorCode.REQUEST_TOO_LARGE,
    BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE,
    BusinessErrorCode.BUSY,
    BusinessErrorCode.INTERNAL,
    BusinessErrorCode.UNAVAILABLE,
    BusinessErrorCode.RESPONSE_LIMIT,
    BusinessErrorCode.DEADLINE_EXCEEDED,
)

private fun splitSegments(path: String): List<String> =
    path.trim('/').takeIf(String::isNotEmpty)?.split('/') ?: emptyList()

private fun matchPath(template: List<String>, actual: List<String>): Map<String, List<String>>? {
    if (template.size != actual.size) return null
    val params = LinkedHashMap<String, List<String>>()
    for (i in template.indices) {
        val expected = template[i]
        val value = actual[i]
        if (expected.startsWith('{') && expected.endsWith('}')) {
            val name = expected.substring(1, expected.length - 1)
            params[name] = listOf(urlDecode(value))
        } else if (expected != value) {
            return null
        }
    }
    return params
}

private fun parseQuery(rawQuery: String): Map<String, List<String>> {
    if (rawQuery.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, MutableList<String>>()
    for (part in rawQuery.split('&')) {
        if (part.isEmpty()) continue
        val eq = part.indexOf('=')
        val key = urlDecode(if (eq >= 0) part.substring(0, eq) else part)
        val value = urlDecode(if (eq >= 0) part.substring(eq + 1) else "")
        result.getOrPut(key) { mutableListOf() }.add(value)
    }
    return result
}

private fun urlDecode(value: String): String = URLDecoder.decode(value, Charsets.UTF_8)
