package io.github.stream29.kodex.openai

import de.infix.testBalloon.framework.core.testSuite

import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse



private val json = OpenAiJsonCodec

val imageGenerationSerializationTest by testSuite {
    test("generation request omits null optionals") {
        val element = json.parseToJsonElement(
            json.encodeToString(ImageGenerationRequest(prompt = "draw", model = OpenAiModelId("gpt-image-1"))),
        ).jsonObject

        assertEquals(JsonPrimitive("draw"), element["prompt"])
        assertEquals(JsonPrimitive("gpt-image-1"), element["model"])
        assertFalse("background" in element)
        assertFalse("n" in element)
        assertFalse("quality" in element)
        assertFalse("size" in element)
        assertFalse("output_format" in element)
        assertFalse("frame_count" in element)
        assertFalse("frame_duration_ms" in element)
    }

    test("generation and edit requests serialize flattened gif output options") {
        val generated = json.parseToJsonElement(
            json.encodeToString(
                ImageGenerationRequest(
                    prompt = "looping wave",
                    model = OpenAiModelId("gpt-image-2"),
                    outputFormat = ImageOutputFormat.Gif,
                    frameCount = 8,
                    frameDurationMs = 150,
                ),
            ),
        ).jsonObject

        assertEquals(JsonPrimitive("gif"), generated["output_format"])
        assertEquals(JsonPrimitive(8), generated["frame_count"])
        assertEquals(JsonPrimitive(150), generated["frame_duration_ms"])

        val editedDefaults = json.parseToJsonElement(
            json.encodeToString(
                ImageEditRequest(
                    images = listOf(ImageUrl("data:image/png;base64,AAAA")),
                    prompt = "animate sprite sheet",
                    model = OpenAiModelId("gpt-image-2"),
                    outputFormat = ImageOutputFormat.Gif,
                ),
            ),
        ).jsonObject

        assertEquals(JsonPrimitive("gif"), editedDefaults["output_format"])
        assertFalse("frame_count" in editedDefaults)
        assertFalse("frame_duration_ms" in editedDefaults)
    }

    test("edit request serializes open ai wire names") {
        val element = json.parseToJsonElement(
            json.encodeToString(
                ImageEditRequest(
                    images = listOf(ImageUrl("data:image/png;base64,AAAA")),
                    prompt = "edit",
                    model = OpenAiModelId("gpt-image-1"),
                    background = ImageBackground.Transparent,
                    quality = ImageQuality.High,
                    size = "1024x1024",
                ),
            ),
        ).jsonObject

        assertEquals(JsonPrimitive("transparent"), element["background"])
        assertEquals(JsonPrimitive("high"), element["quality"])
        assertEquals(
            JsonPrimitive("data:image/png;base64,AAAA"),
            (element["images"] as? JsonArray)
                ?.first()
                ?.jsonObject
                ?.get("image_url"),
        )
    }

    test("response deserializes base64 payload and ignores unknown server quality levels") {
        val response = json.decodeFromString<ImageResponse>(
            """
            {
              "created": 1778832973,
              "data": [{"b64_json": "encoded"}],
              "background": "opaque",
              "output_format": "png",
              "quality": "future-quality",
              "size": "1024x1536"
            }
            """.trimIndent(),
        )

        assertEquals(
            ImageResponse(
                created = 1778832973,
                data = listOf(ImageData("encoded")),
                background = ImageBackground.Opaque,
                size = "1024x1536",
            ),
            response,
        )
    }
}
