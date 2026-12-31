package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Projects [ContextSavedPrefix] from the latest stored [KodexAgentSettings] part at a read head,
 * delegating sanitization and token estimation to [KodexAgentSettings.projectContextSavedPrefix].
 *
 * - ACP runners always report both `instructions` and `cwd` as [ContextFieldStatus.Absent].
 * - Built-in runners (`Responses`, `GeminiInteractions`) include `instructions` only when the raw
 *   stored string is non-blank and `cwd` using `cwd.path` only (never environment IDs, historical
 *   session names, goals, or provider configs).
 * - Eligible fields are sanitized once via [sanitizeContextInspectionText] and measured via
 *   `estimateSanitizedTextTokens`; a non-blank raw field that sanitizes to empty yields
 *   [ContextFieldStatus.Readable]`(0L)`, never [ContextFieldStatus.Absent].
 */
internal fun projectContextSavedPrefix(
    latestSettings: ContextTypedRawPart<KodexAgentSettings>,
): ContextSavedPrefix = latestSettings.payload.projectContextSavedPrefix(latestSettings.position)

/**
 * Reads and projects the latest [ContextSavedPrefix] at or before [atHead] within the caller's
 * current read snapshot via [readLatestSettingsAt].
 *
 * @throws IllegalArgumentException if [atHead] has non-positive `headIndex` or no stored
 *   `Snapshot.LlmSettings` exists at or before [atHead].
 */
internal suspend fun KodexAgentStorage.readContextSavedPrefix(
    atHead: TimelineHead,
): ContextSavedPrefix {
    require(atHead.headIndex > 0L) {
        "Context saved prefix requires a positive headIndex, got ${atHead.headIndex}."
    }
    return projectContextSavedPrefix(requireLatestSettingsAt(atHead))
}

/**
 * Serves A68 `context_hover` for [ContextHoverTarget.Setting] at [atHead] within the caller's
 * current read snapshot, sharing [KodexAgentSettings.projectContextSettingField] and
 * [ContextPublicSettingFieldFact.toHoverFoundOrNull] with saved-prefix projection.
 *
 * Always re-verifies against the actual latest `Snapshot.LlmSettings` at [atHead] (never point-reads
 * arbitrary historical settings), rejects mismatched positions, ACP runners, absent fields, and
 * out-of-range blocks with [IllegalArgumentException] (mapped to `INVALID_REQUEST` by
 * `AgentControlOperations.history`).
 */
internal suspend fun KodexAgentStorage.readContextSettingHover(
    atHead: TimelineHead,
    target: ContextHoverTarget.Setting,
    block: Int?,
): AgentHistoryResult.ContextHover {
    require(atHead.headIndex > 0L) {
        "Context setting hover requires a positive headIndex, got ${atHead.headIndex}."
    }
    require(block == null || block >= 0) {
        "Context setting hover block must be null or non-negative, got $block."
    }
    require(target.position.commitIndex <= atHead.headIndex) {
        "Context setting hover position ${target.position} exceeds head ${atHead.headIndex}."
    }
    val latest = requireLatestSettingsAt(atHead)
    require(target.position == latest.position) {
        "Requested setting position ${target.position} does not match the latest settings snapshot at head ${atHead.headIndex}."
    }
    val runner = ContextRunnerKind.from(latest.payload.runner)
    require(runner != ContextRunnerKind.Acp) {
        "Saved setting hover is not available for ACP runner."
    }
    val fact = latest.payload.projectContextSettingField(target.field)
    require(fact is ContextPublicSettingFieldFact.Readable) {
        "Saved setting field ${target.field} is absent at ${target.position}."
    }
    currentCoroutineContext().ensureActive()
    val found = fact.toHoverFoundOrNull(latest.position, target.field, block)
        ?: throw IllegalArgumentException(
            "Saved setting hover block $block is out of bounds for ${target.field} at ${latest.position}.",
        )
    return AgentHistoryResult.ContextHover(
        head = atHead,
        found = found,
    )
}

private suspend fun KodexAgentStorage.requireLatestSettingsAt(
    atHead: TimelineHead,
): ContextTypedRawPart<KodexAgentSettings> {
    currentCoroutineContext().ensureActive()
    return readLatestSettingsAt(atHead)
        ?: throw IllegalArgumentException("No stored settings snapshot at head ${atHead.headIndex}.")
}
