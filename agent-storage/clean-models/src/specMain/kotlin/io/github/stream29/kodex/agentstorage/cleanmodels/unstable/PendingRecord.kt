package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import kotlinx.serialization.Serializable

/**
 * Durable record in the unfinished tool tail of an unstable snapshot.
 *
 * Unlike stable events, an unstable event is removed when the matching tool
 * interaction becomes complete. Some hosted calls and remote ACP tool calls
 * have no client-executable `call_id`, so they share this root without being
 * [PendingToolCall]s.
 */
@Serializable
public sealed interface PendingRecord

/** Identity captured by a completion transaction; nonterminal call IDs also require history continuity. */
public expect fun PendingRecord.completionScopeKey(): String
