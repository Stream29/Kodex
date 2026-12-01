@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentControlProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.RemoteCallState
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
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    val generation: ConnectionGeneration,
    val capabilities: EnvironmentCapabilities,
    val wsSession: DefaultWebSocketServerSession,
    val outgoing: Channel<EnvironmentControlFrame> = Channel(capacity = OutgoingChannelCapacity),
    @Volatile var lastActivityEpochMillis: Long,
    @Volatile var sessionJob: Job? = null,
    @Volatile var closed: Boolean = false,
)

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
    } catch (error: Exception) {
        sendHandshakeRejection(
            session = session,
            code = HandshakeErrorCode.INVALID_HELLO,
            message = "Malformed agent_hello frame: ${error.message ?: "invalid JSON"}",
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
    if (hello.environmentId == BuiltInLocalEnvironmentId ||
        hello.environmentId.value.trim() == BuiltInLocalEnvironmentIdValue
    ) {
        sendHandshakeRejection(
            session = session,
            code = HandshakeErrorCode.INVALID_HELLO,
            message = "Built-in 'local' environment ID is reserved and cannot be registered by a remote daemon.",
        )
        return
    }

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
        return
    }

    withContext(tokenStore.ioDispatcher) {
        tokenStore.upsertEnvironment(
            environmentId = hello.environmentId,
            displayName = hello.displayName,
            osPlatform = hello.osPlatform,
            hostname = hello.hostname,
            capabilities = hello.capabilities,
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
        return
    }

    val nowMs = clock.now().toEpochMilliseconds()
    markHeartbeatPersistedAt(hello.environmentId, nowMs)
    val loopJob = Job(currentCoroutineContext()[Job])
    lateinit var newSession: LiveAgentSession
    var previousSession: LiveAgentSession? = null
    val supersededCompletions = mutableListOf<Pair<PendingCallHandle, RemoteCallState.FailedDisconnectedUnknownOutcome>>()

    synchronized(stateLock) {
        previousSession = liveSessions[hello.environmentId]
        val attached = tracker.attachConnection(hello.environmentId, hello.capabilities)
        newSession = LiveAgentSession(
            environmentId = hello.environmentId,
            generation = attached.generation,
            capabilities = hello.capabilities,
            wsSession = session,
            lastActivityEpochMillis = nowMs,
            sessionJob = loopJob,
        )
        liveSessions[hello.environmentId] = newSession
        for ((callId, failed) in attached.terminatedCalls) {
            val handle = pendingCalls.remove(callId)
            if (handle != null) {
                val normalized = failed.copy(
                    message = disconnectedUnknownOutcomeMessage(
                        environmentId = hello.environmentId,
                        generation = failed.generation,
                        reason = failed.reason,
                    ),
                )
                supersededCompletions.add(handle to normalized)
            }
        }
    }

    for ((handle, failedState) in supersededCompletions) {
        handle.chunkChannel?.close()
        handle.deferred.complete(failedState)
    }
    previousSession?.let { old ->
        closeLiveSession(
            live = old,
            closeReason = CloseReason(
                CloseReason.Codes.NORMAL,
                "Superseded by generation ${newSession.generation}",
            ),
        )
    }

    withContext(tokenStore.ioDispatcher) { refreshEnvironments() }

    val welcome = EnvironmentControlFrame.BackendWelcome(
        protocolVersion = EnvironmentControlProtocolVersion,
        backendInstanceId = backendInstanceId,
        environmentId = hello.environmentId,
        connectionGeneration = newSession.generation,
        heartbeatIntervalMillis = config.heartbeatIntervalMillis,
        deadTimeoutMillis = config.deadTimeoutMillis,
    )
    try {
        session.sendOutboundControlFrame(welcome)
    } catch (error: Throwable) {
        withContext(NonCancellable) {
            detachSession(newSession, DisconnectReason.SocketClosed)
            withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
        }
        if (error is CancellationException) throw error
        return
    }

    try {
        withContext(loopJob) {
            coroutineScope {
                val writerJob = launch {
                    for (outgoingFrame in newSession.outgoing) {
                        session.sendOutboundControlFrame(outgoingFrame)
                    }
                }
                val watchdogJob = launchSessionHeartbeatWatchdog(this@runAgentWebSocketSession, newSession)
                try {
                    processIncomingAgentFrames(this@runAgentWebSocketSession, session, wsConverter, newSession)
                } finally {
                    writerJob.cancel()
                    watchdogJob.cancel()
                }
            }
        }
    } catch (cancel: CancellationException) {
        if (!newSession.closed || !currentCoroutineContext().isActive) {
            throw cancel
        }
    } finally {
        withContext(NonCancellable) {
            detachSession(newSession, DisconnectReason.SocketClosed)
            withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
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
    newSession: LiveAgentSession,
) {
    for (frame in session.incoming) {
        val receivedAtMs = hub.clock.now().toEpochMilliseconds()
        newSession.lastActivityEpochMillis = receivedAtMs
        if (frame !is Frame.Text) continue
        val controlFrame = try {
            wsConverter.deserialize<EnvironmentControlFrame>(frame)
        } catch (error: Exception) {
            wsSessionLogger.warn {
                "Ignoring malformed control frame from '${newSession.environmentId}': ${error.message}"
            }
            continue
        }

        when (controlFrame) {
            is EnvironmentControlFrame.Heartbeat -> {
                if (controlFrame.generation != newSession.generation) {
                    wsSessionLogger.warn {
                        "Dropping stale Heartbeat from '${newSession.environmentId}' " +
                            "frameGen=${controlFrame.generation} activeGen=${newSession.generation}"
                    }
                    continue
                }
                hub.updateLiveHeartbeatInMemory(newSession.environmentId, newSession.generation, receivedAtMs)
                if (hub.shouldPersistEnvironmentHeartbeat(newSession.environmentId, receivedAtMs)) {
                    val heartbeatInstant = Instant.fromEpochMilliseconds(receivedAtMs)
                    launch(hub.tokenStore.ioDispatcher) {
                        runCatching {
                            hub.tokenStore.updateEnvironmentHeartbeat(newSession.environmentId, heartbeatInstant)
                        }
                    }
                }
            }

            is EnvironmentControlFrame.AgentDraining -> {
                if (controlFrame.generation != newSession.generation) {
                    wsSessionLogger.warn {
                        "Dropping stale AgentDraining from '${newSession.environmentId}' " +
                            "frameGen=${controlFrame.generation} activeGen=${newSession.generation}"
                    }
                    continue
                }
                wsSessionLogger.info {
                    "Environment '${newSession.environmentId}' generation=${newSession.generation} " +
                        "is draining: ${controlFrame.reason ?: "no reason"}"
                }
                hub.detachSession(newSession, DisconnectReason.AgentDraining)
                break
            }

            is EnvironmentControlFrame.CallChunk -> {
                val targetHandle = synchronized(hub.stateLock) {
                    if (hub.tracker.onChunk(controlFrame.callId, controlFrame.generation)) {
                        hub.pendingCalls[controlFrame.callId]
                    } else {
                        null
                    }
                }
                if (targetHandle == null) {
                    wsSessionLogger.warn {
                        "Dropping stale or unknown CallChunk callId=${controlFrame.callId} " +
                            "generation=${controlFrame.generation} env='${newSession.environmentId}'"
                    }
                } else {
                    targetHandle.chunkChannel?.let { ch ->
                        try {
                            ch.send(controlFrame)
                        } catch (_: ClosedSendChannelException) {
                            // Call completed or cancelled concurrently while chunk was in flight.
                        }
                    }
                }
            }

            is EnvironmentControlFrame.CallResult -> {
                val completion = synchronized(hub.stateLock) {
                    val terminal = hub.tracker.onResult(
                        callId = controlFrame.callId,
                        generation = controlFrame.generation,
                        outcome = controlFrame.outcome,
                    )
                    terminal?.let { hub.pendingCalls.remove(controlFrame.callId) to it }
                }
                if (completion == null) {
                    wsSessionLogger.warn {
                        "Dropping stale, forged, or duplicate CallResult callId=${controlFrame.callId} " +
                            "generation=${controlFrame.generation} env='${newSession.environmentId}'"
                    }
                } else {
                    val (handle, terminalState) = completion
                    handle?.chunkChannel?.close()
                    handle?.deferred?.complete(terminalState)
                }
            }

            is EnvironmentControlFrame.TerminalExitedPush -> {
                if (controlFrame.generation != newSession.generation) {
                    wsSessionLogger.warn {
                        "Dropping stale TerminalExitedPush from '${newSession.environmentId}' " +
                            "frameGen=${controlFrame.generation} activeGen=${newSession.generation}"
                    }
                    continue
                }
                val bgKey = BackgroundShellKey(newSession.environmentId, controlFrame.generation, controlFrame.sessionId)
                val exitedBgTokenId = synchronized(hub.stateLock) { hub.backgroundShellCliTokens.remove(bgKey) }
                if (exitedBgTokenId != null) {
                    launch(hub.tokenStore.ioDispatcher) {
                        runCatching { hub.tokenStore.deleteAgentCliToken(exitedBgTokenId) }
                    }
                }
                hub.emitTerminalExited(
                    EnvironmentTerminalExitedEvent(
                        environmentId = newSession.environmentId,
                        generation = controlFrame.generation,
                        agentId = controlFrame.agentId,
                        sessionId = controlFrame.sessionId,
                        commandName = controlFrame.commandName,
                        tailOutput = controlFrame.tailOutput,
                        exitCode = controlFrame.exitCode,
                    ),
                )
            }

            is EnvironmentControlFrame.AgentHello,
            is EnvironmentControlFrame.BackendWelcome,
            is EnvironmentControlFrame.HandshakeRejected,
            is EnvironmentControlFrame.DispatchCall,
            is EnvironmentControlFrame.CancelCall,
            -> wsSessionLogger.warn {
                "Ignoring unexpected control frame ${controlFrame::class.simpleName} " +
                    "from '${newSession.environmentId}' generation=${newSession.generation}"
            }
        }
    }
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
