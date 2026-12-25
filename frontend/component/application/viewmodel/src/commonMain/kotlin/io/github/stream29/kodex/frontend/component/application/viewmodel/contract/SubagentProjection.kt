package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.SubagentsQuery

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

internal val AgentSummary.canResumeSubagent: Boolean
    get() = running == false && displayRunning == false && durablePosition is AgentStateValue.Completed

public actual fun SubagentsSidebarState.Ready.pageControls(target: SubagentsQuery): SubagentPageControls? {
    if (refreshing || failure != null || query != target) return null
    return SubagentPageControls(
        showMoreCount = hiddenCompletedCount.takeIf {
            query.includeCompleted && it > 0 && query.completedLimit < Int.MAX_VALUE
        },
        showLess = query.includeCompleted && query.completedLimit > SubagentsQuery().completedLimit,
    )
}

internal fun SubagentsSidebarState.Ready.visibleSubagents(
    target: SubagentsQuery,
    readSummary: (AgentId) -> AgentSummary?,
): List<AgentSummary> {
    var remaining = if (query.includeCompleted && target.includeCompleted) {
        minOf(query.completedLimit, target.completedLimit)
    } else 0
    return childIds.distinct().mapNotNull { id ->
        readSummary(id)?.takeIf { it.agentId == id && id != agentId && it.parentAgentId?.value == agentId }
    }.sortedWith(compareByDescending<AgentSummary> { it.updatedAt?.value }.thenByDescending { it.agentId.value })
        .filter { row ->
            when {
                row.displayRunning != false -> true
                remaining <= 0 -> false
                else -> {
                    remaining--
                    true
                }
            }
        }
}

public actual fun projectSubagentRows(
    ready: SubagentsSidebarState.Ready,
    target: SubagentsQuery,
    environments: List<EnvironmentDescriptor>,
    readSummary: (AgentId) -> AgentSummary?,
): List<SubagentRow> {
    val visible = ready.visibleSubagents(target, readSummary)
    val titles = disambiguate(visible)
    val selected = readSummary(ready.agentId)?.cwd
    val base = if (selected == null) ready.selectedCwd else selected.value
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
            canResume = row.canResumeSubagent,
        )
    }
}

private fun disambiguate(rows: List<AgentSummary>): Map<AgentId, SubagentTitle> {
    val titles = rows.associate { row ->
        val text = row.displayTitle()
        val suffix = "#${row.agentId.value}"
        val prefix = text.removeSuffix(suffix)
        val title = if (prefix != text && (prefix.isEmpty() || prefix.last().isWhitespace())) {
            val body = prefix.trimEnd()
            SubagentTitle(body, prefix.substring(body.length), suffix)
        } else SubagentTitle(text, "", "")
        row.agentId to title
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
