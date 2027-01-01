package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.SessionRejectionReason
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJsonElement
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.progressNoteProblem
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.normalizeRejection
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.contract.http.isWriteWait
import io.github.stream29.kodex.rpc.contract.http.requiresCommandNonce
import io.github.stream29.kodex.rpc.models.AgentCommitGroup
import io.github.stream29.kodex.rpc.models.AgentCommitPart
import io.github.stream29.kodex.rpc.models.AgentCommitsPage
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotProjection
import io.github.stream29.kodex.rpc.models.AskUserReceipt
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

private val agentRouteLogger = KotlinLogging.logger {}

internal suspend fun PostgresDatabase.requireAgentOwner(
    agentId: AgentId,
    action: AgentAction,
    missing: BusinessErrorCode = AGENT_NOT_FOUND,
): UserContext = (reviewAgentTarget(agentId, action) as? AgentAccessDecision.Allowed)?.owner ?: rejectBusiness(missing)

internal suspend fun PostgresDatabase.requireBusinessTarget(parameters: Any?, action: AgentAction) {
    when (parameters) {
        is BusinessParameters.Agent -> requireAgentOwner(parameters.agentId, action)
        is BusinessParameters.Ask -> requireAgentOwner(parameters.agentId, AgentAction.Ask)
        is BusinessParameters.Root -> requireAgentOwner(parameters.rootAgentId, action, SESSION_NOT_FOUND)
    }
}

/**
 * Wire the durable Agent services, history, current context sources, AskUser lifecycle,
 * and shared CLI Agent control routes (`A43`, `A50`–`A53`, `A57`–`A62`, `A65`, `A67`–`A68`,
 * `A71`, `A73`–`A82`; retired `A70` is never restored).
 */
internal fun CloudBusinessRoutes.registerAgentDomains(
    agent: AgentControlOperations,
    sessions: SessionOperations,
    asks: AskOperations,
    contextSources: ContextSourcesService,
    cliSupport: CloudAgentCliSupport,
) {
    agentUnary(A.snapshot) { p, query ->
        requireProjectionOperator()
        agent.snapshot(p.agentId, query)
    }
    agentUnary(A.history) { p, query ->
        requireProjectionOperator()
        agent.history(p.agentId, query)
    }
    agentUnary(A.contextSources) { p, query ->
        requireProjectionOperator()
        contextSources.handle(p.agentId, query) { call -> daemon(call) }
    }
    registerStatelessAgentSubscriptions(agent)

    agentUnary(S.submit) { p, b ->
        withVerifiedCaller {
            // Target authorization (`AgentAction.Control` on `p.agentId`) and pre-evaluation nonce
            // admission already succeeded before entering this handler. `callerHint` is never read
            // for target selection, author identity, or remote file source.
            val contentFile = b.contentFile
            val resolvedRequest = if (contentFile != null) {
                if (b.content.isNotEmpty()) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.MutuallyExclusiveOptions,
                        field = "contentFile",
                        phase = "submit",
                    )
                }
                val text = readAgentRemoteText(
                    support = cliSupport,
                    ref = RemoteFileRef(
                        path = contentFile.path,
                        environment = contentFile.environment,
                        callerCwd = contentFile.callerCwd,
                    ),
                    field = "contentFile",
                    phase = "submit",
                )
                if (text.isEmpty()) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.EmptyInput,
                        field = "contentFile",
                        phase = "submit",
                    )
                }
                TurnControlRequests.Submit(
                    commandId = b.commandId,
                    content = listOf(ContentItem.InputText(text)),
                    targetRevertClock = b.targetRevertClock,
                    expectedInvocationId = b.expectedInvocationId,
                )
            } else {
                if (b.content.isEmpty()) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.EmptyInput,
                        field = "content",
                        phase = "submit",
                    )
                }
                if (b.callerHint == null) {
                    b
                } else {
                    TurnControlRequests.Submit(
                        commandId = b.commandId,
                        content = b.content,
                        targetRevertClock = b.targetRevertClock,
                        expectedInvocationId = b.expectedInvocationId,
                    )
                }
            }
            agent.submit(p.agentId, resolvedRequest)
        }
    }
    agentUnary(S.submitAskUserAnswer) { p, b ->
        withVerifiedCaller {
            val responseFile = b.responseFile
            val response = if (responseFile != null) {
                asks.requireCanAnswer(p.agentId)
                readAgentRemoteJsonObject(
                    support = cliSupport,
                    ref = responseFile,
                    deserializer = RequestUserInputResponse.serializer(),
                    field = "responseFile",
                    phase = "answer",
                    invalidPayloadReason = BusinessInputRejectionReason.InvalidAskPayload,
                )
            } else {
                checkNotNull(b.response)
            }
            val expectedRevertClock = if (b.useCurrentRevertClock) null else checkNotNull(b.expectedRevertClock)
            try {
                asks.answer(p.agentId, p.askId, response, expectedRevertClock = expectedRevertClock)
            } catch (failure: AgentOperationRejected) {
                if (failure.reason == SessionRejectionReason.INVALID_REQUEST) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.InvalidAskPayload,
                        field = if (responseFile != null) "responseFile" else "response",
                        phase = "answer",
                        cause = failure,
                    )
                }
                throw failure
            }
        }
    }
    agentUnary(S.resume) { p, b -> withVerifiedCaller { agent.resume(p.agentId, b) } }
    agentUnary(S.compact) { p, b -> withVerifiedCaller { agent.compact(p.agentId, b) } }
    agentUnary(S.compactResult) { p, b -> agent.compactResult(p.agentId, b) }
    agentUnary(S.switchLlm) { p, b ->
        val (target, needsReview) = resolveSelfOrNumericTarget(
            token = p.agentId,
            callerHint = b.callerHint,
            phase = "preflight",
        )
        if (needsReview) cliSupport.database.requireAgentOwner(target, AgentAction.Configure)
        withVerifiedCaller {
            val resolved = if (b.useCurrentRevertClock) {
                resolveSwitchLlmCurrent(cliSupport, target, b, agent)
            } else {
                val explicitIntent = b.intent ?: rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidModelConfiguration,
                    field = "intent",
                    phase = "preflight",
                )
                if (b.callerHint == null) {
                    b
                } else {
                    TurnControlRequests.SwitchLlm(
                        commandId = b.commandId,
                        targetRevertClock = b.targetRevertClock,
                        intent = explicitIntent,
                        resume = b.resume,
                    )
                }
            }
            agent.switchLlm(target, resolved)
        }
    }
    agentUnary(S.revertTo) { p, b -> withVerifiedCaller { agent.revertTo(p.agentId, b) } }
    agentUnary(S.stop) { p, b -> withVerifiedCaller { agent.stop(p.agentId, b) } }

    agentUnary(A.renameAgent) { p, b ->
        if (b.requireRoot) sessions.renameSession(p.agentId, b.name)
        else sessions.renameAgent(p.agentId, b.name)
    }

    agentUnary(S.commitProgress) { _, b ->
        val target = resolveAgentTargetOrDefault(b.targetAgentId, b.callerHint, phase = "commit")
        cliSupport.database.requireAgentOwner(target, AgentAction.Control)
        withVerifiedCaller {
            val host = identity.host
            if (host != null && host.agentId != target) {
                rejectBusiness(FORBIDDEN, "An Agent can record progress only for itself.")
            }
            if (progressNoteProblem(b.message) != null) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidArguments,
                    field = "message",
                    phase = "commit",
                )
            }
            agent.commitProgress(target, b.commandId, b.message)
        }
    }

    agentUnary(S.throwTurn) { _, b ->
        val host = identity.host
        if (host == null) {
            val hintAgentId = b.callerHint?.takeIf { it.invocationId != null }?.agentId
                ?: rejectBusinessTarget(BusinessTargetRejectionReason.InvalidSource, phase = "throw")
            cliSupport.database.requireAgentOwner(hintAgentId, AgentAction.Control)
            rejectBusiness(FORBIDDEN, "Throw requires the calling Agent's own invocation.")
        }
        val target = host.agentId
        cliSupport.database.requireAgentOwner(target, AgentAction.Control)
        withVerifiedCaller {
            val lease = agent.activeTurnLeaseForThrow(target)
                ?: rejectBusinessTarget(BusinessTargetRejectionReason.NoActiveWork, phase = "throw")
            val inlineMessage = b.message
            val messageFile = b.messageFile
            val message = if (inlineMessage != null) {
                inlineMessage
            } else {
                readAgentRemoteText(
                    support = cliSupport,
                    ref = checkNotNull(messageFile),
                    field = "messageFile",
                    phase = "throw",
                )
            }
            if (message.isBlank()) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.EmptyInput,
                    field = if (messageFile != null) "messageFile" else "message",
                    phase = "throw",
                )
            }
            if ('\u0000' in message) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidArguments,
                    field = if (messageFile != null) "messageFile" else "message",
                    phase = "throw",
                )
            }
            agent.throwTurn(target, lease, message)
        }
    }

    agentUnary(A.readCommits) { p, query ->
        val effectiveTypes = query.types.ifEmpty { CommitType.entries.toSet() }
        val page = cliSupport.admission.read {
            agent.readAgentCommits(
                agentId = p.agentId,
                types = effectiveTypes,
                from = query.from,
                to = query.to,
                first = query.first,
                last = query.last,
            )
        }
        AgentCommitsPage(
            head = page.head,
            from = page.range.first,
            to = page.range.last,
            groups = page.groups.map { group ->
                AgentCommitGroup(
                    commitIndex = group.first().commitIndex,
                    createdAt = group.first().createdAt,
                    commits = group.map { row ->
                        AgentCommitPart(
                            partIndex = row.partIndex,
                            commitType = row.commit.commitType,
                            payload = row.commit.encodePayloadJsonElement(),
                        )
                    },
                )
            },
            hasMore = page.hasMore,
        )
    }

    agentUnary(A.statusSnapshot) { _, query ->
        val target = resolveAgentTargetOrDefault(query.agentId, query.callerHint, phase = "status")
        cliSupport.database.requireAgentOwner(target, AgentAction.History)
        val sample = agent.readStatusSnapshot(
            agentId = target,
            includeLiveLease = query.includeLiveLease,
            readRootLifecycle = cliSupport.readRootLifecycle,
        )
        val environmentName = cliSupport.resolveDisplayEnvironmentName(user, sample.settings.cwd.environmentId)
        AgentStatusSnapshotProjection(
            agentId = sample.agentId,
            latestIndex = sample.latestIndex,
            revertClock = sample.revertClock,
            turnClock = sample.turnClock,
            name = sample.name,
            cwd = sample.settings.cwd,
            environmentName = environmentName,
            llmConfig = sample.settings.runner.providerConfig,
            state = sample.state,
            tokenMeta = sample.tokenMeta,
            lifecycle = sample.lifecycle,
            sessionType = sample.sessionType,
            currentStopEventId = sample.currentStopEventId,
            lastStopEventId = sample.lastStopEventId,
            nextStopEventId = sample.nextStopEventId,
            completionEventId = sample.completionEventId,
            pendingSnapshotIndex = sample.pendingSnapshotIndex,
            observedAt = sample.observedAt,
            acpFrozenDefaultModel = sample.acpFrozenDefaultModel,
            acpConfigOptions = sample.acpConfigOptions,
        )
    }

    agentUnary(A.createAskUser) { _, b ->
        val target = resolveAgentTargetOrDefault(b.agentId, b.callerHint, phase = "ask_create")
        cliSupport.database.requireAgentOwner(target, AgentAction.Ask)
        withVerifiedCaller {
            asks.requireCanCreate(target)
            val argumentsFile = b.argumentsFile
            val arguments = if (argumentsFile != null) {
                readAgentRemoteJsonObject(
                    support = cliSupport,
                    ref = argumentsFile,
                    deserializer = RequestUserInputArgs.serializer(),
                    field = "argumentsFile",
                    phase = "ask_create",
                    invalidPayloadReason = BusinessInputRejectionReason.InvalidAskPayload,
                )
            } else {
                checkNotNull(b.arguments)
            }
            val (entry, revertClock) = try {
                asks.createAskUserWithRevertClock(target, arguments, AskUserDeliveryMode.SteerTurn)
            } catch (failure: AgentOperationRejected) {
                if (failure.reason == SessionRejectionReason.INVALID_REQUEST) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.InvalidAskPayload,
                        field = if (argumentsFile != null) "argumentsFile" else "arguments",
                        phase = "ask_create",
                        cause = failure,
                    )
                }
                throw failure
            }
            AskUserReceipt(agentId = target, entry = entry, revertClock = revertClock)
        }
    }

    agentUnary(A.createAskAndWait) { _, b ->
        val target = resolveAgentTargetOrDefault(b.agentId, b.callerHint, phase = "ask_create")
        cliSupport.database.requireAgentOwner(target, AgentAction.Ask)
        withVerifiedCaller {
            asks.requireCanCreate(target)
            val argumentsFile = b.argumentsFile
            val arguments = if (argumentsFile != null) {
                readAgentRemoteJsonObject(
                    support = cliSupport,
                    ref = argumentsFile,
                    deserializer = RequestUserInputArgs.serializer(),
                    field = "argumentsFile",
                    phase = "ask_create",
                    invalidPayloadReason = BusinessInputRejectionReason.InvalidAskPayload,
                )
            } else {
                checkNotNull(b.arguments)
            }
            currentCoroutineContext().ensureActive()
            // Once creation begins, obtain the unique synchronous ask handle uninterruptibly.
            val created = withContext(NonCancellable) {
                try {
                    asks.createSynchronousAsk(target, arguments)
                } catch (failure: AgentOperationRejected) {
                    if (failure.reason == SessionRejectionReason.INVALID_REQUEST) {
                        rejectBusinessInput(
                            BusinessInputRejectionReason.InvalidAskPayload,
                            field = if (argumentsFile != null) "argumentsFile" else "arguments",
                            phase = "ask_create",
                            cause = failure,
                        )
                    }
                    throw failure
                }
            }
            val knownIds = mapOf(
                "agent_id" to target.value.toString(),
                "ask_id" to created.askId.value.toString(),
            )
            val waitHandoff = StorageHandoffObserver()
            val entry = try {
                currentCoroutineContext().ensureActive()
                withContext(waitHandoff) {
                    asks.awaitAskUserAnswer(target, created.askId, created.revertClock)
                }
            } catch (failure: Throwable) {
                if (failure is StorageHandoff) throw failure
                if (waitHandoff.observed) {
                    if (failure is CancellationException) throw failure
                    throw StorageHandoff()
                }
                try {
                    created.disconnect()
                } catch (cleanup: Throwable) {
                    if (cleanup is StorageHandoff) {
                        if (failure is CancellationException) throw failure
                        throw cleanup
                    }
                    agentRouteLogger.warn(cleanup.forDiagnosticLog()) {
                        "Failed to withdraw synchronous ask ${target.value}:${created.askId.value} at revert clock ${created.revertClock.value}."
                    }
                    failure.addSuppressed(cleanup)
                }
                if (failure is CancellationException) throw failure
                val mapped = failure.toAgentBusinessFailure(A.createAskAndWait.domainErrors, command = true, writeWait = true)
                if (mapped is StorageHandoff) throw mapped
                val code = ((mapped as? BusinessRejected)?.code ?: UNAVAILABLE)
                    .takeUnless { it == INPUT_REJECTED || it == TARGET_REJECTED } ?: UNAVAILABLE
                val effect = if (code == ASK_UNAVAILABLE) BusinessEffect.Accepted else BusinessEffect.Unknown
                rejectBusinessOutcome(
                    code = code,
                    effect = effect,
                    phase = "ask_wait",
                    knownIds = knownIds,
                    cause = failure,
                )
            }
            // Answer received: release withdrawal responsibility even if later encoding/delivery fails.
            entry.answer?.response ?: rejectBusinessOutcome(
                code = ASK_UNAVAILABLE,
                effect = BusinessEffect.Accepted,
                phase = "ask_wait",
                knownIds = knownIds,
            )
        }
    }

    agentUnary(A.readAskUser) { p, _ ->
        withVerifiedCaller {
            asks.readAskUserAtCurrentRevertClock(p.agentId, p.askId)
                ?.let { (entry, revertClock) -> AskUserReceipt(p.agentId, entry, revertClock) }
        }
    }

    agentUnary(A.listAskUsers) { _, query ->
        query.agentId?.let { cliSupport.database.requireAgentOwner(it, AgentAction.Ask) }
        withVerifiedCaller {
            asks.listAskUsers(query.agentId).map { receipt ->
                AskUserReceipt(receipt.agentId, receipt.entry, receipt.revertClock)
            }
        }
    }

    agentStream(A.awaitAskUserAnswer) { p, _ ->
        flow {
            val entry = withVerifiedCaller { asks.awaitAskUserAnswer(p.agentId, p.askId) }
            emit(entry.answer?.response ?: rejectBusiness(ASK_UNAVAILABLE))
        }
    }
}

private suspend fun <T> CloudBusinessCall.withVerifiedCaller(block: suspend () -> T): T {
    val host = identity.host ?: return block()
    return withAuthenticatedAgentCaller(host.agentId, host.invocationId, block)
}

private fun <P, B, R> CloudBusinessRoutes.agentUnary(
    spec: BusinessHttpRoute<P, B, R>,
    handle: suspend CloudBusinessCall.(P, B) -> R,
) = unary(spec) { p, b ->
    try {
        handle(p, b)
    } catch (failure: Exception) {
        val command = spec.requiresCommandNonce || spec.recovery == BusinessRecovery.TurnControl
        throw failure.toAgentUnaryFailure(spec.domainErrors, command, writeWait = spec.isWriteWait)
    }
}

private fun Exception.toAgentUnaryFailure(
    allowed: Set<BusinessErrorCode>,
    command: Boolean,
    writeWait: Boolean = false,
): Throwable {
    if (this is StorageHandoff) return this
    val mapped = toAgentBusinessFailure(allowed, command, writeWait)
    return if (mapped === this && command &&
        this !is CancellationException &&
        this !is PostgresFailure &&
        this !is BackendStopping &&
        this !is BusinessRejected
    ) {
        BusinessRejected(INTERNAL, BusinessEffect.Unknown, cause = this)
    } else mapped
}

internal fun <P, B, R> CloudBusinessRoutes.agentStream(
    spec: BusinessHttpRoute<P, B, R>,
    open: CloudBusinessCall.(P, B) -> Flow<R>,
) = stream(spec) { p, b ->
    try {
        open(p, b).catch { throw it.toAgentBusinessFailure(spec.domainErrors) }
    } catch (failure: Exception) {
        throw failure.toAgentBusinessFailure(spec.domainErrors)
    }
}

/** Only typed, domain-proven facts cross the wire. Cancellation and opaque failures stay opaque. */
internal fun Throwable.toAgentBusinessFailure(
    allowed: Set<BusinessErrorCode>,
    command: Boolean = false,
    writeWait: Boolean = false,
): Throwable {
    if (this is StorageHandoff) return this
    val (code, effect) = when (this) {
        is AgentNotFound, is AgentNotActive -> AGENT_NOT_FOUND to BusinessEffect.NotApplied
        is SessionNotFound -> SESSION_NOT_FOUND to BusinessEffect.NotApplied
        is AgentOperationRejected -> toBusinessRejected().code to BusinessEffect.NotApplied
        is AskUserUnavailable -> ASK_UNAVAILABLE to if (writeWait) BusinessEffect.Unknown else BusinessEffect.NotApplied
        is AskUserAlreadyAnswered -> ASK_ALREADY_ANSWERED to BusinessEffect.NotApplied
        is DynamicEventException -> if (this.code == DynamicEventErrorCode.GenerationExhausted) {
            GENERATION_EXHAUSTED to BusinessEffect.NotApplied
        } else {
            return this
        }
        is RevertClockMismatchException -> REVERT_CLOCK_MISMATCH to BusinessEffect.NotApplied
        is InvalidHistoryBoundaryException -> INVALID_HISTORY_BOUNDARY to BusinessEffect.NotApplied
        is AgentRunFailureReported -> AGENT_RUN_FAILURE_REPORTED to BusinessEffect.Accepted
        else -> return normalizeRejection()
    }
    return if (
        code in allowed ||
        code == FORBIDDEN ||
        code == INVALID_REQUEST ||
        code == UNAVAILABLE ||
        code == GENERATION_EXHAUSTED
    ) {
        val diagnostic = if (this is AgentOperationRejected && code == INVALID_REQUEST) message else null
        BusinessRejected(code, effect, message = diagnostic, cause = this)
    } else if (this is AgentOperationRejected) {
        // Prevent downstream normalizeRejection() from re-exposing a route-disallowed AgentOperationRejected code.
        BusinessRejected(INTERNAL, if (command) BusinessEffect.Unknown else null, cause = this)
    } else {
        this
    }
}
