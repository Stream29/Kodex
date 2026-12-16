package io.github.stream29.kodex.tool.imagegeneration

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.decodePng64x32
import io.github.stream29.kodex.openai.client.kodexTarget
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.ReferencedImageInput
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val imageGenerationToolIntegrationTest by testSuite {
    testFixture { OpenAiClient() } closeWith { close() } asParameterForEach {
        test(
            "generatePayload generates image against real endpoint",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 300.seconds),
        ) { client ->
            val toolClient = ImageGenerationToolClient(client = client, target = kodexTarget())
            val payload = toolClient.generatePayload(
                ImageGenToolArguments(prompt = "A tiny black square on a plain white background."),
            )
            assertEquals("image/png", payload.mimeType)
            assertTrue(Base64.decode(payload.base64).isNotEmpty(), "Expected generated image bytes.")
        }

        test(
            "generatePayload edits inline referenced images against real endpoint",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 300.seconds),
        ) { client ->
            val toolClient = ImageGenerationToolClient(client = client, target = kodexTarget())
            val payload = toolClient.generatePayload(
                ImageGenToolArguments(
                    prompt = "Keep the image simple and make the rectangle slightly brighter.",
                    referencedImages = listOf(ReferencedImageInput(Base64.encode(decodePng64x32()), "image/png")),
                ),
            )
            assertEquals("image/png", payload.mimeType)
            assertTrue(Base64.decode(payload.base64).isNotEmpty(), "Expected edited image bytes.")
        }
    }
}
