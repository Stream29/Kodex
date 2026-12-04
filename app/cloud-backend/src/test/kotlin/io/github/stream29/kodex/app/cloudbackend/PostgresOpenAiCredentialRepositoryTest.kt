@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.cli.auth.CreateCredentialResult
import io.github.stream29.kodex.cli.auth.CredentialWritePayload
import io.github.stream29.kodex.cli.auth.RenameCredentialResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val postgresOpenAiCredentialRepositoryTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_PG_HOST") == null) TestConfig.disable() else TestConfig,
) {
    test("Postgres credential table enforces UNIQUE labels, CAS generations, non-resurrection, and denies read-only SQL access") {
        withTimeout(45.seconds) {
            withFrontendHttpFixture(listen = false) { fix ->
                val repo = PostgresOpenAiCredentialRepository(fix.database)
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

                val created = assertIs<CreateCredentialResult.Success>(
                    repo.createNew(id = "cred-pg-1", label = "Work", payload = payload1, now = t0),
                ).record
                assertEquals(0L, created.generation)
                assertEquals(CloudOpenAiCredentialStatus.Active, created.status)

                // Unique label constraint
                assertEquals(
                    CreateCredentialResult.LabelConflict,
                    repo.createNew(id = "cred-pg-2", label = "Work", payload = payload1, now = t0),
                )
                assertIs<CreateCredentialResult.Success>(
                    repo.createNew(id = "cred-pg-2", label = "Personal", payload = payload1, now = t0),
                )

                // Rename uniqueness & missing row
                assertEquals(RenameCredentialResult.LabelConflict, repo.rename("cred-pg-1", "Personal", t0))
                assertEquals(RenameCredentialResult.NotFound, repo.rename("missing-id", "Unused", t0))
                val renamed = assertIs<RenameCredentialResult.Success>(repo.rename("cred-pg-1", "Work-Renamed", t0)).record
                assertEquals("Work-Renamed", renamed.label)

                // Mark RefreshFailed preserves last tokens while bumping generation via CAS
                val t1 = Instant.parse("2026-12-04T01:00:00Z")
                val failed = repo.markRefreshFailed("cred-pg-1", expectedGeneration = 0L, error = "503 upstream", failedAt = t1)
                assertEquals(CloudOpenAiCredentialStatus.RefreshFailed, failed?.status)
                assertEquals("access-1", failed?.tokens?.accessToken)
                assertEquals(1L, failed?.generation)

                // Stale generation refresh is discarded; Relogin bumps generation and resets RefreshFailed -> Active
                assertNull(repo.commitRefresh("cred-pg-1", expectedGeneration = 0L, payload = payload1, now = t1))
                val relogged = repo.commitRelogin(
                    id = "cred-pg-1",
                    payload = payload1.copy(
                        tokens = OpenAiSubscriptionTokens("id-2", "access-2", "refresh-2", "acct-pg-1"),
                        lastRefreshAt = t1,
                    ),
                    now = t1,
                )
                assertEquals(2L, relogged?.generation)
                assertEquals(CloudOpenAiCredentialStatus.Active, relogged?.status)
                assertNull(relogged?.lastError)
                assertEquals("access-2", relogged?.tokens?.accessToken)

                // Read-only SQL role MUST NOT read cloud_openai_credentials
                val roSql = PostgresAgentSql(fix.database)
                val queryRes = roSql.query("SELECT * FROM cloud_openai_credentials")
                assertNotNull(queryRes.error)
                assertNull(queryRes.rows)

                // Deleting row prevents late commitRelogin from resurrecting it
                assertTrue(repo.delete("cred-pg-1"))
                assertNull(repo.findById("cred-pg-1"))
                assertNull(repo.commitRelogin("cred-pg-1", payload1, t1))
                assertEquals(listOf("cred-pg-2"), repo.listAll().map { it.id })
            }
        }
    }
}
