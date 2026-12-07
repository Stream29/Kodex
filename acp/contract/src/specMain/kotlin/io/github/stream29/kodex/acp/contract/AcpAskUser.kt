package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
public enum class AcpAskUserSource {
    @SerialName("kodex_ask")
    KodexAsk,
    @SerialName("acp_native")
    AcpNative,
}

@Serializable
public data class AcpAskUserArgs(
    public val questions: List<AcpAskUserQuestion>,
    public val autoResolutionMs: Long? = null,
)

/**
 * @property isOther Compatibility metadata for the wire format and stored snapshots.
 * Questions with options always offer a free-text Other choice, regardless of this value.
 */
@Serializable
public data class AcpAskUserQuestion(
    public val id: String,
    public val header: String,
    public val question: String,
    public val isOther: Boolean = false,
    public val isSecret: Boolean = false,
    public val options: List<AcpAskUserQuestionOption>? = null,
    public val isMultiSelect: Boolean = false,
)

@Serializable
public data class AcpAskUserQuestionOption(
    public val label: String,
    public val description: String,
)

/** Answer values use the same JSON shape as built-in request-user-input responses. */
@Serializable
public data class AcpAskUserAnswer(public val answers: Map<String, AcpAskUserQuestionAnswer>)

@Serializable
public data class AcpAskUserQuestionAnswer(public val answers: List<String>)

@Serializable
public data class AcpAskUserEntry(
    @SerialName("ask_id") public val askId: Int,
    @SerialName("questions") public val arguments: AcpAskUserArgs,
    public val answer: AcpAskUserAnswer? = null,
    public val source: AcpAskUserSource,
    @SerialName("created_at") public val createdAt: Instant,
)

/** Current interactions at the logical boundary represented by an ask snapshot commit. */
@Serializable
public data class AcpAskUserSnapshot(public val entries: List<AcpAskUserEntry>)
