package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.openai.ModelCatalogRowSource

/**
 * Process-local title provider target captured at submit preparation for pre-send revalidation.
 *
 * Subclasses in outer wiring layers may hold the once-resolved execution handle privately without
 * exposing credentials in this contract or [toString].
 */
public open class PreparedSessionTitleTarget(
    public val config: LlmConfig.Structured,
    public val catalogIdentity: Any,
    public val rowSource: ModelCatalogRowSource,
) {
    override fun toString(): String =
        "PreparedSessionTitleTarget(config=$config, rowSource=$rowSource)"
}

/**
 * Cross-domain port for generating a session title from accepted user text using a prepared target.
 */
public fun interface SessionTitleGenerator {
    public suspend fun generateTitle(
        userText: String,
        target: PreparedSessionTitleTarget,
    ): SessionTitleGenerationResult
}

/** Local outcome of one attempt; never a title-generation state or wire DTO. */
public sealed interface SessionTitleGenerationResult {
    /** A normalized title ready for conditional persistence, not yet committed. */
    public data class Generated(public val title: String) : SessionTitleGenerationResult

    /** An attempt that did not produce a usable title; [reason] is diagnostic data. */
    public data class Rejected(public val reason: String) : SessionTitleGenerationResult
}

public const val SessionTitleInputLimit: Int = 2_000
public const val SessionTitleMaximumLength: Int = 36
private const val SessionTitlePrefix: String = "title"

/** Truncates [value] to at most [limit] Unicode scalar values without splitting surrogate pairs. */
public fun truncateSessionTitleInput(value: String, limit: Int = SessionTitleInputLimit): String =
    value.takeUnicodeScalars(limit)

/** Normalizes a model-generated session title, or returns `null` if nothing valid remains. */
public fun sanitizeGeneratedSessionTitle(value: String): String? {
    val firstLine = value
        .replace("\r\n", "\n")
        .lineSequence()
        .firstOrNull { line -> line.isNotBlank() }
        ?.trim()
        ?: return null
    val withoutPrefix = firstLine.removeTitlePrefix()
    val normalized = withoutPrefix
        .trim('"', '\'', '`', '“', '”', '‘', '’')
        .split(Regex("\\s+"))
        .joinToString(" ")
        .trimEnd('.', '?', '!')
    val validated = normalizeSingleLineAgentName(normalized) ?: return null
    val length = validated.unicodeScalarCount()
    if (length <= SessionTitleMaximumLength) return validated
    return validated
        .takeUnicodeScalars(SessionTitleMaximumLength - 1)
        .trimEnd() + "…"
}

private fun String.removeTitlePrefix(): String {
    val prefix = take(SessionTitlePrefix.length)
    if (!prefix.equals(SessionTitlePrefix, ignoreCase = true)) return this
    val separator = getOrNull(SessionTitlePrefix.length) ?: return this
    if (separator != ':' && !separator.isWhitespace()) return this
    return drop(SessionTitlePrefix.length)
        .dropWhile { character -> character == ':' || character.isWhitespace() }
}

private fun String.takeUnicodeScalars(limit: Int): String {
    var offset = 0
    var count = 0
    while (offset < length && count < limit) {
        offset = nextUnicodeScalarOffset(offset)
        count += 1
    }
    return substring(0, offset)
}

private fun String.unicodeScalarCount(): Int {
    var offset = 0
    var count = 0
    while (offset < length) {
        offset = nextUnicodeScalarOffset(offset)
        count += 1
    }
    return count
}

private fun String.nextUnicodeScalarOffset(offset: Int): Int =
    if (
        this[offset] in Char.MIN_HIGH_SURROGATE..Char.MAX_HIGH_SURROGATE &&
        offset + 1 < length && this[offset + 1] in Char.MIN_LOW_SURROGATE..Char.MAX_LOW_SURROGATE
    ) {
        offset + 2
    } else {
        offset + 1
    }
