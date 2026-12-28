package io.github.stream29.kodex.cli.settings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.settings.SettingsScope.Tenant
import io.github.stream29.kodex.cli.settings.SettingsScope.User
import io.github.stream29.kodex.cli.settings.SettingsSectionId.Members
import io.github.stream29.kodex.cli.settings.SettingsSectionId.Notifications
import io.github.stream29.kodex.cli.settings.SettingsSectionId.Profile
import io.github.stream29.kodex.cli.settings.SettingsSectionId.Resources
import io.github.stream29.kodex.cli.settings.SettingsSectionId.SharedSettings
import io.github.stream29.kodex.cli.settings.SettingsWindowSizeClass.Compact
import io.github.stream29.kodex.cli.settings.SettingsWindowSizeClass.Expanded
import io.github.stream29.kodex.cli.settings.SettingsWindowSizeClass.Medium
import io.github.stream29.kodex.identity.UserId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val settingsNavigationModelTest by testSuite {
    val pages = mapOf(
        User to listOf(Profile, Notifications, SharedSettings, Resources),
        Tenant to listOf(Members, SharedSettings, Resources),
    )

    test("normalization is total, idempotent and preserves every valid page") {
        for (scope in SettingsScope.entries) {
            val allowed = pages.getValue(scope)
            assertEquals(allowed, SettingsNavRegistry.sections(scope))
            for (section in SettingsSectionId.entries) for (tab in ResourcesTab.entries) {
                val state = SettingsNavState(scope, section, tab)
                val normalized = normalizeNavState(state)
                val expected = if (section in allowed) section else allowed.first()
                assertEquals(SettingsNavState(scope, expected, tab), normalized)
                assertEquals(normalized, normalizeNavState(normalized))
            }
        }
    }

    test("scope changes preserve shared pages at every tab depth and map exclusive pages to home") {
        for ((scope, sections) in pages) for (section in sections) for (tab in ResourcesTab.entries) {
            val state = SettingsNavState(scope, section, tab)
            val target = if (scope == User) Tenant else User
            val switched = switchScope(state, target)
            assertEquals(state, switchScope(state, scope))
            when (section) {
                SharedSettings, Resources -> {
                    assertEquals(state.copy(scope = target), switched)
                    assertEquals(state, switchScope(switched, scope))
                }
                Profile, Notifications -> assertEquals(SettingsNavState(Tenant, Members, tab), switched)
                Members -> assertEquals(SettingsNavState(User, Profile, tab), switched)
            }
        }
    }

    test("window classes include both sides of each width and height boundary") {
        val widths = listOf(599, 600, 839, 840)
        assertEquals(listOf(Compact, Medium, Medium, Medium), widths.map { classifySettingsWindow(it, 479) })
        assertEquals(listOf(Compact, Medium, Medium, Expanded), widths.map { classifySettingsWindow(it, 480) })
    }

    test("partition keys are deterministic, backend-safe, and separate sampled coordinates") {
        val userIds = listOf(
            UserId("00000000-0000-0000-0000-000000000001"),
            UserId("00000000-0000-0000-0000-000000000002"),
            UserId("00000000-0000-4000-8000-000000000003"),
            UserId("ffffffff-ffff-ffff-ffff-ffffffffffff"),
        )
        val backendIds = listOf(
            "a", "A", "b-c", "a-b", "c", "a/b", "..", "张".repeat(128), "a:b", "b:c", "aa",
            "a:${userIds.first().value}",
        )
        val pairs = backendIds.flatMap { backend -> userIds.map { user -> backend to user } }
        val framed = pairs.map { (backend, user) -> "${backend.length}:$backend${user.value}" }
        assertEquals(pairs.size, framed.distinct().size)
        val keys = pairs.map { (backend, user) -> opfsUserPartitionKey(backend, user) }
        assertEquals(pairs.size, keys.map { it.lowercase() }.distinct().size)
        val backendKey = Regex("[a-zA-Z0-9._-]{1,128}")
        assertTrue(keys.all { backendKey.matches(it) && it != ".." })
        for ((index, pair) in pairs.withIndex()) {
            assertEquals(keys[index], opfsUserPartitionKey(pair.first, pair.second))
        }
    }
}
