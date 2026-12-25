package io.github.stream29.kodex.provider

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.TextFormat
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.PropertyBuilder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Decoded provider response, before the caller applies its title policy. */
public sealed interface OpenAiTitleResult {
    public data class Generated(public val title: String) : OpenAiTitleResult
    public data class Rejected(public val reason: String) : OpenAiTitleResult
}

public class OpenAiSessionTitleGenerator(
    private val client: OpenAiClient,
    private val targetResolver: suspend () -> SessionTitleTarget?,
) {
    @OptIn(ExperimentalUuidApi::class)
    public suspend fun generateTitle(
        userText: String,
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        expectedProviderId: String? = null,
        expectedCatalogIdentity: Any? = null,
        expectedRowSource: ModelCatalogRowSource? = null,
    ): OpenAiTitleResult {
        val current = targetResolver()
            ?: return OpenAiTitleResult.Rejected("No title provider is configured.")
        if ((expectedProviderId != null && current.selection.providerId != expectedProviderId) ||
            current.selection.model != model ||
            current.selection.reasoningEffort != reasoningEffort ||
            (expectedCatalogIdentity != null && current.catalogIdentity !== expectedCatalogIdentity) ||
            (expectedRowSource != null && current.rowSource != expectedRowSource)
        ) {
            return OpenAiTitleResult.Rejected("The title provider, model, reasoning effort, source, or connection has changed.")
        }
        val target = current.target
        val pinnedProviderId = expectedProviderId ?: current.selection.providerId
        val pinnedCatalogIdentity = expectedCatalogIdentity ?: current.catalogIdentity
        val pinnedRowSource = expectedRowSource ?: current.rowSource
        var terminal: TitleStreamTerminal = TitleStreamTerminal.Open
        val threadId = Uuid.generateV7().toString()
        val turnId = Uuid.generateV7().toString()
        val windowId = "$threadId:0"
        try {
            client.createResponse(
                model = model,
                threadId = threadId,
                turnId = turnId,
                windowId = windowId,
                threadSource = "thread_title",
                input = listOf(
                    ResponseItem.Message(
                        role = MessageRole.User,
                        content = listOf(
                            ContentItem.InputText(
                                "User prompt:\n${userText.trim()}\n",
                            ),
                        ),
                    ),
                ),
                instructions = SessionTitlePrompt,
                store = false,
                tools = emptyList(),
                parallelToolCalls = false,
                reasoning = Reasoning(effort = reasoningEffort),
                text = TextControls(
                    format = TextFormat(
                        name = "session_title",
                        schema = OpenAiJsonCodec.encodeToJsonElement(SessionTitleOutputSchema).jsonObject,
                    ),
                ),
                target = target,
                beforeSend = {
                    val latest = targetResolver()
                    val matches = latest != null &&
                        latest.selection.providerId == pinnedProviderId &&
                        latest.selection.model == model &&
                        latest.selection.reasoningEffort == reasoningEffort &&
                        latest.catalogIdentity === pinnedCatalogIdentity &&
                        latest.rowSource == pinnedRowSource &&
                        latest.target == target
                    if (!matches) {
                        throw TitleTargetChangedException(
                            "The title provider, model, reasoning effort, source, or connection changed before send.",
                        )
                    }
                },
            ).collectResponseEvents(target.protocol) { observed ->
                when (val event = observed.event) {
                    is ResponsesStreamEvent.Completed -> {
                        val failure = event.toFailureDiagnostic()
                        terminal = if (failure == null) TitleStreamTerminal.Completed(event.response)
                        else TitleStreamTerminal.Rejected(
                            failure.errorMessage?.takeIf(String::isNotBlank)
                                ?: failure.incompleteReason?.takeIf(String::isNotBlank)
                                ?: failure.errorCode?.takeIf(String::isNotBlank)
                                ?: failure.errorType?.takeIf(String::isNotBlank)
                                ?: "The title response did not complete successfully.",
                        )
                    }
                    is ResponsesStreamEvent.Error -> terminal = TitleStreamTerminal.Rejected(
                        event.error.message ?: "The title stream failed.",
                    )
                    is ResponsesStreamEvent.Failed -> terminal = TitleStreamTerminal.Rejected(
                        event.response.error?.message ?: "The title response failed.",
                    )

                    is ResponsesStreamEvent.Incomplete -> terminal = TitleStreamTerminal.Rejected(
                        event.response.incompleteDetails?.reason ?: "The title response was incomplete.",
                    )

                    else -> Unit
                }
            }
        } catch (changed: TitleTargetChangedException) {
            return OpenAiTitleResult.Rejected(changed.message ?: "The title target changed before send.")
        }

        val completed = when (val result = terminal) {
            TitleStreamTerminal.Open -> return OpenAiTitleResult.Rejected(
                "The title stream closed before response.completed.",
            )

            is TitleStreamTerminal.Rejected -> return OpenAiTitleResult.Rejected(result.reason)
            is TitleStreamTerminal.Completed -> result.response
        }
        val rawTitle = completed.output.joinToString(separator = "") { item -> item.outputTextOrNull().orEmpty() }
            .ifBlank { completed.outputText.orEmpty() }
        if (rawTitle.isBlank()) {
            return OpenAiTitleResult.Rejected("The completed title response contained no text.")
        }
        val decodedTitle = runCatching {
            OpenAiJsonCodec.decodeFromString<SessionTitleOutput>(rawTitle).title
        }.getOrDefault(rawTitle)
        return OpenAiTitleResult.Generated(decodedTitle)
    }
}

/**
 * @return Text carried by a completed assistant message, or `null` when this
 * item has no model output text.
 */
private fun ResponseItem.outputTextOrNull(): String? =
    (this as? ResponseItem.Message)
        ?.takeIf { message -> message.role == MessageRole.Assistant }
        ?.content
        ?.filterIsInstance<ContentItem.OutputText>()
        ?.joinToString(separator = "") { item -> item.text }
        ?.takeIf(String::isNotEmpty)

private val SessionTitleOutputSchema: ObjectPropertyDefinition =
    PropertyBuilder().obj {
        additionalProperties = false
        property("title") {
            required = true
            string {}
        }
    }

@Serializable
private data class SessionTitleOutput(val title: String)

private class TitleTargetChangedException(message: String) : RuntimeException(message)

private sealed interface TitleStreamTerminal {
    data object Open : TitleStreamTerminal
    data class Completed(val response: Response) : TitleStreamTerminal
    data class Rejected(val reason: String) : TitleStreamTerminal
}

private const val SessionTitlePrompt: String =
    """You are a helpful assistant. You will be presented with a user prompt, and your job is to provide a short title for a task that will be created from that prompt.
The tasks typically have to do with coding-related tasks, for example requests for bug fixes or questions about a codebase. The title you generate will be shown in the UI to represent the prompt.
Generate a concise UI title (18-36 characters) for this task.
Return JSON with exactly one field: {"title": "..."}.
The title value must be plain text. No quotes or trailing punctuation.
Do not use markdown or formatting characters.
If the task includes a ticket reference (e.g. ABC-123), include it verbatim.

Generate a clear, informative task title based solely on the prompt provided. Follow the rules below to ensure consistency, readability, and usefulness.

How to write a good title:
Generate a single-line title that captures the question or core change requested. The title should be easy to scan and useful in changelogs or review queues.
- Use an imperative verb first: "Add", "Fix", "Update", "Refactor", "Remove", "Locate", "Find", etc.
- Aim for 18-36 characters; keep under 5 words where possible.
- Capitalize only the first word unless locale requires otherwise.
- Write the title in the user's locale.
- Do not use punctuation at the end.
- Output the title as plain text with no surrounding quotes or backticks.
- Use precise, non-redundant language.
- Translate fixed phrases into the user's locale (e.g., "Fix bug" -> "Corrige el error" in Spanish-ES), but leave code terms in English unless a widely adopted translation exists.
- If the user provides a title explicitly, reuse it (translated if needed) and skip generation logic.
- Make it clear when the user is requesting changes (use verbs like "Fix", "Add", etc) vs asking a question (use verbs like "Find", "Locate", "Count").
- Do NOT respond to the user, answer questions, or attempt to solve the problem; just write a title that can represent the user's query.

Examples:
- User: "Can we add dark-mode support to the settings page?" -> Add dark-mode support
- User: "Fehlerbehebung: Beim Anmelden erscheint 500." (de-DE) -> Login-Fehler 500 beheben
- User: "Refactoriser le composant sidebar pour reduire le code duplique." (fr-FR) -> Refactoriser composant sidebar
- User: "How do I fix our login bug?" -> Troubleshoot login bug
- User: "Where in the codebase is foo_bar created" -> Locate foo_bar
- User: "what's 2+2" -> Calculate 2+2

By following these conventions, your titles will be readable, changelog-friendly, and helpful to both users and downstream tools."""
