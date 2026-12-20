@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Instant

class AcpModelsTest {
    @Test
    fun `client profile round trips with defaults and observed choices`() {
        val profile = AcpClientConfig(
            id = "fixture",
            name = "Fixture",
            environmentId = "env-1",
            command = "fixture-acp",
            args = listOf("acp"),
            defaults = mapOf("model" to "fast"),
            cachedConfigOptions = listOf(
                AcpConfigOption("model", "Model", "model", currentValue = "fast", options = listOf(AcpConfigChoice("fast", "Fast"))),
            ),
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        val encoded = AcpContractJson.encodeToString(AcpClientConfig.serializer(), profile)
        assertEquals(profile, AcpContractJson.decodeFromString(AcpClientConfig.serializer(), encoded))
    }

    @Test
    fun `environment discovery does not expose launch details`() {
        val summary = AcpEnvironmentSummary(environmentName = "fixture", online = true)
        val encoded = AcpContractJson.encodeToString(AcpEnvironmentSummary.serializer(), summary)
        assertEquals(setOf("environmentName", "online"), AcpContractJson.parseToJsonElement(encoded).jsonObject.keys)
        assertEquals(summary, AcpContractJson.decodeFromString(AcpEnvironmentSummary.serializer(), encoded))
    }

    @Test
    fun `context usage distinguishes unknown capacity and rejects negative counts`() {
        assertEquals(4_294_967_296L, AcpContextUsage(42, 4_294_967_296L).normalizedContextWindowTokens())
        assertNull(AcpContextUsage(42, 0).normalizedContextWindowTokens())
        val usage = AcpContextUsage(42, 100)
        assertEquals(100L, usage.normalizedContextWindowTokens())
        assertEquals(usage, AcpContractJson.decodeFromString<AcpContextUsage>("""{"used":42,"size":100,"futureField":true}"""))
        assertFailsWith<IllegalArgumentException> { AcpContextUsage(-1, 100) }
        assertFailsWith<IllegalArgumentException> { AcpContextUsage(1, -1) }
    }
}
