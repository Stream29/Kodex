package io.github.stream29.kodex.cli.auth

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import kotlin.test.assertFailsWith

val providerRequestTest by testSuite {
    test("DeepSeek API key requests reject incompatible protocol fields and capabilities") {
        val request = UpsertApiKeyProviderRequest(
            label = "gateway", protocol = ProviderProtocol.DeepSeekResponses, apiKey = "synthetic-catalog-fixture",
        )
        assertFailsWith<IllegalArgumentException> { request.copy(baseUrl = " ") }
        assertFailsWith<IllegalArgumentException> { request.copy(protocol = ProviderProtocol.CodexApi) }
        assertFailsWith<IllegalArgumentException> { request.copy(apiKey = null) }
        assertFailsWith<IllegalArgumentException> { request.copy(imageModel = "image") }
        assertFailsWith<IllegalArgumentException> { request.copy(compactionStrategy = ProviderCompactionStrategy.RemoteV2) }
        assertFailsWith<IllegalArgumentException> { request.copy(capabilities = setOf(ProviderCapability.Image)) }
    }
}
