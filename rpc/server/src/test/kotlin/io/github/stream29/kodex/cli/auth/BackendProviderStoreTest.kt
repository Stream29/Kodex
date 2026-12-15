@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.auth

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.CodexAccountUsageResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsResponse
import io.github.stream29.kodex.openai.CodexTokenUsageProfile
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val backendProviderStoreTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("API key protocols preserve identity and URL across patches and enforce final capability bounds") {
        val repo = InMemoryProviderRepository()
        val now = Clock.System.now()
        val request = UpsertApiKeyProviderRequest(
            label = "gateway", protocol = ProviderProtocol.DeepSeekResponses, apiKey = "synthetic-catalog-fixture",
        )
        assertFailsWith<IllegalArgumentException> { request.copy(baseUrl = " ") }
        assertFailsWith<IllegalArgumentException> { request.copy(protocol = ProviderProtocol.CodexApi) }
        assertFailsWith<IllegalArgumentException> { request.copy(apiKey = null) }
        assertFailsWith<IllegalArgumentException> { request.copy(imageModel = "image") }
        assertFailsWith<IllegalArgumentException> { request.copy(compactionStrategy = ProviderCompactionStrategy.RemoteV2) }
        assertFailsWith<IllegalArgumentException> { request.copy(capabilities = setOf(ProviderCapability.Image)) }
        val row = assertIs<ProviderMutationResult.Success>(repo.upsertApiKey(request, now)).record
        assertEquals("https://api.deepseek.com", row.baseUrl)
        assertFalse(requireNotNull(request.apiKey) in row.toSummary().toString())
        assertNull(row.toProviderTarget("unused", "unused")?.chatGptAccountId)
        assertIs<ProviderMutationResult.Invalid>(
            repo.upsertApiKey(request.copy(id = row.id, expectedGeneration = 0, protocol = ProviderProtocol.CodexApi, baseUrl = row.baseUrl), now),
        )
        val patch = UpdateProviderRequest(row.id, 0, label = "renamed")
        assertIs<ProviderMutationResult.Invalid>(repo.updateProvider(patch.copy(imageModel = ProviderImageModelPatch("img")), now))
        assertIs<ProviderMutationResult.Invalid>(repo.updateProvider(patch.copy(compactionStrategy = ProviderCompactionStrategy.RemoteV2), now))
        val changed = assertIs<ProviderMutationResult.Success>(repo.updateProvider(patch, now)).record
        assertEquals(row.baseUrl, changed.baseUrl)
        assertEquals(row.apiKey, changed.apiKey)
        assertEquals(ProviderMutationResult.GenerationConflict, repo.updateProvider(patch, now))
    }

    test("DeepSeek search uses only verified IDs and defaults from the current connection") {
        coroutineScope {
            val unified = UnifiedSettingsStore.open(InMemoryUnifiedSettingsPersistence(), defaultBackendSettings())
            val (flash, pro) = OpenAiResponsesProtocol.DeepSeekResponses.builtInCatalog
            val secondCatalog = CompletableDeferred<ModelsResponse>()
            val store = BackendProviderStore(
                owner = this, repository = InMemoryProviderRepository(), settingsStore = unified.backendStore,
                loginClient = ControlledRefreshLoginClient(),
                openAiClient = mockOpenAiClient {
                    fetchModelCatalogWithTarget { target ->
                        val catalog = when (target?.baseUrl) {
                            "https://first.invalid" -> ModelsResponse(listOf(
                                flash.copy(slug = OpenAiModelId("deepseek-flash-preview")),
                                flash.copy(defaultReasoningLevel = ReasoningEffort.Auto),
                                pro.copy(defaultReasoningLevel = ReasoningEffort.Low),
                            ))
                            "https://second.invalid" -> secondCatalog.await()
                            else -> error("Unexpected catalog request")
                        }
                        OpenAiModelCatalogFetchResult.Success(catalog)
                    }
                },
                waitMaintenance = { awaitCancellation() },
            )
            try {
                store.start()
                val provider = store.upsertApiKeyProvider(UpsertApiKeyProviderRequest(
                    label = "search", protocol = ProviderProtocol.DeepSeekResponses,
                    baseUrl = "https://first.invalid", apiKey = "synthetic",
                    capabilities = setOf(ProviderCapability.WebSearch),
                ))
                suspend fun route() = store.resolveWebSearchTarget { error(it) }
                assertNull(route())
                unified.backendStore.update { it.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = provider.id)) }
                assertNull(store.catalogManager.storeOrNull(provider.id))
                assertEquals(flash.slug, assertNotNull(route()).model)
                val both = store.updateProvider(UpdateProviderRequest(
                    provider.id, provider.generation, capabilities = setOf(ProviderCapability.WebSearch, ProviderCapability.Llm),
                ))
                suspend fun awaitCatalog() = withTimeout(5.seconds) {
                    store.providerCatalogs.first { it.single().catalogStatus.lastSucceededAt != null }
                }
                awaitCatalog()
                val first = assertNotNull(route())
                assertEquals(pro.slug, first.model)
                assertEquals(ReasoningEffort.Low, first.effort)
                store.updateProvider(UpdateProviderRequest(
                    provider.id, both.generation, baseUrl = "https://second.invalid", apiKey = "synthetic-next",
                ))
                val cold = assertNotNull(route())
                assertEquals("https://second.invalid", cold.target.baseUrl)
                assertEquals(flash.slug, cold.model)
                assertEquals(ReasoningEffort.High, cold.effort)
                secondCatalog.complete(ModelsResponse(emptyList()))
                awaitCatalog()
                val missing = assertFailsWith<IllegalStateException> { route() }
                assertTrue(missing.message.orEmpty().contains("no compatible model"))
            } finally {
                store.close()
            }
        }
    }

    test("DeepSeek and OpenAI defaults follow the target protocol without reviving tool routes") {
        coroutineScope {
            val unified = UnifiedSettingsStore.open(InMemoryUnifiedSettingsPersistence(), defaultBackendSettings())
            val store = BackendProviderStore(
                owner = this, repository = InMemoryProviderRepository(), settingsStore = unified.backendStore,
                loginClient = ControlledRefreshLoginClient(),
                openAiClient = mockOpenAiClient { fetchModelCatalogWithTarget { OpenAiModelCatalogFetchResult.HttpFailure(401) } },
                waitMaintenance = { awaitCancellation() },
            )
            try {
                store.start()
                val ds = UpsertApiKeyProviderRequest(
                    label = "ds", protocol = ProviderProtocol.DeepSeekResponses, apiKey = "fixture",
                    extraModelIds = listOf(OpenAiModelId("deepseek-flash-extra")),
                )
                val deep = store.upsertApiKeyProvider(ds)
                fun selection() = unified.backendStore.settings.value.newSession.providerConfig as AgentProviderSelection.Responses
                assertEquals(OpenAiModelId("deepseek-flash"), selection().model)
                assertEquals(ReasoningEffort.High, selection().reasoningEffort)
                assertEquals(ReasoningEffort.High, unified.backendStore.settings.value.sessionTitle.reasoningEffort)
                val route = assertNotNull(store.resolveSessionTitleTarget())
                assertEquals(OpenAiResponsesProtocol.DeepSeekResponses, route.target.protocol)
                assertEquals(selection(), route.selection)
                val flash = selection().bind(deep.id)
                assertEquals(flash, store.resolveResponses(null, Patch.Responses(providerId = deep.id)))
                val pro = OpenAiModelId("deepseek-v4-pro")
                assertEquals(flash.copy(model = pro), store.resolveResponses(
                    flash.copy(reasoningEffort = ReasoningEffort.Low), Patch.Responses(model = pro),
                ))
                assertNull(store.resolveResponses(flash, Patch.Responses(reasoningEffort = ReasoningEffort.Custom("ultra"))))
                val savedTitle = unified.backendStore.settings.value.sessionTitle
                unified.backendStore.update { it.copy(sessionTitle = savedTitle.copy(model = OpenAiModelId("revoked"))) }
                assertNull(store.resolveSessionTitleTarget())
                unified.backendStore.update { it.copy(sessionTitle = savedTitle) }
                val entry = store.providerCatalogs.value.single()
                assertNull(entry.chooseResponses(model = OpenAiModelId("deepseek-flash-extra"), reasoningEffort = ReasoningEffort.High))
                assertNull(entry.chooseResponses(model = OpenAiModelId("deepseek-flash-preview")))
                assertEquals(1_048_576L, store.resolveModelInfo(deep.id, OpenAiModelId("deepseek-flash-preview")).contextWindow)
                assertNull(entry.chooseResponses(reasoningEffort = ReasoningEffort.Custom("ultra")))
                assertNull(entry.copy(baseModels = emptyList()).chooseResponses())
                val missingDefault = entry.copy(baseModels = listOf(entry.baseModels.first().copy(defaultReasoningLevel = null)))
                assertNull(missingDefault.chooseResponses())
                assertNotNull(missingDefault.chooseResponses(reasoningEffort = ReasoningEffort.Low))
                val api = store.upsertApiKeyProvider(UpsertApiKeyProviderRequest(
                    label = "api", baseUrl = "https://fixture.invalid", apiKey = "fixture",
                    capabilities = setOf(ProviderCapability.Llm, ProviderCapability.Image),
                ))
                store.deleteProvider(deep.id)
                assertEquals(api.id, selection().providerId)
                assertEquals(OpenAiModelId("gpt-6.2-sol"), selection().model)
                assertEquals(ReasoningEffort.Medium, selection().reasoningEffort)
                assertNull(unified.backendStore.settings.value.sessionTitle.providerId)
                assertNull(unified.backendStore.settings.value.toolRouting.imageProviderId)
                val next = store.upsertApiKeyProvider(ds)
                store.deleteProvider(api.id)
                assertEquals(next.id, selection().providerId)
                assertEquals(ReasoningEffort.High, selection().reasoningEffort)
                assertNull(unified.backendStore.settings.value.sessionTitle.providerId)
            } finally {
                store.close()
            }
        }
    }

    test("ProviderRepository enforces capability upper bounds, unique labels, and protocol restrictions") {
        val now = Instant.parse("2026-12-08T00:00:00Z")
        val repo = InMemoryProviderRepository()

        // CodexApi rejects WebSearch capability (upper bound is {Llm, Image}) and empty capabilities.
        assertFailsWith<IllegalArgumentException> {
            UpsertApiKeyProviderRequest(
                label = "bad-codex-api",
                baseUrl = "https://api.example.test/v1",
                apiKey = "sk-secret-key-123456",
                capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            UpsertApiKeyProviderRequest(
                label = "empty-caps",
                baseUrl = "https://api.example.test/v1",
                apiKey = "sk-secret-key-123456",
                capabilities = emptySet(),
            )
        }

        // Valid CodexApi with Llm + Image succeeds and masks API key in summary.
        val created = assertIs<ProviderMutationResult.Success>(
            repo.upsertApiKey(
                UpsertApiKeyProviderRequest(
                    label = "proxy-api",
                    baseUrl = "https://api.example.test/v1",
                    apiKey = "sk-test-secret-abcdef",
                    capabilities = setOf(ProviderCapability.Llm, ProviderCapability.Image),
                    compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
                ),
                now,
            ),
        ).record
        assertEquals(ProviderProtocol.CodexApi, created.protocol)
        val summary = created.toSummary()
        assertFalse("sk-test-secret-abcdef" in summary.toString())
        assertTrue(summary.apiKeyMasked!!.endsWith("cdef"))

        // Duplicate label rejected on create and update.
        assertEquals(
            ProviderMutationResult.LabelConflict,
            repo.upsertApiKey(
                UpsertApiKeyProviderRequest(
                    label = "proxy-api",
                    baseUrl = "https://api2.example.test/v1",
                    apiKey = "sk-other-key-999999",
                    capabilities = setOf(ProviderCapability.Llm),
                ),
                now,
            ),
        )

        // Updating CodexApi to include WebSearch is also rejected.
        assertIs<ProviderMutationResult.Invalid>(
            repo.updateProvider(
                UpdateProviderRequest(
                    id = created.id,
                    expectedGeneration = created.generation,
                    capabilities = setOf(ProviderCapability.Llm, ProviderCapability.WebSearch),
                ),
                now,
            ),
        )

        // Stale expectedGeneration returns GenerationConflict.
        assertEquals(
            ProviderMutationResult.GenerationConflict,
            repo.updateProvider(
                UpdateProviderRequest(
                    id = created.id,
                    expectedGeneration = created.generation + 1L,
                    label = "stale-update",
                ),
                now,
            ),
        )

        // Whole-value imageModel patch sets and clears imageModel atomically.
        val withImage = assertIs<ProviderMutationResult.Success>(
            repo.updateProvider(
                UpdateProviderRequest(
                    id = created.id,
                    expectedGeneration = created.generation,
                    imageModel = ProviderImageModelPatch("gpt-image-1"),
                ),
                now,
            ),
        ).record
        assertEquals("gpt-image-1", withImage.imageModel)
        val clearedImage = assertIs<ProviderMutationResult.Success>(
            repo.updateProvider(
                UpdateProviderRequest(
                    id = created.id,
                    expectedGeneration = withImage.generation,
                    imageModel = ProviderImageModelPatch(null),
                ),
                now,
            ),
        ).record
        assertNull(clearedImage.imageModel)

        // ChatGptOAuth allows all three capabilities, supports extraModelIds/modelOverrides, but rejects custom baseUrl/apiKey.
        val oauth = assertIs<ProviderMutationResult.Success>(
            repo.createOAuth(
                id = "oauth-1",
                label = "work-oauth",
                payload = CredentialWritePayload.fromTokens(
                    providerTokens("acct-1", "work@example.com", "plus", "acc-1", "ref-1", now + 2.hours),
                    now,
                ),
                now = now,
            ),
        ).record
        assertEquals(
            setOf(ProviderCapability.Llm, ProviderCapability.WebSearch, ProviderCapability.Image),
            oauth.capabilities,
        )
        assertIs<ProviderMutationResult.Invalid>(
            repo.updateProvider(UpdateProviderRequest(id = oauth.id, expectedGeneration = oauth.generation, baseUrl = "https://custom.invalid"), now),
        )
        assertIs<ProviderMutationResult.Invalid>(
            repo.updateProvider(UpdateProviderRequest(id = oauth.id, expectedGeneration = oauth.generation, apiKey = "sk-invalid"), now),
        )
        val oauthUpdated = assertIs<ProviderMutationResult.Success>(
            repo.updateProvider(
                UpdateProviderRequest(
                    id = oauth.id,
                    expectedGeneration = oauth.generation,
                    extraModelIds = listOf(OpenAiModelId("oauth-extra")),
                    modelOverrides = listOf(ProviderModelOverrideRule(pattern = "gpt-6*", contextWindow = 256_000L)),
                ),
                now,
            ),
        ).record
        assertEquals(listOf(OpenAiModelId("oauth-extra")), oauthUpdated.extraModelIds)
        assertEquals(1, oauthUpdated.modelOverrides.size)
    }

    test("provider reference closure disables title generation without falling back") {
        coroutineScope {
            val clock = MutableClock(Instant.parse("2026-12-08T00:00:00Z"))
            val repo = InMemoryProviderRepository()
            val unified = UnifiedSettingsStore.open(InMemoryUnifiedSettingsPersistence(), defaultBackendSettings())
            val store = BackendProviderStore(
                owner = this,
                repository = repo,
                settingsStore = unified.backendStore,
                loginClient = ControlledRefreshLoginClient(),
                openAiClient = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(OpenAiResponsesProtocol.ChatGptOAuth.builtInCatalog)) } },
                clock = clock,
                waitMaintenance = { awaitCancellation() },
            )
            try {
                store.start()

                // First OAuth provider binds new session and title; null tool routes stay disabled.
                val p1 = store.commitOAuthLogin(
                    OpenAiOAuthTarget.CreateNew("p1-oauth"),
                    providerTokens("acct-1", "p1@example.com", "plus", "acc-1", "ref-1", clock.now() + 2.hours),
                )
                assertEquals(p1.id, unified.backendStore.settings.value.sessionTitle.providerId)
                assertNotNull(store.resolveSessionTitleTarget())
                unified.backendStore.update { it.copy(sessionTitle = it.sessionTitle.copy(providerId = null)) }
                store.commitOAuthLogin(
                    OpenAiOAuthTarget.Relogin(p1.id),
                    providerTokens("acct-1", "p1@example.com", "plus", "acc-1b", "ref-1b", clock.now() + 2.hours),
                )
                assertNull(store.resolveSessionTitleTarget())
                // Second provider (CodexApi with Llm + Image) created afterwards.
                clock.current += 1.hours
                val p2 = store.upsertApiKeyProvider(
                    UpsertApiKeyProviderRequest(
                        label = "p2-api",
                        baseUrl = "https://api.example.test/v1",
                        apiKey = "sk-p2-secret-123456",
                        capabilities = setOf(ProviderCapability.Llm, ProviderCapability.Image),
                    ),
                )
                assertNull(unified.backendStore.settings.value.sessionTitle.providerId)
                assertNull(store.resolveSessionTitleTarget())

                // Explicit settings pointing toolRouting and session defaults at p1.
                unified.backendStore.update { current ->
                    current.copy(
                        toolRouting = ToolRoutingSettings(webSearchProviderId = p1.id, imageProviderId = p1.id),
                        newSession = current.newSession.copy(providerConfig =
                            (current.newSession.providerConfig as AgentProviderSelection.Responses).copy(providerId = p1.id)),
                        sessionTitle = current.sessionTitle.copy(providerId = p1.id),
                    )
                }

                // 1. Disabling WebSearch + Image on p1 clears toolRouting to null without touching LLM defaults.
                val p1Gen = requireNotNull(store.getProviderRecord(p1.id)).generation
                store.updateProvider(
                    UpdateProviderRequest(
                        id = p1.id,
                        expectedGeneration = p1Gen,
                        capabilities = setOf(ProviderCapability.Llm),
                    ),
                )
                val afterToolDisable = unified.backendStore.settings.value
                assertNull(afterToolDisable.toolRouting.webSearchProviderId)
                assertNull(afterToolDisable.toolRouting.imageProviderId)
                assertEquals(p1.id, (afterToolDisable.newSession.providerConfig as AgentProviderSelection.Responses).providerId)
                assertEquals(p1.id, afterToolDisable.sessionTitle.providerId)

                // Only newSession falls back after p1 is deleted.
                unified.backendStore.update { current ->
                    current.copy(toolRouting = current.toolRouting.copy(imageProviderId = p2.id))
                }
                assertTrue(store.deleteProvider(p1.id))
                val afterDeleteP1 = unified.backendStore.settings.value
                assertNull(afterDeleteP1.toolRouting.webSearchProviderId)
                assertEquals(p2.id, afterDeleteP1.toolRouting.imageProviderId)
                assertEquals(p2.id, (afterDeleteP1.newSession.providerConfig as AgentProviderSelection.Responses).providerId)
                assertNull(afterDeleteP1.sessionTitle.providerId)
                assertNull(store.resolveSessionTitleTarget())

                // Explicit deleted providerId must NEVER silently drift when resolving execution target.
                assertNull(store.resolveLlmExecutionTarget(p1.id))

                // 2. Disabling Llm on p2 (leaving Image only) clears newSession & sessionTitle to null while keeping image routing.
                unified.backendStore.update { it.copy(sessionTitle = it.sessionTitle.copy(providerId = p2.id)) }
                val p2ImageOnly = store.updateProvider(
                    UpdateProviderRequest(
                        id = p2.id,
                        expectedGeneration = p2.generation,
                        capabilities = setOf(ProviderCapability.Image),
                    ),
                )
                val afterLlmDisable = unified.backendStore.settings.value
                assertEquals(p2.id, afterLlmDisable.toolRouting.imageProviderId)
                assertNull((afterLlmDisable.newSession.providerConfig as AgentProviderSelection.Responses).providerId)
                assertNull(afterLlmDisable.sessionTitle.providerId)
                assertNull(store.resolveLlmExecutionTarget(p2.id))
                assertNull(store.resolveSessionTitleTarget())
                store.updateProvider(
                    UpdateProviderRequest(
                        id = p2.id,
                        expectedGeneration = p2ImageOnly.generation,
                        capabilities = setOf(ProviderCapability.Image, ProviderCapability.Llm),
                    ),
                )
                assertEquals(p2.id, unified.backendStore.settings.value.sessionTitle.providerId)
                assertNotNull(store.resolveSessionTitleTarget())

                // 3. Deleting p2 clears imageProviderId to null as well.
                assertTrue(store.deleteProvider(p2.id))
                val afterDeleteAll = unified.backendStore.settings.value
                assertNull(afterDeleteAll.toolRouting.webSearchProviderId)
                assertNull(afterDeleteAll.toolRouting.imageProviderId)
                assertNull((afterDeleteAll.newSession.providerConfig as AgentProviderSelection.Responses).providerId)
                assertNull(afterDeleteAll.sessionTitle.providerId)
            } finally {
                store.close()
            }
        }
    }

    test("OAuth provider lifecycle validates labels, masks tokens, handles concurrent relogin CAS, and recovers from refresh failure") {
        coroutineScope {
            val clock = MutableClock(Instant.parse("2026-12-04T00:00:00Z"))
            val repo = InMemoryProviderRepository()
            val unified = UnifiedSettingsStore.open(InMemoryUnifiedSettingsPersistence(), defaultBackendSettings())
            val login = ControlledRefreshLoginClient()
            val initialSweepFinished = CompletableDeferred<Unit>()
            val store = BackendProviderStore(
                owner = this,
                repository = repo,
                settingsStore = unified.backendStore,
                loginClient = login,
                openAiClient = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } },
                clock = clock,
                waitMaintenance = {
                    initialSweepFinished.complete(Unit)
                    awaitCancellation()
                },
            )
            try {
                store.start()
                initialSweepFinished.await()
                assertEquals(OpenAiAuthState.Unavailable.NotSelected, store.defaultAuthState.value)

                val first = store.commitOAuthLogin(
                    OpenAiOAuthTarget.CreateNew("work"),
                    providerTokens("acct-1", "work@example.com", "plus", "acc-1", "ref-1", clock.now()),
                )
                assertEquals(1, store.providers.value.size)
                val auth = assertIs<OpenAiAuthState.Authenticated>(store.defaultAuthState.value)
                assertEquals(first.id, auth.credentials.credentialId)
                assertEquals("acct-1", auth.credentials.accountId)
                assertEquals(OpenAiSubscriptionPlan.Plus, auth.credentials.planType)

                // Duplicate label rejected on login validation
                val dupError = assertFailsWith<IllegalArgumentException> {
                    store.validateLoginTarget(OpenAiOAuthTarget.CreateNew("work"))
                }
                assertEquals(
                    BusinessErrorCode.CREDENTIAL_LABEL_CONFLICT,
                    assertIs<GlobalOperationRejected>(dupError.cause).code,
                )

                // Summaries contain no raw tokens
                val summaryText = store.providers.value.single().toString()
                assertFalse("acc-1" in summaryText)
                assertFalse("ref-1" in summaryText)

                // Concurrent relogin bumps generation and discards in-flight refresh CAS.
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                login.onRefresh = {
                    entered.complete(Unit)
                    release.await()
                    OpenAiResult.Success(
                        OpenAiSubscriptionTokenRefresh(
                            accessToken = "stale-refresh-access",
                            refreshToken = "stale-refresh-token",
                        ),
                    )
                }
                val refreshJob = async { store.refreshAllDueOAuth() }
                entered.await()
                store.commitOAuthLogin(
                    OpenAiOAuthTarget.Relogin(first.id),
                    providerTokens("acct-1", "work@example.com", "pro", "relogin-access", "relogin-refresh", clock.now()),
                )
                release.complete(Unit)
                refreshJob.await()

                val afterRace = repo.findById(first.id)!!
                assertTrue(afterRace.tokens!!.accessToken.endsWith(".relogin-access"))
                assertEquals("relogin-refresh", afterRace.tokens.refreshToken)
                assertEquals(1L, afterRace.generation)

                // Refresh failure marks RefreshFailed while preserving tokens, then next refresh recovers.
                login.onRefresh = {
                    OpenAiResult.Failure(OpenAiLoginError(
                        503, "opaque-with-no-label ".repeat(20) + "upstream busy: relogin-refresh",
                    ))
                }
                store.refreshAllDueOAuth()
                val failedRow = repo.findById(first.id)!!
                assertEquals(ProviderHealth.RefreshFailed, failedRow.health)
                val detail = requireNotNull(failedRow.lastError)
                assertTrue("HTTP 503" in detail && "upstream busy" in detail)
                assertFalse("opaque-with-no-label" in detail || "relogin-refresh" in detail)
                assertTrue(failedRow.tokens!!.accessToken.endsWith(".relogin-access"))
                assertEquals(OpenAiAuthState.Unavailable.RefreshFailed, store.defaultAuthState.value)

                login.onRefresh = {
                    OpenAiResult.Success(
                        OpenAiSubscriptionTokenRefresh(
                            accessToken = "recovered-access",
                            refreshToken = "recovered-refresh",
                        ),
                    )
                }
                store.refreshAllDueOAuth()
                val recoveredRow = repo.findById(first.id)!!
                assertEquals(ProviderHealth.Active, recoveredRow.health)
                assertNull(recoveredRow.lastError)
                assertEquals("recovered-access", recoveredRow.tokens!!.accessToken)
                assertEquals(
                    "recovered-access",
                    assertIs<OpenAiAuthState.Authenticated>(store.defaultAuthState.value).credentials.accessToken,
                )
            } finally {
                store.close()
            }
        }
    }

    test("non-LLM providers skip /models polling and modelOverrides apply at read boundary without polluting BaseCatalog") {
        coroutineScope {
            val clock = MutableClock(Instant.parse("2026-12-08T00:00:00Z"))
            val repo = InMemoryProviderRepository()
            val unified = UnifiedSettingsStore.open(InMemoryUnifiedSettingsPersistence(), defaultBackendSettings())
            val fetchedBaseUrls = mutableListOf<String>()
            val store = BackendProviderStore(
                owner = this,
                repository = repo,
                settingsStore = unified.backendStore,
                loginClient = ControlledRefreshLoginClient(),
                openAiClient = mockOpenAiClient {
                    fetchModelCatalogWithTarget { target ->
                        target?.baseUrl?.let(fetchedBaseUrls::add)
                        OpenAiModelCatalogFetchResult.Success(
                            ModelsResponse(
                                listOf(
                                    ModelInfo(
                                        slug = OpenAiModelId("gpt-6-sol"),
                                        displayName = "GPT-6-Sol",
                                        contextWindow = 272_000L,
                                    ),
                                ),
                            ),
                        )
                    }
                },
                clock = clock,
                waitMaintenance = { awaitCancellation() },
            )
            try {
                store.start()
                val imageOnly = store.upsertApiKeyProvider(
                    UpsertApiKeyProviderRequest(
                        label = "image-only",
                        baseUrl = "https://image-only.invalid/v1",
                        apiKey = "sk-image-only",
                        capabilities = setOf(ProviderCapability.Image),
                    ),
                )
                val llmRelay = store.upsertApiKeyProvider(
                    UpsertApiKeyProviderRequest(
                        label = "llm-relay",
                        baseUrl = "https://llm-relay.invalid/v1",
                        apiKey = "sk-llm-relay",
                        capabilities = setOf(ProviderCapability.Llm),
                        extraModelIds = listOf(OpenAiModelId("custom-extra")),
                        modelOverrides = listOf(
                            ProviderModelOverrideRule(pattern = "gpt-6-sol", contextWindow = 128_000L),
                            ProviderModelOverrideRule(pattern = "custom-*", contextWindow = 64_000L),
                        ),
                    ),
                )

                // Wait for LLM relay fetch to complete
                val catalogs = store.providerCatalogs.first { entries ->
                    entries.firstOrNull { it.provider.id == llmRelay.id }?.catalogStatus?.lastSucceededAt != null
                }

                // Image-only provider MUST NOT have triggered /models fetch and returns Unavailable on manual refresh
                assertFalse("https://image-only.invalid/v1" in fetchedBaseUrls)
                assertTrue("https://llm-relay.invalid/v1" in fetchedBaseUrls)
                assertNull(store.catalogManager.storeOrNull(imageOnly.id))
                assertEquals(ModelCatalogRefreshOutcome.Unavailable, store.refreshProviderModelCatalog(imageOnly.id).outcome)

                // Wire ProviderCatalogEntry carries un-overridden baseModels, while .models and resolveModelInfo apply overrides
                val relayEntry = catalogs.single { it.provider.id == llmRelay.id }
                assertEquals(272_000L, relayEntry.baseModels.first { it.slug == OpenAiModelId("gpt-6-sol") }.contextWindow)
                assertEquals(128_000L, relayEntry.models.first { it.slug == OpenAiModelId("gpt-6-sol") }.contextWindow)
                assertEquals(128_000L, store.resolveModelInfo(llmRelay.id, OpenAiModelId("gpt-6-sol")).contextWindow)
                // Exact rule "gpt-6-sol" must NOT leak to unlisted suffix "gpt-6-sol-preview"
                assertEquals(272_000L, store.resolveModelInfo(llmRelay.id, OpenAiModelId("gpt-6-sol-preview")).contextWindow)
                assertEquals(64_000L, store.resolveModelInfo(llmRelay.id, OpenAiModelId("custom-extra")).contextWindow)
            } finally {
                store.close()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    test("syncFromRepository publishes providers only after OAuth usageStores and defaultAuthState are populated") {
        coroutineScope {
            val clock = MutableClock(Instant.parse("2026-12-14T00:00:00Z"))
            val repo = InMemoryProviderRepository()
            val unified = UnifiedSettingsStore.open(InMemoryUnifiedSettingsPersistence(), defaultBackendSettings())
            val store = BackendProviderStore(
                owner = this,
                repository = repo,
                settingsStore = unified.backendStore,
                loginClient = ControlledRefreshLoginClient(),
                openAiClient = mockOpenAiClient {
                    fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
                    getCodexAccountUsage { OpenAiResult.Success(CodexAccountUsageResponse()) }
                    listCodexRateLimitResetCredits { OpenAiResult.Success(CodexRateLimitResetCreditsResponse(availableCount = 1)) }
                    getCodexTokenUsageProfile { OpenAiResult.Success(CodexTokenUsageProfile()) }
                },
                clock = clock,
                waitMaintenance = { awaitCancellation() },
            )
            try {
                store.start()
                val usageFlow = store.providers.flatMapLatest { list ->
                    val oauthId = store.defaultOAuthProviderIdOrNull()
                        ?: list.firstOrNull { it.protocol == ProviderProtocol.ChatGptOAuth }?.id
                    if (oauthId == null) flowOf(SettingsAccountUsageState.Unavailable)
                    else store.getAccountUsageFlow(oauthId)
                }
                val firstAvailable = async {
                    withTimeout(10.seconds) {
                        usageFlow.filterIsInstance<SettingsAccountUsageState.Available>().first()
                    }
                }
                store.commitOAuthLogin(
                    OpenAiOAuthTarget.CreateNew("work"),
                    providerTokens("acct-sync", "sync@example.com", "plus", "acc-sync", "ref-sync", clock.now()),
                )
                firstAvailable.await()
                assertIs<OpenAiAuthState.Authenticated>(store.defaultAuthState.value)
            } finally {
                store.close()
            }
        }
    }
}

private class InMemoryUnifiedSettingsPersistence : UnifiedSettingsPersistence {
    private var stored: UnifiedSettings? = null
    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings = stored ?: defaults
    override suspend fun save(value: UnifiedSettings) {
        stored = value
    }
}

private class MutableClock(var current: Instant) : Clock {
    override fun now(): Instant = current
}

private class ControlledRefreshLoginClient : OpenAiLoginClient {
    var onRefresh: suspend (String) -> OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = {
        OpenAiResult.Failure(OpenAiLoginError(500, "unexpected refresh"))
    }

    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = onRefresh(refreshToken)
}

private fun providerTokens(
    accountId: String,
    email: String,
    plan: String,
    accessTokenSecret: String,
    refreshToken: String,
    expiresAt: Instant,
): OpenAiSubscriptionTokens {
    val idPayload = buildJsonObject {
        put("email", email)
        put("https://api.openai.com/auth", buildJsonObject {
            put("chatgpt_account_id", accountId)
            put("chatgpt_plan_type", plan)
        })
    }
    val accessPayload = buildJsonObject {
        put("exp", expiresAt.epochSeconds)
    }
    fun jwt(header: String, payload: String): String =
        Base64.UrlSafe.encode(header.encodeToByteArray()).trimEnd('=') + "." +
            Base64.UrlSafe.encode(payload.encodeToByteArray()).trimEnd('=') + ".sig"
    return OpenAiSubscriptionTokens(
        idToken = jwt("{}", idPayload.toString()),
        accessToken = jwt("""{"kid":"$accessTokenSecret"}""", accessPayload.toString()) + ".$accessTokenSecret",
        refreshToken = refreshToken,
        accountId = accountId,
    )
}
