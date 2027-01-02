package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionMergeResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.IdentifiedLiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.PendingReply
import io.github.stream29.kodex.app.sessioncatalog.contract.composeAgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitle
import io.github.stream29.kodex.app.sessioncatalog.contract.pendingReply
import io.github.stream29.kodex.app.sessioncatalog.contract.visibleUpdatedAt
import io.github.stream29.kodex.cli.app.ProjectedSubagentsSidebarViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

public actual fun AgentSummary.subagentMainStatus(): SubagentMainStatus? = when (displayRunning) {
    true -> SubagentMainStatus.Running
    null -> null
    false -> when (val position = durablePosition) {
        AgentStateValue.Completed.Success -> SubagentMainStatus.Success
        is AgentStateValue.Completed.Failure ->
            if (position.cancelled) SubagentMainStatus.Cancelled else SubagentMainStatus.Failed
        AgentStateValue.Empty, AgentStateValue.UserMessage, AgentStateValue.AssistantMessage,
        AgentStateValue.ToolCompleted, AgentStateValue.Resuming, is AgentStateValue.ToolPending ->
            SubagentMainStatus.Completed
        null, AgentStateValue.ExternalWrite, AgentStateValue.Compacting, is AgentStateValue.RequestResponse,
        is AgentStateValue.Running, is AgentStateValue.AwaitPending -> null
    }
}

public actual fun DurableAgentState.subagentMainStatus(live: LiveTurnState?): SubagentMainStatus? = when {
    live is LiveTurnState.Active || durablePhase == DurablePhase.AwaitPending -> SubagentMainStatus.Running
    live == null -> null
    else -> when (durablePhase) {
        DurablePhase.CompletedSuccess -> SubagentMainStatus.Success
        DurablePhase.CompletedFailure -> SubagentMainStatus.Failed
        DurablePhase.CompletedCancelled -> SubagentMainStatus.Cancelled
        DurablePhase.Empty,
        DurablePhase.UserMessage,
        DurablePhase.AssistantCommentary,
        DurablePhase.ToolCompleted,
        DurablePhase.Resuming,
        DurablePhase.ToolPending,
        -> SubagentMainStatus.Completed
        DurablePhase.AwaitPending -> SubagentMainStatus.Running
    }
}

public actual fun AgentProjection.subagentMainStatus(): SubagentMainStatus? =
    durable.subagentMainStatus(live)

internal val AgentSummary.canResumeSubagent: Boolean
    get() = running == false && displayRunning == false && durablePosition is AgentStateValue.Completed

internal val AgentSummary.isRequiredSubagent: Boolean
    get() = awaitingEvent == true || running == true || displayRunning != false

public actual fun SubagentsSidebarState.Ready.pageControls(target: SubagentsQuery): SubagentPageControls? {
    if (refreshing || failure != null || query != target) return null
    return SubagentPageControls(
        showMoreCount = hiddenCompletedCount.takeIf {
            query.includeCompleted && it > 0 && query.completedLimit < Int.MAX_VALUE
        },
        showLess = query.includeCompleted && query.completedLimit > SubagentsQuery().completedLimit,
    )
}

public actual fun partitionPersonalDirectSubagents(
    parentAgentId: AgentId,
    entities: Collection<ProjectedSubagentEntity>,
    historyChildIds: List<AgentId>?,
    activeAgents: Collection<AgentProjection>,
): DirectSubagentsPartition {
    val byId = LinkedHashMap<AgentId, ProjectedSubagentEntity>(entities.size + activeAgents.size)
    for (entity in entities) {
        if (entity.identity.parentAgentId != parentAgentId || entity.agentId == parentAgentId) continue
        val existing = byId[entity.agentId]
        if (existing == null || shouldReplaceEntity(existing, entity)) {
            byId[entity.agentId] = entity
        }
    }
    for (active in activeAgents) {
        if (active.identity.parentAgentId != parentAgentId || active.identity.agentId == parentAgentId) continue
        val existing = byId[active.identity.agentId]
        val incoming = ProjectedSubagentEntity.fromProjection(active)
        if (existing == null || active.durable.durableVersion >= existing.durable.durableVersion) {
            byId[active.identity.agentId] = incoming
        } else if (existing.projection == null && active.live is LiveTurnState.Active) {
            val merged = composeAgentProjection(
                durable = existing.durable,
                live = IdentifiedLiveTurnState(identity = existing.identity, state = active.live),
            )
            if (merged is AgentProjectionMergeResult.Accepted) {
                byId[active.identity.agentId] = ProjectedSubagentEntity(
                    durable = existing.durable,
                    projection = merged.projection,
                )
            }
        }
    }

    val required = byId.values
        .filter { it.isRequiredDirectChild }
        .sortedBy { it.agentId.value }

    val requiredIds = required.mapTo(HashSet(required.size)) { it.agentId }

    val historyCandidates = if (historyChildIds != null) {
        val selected = LinkedHashMap<AgentId, ProjectedSubagentEntity>(historyChildIds.size)
        for (childId in historyChildIds) {
            if (childId in requiredIds) continue
            val entity = byId[childId] ?: continue
            if (entity.isRequiredDirectChild) continue
            selected[childId] = entity
        }
        selected.values
    } else {
        byId.values.filter { it.agentId !in requiredIds && !it.isRequiredDirectChild }
    }

    val history = historyCandidates.sortedBy { entity ->
        DurableSortKey.ActivityAtDescAgentKey.fromDurable(entity.durable)
    }

    return DirectSubagentsPartition(
        parentAgentId = parentAgentId,
        required = required,
        history = history,
    )
}

public actual fun projectNormalizedSubagentRows(
    parentAgentId: AgentId,
    selectedCwd: AgentCwd?,
    entities: List<ProjectedSubagentEntity>,
    environments: List<EnvironmentDescriptor>,
    allowResume: Boolean,
): List<SubagentRow> {
    val valid = entities.filter { it.identity.parentAgentId == parentAgentId && it.agentId != parentAgentId }
    val titles = disambiguateRawTitles(
        valid.map { entity ->
            val rawName = entity.durable.name?.takeIf(String::isNotBlank) ?: "Agent #${entity.agentId.value}"
            entity.agentId to rawName
        },
    )
    val descriptors = environments.associateBy { it.environmentId.value }
    return valid.map { entity ->
        val durable = entity.durable
        val live = entity.live
        val cwd = durable.cwd
        val descriptor = descriptors[cwd.environmentId]
        val name = descriptor?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel
        SubagentRow(
            agentId = entity.agentId,
            title = titles.getValue(entity.agentId),
            mainStatus = durable.subagentMainStatus(live),
            awaitingEvent = durable.awaitingEvent,
            pendingTools = live is LiveTurnState.Idle && durable.durablePhase == DurablePhase.ToolPending,
            awaitingParentReply = entity.awaitingParentReply,
            environmentName = name,
            environmentIssue = when (descriptor?.status) {
                EnvironmentStatus.Online -> null
                EnvironmentStatus.Offline -> SubagentEnvironmentIssue.Offline
                EnvironmentStatus.Revoked -> SubagentEnvironmentIssue.Revoked
                null -> null
            },
            directory = cwd.path,
            workspaceDifference = difference(selectedCwd, cwd, name),
            createdAt = durable.createdAt,
            updatedAt = durable.updatedAt,
            visibleUpdatedAt = durable.updatedAt?.takeIf { live is LiveTurnState.Idle && !durable.awaitingEvent },
            hasCompletion = durable.durablePhase.isCompleted,
            canResume = allowResume && entity.canResumeSubagent,
            activityAt = durable.activityAt,
        )
    }
}

internal fun orderLegacySubagentSummaries(
    parentAgentId: AgentId,
    summaries: Collection<AgentSummary>,
): List<AgentSummary> {
    val uniqueById = LinkedHashMap<AgentId, AgentSummary>(summaries.size)
    for (summary in summaries) {
        if (summary.agentId == parentAgentId || summary.parentAgentId?.value != parentAgentId) continue
        uniqueById[summary.agentId] = summary
    }
    val required = uniqueById.values
        .filter { it.isRequiredSubagent }
        .sortedBy { it.agentId.value }
    val requiredIds = required.mapTo(HashSet(required.size)) { it.agentId }
    val history = uniqueById.values
        .filter { it.agentId !in requiredIds }
        .sortedWith(AgentSummaryHistoryOrder)
    return if (required.isEmpty()) history
    else if (history.isEmpty()) required
    else ArrayList<AgentSummary>(required.size + history.size).apply {
        addAll(required)
        addAll(history)
    }
}

internal fun SubagentsSidebarState.Ready.visibleNormalizedSubagents(
    target: SubagentsQuery,
): List<ProjectedSubagentEntity> {
    val entitiesById = isolatedChildren ?: return emptyList()
    val historyLimit = effectiveCompletedLimit(target)
    val candidates = childIds.distinct().mapNotNull { id ->
        entitiesById[id]?.takeIf { it.agentId == id && id != agentId && it.identity.parentAgentId == agentId }
    }
    val partition = partitionPersonalDirectSubagents(
        parentAgentId = agentId,
        entities = candidates,
    )
    if (historyLimit <= 0 || partition.history.isEmpty()) return partition.required
    return ArrayList<ProjectedSubagentEntity>(partition.required.size + minOf(partition.history.size, historyLimit)).apply {
        addAll(partition.required)
        addAll(partition.history.take(historyLimit))
    }
}

internal fun SubagentsSidebarState.Ready.visibleSubagents(
    target: SubagentsQuery,
    readSummary: (AgentId) -> AgentSummary?,
): List<AgentSummary> {
    val historyLimit = effectiveCompletedLimit(target)
    val reader: (AgentId) -> AgentSummary? = when {
        mode == SubagentsObservationMode.Manager -> { id -> isolatedSummaries?.get(id) }
        isolatedSummaries != null -> { id -> isolatedSummaries[id] }
        else -> readSummary
    }
    val candidates = childIds.distinct().mapNotNull { id ->
        reader(id)?.takeIf { it.agentId == id && id != agentId && it.parentAgentId?.value == agentId }
    }
    val required = candidates
        .filter { it.isRequiredSubagent }
        .sortedBy { it.agentId.value }
    if (historyLimit <= 0) return required
    val requiredIds = required.mapTo(HashSet(required.size)) { it.agentId }
    val history = candidates
        .asSequence()
        .filter { it.agentId !in requiredIds }
        .sortedWith(AgentSummaryHistoryOrder)
        .take(historyLimit)
        .toList()
    return if (required.isEmpty()) history
    else if (history.isEmpty()) required
    else ArrayList<AgentSummary>(required.size + history.size).apply {
        addAll(required)
        addAll(history)
    }
}

public actual fun projectSubagentRows(
    ready: SubagentsSidebarState.Ready,
    target: SubagentsQuery,
    environments: List<EnvironmentDescriptor>,
    readSummary: (AgentId) -> AgentSummary?,
): List<SubagentRow> {
    if (ready.isolatedChildren != null) {
        val visible = ready.visibleNormalizedSubagents(target)
        val baseCwd = if (ready.mode == SubagentsObservationMode.Manager) {
            ready.selectedCwd
        } else {
            ready.selectedCwd ?: readSummary(ready.agentId)?.cwd?.value
        }
        return projectNormalizedSubagentRows(
            parentAgentId = ready.agentId,
            selectedCwd = baseCwd,
            entities = visible,
            environments = environments,
            allowResume = ready.allowResume,
        )
    }

    val visible = ready.visibleSubagents(target, readSummary)
    val titles = disambiguateRawTitles(visible.map { it.agentId to it.displayTitle() })
    val base = if (ready.mode == SubagentsObservationMode.Manager) {
        ready.selectedCwd
    } else {
        val selected = readSummary(ready.agentId)?.cwd
        if (selected == null) ready.selectedCwd else selected.value
    }
    val descriptors = environments.associateBy { it.environmentId.value }
    return visible.map { row ->
        val cwd = row.cwd?.value
        val descriptor = (cwd?.environmentId ?: row.environmentId)?.let(descriptors::get)
        val name = descriptor?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel
        SubagentRow(
            agentId = row.agentId,
            title = titles.getValue(row.agentId),
            mainStatus = row.subagentMainStatus(),
            awaitingEvent = row.awaitingEvent == true,
            pendingTools = row.displayRunning == false && row.durablePosition is AgentStateValue.ToolPending,
            awaitingParentReply = row.pendingReply == PendingReply.Parent,
            environmentName = name,
            environmentIssue = when (descriptor?.status) {
                EnvironmentStatus.Online -> null
                EnvironmentStatus.Offline -> SubagentEnvironmentIssue.Offline
                EnvironmentStatus.Revoked -> SubagentEnvironmentIssue.Revoked
                null -> if (row.online == false) SubagentEnvironmentIssue.Offline else null
            },
            directory = cwd?.path,
            workspaceDifference = difference(base, cwd, name),
            createdAt = row.createdAt?.value,
            updatedAt = row.updatedAt?.value,
            visibleUpdatedAt = row.visibleUpdatedAt(),
            hasCompletion = row.durablePosition is AgentStateValue.Completed,
            canResume = ready.allowResume && row.canResumeSubagent,
            activityAt = row.updatedAt?.value,
        )
    }
}

public actual fun createProjectedSubagentsSidebarViewModel(
    scope: CoroutineScope,
    selectedTab: StateFlow<AgentTabViewModel?>,
    personalSource: PersonalSubagentsProjectionSource?,
    managerSource: ManagerSubagentsSource?,
    modeForTab: (AgentTabViewModel) -> SubagentsObservationMode,
    resumeAgent: suspend (AgentId) -> Unit,
    navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
): SubagentsSidebarViewModel = ProjectedSubagentsSidebarViewModel(
    scope = scope,
    selectedTab = selectedTab,
    personalSource = personalSource,
    managerSource = managerSource,
    modeForTab = modeForTab,
    resumeAgent = resumeAgent,
    navigate = navigate,
)

public actual fun createManagerSubagentsSidebarViewModel(
    scope: CoroutineScope,
    selectedTab: StateFlow<AgentTabViewModel?>,
    managerSource: ManagerSubagentsSource,
    resumeAgent: suspend (AgentId) -> Unit,
    navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
): SubagentsSidebarViewModel = ProjectedSubagentsSidebarViewModel(
    scope = scope,
    selectedTab = selectedTab,
    personalSource = null,
    managerSource = managerSource,
    modeForTab = { SubagentsObservationMode.Manager },
    resumeAgent = resumeAgent,
    navigate = navigate,
)

private fun SubagentsSidebarState.Ready.effectiveCompletedLimit(target: SubagentsQuery): Int =
    if (query.includeCompleted && target.includeCompleted) {
        minOf(query.completedLimit, target.completedLimit).coerceAtLeast(0)
    } else 0

private fun shouldReplaceEntity(
    existing: ProjectedSubagentEntity,
    incoming: ProjectedSubagentEntity,
): Boolean = when {
    incoming.durable.durableVersion > existing.durable.durableVersion -> true
    incoming.durable.durableVersion < existing.durable.durableVersion -> false
    existing.projection == null && incoming.projection != null -> true
    else -> false
}

private val AgentSummaryHistoryOrder: Comparator<AgentSummary> = Comparator { a, b ->
    val timeCmp = compareNullableInstantDescNullsLast(a.updatedAt?.value, b.updatedAt?.value)
    if (timeCmp != 0) timeCmp else b.agentId.value.compareTo(a.agentId.value)
}

private fun compareNullableInstantDescNullsLast(a: Instant?, b: Instant?): Int = when {
    a == b -> 0
    a == null -> 1
    b == null -> -1
    else -> b.compareTo(a)
}

private fun disambiguateRawTitles(rows: List<Pair<AgentId, String>>): Map<AgentId, SubagentTitle> {
    val titles = rows.associate { (agentId, text) ->
        val suffix = "#${agentId.value}"
        val prefix = text.removeSuffix(suffix)
        val title = if (prefix != text && (prefix.isEmpty() || prefix.last().isWhitespace())) {
            val body = prefix.trimEnd()
            SubagentTitle(body, prefix.substring(body.length), suffix)
        } else SubagentTitle(text, "", "")
        agentId to title
    }.toMutableMap()
    // A newly appended suffix can collide with another user's literal title.
    while (true) {
        val groups = titles.keys.groupBy { id ->
            val title = titles.getValue(id)
            (title.prefix + title.separator + title.protectedSuffix).trim().lowercase().foldWhitespace()
        }
        var changed = false
        for (ids in groups.values) {
            if (ids.size < 2) continue
            for (id in ids) {
                val title = titles.getValue(id)
                if (title.protectedSuffix.isNotEmpty()) continue
                titles[id] = SubagentTitle(title.prefix, " ", "#${id.value}")
                changed = true
            }
        }
        if (!changed) return titles
    }
}

private fun String.foldWhitespace(): String = buildString {
    for (char in this@foldWhitespace) {
        if (!char.isWhitespace()) append(char)
        else if (lastOrNull() != ' ') append(' ')
    }
}

private fun difference(base: AgentCwd?, child: AgentCwd?, name: String): SubagentWorkspaceDifference? {
    if (base == null || child == null) return null
    if (base.environmentId != child.environmentId) {
        return SubagentWorkspaceDifference.DifferentEnvironment("$name:${child.path}")
    }
    val from = directoryKey(base.path)
    val to = directoryKey(child.path)
    if (from == to) return null
    return SubagentWorkspaceDifference.DifferentDirectory(relativePosix(from, to) ?: child.path)
}

private fun directoryKey(path: String): String {
    if (path.startsWith('/')) return path.trimEnd('/').ifEmpty { "/" }
    if (path.length >= 3 && (path[0] in 'A'..'Z' || path[0] in 'a'..'z')) {
        if (path[1] == ':' && path[2] in "\\/") {
            return path.substring(0, 3) + path.substring(3).trimEnd('\\', '/')
        }
    }
    if (path.startsWith("\\\\")) {
        val parts = path.drop(2).split('\\', '/', limit = 3)
        if (parts.size >= 2 && parts.take(2).all { it.isNotBlank() && it !in listOf(".", "..", "?") }) {
            return path.trimEnd('\\', '/')
        }
    }
    return path
}

private fun relativePosix(from: String, to: String): String? {
    fun segments(path: String): List<String>? {
        if (!path.startsWith('/')) return null
        if (path == "/") return emptyList()
        return path.drop(1).split('/').takeUnless { parts ->
            parts.any { it.isEmpty() || it == "." || it == ".." }
        }
    }
    val parent = segments(from) ?: return null
    val child = segments(to) ?: return null
    var shared = 0
    while (shared < minOf(parent.size, child.size) && parent[shared] == child[shared]) shared++
    if (shared == 0 && parent.isNotEmpty()) return to
    val up = if (shared == parent.size) listOf(".") else List(parent.size - shared) { ".." }
    return (up + child.drop(shared)).joinToString("/")
}
