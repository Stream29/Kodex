package io.github.stream29.kodex.provider

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.snapshotOrNull
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSection
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSnapshot
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageState
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredit
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetCredits
import io.github.stream29.kodex.rpc.models.BoundSetting
import io.github.stream29.kodex.rpc.models.BoundSetting.Resolved
import io.github.stream29.kodex.rpc.models.BoundSetting.Unset
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.RecordedRunnerSetting
import io.github.stream29.kodex.rpc.models.SettingChoice
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val providerOwnershipTest by testSuite {
    val tenant = ResourceOwner.Tenant(TenantId("00000000-0000-4000-8000-000000000011"))
    val member = UserContext(UserId("00000000-0000-4000-8000-000000000001"), tenant.tenantId, TenantRole.Member)
    val tenantAdmin = UserContext(UserId("00000000-0000-4000-8000-000000000002"), tenant.tenantId, TenantRole.Admin)
    val admin = UserContext(UserId("00000000-0000-4000-8000-000000000003"), tenant.tenantId, TenantRole.Owner)
    val outsider = UserContext(UserId("00000000-0000-4000-8000-000000000004"), TenantId("00000000-0000-4000-8000-000000000012"), TenantRole.Owner)
    val personal = ResourceOwner.User(member.userId, member.tenantId)
    val now = Instant.fromEpochSeconds(42)
    val summary = ProviderSummary(
        id = "p", label = "provider", protocol = ProviderProtocol.ChatGptOAuth,
        capabilities = setOf(ProviderCapability.Llm), compactionStrategy = ProviderCompactionStrategy.RemoteV2,
        baseUrl = "https://private.invalid", apiKeyMasked = "partial", accountId = "account", email = "private@example.invalid",
        lastRefreshAt = now, health = ProviderHealth.RefreshFailed, lastError = "private diagnostic",
        updatedAt = now, owner = tenant,
    )
    val entry = ProviderCatalogEntry(summary, emptyList(), ModelCatalogStatus(ModelCatalogSource.Remote, 0, now))

    test("omitted scope is personal and a tenant owner or admin cannot manage another user's provider") {
        assertEquals(personal, member.providerOwner(null))
        assertEquals(personal, member.providerOwner(ResourceScope.User))
        assertEquals(tenant, member.providerOwner(ResourceScope.Tenant))
        assertNull(summary.copy(owner = null).forCaller(member))
        for (caller in listOf(member, tenantAdmin, admin, outsider)) {
            for (owner in listOf(personal, tenant, ResourceOwner.Platform)) {
                val visible = owner == ResourceOwner.Platform || owner == personal && caller == member ||
                    owner == tenant && caller != outsider
                val writable = owner == personal && caller == member || owner == tenant && (caller == admin || caller == tenantAdmin)
                val raw = summary.copy(owner = owner)
                val projected = raw.forCaller(caller)
                assertEquals(visible, projected != null)
                assertEquals(projected, entry.copy(provider = raw).forCaller(caller)?.provider)
                assertEquals(visible && owner != ResourceOwner.Platform, owner.canReadUsage(caller))
                if (writable) {
                    owner.requireProviderWriter(caller)
                    assertEquals(raw, projected)
                } else {
                    assertFailsWith<IllegalArgumentException> { owner.requireProviderWriter(caller) }
                    if (visible) {
                        assertNotNull(projected)
                        assertTrue(projected.readOnly)
                        assertNull(projected.baseUrl)
                        assertNull(projected.apiKeyMasked)
                        assertNull(projected.accountId)
                        assertNull(projected.email)
                        assertNull(projected.lastError)
                        assertNull(projected.lastRefreshAt)
                    }
                }
            }
        }
    }

    test("interactive OAuth binds initiator, scope and target and requires continuing write authority") {
        val mcp = OAuthTarget.Mcp("server")
        val relogin = OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin("p"))
        val create = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("label"))
        val targets = listOf(mcp, relogin, create, OAuthTarget.Mcp("another"))
        for (target in targets) {
            val binding = OAuthWriteBinding(admin, tenant, target)
            for (write in targets) assertEquals(target == write, binding.permits(admin, tenant, write))
            assertFalse(binding.permits(admin.copy(role = TenantRole.Member), tenant, target))
            assertFalse(binding.permits(member.copy(role = TenantRole.Owner), tenant, target))
            assertFalse(binding.permits(admin, admin.providerOwner(null), target))
            assertFalse(binding.copy(owner = ResourceOwner.Platform).permits(admin, ResourceOwner.Platform, target))
            assertFalse(binding.copy(caller = member).permits(member, tenant, target))
            assertTrue(OAuthWriteBinding(member, personal, target).permits(member, personal, target))
        }
        val automatic = OAuthWriteBinding(admin, tenant, OAuthTarget.OpenAi())
        assertTrue(automatic.permits(admin, tenant, create))
        assertFalse(automatic.permits(admin, tenant, relogin))
        assertFalse(automatic.copy(target = create).permits(admin, tenant, OAuthTarget.OpenAi()))
    }

    test("members see tenant health, platform credential changes never appear in public catalogs") {
        assertEquals(ProviderHealth.RefreshFailed, entry.forCaller(member)?.provider?.health)
        val platform = entry.copy(provider = summary.copy(owner = ResourceOwner.Platform))
        val projected = assertNotNull(platform.forCaller(admin))
        assertEquals(ProviderHealth.Active, projected.provider.health)
        assertNull(projected.catalogStatus.lastSucceededAt)
        assertEquals(projected, platform.copy(provider = platform.provider.copy(
            accountId = "another", health = ProviderHealth.Active, updatedAt = Instant.fromEpochSeconds(99),
        )).forCaller(outsider))
    }

    test("read-only usage preserves counts but not reset IDs or diagnostics, including retained snapshots") {
        val snapshot = CodexAccountUsageSnapshot(
            rateLimits = emptyList(), fetchedAt = now,
            resetCredits = CodexRateLimitResetCredits(1, listOf(CodexRateLimitResetCredit("credit", now, null))),
            sectionFailures = mapOf(CodexAccountUsageSection.TokenUsage to "diagnostic"),
        )
        val states = listOf(
            CodexAccountUsageState.Loading(snapshot), CodexAccountUsageState.Available(snapshot),
            CodexAccountUsageState.Redeeming(snapshot), CodexAccountUsageState.Failed("private", snapshot),
        )
        for (state in states) {
            assertEquals(snapshot, state.toSettingsUsageState(true).snapshotOrNull())
            val projected = state.toSettingsUsageState(false)
            val visible = assertNotNull(projected.snapshotOrNull())
            assertEquals(1L, visible.resetCredits.availableCount)
            assertNull(visible.resetCredits.credits)
            assertTrue(visible.sectionFailures.isEmpty())
            if (projected is SettingsAccountUsageState.Failed) assertFalse(projected.message.contains("private"))
        }
    }

    test("only bound non-ACP LLM defaults can supply an implicit provider, never hard-disabled nested settings") {
        val model = OpenAiModelId("model")
        val legacy = LegacyRunnerRef("p", model)
        val defaults = BoundSharedResources(Unset, Unset, Unset, Unset, Unset)
        val eligible: List<RecordedRunnerSetting> = listOf(
            Recorded.Current(LlmConfig.Codex("p", model, ReasoningEffort.Medium)),
            Recorded.Current(LlmConfig.DeepSeek("p", model, ReasoningEffort.Medium)),
            Recorded.Current(LlmConfig.Gemini("p", model)),
            Recorded.Legacy(legacy),
        )
        for (setting in eligible) {
            assertEquals("p", defaults.copy(defaultRunner = Resolved(setting)).defaultLlmProviderId)
        }
        val ineligible: List<BoundSetting<RecordedRunnerSetting>> = listOf(
            Unset,
            BoundSetting.MissingOrIncompatible(Recorded.Legacy(legacy)),
            Resolved(Recorded.Current(LlmConfig.Acp("client", emptyMap()))),
            Resolved(Recorded.Legacy(legacy.copy(reasoningEffort = SettingChoice.Unset))),
            Resolved(Recorded.Legacy(legacy.copy(serviceTier = SettingChoice.Unset))),
        )
        for (choice in ineligible) {
            assertNull(defaults.copy(defaultRunner = choice).defaultLlmProviderId)
        }
    }
}
