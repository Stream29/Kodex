package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd

/** User-visible fields of a completed `set_cwd` call, without raw arguments or result JSON. */
public data class SetCwdHistoryPresentation(
    public val summary: String,
    public val from: String? = null,
    public val to: String? = null,
    public val failureReason: String? = null,
)

/** Projects user-visible `set_cwd` details from a strongly typed [StableSetCwd] commit. */
public expect fun StableSetCwd.setCwdHistoryPresentation(
    environmentNames: Map<String, String> = emptyMap(),
): SetCwdHistoryPresentation
