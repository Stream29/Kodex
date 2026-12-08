@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentAcpClientProfilesHeader
import io.github.stream29.kodex.env.protocol.EnvironmentAcpBridgeEnvironmentHeader
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentControlProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.env.protocol.validateAgentHandshake
import io.ktor.serialization.WebsocketContentConverter
import io.ktor.serialization.deserialize
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.converter
import io.ktor.server.websocket.sendSerialized
import io.ktor.util.reflect.typeInfo
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Instant

private val wsSessionLogger = KotlinLogging.logger {}

private const val HandshakeTimeoutMillis: Long = 10_000L
private const val OutgoingChannelCapacity: Int = 256
internal const val CloseHandshakeTimeoutMillis: Long = 500L

private val DefaultEnvironmentWsConverter: KotlinxWebsocketSerializationConverter =
    KotlinxWebsocketSerializationConverter(EnvironmentControlJson)

internal class LiveAgentSession(
    val environmentId: EnvironmentId,
    val tokenId: String,
    val generation: ConnectionGeneration,
    val capabilities: EnvironmentCapabilities,
    val wsSession: DefaultWebSocketServerSession,
    val outgoing: Channel<EnvironmentControlFrame> = Channel(capacity = OutgoingChannelCapacity),
    @Volatile var lastActivityEpochMillis: Long,
    @Volatile var sessionJob: Job? = null,
    @Volatile var closed: Boolean = false,
    val supportsAcpClientProfiles: Boolean = false,
    val supportsAcpBridgeEnvironment: Boolean = false,
) {
    val maxConcurrentCalls: Int = capabilities.maxConcurrentCalls
    val pendingCalls: MutableMap<ExecutionCallId, PendingCallHandle> = mutableMapOf()
    val terminals: MutableMap<Int, RemoteTerminalHandle> = mutableMapOf()
    // Accessed only under the hub state lock.
    val acpBridges: MutableMap<String, EnvironmentAcpTransport> = mutableMapOf()
    var stdioSync: EnvironmentControlFrame.McpStdioConfigSync? = null
    var stdioSyncFailed: Boolean = false
    var stdioStates: Map<String, RemoteStdioMcpState> = emptyMap()
}

internal suspend fun EnvironmentConnectionHub.runAgentWebSocketSession(
    session: DefaultWebSocketServerSession,
    tokenContext: AuthenticatedTokenContext,
) {
    val firstFrame = withTimeoutOrNull(HandshakeTimeoutMillis) {
        session.incoming.receiveCatching().getOrNull()
    }
    if (firstFrame !is Frame.Text) {
        sendHandshakeRejection(
            session = session,
            code = HandshakeErrorCode.INVALID_HELLO,
            message = "First frame on /agent/v1/connect must be a text agent_hello frame.",
        )
        return
    }
    val wsConverter = session.converter ?: DefaultEnvironmentWsConverter
    val decodedFirst = try {
        wsConverter.deserialize<EnvironmentControlFrame>(firstFrame)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        sendHandshakeRejection(
            session = session,
            code = HandshakeErrorCode.INVALID_HELLO,
            message = "Malformed agent_hello frame.",
        )
        return
    }
    val hello = decodedFirst as? EnvironmentControlFrame.AgentHello
    if (hello == null) {
        sendHandshakeRejection(
            session = session,
            code = HandshakeErrorCode.INVALID_HELLO,
            message = "Expected agent_hello as initial frame, got ${decodedFirst::class.simpleName}.",
        )
        return
    }
    val loopJob = Job(currentCoroutineContext()[Job])
    var publishedSession: LiveAgentSession? = null

    try {
        // Gate Hello admission and revokeEnvironment under a shared per-environment admission lock.
        val admittedSession = admissionLockFor(hello.environmentId).withLock {
            val isRevoked = withContext(tokenStore.ioDispatcher) {
                tokenStore.isEnvironmentRevoked(hello.environmentId)
            }
            val rejection = validateAgentHandshake(
                hello = hello,
                token = tokenContext,
                backendInstanceId = backendInstanceId,
                isEnvironmentRevoked = isRevoked,
            )
            if (rejection != null) {
                sendHandshakeRejection(
                    session = session,
                    code = rejection,
                    message = handshakeRejectionMessage(rejection, hello, backendInstanceId),
                )
                return@withLock null
            }

            val capabilities = if (hello.protocolVersion >= 4) hello.capabilities else hello.capabilities.copy(agyAcp = false)
            withContext(tokenStore.ioDispatcher) {
                tokenStore.upsertEnvironment(
                    environmentId = hello.environmentId,
                    displayName = hello.displayName,
                    osPlatform = hello.osPlatform,
                    hostname = hello.hostname,
                    capabilities = capabilities,
                )
            }
            val revokedAfterUpsert = withContext(tokenStore.ioDispatcher) {
                tokenStore.isEnvironmentRevoked(hello.environmentId)
            }
            if (revokedAfterUpsert) {
                sendHandshakeRejection(
                    session = session,
                    code = HandshakeErrorCode.ENVIRONMENT_REVOKED,
                    message = "Environment '${hello.environmentId}' has been revoked.",
                )
                return@withLock null
            }

            val nextGeneration = synchronized(stateLock) {
                allocateNextGenerationLocked(hello.environmentId)
            }
            val welcome = EnvironmentControlFrame.BackendWelcome(
                protocolVersion = hello.protocolVersion,
                backendInstanceId = backendInstanceId,
                environmentId = hello.environmentId,
                connectionGeneration = nextGeneration,
                heartbeatIntervalMillis = config.heartbeatIntervalMillis,
                deadTimeoutMillis = config.deadTimeoutMillis,
            )
            // Send BackendWelcome BEFORE publishing LiveAgentSession so no dispatch can race ahead
            // of Welcome and failed welcomes never publish a live session.
            try {
                session.sendOutboundControlFrame(welcome)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                return@withLock null
            }

            val nowMs = clock.now().toEpochMilliseconds()
            markHeartbeatPersistedAt(hello.environmentId, nowMs)
            val created = LiveAgentSession(
                environmentId = hello.environmentId,
                tokenId = tokenContext.tokenId,
                generation = nextGeneration,
                capabilities = capabilities,
                wsSession = session,
                lastActivityEpochMillis = nowMs,
                sessionJob = loopJob,
                supportsAcpClientProfiles =
                    session.call.request.headers[EnvironmentAcpClientProfilesHeader] == "1",
                supportsAcpBridgeEnvironment =
                    session.call.request.headers[EnvironmentAcpBridgeEnvironmentHeader] == "1",
            )
            val previousSession = synchronized(stateLock) {
                val prev = liveSessions[hello.environmentId]
                liveSessions[hello.environmentId] = created
                publishedSession = created
                stdioMcp.connectedLocked(created)
                prev
            }
            if (previousSession != null) {
                detachSession(previousSession, DisconnectReason.GenerationSuperseded)
            }
            withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
            acpSessions?.onEnvironmentConnected(created.environmentId.value)
            created
        } ?: return

        withContext(loopJob) {
            coroutineScope {
                val writerJob = launch {
                    for (outgoingFrame in admittedSession.outgoing) {
                        session.sendOutboundControlFrame(outgoingFrame)
                    }
                }
                val watchdogJob = launchSessionHeartbeatWatchdog(this@runAgentWebSocketSession, admittedSession)
                try {
                    processIncomingAgentFrames(this@runAgentWebSocketSession, session, wsConverter, admittedSession)
                } finally {
                    writerJob.cancel()
                    watchdogJob.cancel()
                }
            }
        }
    } catch (cancel: CancellationException) {
        val current = publishedSession
        if (current == null || !current.closed || !currentCoroutineContext().isActive) {
            throw cancel
        }
    } finally {
        val current = publishedSession
        if (current != null) {
            withContext(NonCancellable) {
                detachSession(current, DisconnectReason.SocketClosed)
                withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
            }
        }
    }
}

private fun CoroutineScope.launchSessionHeartbeatWatchdog(
    hub: EnvironmentConnectionHub,
    newSession: LiveAgentSession,
): Job = launch {
    val checkPeriodMs = minOf(
        hub.config.heartbeatIntervalMillis,
        (hub.config.deadTimeoutMillis / 4L).coerceAtLeast(20L),
    ).coerceAtLeast(20L)
    var lastSentHeartbeatMs = hub.clock.now().toEpochMilliseconds()
    while (isActive && !newSession.closed) {
        delay(checkPeriodMs)
        val now = hub.clock.now().toEpochMilliseconds()
        val elapsedSinceActivity = now - newSession.lastActivityEpochMillis
        if (elapsedSinceActivity >= hub.config.deadTimeoutMillis) {
            wsSessionLogger.warn {
                "Heartbeat timeout for environment '${newSession.environmentId}' " +
                    "generation=${newSession.generation} (idle=${elapsedSinceActivity}ms)"
            }
            hub.detachSession(newSession, DisconnectReason.HeartbeatTimeout)
            break
        }
        if (now - lastSentHeartbeatMs >= hub.config.heartbeatIntervalMillis) {
            lastSentHeartbeatMs = now
            newSession.outgoing.trySend(
                EnvironmentControlFrame.Heartbeat(
                    generation = newSession.generation,
                    timestampEpochMillis = now,
                ),
            )
        }
    }
}

private suspend fun CoroutineScope.processIncomingAgentFrames(
    hub: EnvironmentConnectionHub,
    session: DefaultWebSocketServerSession,
    wsConverter: WebsocketContentConverter,
    receivingSession: LiveAgentSession,
) {
    for (frame in session.incoming) {
        val receivedAtMs = hub.clock.now().toEpochMilliseconds()
        receivingSession.lastActivityEpochMillis = receivedAtMs
        if (frame !is Frame.Text) continue
        val controlFrame = try {
            wsConverter.deserialize<EnvironmentControlFrame>(frame)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A deserialization exception can quote the frame body.
            wsSessionLogger.warn {
                "Ignoring malformed control frame from '${receivingSession.environmentId}'."
            }
            continue
        }

        when (controlFrame) {
            is EnvironmentControlFrame.Heartbeat -> {
                val isCurrent = synchronized(hub.stateLock) {
                    !receivingSession.closed &&
                        hub.liveSessions[receivingSession.environmentId] === receivingSession &&
                        controlFrame.generation == receivingSession.generation
                }
                if (!isCurrent) {
                    wsSessionLogger.warn {
                        "Dropping stale Heartbeat from '${receivingSession.environmentId}' " +
                            "frameGen=${controlFrame.generation} activeGen=${receivingSession.generation}"
                    }
                    continue
                }
                hub.updateLiveHeartbeatInMemory(receivingSession.environmentId, receivingSession.generation, receivedAtMs)
                if (hub.shouldPersistEnvironmentHeartbeat(receivingSession.environmentId, receivedAtMs)) {
                    val heartbeatInstant = Instant.fromEpochMilliseconds(receivedAtMs)
                    launch(hub.tokenStore.ioDispatcher) {
                        runCatching {
                            hub.tokenStore.updateEnvironmentHeartbeat(receivingSession.environmentId, heartbeatInstant)
                        }
                    }
                }
            }

            is EnvironmentControlFrame.AgentDraining -> {
                val isCurrent = synchronized(hub.stateLock) {
                    !receivingSession.closed &&
                        hub.liveSessions[receivingSession.environmentId] === receivingSession &&
                        controlFrame.generation == receivingSession.generation
                }
                if (!isCurrent) {
                    wsSessionLogger.warn {
                        "Dropping stale AgentDraining from '${receivingSession.environmentId}' " +
                            "frameGen=${controlFrame.generation} activeGen=${receivingSession.generation}"
                    }
                    continue
                }
                wsSessionLogger.info {
                    "Environment '${receivingSession.environmentId}' generation=${receivingSession.generation} " +
                        "is draining: ${controlFrame.reason ?: "no reason"}"
                }
                hub.detachSession(receivingSession, DisconnectReason.AgentDraining)
                break
            }

            is EnvironmentControlFrame.CallResult -> {
                var exitedTerminal: Pair<RemoteTerminalHandle, Int>? = null
                val completion = synchronized(hub.stateLock) {
                    if (receivingSession.closed ||
                        hub.liveSessions[receivingSession.environmentId] !== receivingSession ||
                        controlFrame.generation != receivingSession.generation
                    ) {
                        return@synchronized null
                    }
                    val handle = receivingSession.pendingCalls[controlFrame.callId]
                    if (handle == null ||
                        handle.ownerSession !== receivingSession ||
                        handle.generation != controlFrame.generation
                    ) {
                        return@synchronized null
                    }
                    receivingSession.pendingCalls.remove(controlFrame.callId)
                    val terminalState = outcomeToRemoteCallState(controlFrame.outcome)
                    hub.recordTerminalCallStateLocked(controlFrame.callId, terminalState)

                    // Update connection-bound terminal state directly on frame receipt BEFORE
                    // completing the caller Deferred.
                    val shellOut = (controlFrame.outcome as? EnvironmentCallOutcome.Succeeded)?.result
                        as? EnvironmentOperationResult.ShellOutput
                    if (shellOut != null && !shellOut.running && shellOut.exitCode != null && shellOut.sessionId != null) {
                        val term = receivingSession.terminals[shellOut.sessionId]
                        if (term != null && (shellOut.registrationNonce == null || term.registrationNonce == shellOut.registrationNonce)) {
                            exitedTerminal = term to shellOut.exitCode!!
                        }
                    }
                    handle to terminalState
                }
                if (completion == null) {
                    wsSessionLogger.warn {
                        "Dropping stale, forged, or duplicate CallResult callId=${controlFrame.callId} " +
                            "generation=${controlFrame.generation} env='${receivingSession.environmentId}'"
                    }
                } else {
                    exitedTerminal?.let { (term, code) -> term.onRemoteExited(code) }
                    val (handle, terminalState) = completion
                    handle.deferred.complete(terminalState)
                }
            }

            is EnvironmentControlFrame.TerminalOutputPush -> {
                val valid = synchronized(hub.stateLock) {
                    !receivingSession.closed &&
                        hub.liveSessions[receivingSession.environmentId] === receivingSession &&
                        controlFrame.generation == receivingSession.generation
                }
                if (!valid) {
                    wsSessionLogger.warn {
                        "Dropping stale TerminalOutputPush from '${receivingSession.environmentId}' " +
                            "frameGen=${controlFrame.generation} activeGen=${receivingSession.generation}"
                    }
                    continue
                }
                val bytes = runCatching {
                    if (controlFrame.dataBase64.isEmpty()) {
                        byteArrayOf()
                    } else {
                        java.util.Base64.getDecoder().decode(controlFrame.dataBase64)
                    }
                }.getOrElse { failure ->
                    wsSessionLogger.warn(failure) {
                        "Dropping invalid base64 TerminalOutputPush from '${receivingSession.environmentId}' session=${controlFrame.sessionId}"
                    }
                    continue
                }
                hub.terminalStore?.recordOutputPush(
                    environmentId = receivingSession.environmentId,
                    generation = controlFrame.generation,
                    sessionId = controlFrame.sessionId,
                    registrationNonce = controlFrame.registrationNonce,
                    offset = controlFrame.offset,
                    bytes = bytes,
                )
            }

            is EnvironmentControlFrame.TerminalExitedPush -> {
                val (valid, matchedTerminal, exitedBgTokenId) = synchronized(hub.stateLock) {
                    if (receivingSession.closed ||
                        hub.liveSessions[receivingSession.environmentId] !== receivingSession ||
                        controlFrame.generation != receivingSession.generation
                    ) {
                        return@synchronized Triple(false, null, null)
                    }
                    val term = receivingSession.terminals[controlFrame.sessionId]
                        ?.takeIf { it.registrationNonce == controlFrame.registrationNonce }
                    val bgKey = BackgroundShellKey(
                        receivingSession.environmentId,
                        controlFrame.generation,
                        controlFrame.sessionId,
                    )
                    val bgTok = hub.backgroundShellCliTokens.remove(bgKey)
                    Triple(true, term, bgTok)
                }
                if (!valid) {
                    wsSessionLogger.warn {
                        "Dropping stale TerminalExitedPush from '${receivingSession.environmentId}' " +
                            "frameGen=${controlFrame.generation} activeGen=${receivingSession.generation}"
                    }
                    continue
                }
                // Update connection-bound terminal state directly on frame receipt before emitting event.
                hub.terminalStore?.markExited(
                    environmentId = receivingSession.environmentId,
                    generation = controlFrame.generation,
                    sessionId = controlFrame.sessionId,
                    registrationNonce = controlFrame.registrationNonce,
                    exitCode = controlFrame.exitCode,
                )
                matchedTerminal?.onRemoteExited(controlFrame.exitCode)
                if (exitedBgTokenId != null) {
                    hub.agentCliRegistry.revokeByCredentialId(exitedBgTokenId)
                }
                hub.emitTerminalExited(
                    EnvironmentTerminalExitedEvent(
                        environmentId = receivingSession.environmentId,
                        generation = controlFrame.generation,
                        agentId = controlFrame.agentId,
                        sessionId = controlFrame.sessionId,
                        registrationNonce = controlFrame.registrationNonce,
                        commandName = controlFrame.commandName,
                        tailOutput = controlFrame.tailOutput,
                        exitCode = controlFrame.exitCode,
                    ),
                )
            }

            is EnvironmentControlFrame.McpStdioStatePush -> hub.stdioMcp.accept(receivingSession, controlFrame)
            is EnvironmentControlFrame.AcpStreamChunk -> hub.acceptAcpChunk(receivingSession, controlFrame)
            is EnvironmentControlFrame.AcpBridgeStatePush -> hub.acceptAcpState(receivingSession, controlFrame)

            is EnvironmentControlFrame.AgentHello,
            is EnvironmentControlFrame.BackendWelcome,
            is EnvironmentControlFrame.HandshakeRejected,
            is EnvironmentControlFrame.DispatchCall,
            is EnvironmentControlFrame.CancelCall,
            is EnvironmentControlFrame.McpStdioConfigSync,
            is EnvironmentControlFrame.AcpBridgeOpen,
            is EnvironmentControlFrame.AcpBridgeClose,
            -> wsSessionLogger.warn {
                "Ignoring unexpected control frame ${controlFrame::class.simpleName} " +
                    "from '${receivingSession.environmentId}' generation=${receivingSession.generation}"
            }
        }
    }
}

private fun outcomeToRemoteCallState(outcome: EnvironmentCallOutcome): RemoteCallState = when (outcome) {
    is EnvironmentCallOutcome.Succeeded -> RemoteCallState.Succeeded(outcome.result)
    is EnvironmentCallOutcome.ToolError -> RemoteCallState.FailedToolError(outcome.message, outcome.code)
    is EnvironmentCallOutcome.Cancelled -> RemoteCallState.CancelledByBackend(outcome.reason)
    is EnvironmentCallOutcome.DuplicateRejected -> RemoteCallState.FailedToolError(
        message = outcome.message,
        code = "DUPLICATE_CALL_ID",
    )
}

internal suspend fun closeLiveSession(
    live: LiveAgentSession,
    closeReason: CloseReason,
) {
    live.closed = true
    live.outgoing.close()
    runCatching {
        withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
            live.wsSession.close(closeReason)
        }
    }
    live.sessionJob?.cancel(CancellationException("Environment session closed (${closeReason.message})"))
}

private suspend fun sendHandshakeRejection(
    session: DefaultWebSocketServerSession,
    code: HandshakeErrorCode,
    message: String,
) {
    runCatching {
        val frame: EnvironmentControlFrame = EnvironmentControlFrame.HandshakeRejected(code = code, message = message)
        session.sendOutboundControlFrame(frame)
        withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
            session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, code.name))
        }
    }
}

private suspend fun DefaultWebSocketServerSession.sendOutboundControlFrame(frame: EnvironmentControlFrame) {
    if (converter != null) {
        sendSerialized<EnvironmentControlFrame>(frame)
    } else {
        send(DefaultEnvironmentWsConverter.serialize(Charsets.UTF_8, typeInfo<EnvironmentControlFrame>(), frame))
    }
}

private fun handshakeRejectionMessage(
    code: HandshakeErrorCode,
    hello: EnvironmentControlFrame.AgentHello,
    backendInstanceId: BackendInstanceId,
): String = when (code) {
    HandshakeErrorCode.UNSUPPORTED_PROTOCOL ->
        "Unsupported EnvironmentControlProtocol version ${hello.protocolVersion}; expected $EnvironmentControlProtocolVersion."
    HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH ->
        "BackendInstanceId mismatch: expected '${hello.expectedBackendInstanceId}', actual '$backendInstanceId'."
    HandshakeErrorCode.UNAUTHORIZED ->
        "EnvironmentAgent credential is unauthorized or revoked."
    HandshakeErrorCode.ROLE_FORBIDDEN ->
        "Authenticated token role is not permitted on /agent/v1/connect."
    HandshakeErrorCode.ENVIRONMENT_REVOKED ->
        "Environment '${hello.environmentId}' has been revoked."
    HandshakeErrorCode.ENVIRONMENT_MISMATCH ->
        "Token is not bound to requested environment '${hello.environmentId}'."
    HandshakeErrorCode.INVALID_HELLO ->
        "Invalid agent_hello payload (displayName and hostname must be non-blank)."
}
