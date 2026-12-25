package io.github.stream29.kodex.provider

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.BoundSetting.MissingOrIncompatible
import io.github.stream29.kodex.rpc.models.BoundSetting.Resolved
import io.github.stream29.kodex.rpc.models.BoundSetting.Unset
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SettingChoice.Set
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import io.github.stream29.kodex.rpc.models.SharedSessionTitleDefault
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val sharedSettingsResourcesTest by testSuite {
    val tenant = ResourceOwner.Tenant(TenantId("w"))
    val user = ResourceOwner.User(UserId("u"), tenant.tenantId)
    val other = ResourceOwner.User(UserId("v"), tenant.tenantId)
    val foreign = ResourceOwner.Tenant(TenantId("x"))
    val platform = ResourceOwner.Platform
    val model = OpenAiModelId("m")
    val runner = SharedRunnerDefault.Responses("p", model)
    val title = SharedSessionTitleDefault("p", model)
    val patch = SharedSettingsPatch(
        defaultRunner = Set(runner), sessionTitle = Set(title), webSearchProvider = Set("p"), imageProvider = Set("p"),
    )
    val empty = SharedSettingsPatch()

    test("all provider routes follow the holder's downward closure, not the editor's privileges") {
        for (holder in listOf(user, tenant)) for (target in listOf(platform, tenant, user, other, foreign)) {
            val provider = SharedProviderResource(target, ProviderCapability.entries.toSet())
            val index = SharedSettingsResources(mapOf("p" to provider), emptyMap(), emptyMap())
            val bound = index.bind(holder, evalSharedSettings(patch, empty))
            if (target == platform || target == tenant || target == holder) {
                bound.requireValidReferences()
                assertEquals(BoundSharedResources(Unset, Resolved(runner), Resolved(title), Resolved("p"), Resolved("p")), bound)
            } else {
                assertFailsWith<IllegalArgumentException> { bound.requireValidReferences() }
                assertEquals(
                    BoundSharedResources(
                        Unset, MissingOrIncompatible(runner), MissingOrIncompatible(title),
                        MissingOrIncompatible("p"), MissingOrIncompatible("p"),
                    ), bound,
                )
            }
        }
    }

    test("a missing or disabled personal choice never re-enters inheritance") {
        val index = SharedSettingsResources(
            mapOf(
                "p" to SharedProviderResource(tenant, ProviderCapability.entries.toSet()),
                "limited" to SharedProviderResource(user, setOf(ProviderCapability.Image)),
            ), emptyMap(), emptyMap(),
        )
        val unavailable = title.copy(providerId = "missing")
        val personal = SharedSettingsPatch(
            sessionTitle = Set(unavailable), webSearchProvider = Set("limited"), imageProvider = SettingChoice.Unset,
        )
        assertEquals(
            BoundSharedResources(Unset, Resolved(runner), MissingOrIncompatible(unavailable), MissingOrIncompatible("limited"), Unset),
            index.bind(user, evalSharedSettings(personal, patch)),
        )
    }

    test("ACP requires both holder to client and client to environment edges") {
        val acp = SharedRunnerDefault.Acp("client")
        val selected = SharedSettingsPatch(defaultRunner = Set(acp), defaultEnvironment = Set("env"))
        for (client in listOf(tenant, user, other, foreign)) for (env in listOf(tenant, user, other, foreign)) {
            val index = SharedSettingsResources(
                emptyMap(), mapOf("env" to env), mapOf("client" to SharedAcpResource(client, "env")),
            )
            val bound = index.bind(user, evalSharedSettings(selected, empty))
            val reachable = client == tenant && env == tenant || client == user && (env == tenant || env == user)
            assertEquals(if (reachable) Resolved(acp) else MissingOrIncompatible(acp), bound.defaultRunner)
            assertEquals(if (env == tenant || env == user) Resolved("env") else MissingOrIncompatible("env"), bound.defaultEnvironment)
        }
    }

    test("provider deletion clears matching tuples atomically, preserving other namespaces and defaults") {
        val removed = patch.withoutProvider("p")
        assertEquals(
            SharedSettingsPatch(
                defaultRunner = SettingChoice.Unset, sessionTitle = SettingChoice.Unset,
                webSearchProvider = SettingChoice.Unset, imageProvider = SettingChoice.Unset,
            ), removed,
        )
        assertEquals(removed, removed.withoutProvider("p"))
        val unrelated = SharedSettingsPatch(
            defaultRunner = Set(SharedRunnerDefault.Acp("p")), defaultEnvironment = Set("p"), imageProvider = Set("another"),
        )
        assertEquals(unrelated, unrelated.withoutProvider("p"))
    }
}
