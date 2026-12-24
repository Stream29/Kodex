package io.github.stream29.kodex.provider.llm

/** The position refers to the source window, before expanding or reordering any records. */
internal class ReplayProjectionFailure(
    val position: Int,
    detail: String,
) : IllegalArgumentException("Replay at window[$position]: $detail")
