package io.github.stream29.kodex.frontend.webshell

private val uuidLowerRegex = Regex("^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$")
private val positiveVersionRegex = Regex("^[1-9][0-9]{0,18}$")
private val questionTokenRegex =
    Regex("^(0|[1-9][0-9]{0,9}):([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}):([1-9][0-9]{0,18})$")

private const val GENERIC_PUSH_TITLE = "Kodex"
private const val GENERIC_PUSH_BODY = "A session needs your answer."

// ECMAScript String.prototype.trim() whitespace + line terminators.
private fun isJsTrimWhitespace(ch: Char): Boolean = when (ch) {
    '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', '\u0020', '\u00A0', '\u1680',
    '\u2000', '\u2001', '\u2002', '\u2003', '\u2004', '\u2005', '\u2006', '\u2007',
    '\u2008', '\u2009', '\u200A', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000', '\uFEFF' -> true
    else -> false
}

public actual fun parsePushQuestionTarget(root: Int?, binding: String?, version: String?): PushQuestionTarget? {
    if (root == null || root < 0 || binding == null || version == null) return null
    if (!uuidLowerRegex.matches(binding) || !positiveVersionRegex.matches(version)) return null
    return PushQuestionTarget(root = root, binding = binding, version = version)
}

public actual fun parsePushQuestionFragmentToken(token: String?): PushQuestionTarget? {
    if (token == null || token.length > 68) return null
    val match = questionTokenRegex.matchEntire(token) ?: return null
    val rootLong = match.groupValues[1].toLongOrNull() ?: return null
    if (rootLong !in 0L..Int.MAX_VALUE.toLong()) return null
    return PushQuestionTarget(
        root = rootLong.toInt(),
        binding = match.groupValues[2],
        version = match.groupValues[3],
    )
}

public actual fun formatPushQuestionToken(target: PushQuestionTarget): String =
    "${target.root}:${target.binding}:${target.version}"

public actual fun resolvePushNotificationDisplay(title: String?, body: String?): PushNotificationDisplay {
    return if (
        title != null &&
        body != null &&
        title.trim(::isJsTrimWhitespace).isNotEmpty() &&
        body.trim(::isJsTrimWhitespace).isNotEmpty()
    ) {
        PushNotificationDisplay(title = title, body = body, generic = false)
    } else {
        PushNotificationDisplay(title = GENERIC_PUSH_TITLE, body = GENERIC_PUSH_BODY, generic = true)
    }
}

public actual fun parsePushWindowReply(raw: String?): PushWindowReply = when (raw) {
    "skip" -> PushWindowReply.SKIP
    "focus-only" -> PushWindowReply.FOCUS_ONLY
    else -> PushWindowReply.DELIVER
}

public actual fun selectPushWindowIndex(replies: List<PushWindowReply>): Pair<Int, PushWindowReply>? {
    replies.forEachIndexed { index, reply ->
        if (reply != PushWindowReply.SKIP) return index to reply
    }
    return null
}
