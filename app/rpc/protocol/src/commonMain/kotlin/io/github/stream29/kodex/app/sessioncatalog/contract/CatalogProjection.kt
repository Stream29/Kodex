package io.github.stream29.kodex.app.sessioncatalog.contract

public actual fun CatalogReadQuery.project(entries: List<UnifiedSessionEntry>): CatalogReadResult {
    require(isValid()) { "Invalid session catalog query." }
    val byKey = entries.groupBy { Key(it.environmentId, it.cwd) }
    fun page(key: Key, archived: Boolean, scheduled: Boolean, limit: Int): UnifiedSessionGroupPage {
        val visible = byKey[key].orEmpty().filter {
            (archived || !it.lifecycle.isArchived) && (scheduled || !it.lifecycle.isScheduled)
        }
        val shown = visible.take(limit)
        return UnifiedSessionGroupPage(key.environmentId, shown, visible.size - shown.size)
    }
    if (this is CatalogReadQuery.GroupPage) {
        return CatalogReadResult.GroupPage(page(
            Key(query.environmentId.trim(), query.cwd), query.includeArchived, query.includeScheduled,
            query.limit ?: DefaultCatalogPageLimit,
        ))
    }
    val groups = byKey.map { (key, rows) ->
        val partitions = rows.groupBy { it.lifecycle.kind }.mapValues { (_, part) ->
            UnifiedSessionGroupPartition(
                hasRunning = part.any { it.running },
                hasError = part.any { it.hasError },
                latestUpdatedAt = part.first().updatedAt,
                hasAwaitingEvent = part.any { it.awaitingEvent },
            )
        }
        UnifiedSessionGroupSummary(key.environmentId, key.cwd, partitions)
    }.sortedWith(
        compareByDescending<UnifiedSessionGroupSummary> { group ->
            group.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()
        }.thenBy { it.environmentId }.thenBy { it.cwd },
    )
    if (this !is CatalogReadQuery.View) return CatalogReadResult.GroupsOnly(groups)
    return CatalogReadResult.View(groups, expandedLimits(groups).map { (key, limit) ->
        Page(key, page(key, showArchived, showScheduled, limit))
    })
}
