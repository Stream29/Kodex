package io.github.stream29.kodex.frontend.webshell

/** Validated question click target shared by SW push/notificationclick and Gate hash handling. */
public data class PushQuestionTarget(
    public val root: Int,
    public val binding: String,
    public val version: String,
)

/** Resolved notification title/body pair after applying generic-fallback privacy rules. */
public data class PushNotificationDisplay(
    public val title: String,
    public val body: String,
    public val generic: Boolean,
)

/** Client reply action to `query-question-window`. */
public enum class PushWindowReply {
    DELIVER,
    SKIP,
    FOCUS_ONLY,
}

public expect fun parsePushQuestionTarget(root: Int?, binding: String?, version: String?): PushQuestionTarget?
public expect fun parsePushQuestionFragmentToken(token: String?): PushQuestionTarget?
public expect fun formatPushQuestionToken(target: PushQuestionTarget): String
public expect fun resolvePushNotificationDisplay(title: String?, body: String?): PushNotificationDisplay
public expect fun parsePushWindowReply(raw: String?): PushWindowReply
public expect fun selectPushWindowIndex(replies: List<PushWindowReply>): Pair<Int, PushWindowReply>?
