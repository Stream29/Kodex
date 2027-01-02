package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.PersonalAggregateReplacements
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeEndResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeState
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.app.sessioncatalog.contract.isValidWorkspaceCursor
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessSseLimitReason
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.reviewAgentAccess
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget
import io.github.stream29.kodex.rpc.contract.http.BusinessScope
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.ByteWriteChannel
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** Frozen G168 permission domain and HTTP/SSE budget constants (§4.3, `PersonalCatalog/S`). */
internal object WorkspaceObservationContract {
    val scope: BusinessScope = BusinessScope.PersonalCatalog
    val action: AgentAction = AgentAction.Personal
    val budget: BusinessBudget = BusinessBudget.S
    val sseEvent: BusinessSseEvent = BusinessSseEvent.Snapshot
    val maxRequestBytes: Int = BusinessBudget.S.requestBytes
    val maxFrameBytes: Int = BusinessBudget.S.responseBytes
    val firstFrameWait: Duration = BusinessBudget.S.wait
    val streamIdleTimeout: Duration = checkNotNull(BusinessBudget.S.streamIdleTimeout)
}

/** Concrete host binding alias wired with U13 `PersonalAggregateReplacements` and U14 `WorkspaceEncodedSseFrame`. */
internal typealias WorkspaceWireObservationHostBinding =
    WorkspaceObservationHostBinding<PersonalAggregateReplacements, WorkspaceEncodedSseFrame, WorkspaceEncodedSseFrame>

/** Concrete runtime alias wired with U13 `PersonalAggregateReplacements` and U14 `WorkspaceEncodedSseFrame`. */
internal typealias WorkspaceWireObservationRuntime =
    WorkspaceObservationRuntime<PersonalAggregateReplacements, WorkspaceEncodedSseFrame, WorkspaceEncodedSseFrame>

/** Per-frame outbound authorization policy enforced by [WorkspaceObservationGateway] (§4.1–4.3). */
internal enum class WorkspaceGatewayOutboundAuthMode {
    /**
     * Checks local revocation, subscription lease liveness, credential expiry, and dirty reverify
     * flags before EVERY frame, with full primary PG + live credential re-verification strictly
     * before the first frame and at `WorkspaceObservationAuthorization.outboundReverifyInterval`.
     */
    UseAuthorizationPolicy,

    /**
     * Forces full primary PG principal + live credential re-verification before EVERY single
     * outbound `Baseline` and `Delta` frame (in addition to lease/expiry/revocation checks).
     */
    ForceAuthoritativeEveryFrame,
}

/** Validated single-subscription pre-transport gateway configuration (§4.2, §4.3). */
internal data class WorkspaceObservationGatewayConfig(
    val maxFrameBytes: Int = WorkspaceObservationContract.maxFrameBytes,
    val firstFrameWait: Duration = WorkspaceObservationContract.firstFrameWait,
    val streamIdleTimeout: Duration = WorkspaceObservationContract.streamIdleTimeout,
    val maxActiveEntries: Int? = null,
    val outboundAuthMode: WorkspaceGatewayOutboundAuthMode = WorkspaceGatewayOutboundAuthMode.UseAuthorizationPolicy,
) {
    init {
        require(maxFrameBytes in 1..WorkspaceObservationContract.maxFrameBytes) {
            "WorkspaceObservationGatewayConfig.maxFrameBytes must be in 1..${WorkspaceObservationContract.maxFrameBytes}, got $maxFrameBytes."
        }
        require(firstFrameWait.isPositive()) {
            "WorkspaceObservationGatewayConfig.firstFrameWait must be positive, got $firstFrameWait."
        }
        require(streamIdleTimeout.isPositive()) {
            "WorkspaceObservationGatewayConfig.streamIdleTimeout must be positive, got $streamIdleTimeout."
        }
        if (maxActiveEntries != null) {
            require(maxActiveEntries > 0) {
                "WorkspaceObservationGatewayConfig.maxActiveEntries must be positive, got $maxActiveEntries."
            }
        }
    }
}

/** Deterministic outcome of one protected single-subscription gateway execution (§4.2–4.3). */
internal sealed interface WorkspaceGatewaySessionResult {
    /** Stream committed at least one legal business frame, reached `Streaming`, and ended cleanly. */
    data class CleanEof(
        val owner: ProjectionOwner,
        val lastHandshakeState: WorkspaceFrameHandshakeState,
        val emittedFrameCount: Long,
        val emittedEncodedBytes: Long,
    ) : WorkspaceGatewaySessionResult

    /** Subscription failed or terminated before or after first frame with a typed [BusinessRejected] mapping. */
    data class Terminated(
        val owner: ProjectionOwner?,
        val rejection: BusinessRejected,
        val hasCommittedFirstBusinessFrame: Boolean,
        val emittedFrameCount: Long,
        val emittedEncodedBytes: Long,
    ) : WorkspaceGatewaySessionResult
}

/**
 * G168 single-subscription pre-transport gateway composing [WorkspaceObservationAuthorization],
 * [WorkspaceFrameEncoding] / [WorkspaceGuardedOutboundSink], and an installed
 * [WorkspaceWireObservationHostBinding] (or [WorkspaceWireObservationRuntime]) (§2.6, §3.3,
 * §4.1–§4.5, U14).
 *
 * Invariants:
 * - Consumes strictly typed [WorkspaceSubscribeRequest] (`cursor?` only, zero owner parameters) and
 *   verified [CloudBusinessIdentity] (`PersonalCatalog` / `AgentAction.Personal -> AgentScope.Self`,
 *   real non-null `BusinessCredential`).
 * - Chains per-frame outbound authorization (`WorkspaceAuthorizingOutboundSink`) strictly ahead of
 *   real-byte S-budget (`<= 16 MiB`) and §4.3 handshake/order enforcement (`WorkspaceGuardedOutboundSink`)
 *   so neither an unauthorized frame, an empty `Ready`, an illegal first frame, nor an oversized
 *   frame can ever be queued or emitted.
 * - Uses strict rendezvous (`Channel.RENDEZVOUS`, zero unprotected buffer) when adapting to Ktor SSE
 *   or `Flow<WorkspaceFrame>`, holding the first validated business frame (and its reserved
 *   `BusinessFrame` quota) BEFORE committing HTTP 200 or allowing keepalive.
 * - Guarantees single-subscriber handle revocation, producer cancellation, and resource cleanup on
 *   normal EOF, authorization loss, protocol violation, slow writer, or client disconnect without
 *   duplicating HTTP engines, modifying routes, or tearing down sibling subscribers of the owner.
 */
internal class WorkspaceObservationGateway private constructor(
    private val authorization: WorkspaceObservationAuthorization,
    val config: WorkspaceObservationGatewayConfig,
    private val runAuthorized: suspend (
        identity: CloudBusinessIdentity,
        request: WorkspaceSubscribeRequest,
        sink: WorkspaceWireOutboundSink,
        lease: CloudBusinessSubscriptions.Lease?,
        onHandleReady: ((WorkspaceSubscriptionHandle) -> Unit)?,
    ) -> WorkspaceSubscriptionOutcome,
) {
    constructor(
        hostBinding: WorkspaceWireObservationHostBinding,
        authorization: WorkspaceObservationAuthorization,
        config: WorkspaceObservationGatewayConfig = WorkspaceObservationGatewayConfig(),
    ) : this(
        authorization = authorization,
        config = config,
        runAuthorized = { identity, request, sink, lease, onHandleReady ->
            authorization.runAuthorizedSubscription(
                hostBinding = hostBinding,
                identity = identity,
                request = request,
                sink = sink,
                lease = lease,
                onHandleReady = onHandleReady,
            )
        },
    )

    constructor(
        runtime: WorkspaceWireObservationRuntime,
        authorization: WorkspaceObservationAuthorization,
        config: WorkspaceObservationGatewayConfig = WorkspaceObservationGatewayConfig(),
    ) : this(
        authorization = authorization,
        config = config,
        runAuthorized = { identity, request, sink, lease, onHandleReady ->
            authorization.runAuthorizedSubscription(
                runtime = runtime,
                identity = identity,
                request = request,
                sink = sink,
                lease = lease,
                onHandleReady = onHandleReady,
            )
        },
    )

    /** Validates raw request byte length against G168 S-budget (`256 KiB`, §4.3). */
    fun validateRequestByteBudget(encodedRequestBytes: Int) {
        if (encodedRequestBytes < 0 || encodedRequestBytes > WorkspaceObservationContract.maxRequestBytes) {
            throw BusinessRejected(
                code = BusinessErrorCode.INVALID_REQUEST,
                effect = BusinessEffect.NotApplied,
                message = "G168 subscribe request size ($encodedRequestBytes B) exceeds ${WorkspaceObservationContract.maxRequestBytes} B.",
            )
        }
    }

    /**
     * Executes one protected single-subscriber G168 session directly onto [outlet], validating
     * caller/credential/cursor upfront, enforcing per-frame outbound authorization + real-byte
     * budget + §4.3 frame order, and verifying clean stream EOF before returning [WorkspaceGatewaySessionResult].
     */
    suspend fun runProtectedSession(
        identity: CloudBusinessIdentity,
        request: WorkspaceSubscribeRequest,
        outlet: WorkspaceEncodedSubscriptionOutlet,
        lease: CloudBusinessSubscriptions.Lease? = null,
        lastConfirmedWatermark: AgentWatermark? = null,
        onHandleReady: ((WorkspaceSubscriptionHandle) -> Unit)? = null,
    ): WorkspaceGatewaySessionResult {
        currentCoroutineContext().ensureActive()
        val precheckFailure = precheckCallerAndRequestOrNull(identity, request)
        if (precheckFailure != null) {
            return WorkspaceGatewaySessionResult.Terminated(
                owner = null,
                rejection = precheckFailure,
                hasCommittedFirstBusinessFrame = false,
                emittedFrameCount = 0L,
                emittedEncodedBytes = 0L,
            )
        }
        val owner = ProjectionOwner(
            tenantId = identity.user.tenantId,
            ownerUserId = identity.user.userId,
        )
        val guardedSink = buildGuardedSink(
            owner = owner,
            request = request,
            outlet = outlet,
            lastConfirmedWatermark = lastConfirmedWatermark,
        )
        val activeHandle = AtomicReference<WorkspaceSubscriptionHandle?>(null)
        return try {
            val outcome = runAuthorized(
                identity,
                request,
                guardedSink,
                lease,
            ) { handle ->
                activeHandle.set(handle)
                onHandleReady?.invoke(handle)
            }
            finalizeSessionOutcome(
                owner = owner,
                outcome = outcome,
                guardedSink = guardedSink,
            )
        } catch (cancelled: CancellationException) {
            activeHandle.getAndSet(null)?.revoke()
            throw cancelled
        } catch (authLost: WorkspaceOutboundAuthorizationLostException) {
            activeHandle.getAndSet(null)?.revoke()
            WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = mapOutboundAuthLossToRejected(authLost),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame || authLost.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )
        } catch (exitFailure: WorkspaceEncodedOutboundExitException) {
            activeHandle.getAndSet(null)?.revoke()
            WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = mapOutboundExitRejectionToRejected(exitFailure),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )
        } catch (handoff: StorageHandoff) {
            activeHandle.getAndSet(null)?.revoke()
            WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = BusinessRejected(
                    code = BusinessErrorCode.UPGRADE_REQUIRED,
                    effect = null,
                    message = "Upgrade required.",
                    cause = handoff,
                ),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )
        } catch (stopping: BackendStopping) {
            activeHandle.getAndSet(null)?.revoke()
            WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = BusinessRejected(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = BusinessEffect.NotApplied,
                    message = stopping.message,
                    cause = stopping,
                ),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )
        } catch (rejected: BusinessRejected) {
            activeHandle.getAndSet(null)?.revoke()
            WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = rejected,
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )
        } finally {
            activeHandle.getAndSet(null)?.revoke()
        }
    }

    /**
     * Exposes one protected G168 single-subscriber stream as a cold rendezvous [Flow] of verified
     * [WorkspaceFrame]s for integration with existing `CloudBusinessRoutes.stream` handlers without
     * introducing any unprotected pre-auth queue (`Channel.RENDEZVOUS`) or empty `Ready` frames.
     */
    fun openFrameFlow(
        identity: CloudBusinessIdentity,
        request: WorkspaceSubscribeRequest,
        lease: CloudBusinessSubscriptions.Lease? = null,
        lastConfirmedWatermark: AgentWatermark? = null,
    ): Flow<WorkspaceFrame> {
        precheckCallerAndRequestOrNull(identity, request)?.let { throw it }
        return flow {
            coroutineScope {
                val frames = Channel<WorkspaceEncodedSseFrame>(Channel.RENDEZVOUS)
                val activeHandle = AtomicReference<WorkspaceSubscriptionHandle?>(null)
                val producer = launch {
                    runProducerIntoRendezvousChannel(
                        identity = identity,
                        request = request,
                        frames = frames,
                        lease = lease,
                        lastConfirmedWatermark = lastConfirmedWatermark,
                        activeHandle = activeHandle,
                    )
                }
                try {
                    var emittedAny = false
                    while (true) {
                        val received = frames.receiveCatching()
                        if (received.isClosed) {
                            val failure = received.exceptionOrNull()
                            if (failure != null) throw failure
                            if (!emittedAny) {
                                throw BusinessRejected(
                                    code = BusinessErrorCode.UNAVAILABLE,
                                    effect = BusinessEffect.NotApplied,
                                    message = "Workspace observation stream ended with zero frames.",
                                )
                            }
                            break
                        }
                        val encoded = received.getOrThrow()
                        if (!emittedAny) {
                            requireLegalFirstBusinessFrame(encoded.wireFrame, request)
                            emittedAny = true
                        }
                        emit(encoded.wireFrame)
                    }
                } finally {
                    activeHandle.getAndSet(null)?.revoke()
                    producer.cancel()
                    frames.cancel()
                }
            }
        }
    }

    internal suspend fun runProducerIntoRendezvousChannel(
        identity: CloudBusinessIdentity,
        request: WorkspaceSubscribeRequest,
        frames: Channel<WorkspaceEncodedSseFrame>,
        lease: CloudBusinessSubscriptions.Lease?,
        lastConfirmedWatermark: AgentWatermark?,
        activeHandle: AtomicReference<WorkspaceSubscriptionHandle?>,
    ) {
        val outlet = object : WorkspaceEncodedSubscriptionOutlet {
            override suspend fun emitFrame(frame: WorkspaceEncodedSseFrame) {
                lease?.ensureActive()
                frames.send(frame)
            }

            override suspend fun onContinuityRevoked(
                reason: WorkspaceDownstreamRevocationReason,
                lastDeliveredCursor: ObservationCursor?,
                hasCommittedFirstBusinessFrame: Boolean,
            ) {
                frames.close(
                    BusinessRejected(
                        code = BusinessErrorCode.UNAVAILABLE,
                        effect = BusinessEffect.NotApplied,
                        message = "Workspace subscription continuity was revoked: $reason.",
                    ),
                )
            }
        }
        try {
            when (
                val result = runProtectedSession(
                    identity = identity,
                    request = request,
                    outlet = outlet,
                    lease = lease,
                    lastConfirmedWatermark = lastConfirmedWatermark,
                    onHandleReady = { handle -> activeHandle.set(handle) },
                )
            ) {
                is WorkspaceGatewaySessionResult.CleanEof -> {
                    frames.close()
                }

                is WorkspaceGatewaySessionResult.Terminated -> {
                    frames.close(result.rejection)
                }
            }
        } catch (cancelled: CancellationException) {
            frames.close(cancelled)
            throw cancelled
        } catch (stopped: BusinessSubscriptionStopped) {
            frames.close(stopped)
        } catch (failure: Exception) {
            frames.close(failure)
        }
    }

    private fun buildGuardedSink(
        owner: ProjectionOwner,
        request: WorkspaceSubscribeRequest,
        outlet: WorkspaceEncodedSubscriptionOutlet,
        lastConfirmedWatermark: AgentWatermark?,
    ): WorkspaceGuardedOutboundSink {
        val effectiveOutlet = when (config.outboundAuthMode) {
            WorkspaceGatewayOutboundAuthMode.UseAuthorizationPolicy -> outlet
            WorkspaceGatewayOutboundAuthMode.ForceAuthoritativeEveryFrame -> object : WorkspaceEncodedSubscriptionOutlet {
                override suspend fun emitFrame(frame: WorkspaceEncodedSseFrame) {
                    outlet.emitFrame(frame)
                    // Force authoritative PG + credential re-verification strictly ahead of the next frame.
                    authorization.markOwnerOutboundReverifyRequired(owner)
                }

                override suspend fun onContinuityRevoked(
                    reason: WorkspaceDownstreamRevocationReason,
                    lastDeliveredCursor: ObservationCursor?,
                    hasCommittedFirstBusinessFrame: Boolean,
                ) {
                    outlet.onContinuityRevoked(reason, lastDeliveredCursor, hasCommittedFirstBusinessFrame)
                }
            }
        }
        return WorkspaceFrameEncoding.createOutboundSink(
            owner = owner,
            request = request,
            outlet = effectiveOutlet,
            lastConfirmedWatermark = lastConfirmedWatermark,
            maxFrameBytes = config.maxFrameBytes,
            maxActiveEntries = config.maxActiveEntries,
        )
    }

    private fun finalizeSessionOutcome(
        owner: ProjectionOwner,
        outcome: WorkspaceSubscriptionOutcome,
        guardedSink: WorkspaceGuardedOutboundSink,
    ): WorkspaceGatewaySessionResult = when (outcome) {
        is WorkspaceSubscriptionOutcome.AuthorizationDenied -> WorkspaceGatewaySessionResult.Terminated(
            owner = owner,
            rejection = mapAuthDenyToRejected(outcome.reason),
            hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
            emittedFrameCount = guardedSink.emittedFrameCount,
            emittedEncodedBytes = guardedSink.emittedEncodedBytes,
        )

        is WorkspaceSubscriptionOutcome.RejectedBeforeAcquire -> WorkspaceGatewaySessionResult.Terminated(
            owner = owner,
            rejection = mapResumeRejectToRejected(outcome.reason),
            hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
            emittedFrameCount = guardedSink.emittedFrameCount,
            emittedEncodedBytes = guardedSink.emittedEncodedBytes,
        )

        is WorkspaceSubscriptionOutcome.Completed -> when (val delivery = outcome.deliveryOutcome) {
            is WorkspaceSubscriberDeliveryOutcome.Closed -> {
                when (val endCheck = guardedSink.verifyCleanEndOfStream()) {
                    WorkspaceFrameHandshakeEndResult.Valid -> WorkspaceGatewaySessionResult.CleanEof(
                        owner = owner,
                        lastHandshakeState = guardedSink.handshakeState,
                        emittedFrameCount = guardedSink.emittedFrameCount,
                        emittedEncodedBytes = guardedSink.emittedEncodedBytes,
                    )

                    is WorkspaceFrameHandshakeEndResult.Rejected -> WorkspaceGatewaySessionResult.Terminated(
                        owner = owner,
                        rejection = BusinessRejected(
                            code = BusinessErrorCode.UNAVAILABLE,
                            effect = BusinessEffect.NotApplied,
                            message = "Workspace observation stream ended before legal Streaming state: ${endCheck.violation}.",
                        ),
                        hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                        emittedFrameCount = guardedSink.emittedFrameCount,
                        emittedEncodedBytes = guardedSink.emittedEncodedBytes,
                    )
                }
            }

            is WorkspaceSubscriberDeliveryOutcome.RejectedRequest -> WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = mapResumeRejectToRejected(delivery.reason),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )

            is WorkspaceSubscriberDeliveryOutcome.UpstreamUnavailable -> WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = BusinessRejected(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = BusinessEffect.NotApplied,
                    message = "Workspace observation upstream is unavailable: ${delivery.reason}.",
                ),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )

            is WorkspaceSubscriberDeliveryOutcome.BaselineRejected -> WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = mapBaselineRejectionToRejected(delivery.reason),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )

            is WorkspaceSubscriberDeliveryOutcome.ContinuityRevokedBeforeReady -> WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = BusinessRejected(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = BusinessEffect.NotApplied,
                    message = "Workspace subscription continuity was revoked before Ready: ${delivery.reason}.",
                ),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )

            is WorkspaceSubscriberDeliveryOutcome.ContinuityRevoked -> WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = BusinessRejected(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = BusinessEffect.NotApplied,
                    message = "Workspace subscription continuity was revoked: ${delivery.reason}.",
                ),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )

            is WorkspaceSubscriberDeliveryOutcome.ProtocolViolation -> WorkspaceGatewaySessionResult.Terminated(
                owner = owner,
                rejection = BusinessRejected(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = BusinessEffect.NotApplied,
                    message = "Workspace stream protocol invariant failed: ${delivery.violation}.",
                ),
                hasCommittedFirstBusinessFrame = guardedSink.hasCommittedFirstBusinessFrame || delivery.hasCommittedFirstBusinessFrame,
                emittedFrameCount = guardedSink.emittedFrameCount,
                emittedEncodedBytes = guardedSink.emittedEncodedBytes,
            )
        }
    }
}

/**
 * Protected Ktor SSE writer for G168 (`POST /api/session-catalog/state/changes`, `PersonalCatalog/S`,
 * §4.1–§4.3, U14) reusing Cloud's existing Ktor `OutgoingContent.WriteChannelContent`,
 * `CloudBusinessSubscriptions`, `BusinessObservation`, `ByteWriteChannel.writeFrame`, and
 * `withClientDisconnectCancellation` without introducing a new HTTP engine or duplicating frameworks.
 *
 * Guarantees:
 * 1. Validates authenticated caller, non-null [BusinessCredential], `Personal/Self` scope, and
 *    [WorkspaceSubscribeRequest] cursor before registering or allocating an observer lease.
 * 2. Registers in [subscriptions] (`registered(...)`) and runs [gateway] over a strict
 *    `Channel.RENDEZVOUS` (zero unprotected queue ahead of authorization/order checks).
 * 3. Awaits and reserves quota (`subscriptions.encodeFrame`) for the FIRST legal business frame
 *    (`Resync`, `SnapshotBegin`, or `Ready(requestCursor, resumed = true)`) strictly BEFORE
 *    committing HTTP 200 or emitting keepalive; zero-frame EOF, empty `Ready`, illegal first frames,
 *    auth denials, and pre-first-frame timeouts fail before HTTP 200 so normal JSON error responses
 *    apply.
 * 4. Writes pre-encoded real-byte-measured [WorkspaceEncodedSseFrame.sseText] frames under the S
 *    budget (`<= maxFrameBytes`, `16 MiB`), re-checking lease/auth before every write, emitting
 *    keepalive strictly after the first committed business frame, emitting terminal `event: error`
 *    only between complete frames, and cleanly revoking/cancelling the subscriber on disconnect,
 *    slow writer, error, or EOF.
 */
internal suspend fun RoutingCall.writeWorkspaceObservationStream(
    gateway: WorkspaceObservationGateway,
    identity: CloudBusinessIdentity,
    request: WorkspaceSubscribeRequest,
    observation: BusinessObservation,
    subscriptions: CloudBusinessSubscriptions,
    timing: BusinessIoTiming = BusinessIoTiming(),
    lastConfirmedWatermark: AgentWatermark? = null,
) = withClientDisconnectCancellation {
    precheckCallerAndRequestOrNull(identity, request)?.let { throw it }
    val credential = identity.credential
        ?: throw BusinessRejected(BusinessErrorCode.UNAUTHENTICATED, BusinessEffect.NotApplied)
    val firstWait = gateway.config.firstFrameWait
    val idle = gateway.config.streamIdleTimeout
    val maxFrameBytes = gateway.config.maxFrameBytes
    val remainingAdmission = observation.remaining(firstWait)
    if (remainingAdmission == Duration.ZERO) {
        throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED, BusinessEffect.NotApplied)
    }

    subscriptions.registered(identity.user, credential, remainingAdmission) { lease ->
        coroutineScope {
            val frames = Channel<WorkspaceEncodedSseFrame>(Channel.RENDEZVOUS)
            val activeHandle = AtomicReference<WorkspaceSubscriptionHandle?>(null)
            val producer = launch {
                gateway.runProducerIntoRendezvousChannel(
                    identity = identity,
                    request = request,
                    frames = frames,
                    lease = lease,
                    lastConfirmedWatermark = lastConfirmedWatermark,
                    activeHandle = activeHandle,
                )
            }

            var pendingFirst: BusinessFrame? = null
            try {
                val firstEncoded = withTimeoutOrNull(observation.remaining(firstWait)) {
                    lease.whileValid {
                        val received = frames.receiveCatching()
                        if (received.isClosed) {
                            throw received.exceptionOrNull()
                                ?: BusinessRejected(
                                    code = BusinessErrorCode.UNAVAILABLE,
                                    effect = BusinessEffect.NotApplied,
                                    message = "Workspace observation stream closed before first business frame.",
                                )
                        }
                        received.getOrThrow()
                    }
                } ?: throw BusinessRejected(
                    code = BusinessErrorCode.DEADLINE_EXCEEDED,
                    effect = BusinessEffect.NotApplied,
                    message = "Timed out waiting for first G168 workspace frame.",
                )
                requireLegalFirstBusinessFrame(firstEncoded.wireFrame, request)
                if (!firstEncoded.withinSseFrameLimit(maxFrameBytes)) {
                    throw BusinessRejected(
                        code = BusinessErrorCode.RESPONSE_LIMIT,
                        effect = BusinessEffect.NotApplied,
                        message = "First G168 SSE frame (${firstEncoded.encodedBytes} B) exceeds $maxFrameBytes B.",
                    )
                }
                pendingFirst = subscriptions.encodeFrame(firstEncoded.sseText, maxFrameBytes)
                if (observation.remaining(firstWait) == Duration.ZERO) {
                    throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED, BusinessEffect.NotApplied)
                }
                lease.ensureActive()

                response.header("X-Accel-Buffering", "no")
                observation.observeTransport(this@writeWorkspaceObservationStream, coroutineContext.job)
                val content = object : OutgoingContent.WriteChannelContent() {
                    override val contentType: ContentType = ContentType.parse(BusinessSseContentType)
                    override val status: HttpStatusCode = HttpStatusCode.OK

                    override suspend fun writeTo(channel: ByteWriteChannel) {
                        observation.sseHandshake()
                        var firstCommitted = false
                        suspend fun writeBytes(bytes: ByteArray, businessFrame: Boolean) {
                            try {
                                lease.whileValid { channel.writeFrame(bytes, timing.write, lease::ensureActive) }
                            } catch (stopped: BusinessSubscriptionStopped) {
                                throw BusinessInterruptedFrame(stopped)
                            } catch (io: IOException) {
                                if (io is BusinessSlowWriter) throw io
                                throw BusinessFrameWriteFailure(io)
                            }
                            if (!firstCommitted) {
                                check(businessFrame) {
                                    "Keepalive frame is strictly forbidden before the first committed G168 business frame."
                                }
                                firstCommitted = true
                                lease.firstFrameWritten()
                                observation.firstFrame()
                            }
                        }

                        try {
                            val initial = checkNotNull(pendingFirst) {
                                "G168 HTTP 200 SSE writer requires a validated first business frame before writing."
                            }
                            pendingFirst = null
                            initial.use { writeBytes(it.bytes, businessFrame = true) }

                            while (true) {
                                val next = nextWorkspaceFrameOrTimeout(
                                    lease = lease,
                                    frames = frames,
                                    wait = minOf(timing.keepalive, idle),
                                )
                                if (next == null) {
                                    if (timing.keepalive >= idle) {
                                        throw BusinessRejected(
                                            code = BusinessErrorCode.DEADLINE_EXCEEDED,
                                            effect = BusinessEffect.NotApplied,
                                            message = "Workspace observation stream idle for $idle.",
                                        )
                                    }
                                    writeBytes(workspaceKeepaliveBytes, businessFrame = false)
                                } else if (next.isClosed) {
                                    next.exceptionOrNull()?.let { throw it }
                                    observation.finish(BusinessOutcome.Eof, 200)
                                    break
                                } else {
                                    val encoded = next.getOrThrow()
                                    lease.ensureActive()
                                    if (!encoded.withinSseFrameLimit(maxFrameBytes)) {
                                        throw BusinessRejected(
                                            code = BusinessErrorCode.RESPONSE_LIMIT,
                                            effect = BusinessEffect.NotApplied,
                                            message = "G168 SSE frame (${encoded.encodedBytes} B) exceeds $maxFrameBytes B.",
                                        )
                                    }
                                    subscriptions.encodeFrame(encoded.sseText, maxFrameBytes).use { reserved ->
                                        writeBytes(reserved.bytes, businessFrame = true)
                                    }
                                }
                            }
                        } catch (interrupted: BusinessInterruptedFrame) {
                            observation.observeWriteFailure(interrupted)
                            observation.error(interrupted.stopped, 200)
                            channel.cancel(interrupted)
                            abortBusinessTransport(interrupted)
                        } catch (slow: BusinessSlowWriter) {
                            observation.observeWriteFailure(slow)
                            observation.finish(
                                BusinessOutcome.SlowWriter,
                                200,
                                BusinessErrorCode.DEADLINE_EXCEEDED,
                                BusinessSseLimitReason.SlowWriter,
                            )
                            channel.cancel(slow)
                            abortBusinessTransport(slow)
                        } catch (cancelled: CancellationException) {
                            observation.isWriteInterrupted(this@writeWorkspaceObservationStream, cancelled)
                            channel.cancel(cancelled)
                            throw cancelled
                        } catch (writeFailure: BusinessFrameWriteFailure) {
                            observation.observeWriteFailure(writeFailure)
                            observation.finish(BusinessOutcome.Cancelled, 200)
                            channel.cancel(writeFailure)
                            abortBusinessTransport(writeFailure)
                        } catch (failure: Exception) {
                            val error = observation.classifyBusinessFailure(failure)
                            observation.finishFailure(failure, error, 200)
                            val terminalWriteFailure = try {
                                val terminal = BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error)
                                subscriptions.encodeFrame(terminal, maxFrameBytes).use { reserved ->
                                    channel.writeFrame(reserved.bytes, timing.write)
                                }
                                null
                            } catch (cancelled: CancellationException) {
                                observation.isWriteInterrupted(this@writeWorkspaceObservationStream, cancelled)
                                cancelled
                            } catch (cause: Exception) {
                                observation.observeWriteFailure(cause)
                                when (cause) {
                                    is BusinessSlowWriter ->
                                        observation.terminalWriteLimited(BusinessSseLimitReason.SlowWriter)

                                    is BusinessRejected ->
                                        cause.sseLimit?.let(observation::terminalWriteLimited)
                                }
                                cause
                            }
                            if (terminalWriteFailure != null) {
                                channel.cancel(terminalWriteFailure)
                                if (terminalWriteFailure is CancellationException) throw terminalWriteFailure
                                abortBusinessTransport(terminalWriteFailure)
                            }
                        }
                    }
                }
                observation.respond(this@writeWorkspaceObservationStream, bytes = null) { respond(content) }
            } finally {
                pendingFirst?.close()
                activeHandle.getAndSet(null)?.revoke()
                producer.cancel()
                frames.cancel()
            }
        }
    }
}

/** Convenience overload extracting [CloudBusinessIdentity] from an active [CloudBusinessCall]. */
internal suspend fun CloudBusinessCall.writeWorkspaceObservationStream(
    gateway: WorkspaceObservationGateway,
    request: WorkspaceSubscribeRequest,
    observation: BusinessObservation,
    subscriptions: CloudBusinessSubscriptions,
    timing: BusinessIoTiming = BusinessIoTiming(),
    lastConfirmedWatermark: AgentWatermark? = null,
) {
    requestCall.writeWorkspaceObservationStream(
        gateway = gateway,
        identity = identity,
        request = request,
        observation = observation,
        subscriptions = subscriptions,
        timing = timing,
        lastConfirmedWatermark = lastConfirmedWatermark,
    )
}

private val workspaceKeepaliveBytes: ByteArray = BusinessSseKeepalive.encodeToByteArray()

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun nextWorkspaceFrameOrTimeout(
    lease: CloudBusinessSubscriptions.Lease,
    frames: Channel<WorkspaceEncodedSseFrame>,
    wait: Duration,
): ChannelResult<WorkspaceEncodedSseFrame>? = select {
    lease.ended.onAwait { throw it }
    frames.onReceiveCatching { it }
    onTimeout(wait.inWholeMilliseconds) { null }
}

private fun precheckCallerAndRequestOrNull(
    identity: CloudBusinessIdentity,
    request: WorkspaceSubscribeRequest,
): BusinessRejected? {
    val callerAllowed = when (identity.caller) {
        BusinessCaller.OperatorCookie,
        BusinessCaller.OperatorBearer,
        BusinessCaller.AgentCli,
        -> true

        BusinessCaller.EnvironmentAgent,
        BusinessCaller.Unauthenticated,
        -> false
    }
    if (!callerAllowed) {
        return BusinessRejected(
            code = BusinessErrorCode.FORBIDDEN,
            effect = BusinessEffect.NotApplied,
            message = "Caller kind ${identity.caller} is not authorized for G168 PersonalCatalog observation.",
        )
    }
    if (identity.credential == null) {
        return BusinessRejected(
            code = BusinessErrorCode.UNAUTHENTICATED,
            effect = BusinessEffect.NotApplied,
            message = "G168 PersonalCatalog observation requires a verified live credential.",
        )
    }
    val user = identity.user
    if (reviewAgentAccess(user, WorkspaceObservationContract.action) != AgentScope.Self ||
        !user.canAccessAgent(user, WorkspaceObservationContract.action)
    ) {
        return BusinessRejected(
            code = BusinessErrorCode.FORBIDDEN,
            effect = BusinessEffect.NotApplied,
            message = "Caller does not hold self-only Personal access for G168.",
        )
    }
    val cursor = request.cursor
    if (cursor != null && !isValidWorkspaceCursor(cursor)) {
        return BusinessRejected(
            code = BusinessErrorCode.INVALID_REQUEST,
            effect = BusinessEffect.NotApplied,
            message = "Malformed G168 subscribe cursor.",
        )
    }
    return null
}

/**
 * Hard defense-in-depth gate asserting the first frame before HTTP 200 is a legal §4.3 opening
 * business frame: never an empty/bare `Ready(false)`, never `SnapshotChunk`/`SnapshotEnd`/`Delta`,
 * and never `Ready(true)` without matching `request.cursor`.
 */
private fun requireLegalFirstBusinessFrame(
    firstFrame: WorkspaceFrame,
    request: WorkspaceSubscribeRequest,
) {
    val requestedCursor = request.cursor
    val legal = when (firstFrame) {
        is WorkspaceFrame.Resync -> true
        is WorkspaceFrame.SnapshotBegin -> requestedCursor == null
        is WorkspaceFrame.Ready -> requestedCursor != null && firstFrame.resumed && firstFrame.cursor == requestedCursor
        is WorkspaceFrame.SnapshotChunk,
        is WorkspaceFrame.SnapshotEnd,
        is WorkspaceFrame.Delta,
        -> false
    }
    if (!legal) {
        throw BusinessRejected(
            code = BusinessErrorCode.UNAVAILABLE,
            effect = BusinessEffect.NotApplied,
            message = "Illegal first G168 business frame (${firstFrame::class.simpleName}) for request cursor=$requestedCursor.",
        )
    }
}

private fun mapAuthDenyToRejected(reason: WorkspaceSubscriptionAuthDenyReason): BusinessRejected = when (reason) {
    WorkspaceSubscriptionAuthDenyReason.Forbidden -> BusinessRejected(
        code = BusinessErrorCode.FORBIDDEN,
        effect = BusinessEffect.NotApplied,
        message = "Caller is forbidden from G168 PersonalCatalog observation.",
    )

    WorkspaceSubscriptionAuthDenyReason.Revoked -> BusinessRejected(
        code = BusinessErrorCode.UNAUTHENTICATED,
        effect = BusinessEffect.NotApplied,
        message = "Caller credential was revoked or drifted.",
    )

    WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable -> BusinessRejected(
        code = BusinessErrorCode.UNAUTHENTICATED,
        effect = BusinessEffect.NotApplied,
        message = "Authenticated principal is unavailable or deleting.",
    )
}

private fun mapOutboundAuthLossToRejected(
    failure: WorkspaceOutboundAuthorizationLostException,
): BusinessRejected = when (failure.reason) {
    WorkspaceSubscriptionAuthDenyReason.Forbidden -> BusinessRejected(
        code = BusinessErrorCode.FORBIDDEN,
        effect = BusinessEffect.NotApplied,
        message = failure.message,
        cause = failure,
    )

    WorkspaceSubscriptionAuthDenyReason.Revoked,
    WorkspaceSubscriptionAuthDenyReason.PrincipalUnavailable,
    -> BusinessRejected(
        code = BusinessErrorCode.UNAUTHENTICATED,
        effect = BusinessEffect.NotApplied,
        message = failure.message,
        cause = failure,
    )
}

private fun mapOutboundExitRejectionToRejected(
    failure: WorkspaceEncodedOutboundExitException,
): BusinessRejected = when (failure.rejection) {
    is WorkspaceEncodedEmissionRejection.FrameExceedsSseLimit -> BusinessRejected(
        code = BusinessErrorCode.RESPONSE_LIMIT,
        effect = BusinessEffect.NotApplied,
        message = failure.message,
        cause = failure,
    )

    is WorkspaceEncodedEmissionRejection.HandshakeViolation,
    is WorkspaceEncodedEmissionRejection.EncodedPayloadMismatch,
    -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = failure.message,
        cause = failure,
    )
}

private fun mapResumeRejectToRejected(reason: WorkspaceResumeRejectReason): BusinessRejected = when (reason) {
    WorkspaceResumeRejectReason.MalformedCursor -> BusinessRejected(
        code = BusinessErrorCode.INVALID_REQUEST,
        effect = BusinessEffect.NotApplied,
        message = "Malformed workspace observation cursor.",
    )

    WorkspaceResumeRejectReason.FutureCursor -> BusinessRejected(
        code = BusinessErrorCode.INVALID_REQUEST,
        effect = BusinessEffect.NotApplied,
        message = "Workspace observation cursor is ahead of stream tail.",
    )

    WorkspaceResumeRejectReason.NoValidBaseline -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "No valid workspace baseline is available for resume.",
    )
}

private fun mapBaselineRejectionToRejected(reason: WorkspaceBaselineRejection): BusinessRejected = when (reason) {
    is WorkspaceBaselineRejection.FrameExceedsBudget,
    is WorkspaceBaselineRejection.SingleItemExceedsChunkBudget,
    is WorkspaceBaselineRejection.ChunkCountExceedsLimit,
    is WorkspaceBaselineRejection.ActiveSetExceedsLimit,
    -> BusinessRejected(
        code = BusinessErrorCode.RESPONSE_LIMIT,
        effect = BusinessEffect.NotApplied,
        message = "Workspace baseline exceeded real encoded frame/chunk budget: $reason.",
    )

    WorkspaceBaselineRejection.InvalidSnapshotId,
    is WorkspaceBaselineRejection.InvalidBaseCursor,
    WorkspaceBaselineRejection.MissingConfirmedBaseline,
    is WorkspaceBaselineRejection.OwnerResyncPending,
    is WorkspaceBaselineRejection.LiveVersionConflictBlocked,
    is WorkspaceBaselineRejection.OwnerMismatch,
    is WorkspaceBaselineRejection.AgentIdKeyMismatch,
    is WorkspaceBaselineRejection.WatermarkMisaligned,
    is WorkspaceBaselineRejection.UnconfirmedAlignmentMissing,
    is WorkspaceBaselineRejection.EncoderContractViolation,
    -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Workspace baseline could not be constructed: $reason.",
    )
}
