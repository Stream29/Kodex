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
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.server.CredentialDiagnostic
import kotlinx.coroutines.withContext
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

    test("OAuth login commits with the provider and a lost claim rolls back both create and relogin") {
        withIsolatedCloudPostgresSchema(adminPool(), schemaPrefix = "provlogin") { database, _ ->
            val repo = PostgresProviderRepository(database)
            val now = Instant.parse("2026-12-04T00:00:00Z")
            val payload = CredentialWritePayload(
                authMode = "chatgpt", accountId = "acct", email = null, planType = null,
                tokens = OpenAiSubscriptionTokens("id", "access", "refresh", "acct"),
                expiresAt = now + 3600.seconds, lastRefreshAt = now,
            )
            val create = AttemptRef("AAAAAAAAAAAAAAAAAAAAAA")
            val relogin = AttemptRef("BBBBBBBBBBBBBBBBBBBBBA")
            database.suspendTransaction {
                exec(
                    """INSERT INTO cloud_oauth_attempts
                       (attempt_id, target_json, context_json, status, expires_at, updated_at)
                       VALUES ('${create.value}', '{}', '{}', 'EXCHANGING', now() + interval '1 minute', now()),
                              ('${relogin.value}', '{}', '{}', 'EXCHANGING', now() + interval '1 minute', now())""",
                )
            }
            suspend fun status(ref: AttemptRef) = database.suspendTransaction {
                exec("SELECT status FROM cloud_oauth_attempts WHERE attempt_id='${ref.value}'") {
                    check(it.next())
                    it.getString(1)
                }
            }
            withContext(OAuthCommit(create, mcp = false)) {
                assertIs<ProviderMutationResult.Success>(repo.createOAuth("work", "Work", payload, now))
                assertEquals("COMMITTED", status(create))
                assertFailsWith<CredentialDiagnostic> { repo.createOAuth("other", "Other", payload, now) }
                assertNull(repo.findById("other"))
                assertFailsWith<CredentialDiagnostic> { repo.commitOAuthRelogin("work", payload, now) }
                assertEquals(0L, repo.findById("work")?.generation)
            }
            withContext(OAuthCommit(relogin, mcp = true)) {
                assertIs<ProviderMutationResult.Success>(repo.createOAuth("other", "Other", payload, now))
            }
            withContext(OAuthCommit(relogin, mcp = false)) {
                assertEquals(ProviderMutationResult.LabelConflict, repo.createOAuth("dup", "Work", payload, now))
                assertNull(repo.commitOAuthRelogin("missing", payload, now))
                assertEquals(1L, repo.commitOAuthRefresh("work", 0L, payload, now)?.generation)
                assertEquals("EXCHANGING", status(relogin))
                assertEquals(2L, repo.commitOAuthRelogin("work", payload, now)?.generation)
                assertEquals("COMMITTED", status(relogin))
            }
        }
    }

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
                val replace = UpsertCodexApiProviderRequest(
                    id = apiProvider.id, expectedGeneration = apiProvider.generation,
                    label = "Renamed", baseUrl = "https://new.example.test/v1",
                )
                val replaced = assertIs<ProviderMutationResult.Success>(repo.upsertCodexApi(replace, t0)).record
                assertEquals(apiProvider.apiKey, replaced.apiKey)
                assertEquals(replace.baseUrl, replaced.baseUrl)
                assertEquals(apiProvider.generation + 1L, replaced.generation)
                assertEquals(ProviderMutationResult.GenerationConflict, repo.upsertCodexApi(replace, t0))
                assertIs<ProviderMutationResult.Invalid>(repo.upsertCodexApi(replace.copy(id = created.id), t0))
                assertNull(repo.commitOAuthRelogin(apiProvider.id, payload1, t0))
                assertNull(repo.commitOAuthRefresh(apiProvider.id, replaced.generation, payload1, t0))
                assertEquals(replaced, repo.findByLabel("Renamed"))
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
