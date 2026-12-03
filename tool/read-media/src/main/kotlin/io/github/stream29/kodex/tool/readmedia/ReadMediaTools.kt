package io.github.stream29.kodex.tool.readmedia

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool

public object ReadMediaTools {
    public const val Name: String = "read_media"

    public const val Description: String =
        "Read a local image file from the filesystem into the model context when visual inspection is needed."

    public val spec: ResponsesApiTool =
        ResponsesApiTool(
            name = Name,
            description = Description,
            strict = false,
            parameters = readMediaParametersSchema(),
        )

    public fun createTool(
        client: ReadMediaToolClient = ReadMediaToolClient(),
    ): Tool =
        typedTool(
            spec = spec,
            select = { it as? PendingReadMedia },
        ) { pending ->
            try {
                val output = client.read(pending.arguments)
                StableReadMedia(
                    callId = pending.callId,
                    itemId = pending.itemId,
                    arguments = pending.arguments,
                    result = StableReadMediaResult.Success(output),
                )
            } catch (error: ReadMediaToolException) {
                val message = error.message ?: "read_media failed"
                StableReadMedia(
                    callId = pending.callId,
                    itemId = pending.itemId,
                    arguments = pending.arguments,
                    result = StableReadMediaResult.Failure(message),
                )
            }
        }
}
