package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemTarget
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlinx.serialization.json.JsonElement

/** A lightweight title that can be rendered relative to the current session directory. */
public data class AcpHistoryTitle(
    public val text: String,
    public val path: String? = null,
    public val lineRange: String = "",
) {
    public fun display(cwd: String? = null): String {
        val base = cwd?.trimEnd('/')?.takeIf(String::isNotEmpty) ?: cwd
        val target = path?.let {
            when {
                base == null -> it
                base == it -> "."
                base == "/" -> it.removePrefix("/")
                it.startsWith("$base/") -> it.removePrefix("$base/")
                else -> it
            }
        }
        val singleLine = (if (target == null) text else "$text $target$lineRange")
            .replace('\r', ' ').replace('\n', ' ').trim()
        return if (singleLine.length <= 240) singleLine else singleLine.take(237).trimEnd() + "..."
    }
}

public expect fun acpHistoryTitle(
    title: String, kind: String?, summary: String?, rawInput: JsonElement?, locations: List<JsonElement>?,
): AcpHistoryTitle

public expect fun acpHistoryStatus(status: String, summary: String?, fallback: String): String

public expect fun StableAwaitEventResult.awaitHistoryStatus(): String

/**
 * Canonical stable tool summary mapping shared across collapsed headers and expanded tool views,
 * using the intent recorded by the tool call.
 */
public expect fun functionToolSummary(
    name: String,
    namespace: String?,
    failed: Boolean = false,
): String

public expect fun customToolSummary(
    name: String,
    namespace: String?,
    input: String,
    failed: Boolean = false,
): String

/**
 * Derives the canonical history target summary for this patch.
 *
 * Original hunk paths (`hunk.path`, never substituted with `movePath`) are
 * deduplicated in appearance order. When exactly one distinct path exists, the
 * filename after the last `/` and `\` is extracted, falling back to the raw
 * non-blank path and finally `"file"`, yielding
 * [PatchHistoryItemTarget.SingleFile]. Otherwise yields
 * [PatchHistoryItemTarget.FileCount] with the distinct path count.
 */
public expect fun Patch.toPatchHistoryTarget(): PatchHistoryItemTarget
