package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionWireTest {
    @Test
    fun newSessionDefaultsCarryEnvironmentAndPolymorphicProviderConfig() {
        val serializer = KodexNewSessionSettings.serializer()
        val acp = KodexNewSessionSettings(
            defaultEnvironmentId = "env-remote",
            providerConfig = AgentProviderConfig.Acp("client-1", mapOf("model" to "fixture")),
        )
        val document = """{"defaultEnvironmentId":"env-remote","providerConfig":{"type":"acp","clientConfigId":"client-1","configOverrides":{"model":"fixture"}}}"""
        assertEquals(acp, BusinessJson.decode(serializer, document))
        assertEquals(Json.parseToJsonElement(document), Json.parseToJsonElement(BusinessJson.encode(serializer, acp)))
    }
}
