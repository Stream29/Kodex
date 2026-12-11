package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness

/** Reads all persisted sessions for fixture assertions, including archived and scheduled sessions. */
public suspend fun GlobalBusiness.readFixtureSessions(): List<UnifiedSessionEntry> =
    listSessionGroupHeads().flatMap { group ->
        listUnifiedSessionsInGroup(
            UnifiedSessionGroupQuery(group.environmentId, group.cwd, includeArchived = true, includeScheduled = true),
        ).entries
    }
