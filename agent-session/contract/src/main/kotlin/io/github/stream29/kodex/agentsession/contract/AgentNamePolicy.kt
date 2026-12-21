package io.github.stream29.kodex.agentsession.contract

/** Trims leading and trailing whitespace and returns `null` when nothing remains. */
public fun normalizeNonBlankName(raw: String): String? =
    raw.trim().takeIf(String::isNotEmpty)

/**
 * Validates and normalizes a single-line Agent/Session name.
 *
 * Checks the raw input for ISO control characters and Unicode line/paragraph separators
 * (`U+2028`, `U+2029`) before trimming so leading/trailing forbidden characters are never dropped.
 */
public fun normalizeSingleLineAgentName(raw: String): String? =
    if (raw.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) null
    else normalizeNonBlankName(raw)
