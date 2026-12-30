package io.github.stream29.kodex.agentstorage.cleanmodels

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall

/** Converts one pending local call into its matching durable failed tool event. */
public expect fun PendingToolCall.toFailedToolEvent(message: String): AgentCommit.CompletedTool

/**
 * Converts any [PendingRecord] into its matching durable failed commit, or `null` for hosted
 * records without a client-synthesized failure output (such as `PendingServerToolSearch`).
 */
public expect fun PendingRecord.toFailedCommitOrNull(message: String): AgentCommit?

/**
 * Converts one pending local call into an interruption-settlement tool event preserving durable
 * dispatch evidence (`CANCELLED_NOT_DISPATCHED` when provably unsent, `UNKNOWN_OUTCOME` when
 * `MayHaveRun` or `LegacyUnknown` so callers never auto-retry side effects).
 *
 * For `PendingAwait`, callers holding storage locks must prefer batch wait settlement with
 * `preserveInterruptedTargets = true` so frozen/occurred/retired/timeout outcomes take precedence
 * and original `eventIds` are preserved on `AwaitEventOutput`.
 */
public expect fun PendingToolCall.toInterruptedToolEvent(reason: String? = null): AgentCommit.CompletedTool

/**
 * Converts any [PendingRecord] into an interruption-settlement commit preserving dispatch
 * evidence, or `null` when retired without a tool output (such as `PendingServerToolSearch`).
 */
public expect fun PendingRecord.toInterruptedCommitOrNull(reason: String? = null): AgentCommit?
