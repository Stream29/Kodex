@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
        assertFalse("candidateOptions" in AcpContractJson.parseToJsonElement(encoded).jsonObject)
        assertEquals(profile, AcpContractJson.decodeFromString(AcpClientConfig.serializer(), encoded))
    }

    @Test
    fun `read-only candidate projection keeps one redacted list and drops agy mode`() {
        val modelOption = AcpConfigOption(
            id = "model",
            name = "Model",
            category = "model",
            currentValue = "fast",
            options = listOf(AcpConfigChoice("fast", "Fast", "private desc")),
        )
        val modeOption = AcpConfigOption(
            id = "mode",
            name = "Mode",
            category = "mode",
            currentValue = "code",
            options = listOf(AcpConfigChoice("code", "Code", "mode desc")),
        )
        val emptySelect = AcpConfigOption(id = "empty", name = "Empty", currentValue = "secret")
        val nonSelect = AcpConfigOption(
            id = "toggle",
            name = "Toggle",
            type = "boolean",
            currentValue = "true",
            options = listOf(AcpConfigChoice("true", "True")),
        )
        val profile = AcpClientConfig(
            id = "agy-1",
            name = "Agy",
            environmentId = "env-1",
            command = "/opt/bin/agy",
            args = listOf("--flag"),
            defaults = mapOf("model" to "fast"),
            cachedConfigOptions = listOf(modelOption, modeOption, emptySelect, nonSelect),
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        val expectedCandidates = listOf(
            AcpConfigOptionCandidate(
                id = "model",
                name = "Model",
                category = "model",
                options = listOf(AcpConfigChoiceCandidate("fast", "Fast")),
            ),
        )
        val redacted = profile.toReadOnlyCandidateView()
        assertEquals(expectedCandidates, redacted.candidateOptions)
        assertEquals(expectedCandidates, profile.optionCandidates())
        assertEquals(expectedCandidates, redacted.optionCandidates())
        assertEquals(redacted, redacted.toReadOnlyCandidateView())
        assertTrue(redacted.readOnly)
        assertEquals("", redacted.command)
        assertEquals(emptyList(), redacted.args)
        assertEquals(emptyMap(), redacted.defaults)
        assertEquals(emptyList(), redacted.cachedConfigOptions)

        val wire = AcpContractJson.encodeToString(AcpClientConfig.serializer(), redacted)
        val root = AcpContractJson.parseToJsonElement(wire).jsonObject
        val candidateJson = root.getValue("candidateOptions").jsonArray.single().jsonObject
        assertFalse("currentValue" in candidateJson)
        val choiceJson = candidateJson.getValue("options").jsonArray.single().jsonObject
        assertEquals(setOf("value", "name"), choiceJson.keys)
        assertEquals(redacted, AcpContractJson.decodeFromString(AcpClientConfig.serializer(), wire))

        assertFailsWith<IllegalArgumentException> {
            profile.copy(readOnly = true)
        }
        assertFailsWith<IllegalArgumentException> {
            profile.copy(candidateOptions = expectedCandidates)
        }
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
