package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.UsageError
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.serialization.SerializationException

internal fun validateAskInput(command: KodexLeafCommand, env: (String) -> String?) {
    if (command is AskCreateCommand) {
        val inline = (command.arguments as? CliPayloadInput.Inline)?.value ?: return
        try {
            CliToolJson.decodeFromJsonElement(RequestUserInputArgs.serializer(), inline)
        } catch (_: SerializationException) {
            throw UsageError("Expected a valid question JSON object.", paramName = "--json")
        }
    }
}
