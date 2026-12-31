package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.cli.usage.contract.normalizeNonBlankName as sharedNormalizeNonBlankName
import io.github.stream29.kodex.cli.usage.contract.normalizeSingleLineAgentName as sharedNormalizeSingleLineAgentName

/** Trims leading and trailing whitespace and returns `null` when nothing remains. */
public fun normalizeNonBlankName(raw: String): String? =
    sharedNormalizeNonBlankName(raw)

/**
 * Validates and normalizes a single-line Agent/Session name.
 *
 * Delegates to the shared KMP entry in `:cli-usage` so server domain operations and CLI syntax
 * parsing share one exact normalization rule.
 */
public fun normalizeSingleLineAgentName(raw: String): String? =
    sharedNormalizeSingleLineAgentName(raw)
