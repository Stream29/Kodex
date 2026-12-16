package io.github.stream29.kodex.utils.rpcexception

/** The requested answer was rejected before it could be persisted. */
public class AskAnswerRejected(
    public val alreadyAnswered: Boolean,
    public val alreadyCancelled: Boolean = false,
) : Exception("Answer rejected.")
