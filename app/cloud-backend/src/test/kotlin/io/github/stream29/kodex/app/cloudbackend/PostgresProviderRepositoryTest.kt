@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.auth.CredentialWritePayload
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val postgresProviderRepositoryTest by testSuite(
    compartment = { CloudStorageConcurrentCompartment },
) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("Postgres cloud_providers table enforces UNIQUE labels, capability upper bounds, CAS generations, non-resurrection, and denies read-only SQL access") {
        withTimeout(45.seconds) {
            withIsolatedCloudPostgresSchema(adminPool(), schemaPrefix = "prov", enableReadOnlyPool = true) { database, _ ->
                val repo = PostgresProviderRepository(database)
                val t0 = Instant.parse("2026-12-04T00:00:00Z")
                val payload1 = CredentialWritePayload(
                    authMode = "chatgpt",
                    accountId = "acct-pg-1",
                    email = "one@example.com",
                    planType = OpenAiSubscriptionPlan.Pro,
                    tokens = OpenAiSubscriptionTokens("id-1", "access-1", "refresh-1", "acct-pg-1"),
                    expiresAt = Instant.parse("2026-12-05T00:00:00Z"),
                    lastRefreshAt = t0,
                )

                val created = assertIs<ProviderMutationResult.Success>(
                    repo.createOAuth(id = "cred-pg-1", label = "Work", payload = payload1, now = t0),
                ).record
                assertEquals(0L, created.generation)
                assertEquals(ProviderHealth.Active, created.health)

                // Unique label constraint
                assertEquals(
                    ProviderMutationResult.LabelConflict,
                    repo.createOAuth(id = "cred-pg-2", label = "Work", payload = payload1, now = t0),
                )
                assertIs<ProviderMutationResult.Success>(
                    repo.createOAuth(id = "cred-pg-2", label = "Personal", payload = payload1, now = t0),
                )

                // CodexApi rejects WebSearch capability at request validation and repository update layers
                assertFailsWith<IllegalArgumentException> {
                    UpsertCodexApiProviderRequest(
                        label = "BadApi",
                        baseUrl = "https://api.example.test/v1",
                        apiKey = "sk-secret-123456",
                        capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch),
                    )
                }
                val apiProvider = assertIs<ProviderMutationResult.Success>(
                    repo.upsertCodexApi(
                        UpsertCodexApiProviderRequest(
                            label = "CodexProxy",
                            baseUrl = "https://api.example.test/v1",
                            apiKey = "sk-secret-123456",
                            capabilities = setOf(ProviderCapability.Llm),
                        ),
                        t0,
                    ),
                ).record
                assertIs<ProviderMutationResult.Invalid>(
                    repo.updateProvider(
                        UpdateProviderRequest(
                            id = apiProvider.id,
                            expectedGeneration = apiProvider.generation,
                            capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch),
                        ),
                        t0,
                    ),
                )
                assertTrue(repo.delete(apiProvider.id))

                // Rename uniqueness, missing row, CAS generation conflict, and model overrides persistence
                assertEquals(
                    ProviderMutationResult.LabelConflict,
                    repo.updateProvider(UpdateProviderRequest(id = "cred-pg-1", expectedGeneration = created.generation, label = "Personal"), t0),
                )
                assertEquals(
                    ProviderMutationResult.NotFound,
                    repo.updateProvider(UpdateProviderRequest(id = "missing-id", expectedGeneration = 0L, label = "Unused"), t0),
                )
                assertEquals(
                    ProviderMutationResult.GenerationConflict,
                    repo.updateProvider(UpdateProviderRequest(id = "cred-pg-1", expectedGeneration = 99L, label = "Stale"), t0),
                )
                val renamed = assertIs<ProviderMutationResult.Success>(
                    repo.updateProvider(
                        UpdateProviderRequest(
                            id = "cred-pg-1",
                            expectedGeneration = created.generation,
                            label = "Work-Renamed",
                            imageModel = ProviderImageModelPatch("gpt-image-1"),
                            extraModelIds = listOf(OpenAiModelId("extra-pg-model")),
                            modelOverrides = listOf(ProviderModelOverrideRule("gpt-6*", contextWindow = 256_000L)),
                        ),
                        t0,
                    ),
                ).record
                assertEquals("Work-Renamed", renamed.label)
                assertEquals("gpt-image-1", renamed.imageModel)
                assertEquals(listOf(OpenAiModelId("extra-pg-model")), renamed.extraModelIds)
                assertEquals(listOf(ProviderModelOverrideRule("gpt-6*", contextWindow = 256_000L)), renamed.modelOverrides)
                assertEquals(
                    ProviderMutationResult.GenerationConflict,
                    repo.updateProvider(UpdateProviderRequest(id = "cred-pg-1", expectedGeneration = created.generation, label = "StaleAgain"), t0),
                )

                // Mark RefreshFailed preserves last tokens while bumping generation via CAS
                val t1 = Instant.parse("2026-12-04T01:00:00Z")
                val failed = repo.markOAuthRefreshFailed(
                    "cred-pg-1",
                    expectedGeneration = renamed.generation,
                    error = "503 upstream",
                    failedAt = t1,
                )
                assertEquals(ProviderHealth.RefreshFailed, failed?.health)
                assertEquals("access-1", failed?.tokens?.accessToken)
                assertEquals(renamed.generation + 1L, failed?.generation)

                // Stale generation refresh is discarded; Relogin bumps generation and resets RefreshFailed -> Active
                assertNull(repo.commitOAuthRefresh("cred-pg-1", expectedGeneration = renamed.generation, payload = payload1, now = t1))
                val relogged = repo.commitOAuthRelogin(
                    id = "cred-pg-1",
                    payload = payload1.copy(
                        tokens = OpenAiSubscriptionTokens("id-2", "access-2", "refresh-2", "acct-pg-1"),
                        lastRefreshAt = t1,
                    ),
                    now = t1,
                )
                assertEquals(renamed.generation + 2L, relogged?.generation)
                assertEquals(ProviderHealth.Active, relogged?.health)
                assertNull(relogged?.lastError)
                assertEquals("access-2", relogged?.tokens?.accessToken)

                // Read-only SQL role MUST NOT read cloud_providers
                val roSql = PostgresAgentSql(database)
                val queryRes = roSql.query("SELECT * FROM cloud_providers")
                assertNotNull(queryRes.error)
                assertNull(queryRes.rows)

                // Deleting row prevents late commitOAuthRelogin from resurrecting it
                assertTrue(repo.delete("cred-pg-1"))
                assertNull(repo.findById("cred-pg-1"))
                assertNull(repo.commitOAuthRelogin("cred-pg-1", payload1, t1))
                assertEquals(listOf("cred-pg-2"), repo.listAll().map { it.id })
            }
        }
    }
}
