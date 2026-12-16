package io.github.stream29.kodex.tool.imagegeneration

import io.github.stream29.kodex.openai.ProviderTarget
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ImageData
import io.github.stream29.kodex.openai.ImageOutputFormat
import io.github.stream29.kodex.openai.ImageResponse
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.ImageGifOptions
import io.github.stream29.kodex.rpc.models.ReferencedImageInput
import kotlin.io.encoding.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val imageGenerationToolClientTest by testSuite {
    test("too many referenced images fail before calling api") {
        val toolClient = ImageGenerationToolClient(client = mockOpenAiClient(), target = ProviderTarget("https://example.invalid", "test-token"))

        assertFailsWith<ImagePayloadInputRejected> {
            toolClient.generatePayload(
                ImageGenToolArguments(
                    prompt = "edit",
                    referencedImages = List(ImageGenMaxEditImages + 1) { ReferencedImageInput("AA==", "image/png") },
                ),
            )
        }
    }

    test("conversation image selection requires agent loop history") {
        val toolClient = ImageGenerationToolClient(client = mockOpenAiClient(), target = ProviderTarget("https://example.invalid", "test-token"))

        assertFailsWith<ImagePayloadInputRejected> {
            toolClient.generatePayload(
                ImageGenToolArguments(
                    prompt = "edit",
                    numLastImagesToInclude = 1,
                ),
            )
        }
    }

    test("generatePayload returns the PNG bytes from the provider") {
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 1, 2, 3)
        val toolClient = ImageGenerationToolClient(
            target = ProviderTarget("https://example.invalid", "test-token"),
            client = mockOpenAiClient {
                generateImage { request ->
                    assertEquals("draw", request.prompt)
                    OpenAiResult.Success(
                        ImageResponse(
                            created = 1,
                            data = listOf(ImageData(Base64.encode(bytes))),
                        ),
                    )
                }
            },
        )
        val payload = toolClient.generatePayload(ImageGenToolArguments(prompt = "draw"))
        assertEquals("image/png", payload.mimeType)
        assertContentEquals(bytes, Base64.decode(payload.base64))
    }

    test("generatePayload forwards GIF options and detects image/gif from GIF headers") {
        val gif89a = "GIF89a\u0001\u0000\u0001\u0000".encodeToByteArray()
        val gif87a = "GIF87a\u0001\u0000\u0001\u0000".encodeToByteArray()
        val refPng = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        val toolClient = ImageGenerationToolClient(
            target = ProviderTarget("https://example.invalid", "test-token"),
            client = mockOpenAiClient {
                generateImage { request ->
                    assertEquals(ImageOutputFormat.Gif, request.outputFormat)
                    assertEquals(8, request.frameCount)
                    assertEquals(150, request.frameDurationMs)
                    OpenAiResult.Success(
                        ImageResponse(
                            created = 1,
                            data = listOf(ImageData(Base64.encode(gif89a))),
                        ),
                    )
                }
                editImage { request ->
                    assertEquals(ImageOutputFormat.Gif, request.outputFormat)
                    assertEquals(null, request.frameCount)
                    assertEquals(null, request.frameDurationMs)
                    OpenAiResult.Success(
                        ImageResponse(
                            created = 2,
                            data = listOf(ImageData(Base64.encode(gif87a))),
                        ),
                    )
                }
            },
        )

        val generatedPayload = toolClient.generatePayload(
            ImageGenToolArguments(
                prompt = "bounce",
                gif = ImageGifOptions(frameCount = 8, frameDurationMs = 150),
            ),
        )
        assertEquals("image/gif", generatedPayload.mimeType)
        assertContentEquals(gif89a, Base64.decode(generatedPayload.base64))

        val editedPayload = toolClient.generatePayload(
            ImageGenToolArguments(
                prompt = "animate sprite",
                referencedImages = listOf(ReferencedImageInput(Base64.encode(refPng), "image/png")),
                gif = ImageGifOptions(),
            ),
        )
        assertEquals("image/gif", editedPayload.mimeType)
        assertContentEquals(gif87a, Base64.decode(editedPayload.base64))
    }

    test("out-of-range GIF options fail before calling api") {
        val toolClient = ImageGenerationToolClient(client = mockOpenAiClient(), target = ProviderTarget("https://example.invalid", "test-token"))
        val invalidOptions = listOf(
            ImageGifOptions(frameCount = 1),
            ImageGifOptions(frameCount = 17),
            ImageGifOptions(frameDurationMs = 19),
            ImageGifOptions(frameDurationMs = 2001),
        )
        for (gif in invalidOptions) {
            assertFailsWith<ImagePayloadInputRejected> {
                toolClient.generatePayload(ImageGenToolArguments(prompt = "loop", gif = gif))
            }
        }
    }
}
