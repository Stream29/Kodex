package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.mergeContextDocumentsWithStatus
import io.github.stream29.kodex.agentcontext.prefix.sources.ContextSourceScanOutcome
import io.github.stream29.kodex.agentcontext.prefix.sources.InspectedContextSourceKind
import io.github.stream29.kodex.agentcontext.prefix.sources.InspectedContextSources
import io.github.stream29.kodex.agentcontext.prefix.sources.InspectedContextSourcesCoverage
import io.github.stream29.kodex.agentcontext.prefix.sources.InspectedContextSourcesIssue
import io.github.stream29.kodex.agentcontext.prefix.sources.groupContextTargets
import io.github.stream29.kodex.agentcontext.prefix.sources.inspectAcpContextSources
import io.github.stream29.kodex.agentcontext.prefix.sources.inspectBuiltInContextSources
import io.github.stream29.kodex.agentcontext.prefix.sources.planBuiltInContextScan
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.sanitizeContextInspectionText
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.ContextWorkingDirectoryStatus
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.protectEnvironmentDiagnostic
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.rpc.contract.http.ContextSourceKind
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesCoverage
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesIssue
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesLimits
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesQuery
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val ContextSourcesSettingsCommitTypes: Set<CommitType> = setOf(CommitType.SnapshotLlmSettings)

/**
 * Seam for checking `EnvironmentAction.FilesRead` on an already-bound [EnvironmentDescriptor].
 *
 * Baseline Cloud assembly enforces non-Platform owner visibility and non-revoked status through
 * [OwnerVisibilityEnvironmentFileReadAuthorizer] until persisted RBAC environment grants merge.
 */
internal fun interface ContextSourcesEnvironmentAuthorizer {
    suspend fun isFileReadAllowed(
        caller: UserContext,
        descriptor: EnvironmentDescriptor,
        owner: ResourceOwner,
    ): Boolean
}

internal object OwnerVisibilityEnvironmentFileReadAuthorizer : ContextSourcesEnvironmentAuthorizer {
    override suspend fun isFileReadAllowed(
        caller: UserContext,
        descriptor: EnvironmentDescriptor,
        owner: ResourceOwner,
    ): Boolean {
        if (descriptor.status == EnvironmentStatus.Revoked) return false
        if (owner == ResourceOwner.Platform) return false
        return owner.isVisibleTo(caller)
    }
}

/**
 * Authorized Cloud server entrypoint for `A73 POST /api/agents/{agentId}/context-sources`.
 *
 * Security and lifecycle invariants:
 * - Outer route requires `X-Kodex-Expected-Subject`, `BusinessScope.LiveAgent`, and
 *   `requireProjectionOperator()`; this service additionally enforces live credential verification,
 *   both [AgentAction.Personal] and [AgentAction.History], and strict self-ownership (`owner == caller`).
 * - Captures agent head, revert clock, latest `Snapshot.LlmSettings`, and shared context source
 *   settings inside short read-only PG transactions released before any device I/O.
 * - Authorizes the primary workspace environment and every custom root environment with the
 *   original operator against real [ResourceOwner] and file-read eligibility; any unauthorized or
 *   revoked environment rejects the entire request with `FORBIDDEN` (never downgraded to offline).
 * - Re-verifies exact mount identity, credentials, agent permissions, ownership, display name, and
 *   live connection generation before every single-shot device call and again before publishing.
 * - Reuses shared U2a context source planning, canonical merging, built-in/ACP resolution,
 *   sanitization, and tail clipping (`ContextSourceResolution`), then persists only sanitized
 *   temporary snapshots in [ContextSourcesSnapshotStore].
 * - On every `read`, independently re-verifies credentials, agent permissions, live revert clock,
 *   runner/cwd binding, and the requested item's source environment ownership and file-read
 *   eligibility without requiring unrelated environments to remain online.
 */
internal class ContextSourcesService(
    private val database: PostgresDatabase,
    private val repository: KodexSessionRepository,
    private val sharedSettings: suspend (UserContext) -> CloudContextSources,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
    private val snapshotStore: ContextSourcesSnapshotStore,
    private val checkAdmission: () -> Unit,
    private val environmentAuthorizer: ContextSourcesEnvironmentAuthorizer = OwnerVisibilityEnvironmentFileReadAuthorizer,
) {
    suspend fun handle(
        agentId: AgentId,
        query: ContextSourcesQuery,
        runDaemon: suspend (suspend () -> RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned>) ->
        RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned>,
    ): ContextSourcesResult {
        currentCoroutineContext().ensureActive()
        checkAdmission()
        return when (query) {
            is ContextSourcesQuery.ScanCurrent -> handleScanCurrent(agentId, query, runDaemon)
            is ContextSourcesQuery.Read -> handleRead(agentId, query)
        }
    }

    private suspend fun handleScanCurrent(
        agentId: AgentId,
        query: ContextSourcesQuery.ScanCurrent,
        runDaemon: suspend (suspend () -> RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned>) ->
        RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned>,
    ): ContextSourcesResult {
        if (snapshotStore.stats().closed) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
        val caller = verifyCallerAndAgentAccess(agentId)
        val initialAgent = captureAgentContextState(agentId, expectedRevertClock = query.expectedRevertClock)
        val initialShared = readSharedContextSources(caller)

        val initialMount = requireActiveMount()
        val participatingEnvIds = collectParticipatingEnvironmentIds(
            cwdEnvironmentId = initialAgent.settings.cwd.environmentId,
            customRoots = initialShared.customRoots,
        )
        val initialBindings = LinkedHashMap<String, AuthorizedEnvironmentBinding>(participatingEnvIds.size)
        val authorizedByCanonicalEnvId = LinkedHashMap<String, AuthorizedEnvironmentBinding>(participatingEnvIds.size)
        for (rawEnvId in participatingEnvIds) {
            val bound = authorizeEnvironment(
                caller = caller,
                hub = initialMount.hub,
                rawEnvironmentId = rawEnvId,
                expectedOwner = null,
            )
            initialBindings[rawEnvId] = bound
            authorizedByCanonicalEnvId[bound.environmentId.value] = bound
        }

        val plannedTargets = buildPlannedScanTargets(
            runner = initialAgent.runner,
            cwd = initialAgent.settings.cwd,
            shared = initialShared,
        )

        var mergedDocs: List<RemoteContextDocument> = emptyList()
        var readableTargets = 0
        var workingDirectoryMissing = false
        var environmentOffline = false
        var scanTruncated = false
        var optionalSourceFailed = false
        var mergeTailDropped = false
        val expectedFinalGenerations = LinkedHashMap<String, ConnectionGeneration?>(plannedTargets.size)

        for (target in plannedTargets) {
            currentCoroutineContext().ensureActive()
            val initialEnv = initialBindings.getValue(target.rawEnvironmentId)
            val expectedGeneration = initialEnv.generation
            if (expectedGeneration == null) {
                environmentOffline = true
                expectedFinalGenerations[target.rawEnvironmentId] = null
                continue
            }

            verifyCallerAndAgentAccess(agentId, expectedCaller = caller)
            requireSameMount(initialMount)
            val preCallEnv = authorizeEnvironment(
                caller = caller,
                hub = initialMount.hub,
                rawEnvironmentId = target.rawEnvironmentId,
                expectedOwner = initialEnv.owner,
            )
            if (preCallEnv.displayName != initialEnv.displayName || preCallEnv.generation != expectedGeneration) {
                rejectBusiness(BusinessErrorCode.UNAVAILABLE)
            }

            val gateway = EnvironmentFileSystem(
                hub = initialMount.hub.channel,
                environmentId = initialEnv.environmentId,
                agentId = agentId,
            )
            val execution = runDaemon {
                gateway.scanContext(
                    operation = target.operation,
                    expectedGeneration = expectedGeneration,
                )
            }

            requireSameMount(initialMount)
            verifyCallerAndAgentAccess(agentId, expectedCaller = caller)

            when (execution) {
                is RemoteExecutionResult.Success -> {
                    val scanned = execution.value
                    val docs = extractValidatedDocuments(
                        scanned = scanned,
                        target = target,
                        environmentId = initialEnv.environmentId,
                        displayName = initialEnv.displayName,
                    )
                    if (docs == null) {
                        val postFailureEnv = authorizeEnvironment(
                            caller = caller,
                            hub = initialMount.hub,
                            rawEnvironmentId = target.rawEnvironmentId,
                            expectedOwner = initialEnv.owner,
                        )
                        if (postFailureEnv.displayName != initialEnv.displayName ||
                            (postFailureEnv.generation != null && postFailureEnv.generation != expectedGeneration)
                        ) {
                            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                        }
                        optionalSourceFailed = true
                        expectedFinalGenerations[target.rawEnvironmentId] = postFailureEnv.generation
                    } else {
                        if (!target.customOnly &&
                            scanned.workingDirectoryStatus == ContextWorkingDirectoryStatus.MissingOrNotDirectory
                        ) {
                            workingDirectoryMissing = true
                        }
                        if (scanned.truncated) {
                            scanTruncated = true
                        }
                        val merged = mergeContextDocumentsWithStatus(mergedDocs, docs)
                        if (merged.tailDropped) {
                            mergeTailDropped = true
                        }
                        mergedDocs = merged.documents
                        readableTargets += 1
                        expectedFinalGenerations[target.rawEnvironmentId] = expectedGeneration
                    }
                }
                is RemoteExecutionResult.Failure -> {
                    val postFailureEnv = authorizeEnvironment(
                        caller = caller,
                        hub = initialMount.hub,
                        rawEnvironmentId = target.rawEnvironmentId,
                        expectedOwner = initialEnv.owner,
                    )
                    if (postFailureEnv.displayName != initialEnv.displayName) {
                        rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                    }
                    when (val state = execution.state) {
                        is RemoteCallState.FailedDisconnectedUnknownOutcome -> when (state.reason) {
                            DisconnectReason.EnvironmentRevoked -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
                            DisconnectReason.GenerationSuperseded -> rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                            DisconnectReason.SocketClosed,
                            DisconnectReason.HeartbeatTimeout,
                            DisconnectReason.AgentDraining,
                            -> {
                                if (postFailureEnv.generation != null && postFailureEnv.generation != expectedGeneration) {
                                    rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                                }
                                environmentOffline = true
                                expectedFinalGenerations[target.rawEnvironmentId] = null
                            }
                        }
                        is RemoteCallState.FailedNotDispatched -> {
                            if (postFailureEnv.generation != null && postFailureEnv.generation != expectedGeneration) {
                                rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                            }
                            environmentOffline = true
                            expectedFinalGenerations[target.rawEnvironmentId] = null
                        }
                        is RemoteCallState.CancelledByBackend -> {
                            currentCoroutineContext().ensureActive()
                            if (postFailureEnv.generation != null && postFailureEnv.generation != expectedGeneration) {
                                rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                            }
                            optionalSourceFailed = true
                            expectedFinalGenerations[target.rawEnvironmentId] = postFailureEnv.generation
                        }
                        is RemoteCallState.FailedToolError,
                        is RemoteCallState.Succeeded,
                        -> {
                            if (postFailureEnv.generation != null && postFailureEnv.generation != expectedGeneration) {
                                rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                            }
                            optionalSourceFailed = true
                            expectedFinalGenerations[target.rawEnvironmentId] = postFailureEnv.generation
                        }
                    }
                }
            }
        }

        val scanOutcome = ContextSourceScanOutcome(
            expectedTargetCount = plannedTargets.size,
            readableTargetCount = readableTargets,
            workingDirectoryMissing = workingDirectoryMissing,
            environmentOffline = environmentOffline,
            scanTruncated = scanTruncated,
            optionalSourceFailed = optionalSourceFailed,
            mergeTailDropped = mergeTailDropped,
        )
        val inspected: InspectedContextSources = when (initialAgent.runner) {
            ContextRunnerKind.Responses,
            ContextRunnerKind.GeminiInteractions,
            -> inspectBuiltInContextSources(
                documents = mergedDocs,
                scanOutcome = scanOutcome,
                sanitize = ::sanitizeContextInspectionText,
                maxItems = ContextSourcesLimits.MaxItemsPerSnapshot,
                maxSanitizedBytes = ContextSourcesLimits.MaxSnapshotSanitizedBytes,
            )
            ContextRunnerKind.Acp -> inspectAcpContextSources(
                cwdEnvironmentId = initialAgent.settings.cwd.environmentId,
                documents = mergedDocs,
                scanOutcome = scanOutcome,
                sanitize = ::sanitizeContextInspectionText,
                maxItems = ContextSourcesLimits.MaxItemsPerSnapshot,
                maxSanitizedBytes = ContextSourcesLimits.MaxSnapshotSanitizedBytes,
            )
        }

        val authorizedItems = inspected.items.map { item ->
            val rawSourceEnvId = item.sourceEnvironmentId ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
            val envBinding = authorizedByCanonicalEnvId[rawSourceEnvId] ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
            AuthorizedContextSourceItem(
                kind = item.kind.toWireKind(),
                accessBinding = ContextSourceAccessBinding(
                    environmentId = envBinding.environmentId,
                    owner = envBinding.owner,
                ),
                payload = AuthorizedContextSourcePayload.AllowlistedText(item.sanitizedText),
            )
        }

        // Pre-publish full re-verification: discard and reject on any subject, permission,
        // revert clock, settings/cwd/runner, shared-settings, mount, display-name, owner, or
        // connection-generation drift.
        currentCoroutineContext().ensureActive()
        checkAdmission()
        if (snapshotStore.stats().closed) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
        verifyCallerAndAgentAccess(agentId, expectedCaller = caller)
        requireSameMount(initialMount)

        val postAgent = captureAgentContextState(agentId, expectedRevertClock = initialAgent.observedHead.revertClock)
        if (postAgent.observedHead.headIndex < initialAgent.observedHead.headIndex ||
            postAgent.settingsPosition != initialAgent.settingsPosition ||
            postAgent.settings.cwd != initialAgent.settings.cwd ||
            postAgent.runner != initialAgent.runner
        ) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
        val postShared = readSharedContextSources(caller)
        if (postShared != initialShared) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }

        for (rawEnvId in participatingEnvIds) {
            val initialEnv = initialBindings.getValue(rawEnvId)
            val freshEnv = authorizeEnvironment(
                caller = caller,
                hub = initialMount.hub,
                rawEnvironmentId = rawEnvId,
                expectedOwner = initialEnv.owner,
            )
            if (freshEnv.displayName != initialEnv.displayName) {
                rejectBusiness(BusinessErrorCode.UNAVAILABLE)
            }
            if (rawEnvId in expectedFinalGenerations) {
                val expectedGeneration = expectedFinalGenerations[rawEnvId]
                if (freshEnv.generation != expectedGeneration) {
                    rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                }
            }
        }

        val ownerKey = ContextSourcesSnapshotOwnerKey(
            tenantId = caller.tenantId,
            userId = caller.userId,
            agentId = agentId,
        )
        val draft = ContextSourcesSnapshotDraft(
            binding = ContextSourcesSnapshotBinding(
                ownerKey = ownerKey,
                observedHead = initialAgent.observedHead,
                settingsPosition = initialAgent.settingsPosition,
                runner = initialAgent.runner,
                cwd = initialAgent.settings.cwd,
            ),
            coverage = inspected.coverage.toWireCoverage(),
            issues = inspected.issues.map(InspectedContextSourcesIssue::toWireIssue),
            items = authorizedItems,
        )
        return when (val stored = snapshotStore.put(draft)) {
            is ContextSourcesSnapshotPutResult.Stored -> stored.manifest
            ContextSourcesSnapshotPutResult.Closed -> rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
    }

    private suspend fun handleRead(
        agentId: AgentId,
        query: ContextSourcesQuery.Read,
    ): ContextSourcesResult {
        val caller = verifyCallerAndAgentAccess(agentId)
        val live = captureAgentContextState(agentId, expectedRevertClock = null)
        val ownerKey = ContextSourcesSnapshotOwnerKey(
            tenantId = caller.tenantId,
            userId = caller.userId,
            agentId = agentId,
        )
        val expectation = ContextSourcesReadExpectation(
            ownerKey = ownerKey,
            revertClock = live.observedHead.revertClock,
            runner = live.runner,
            cwd = live.settings.cwd,
        )
        val outcome = snapshotStore.read(expectation, query) { verification ->
            authorizeSnapshotItemRead(
                agentId = agentId,
                caller = caller,
                verification = verification,
            )
        }
        return when (outcome) {
            is ContextSourcesReadOutcome.Found -> {
                verifyCallerCredential()
                outcome.result
            }
            ContextSourcesReadOutcome.SnapshotUnavailable,
            ContextSourcesReadOutcome.WorkspaceBindingMismatch,
            -> ContextSourcesResult.SnapshotUnavailable
            is ContextSourcesReadOutcome.RevertClockMismatch -> throw RevertClockMismatchException(
                expected = outcome.snapshotRevertClock,
                actual = outcome.liveRevertClock,
            )
            is ContextSourcesReadOutcome.InvalidIndex ->
                rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Context source index out of range.")
            is ContextSourcesReadOutcome.InvalidBlock ->
                rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Context source block out of range.")
            ContextSourcesReadOutcome.Forbidden -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
            ContextSourcesReadOutcome.SourceUnavailable -> ContextSourcesResult.SourceUnavailable
        }
    }

    private suspend fun authorizeSnapshotItemRead(
        agentId: AgentId,
        caller: UserContext,
        verification: ContextSourceReadVerification,
    ): ContextSourceAuthorizationResult {
        currentCoroutineContext().ensureActive()
        verifyCallerAndAgentAccess(agentId, expectedCaller = caller)
        val hub = environmentBridge.currentHub() ?: return ContextSourceAuthorizationResult.SourceUnavailable
        val descriptor = hub.channel.inventory.bindEnvironment(caller, verification.sourceBinding.environmentId)
            ?: return ContextSourceAuthorizationResult.Forbidden
        val owner = descriptor.owner ?: return ContextSourceAuthorizationResult.Forbidden
        if (descriptor.status == EnvironmentStatus.Revoked ||
            owner != verification.sourceBinding.owner ||
            !environmentAuthorizer.isFileReadAllowed(caller, descriptor, owner)
        ) {
            return ContextSourceAuthorizationResult.Forbidden
        }
        return ContextSourceAuthorizationResult.Authorized
    }

    private suspend fun verifyCallerCredential() {
        currentCoroutineContext().ensureActive()
        val verifier = currentCoroutineContext()[AgentCallerVerifier]
            ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        verifier.verify()
    }

    private suspend fun verifyCallerAndAgentAccess(
        agentId: AgentId,
        expectedCaller: UserContext? = null,
    ): UserContext {
        verifyCallerCredential()
        val caller = originalAgentCaller()
        if (currentUser() != caller) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        if (expectedCaller != null && caller != expectedCaller) {
            rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        }
        val personal = requireAllowedDecision(database.reviewAgentTarget(agentId, AgentAction.Personal))
        val history = requireAllowedDecision(database.reviewAgentTarget(agentId, AgentAction.History))
        if (personal.caller != caller || personal.owner != caller ||
            history.caller != caller || history.owner != caller
        ) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        return caller
    }

    private fun requireAllowedDecision(decision: AgentAccessDecision): AgentAccessDecision.Allowed = when (decision) {
        is AgentAccessDecision.Allowed -> decision
        AgentAccessDecision.Denied.MissingTarget -> rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        AgentAccessDecision.Denied.CallerChanged -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        AgentAccessDecision.Denied.OutsideScope -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
    }

    private suspend fun captureAgentContextState(
        agentId: AgentId,
        expectedRevertClock: RevertClock?,
    ): AgentContextState {
        val state = repository.withAgentReadSnapshot(agentId) {
            currentCoroutineContext().ensureActive()
            check(storage.agentId == agentId) {
                "Context sources requires snapshot storage bound to Agent #$agentId."
            }
            val observedHead = storage.currentHead()
            if (observedHead.headIndex <= 0L) {
                rejectBusiness(BusinessErrorCode.AGENT_NOT_INITIALIZED)
            }
            if (expectedRevertClock != null && observedHead.revertClock != expectedRevertClock) {
                throw RevertClockMismatchException(expectedRevertClock, observedHead.revertClock)
            }
            val settingsRow = storage.readCommitParts(
                through = observedHead,
                types = ContextSourcesSettingsCommitTypes,
                afterExclusive = null,
                throughPartIndex = Int.MAX_VALUE,
                limit = 1,
                direction = CommitGroupPageDirection.Last,
            ).singleOrNull() ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_INITIALIZED)
            check(settingsRow.commitIndex <= observedHead.headIndex) {
                "Latest settings snapshot ${settingsRow.position} exceeds observed head ${observedHead.headIndex}."
            }
            val settings = settingsRow.commit as? KodexAgentSettings
                ?: error("Expected KodexAgentSettings at ${settingsRow.position}, got ${settingsRow.commit.commitType.wireName}.")
            AgentContextState(
                observedHead = observedHead,
                settingsPosition = settingsRow.position,
                settings = settings,
                runner = ContextRunnerKind.from(settings.runner),
            )
        }
        if (state != null) return state
        // Re-check exact denial reason so authorization loss is never masked as AGENT_NOT_FOUND.
        verifyCallerAndAgentAccess(agentId)
        rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
    }

    private suspend fun readSharedContextSources(caller: UserContext): CloudContextSources {
        currentCoroutineContext().ensureActive()
        return sharedSettings(caller)
    }

    private fun requireActiveMount(): MountedEnvironmentHub {
        val mount = environmentBridge.currentMount() ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        if (!mount.accepting) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
        return mount
    }

    private fun requireSameMount(initialMount: MountedEnvironmentHub) {
        val current = environmentBridge.currentMount()
        if (current == null ||
            current !== initialMount ||
            current.hub !== initialMount.hub ||
            current.channelIdentity !== initialMount.channelIdentity ||
            !current.accepting
        ) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
    }

    private suspend fun authorizeEnvironment(
        caller: UserContext,
        hub: EnvironmentConnectionHub,
        rawEnvironmentId: String,
        expectedOwner: ResourceOwner?,
    ): AuthorizedEnvironmentBinding {
        val envId = try {
            EnvironmentId(rawEnvironmentId)
        } catch (_: IllegalArgumentException) {
            rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
        }
        val descriptor = hub.channel.inventory.bindEnvironment(caller, envId)
            ?: rejectBusiness(BusinessErrorCode.FORBIDDEN)
        val owner = descriptor.owner ?: rejectBusiness(BusinessErrorCode.FORBIDDEN)
        if (descriptor.status == EnvironmentStatus.Revoked ||
            (expectedOwner != null && owner != expectedOwner) ||
            !environmentAuthorizer.isFileReadAllowed(caller, descriptor, owner)
        ) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val generation = descriptor.connectionGeneration.takeIf { descriptor.status == EnvironmentStatus.Online }
        val displayName = descriptor.displayName.trim().takeIf(String::isNotEmpty)?.protectEnvironmentDiagnostic()
        return AuthorizedEnvironmentBinding(
            environmentId = envId,
            owner = owner,
            displayName = displayName,
            generation = generation,
        )
    }
}

private data class AgentContextState(
    val observedHead: TimelineHead,
    val settingsPosition: HistoryPosition,
    val settings: KodexAgentSettings,
    val runner: ContextRunnerKind,
)

private data class AuthorizedEnvironmentBinding(
    val environmentId: EnvironmentId,
    val owner: ResourceOwner,
    val displayName: String?,
    val generation: ConnectionGeneration?,
)

private data class PlannedContextScanTarget(
    val rawEnvironmentId: String,
    val customOnly: Boolean,
    val operation: EnvironmentOperation.ScanEnvironmentContext,
    val customRootIndices: List<Int>,
)

private fun collectParticipatingEnvironmentIds(
    cwdEnvironmentId: String,
    customRoots: List<AgentCwd>,
): List<String> {
    val ids = LinkedHashSet<String>(1 + customRoots.size)
    ids.add(cwdEnvironmentId)
    for (root in customRoots) {
        ids.add(root.environmentId)
    }
    return ids.toList()
}

private fun buildPlannedScanTargets(
    runner: ContextRunnerKind,
    cwd: AgentCwd,
    shared: CloudContextSources,
): List<PlannedContextScanTarget> = when (runner) {
    ContextRunnerKind.Responses,
    ContextRunnerKind.GeminiInteractions,
    -> {
        val plan = planBuiltInContextScan(
            baseSources = shared.settings,
            cwdEnvironmentId = cwd.environmentId,
            customRoots = shared.customRoots,
        )
        buildList(plan.expectedTargetCount) {
            add(
                PlannedContextScanTarget(
                    rawEnvironmentId = plan.workspaceEnvironmentId,
                    customOnly = false,
                    operation = EnvironmentOperation.ScanEnvironmentContext(
                        workingDirectory = cwd.path,
                        sources = plan.workspaceSources,
                    ),
                    customRootIndices = plan.workspaceCustomRootIndices,
                ),
            )
            for (group in plan.remoteGroups) {
                add(
                    PlannedContextScanTarget(
                        rawEnvironmentId = group.environmentId,
                        customOnly = true,
                        operation = EnvironmentOperation.ScanEnvironmentContext(
                            workingDirectory = null,
                            sources = customRootsOnlySettings(group.customSources),
                        ),
                        customRootIndices = group.customRootIndices,
                    ),
                )
            }
        }
    }
    ContextRunnerKind.Acp -> {
        val grouped = groupContextTargets(cwd.environmentId, shared.customRoots)
        grouped.remoteGroups.map { group ->
            PlannedContextScanTarget(
                rawEnvironmentId = group.environmentId,
                customOnly = true,
                operation = EnvironmentOperation.ScanEnvironmentContext(
                    workingDirectory = null,
                    sources = customRootsOnlySettings(group.customSources),
                ),
                customRootIndices = group.customRootIndices,
            )
        }
    }
}

private fun customRootsOnlySettings(
    customSources: List<AgentContextCustomSource>,
): AgentContextSourceSettings = AgentContextSourceSettings(
    agentsHomeEnabled = false,
    kodexHomeEnabled = false,
    codexHomeEnabled = false,
    gitRootEnabled = false,
    workingDirectoryEnabled = false,
    customSources = customSources,
)

private fun extractValidatedDocuments(
    scanned: EnvironmentOperationResult.EnvironmentContextScanned,
    target: PlannedContextScanTarget,
    environmentId: EnvironmentId,
    displayName: String?,
): List<RemoteContextDocument>? {
    if (target.customOnly != (scanned.canonicalWorkingDirectory == null)) return null
    if ((scanned.canonicalWorkingDirectory == null) != (scanned.workingDirectoryStatus == null)) return null
    if (!target.customOnly && scanned.workingDirectoryStatus == ContextWorkingDirectoryStatus.MissingOrNotDirectory) {
        if (scanned.files.any { it.scope != "user" }) return null
    }
    val customSources = target.operation.sources.customSources
    val docs = ArrayList<RemoteContextDocument>(scanned.files.size)
    for (file in scanned.files) {
        val localIndex = file.customRootIndex
        val globalIndex = if (localIndex == null) {
            if (target.customOnly) return null
            null
        } else {
            if (file.scope != "user" ||
                localIndex !in target.customRootIndices.indices ||
                localIndex !in customSources.indices ||
                !customSources[localIndex].enabled
            ) {
                return null
            }
            target.customRootIndices[localIndex]
        }
        docs += RemoteContextDocument(
            path = file.path,
            scope = file.scope,
            kind = file.kind,
            content = file.content,
            environmentId = environmentId.value,
            environmentName = displayName,
            customRootIndex = globalIndex,
        )
    }
    return docs
}

private fun InspectedContextSourceKind.toWireKind(): ContextSourceKind = when (this) {
    InspectedContextSourceKind.Skill -> ContextSourceKind.Skill
    InspectedContextSourceKind.AgentsMd -> ContextSourceKind.AgentsMd
}

private fun InspectedContextSourcesCoverage.toWireCoverage(): ContextSourcesCoverage = when (this) {
    InspectedContextSourcesCoverage.Complete -> ContextSourcesCoverage.Complete
    InspectedContextSourcesCoverage.Partial -> ContextSourcesCoverage.Partial
    InspectedContextSourcesCoverage.Unavailable -> ContextSourcesCoverage.Unavailable
}

private fun InspectedContextSourcesIssue.toWireIssue(): ContextSourcesIssue = when (this) {
    InspectedContextSourcesIssue.WorkingDirectoryMissing -> ContextSourcesIssue.WorkingDirectoryMissing
    InspectedContextSourcesIssue.EnvironmentOffline -> ContextSourcesIssue.EnvironmentOffline
    InspectedContextSourcesIssue.ScanTruncated -> ContextSourcesIssue.ScanTruncated
    InspectedContextSourcesIssue.OptionalSourceFailed -> ContextSourcesIssue.OptionalSourceFailed
    InspectedContextSourcesIssue.MergeTailDropped -> ContextSourcesIssue.MergeTailDropped
    InspectedContextSourcesIssue.ProjectBudgetTruncated -> ContextSourcesIssue.ProjectBudgetTruncated
    InspectedContextSourcesIssue.SnapshotLimitReached -> ContextSourcesIssue.SnapshotLimitReached
}
