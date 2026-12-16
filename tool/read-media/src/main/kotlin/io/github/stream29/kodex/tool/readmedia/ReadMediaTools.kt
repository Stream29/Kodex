package io.github.stream29.kodex.tool.readmedia

import io.github.stream29.kodex.openai.ResponsesApiTool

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
}
