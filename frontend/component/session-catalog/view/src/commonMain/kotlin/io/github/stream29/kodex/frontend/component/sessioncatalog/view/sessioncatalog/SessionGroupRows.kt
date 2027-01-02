package io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogState
import io.github.stream29.kodex.app.sessioncatalog.contract.hasError
import io.github.stream29.kodex.app.sessioncatalog.contract.hasDisplayRunning
import io.github.stream29.kodex.app.sessioncatalog.contract.key
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

private const val UnknownEnvironmentTitle = "Unknown"

public actual fun sessionCatalogMenuActions(
    row: CatalogPresentation,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    deleteEnabled: Boolean,
    onCopyId: (() -> Unit)?,
    onSetArchived: ((AgentId, Boolean) -> Unit)?,
): List<SessionCatalogMenuAction> = buildList {
    val id = row.agentId
    onCopyId?.let { add(SessionCatalogMenuAction("Copy session ID", it)) }
    if (row.summary.role == io.github.stream29.kodex.app.session.contract.AgentTabRole.Root) {
        onRename?.let { add(SessionCatalogMenuAction("Rename", it)) }
        onSetArchived?.let { archiveAction ->
            when (row.summary.lifecycle?.value) {
                SessionLifecycle.Active ->
                    add(SessionCatalogMenuAction("Archive", { archiveAction(id, true) }))
                is SessionLifecycle.Archived ->
                    add(SessionCatalogMenuAction("Unarchive", { archiveAction(id, false) }))
                SessionLifecycle.Scheduled, null -> Unit
            }
        }
        onDelete?.let {
            val enabled = deleteEnabled && row.summary.isIdleForDeletion
            add(SessionCatalogMenuAction("Delete", { if (enabled) it() }, enabled = enabled, destructive = true))
        }
    }
}

public actual fun sessionCatalogMenuInformationLines(
    row: CatalogPresentation,
    createdAt: String?,
    updatedAt: String?,
): List<String> = buildList {
    add(row.title)
    add("Session #${row.agentId.value}")
    val status = buildList {
        when (row.summary.lifecycle?.value) {
            SessionLifecycle.Active -> add("Active")
            SessionLifecycle.Scheduled -> add("Scheduled")
            is SessionLifecycle.Archived -> add("Archived")
            null -> Unit
        }
        if (row.summary.displayRunning == true) add("Running")
        if (row.summary.pendingReply == PendingReply.User) add("Awaiting reply")
        if (row.summary.awaitingEvent == true) add("Awaiting event")
        if (row.summary.hasError == true) add("Error")
        if (row.offline) add("Offline")
    }
    if (status.isNotEmpty()) add("Status: ${status.joinToString(", ")}")
    add("Environment: ${row.row.environmentLabel ?: UnknownEnvironmentTitle}")
    createdAt?.let { add("Created at: $it") }
    updatedAt?.let { add("Updated at: $it") }
}

internal fun SessionGroupsState.rows(
    focus: SessionGroupFocus?,
    environments: List<EnvironmentDescriptor> = emptyList(),
): List<SessionGroupRow> {
    val groups = visibleGroups ?: return failure?.rows() ?: listOf(SessionGroupRow.Loading)
    if (groups.isEmpty()) return failure?.rows() ?: listOf(SessionGroupRow.Empty)
    val envById = environments.associateBy { it.environmentId.value }
    val groupsByEnv = groups.groupBy { it.environmentId }
    return buildList {
        failure?.let { addAll(it.rows()) }
        groupsByEnv.forEach { (envId, envGroups) ->
            val descriptor = envById[envId]
            val envLabel = environmentLabel(descriptor)
            val envExpanded = isEnvironmentExpanded(envId, focus)
            val envAggregate = environmentAggregates[envId]
            val envHasDisplayRunning = envAggregate?.let { it.hasRunning || it.hasAwaitingEvent }
                ?: envGroups.any { it.hasDisplayRunning }
            val envHasError = envAggregate?.hasError ?: envGroups.any { it.hasError }
            val envDirectoryCount = envAggregate?.distinctCwdCount
                ?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt()
                ?: envGroups.size
            add(
                SessionGroupRow.EnvironmentHeader(
                    environmentId = envId,
                    title = envLabel,
                    status = descriptor?.status,
                    expanded = envExpanded,
                    hasDisplayRunning = envHasDisplayRunning,
                    directoryCount = envDirectoryCount,
                    hasError = envHasError,
                ),
            )
            if (!envExpanded) return@forEach
            // Disambiguate duplicate directory basenames only within the same environment.
            val labels = groupLabels(envGroups.map { it.cwd })
            envGroups.forEach groupRows@{ group ->
                val key = group.key
                val cwd = group.cwd
                val (title, subtitle) = labels.getValue(cwd)
                val expanded = isDirectoryExpanded(key, focus)
                val groupAggregate = groupAggregates[key]
                val groupHasDisplayRunning = groupAggregate?.let { it.hasRunning || it.hasAwaitingEvent }
                    ?: group.hasDisplayRunning
                val groupHasError = groupAggregate?.hasError ?: group.hasError
                add(
                    SessionGroupRow.Header(
                        cwd = cwd,
                        title = title,
                        subtitle = subtitle,
                        expanded = expanded,
                        hasDisplayRunning = groupHasDisplayRunning,
                        environmentId = envId,
                        environmentLabel = envLabel,
                        environmentStatus = descriptor?.status,
                        hasError = groupHasError,
                    ),
                )
                if (!expanded) return@groupRows
                val page = pages[key]
                if (page == null) {
                    add(SessionGroupRow.LoadingEntries(cwd, envId))
                    return@groupRows
                }
                val entries = visibleEntries(key)
                entries.forEach { entry ->
                    add(SessionGroupRow.Entry(
                        cwd, entry.agentId, focus?.rootAgentId == entry.agentId, envId, environmentStatus = descriptor?.status,
                        environmentLabel = envLabel,
                    ))
                }
                val hidden = if (groupAggregate != null) {
                    val distinctShown = entries.mapTo(HashSet(entries.size)) { it.agentId }.size.toLong()
                    (groupAggregate.total - distinctShown).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                } else {
                    page.hiddenCount + (page.entries.count { entry ->
                        entry.lifecycleKind?.let(::isLifecycleVisible) == true
                    } - entries.size)
                }
                if (hidden > 0) add(SessionGroupRow.Limit(cwd, hidden, envId))
                if (pageLimit(key) > 5) add(SessionGroupRow.Limit(cwd, null, envId))
            }
        }
    }
}

internal fun tasksCatalogRows(
    state: TasksCatalogState,
    selected: AgentId?,
    environments: List<EnvironmentDescriptor>,
): List<SessionGroupRow> {
    val idleGroup = state.groups?.firstOrNull { it.status == TaskSessionStatus.Idle }
    val authoritativeIdleTotal = state.totalIdleCount ?: state.bucketCounts?.idle?.total
    val effectiveHiddenIdleCount = if (authoritativeIdleTotal != null && idleGroup != null) {
        val loadedDistinctIdleIds = idleGroup.rows.mapTo(HashSet(idleGroup.rows.size)) { it.agentId }.size.toLong()
        (authoritativeIdleTotal - loadedDistinctIdleIds).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    } else {
        state.hiddenIdleCount.coerceAtLeast(0)
    }
    val canShowMore = effectiveHiddenIdleCount > 0
    val canShowLess = state.idleLimit > InitialTasksIdleLimit
    val taskGroups = state.groups?.filter { group ->
        val authoritativeTotal = state.bucketCounts?.get(group.status)?.total ?: group.effectiveCount
        group.rows.isNotEmpty() ||
            authoritativeTotal > 0L ||
            (group.status == TaskSessionStatus.Idle && (canShowMore || canShowLess))
    } ?: return state.failure?.rows() ?: listOf(SessionGroupRow.Loading)
    if (taskGroups.isEmpty()) return state.failure?.rows() ?: listOf(SessionGroupRow.Empty)
    val envById = environments.associateBy { it.environmentId.value }
    return buildList {
        state.failure?.let { addAll(it.rows()) }
        for (group in taskGroups) {
            val bucketTotal = (state.bucketCounts?.get(group.status)?.total ?: group.effectiveCount)
                .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            add(SessionGroupRow.TaskHeader(group.status, bucketTotal))
            val rowsByEnv = group.rows.groupBy { it.environmentId }
            rowsByEnv.forEach envRows@{ (envId, envEntries) ->
                val descriptor = envById[envId]
                val envLabel = environmentLabel(descriptor)
                val envStatus = descriptor?.status
                val envKey = TaskEnvironmentKey(status = group.status, environmentId = envId)
                val expanded = state.isEnvironmentExpanded(envKey)
                add(
                    SessionGroupRow.TaskEnvironmentHeader(
                        status = group.status,
                        environmentId = envId,
                        title = envLabel,
                        environmentStatus = envStatus,
                        expanded = expanded,
                        memberIds = envEntries.map { it.agentId },
                    ),
                )
                if (!expanded) return@envRows
                for (entry in envEntries) {
                    add(
                        SessionGroupRow.Entry(
                            cwd = entry.cwd,
                            agentId = entry.agentId,
                            environmentStatus = envStatus,
                            selected = entry.agentId == selected,
                            environmentId = entry.environmentId,
                            taskStatus = group.status,
                            environmentLabel = envLabel,
                        ),
                    )
                }
            }
            if (group.status == TaskSessionStatus.Idle) {
                if (canShowMore) add(SessionGroupRow.IdleLimit(effectiveHiddenIdleCount))
                if (canShowLess) add(SessionGroupRow.IdleLimit(null))
            }
        }
    }
}

private fun Throwable.rows() = listOf(
    SessionGroupRow.Failed(message?.takeIf(String::isNotBlank) ?: "Could not refresh the session catalog."),
    SessionGroupRow.Retry,
)

internal data class SessionDirectoryLabel(val title: String, val subtitle: String?)

private fun environmentLabel(descriptor: EnvironmentDescriptor?): String =
    descriptor?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentTitle

/** Exact keys remain unchanged; paths are parsed only to choose display labels. */
internal fun groupLabels(cwds: List<String>): Map<String, SessionDirectoryLabel> {
    val pathsByTitle = cwds.groupBy(::directoryTitle)
    return buildMap {
        pathsByTitle.forEach { (title, paths) ->
            if (paths.size == 1) {
                put(paths.single(), SessionDirectoryLabel(title, null))
                return@forEach
            }
            val candidates = paths.associateWith(::parentSuffixes)
            val frequencies = mutableMapOf<String, Int>()
            candidates.values.forEach { suffixes ->
                suffixes.forEach { suffix -> frequencies[suffix] = frequencies.getOrElse(suffix) { 0 } + 1 }
            }
            paths.forEach { path ->
                val subtitle = candidates.getValue(path).firstOrNull { frequencies[it] == 1 } ?: path
                put(path, SessionDirectoryLabel(title, subtitle))
            }
        }
    }
}

private fun directoryTitle(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isEmpty() || trimmed.length == 2 && trimmed[0].isLetter() && trimmed[1] == ':' && trimmed != path) {
        return path
    }
    return trimmed.substring(maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\')) + 1)
}

private val PathSegment = Regex("[^/\\\\]+")

private fun parentSuffixes(path: String): Set<String> {
    val trimmed = path.trimEnd('/', '\\')
    val basename = PathSegment.findAll(trimmed).lastOrNull() ?: return emptySet()
    val parentWithSeparator = trimmed.substring(0, basename.range.first)
    val parent = parentWithSeparator.trimEnd('/', '\\')
    return buildSet {
        PathSegment.findAll(parent).toList().asReversed().forEach { add(parent.substring(it.range.first)) }
        if (parentWithSeparator.isNotEmpty()) {
            // Keep the root distinguishable from a relative path. A drive-only
            // parent retains the original separator as part of its root.
            val driveRoot = parent.length == 2 && parent[0].isLetter() && parent[1] == ':'
            add(if (parent.isEmpty() || driveRoot) parentWithSeparator else parent)
        }
    }
}
