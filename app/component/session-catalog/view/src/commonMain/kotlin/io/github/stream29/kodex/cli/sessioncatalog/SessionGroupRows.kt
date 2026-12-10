package io.github.stream29.kodex.cli.sessioncatalog

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogState
import io.github.stream29.kodex.app.sessioncatalog.contract.key
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

internal const val UnboundEnvironmentTitle: String = "Unbound environment"

internal fun SessionGroupsState.rows(
    focus: SessionGroupFocus?,
    environments: List<EnvironmentDescriptor> = emptyList(),
    clientNames: Map<String, String> = emptyMap(),
): List<SessionGroupRow> {
    val groups = visibleGroups ?: return listOf(SessionGroupRow.Loading)
    val envById = environments.associateBy { it.environmentId.value }
    val environmentIds = groups.map { it.environmentId }.distinct()
    if (environmentIds.isEmpty()) return listOf(SessionGroupRow.Empty)
    val groupsByEnv = groups.groupBy { it.environmentId }
    return buildList {
        environmentIds.forEach { envId ->
            val envGroups = groupsByEnv[envId].orEmpty()
            val descriptor = envById[envId]
            val envLabel = environmentLabel(envId, descriptor)
            val envTitle = envLabel ?: UnboundEnvironmentTitle
            val envExpanded = isEnvironmentExpanded(envId, focus)
            add(
                SessionGroupRow.EnvironmentHeader(
                    environmentId = envId,
                    title = envTitle,
                    status = descriptor?.status,
                    expanded = envExpanded,
                    hasRunning = envGroups.any { it.hasRunning },
                    directoryCount = envGroups.size,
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
                add(
                    SessionGroupRow.Header(
                        cwd = cwd,
                        title = title,
                        subtitle = subtitle,
                        expanded = expanded,
                        hasRunning = group.hasRunning,
                        environmentId = envId,
                        environmentLabel = envLabel,
                        environmentStatus = descriptor?.status,
                    ),
                )
                if (!expanded) return@groupRows
                val page = pages[key]
                if (page == null) {
                    add(SessionGroupRow.LoadingEntries(cwd, envId))
                    return@groupRows
                }
                val all = key in expandedLimitGroups
                val entries = if (all) page.entries else page.entries.take(5)
                entries.forEach { entry ->
                    add(SessionGroupRow.Entry(
                        cwd, entry.withDisplayMetadata(descriptor, clientNames), focus?.rootAgentId == entry.rootAgentId, envId,
                    ))
                }
                val hidden = page.hiddenCount + (page.entries.size - entries.size)
                if (all) add(SessionGroupRow.Limit(cwd, null, envId))
                else if (hidden > 0) add(SessionGroupRow.Limit(cwd, hidden, envId))
            }
        }
    }
}

internal fun TasksCatalogState.rows(
    selected: AgentId?,
    environments: List<EnvironmentDescriptor> = emptyList(),
    clientNames: Map<String, String> = emptyMap(),
): List<SessionGroupRow> {
    val taskGroups = groups ?: return listOf(SessionGroupRow.Loading)
    val envById = environments.associateBy { it.environmentId.value }
    return buildList {
        if (taskGroups.all { it.rows.isEmpty() }) add(SessionGroupRow.Empty)
        for (group in taskGroups) {
            add(SessionGroupRow.TaskHeader(group.status, group.title, group.rows.size))
            if (group.rows.isEmpty()) continue
            val rowsByEnv = group.rows.groupBy { it.environmentId }
            rowsByEnv.forEach envRows@{ (envId, envEntries) ->
                val descriptor = envById[envId]
                val envLabel = environmentLabel(envId, descriptor)
                val envTitle = envLabel ?: UnboundEnvironmentTitle
                val envStatus = descriptor?.status ?: when {
                    envId.isBlank() -> null
                    envEntries.any { it.offline } -> EnvironmentStatus.Offline
                    else -> EnvironmentStatus.Online
                }
                val envKey = TaskEnvironmentKey(status = group.status, environmentId = envId)
                val expanded = isEnvironmentExpanded(envKey)
                add(
                    SessionGroupRow.TaskEnvironmentHeader(
                        status = group.status,
                        environmentId = envId,
                        title = envTitle,
                        environmentStatus = envStatus,
                        expanded = expanded,
                        hasRunning = envEntries.any { it.running },
                        taskCount = envEntries.size,
                    ),
                )
                if (!expanded) return@envRows
                for (entry in envEntries) {
                    add(
                        SessionGroupRow.Entry(
                            cwd = entry.cwd,
                            entry = entry.withDisplayMetadata(descriptor, clientNames),
                            selected = entry.rootAgentId == selected,
                            environmentId = entry.environmentId,
                            taskStatus = group.status,
                            environmentLabel = envLabel,
                        ),
                    )
                }
            }
        }
    }
}

internal data class SessionDirectoryLabel(val title: String, val subtitle: String?)

private fun SessionCatalogRow.withDisplayMetadata(
    descriptor: EnvironmentDescriptor?,
    clientNames: Map<String, String>,
): SessionCatalogRow = copy(
    clientName = clientConfigId?.let(clientNames::get) ?: clientName,
    environmentDisplayName = descriptor?.displayName?.takeIf(String::isNotBlank) ?: environmentDisplayName,
)

private fun environmentLabel(environmentId: String, descriptor: EnvironmentDescriptor?): String? =
    descriptor?.displayName?.takeIf(String::isNotBlank) ?: environmentId.takeIf(String::isNotBlank)

/** Exact keys remain unchanged; paths are parsed only to choose display labels. */
internal fun groupLabels(cwds: List<String?>): Map<String?, SessionDirectoryLabel> {
    val pathsByTitle = cwds.groupBy(::directoryTitle)
    return buildMap {
        pathsByTitle.forEach { (title, paths) ->
            if (paths.size == 1) {
                put(paths.single(), SessionDirectoryLabel(title, null))
                return@forEach
            }
            val candidates = paths.associateWith { it?.let(::parentSuffixes).orEmpty() }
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

private fun directoryTitle(path: String?): String {
    if (path == null) return "No directory"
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
