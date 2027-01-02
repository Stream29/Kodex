package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.render.*
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.gemini.*
import io.github.stream29.kodex.provider.llm.responses.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import kotlinx.serialization.json.*
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal class SwitchContextUnavailable(message: String) : IllegalStateException(message)
internal class SwitchMinimumCapacityExceeded(message: String) : IllegalStateException(message)

private val AcpMaxPromptBytes: Long = minOf(AcpStreamMaxLineBytes, MaxAcpLocalStagePayloadBytes).toLong()

internal fun createWindowPlanner(
    toolSpecs: List<ToolSpec>, providerResolver: suspend (String) -> ProviderExecutionTarget?,
    geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?, injectKodexSystemPrompt: Boolean = true,
): LlmWindowPlanner = object : LlmWindowPlanner {
    private val responsesSwitch = ResponsesSwitchCodec(toolSpecs, providerResolver)
    private val geminiTools: List<JsonObject> = toolSpecs.mapNotNull(::toGeminiTool)

    override suspend fun planLocalCompaction(
        agentId: AgentId, input: ModelInput, cause: LocalCompactionCause, settled: List<AgentCommit.CompletedTool>,
        interruptedPending: Boolean, incomingEvents: List<AgentCommit.Steerable>, rejectedCost: Long?,
        allowBareHandoff: Boolean, pendingEmptyAtGroup: (Long) -> Boolean,
    ): LocalCompactionPlan = try {
        val through = input.boundary.head ?: return if (cause == LocalCompactionCause.Manual || cause == LocalCompactionCause.SoftAuto)
            LocalCompactionPlan.Unchanged else LocalCompactionPlan.Refused("Cannot compact empty history.", true)
        val s = input.settings; val rc = input.boundary.frontier.revertClock; val branch = WindowBranch(agentId, rc)
        when (val runner = s.runner) {
            is AgentRunnerSettings.Responses -> {
                val (b, pfx, price) = responsesCtx(s, runner, input.workspacePrefix)
                val inc = incomingEvents.takeIf { it.isNotEmpty() }?.let { estimateHistoryItemsTokens(it.flatMap { e -> e.toResponseHistoryItems() }) } ?: 0L
                val cap = price.capacity.takeUnless { it == Long.MAX_VALUE }; val res = saturatingAdd(price.reservedOutputTokens, inc)
                val th = b.threshold?.takeIf { it > 0L && b.compactionMode != ResponsesCompactionMode.Disabled }
                if (cause == LocalCompactionCause.SoftAuto) {
                    val ev = input.window.responsesSlots(settled, branch, pendingEmptyAtGroup)
                    val cur = try { responsesWindow(s, b, pfx, agentId, rc, input.window).project(ev) } catch (f: ReplayProjectionFailure) { if (f.position < 0) throw f else null }
                    val cost = cur?.cost(b.protocol); val imgBad = !b.supportsImage && (cur?.containsImageInput() == true || ev.containsImageInput())
                    if (cur != null && cost != null && !imgBad && (cap == null || saturatingAdd(cost, res) < cap) && (th == null || saturatingAdd(cost, inc) < th)) return LocalCompactionPlan.Unchanged
                }
                val hc = when (cause) { LocalCompactionCause.SoftAuto -> HandoffCause.Soft; LocalCompactionCause.HardOverflow -> HandoffCause.Rejected; LocalCompactionCause.Manual -> HandoffCause.Manual; LocalCompactionCause.Unreadable -> HandoffCause.Unreadable }
                mapResponsesPlan(planResponsesHandoff(
                    input.window, through, branch, s, b.config, b.protocol, pfx, toolSpecs, hc,
                    if (cause == LocalCompactionCause.SoftAuto) th?.let { (it - inc).coerceAtLeast(1L) } else null,
                    cap, res, rejectedCost?.let { (it - inc).coerceAtLeast(1L) }, b.supportsImage, s.privateInvalidThrough,
                    b.executionTarget.privateBindingGeneration, settled, interruptedPending, allowBareHandoff = allowBareHandoff, pendingEmptyAtGroup = pendingEmptyAtGroup,
                ), cause)
            }
            is AgentRunnerSettings.Gemini -> planGeminiLocal(agentId, input, through, cause, settled, interruptedPending, incomingEvents, rejectedCost, allowBareHandoff, pendingEmptyAtGroup, s.privateInvalidThrough)
            is AgentRunnerSettings.Acp -> if (cause == LocalCompactionCause.SoftAuto) LocalCompactionPlan.Unchanged else {
                val pText = acpPrefixText(input.prefix, s); val ev = input.window.responsesSlots(settled, branch, pendingEmptyAtGroup)
                val direct = estimateAcpDirectBytes(pText, agentId, rc.value, input.window, settled)
                val hasNative = (input.window.checkpoint?.commit as? CompactionPoint)?.artifact is CompactionPoint.Native
                val nextInv = if (input.window.hasAnyUnmaskedPrivate(s.privateInvalidThrough)) maxHistoryPosition(s.privateInvalidThrough, through).takeIf { it != s.privateInvalidThrough } else null
                if (cause == LocalCompactionCause.Manual && ev.split().closed.isEmpty() && settled.isEmpty() && !hasNative && ev.work.none { it.item is UnknownWork } && direct <= AcpMaxPromptBytes) LocalCompactionPlan.Unchanged
                else selectPortableHandoff(ev, handoffPointer(through, interruptedPending, settled.size), cause, AcpMaxPromptBytes + 1L, null, direct.takeUnless { ev.work.any { sl -> sl.item is UnknownWork } }, false, allowBareHandoff, nextInv) { estimateAcpPointBytes(pText, agentId, rc.value, it) }
            }
        }
    } catch (f: ReplayProjectionFailure) { LocalCompactionPlan.Refused(f.message ?: "Window projection failed.", cause = f) }

    override suspend fun planFailureDowngrade(
        agentId: AgentId, input: ModelInput, failure: SamplingFailure, sentCost: Long,
        priorRejectedCost: Long?, revokedOnce: Boolean, usedBareHandoff: Boolean, pendingEmptyAtGroup: (Long) -> Boolean,
    ): LocalCompactionPlan = try {
        if (failure.exposed) return LocalCompactionPlan.Refused("Cannot downgrade window after visible output was exposed.", cause = failure)
        val through = input.boundary.head ?: return LocalCompactionPlan.Refused("Cannot downgrade empty history.", cause = failure)
        val s = input.settings; val rc = input.boundary.frontier.revertClock
        when (val runner = s.runner) {
            is AgentRunnerSettings.Responses -> {
                val (b, pfx, price) = responsesCtx(s, runner, input.workspacePrefix)
                val branch = WindowBranch(agentId, rc); val ev = input.window.responsesSlots(emptyList(), branch, pendingEmptyAtGroup)
                val carriedPrivate = responsesWindow(s, b, pfx, agentId, rc, input.window).hasTrustedPrivateContent(ev, s.privateInvalidThrough)
                when (val p = planResponsesFailureDowngrade(
                    failure, input.window, through, sentCost, branch, s, b.config, b.protocol, pfx, toolSpecs,
                    price.capacity.takeUnless { it == Long.MAX_VALUE }, price.reservedOutputTokens, priorRejectedCost, b.supportsImage,
                    b.executionTarget.privateBindingGeneration, failure.kind == SamplingFailure.Kind.PreviousIdRejected,
                    carriedPrivate, revokedOnce, usedBareHandoff, pendingEmptyAtGroup = pendingEmptyAtGroup,
                )) {
                    is ResponsesHandoffPlan.Selected -> LocalCompactionPlan.Selected(p.checkpoint, p.projectedCost, p.nextPrivateInvalidThrough)
                    is ResponsesHandoffPlan.RevokeOnly -> LocalCompactionPlan.RevokeOnly(p.dropPreviousResponseId, p.nextPrivateInvalidThrough)
                    is ResponsesHandoffPlan.Refused -> LocalCompactionPlan.Refused(p.refusal.message, failure.kind == SamplingFailure.Kind.ContextLengthExceeded, p.refusal.cause ?: failure)
                }
            }
            is AgentRunnerSettings.Gemini -> {
                val b = resolveGeminiBinding(s); val sys = geminiSystem(s, input.workspacePrefix)
                val scope = computeGeminiProjectionScope(agentId, rc.value, s, b.target, sys, geminiTools, input.window)
                when (failure.kind) {
                    SamplingFailure.Kind.PreviousIdRejected -> if (!revokedOnce && b.target.store && resolveGeminiContinuation(input.window, agentId, rc.value, scope) != null)
                        LocalCompactionPlan.RevokeOnly(true, null) else LocalCompactionPlan.Refused("Previous interaction ID rejection is not eligible for retry.", cause = failure)
                    SamplingFailure.Kind.PrivateDataRejected -> {
                        val nextInv = maxHistoryPosition(s.privateInvalidThrough, through)
                        if (revokedOnce || nextInv == s.privateInvalidThrough || !input.window.hasAnyUnmaskedPrivate(s.privateInvalidThrough))
                            return LocalCompactionPlan.Refused("Private data rejection is not eligible for revocation.", cause = failure)
                        val reproj = projectGeminiWindowOrNull(input.window, agentId, rc.value, computeGeminiProjectionScope(agentId, rc.value, s, b.target, sys, geminiTools, input.window, nextInv))
                        val cap = b.effectiveWindow?.takeIf { it > 0L }
                        if (reproj != null && (cap == null || estimateGeminiInputTokens(sys, geminiTools, reproj) < cap)) LocalCompactionPlan.RevokeOnly(true, nextInv)
                        else planGeminiLocal(agentId, input, through, LocalCompactionCause.Unreadable, emptyList(), false, emptyList(), null, !usedBareHandoff, pendingEmptyAtGroup, nextInv)
                    }
                    SamplingFailure.Kind.ContextLengthExceeded -> planGeminiLocal(agentId, input, through, LocalCompactionCause.HardOverflow, emptyList(), false, emptyList(), listOfNotNull(priorRejectedCost, sentCost.takeIf { it > 0L }).minOrNull(), !usedBareHandoff, pendingEmptyAtGroup, s.privateInvalidThrough)
                    SamplingFailure.Kind.Transient, SamplingFailure.Kind.Rejected -> LocalCompactionPlan.Refused("Failure kind ${failure.kind} does not authorize window downgrade.", cause = failure)
                }
            }
            is AgentRunnerSettings.Acp -> if (failure.kind == SamplingFailure.Kind.ContextLengthExceeded)
                planLocalCompaction(agentId, input, LocalCompactionCause.HardOverflow, emptyList(), false, emptyList(), null, !usedBareHandoff, pendingEmptyAtGroup)
                else LocalCompactionPlan.Refused("ACP does not support window downgrade for ${failure.kind}.", cause = failure)
        }
    } catch (f: ReplayProjectionFailure) { LocalCompactionPlan.Refused(f.message ?: "Window projection failed.", cause = f) }

    override suspend fun planSwitch(
        agentId: AgentId, source: KodexAgentSettings, target: KodexAgentSettings, input: ModelInput,
        settled: List<AgentCommit.CompletedTool>, interruptedPending: Boolean,
        resolvedPrevious: LlmConfig.Responses?, pendingEmptyAtGroup: (Long) -> Boolean,
    ): SwitchWindowPlan = try {
        val rc = input.boundary.frontier.revertClock; val settledInt = interruptedPending || settled.isNotEmpty()
        val handoffThrough = input.boundary.head?.let { h -> if (settled.isEmpty()) h else HistoryPosition(Math.incrementExact(h.commitIndex), settled.size) }
        val prior = maxHistoryPosition(source.privateInvalidThrough, target.privateInvalidThrough)
        when (val dst = target.runner) {
            is AgentRunnerSettings.Responses -> {
                val plan = responsesSwitch.prepare(source, target, ResponsesSwitchInput(agentId, rc, handoffThrough, input.window, settled, prefixSource = input.workspacePrefix, resolvedPrevious = resolvedPrevious, pendingEmptyAtGroup = pendingEmptyAtGroup))
                val inv = if (isPrivateBindingCompatible(source, target, resolvedPrevious) || !input.window.hasAnyUnmaskedPrivate(prior)) plan.effectivePrivateInvalidThrough else maxHistoryPosition(plan.effectivePrivateInvalidThrough, handoffThrough)
                SwitchWindowPlan.Apply((if (plan.checkpoint != null) target.advanceWindow() else target).withInvalidThrough(inv), plan.checkpoint, false) { responsesSwitch.revalidate(plan) }
            }
            is AgentRunnerSettings.Gemini -> {
                val b = resolveGeminiBinding(target); val sys = geminiSystem(target, input.workspacePrefix)
                val compat = isSameGeminiDomain(source, target); val projInv = if (compat) prior else maxHistoryPosition(prior, handoffThrough)
                val inv = if (compat || !input.window.hasAnyUnmaskedPrivate(prior)) prior else maxHistoryPosition(prior, handoffThrough)
                val scope = computeGeminiProjectionScope(agentId, rc.value, target, b.target, sys, geminiTools, input.window, projInv)
                val full = projectGeminiWindowOrNull(input.window, agentId, rc.value, scope, settled = settled)
                val cap = b.effectiveWindow?.takeIf { it > 0L }; val reval: suspend () -> Unit = { b.requireSame(resolveGeminiBinding(target)) }
                if (full != null && (cap == null || estimateGeminiInputTokens(sys, geminiTools, full) < cap))
                    SwitchWindowPlan.Apply(target.withInvalidThrough(inv), null, compat && settled.isEmpty() && canReuseGeminiSwitchCursor(input.window, agentId, rc.value, scope, cap, sys, geminiTools), reval)
                else {
                    val through = input.boundary.head ?: throw SwitchMinimumCapacityExceeded("The target cannot fit its fixed request.")
                    val ptr = handoffPointer(through, settledInt, settled.size)
                    val sel = selectPortableHandoff(input.window.responsesSlots(settled, WindowBranch(agentId, rc), pendingEmptyAtGroup), ptr, LocalCompactionCause.HardOverflow, cap, null, null, false, true, inv) { geminiCost(agentId, rc.value, ptr, sys, it) }
                    if (sel is LocalCompactionPlan.Selected) SwitchWindowPlan.Apply(target.advanceWindow().withInvalidThrough(inv), sel.checkpoint, false, reval)
                    else throw SwitchMinimumCapacityExceeded("The target cannot fit its fixed request and history pointer.")
                }
            }
            is AgentRunnerSettings.Acp -> {
                val inv = if (!input.window.hasAnyUnmaskedPrivate(prior)) prior else maxHistoryPosition(prior, handoffThrough)
                val src = source.runner as? AgentRunnerSettings.Acp; val cur = input.acpCursor
                val reusable = settled.isEmpty() && src != null && cur != null && source.cwd == target.cwd && cur.cwd == target.cwd &&
                    src.providerConfig.value.clientConfigId == dst.providerConfig.value.clientConfigId && cur.clientConfigId == dst.providerConfig.value.clientConfigId && src.acpRecoverableKeys() == dst.acpRecoverableKeys()
                if (reusable) SwitchWindowPlan.Apply(target.withInvalidThrough(inv), null, true) else {
                    val pText = acpPrefixText(input.prefix, target); val ev = input.window.responsesSlots(settled, WindowBranch(agentId, rc), pendingEmptyAtGroup)
                    if (ev.work.none { it.item is UnknownWork } && estimateAcpDirectBytes(pText, agentId, rc.value, input.window, settled) <= AcpMaxPromptBytes) SwitchWindowPlan.Apply(target.withInvalidThrough(inv), null, false)
                    else {
                        val through = input.boundary.head ?: throw SwitchMinimumCapacityExceeded("The minimum ACP history prompt exceeds the transport limit.")
                        val sel = selectPortableHandoff(ev, handoffPointer(through, settledInt, settled.size), LocalCompactionCause.HardOverflow, AcpMaxPromptBytes + 1L, null, null, false, true, inv) { estimateAcpPointBytes(pText, agentId, rc.value, it) }
                        if (sel is LocalCompactionPlan.Selected) SwitchWindowPlan.Apply(target.advanceWindow().withInvalidThrough(inv), sel.checkpoint, false)
                        else throw SwitchMinimumCapacityExceeded("The minimum ACP history prompt exceeds the transport limit.")
                    }
                }
            }
        }
    } catch (f: Exception) { mapSwitchRejection(f) }

    private suspend fun responsesCtx(s: KodexAgentSettings, r: AgentRunnerSettings.Responses, p: AgentContextPrefixSource) =
        resolveResponsesBinding(s, providerResolver(r.providerConfig.providerId), false, BindingEntry.MaintenanceCheck).let { Triple(it, prefixOrEmpty { p.resolve(s).renderBuiltIn() }, it.price(0L)) }
    private fun responsesWindow(s: KodexAgentSettings, b: ResponsesBinding, prefix: String, agentId: AgentId, rc: RevertClock, w: ModelWindow) =
        ResponsesWindow(s, b.config, b.protocol, prefix, toolSpecs, agentId, rc.value, w.checkpoint?.position, s.privateInvalidThrough, b.executionTarget.privateBindingGeneration)
    private fun geminiCost(agentId: AgentId, rc: Long, ptr: CompactionPoint.Handoff, sys: String, pt: CompactionPoint): Long? =
        projectGeminiWindowOrNull(ModelWindow(IndexedAgentCommit(Math.incrementExact(ptr.throughCommitIndex), pt), emptyList()), agentId, rc, null)?.let { estimateGeminiInputTokens(sys, geminiTools, it) }
    private suspend fun acpPrefixText(source: AgentContextPrefixSource, settings: KodexAgentSettings): String =
        if (!injectKodexSystemPrompt) "" else prefixOrEmpty { source.resolve(settings, false).renderAcp() }
    private suspend fun planGeminiLocal(
        agentId: AgentId, input: ModelInput, through: HistoryPosition, cause: LocalCompactionCause, settled: List<AgentCommit.CompletedTool>,
        interruptedPending: Boolean, incomingEvents: List<AgentCommit.Steerable>, rejectedCost: Long?, allowBareHandoff: Boolean,
        pendingEmptyAtGroup: (Long) -> Boolean, overrideInvalid: HistoryPosition?,
    ): LocalCompactionPlan {
        val s = input.settings; val b = resolveGeminiBinding(s); val sys = geminiSystem(s, input.workspacePrefix); val rc = input.boundary.frontier.revertClock.value
        val scope = computeGeminiProjectionScope(agentId, rc, s, b.target, sys, geminiTools, input.window, overrideInvalid)
        val inc = incomingEvents.takeIf { it.isNotEmpty() }?.let { evs ->
            projectGeminiWindowOrNull(ModelWindow(null, evs.mapIndexed { i, c -> IndexedAgentCommit(1L, c, partIndex = i) }), agentId, rc, null)?.let { estimateGeminiInputTokens("", emptyList(), it) }
                ?: estimateHistoryItemsTokens(evs.flatMap { it.toResponseHistoryItems() })
        } ?: 0L
        val cur = projectGeminiWindowOrNull(input.window, agentId, rc, scope, settled = settled)?.let { full ->
            maxOf(estimateGeminiInputTokens(sys, geminiTools, full), if (b.target.store) resolveGeminiContinuation(input.window, agentId, rc, scope, settled)?.let { estimateGeminiInputTokens(sys, geminiTools, it.input) } ?: 0L else 0L)
        }
        val cap = listOfNotNull(b.effectiveWindow?.takeIf { it > 0L }?.let { (it - inc).coerceAtLeast(0L) }, rejectedCost?.let { (it - inc).coerceAtLeast(1L) }).minOrNull()
        val th = b.threshold?.takeIf { it > 0L }
        if (cause == LocalCompactionCause.SoftAuto && cur != null && (cap == null || cur < cap) && (th == null || saturatingAdd(cur, inc) < th)) return LocalCompactionPlan.Unchanged
        val ptr = handoffPointer(through, interruptedPending, settled.size); val nextInv = overrideInvalid.takeIf { it != s.privateInvalidThrough }
        return selectPortableHandoff(input.window.responsesSlots(settled, WindowBranch(agentId, RevertClock(rc)), pendingEmptyAtGroup), ptr, cause, cap, if (cause == LocalCompactionCause.SoftAuto) th?.let { (it - inc).coerceAtLeast(1L) } else null, cur, cur != null && nextInv == null, allowBareHandoff, nextInv) { geminiCost(agentId, rc, ptr, sys, it) }
    }
    private suspend fun resolveGeminiBinding(settings: KodexAgentSettings): GeminiBindingSpec {
        val cfg = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value
        val target = geminiProviderResolver(cfg.providerId)?.takeIf { it.providerId == cfg.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null } ?: throw ProviderUnavailableException(cfg.providerId)
        val row = target.catalogRow(cfg.model) ?: throw ProviderUnavailableException(cfg.providerId, "Gemini model unavailable. Refresh the catalog or select another model.")
        val proj = row.projection ?: projectCatalogModelRow(row.model, row.source, null, emptyList())
        val admitted = when (val res = admitGeminiRow(cfg, row)) {
            is GeminiRowResult.Admitted -> res.config
            is GeminiRowResult.Rejected -> when (res.reason) { GeminiRowFailure.ThinkingLevelUnsupported -> throw ProviderUnavailableException(cfg.providerId, "Unsupported Gemini thinking level for this model.") }
        }
        return GeminiBindingSpec(admitted, target, row.source, proj.effectiveContextWindow, proj.compactionThreshold)
    }
}

private data class GeminiBindingSpec(val config: LlmConfig.Gemini, val target: GeminiExecutionTarget, val rowSource: ModelCatalogRowSource, val effectiveWindow: Long?, val threshold: Long?) {
    fun requireSame(o: GeminiBindingSpec) {
        if (o.config != config || o.rowSource != rowSource || o.effectiveWindow != effectiveWindow || o.threshold != threshold || o.target.providerId != target.providerId || o.target.privateBindingGeneration != target.privateBindingGeneration || o.target.catalogIdentity !== target.catalogIdentity || o.target.apiKey != target.apiKey || o.target.store != target.store)
            throw ProviderUnavailableException(config.providerId, "Gemini binding changed. Refresh the catalog or select another model.")
    }
}
private fun canReuseGeminiSwitchCursor(window: ModelWindow, agentId: AgentId, rc: Long, scope: GeminiProjectionScope, cap: Long?, sys: String, tools: List<JsonObject>): Boolean {
    if (!scope.store || !scope.bound) return false
    resolveGeminiContinuation(window, agentId, rc, scope)?.let { return cap == null || estimateGeminiInputTokens(sys, tools, it.input) < cap }
    val latest = window.suffix.lastOrNull { it.commit is Continuation } ?: return false
    val cursor = latest.activeContinuationAfter(window.checkpoint?.position) ?: return false
    val origin = window.suffix.singleOrNull { it.commitIndex == latest.commitIndex && it.commit is StableGeminiModelSteps } ?: return false
    if (!scope.allowsStoredContinuation(cursor.scope, latest.position) || origin.position >= latest.position || !scope.allows((origin.commit as StableGeminiModelSteps).scope, origin.position)) return false
    if (window.suffix.any { it.commitIndex == latest.commitIndex && it.position > latest.position && (it.commit.commitType in CommitType.IndexCommitTypes || it.commit.commitType in CommitType.WorkCommitTypes || it.commit is StableGeminiModelSteps) }) return false
    return computeGeminiWindowDigest(window, through = latest.position) == cursor.historyDigest && projectGeminiWindowOrNull(window, agentId, rc, scope, after = latest.position)?.isEmpty() == true
}
private fun mapSwitchRejection(f: Exception): SwitchWindowPlan = when (f) {
    is ProviderUnavailableException, is SwitchContextUnavailable -> SwitchWindowPlan.Rejected(SwitchLlmRejection.TargetUnavailable.name, f.message ?: "Target unavailable.", true, f)
    is SwitchMinimumCapacityExceeded -> SwitchWindowPlan.Rejected(SwitchLlmRejection.MinimumCapacityExceeded.name, f.message ?: "Target minimum capacity exceeded.", false, f)
    is SwitchTargetUnsupportedException, is ReplayProjectionFailure -> SwitchWindowPlan.Rejected(SwitchLlmRejection.Unsupported.name, f.message ?: "Target unsupported.", false, f)
    else -> throw f
}
private fun mapResponsesPlan(plan: ResponsesHandoffPlan, cause: LocalCompactionCause): LocalCompactionPlan = when (plan) {
    is ResponsesHandoffPlan.Selected -> LocalCompactionPlan.Selected(plan.checkpoint, plan.projectedCost, plan.nextPrivateInvalidThrough)
    is ResponsesHandoffPlan.RevokeOnly -> LocalCompactionPlan.RevokeOnly(plan.dropPreviousResponseId, plan.nextPrivateInvalidThrough)
    is ResponsesHandoffPlan.Refused -> plan.refusal.let { r ->
        val minCap = r.message.contains("budget", true) || r.message.contains("capacity", true)
        if (cause == LocalCompactionCause.SoftAuto || (cause == LocalCompactionCause.Manual && !minCap && r.cause == null)) LocalCompactionPlan.Unchanged
        else LocalCompactionPlan.Refused(r.message, minCap || cause == LocalCompactionCause.HardOverflow, r.cause)
    }
}
private suspend fun prefixOrEmpty(resolve: suspend () -> String): String = try { resolve() } catch (f: ContextScanRejected) { f.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }; "" }
private suspend fun geminiSystem(s: KodexAgentSettings, p: AgentContextPrefixSource): String = listOf(s.instructions, prefixOrEmpty { p.resolve(s).renderBuiltIn() }).filter(String::isNotBlank).joinToString("\n\n")
private fun isSameGeminiDomain(s: KodexAgentSettings, t: KodexAgentSettings): Boolean = (s.runner as? AgentRunnerSettings.Gemini)?.providerConfig?.value?.let { a -> (t.runner as? AgentRunnerSettings.Gemini)?.providerConfig?.value?.let { b -> a.providerId == b.providerId && a.model == b.model && s.cwd == t.cwd } } == true
private fun AgentRunnerSettings.Acp.acpRecoverableKeys(): Set<String> = if (frozenDefaultModel != null) providerConfig.value.overrides.keys + "model" else providerConfig.value.overrides.keys
private fun ModelWindow.hasAnyUnmaskedPrivate(b: HistoryPosition?): Boolean = (checkpoint?.let { (b == null || it.position > b) && (it.commit.containsPrivateContent() || it.commit is StableGeminiModelSteps || it.commit is Continuation.Gemini) } == true) || suffix.any { (b == null || it.position > b) && (it.commit.containsPrivateContent() || it.commit is StableGeminiModelSteps || it.commit is Continuation.Gemini) }
@OptIn(ExperimentalUuidApi::class) private fun KodexAgentSettings.advanceWindow(): KodexAgentSettings = copy(windowNumber = windowNumber + 1, previousWindowId = windowId, windowId = Uuid.generateV7().toString())
private fun KodexAgentSettings.withInvalidThrough(b: HistoryPosition?): KodexAgentSettings = if (privateInvalidThrough == b) this else copy(privateInvalidThrough = b)
private fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
private fun toGeminiTool(tool: ToolSpec): JsonObject? = when (tool) {
    is ResponsesApiTool -> buildJsonObject { put("type", "function"); put("name", tool.name); put("description", tool.description); put("parameters", Json.encodeToJsonElement(ResponsesApiTool.serializer(), tool).jsonObject["parameters"] ?: error("Local tool is missing its parameter schema.")) }
    is FreeformTool -> if (tool.name != ApplyPatchTools.Name) null else buildJsonObject { put("type", "function"); put("name", tool.name); put("description", "Edit files. Only argument: patch (string). ${tool.format.syntax} ${tool.format.type}:\n${tool.format.definition}"); putJsonObject("parameters") { put("type", "object"); putJsonObject("properties") { putJsonObject("patch") { put("type", "string") } }; putJsonArray("required") { add("patch") } } }
    is ResponsesApiNamespace -> null
}
