package io.github.stream29.kodex.openai

/** Known upstream field paths safe to retain as diagnostic metadata. */
public object OpenAiErrorParam {
    private val allowed = setOf(
        "input",
        "input[].content",
        "instructions",
        "max_output_tokens",
        "metadata",
        "model",
        "previous_response_id",
        "stream",
        "temperature",
        "tool_choice",
        "tools",
        "top_p",
    )

    /** Returns null for arbitrary upstream paths; never reflects unknown values. */
    public fun allowlisted(value: String?): String? = value?.takeIf { it in allowed }
}
