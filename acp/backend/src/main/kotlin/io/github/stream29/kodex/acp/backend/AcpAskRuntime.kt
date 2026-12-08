package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionOption
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpSessionId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

public class AcpAskNotFound(askId: Int) : NoSuchElementException("ACP ask $askId not found.")

public class AcpAskAlreadyAnswered(askId: Int) : IllegalStateException("ACP ask $askId has already been answered.")

/** A contract ask snapshot with private delivery metadata. `entries` is the public history projection. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class AcpAskLedger(
    val entries: List<AcpAskUserEntry> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("wait_for_answer") val waitForAnswer: Set<Int> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("continuation_ask_ids") val continuations: List<Int> = emptyList(),
) {
    val pending: AcpAskUserEntry? get() = entries.firstOrNull { it.answer == null }
}

internal const val AnswerAskIdField = "answer_ask_id"

internal fun decodeAcpAskLedger(payloadJson: String): AcpAskLedger =
    AcpContractJson.decodeFromString(AcpAskLedger.serializer(), payloadJson)

/** Stopping discards all queued continuations; known or uncertain delivery consumes one. */
internal fun List<AcpCommitRecord>.outstandingAskContinuations(continuations: List<Int>): List<Int> {
    val outstanding = continuations.toMutableList()
    for (record in this) {
        if (record.type == AcpCommitType.Stopped) return emptyList()
        if (record.type != AcpCommitType.UserMessage && record.type != AcpCommitType.Error) continue
        val sent = (record.parsePayload()?.get(AnswerAskIdField) as? JsonPrimitive)?.intOrNull
        if (sent != null) outstanding.remove(sent)
    }
    return outstanding
}

internal suspend fun AcpStore.readAskLedger(sessionId: AcpSessionId, resolveContinuations: Boolean = false): AcpAskLedger {
    val snapshot = queryCommits(
        sessionId, 0, Int.MAX_VALUE, setOf(AcpCommitType.AskUserSnapshot), AcpCommitDirection.Desc, 1,
    ).records.singleOrNull() ?: return AcpAskLedger()
    val ledger = decodeAcpAskLedger(snapshot.payloadJson)
    if (!resolveContinuations || ledger.continuations.isEmpty() || snapshot.commitIndex == Int.MAX_VALUE) return ledger

    var outstanding = ledger.continuations
    var from = snapshot.commitIndex + 1
    while (outstanding.isNotEmpty()) {
        val turns = queryCommits(
            sessionId, from, Int.MAX_VALUE, setOf(AcpCommitType.UserMessage, AcpCommitType.Error, AcpCommitType.Stopped),
            AcpCommitDirection.Asc, 32,
        ).records
        outstanding = turns.outstandingAskContinuations(outstanding)
        if (turns.size < 32 || turns.last().commitIndex == Int.MAX_VALUE) break
        from = turns.last().commitIndex + 1
    }
    return ledger.copy(continuations = outstanding)
}

internal fun AcpAskUserArgs.validate() {
    require(questions.isNotEmpty()) { "An ACP ask must contain at least one question." }
    require(questions.all { it.id.isNotBlank() && it.question.isNotBlank() }) { "Each question needs a non-blank ID and prompt." }
    require(questions.map { it.id }.toSet().size == questions.size) { "ACP question IDs must be unique." }
}

internal fun AcpAskUserAnswer.validateFor(args: AcpAskUserArgs) {
    require(answers.keys == args.questions.mapTo(mutableSetOf()) { it.id }) {
        "Answers must include exactly the requested ACP question IDs."
    }
    require(answers.values.all { it.answers.isNotEmpty() }) { "Each question needs at least one answer." }
}

internal fun JsonObject.nativeAskArgs(): AcpAskUserArgs? {
    val questions = sequenceOf(get("args"), get("rawInput"))
        .mapNotNull { (it as? JsonObject)?.get("questions") as? JsonArray }
        .firstOrNull { it.isNotEmpty() } ?: return null
    val normalized = questions.mapIndexed { index, item ->
        val obj = item as? JsonObject ?: return null
        val question = obj.stringField("question")?.takeIf { it.isNotBlank() } ?: return null
        val options = (obj["options"] as? JsonArray)?.mapNotNull {
            when (it) {
                is JsonPrimitive -> it.takeIf { it.isString }?.content?.let { AcpAskUserQuestionOption(it, "") }
                is JsonObject -> it.stringField("label")?.let { label ->
                    AcpAskUserQuestionOption(label, it.stringField("description").orEmpty())
                }
                else -> null
            }
        }?.takeIf { it.isNotEmpty() }
        AcpAskUserQuestion(
            id = obj.stringField("id")?.takeIf { it.isNotBlank() } ?: "question-${index + 1}",
            header = obj.stringField("header").orEmpty(),
            question = question,
            isOther = true,
            isSecret = obj.boolean("isSecret") || obj.boolean("is_secret"),
            options = options,
            isMultiSelect = obj.boolean("isMultiSelect") || obj.boolean("is_multi_select"),
        )
    }
    return AcpAskUserArgs(normalized).takeIf { it.questions.map { question -> question.id }.distinct().size == normalized.size }
}

private fun JsonObject.boolean(name: String): Boolean = (get(name) as? JsonPrimitive)?.booleanOrNull == true
