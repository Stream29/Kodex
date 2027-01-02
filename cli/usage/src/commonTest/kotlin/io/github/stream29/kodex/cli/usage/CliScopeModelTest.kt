package io.github.stream29.kodex.cli.usage

import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.cli.usage.contract.LocalCliCommandId
import io.github.stream29.kodex.cli.usage.contract.cliReservedTopLevelNames
import io.github.stream29.kodex.cli.usage.contract.cliTopLevelNamespaces
import io.github.stream29.kodex.cli.usage.contract.retiredCliTopLevelNames
import io.github.stream29.kodex.identity.ResourceScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliScopeModelTest {
    @Test
    fun onlySettingsReadsAdmitEffectiveAndDefaultToIt() {
        assertEquals(CliScope.Effective, CliScope.parse(null, settingsRead = true))
        assertEquals(CliScope.Effective, CliScope.parse("effective", settingsRead = true))
        assertNull(CliScope.Effective.owner)
        assertEquals(ResourceScope.User, CliScope.parse(null)?.owner)
        assertNull(CliScope.parse("effective"))
        for (read in listOf(true, false)) {
            assertEquals(ResourceScope.User, CliScope.parse("user", read)?.owner)
            assertEquals(ResourceScope.Tenant, CliScope.parse("tenant", read)?.owner)
            for (invalid in listOf("", "platform", "all", "backend", "Tenant", "user ", "user,tenant")) {
                assertNull(CliScope.parse(invalid, read))
            }
        }
    }

    @Test
    fun resourceWritesAndHookKindsUseDisjointOptionDomains() {
        val groups = mapOf(
            "acp" to setOf("add", "probe", "usage", "delete"),
            "environment" to setOf("connect", "rename", "remove"),
            "mcp" to setOf("add", "remove", "reconnect", "enable", "disable", "login", "logout"),
            "llm" to setOf(
                "add-codex-api", "add-deepseek-responses", "add-gemini-interactions", "update",
                "delete", "test", "routing", "refresh", "login",
            ),
            "settings" to setOf("set"),
            "script" to setOf("refresh", "add", "update", "remove"),
        )
        for (command in CliCommandId.entries) {
            val path = command.path
            assertEquals(path.last() in groups[path.first()].orEmpty(), command.acceptsWriteScope, command.name)
        }
    }

    @Test
    fun retiredTopLevelNamesStayDisjointFromActiveAndIncludedInReservedSet() {
        assertEquals(setOf("shell", "terminal", "provider", "tui"), retiredCliTopLevelNames)
        assertEquals(8, LocalCliCommandId.entries.size)
        assertEquals(
            listOf(
                listOf("launcher"),
                listOf("config", "login"),
                listOf("config", "status"),
                listOf("config", "logout"),
                listOf("daemon", "register"),
                listOf("daemon", "run"),
                listOf("daemon", "status"),
                listOf("daemon", "enroll"),
            ),
            LocalCliCommandId.entries.map(LocalCliCommandId::path),
        )
        assertFalse("tui" in cliTopLevelNamespaces)
        assertTrue("tui" in retiredCliTopLevelNames)
        assertTrue("tui" in cliReservedTopLevelNames)
        assertTrue("script" in cliTopLevelNamespaces)
        assertEquals(CliNamespace.RemoteStatic, cliTopLevelNamespaces["llm"])
        assertEquals(CliNamespace.Launcher, cliTopLevelNamespaces["launcher"])
        assertEquals(CliNamespace.Local, cliTopLevelNamespaces["config"])
        assertEquals(CliNamespace.Local, cliTopLevelNamespaces["daemon"])
        assertTrue(retiredCliTopLevelNames.none { it in cliTopLevelNamespaces })
        assertTrue(cliReservedTopLevelNames.all(String::isNotBlank))
        assertEquals(cliTopLevelNamespaces.keys + retiredCliTopLevelNames, cliReservedTopLevelNames)
    }
}
