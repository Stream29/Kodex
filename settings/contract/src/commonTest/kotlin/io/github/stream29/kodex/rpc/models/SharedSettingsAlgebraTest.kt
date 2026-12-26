package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.models.SettingChoice.Default
import io.github.stream29.kodex.rpc.models.SettingChoice.Set
import io.github.stream29.kodex.rpc.models.SettingChoice.Unset
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

val sharedSettingsAlgebraTest by testSuite {
    test("Default is a two-sided identity and the first explicit decision wins under either association") {
        val choices = listOf(Default, Unset, Set(false), Set(true))
        for (a in choices) {
            assertEquals(a, Default overrideOr a)
            assertEquals(a, a overrideOr Default)
            for (b in choices) for (c in choices) {
                val expected = listOf(a, b, c).firstOrNull { it != Default } ?: Default
                assertEquals(expected, (a overrideOr b) overrideOr c)
                assertEquals(expected, a overrideOr (b overrideOr c))
                assertEquals(expected, evalSettingChoice(a, b, c))
            }
        }
    }

    test("binding an unavailable override never selects a compatible tenant fallback") {
        fun bind(user: SettingChoice<String>): BoundSetting<String> =
            bindSettingChoice(evalSettingChoice(user, Set("shared"), Unset)) { it == "shared" }
        assertEquals(BoundSetting.MissingOrIncompatible("gone"), bind(Set("gone")))
        assertEquals(BoundSetting.Resolved("shared"), bind(Default))
        assertEquals(BoundSetting.Unset, bind(Unset))
    }

    test("system defaults disable all five references and runner and title inherit atomically") {
        val empty = SharedSettingsPatch()
        assertEquals(
            EffectiveSharedSettings(Set(NewLineKey.ShiftEnter), Unset, Unset, Unset, Unset, Unset, Set(true), Set(true)),
            evalSharedSettings(empty, empty),
        )
        val model = OpenAiModelId("model")
        val user = SharedSettingsPatch(
            defaultRunner = Set(SharedRunnerDefault.Responses("personal", model)),
            sessionTitle = Set(SharedSessionTitleDefault("personal", model)),
        )
        val tenant = SharedSettingsPatch(
            defaultRunner = Set(SharedRunnerDefault.Responses("shared", model, Set(ReasoningEffort.Low))),
            sessionTitle = Set(SharedSessionTitleDefault("shared", model, Set(ReasoningEffort.Low))),
        )
        val result = evalSharedSettings(user, tenant)
        assertEquals(user.defaultRunner, result.defaultRunner)
        assertEquals(user.sessionTitle, result.sessionTitle)
    }

    test("absent keys inherit and concrete nested choices survive storage and wire round trips") {
        val codec = SharedSettingsPatch.serializer()
        assertEquals(SharedSettingsPatch(), Json.decodeFromString(codec, "{}"))
        val model = OpenAiModelId("model")
        val patch = SharedSettingsPatch(
            newLineKey = Set(NewLineKey.Enter), defaultEnvironment = Set("env"),
            defaultRunner = Set(SharedRunnerDefault.Responses("p", model, Set(ReasoningEffort.Low), Unset)),
            sessionTitle = Set(SharedSessionTitleDefault("p", model)), imageProvider = Unset, gitRoot = Set(false),
        )
        val acp = patch.copy(defaultRunner = Set(SharedRunnerDefault.Acp("client", mapOf("opt" to "value"))))
        for (value in listOf(patch, acp)) {
            assertEquals(value, Json.decodeFromString(codec, Json.encodeToString(codec, value)))
            assertEquals(value, BusinessJson.decode(codec, BusinessJson.encode(codec, value)))
        }
    }

    test("normalization is idempotent, preserves root and rejects blank and NUL paths") {
        val keys = mapOf(
            " /// " to "/", " /a///b c//" to "/a/b c", "~//.agents/" to "~/.agents",
            "/a / / / " to "/a", "/a/ / / / " to "/a", "/ / /" to "/", "/a /b c" to "/a /b c",
            "\u3000/a\u00a0/\u2007//" to "/a", "c:/// /" to "c:/", "C:/" to "C:/", "C: /" to "C:",
            "C:dir/" to "C:dir", "É:/" to "É:", "C:\\" to "C:\\", "//z" to "/z", ".././" to "../.",
        )
        for ((raw, expected) in keys) {
            assertEquals(expected, normalizeContextPath(raw))
            assertEquals(expected, normalizeContextPath(expected))
        }
        for (raw in listOf("", " \t", "\u3000\u00a0", "/a\u0000/b", "/a/\u0000")) {
            assertFailsWith<IllegalArgumentException> { normalizeContextPath(raw) }
        }
    }

    test("normalized tenant difference precedes stable custom union, including rejected custom paths") {
        val tenant = listOf("/z/", "/a", "//z", "/b", "/d")
        val rejected = listOf(" /a/", "/gone", "//d")
        val custom = listOf("/c", "//b", "/a", "/c/", "/gone")
        assertEquals(listOf("/z", "/b", "/c", "/a", "/gone"), effectiveContextDirs(tenant, rejected, custom))
    }

    test("raw inputs and server keys agree after normalization, but snapshots compare exact strings") {
        val tenant = listOf("C:/", "/a /", "/b", "/a", "C:")
        val rejected = listOf("/a", "C:///")
        val custom = listOf("/b", "/a /", "C:/")
        val expected = listOf("/b", "C:", "/a", "C:/")
        assertEquals(expected, effectiveContextDirs(tenant, rejected, custom))
        val canonical = SharedSettingsSnapshot(
            userPatch = SharedSettingsPatch(), tenantPatch = SharedSettingsPatch(),
            tenantContextDirs = listOf("C:/", "/a", "/b", "C:"),
            rejectedTenantContextDirs = listOf("/a", "C:/"),
            userCustomContextDirs = listOf("/b", "/a", "C:/"),
            userRevision = 1, tenantRevision = 1,
        )
        assertEquals(expected, canonical.effectiveContextDirs)
        assertEquals(expected, effectiveContextDirs(
            canonical.tenantContextDirs, canonical.rejectedTenantContextDirs, canonical.userCustomContextDirs,
        ))
        // Deliberately not a legal server snapshot: only the raw-input function folds this alias.
        val nonCanonical = canonical.copy(
            tenantContextDirs = listOf("/a/"), rejectedTenantContextDirs = listOf("/a"),
            userCustomContextDirs = emptyList(),
        )
        assertEquals(listOf("/a/"), nonCanonical.effectiveContextDirs)
        assertEquals(emptyList(), effectiveContextDirs(listOf("/a/"), listOf("/a"), emptyList()))
    }

    test("crossed revisions preserve hidden rejections and derive both projections from the selected layers") {
        val base = SharedSettingsSnapshot(
            userPatch = SharedSettingsPatch(), tenantPatch = SharedSettingsPatch(defaultEnvironment = Set("old")),
            tenantContextDirs = listOf("/y"), rejectedTenantContextDirs = listOf("/x"),
            userCustomContextDirs = listOf("/x"), userRevision = 1, tenantRevision = 1,
        )
        val accepted = base.copy(rejectedTenantContextDirs = emptyList())
        assertEquals(listOf("/y", "/x"), base.effectiveContextDirs)
        assertEquals(base.effectiveContextDirs, accepted.effectiveContextDirs)
        assertNotEquals(base, accepted)
        val user = base.copy(userPatch = SharedSettingsPatch(newLineKey = Set(NewLineKey.Enter)), userRevision = 2)
        val tenant = base.copy(
            tenantPatch = SharedSettingsPatch(defaultEnvironment = Set("new")),
            tenantContextDirs = listOf("/x", "/y"), tenantRevision = 2,
        )
        val combined = user.copy(
            tenantPatch = tenant.tenantPatch, tenantContextDirs = tenant.tenantContextDirs,
            tenantRevision = tenant.tenantRevision,
        )
        assertEquals(combined, tenant.copy(
            userPatch = user.userPatch, rejectedTenantContextDirs = user.rejectedTenantContextDirs,
            userCustomContextDirs = user.userCustomContextDirs, userRevision = user.userRevision,
        ))
        assertEquals(listOf("/x"), combined.rejectedTenantContextDirs)
        assertEquals(listOf("/y", "/x"), combined.effectiveContextDirs)
        assertEquals(listOf("/y"), combined.copy(userCustomContextDirs = emptyList()).effectiveContextDirs)
        assertEquals(listOf("/x", "/y"), combined.copy(
            userPatch = SharedSettingsPatch(), rejectedTenantContextDirs = emptyList(),
        ).effectiveContextDirs)
        assertEquals(
            EffectiveSharedSettings(Set(NewLineKey.Enter), Set("new"), Unset, Unset, Unset, Unset, Set(true), Set(true)),
            combined.effective,
        )
        val explicit = combined.copy(userPatch = user.userPatch.copy(defaultEnvironment = Set("new")))
        assertEquals(combined.effective, explicit.effective)
        assertNotEquals(combined, explicit)
        assertEquals(Set("old"), combined.copy(tenantPatch = base.tenantPatch).effective.defaultEnvironment)
        assertEquals(Set("new"), explicit.copy(tenantPatch = base.tenantPatch).effective.defaultEnvironment)
        assertEquals(Unset, combined.copy(userPatch = user.userPatch.copy(defaultEnvironment = Unset)).effective.defaultEnvironment)
        assertNotEquals(combined, combined.copy(userRevision = 3))
        assertNotEquals(combined, combined.copy(tenantRevision = 3))
    }
}
