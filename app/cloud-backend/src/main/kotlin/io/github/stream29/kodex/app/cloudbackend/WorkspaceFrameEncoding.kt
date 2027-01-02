package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.ChildDurableParentReplacement
import io.github.stream29.kodex.agentsession.postgres.EnvironmentSessionAggregateKey
import io.github.stream29.kodex.agentsession.postgres.PersonalAggregateReplacements
import io.github.stream29.kodex.agentsession.postgres.ScheduleRootAggregateReplacement
import io.github.stream29.kodex.agentsession.postgres.ScheduleRootDurableState
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceActiveAgentEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceDurableAggregateReplacements
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceEnvironmentSessionAggregateReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceEnvironmentSessionKey
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeEndResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeState
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeStepResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeViolation
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceLiveChange
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceLivePauseKind
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceRecoveryMarkers
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceResourceInvalidation
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceScheduleEnvironmentReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceScheduleRootDurableState
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceScheduleRootReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSessionGroupAggregateReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubagentParentReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceTasksAggregateReplacement
import io.github.stream29.kodex.app.sessioncatalog.contract.advanceWorkspaceHandshake
import io.github.stream29.kodex.app.sessioncatalog.contract.isValidWorkspaceCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyWorkspaceStreamEnd
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget

/** Single-frame hard UTF-8 byte ceiling inherited from Business HTTP S-budget (`16 MiB`, §4.3). */
internal val DefaultWorkspaceMaxSseFrameBytes: Int = BusinessBudget.S.responseBytes

/** Concrete baseline frame encoder type wired into `WorkspaceSubscriptionService` / `WorkspaceObservationRuntime`. */
internal typealias WorkspaceWireBaselineEncoder = WorkspaceBaselineFrameEncoder<WorkspaceEncodedSseFrame>

/** Concrete canonical delta encoder type wired into `OwnerWorkspaceReplayRing` / `WorkspaceOwnerObserver`. */
internal typealias WorkspaceWireDeltaEncoder = WorkspaceDeltaEncoder<PersonalAggregateReplacements, WorkspaceEncodedSseFrame>

/** Concrete outbound frame type delivered by `WorkspaceSubscriberDelivery` for G168 SSE streams. */
internal typealias WorkspaceWireOutboundFrame =
    WorkspaceOutboundFrame<WorkspaceEncodedSseFrame, PersonalAggregateReplacements, WorkspaceEncodedSseFrame>

/** Concrete outbound sink type passed to `WorkspaceObservationRuntime.runSubscription` / `startSubscription`. */
internal typealias WorkspaceWireOutboundSink =
    WorkspaceOutboundFrameSink<WorkspaceEncodedSseFrame, PersonalAggregateReplacements, WorkspaceEncodedSseFrame>

/**
 * One real, canonically encoded G168 SSE wire frame (`event: snapshot\ndata: <BusinessJson>\n\n`)
 * paired with its exact UTF-8 byte length ([encodedBytes]) measured via [BusinessSse.frame] and
 * [BusinessUtf8.byteCount] without estimation or truncation (§4.2, §4.3).
 *
 * Carries both the strongly-typed [wireFrame] (for standard `Flow<WorkspaceFrame>` SSE streaming
 * via `CloudBusinessRoutes.stream`) and the exact framed [sseText] / [toUtf8Bytes] payload whose
 * exact UTF-8 length governs baseline chunking (`512 KiB`), replay ring retention (`2 MiB` /
 * `32 MiB`), downstream send-queue accounting (`512 KiB`), and the S-budget frame limit (`16 MiB`).
 */
internal data class WorkspaceEncodedSseFrame(
    val wireFrame: WorkspaceFrame,
    val sseText: String,
    val encodedBytes: Int,
    val event: BusinessSseEvent = BusinessSseEvent.Snapshot,
) {
    init {
        require(event == BusinessSseEvent.Snapshot) {
            "G168 WorkspaceEncodedSseFrame requires BusinessSseEvent.Snapshot, got $event."
        }
        require(encodedBytes > 0) {
            "WorkspaceEncodedSseFrame.encodedBytes must be positive, got $encodedBytes."
        }
        require(sseText.startsWith("event: ${event.wireName}\ndata: ") && sseText.endsWith("\n\n")) {
            "WorkspaceEncodedSseFrame.sseText must be a complete BusinessSse Snapshot frame."
        }
    }

    val owner: ProjectionOwner
        get() = wireFrame.owner

    /** Returns whether this encoded SSE frame fits within [maxBytes] (defaults to S-budget `16 MiB`). */
    fun withinSseFrameLimit(maxBytes: Int = DefaultWorkspaceMaxSseFrameBytes): Boolean {
        require(maxBytes in 1..DefaultWorkspaceMaxSseFrameBytes) {
            "maxBytes must be in 1..$DefaultWorkspaceMaxSseFrameBytes, got $maxBytes."
        }
        return encodedBytes <= maxBytes
    }

    /** Exact UTF-8 bytes written on the SSE transport (`size == encodedBytes`). */
    fun toUtf8Bytes(): ByteArray = sseText.encodeToByteArray()
}

/**
 * Fail-closed rejection reason raised before an illegal, mismatched, or over-budget frame can be
 * forwarded out of a G168 subscription exit (§4.2, §4.3).
 */
internal sealed interface WorkspaceEncodedEmissionRejection {
    /** Incoming outbound frame violated §4.3 G168 handshake, identity, or cursor/watermark continuity rules. */
    data class HandshakeViolation(
        val violation: WorkspaceFrameHandshakeViolation,
        val hasCommittedFirstBusinessFrame: Boolean,
    ) : WorkspaceEncodedEmissionRejection

    /** Encoded SSE frame exceeded the configured S-budget single-frame limit (never truncated). */
    data class FrameExceedsSseLimit(
        val frame: WorkspaceFrame,
        val encodedBytes: Int,
        val maxFrameBytes: Int,
        val hasCommittedFirstBusinessFrame: Boolean,
    ) : WorkspaceEncodedEmissionRejection

    /** Pre-encoded frame wrapper disagreed with its canonical envelope or accounted byte length. */
    data class EncodedPayloadMismatch(
        val detail: String,
        val hasCommittedFirstBusinessFrame: Boolean,
    ) : WorkspaceEncodedEmissionRejection
}

/**
 * Fail-closed exception raised by [WorkspaceGuardedOutboundSink] strictly before emitting an
 * illegal first frame, an out-of-order/discontinuous frame, a payload mismatch, or an oversized
 * frame (§4.2, §4.3).
 */
internal class WorkspaceEncodedOutboundExitException(
    val rejection: WorkspaceEncodedEmissionRejection,
) : IllegalStateException(formatEmissionRejection(rejection))

/**
 * Narrow per-subscriber G168 exit port invoked strictly after real-byte limit checking and §4.3
 * handshake/continuity validation have accepted the frame (§4.2, §4.3).
 */
internal interface WorkspaceEncodedSubscriptionOutlet {
    /** Delivers one verified, budget-compliant, handshake-legal G168 SSE frame in strict order. */
    suspend fun emitFrame(frame: WorkspaceEncodedSseFrame)

    /**
     * Invoked when THIS subscriber's continuity is revoked (e.g. slow downstream queue overflow);
     * never fabricates a wire frame and never affects other subscribers.
     */
    suspend fun onContinuityRevoked(
        reason: WorkspaceDownstreamRevocationReason,
        lastDeliveredCursor: ObservationCursor?,
        hasCommittedFirstBusinessFrame: Boolean,
    )
}

/**
 * Guarded [WorkspaceWireOutboundSink] connecting `WorkspaceObservationRuntime` /
 * `WorkspaceSubscriptionService` directly to a G168 subscription exit ([WorkspaceEncodedSubscriptionOutlet])
 * (§4.2, §4.3, U14).
 *
 * Enforces on every outbound frame BEFORE invoking [outlet]:
 * 1. Exact envelope & real-byte parity between `WorkspaceOutboundFrame` metadata and [WorkspaceEncodedSseFrame];
 * 2. Hard S-budget single-frame UTF-8 byte ceiling (`<= maxFrameBytes`, default `16 MiB`, zero truncation);
 * 3. Full §4.3 handshake, owner-identity, chunk-order, `Ready(resumed)`, cursor-continuity, and
 *    `oldH == confirmedWatermark` verification via [advanceWorkspaceHandshake] — making it impossible
 *    to emit an illegal first frame or commit keepalive before the first valid business frame;
 * 4. Stream-end validation via [verifyCleanEndOfStream] (rejecting zero-frame EOF and incomplete
 *    handshakes prior to `Streaming`).
 */
internal class WorkspaceGuardedOutboundSink(
    val owner: ProjectionOwner,
    initialHandshakeState: WorkspaceFrameHandshakeState,
    private val outlet: WorkspaceEncodedSubscriptionOutlet,
    private val maxFrameBytes: Int = DefaultWorkspaceMaxSseFrameBytes,
) : WorkspaceWireOutboundSink {
    init {
        require(initialHandshakeState.owner == owner) {
            "WorkspaceGuardedOutboundSink owner ($owner) must match initialHandshakeState.owner (${initialHandshakeState.owner})."
        }
        require(maxFrameBytes in 1..DefaultWorkspaceMaxSseFrameBytes) {
            "WorkspaceGuardedOutboundSink.maxFrameBytes must be in 1..$DefaultWorkspaceMaxSseFrameBytes, got $maxFrameBytes."
        }
    }

    private val stateLock: Any = Any()
    private var currentHandshake: WorkspaceFrameHandshakeState = initialHandshakeState
    private var framesEmitted: Long = 0L
    private var bytesEmitted: Long = 0L
    private var revokedReason: WorkspaceDownstreamRevocationReason? = null
    private var revokedLastCursor: ObservationCursor? = null

    /** Latest verified §4.3 handshake & continuity state (reflects strictly frames already accepted by [outlet]). */
    val handshakeState: WorkspaceFrameHandshakeState
        get() = synchronized(stateLock) { currentHandshake }

    /** True strictly after the first valid business frame has been emitted to [outlet] (HTTP 200 & keepalive gate, §4.3). */
    val hasCommittedFirstBusinessFrame: Boolean
        get() = synchronized(stateLock) { currentHandshake.hasCommittedFirstBusinessFrame }

    /** Keepalive is strictly forbidden before the first valid business frame is committed (§4.3). */
    val canEmitKeepalive: Boolean
        get() = hasCommittedFirstBusinessFrame

    val emittedFrameCount: Long
        get() = synchronized(stateLock) { framesEmitted }

    val emittedEncodedBytes: Long
        get() = synchronized(stateLock) { bytesEmitted }

    val continuityRevocationReason: WorkspaceDownstreamRevocationReason?
        get() = synchronized(stateLock) { revokedReason }

    val lastRevokedCursor: ObservationCursor?
        get() = synchronized(stateLock) { revokedLastCursor }

    /** Verifies clean G168 stream termination: rejects zero-frame EOF and incomplete handshakes (§4.3). */
    fun verifyCleanEndOfStream(): WorkspaceFrameHandshakeEndResult =
        verifyWorkspaceStreamEnd(handshakeState)

    override suspend fun emit(frame: WorkspaceWireOutboundFrame) {
        when (frame) {
            is WorkspaceOutboundFrame.Baseline -> emitVerifiedFrame(
                encoded = verifyBaselineOutboundEnvelope(frame),
            )

            is WorkspaceOutboundFrame.Delta -> emitVerifiedFrame(
                encoded = verifyDeltaOutboundEnvelope(frame),
            )

            is WorkspaceOutboundFrame.ContinuityRevoked -> {
                val committed = synchronized(stateLock) {
                    revokedReason = frame.reason
                    revokedLastCursor = frame.lastDeliveredCursor
                    currentHandshake.hasCommittedFirstBusinessFrame
                }
                outlet.onContinuityRevoked(
                    reason = frame.reason,
                    lastDeliveredCursor = frame.lastDeliveredCursor,
                    hasCommittedFirstBusinessFrame = committed,
                )
            }
        }
    }

    private suspend fun emitVerifiedFrame(encoded: WorkspaceEncodedSseFrame) {
        val nextState = synchronized(stateLock) {
            val committed = currentHandshake.hasCommittedFirstBusinessFrame
            if (encoded.encodedBytes > maxFrameBytes) {
                throw WorkspaceEncodedOutboundExitException(
                    WorkspaceEncodedEmissionRejection.FrameExceedsSseLimit(
                        frame = encoded.wireFrame,
                        encodedBytes = encoded.encodedBytes,
                        maxFrameBytes = maxFrameBytes,
                        hasCommittedFirstBusinessFrame = committed,
                    ),
                )
            }
            when (val step = advanceWorkspaceHandshake(currentHandshake, encoded.wireFrame)) {
                is WorkspaceFrameHandshakeStepResult.Rejected ->
                    throw WorkspaceEncodedOutboundExitException(
                        WorkspaceEncodedEmissionRejection.HandshakeViolation(
                            violation = step.violation,
                            hasCommittedFirstBusinessFrame = committed,
                        ),
                    )

                is WorkspaceFrameHandshakeStepResult.Accepted -> step.nextState
            }
        }
        outlet.emitFrame(encoded)
        synchronized(stateLock) {
            currentHandshake = nextState
            framesEmitted += 1L
            bytesEmitted += encoded.encodedBytes.toLong()
        }
    }

    private fun verifyBaselineOutboundEnvelope(
        outbound: WorkspaceOutboundFrame.Baseline<WorkspaceEncodedSseFrame>,
    ): WorkspaceEncodedSseFrame {
        val encoded = outbound.encodedFrame.encoded
        val committed = hasCommittedFirstBusinessFrame
        if (outbound.encodedFrame.encodedBytes != encoded.encodedBytes) {
            throw WorkspaceEncodedOutboundExitException(
                WorkspaceEncodedEmissionRejection.EncodedPayloadMismatch(
                    detail = "Baseline encodedBytes (${outbound.encodedFrame.encodedBytes}) != " +
                        "WorkspaceEncodedSseFrame.encodedBytes (${encoded.encodedBytes}).",
                    hasCommittedFirstBusinessFrame = committed,
                ),
            )
        }
        val expectedWire = WorkspaceFrameEncoding.toWireBaselineFrame(outbound.encodedFrame.frame)
        if (encoded.wireFrame != expectedWire) {
            throw WorkspaceEncodedOutboundExitException(
                WorkspaceEncodedEmissionRejection.EncodedPayloadMismatch(
                    detail = "Encoded baseline wireFrame disagrees with WorkspaceBaselineFrame.${outbound.encodedFrame.frame.kind}.",
                    hasCommittedFirstBusinessFrame = committed,
                ),
            )
        }
        return encoded
    }

    private fun verifyDeltaOutboundEnvelope(
        outbound: WorkspaceOutboundFrame.Delta<PersonalAggregateReplacements, WorkspaceEncodedSseFrame>,
    ): WorkspaceEncodedSseFrame {
        val entry = outbound.entry
        val encoded = entry.encodedFrame
        val committed = hasCommittedFirstBusinessFrame
        if (entry.encodedBytes != encoded.encodedBytes.toLong()) {
            throw WorkspaceEncodedOutboundExitException(
                WorkspaceEncodedEmissionRejection.EncodedPayloadMismatch(
                    detail = "Replay entry encodedBytes (${entry.encodedBytes}) != " +
                        "WorkspaceEncodedSseFrame.encodedBytes (${encoded.encodedBytes}).",
                    hasCommittedFirstBusinessFrame = committed,
                ),
            )
        }
        val delta = encoded.wireFrame as? WorkspaceFrame.Delta
            ?: throw WorkspaceEncodedOutboundExitException(
                WorkspaceEncodedEmissionRejection.EncodedPayloadMismatch(
                    detail = "Replay entry encodedFrame must carry WorkspaceFrame.Delta, got ${encoded.wireFrame::class.simpleName}.",
                    hasCommittedFirstBusinessFrame = committed,
                ),
            )
        val expectedPrev = entry.previousCursor.toObservationCursor()
        val expectedCur = entry.cursor.toObservationCursor()
        if (delta.owner != entry.owner ||
            delta.previousCursor != expectedPrev ||
            delta.cursor != expectedCur ||
            delta.watermarkRange != entry.watermarkRange ||
            delta.liveBaselineMode != entry.delta.baselineMode
        ) {
            throw WorkspaceEncodedOutboundExitException(
                WorkspaceEncodedEmissionRejection.EncodedPayloadMismatch(
                    detail = "Encoded WorkspaceFrame.Delta envelope disagrees with CanonicalWorkspaceReplayEntry at $expectedCur.",
                    hasCommittedFirstBusinessFrame = committed,
                ),
            )
        }
        return encoded
    }
}

/**
 * Concrete U14 G168 encoder bridging Cloud U12 (`WorkspaceBaselineFrameEncoder`,
 * `WorkspaceDeltaEncoder<PersonalAggregateReplacements, WorkspaceEncodedSseFrame>`) and U13
 * (`PersonalAggregateReplacements`) onto strongly-typed [WorkspaceFrame] DTOs framed via
 * [BusinessSse.frame] + `BusinessJson` with exact UTF-8 byte accounting (§3.3, §4.1–§4.3, U14).
 *
 * Invariants:
 * - Computes exact real UTF-8 byte lengths of the full SSE frame (`event: snapshot\ndata: <json>\n\n`)
 *   via [BusinessSse.frame] and [BusinessUtf8.byteCount] — never estimates bytes and never truncates
 *   frames or omits pre-fold intermediate scopes, deletions, watermarks, or recovery markers.
 * - Returns real `encodedBytes` to `WorkspaceBaselinePlanner` (for exact `512 KiB` chunk sizing and
 *   `16 MiB` control-frame checks) and `OwnerWorkspaceReplayRing` (for exact `2 MiB` / `32 MiB` ring
 *   accounting and fail-closed `ResyncRequired(DeltaBudgetExceeded)` without cursor advancement).
 * - Sorts every collection deterministically so canonical ring entries have reproducible wire bytes.
 * - Does not register RPC routes, alter factories, modify subscription lifecycles, or alter auth.
 */
internal object WorkspaceFrameEncoding {
    /** Concrete [WorkspaceBaselineFrameEncoder] producing real-byte-measured [WorkspaceEncodedSseFrame]s. */
    val baselineEncoder: WorkspaceWireBaselineEncoder = WorkspaceBaselineFrameEncoder { frame ->
        val wireFrame = toWireBaselineFrame(frame)
        val encoded = encodeWireFrame(wireFrame)
        WorkspaceEncodedBaselineFrame(
            frame = frame,
            encoded = encoded,
            encodedBytes = encoded.encodedBytes,
        )
    }

    /** Concrete [WorkspaceDeltaEncoder] for `PersonalAggregateReplacements` producing real-byte-measured [WorkspaceEncodedSseFrame]s. */
    val deltaEncoder: WorkspaceWireDeltaEncoder = WorkspaceDeltaEncoder { canonical ->
        val wireDelta = toWireDeltaFrame(canonical)
        val encoded = encodeWireFrame(wireDelta)
        EncodedWorkspaceDeltaFrame(
            frame = encoded,
            encodedBytes = encoded.encodedBytes.toLong(),
        )
    }

    /**
     * Encodes one strongly-typed [WorkspaceFrame] using `BusinessSse.frame(BusinessSseEvent.Snapshot, ...)`
     * (`BusinessJson`) and measures its exact UTF-8 wire byte count via [BusinessUtf8.byteCount].
     */
    fun encodeWireFrame(wireFrame: WorkspaceFrame): WorkspaceEncodedSseFrame {
        val sseText = BusinessSse.frame(
            event = BusinessSseEvent.Snapshot,
            serializer = WorkspaceFrame.serializer(),
            value = wireFrame,
        )
        val exactBytes = BusinessUtf8.byteCount(sseText)
        require(exactBytes > 0u && exactBytes <= Int.MAX_VALUE.toUInt()) {
            "Encoded WorkspaceFrame UTF-8 size ($exactBytes) is outside valid positive Int bounds."
        }
        return WorkspaceEncodedSseFrame(
            wireFrame = wireFrame,
            sseText = sseText,
            encodedBytes = exactBytes.toInt(),
            event = BusinessSseEvent.Snapshot,
        )
    }

    /**
     * Adapts one validated G168 [WorkspaceSubscribeRequest] (`cursor?` only) to
     * `WorkspaceSubscriptionService`'s [WorkspaceRequestedCursor] without adding owner parameters.
     */
    fun toRequestedCursor(request: WorkspaceSubscribeRequest): WorkspaceRequestedCursor {
        val cursor = request.cursor ?: return WorkspaceRequestedCursor.None
        require(isValidWorkspaceCursor(cursor)) {
            "WorkspaceSubscribeRequest.cursor is malformed: $cursor."
        }
        return WorkspaceRequestedCursor.Raw(
            streamId = cursor.streamId,
            offset = cursor.offset,
        )
    }

    /**
     * Builds a guarded [WorkspaceGuardedOutboundSink] ready for direct handoff to
     * `WorkspaceObservationRuntime.runSubscription` / `WorkspaceSubscriptionService.runSubscription`
     * for one authenticated [owner] and [request].
     */
    fun createOutboundSink(
        owner: ProjectionOwner,
        request: WorkspaceSubscribeRequest,
        outlet: WorkspaceEncodedSubscriptionOutlet,
        lastConfirmedWatermark: AgentWatermark? = null,
        maxFrameBytes: Int = DefaultWorkspaceMaxSseFrameBytes,
        maxActiveEntries: Int? = null,
    ): WorkspaceGuardedOutboundSink {
        val initialState = when (val cursor = request.cursor) {
            null -> WorkspaceFrameHandshakeState.forFreshSubscribe(
                owner = owner,
                maxActiveEntries = maxActiveEntries,
            )

            else -> WorkspaceFrameHandshakeState.forResumeSubscribe(
                owner = owner,
                requestCursor = cursor,
                lastConfirmedWatermark = lastConfirmedWatermark,
                maxActiveEntries = maxActiveEntries,
            )
        }
        return WorkspaceGuardedOutboundSink(
            owner = owner,
            initialHandshakeState = initialState,
            outlet = outlet,
            maxFrameBytes = maxFrameBytes,
        )
    }

    /**
     * Convenience adapter building a guarded [WorkspaceGuardedOutboundSink] that forwards verified
     * [WorkspaceFrame] values directly (for example into `CloudBusinessRoutes.stream`'s `Flow<WorkspaceFrame>`
     * collector) while preserving exact real-byte limits, §4.3 handshake gating, and continuity revocation.
     */
    fun createWireFrameSink(
        owner: ProjectionOwner,
        request: WorkspaceSubscribeRequest,
        onFrame: suspend (WorkspaceFrame) -> Unit,
        onContinuityRevoked: suspend (
            reason: WorkspaceDownstreamRevocationReason,
            lastDeliveredCursor: ObservationCursor?,
            hasCommittedFirstBusinessFrame: Boolean,
        ) -> Unit = { _, _, _ -> },
        lastConfirmedWatermark: AgentWatermark? = null,
        maxFrameBytes: Int = DefaultWorkspaceMaxSseFrameBytes,
        maxActiveEntries: Int? = null,
    ): WorkspaceGuardedOutboundSink = createOutboundSink(
        owner = owner,
        request = request,
        outlet = object : WorkspaceEncodedSubscriptionOutlet {
            override suspend fun emitFrame(frame: WorkspaceEncodedSseFrame) {
                onFrame(frame.wireFrame)
            }

            override suspend fun onContinuityRevoked(
                reason: WorkspaceDownstreamRevocationReason,
                lastDeliveredCursor: ObservationCursor?,
                hasCommittedFirstBusinessFrame: Boolean,
            ) {
                onContinuityRevoked(reason, lastDeliveredCursor, hasCommittedFirstBusinessFrame)
            }
        },
        lastConfirmedWatermark = lastConfirmedWatermark,
        maxFrameBytes = maxFrameBytes,
        maxActiveEntries = maxActiveEntries,
    )

    /** Lossless, deterministic 1-to-1 conversion from internal [WorkspaceBaselineFrame] to [WorkspaceFrame]. */
    fun toWireBaselineFrame(frame: WorkspaceBaselineFrame): WorkspaceFrame = when (frame) {
        is WorkspaceBaselineFrame.Resync -> WorkspaceFrame.Resync(
            owner = frame.owner,
            reason = frame.reason,
        )

        is WorkspaceBaselineFrame.SnapshotBegin -> WorkspaceFrame.SnapshotBegin(
            owner = frame.owner,
            snapshotId = frame.snapshotId,
            baseCursor = frame.baseCursor.toObservationCursor(),
            watermark = frame.watermark,
            liveBaselineMode = frame.liveBaselineMode,
            recoveryMarkers = frame.recoveryFlags.toWireRecoveryMarkers(),
        )

        is WorkspaceBaselineFrame.SnapshotChunk -> WorkspaceFrame.SnapshotChunk(
            owner = frame.owner,
            snapshotId = frame.snapshotId,
            index = frame.index,
            activeEntries = frame.activeEntries.map { entry -> entry.toWireActiveEntry() },
        )

        is WorkspaceBaselineFrame.SnapshotEnd -> WorkspaceFrame.SnapshotEnd(
            owner = frame.owner,
            snapshotId = frame.snapshotId,
            baseCursor = frame.baseCursor.toObservationCursor(),
            watermark = frame.watermark,
            chunkCount = frame.chunkCount,
            activeEntryCount = frame.activeEntryCount,
        )

        is WorkspaceBaselineFrame.Ready -> WorkspaceFrame.Ready(
            owner = frame.owner,
            cursor = frame.cursor.toObservationCursor(),
            resumed = frame.resumed,
        )
    }

    /**
     * Lossless, deterministic 1-to-1 conversion from [CanonicalWorkspaceDelta] over U13
     * [PersonalAggregateReplacements] to [WorkspaceFrame.Delta], preserving every pre-fold
     * intermediate scope, deletion, aligned `AgentRead`, live transition, unconfirmed recovery
     * marker, watermark range, and orthogonal ACP resource invalidation (§2.6, §3.3, §4.2, §5.2).
     */
    fun toWireDeltaFrame(
        canonical: CanonicalWorkspaceDelta<PersonalAggregateReplacements>,
    ): WorkspaceFrame.Delta {
        val owner = canonical.owner
        val previousCursor = canonical.previousCursor.toObservationCursor()
        val cursor = canonical.cursor.toObservationCursor()
        val oldH = canonical.watermarkRange.oldWatermark
        val newH = canonical.watermarkRange.newWatermark

        return when (val payload = canonical.payload) {
            is CanonicalWorkspaceDeltaPayload.ResourceInvalidation -> {
                val invalidation = payload.invalidation
                require(invalidation.owner == owner) {
                    "AcpResourceInvalidation owner (${invalidation.owner}) must match canonical owner ($owner)."
                }
                require(canonical.baselineMode == LiveBaselineMode.Merge && !canonical.watermarkRange.hasDurableChanges) {
                    "ResourceInvalidation delta requires LiveBaselineMode.Merge and unchanged personal watermark."
                }
                WorkspaceFrame.Delta(
                    owner = owner,
                    previousCursor = previousCursor,
                    cursor = cursor,
                    oldH = oldH,
                    newH = newH,
                    liveBaselineMode = LiveBaselineMode.Merge,
                    resourceInvalidations = listOf(
                        WorkspaceResourceInvalidation(
                            resourceKind = invalidation.resourceKind,
                            previousWatermark = invalidation.previousWatermark,
                            currentWatermark = invalidation.currentWatermark,
                        ),
                    ),
                )
            }

            is CanonicalWorkspaceDeltaPayload.Personal -> when (val delta = payload.delta) {
                is JointWorkspaceDelta.PureLive -> {
                    require(delta.owner == owner) {
                        "PureLive delta owner (${delta.owner}) must match canonical owner ($owner)."
                    }
                    require(delta.watermark == oldH && oldH == newH && canonical.baselineMode == LiveBaselineMode.Merge) {
                        "PureLive delta requires LiveBaselineMode.Merge and oldH == newH == delta.watermark."
                    }
                    WorkspaceFrame.Delta(
                        owner = owner,
                        previousCursor = previousCursor,
                        cursor = cursor,
                        oldH = oldH,
                        newH = newH,
                        liveBaselineMode = LiveBaselineMode.Merge,
                        liveChanges = listOf(
                            WorkspaceLiveChange(
                                identity = delta.current.identity,
                                state = delta.current.state,
                            ),
                        ),
                        unconfirmedTurnAgentIds = delta.unconfirmedTurnAgentIds.sortedBy { it.value },
                    )
                }

                is JointWorkspaceDelta.Aligned -> mapAlignedPersonalDelta(
                    owner = owner,
                    previousCursor = previousCursor,
                    cursor = cursor,
                    canonical = canonical,
                    delta = delta,
                )
            }
        }
    }

    /**
     * Lossless, deterministically ordered 1-to-1 conversion from U13 [PersonalAggregateReplacements]
     * to `BusinessJson`-compatible [WorkspaceDurableAggregateReplacements], preserving all pre-fold
     * intermediate scopes and monotonic hot-path markers without truncation (§2.6, §5.2).
     */
    fun toWireAggregateReplacements(
        replacements: PersonalAggregateReplacements,
    ): WorkspaceDurableAggregateReplacements {
        val roots = replacements.roots
        val children = replacements.children
        val schedules = replacements.schedules

        val tasks = roots.tasksByKey.entries
            .sortedWith(TasksAggregateKeyComparator)
            .map { (key, counts) ->
                WorkspaceTasksAggregateReplacement(key = key, counts = counts)
            }
        val sessionGroups = roots.sessionGroupsByKey.entries
            .sortedWith(SessionGroupKeyEntryComparator)
            .map { (key, aggregate) ->
                WorkspaceSessionGroupAggregateReplacement(key = key, aggregate = aggregate)
            }
        val monotonicSessionGroupKeys = roots.monotonicSessionGroupKeys
            .sortedWith(SessionGroupAggregateKeyComparator)
        val environmentSessions = roots.environmentSessionsByKey.entries
            .sortedWith(EnvironmentSessionKeyEntryComparator)
            .map { (key, aggregate) ->
                WorkspaceEnvironmentSessionAggregateReplacement(
                    key = key.toWireKey(),
                    aggregate = aggregate,
                )
            }
        val monotonicEnvironmentKeys = roots.monotonicEnvironmentKeys
            .sortedWith(EnvironmentSessionKeyComparator)
            .map { key -> key.toWireKey() }
        val subagentParents = children.byParentAgentId.entries
            .sortedBy { it.key.value }
            .map { (parentAgentId, replacement) ->
                when (replacement) {
                    is ChildDurableParentReplacement.Present -> WorkspaceSubagentParentReplacement.Present(
                        parentAgentId = parentAgentId,
                        aggregate = replacement.aggregate,
                    )

                    ChildDurableParentReplacement.ParentRemoved -> WorkspaceSubagentParentReplacement.ParentRemoved(
                        parentAgentId = parentAgentId,
                    )
                }
            }
        val scheduleRoots = schedules.roots.entries
            .sortedBy { it.key.value }
            .map { (rootId, replacement) ->
                require(replacement.rootAgentId == rootId) {
                    "Schedule root replacement key ($rootId) must match replacement.rootAgentId (${replacement.rootAgentId})."
                }
                when (replacement) {
                    is ScheduleRootAggregateReplacement.Scheduled -> WorkspaceScheduleRootReplacement.Scheduled(
                        aggregate = replacement.aggregate,
                        rootState = replacement.rootState.toWireState(),
                    )

                    is ScheduleRootAggregateReplacement.Cleared -> WorkspaceScheduleRootReplacement.Cleared(
                        rootAgentId = replacement.rootAgentId,
                        rootState = replacement.rootState.toWireState(),
                    )

                    is ScheduleRootAggregateReplacement.Absent -> WorkspaceScheduleRootReplacement.Absent(
                        rootAgentId = replacement.rootAgentId,
                    )
                }
            }
        val scheduleEnvironments = schedules.environments.entries
            .sortedBy { it.key }
            .map { (environmentId, aggregate) ->
                WorkspaceScheduleEnvironmentReplacement(
                    environmentId = environmentId,
                    aggregate = aggregate,
                )
            }

        val wire = WorkspaceDurableAggregateReplacements(
            tasks = tasks,
            sessionGroups = sessionGroups,
            monotonicSessionGroupKeys = monotonicSessionGroupKeys,
            environmentSessions = environmentSessions,
            monotonicEnvironmentKeys = monotonicEnvironmentKeys,
            subagentParents = subagentParents,
            scheduleRoots = scheduleRoots,
            scheduleEnvironments = scheduleEnvironments,
        )
        verifyIntermediateScopePreservation(
            replacements = replacements,
            wire = wire,
        )
        return wire
    }
}

private fun mapAlignedPersonalDelta(
    owner: ProjectionOwner,
    previousCursor: ObservationCursor,
    cursor: ObservationCursor,
    canonical: CanonicalWorkspaceDelta<PersonalAggregateReplacements>,
    delta: JointWorkspaceDelta.Aligned<PersonalAggregateReplacements>,
): WorkspaceFrame.Delta {
    val folded = delta.folded
    val aggregates = delta.durableAggregates
    require(delta.owner == owner && folded.owner == owner && aggregates.owner == owner) {
        "Aligned personal delta owner mismatch: canonical=$owner, delta=${delta.owner}, folded=${folded.owner}, aggregates=${aggregates.owner}."
    }
    require(delta.range == canonical.watermarkRange && aggregates.range == canonical.watermarkRange) {
        "Aligned personal delta watermark range mismatch: canonical=${canonical.watermarkRange}, delta=${delta.range}, aggregates=${aggregates.range}."
    }
    require(aggregates.affectedScopes == folded.affectedScopes) {
        "Aligned personal delta durableAggregates.affectedScopes disagrees with folded.affectedScopes."
    }
    if (!canonical.watermarkRange.hasDurableChanges) {
        require(folded.isEmpty && aggregates.isEmpty) {
            "Aligned personal delta with unchanged watermark (oldH == newH) cannot carry durable changes or durable aggregates."
        }
    }

    val agentChanges = folded.agentChanges.entries
        .sortedBy { it.key.value }
        .map { (agentId, change) ->
            require(change.identity.agentId == agentId && change.identity.owner == owner) {
                "Aligned delta agentChanges key ($agentId) / owner disagrees with ${change.identity}."
            }
            change
        }
    val treeRemovals = folded.treeRemovals.entries
        .sortedBy { it.key.value }
        .map { (rootAgentId, removal) ->
            require(removal.rootAgentId == rootAgentId && removal.owner == owner) {
                "Aligned delta treeRemovals key ($rootAgentId) / owner disagrees with $removal."
            }
            removal
        }
    val alignedAgents = delta.alignedAgents.entries
        .sortedBy { it.key.value }
        .map { (agentId, read) ->
            require(read.identity.agentId == agentId && read.identity.owner == owner) {
                "Aligned delta alignedAgents key ($agentId) / owner disagrees with ${read.identity}."
            }
            read
        }
    val liveChanges = delta.liveChanges.entries
        .sortedBy { it.key.value }
        .map { (agentId, identified) ->
            require(identified.identity.agentId == agentId && identified.identity.owner == owner) {
                "Aligned delta liveChanges key ($agentId) / owner disagrees with ${identified.identity}."
            }
            WorkspaceLiveChange(
                identity = identified.identity,
                state = identified.state,
            )
        }
    val scheduleChanges = folded.scheduleChanges.entries
        .sortedBy { it.key }
        .map { (scheduleId, change) ->
            require(change.identity.scheduleId == scheduleId && change.identity.owner == owner) {
                "Aligned delta scheduleChanges key ($scheduleId) / owner disagrees with ${change.identity}."
            }
            change
        }
    val wireAggregates = WorkspaceFrameEncoding.toWireAggregateReplacements(aggregates)

    return WorkspaceFrame.Delta(
        owner = owner,
        previousCursor = previousCursor,
        cursor = cursor,
        oldH = canonical.watermarkRange.oldWatermark,
        newH = canonical.watermarkRange.newWatermark,
        liveBaselineMode = canonical.baselineMode,
        agentChanges = agentChanges,
        treeRemovals = treeRemovals,
        alignedAgents = alignedAgents,
        liveChanges = liveChanges,
        unconfirmedTurnAgentIds = delta.unconfirmedTurnAgentIds.sortedBy { it.value },
        scheduleChanges = scheduleChanges,
        durableAggregateReplacements = wireAggregates,
        resourceInvalidations = emptyList(),
    )
}

private fun verifyIntermediateScopePreservation(
    replacements: PersonalAggregateReplacements,
    wire: WorkspaceDurableAggregateReplacements,
) {
    val scopes = replacements.affectedScopes
    require(wire.affectedTasksKeys == scopes.tasksKeys) {
        "Encoded WorkspaceDurableAggregateReplacements dropped or altered affectedTasksKeys."
    }
    require(wire.affectedSessionGroupKeys == scopes.sessionGroupKeys) {
        "Encoded WorkspaceDurableAggregateReplacements dropped or altered affectedSessionGroupKeys."
    }
    require(wire.affectedSessionEnvironmentIds == scopes.environmentIds) {
        "Encoded WorkspaceDurableAggregateReplacements dropped or altered affectedSessionEnvironmentIds."
    }
    require(wire.affectedSubagentParentIds == scopes.subagentParentIds) {
        "Encoded WorkspaceDurableAggregateReplacements dropped or altered affectedSubagentParentIds."
    }
    require(wire.affectedScheduleRootIds == scopes.scheduleRootIds) {
        "Encoded WorkspaceDurableAggregateReplacements dropped or altered affectedScheduleRootIds."
    }
    require(scopes.scheduleEnvironmentIds.all { it in wire.affectedScheduleEnvironmentIds }) {
        "Encoded WorkspaceDurableAggregateReplacements dropped one or more affectedScheduleEnvironmentIds."
    }
}

private fun WorkspaceBaselineLivePauseKind.toWireLivePauseKind(): WorkspaceLivePauseKind = when (this) {
    WorkspaceBaselineLivePauseKind.GateClosed -> WorkspaceLivePauseKind.GateClosed
    WorkspaceBaselineLivePauseKind.AwaitingCompleteDiscovery -> WorkspaceLivePauseKind.AwaitingCompleteDiscovery
    WorkspaceBaselineLivePauseKind.CircuitBreakerOpen -> WorkspaceLivePauseKind.CircuitBreakerOpen
}

private fun WorkspaceBaselineRecoveryFlags.toWireRecoveryMarkers(): WorkspaceRecoveryMarkers =
    WorkspaceRecoveryMarkers(
        unconfirmedTurnAgentIds = unconfirmedTurnAgentIds.sortedBy { it.value },
        liveObservationPaused = liveObservationPaused,
        livePauseKind = livePauseKind?.toWireLivePauseKind(),
    )

private fun WorkspaceBaselineActiveEntry.toWireActiveEntry(): WorkspaceActiveAgentEntry =
    WorkspaceActiveAgentEntry(
        durable = durable,
        live = live,
        committedTurnClock = committedTurnClock,
    )

private fun EnvironmentSessionAggregateKey.toWireKey(): WorkspaceEnvironmentSessionKey =
    WorkspaceEnvironmentSessionKey(
        environmentId = environmentId,
        filter = filter,
    )

private fun ScheduleRootDurableState.toWireState(): WorkspaceScheduleRootDurableState =
    WorkspaceScheduleRootDurableState(
        rootAgentId = rootAgentId,
        environmentId = environmentId,
        lifecycleKind = lifecycleKind,
        durableVersion = durableVersion,
        durablePhase = durablePhase,
        hasPendingAsk = hasPendingAsk,
        updatedAt = updatedAt,
    )

private fun formatEmissionRejection(rejection: WorkspaceEncodedEmissionRejection): String = when (rejection) {
    is WorkspaceEncodedEmissionRejection.HandshakeViolation ->
        "G168 outbound frame rejected by handshake/continuity guard " +
            "(committedFirst=${rejection.hasCommittedFirstBusinessFrame}): ${rejection.violation}"

    is WorkspaceEncodedEmissionRejection.FrameExceedsSseLimit ->
        "G168 outbound frame ${rejection.frame::class.simpleName} encoded size (${rejection.encodedBytes} B) " +
            "exceeds S-budget limit (${rejection.maxFrameBytes} B, committedFirst=${rejection.hasCommittedFirstBusinessFrame})."

    is WorkspaceEncodedEmissionRejection.EncodedPayloadMismatch ->
        "G168 outbound frame payload mismatch (committedFirst=${rejection.hasCommittedFirstBusinessFrame}): ${rejection.detail}"
}

private val TasksAggregateKeyComparator: Comparator<Map.Entry<TasksAggregateKey, *>> =
    compareBy<Map.Entry<TasksAggregateKey, *>>(
        { it.key.environmentId },
        { it.key.lifecycleKind.ordinal },
        { it.key.bucket.ordinal },
    )

private val SessionGroupAggregateKeyComparator: Comparator<SessionGroupAggregateKey> =
    compareBy<SessionGroupAggregateKey>(
        { it.cwd.environmentId },
        { it.cwd.path },
        { it.lifecycleKind.ordinal },
    )

private val SessionGroupKeyEntryComparator: Comparator<Map.Entry<SessionGroupAggregateKey, *>> =
    Comparator { left, right -> SessionGroupAggregateKeyComparator.compare(left.key, right.key) }

private val EnvironmentSessionKeyComparator: Comparator<EnvironmentSessionAggregateKey> =
    compareBy<EnvironmentSessionAggregateKey>(
        { it.environmentId },
        { it.filter.includeArchived },
        { it.filter.includeScheduled },
    )

private val EnvironmentSessionKeyEntryComparator: Comparator<Map.Entry<EnvironmentSessionAggregateKey, *>> =
    Comparator { left, right -> EnvironmentSessionKeyComparator.compare(left.key, right.key) }
