@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigChoiceCandidate
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpConfigOptionCandidate
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Instant

class AcpResourceModelTest {
    private val tenant = TenantId("00000000-0000-4000-8000-000000000011")
    private val member = UserContext(UserId("00000000-0000-4000-8000-000000000001"), tenant, TenantRole.Member)
    private val admin = UserContext(UserId("00000000-0000-4000-8000-000000000002"), tenant, TenantRole.Owner)
    private val shared = ResourceOwner.Tenant(tenant)
    private val personal = ResourceOwner.User(member.userId, tenant)
    private val other = ResourceOwner.User(admin.userId, tenant)
    private val foreign = ResourceOwner.Tenant(TenantId("00000000-0000-4000-8000-000000000012"))
    private val config = AcpClientConfig(
        id = "client", name = "Agent", environmentId = "env", environmentName = "Builder",
        command = "/private/agent", args = listOf("--profile", "local"), defaults = mapOf("profile" to "local"),
        cachedConfigOptions = listOf(AcpConfigOption("profile", "Profile", currentValue = "local")),
        online = true, updatedAt = Instant.fromEpochMilliseconds(0), owner = shared,
    )

    @Test
    fun environmentBindingsRespectResourceOwnershipNotTheEditorsRole() {
        val targets = listOf(personal, other, shared, foreign, personal.copy(tenantId = foreign.tenantId), ResourceOwner.Platform)
        assertEquals(listOf(shared), targets.filter(shared::canBindEnvironment))
        assertEquals(listOf(personal, shared), targets.filter(personal::canBindEnvironment))
        assertEquals(listOf(other, shared), targets.filter(other::canBindEnvironment))
        assertEquals(emptyList(), targets.filter(ResourceOwner.Platform::canBindEnvironment))
    }

    @Test
    fun tenantMemberGetsOnlyTheCatalogViewAndRuntimeDataRemainsIntact() {
        val withChoices = config.copy(
            cachedConfigOptions = listOf(
                AcpConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "fast",
                    options = listOf(AcpConfigChoice("fast", "Fast", "internal note")),
                ),
                AcpConfigOption("profile", "Profile", currentValue = "local"),
            ),
        )
        val view = withChoices.forCaller(member)
        assertEquals(
            withChoices.copy(
                command = "",
                args = emptyList(),
                defaults = emptyMap(),
                cachedConfigOptions = emptyList(),
                readOnly = true,
                candidateOptions = listOf(
                    AcpConfigOptionCandidate(
                        id = "model",
                        name = "Model",
                        category = "model",
                        options = listOf(AcpConfigChoiceCandidate("fast", "Fast")),
                    ),
                ),
            ),
            view,
        )
        assertEquals(withChoices, withChoices.forCaller(admin))
        assertEquals(AcpLaunchKey("env", "/private/agent", listOf("--profile", "local")), withChoices.launchKey())

        val agy = withChoices.copy(
            command = "agy",
            cachedConfigOptions = listOf(
                AcpConfigOption(
                    id = "mode",
                    name = "Mode",
                    category = "mode",
                    currentValue = "code",
                    options = listOf(AcpConfigChoice("code", "Code")),
                ),
                AcpConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "m1",
                    options = listOf(AcpConfigChoice("m1", "M1", "desc")),
                ),
            ),
        )
        assertEquals(
            listOf(
                AcpConfigOptionCandidate(
                    id = "model",
                    name = "Model",
                    category = "model",
                    options = listOf(AcpConfigChoiceCandidate("m1", "M1")),
                ),
            ),
            agy.forCaller(member)?.candidateOptions,
        )
    }

    @Test
    fun defaultsValidationFollowsLaunchKeyCacheAndAgyRules() {
        val base = config.copy(
            command = "agent",
            args = listOf("--v1"),
            defaults = mapOf("model" to "stale", "mode" to "code"),
            cachedConfigOptions = listOf(
                AcpConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "m1",
                    options = listOf(AcpConfigChoice("m1", "M1"), AcpConfigChoice("m2", "M2")),
                ),
                AcpConfigOption(
                    id = "mode",
                    name = "Mode",
                    category = "mode",
                    currentValue = "code",
                    options = listOf(AcpConfigChoice("code", "Code"), AcpConfigChoice("ask", "Ask")),
                ),
            ),
        )
        val sameKey = base.launchKey()
        val otherArgs = AcpLaunchKey("env", "agent", listOf("--v2"))
        val agyKey = AcpLaunchKey("env", "agy", emptyList())

        // New profile: only empty defaults allowed until probed.
        validateAcpClientDefaults(null, sameKey, emptyMap())
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(null, sameKey, mapOf("model" to "m1"))
        }

        // Same launch key: untouched stale keys stay allowed; valid edits pass; invalid/blank/NUL fail; removal passes.
        validateAcpClientDefaults(base, sameKey, base.defaults)
        validateAcpClientDefaults(base, sameKey, mapOf("model" to "m2"))
        validateAcpClientDefaults(base, sameKey, emptyMap())
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(base, sameKey, mapOf("model" to "m3", "mode" to "code"))
        }
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(base, sameKey, base.defaults + ("unknown" to "x"))
        }
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(base, sameKey, base.defaults + (" " to "x"))
        }
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(base, sameKey, mapOf("model" to "m1\u0000"))
        }

        // Same launch key on agy: untouched legacy mode stays removable; adding/changing mode fails.
        val legacyAgy = base.copy(command = "agy", args = emptyList())
        validateAcpClientDefaults(legacyAgy, agyKey, legacyAgy.defaults)
        validateAcpClientDefaults(legacyAgy, agyKey, mapOf("model" to "m1"))
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(legacyAgy, agyKey, mapOf("model" to "stale", "mode" to "ask"))
        }
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(legacyAgy.copy(defaults = emptyMap()), agyKey, mapOf("mode" to "code"))
        }

        // Launch key changed: cannot borrow old cache for add/change; clearing and untouched non-disabled keys pass.
        validateAcpClientDefaults(base, otherArgs, base.defaults)
        validateAcpClientDefaults(base, otherArgs, emptyMap())
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(base, otherArgs, mapOf("model" to "m2", "mode" to "code"))
        }

        // Launch key changed to agy: existing mode must be removed before saving.
        assertFailsWith<IllegalArgumentException> {
            validateAcpClientDefaults(base, agyKey, base.defaults)
        }
        validateAcpClientDefaults(base, agyKey, mapOf("model" to "stale"))
        validateAcpClientDefaults(base, agyKey, emptyMap())
    }

    @Test
    fun privateForeignOrUnownedProfilesDoNotLeakToTenantOwners() {
        val own = config.copy(owner = personal)
        assertEquals(own, own.forCaller(member))
        for (owner in listOf(personal, foreign, ResourceOwner.Platform, null)) {
            assertNull(config.copy(owner = owner).forCaller(admin))
        }
    }

    @Test
    fun offlineIsDistinctFromRevokedOrMissingOwnership() {
        val env = EnvironmentDescriptor(
            EnvironmentId("env"), "Builder", OsPlatform.Linux, "host", EnvironmentStatus.Offline, owner = shared,
        )
        assertEquals(AcpEnvironmentDescriptor("env", "Builder", false, shared), env.acpDescriptor())
        assertNull(env.copy(status = EnvironmentStatus.Revoked).acpDescriptor())
        assertNull(env.copy(owner = ResourceOwner.Platform).acpDescriptor())
        assertNull(env.copy(owner = null).acpDescriptor())
    }
}
