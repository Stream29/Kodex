package io.github.stream29.kodex.tool.requestuserinput

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Arguments for `kodex ask create`: the user's input is requested by root Agents, the direct parent's by subagents. */
@Serializable
public data class RequestUserInputArgs(
    public val questions: List<RequestUserInputQuestion>,
    /**
     * Retained optional metadata for wire compatibility. This host does not
     * install an auto-resolution timer or generate answers on timeout; every
     * question requires an explicit answer even when this value is supplied.
     * New requests should omit it.
     */
    @SerialName("autoResolutionMs")
    public val autoResolutionMs: Long? = null,
)

/** One question rendered by the host UI, which always adds `Other` when choices exist and `Skip` on every question. */
@Serializable
public data class RequestUserInputQuestion(
    public val id: String,
    public val header: String,
    public val question: String,
    /** Retained compatibility field; the host always offers `Other` whenever [options] is non-empty. */
    @SerialName("isOther")
    public val isOther: Boolean = false,
    /** Masks free-form input in the UI and redacts non-skip answers in read-only history and index views. */
    @SerialName("isSecret")
    public val isSecret: Boolean = false,
    /** Allows selecting multiple choices and optionally attaching an `Other` note. */
    @SerialName("isMultiSelect")
    public val isMultiSelect: Boolean = false,
    /**
     * Nullable because protocol-originated elicitation may ask for free-form
     * text; `null` means the host must render a text answer without choices.
     */
    public val options: List<RequestUserInputQuestionOption>? = null,
)

/** One model-provided answer choice for [RequestUserInputQuestion]. */
@Serializable
public data class RequestUserInputQuestionOption(
    public val label: String,
    public val description: String,
)

/** Answers returned to the model, keyed by [RequestUserInputQuestion.id]. */
@Serializable
public data class RequestUserInputResponse(
    public val answers: Map<String, RequestUserInputAnswer>,
)

/**
 * One question's selected values, optional free-form note, or explicit skip flag.
 *
 * @property userNote Free-form or `Other` answer text stored outside [answers] so labels
 * starting with `user_note: ` never collide with write-in input; `null` means no separate note
 * was supplied.
 */
@Serializable
public data class RequestUserInputAnswer(
    public val answers: List<String>,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("user_note")
    public val userNote: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val skipped: Boolean = false,
)
