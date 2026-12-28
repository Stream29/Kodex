package io.github.stream29.kodex.provider

import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.PropertyBuilder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Decoded provider response, before the caller applies its title policy. */
public sealed interface OpenAiTitleResult {
    public data class Generated(public val title: String) : OpenAiTitleResult
    public data class Rejected(public val reason: String) : OpenAiTitleResult
}

/** Module-local port bridging one-shot structured generation without coupling `:provider` to `:provider-llm`. */
public fun interface TitleStructuredOutput {
    public suspend fun invoke(
        target: SessionTitleTarget,
        instructions: String,
        input: String,
        schemaName: String,
        schema: JsonObject,
        decode: (String) -> String?,
        beforeSend: suspend () -> Unit,
    ): String?
}

public class OpenAiSessionTitleGenerator(
    private val structuredOutput: TitleStructuredOutput,
    private val targetResolver: suspend () -> SessionTitleTarget?,
) {
    public suspend fun generateTitle(
        userText: String,
        target: SessionTitleTarget,
    ): OpenAiTitleResult {
        val decodedTitle = try {
            structuredOutput.invoke(
                target = target,
                instructions = SessionTitlePrompt,
                input = "User prompt:\n${userText.trim()}\n",
                schemaName = SessionTitleSchemaName,
                schema = SessionTitleOutputJsonSchema,
                decode = ::decodeTitleOutput,
                beforeSend = {
                    val latest = targetResolver()
                    if (latest == null || !latest.matchesForSend(target)) {
                        throw TitleTargetChangedException(
                            "The title provider, model, configuration, source, or connection changed before send.",
                        )
                    }
                },
            )
        } catch (changed: TitleTargetChangedException) {
            return OpenAiTitleResult.Rejected(changed.message ?: "The title target changed before send.")
        } ?: return OpenAiTitleResult.Rejected("The title response did not produce a usable title.")
        return OpenAiTitleResult.Generated(decodedTitle)
    }
}

private fun SessionTitleTarget.matchesForSend(expected: SessionTitleTarget): Boolean =
    config == expected.config &&
        catalogIdentity === expected.catalogIdentity &&
        rowSource == expected.rowSource &&
        executionTarget.matchesForSend(expected.executionTarget)

private fun SessionTitleExecutionTarget.matchesForSend(expected: SessionTitleExecutionTarget): Boolean =
    when (this) {
        is SessionTitleExecutionTarget.Responses -> expected is SessionTitleExecutionTarget.Responses &&
            target.providerId == expected.target.providerId &&
            target.target == expected.target.target &&
            target.protocol == expected.target.protocol
        is SessionTitleExecutionTarget.Gemini -> expected is SessionTitleExecutionTarget.Gemini &&
            target.providerId == expected.target.providerId &&
            target.apiKey == expected.target.apiKey &&
            target.store == expected.target.store
    }

private fun decodeTitleOutput(rawText: String): String =
    runCatching {
        OpenAiJsonCodec.decodeFromString<SessionTitleOutput>(rawText).title
    }.getOrDefault(rawText)

private const val SessionTitleSchemaName: String = "session_title"

private val SessionTitleOutputSchema: ObjectPropertyDefinition =
    PropertyBuilder().obj {
        additionalProperties = false
        property("title") {
            required = true
            string {}
        }
    }

private val SessionTitleOutputJsonSchema: JsonObject =
    OpenAiJsonCodec.encodeToJsonElement(SessionTitleOutputSchema).jsonObject

@Serializable
private data class SessionTitleOutput(val title: String)

private class TitleTargetChangedException(message: String) : RuntimeException(message)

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
