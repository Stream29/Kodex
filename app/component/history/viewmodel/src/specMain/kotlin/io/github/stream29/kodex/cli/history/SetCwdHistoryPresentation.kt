package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool

/** User-visible fields of a completed `set_cwd` call, without raw arguments or result JSON. */
public data class SetCwdHistoryPresentation(
    public val summary: String,
    public val from: String? = null,
    public val to: String? = null,
    public val failureReason: String? = null,
)

/** Returns null for all tools other than the built-in `set_cwd`. */
public expect fun StableJsonTool.setCwdHistoryPresentation(
    environmentNames: Map<String, String> = emptyMap(),
): SetCwdHistoryPresentation?
