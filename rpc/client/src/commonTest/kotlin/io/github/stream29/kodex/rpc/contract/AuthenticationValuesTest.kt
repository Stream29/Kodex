@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

val authenticationValuesTest by testSuite {
    val json = Json { encodeDefaults = true }

    test("component relocation preserves the original authentication wire discriminator and defaults") {
        val fixture = """{"type":"io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState.Authenticated","accountId":null,"planType":null,"email":null}"""
        assertEquals(
            fixture,
            json.encodeToString(SettingsAuthenticationState.serializer(), SettingsAuthenticationState.Authenticated()),
        )
        assertEquals(
            SettingsAuthenticationState.Authenticated(),
            json.decodeFromString(SettingsAuthenticationState.serializer(), fixture),
        )
    }

    test("authentication summary round trips all plans without credential fields") {
        for (plan in listOf(null) + OpenAiSubscriptionPlan.entries) {
            val state = SettingsAuthenticationState.Authenticated(
                accountId = "test-account",
                planType = plan,
                email = "test@example.invalid",
            )
            val encoded = json.encodeToJsonElement(SettingsAuthenticationState.serializer(), state)
            assertEquals(setOf("type", "accountId", "planType", "email"), encoded.jsonObject.keys)
            assertEquals(state, json.decodeFromJsonElement(SettingsAuthenticationState.serializer(), encoded))
        }
    }

    test("authentication summary round trips every unavailable reason") {
        for (reason in OpenAiAuthState.Unavailable.entries) {
            val state = SettingsAuthenticationState.Unavailable(reason)
            val encoded = json.encodeToString(SettingsAuthenticationState.serializer(), state)
            assertEquals(state, json.decodeFromString(SettingsAuthenticationState.serializer(), encoded))
        }
    }
    test("ProMax summary uses the existing enum wire convention and exposes no credentials") {
        val state = SettingsAuthenticationState.Authenticated(
            accountId = "test-account", planType = OpenAiSubscriptionPlan.ProMax,
        )
        val encoded = json.encodeToJsonElement(SettingsAuthenticationState.serializer(), state).jsonObject
        assertEquals(JsonPrimitive("ProMax"), encoded["planType"])
        assertEquals(setOf("type", "accountId", "planType", "email"), encoded.keys)
        assertEquals(state, json.decodeFromJsonElement(SettingsAuthenticationState.serializer(), encoded))
    }

    test("cloud credential summary round trips public metadata without token fields") {
        val summary = CloudOpenAiCredentialSummary(
            id = "cred-1",
            label = "work",
            authMode = "chatgpt",
            accountId = "acct-1",
            email = "user@example.invalid",
            planType = OpenAiSubscriptionPlan.Plus,
            status = CloudOpenAiCredentialStatus.Active,
            lastError = null,
            lastRefreshAt = Instant.parse("2026-12-04T00:00:00Z"),
            updatedAt = Instant.parse("2026-12-04T00:00:00Z"),
        )
        val encoded = json.encodeToJsonElement(CloudOpenAiCredentialSummary.serializer(), summary).jsonObject
        assertEquals(
            setOf("id", "label", "authMode", "accountId", "email", "planType", "status", "lastError", "lastRefreshAt", "updatedAt"),
            encoded.keys,
        )
        assertEquals(summary, json.decodeFromJsonElement(CloudOpenAiCredentialSummary.serializer(), encoded))
    }

    test("existing value validation remains active when decoding") {
        assertFailsWith<IllegalArgumentException> {
            json.decodeFromString(
                SettingsAuthenticationState.Authenticated.serializer(),
                """{"accountId":"","planType":null,"email":null}""",
            )
        }
    }
}
