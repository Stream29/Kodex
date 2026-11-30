package io.github.stream29.kodex.cli.sessioncatalog

import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import io.github.stream29.kodex.app.sessioncatalog.contract.key
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

internal fun SessionGroupsState.rows(
    focus: SessionGroupFocus?,
    environments: List<EnvironmentDescriptor> = emptyList(),
): List<SessionGroupRow> {
    val groups = visibleGroups ?: return listOf(SessionGroupRow.Loading)
    if (groups.isEmpty()) {
        return listOf(if (this.groups.orEmpty().isEmpty()) SessionGroupRow.Empty else SessionGroupRow.OnlyArchived)
    }
    val envById = environments.associateBy { it.environmentId.value }
    val showEnvironmentForAll = groups.any { it.environmentId != BuiltInLocalEnvironmentIdValue } ||
        groups.groupBy { it.cwd }.any { (_, matching) -> matching.size > 1 }
    val labels = sessionGroupLabels(groups.map { it.key }, envById)
    return buildList {
        groups.forEach { group ->
            val key = group.key
            val cwd = group.cwd
            val envId = group.environmentId
            val descriptor = envById[envId]
            val envLabel = if (showEnvironmentForAll || envId != BuiltInLocalEnvironmentIdValue) {
                descriptor?.displayName?.takeIf(String::isNotBlank) ?: envId
            } else {
                null
            }
            val (title, subtitle) = labels.getValue(key)
            val expanded = isExpanded(key, focus)
            val showArchived = includesArchived(group)
            add(
                SessionGroupRow.Header(
                    cwd = cwd,
                    title = title,
                    subtitle = subtitle,
                    expanded = expanded,
                    showArchived = showArchived,
                    hasRunning = group.hasRunning,
                    canToggleArchived = group.hasUnarchived,
                    environmentId = envId,
                    environmentLabel = envLabel,
                    environmentStatus = descriptor?.status,
                ),
            )
            if (!expanded) return@forEach
            val page = pages[key]
            if (page == null) {
                add(SessionGroupRow.LoadingEntries(cwd, envId))
                return@forEach
            }
            // Keep successful rows until the new request completes, but never
            // expose archived entries after the user disables their visibility.
            val visible = if (showArchived) page.entries else page.entries.filterNot { it.archived }
            val all = key in expandedLimitGroups
            val entries = if (all) visible else visible.take(5)
            entries.forEach { entry ->
                add(SessionGroupRow.Entry(cwd, entry, focus?.agentId == entry.rootAgentId, envId))
            }
            val hidden = page.hiddenCount + (visible.size - entries.size)
            if (all) add(SessionGroupRow.Limit(cwd, null, envId))
            else if (hidden > 0) add(SessionGroupRow.Limit(cwd, hidden, envId))
        }
    }
}

internal data class SessionDirectoryLabel(val title: String, val subtitle: String?)

/** Exact keys remain unchanged; paths and environments are used only to disambiguate display labels. */
internal fun sessionGroupLabels(
    keys: List<SessionGroupKey>,
    environments: Map<String, EnvironmentDescriptor> = emptyMap(),
): Map<SessionGroupKey, SessionDirectoryLabel> {
    val keysByTitle = keys.groupBy { directoryTitle(it.cwd) }
    return buildMap {
        keysByTitle.forEach { (title, matchingKeys) ->
            if (matchingKeys.size == 1) {
                val single = matchingKeys.single()
                val subtitle = if (single.environmentId != BuiltInLocalEnvironmentIdValue) {
                    formatEnvironmentBadge(single.environmentId, environments[single.environmentId])
                } else {
                    null
                }
                put(single, SessionDirectoryLabel(title, subtitle))
                return@forEach
            }
            val distinctPaths = matchingKeys.map { it.cwd }.distinct()
            val pathLabels = if (distinctPaths.size > 1) {
                groupLabels(distinctPaths)
            } else {
                emptyMap()
            }
            val keysByPath = matchingKeys.groupBy { it.cwd }
            matchingKeys.forEach { key ->
                val pathSubtitle = pathLabels[key.cwd]?.subtitle
                val samePathCount = keysByPath.getValue(key.cwd).size
                val subtitle = if (samePathCount > 1 || key.environmentId != BuiltInLocalEnvironmentIdValue) {
                    val envName = formatEnvironmentBadge(key.environmentId, environments[key.environmentId])
                    if (pathSubtitle != null) "$envName · $pathSubtitle" else envName
                } else {
                    pathSubtitle
                }
                put(key, SessionDirectoryLabel(title, subtitle))
            }
        }
    }
}

private fun formatEnvironmentBadge(environmentId: String, descriptor: EnvironmentDescriptor?): String {
    val baseName = descriptor?.displayName?.takeIf(String::isNotBlank) ?: environmentId
    return when (descriptor?.status) {
        EnvironmentStatus.Offline -> "$baseName (offline)"
        EnvironmentStatus.Revoked -> "$baseName (revoked)"
        EnvironmentStatus.Online, null -> baseName
    }
}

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
    if (path == null) return "未设置目录"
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
