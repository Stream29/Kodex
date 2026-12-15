package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.cli.sessiontitle.DefaultSessionTitleModel
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

val cloudProvidersMigrationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("fresh and old protocol constraints accept DeepSeek, preserving old rows and check identity on restart") {
        withIsolatedCloudPostgresSchema(adminPool(), schemaPrefix = "mig_protocol", enableReadOnlyPool = false) { db, _ ->
            val repo = PostgresProviderRepository(db)
            val request = UpsertApiKeyProviderRequest(
                protocol = ProviderProtocol.DeepSeekResponses, label = "ds", apiKey = "synthetic-only",
            )
            val now = Clock.System.now()
            val fresh = assertIs<ProviderMutationResult.Success>(repo.upsertApiKey(request, now)).record
            assertEquals(ProviderProtocol.DeepSeekResponses, fresh.protocol)
            assertTrue(repo.delete(fresh.id))
            val old = assertIs<ProviderMutationResult.Success>(
                repo.upsertApiKey(request.copy(protocol = ProviderProtocol.CodexApi, baseUrl = fresh.baseUrl, label = "old"), now),
            ).record
            db.transaction {
                exec(
                    """ALTER TABLE cloud_providers DROP CONSTRAINT chk_cloud_providers_protocol,
                        ADD CONSTRAINT chk_cloud_providers_protocol CHECK (protocol IN ('chatgpt_oauth', 'codex_api'))""",
                )
            }
            fun constraintId(): Long = db.transaction {
                exec(
                    """SELECT oid FROM pg_constraint WHERE conrelid='cloud_providers'::regclass
                        AND conname='chk_cloud_providers_protocol' AND convalidated""",
                ) { rows -> check(rows.next()); rows.getLong(1) } ?: error("Missing validated constraint")
            }
            val original = constraintId()
            migrateCloudProvidersAndSettingsBeforeLoad(db)
            val upgraded = constraintId()
            assertTrue(original != upgraded)
            val ds = assertIs<ProviderMutationResult.Success>(repo.upsertApiKey(request, now)).record
            assertIs<ProviderMutationResult.Invalid>(
                repo.updateProvider(UpdateProviderRequest(ds.id, ds.generation, imageModel = ProviderImageModelPatch("img")), now),
            )
            assertIs<ProviderMutationResult.Invalid>(
                repo.upsertApiKey(request.copy(id = old.id, expectedGeneration = old.generation), now),
            )
            migrateCloudProvidersAndSettingsBeforeLoad(db)
            assertEquals(upgraded, constraintId())
            assertEquals(old, repo.findById(old.id))
            assertEquals(ds, repo.findById(ds.id))
        }
    }

    test("strict PG settings load upgrades legacy title shapes exactly once") {
        withIsolatedCloudPostgresSchema(adminPool(), schemaPrefix = "mig_title", enableReadOnlyPool = false) { db, _ ->
            val repository = PostgresProviderRepository(db)
            suspend fun provider(label: String, capability: ProviderCapability) = assertIs<ProviderMutationResult.Success>(
                repository.upsertApiKey(
                    UpsertApiKeyProviderRequest(
                        label = label,
                        baseUrl = "https://fixture.invalid/v1",
                        apiKey = "fixture-only",
                        capabilities = setOf(capability),
                    ),
                    now = Clock.System.now(),
                ),
            ).record.id

            val persistence = PostgresUnifiedSettingsPersistence(db)
            val defaults = UnifiedSettings(defaultBackendSettings(), CliFrontendSettings())
            persistence.load(defaults)
            fun seed(title: String) = db.transaction {
                exec(
                    """
                    UPDATE cloud_settings SET backend_json =
                        jsonb_set(backend_json::jsonb, '{sessionTitle}', '$title'::jsonb)::text
                    """.trimIndent(),
                )
            }
            fun rawTitle(): String = db.transaction {
                exec("SELECT backend_json::jsonb -> 'sessionTitle' FROM cloud_settings") { rows ->
                    check(rows.next())
                    rows.getString(1)
                } ?: error("missing settings")
            }

            seed("""{"enabled":true,"providerId":null}""")
            assertEquals(SessionTitleSettings(), persistence.load(defaults).backend.sessionTitle)
            provider("Image only", ProviderCapability.Image)
            val llm = provider("First LLM", ProviderCapability.Llm)
            assertEquals(SessionTitleSettings(), persistence.load(defaults).backend.sessionTitle)

            for ((legacy, expected) in listOf(
                """{"enabled":false,"providerId":"$llm","model":null}""" to null,
                """{"enabled":true,"providerId":null}""" to llm,
                """{"enabled":true,"providerId":"explicit","model":null}""" to "explicit",
                """{"providerId":null,"model":null}""" to llm,
                """{"model":"${DefaultSessionTitleModel.value}","providerId":null}""" to null,
            )) {
                seed(legacy)
                val loaded = persistence.load(defaults)
                assertEquals(SessionTitleSettings(providerId = expected), loaded.backend.sessionTitle)
                val upgraded = rawTitle()
                assertFalse("\"enabled\"" in upgraded)
                assertEquals(loaded, persistence.load(defaults))
                assertEquals(upgraded, rawTitle())
            }
        }
    }

    test("single-transaction PG migration moves custom_models_json into extra_models_json and model_overrides_json, drops old column, and stays idempotent") {
        withIsolatedCloudPostgresSchema(adminPool(), schemaPrefix = "mig_prov", enableReadOnlyPool = true) { db, _ ->
            val repo = PostgresProviderRepository(db)

            fun hasLegacyColumn(): Boolean = db.transaction {
                exec(
                    """
                    SELECT 1 FROM information_schema.columns
                    WHERE table_schema = current_schema()
                      AND table_name = 'cloud_providers'
                      AND column_name = 'custom_models_json'
                    """.trimIndent(),
                ) { it.next() } ?: false
            }

            // 1. Empty table with legacy custom_models_json column migrates cleanly
            db.transaction {
                exec("DELETE FROM cloud_providers")
                exec("ALTER TABLE cloud_providers DROP COLUMN extra_models_json")
                exec("ALTER TABLE cloud_providers DROP COLUMN model_overrides_json")
                exec("ALTER TABLE cloud_providers ADD COLUMN custom_models_json TEXT NOT NULL DEFAULT '[]'")
            }
            assertTrue(hasLegacyColumn())
            migrateCloudProvidersAndSettingsBeforeLoad(db)
            assertFalse(hasLegacyColumn())
            assertEquals(emptyList(), repo.listAll())

            // 2. Mixed rows (windowed + pure ID + duplicate ID) migrate losslessly and drop legacy column
            db.transaction {
                exec("ALTER TABLE cloud_providers DROP COLUMN extra_models_json")
                exec("ALTER TABLE cloud_providers DROP COLUMN model_overrides_json")
                exec("ALTER TABLE cloud_providers ADD COLUMN custom_models_json TEXT NOT NULL DEFAULT '[]'")
                exec(
                    """
                    INSERT INTO cloud_providers (
                        id, label, protocol, capabilities_json, compaction_strategy_json,
                        base_url, api_key, image_model, custom_models_json,
                        health, generation, created_at, updated_at
                    ) VALUES (
                        'mig-relay', 'MigRelay', 'codex_api', '["llm"]', '{"type":"local_summary"}',
                        'https://relay.invalid/v1', 'sk-mig', NULL,
                        '[{"id":"pure-id"},{"id":"windowed-id","contextWindowTokens":256000,"effectiveContextWindowPercent":90},{"id":"pure-id"}]',
                        'active', 0, NOW(), NOW()
                    )
                    """.trimIndent(),
                )
            }
            migrateCloudProvidersAndSettingsBeforeLoad(db)
            assertFalse(hasLegacyColumn())

            val migrated = assertNotNull(repo.findById("mig-relay"))
            assertEquals(listOf(OpenAiModelId("pure-id"), OpenAiModelId("windowed-id")), migrated.extraModelIds)
            assertEquals(
                listOf(
                    ProviderModelOverrideRule(
                        pattern = "windowed-id",
                        contextWindow = 256_000L,
                        effectiveContextWindowPercent = 90L,
                    ),
                ),
                migrated.modelOverrides,
            )

            // 3. Re-running migration is idempotent and preserves already-migrated data
            migrateCloudProvidersAndSettingsBeforeLoad(db)
            assertFalse(hasLegacyColumn())
            assertEquals(migrated.extraModelIds, repo.findById("mig-relay")?.extraModelIds)
            assertEquals(migrated.modelOverrides, repo.findById("mig-relay")?.modelOverrides)

            // 4. Legacy custom_models_json containing wildcard '*' is rejected and rolled back cleanly
            db.transaction {
                exec("ALTER TABLE cloud_providers ADD COLUMN custom_models_json TEXT NOT NULL DEFAULT '[]'")
                exec("UPDATE cloud_providers SET custom_models_json = '[{\"id\":\"gpt-6*\",\"contextWindowTokens\":200000}]' WHERE id = 'mig-relay'")
            }
            assertFailsWith<IllegalArgumentException> {
                migrateCloudProvidersAndSettingsBeforeLoad(db)
            }
            assertTrue(hasLegacyColumn())

            // Clean up legacy column and verify kodex_sql_ro still cannot query cloud_providers
            db.transaction {
                exec("UPDATE cloud_providers SET custom_models_json = '[]' WHERE id = 'mig-relay'")
            }
            migrateCloudProvidersAndSettingsBeforeLoad(db)
            assertFalse(hasLegacyColumn())
            val roQuery = PostgresAgentSql(db).query("SELECT * FROM cloud_providers")
            assertNotNull(roQuery.error)
            assertNull(roQuery.rows)
        }
    }

    test("PG settings migration idempotently strips legacy backend_json shell key without disturbing remaining fields") {
        withIsolatedCloudPostgresSchema(adminPool(), schemaPrefix = "mig_shell", enableReadOnlyPool = false) { db, _ ->
            val persistence = PostgresUnifiedSettingsPersistence(db)
            val defaults = UnifiedSettings(defaultBackendSettings(), CliFrontendSettings())
            persistence.load(defaults)

            // Inject legacy "shell" field into cloud_settings.backend_json.
            db.transaction {
                exec(
                    """
                    UPDATE cloud_settings SET backend_json =
                        jsonb_set(backend_json::jsonb, '{shell}', '{"type":"bash","path":"/bin/bash"}'::jsonb)::text
                    WHERE singleton_key = 1
                    """.trimIndent(),
                )
            }
            fun hasShellKey(): Boolean = db.transaction {
                exec("SELECT jsonb_exists(backend_json::jsonb, 'shell') FROM cloud_settings WHERE singleton_key = 1") { rs ->
                    check(rs.next())
                    rs.getBoolean(1)
                } ?: false
            }
            assertTrue(hasShellKey())

            // Strict load triggers migrateCloudProvidersAndSettingsBeforeLoad and strips "shell".
            val loaded = persistence.load(defaults)
            assertFalse(hasShellKey())
            assertEquals(defaults.backend, loaded.backend)

            // Re-running migration stays idempotent.
            migrateCloudProvidersAndSettingsBeforeLoad(db)
            assertFalse(hasShellKey())
            assertEquals(loaded, persistence.load(defaults))
        }
    }
}
