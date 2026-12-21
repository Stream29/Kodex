package io.github.stream29.kodex.shell

import io.github.stream29.kodex.backend.http.BusinessRejected
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode.CreateOnly
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode.UpdateOnly
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.LoweredShellLaunch
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val environmentShellResolverTest by testSuite {
    val resolver = ShellRules
    val id = EnvironmentId("env-shell-unit")
    val bash = AutoDetectedShell("bash", ShellKind.Bash, "/bin/bash", listOf("--norc"), "5.2")
    val python = AutoDetectedShell("python", ShellKind.Python, "/usr/bin/python3", version = "3.12")
    val node = AutoDetectedShell("node", ShellKind.Node, "/usr/bin/node", version = "24")
    val host = EnvironmentShellState(id, OsPlatform.Linux, listOf(bash, python, node), hostDefaultShell = "node")
    val sqlScript = "import os, sqlite3\nprint(sqlite3.connect(':memory:').execute(os.environ['KODEX_CMD']).fetchall())"
    val patchScript = "printf '%s' \"\$KODEX_CMD\" | git apply -"
    fun applyUpsert(
        current: EnvironmentShellState,
        name: String,
        mode: UpsertEnvironmentShellMode,
        base: String? = null,
        script: String? = null,
        description: String? = null,
    ): EnvironmentShellState {
        val shell = resolver.validateUpsert(current, name, mode, base, script, description)
        return current.copy(registered = current.registered.filterNot { it.name == shell.name } + shell)
    }
    val sql = resolver.validateUpsert(host, "sql", CreateOnly, base = "python", script = sqlScript, description = "SQL as Shell")
    val patch = resolver.validateUpsert(host, "git-apply", CreateOnly, base = "bash", script = patchScript)
    val state = host.copy(registered = listOf(sql, patch))
    fun rejected(code: BusinessErrorCode, block: () -> Unit): String {
        val failure = assertFailsWith<BusinessRejected> { block() }
        assertEquals(code, failure.code)
        return failure.message.orEmpty()
    }

    test("direct launches keep input and arguments, and the default always selects a direct shell") {
        val command = "console.log('你好')"
        val expected = LoweredShellLaunch("node", ResolvedShellSpec("node", ShellKind.Node, "/usr/bin/node"), command)
        assertEquals(expected, resolver.resolveLaunch(state, null, command))
        assertEquals(expected, resolver.resolveLaunch(state, "node", command))
        val catalog = resolver.buildCatalog(state)
        assertEquals("node", catalog.defaultShell)
        assertEquals(EnvironmentShellSpec.Direct(node.kind, node.executable, version = "24"), catalog.shells.single { it.isDefault }.spec)
        val fallback = state.copy(hostDefaultShell = "sql")
        assertEquals("bash", resolver.buildCatalog(fallback).defaultShell)
        val large = "x".repeat(120_001)
        assertEquals(
            LoweredShellLaunch("bash", ResolvedShellSpec("bash", ShellKind.Bash, "/bin/bash", listOf("--norc")), large),
            resolver.resolveLaunch(fallback, null, large),
        )
        val empty = state.copy(autoDetected = emptyList())
        assertNull(resolver.buildCatalog(empty).defaultShell)
        rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) { resolver.resolveLaunch(empty, null, command) }
        rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) { resolver.resolveLaunch(state, "/bin/bash", command) }
        rejected(BusinessErrorCode.INVALID_REQUEST) { resolver.resolveLaunch(state, " ", command) }
    }

    test("SQL as Shell and git-apply pass unmodified payloads only through KODEX_CMD") {
        val query = "select '你好', '\$HOME', '\"';\n"
        val diff = "diff --git a/x b/x\n--- a/x\n+++ b/x\n@@ -1 +1 @@\n-old\n+`date` \$(echo x)\n"
        assertEquals(
            LoweredShellLaunch("sql", ResolvedShellSpec("python", ShellKind.Python, python.executable), sql.script, mapOf("KODEX_CMD" to query)),
            resolver.resolveLaunch(state, "sql", query),
        )
        assertEquals(
            LoweredShellLaunch("git-apply", ResolvedShellSpec("bash", ShellKind.Bash, bash.executable, bash.args), patch.script, mapOf("KODEX_CMD" to diff)),
            resolver.resolveLaunch(state, "git-apply", diff),
        )
    }

    test("registration requires an unclaimed valid name, available direct base and nonblank NUL-free script") {
        assertEquals("", patch.description)
        rejected(BusinessErrorCode.INVALID_REQUEST) {
            resolver.validateUpsert(host, "missing-base", CreateOnly, base = null, script = "echo 1")
        }
        rejected(BusinessErrorCode.INVALID_REQUEST) {
            resolver.validateUpsert(host, "missing-script", CreateOnly, base = "bash", script = null)
        }
        for (attempt in listOf<() -> Unit>(
            { resolver.validateUpsert(state, "sql", CreateOnly, base = "python", script = sqlScript, description = sql.description) },
            { resolver.validateUpsert(state, "bad name", CreateOnly, base = "python", script = sqlScript) },
            { resolver.validateUpsert(state, "bash", CreateOnly, base = "python", script = sqlScript) },
            { resolver.validateUpsert(state, "node", UpdateOnly, base = "python", script = sqlScript) },
            { resolver.validateUpsert(state, "node", UpdateOnly, description = "partial") },
            { resolver.validateUpsert(state, "child", CreateOnly, base = "sql", script = sqlScript) },
            { resolver.validateUpsert(state, "missing", CreateOnly, base = "sh", script = sqlScript) },
            { resolver.validateUpsert(state, "sql", UpdateOnly, base = "git-apply") },
            { resolver.validateUpsert(state, "sql", UpdateOnly, script = "\n ") },
            { resolver.validateUpsert(state, "sql", UpdateOnly, script = "x\u0000y") },
            { resolver.validateUpsert(state, "sql", UpdateOnly, description = "\u0000") },
        )) {
            rejected(BusinessErrorCode.INVALID_REQUEST, attempt)
        }
        rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) {
            resolver.validateUpsert(host, "sql", UpdateOnly, base = "python", script = sqlScript, description = sql.description)
        }
        rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) {
            resolver.validateUpsert(host, "sql", UpdateOnly, description = "partial")
        }
        val updated = resolver.validateUpsert(
            state, "sql", UpdateOnly, base = "node", script = "process.env.KODEX_CMD", description = sql.description,
        )
        assertEquals(RegisteredEnvironmentShell("sql", "node", "process.env.KODEX_CMD", sql.description), updated)
        rejected(BusinessErrorCode.INVALID_REQUEST) { resolver.validateDelete(state, "bash") }
        rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) { resolver.validateDelete(host, "sql") }
        assertEquals("sql", resolver.validateDelete(state, "sql"))
        val afterDelete = state.copy(registered = state.registered.filterNot { it.name == "sql" })
        rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) {
            resolver.validateUpsert(afterDelete, "sql", UpdateOnly, description = "revive?")
        }
    }

    test("partial updates preserve omitted fields, clear description on empty string, commute across fields, and keep last write per field") {
        val initial = applyUpsert(host, "foo", CreateOnly, base = "bash", script = "v1", description = "d1")
        assertEquals(
            RegisteredEnvironmentShell("foo", "python", "v1", "d1"),
            resolver.validateUpsert(initial, "foo", UpdateOnly, base = "python"),
        )
        assertEquals(
            RegisteredEnvironmentShell("foo", "bash", "v2", "d1"),
            resolver.validateUpsert(initial, "foo", UpdateOnly, script = "v2"),
        )
        assertEquals(
            RegisteredEnvironmentShell("foo", "bash", "v1", "d2"),
            resolver.validateUpsert(initial, "foo", UpdateOnly, description = "d2"),
        )
        assertEquals(
            RegisteredEnvironmentShell("foo", "bash", "v1", ""),
            resolver.validateUpsert(initial, "foo", UpdateOnly, description = ""),
        )
        val descThenScript = applyUpsert(
            applyUpsert(initial, "foo", UpdateOnly, description = "d2"),
            "foo", UpdateOnly, script = "v2",
        ).registered.single()
        val scriptThenDesc = applyUpsert(
            applyUpsert(initial, "foo", UpdateOnly, script = "v2"),
            "foo", UpdateOnly, description = "d2",
        ).registered.single()
        val expectedMerged = RegisteredEnvironmentShell("foo", "bash", "v2", "d2")
        assertEquals(expectedMerged, descThenScript)
        assertEquals(expectedMerged, scriptThenDesc)

        val baseThenScriptThenDesc = applyUpsert(
            applyUpsert(applyUpsert(initial, "foo", UpdateOnly, base = "python"), "foo", UpdateOnly, script = "v2"),
            "foo", UpdateOnly, description = "",
        ).registered.single()
        val descThenBaseThenScript = applyUpsert(
            applyUpsert(applyUpsert(initial, "foo", UpdateOnly, description = ""), "foo", UpdateOnly, base = "python"),
            "foo", UpdateOnly, script = "v2",
        ).registered.single()
        assertEquals(RegisteredEnvironmentShell("foo", "python", "v2", ""), baseThenScriptThenDesc)
        assertEquals(baseThenScriptThenDesc, descThenBaseThenScript)

        val v2ThenV3 = applyUpsert(
            applyUpsert(initial, "foo", UpdateOnly, script = "v2"),
            "foo", UpdateOnly, script = "v3",
        ).registered.single()
        val v3ThenV2 = applyUpsert(
            applyUpsert(initial, "foo", UpdateOnly, script = "v3"),
            "foo", UpdateOnly, script = "v2",
        ).registered.single()
        assertEquals(RegisteredEnvironmentShell("foo", "bash", "v3", "d1"), v2ThenV3)
        assertEquals(RegisteredEnvironmentShell("foo", "bash", "v2", "d1"), v3ThenV2)
    }

    test("refresh retains scripts while a base disappears, rejects dispatch and recovers automatically") {
        val missing = state.copy(autoDetected = listOf(bash))
        val entry = resolver.buildCatalog(missing).shells.single { it.name == "sql" }
        assertEquals(EnvironmentShellSpec.Derived("python", sql.script), entry.spec)
        assertFalse(entry.available)
        assertContains(entry.unavailableReason.orEmpty(), "python")
        assertEquals(entry.unavailableReason, rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) {
            resolver.resolveLaunch(missing, "sql", "select 1")
        })
        rejected(BusinessErrorCode.INVALID_REQUEST) {
            resolver.validateUpsert(missing, "sql", UpdateOnly, base = "python", script = sql.script, description = sql.description)
        }
        rejected(BusinessErrorCode.INVALID_REQUEST) {
            resolver.validateUpsert(missing, "sql", UpdateOnly, description = "updated while base missing")
        }
        assertEquals(
            RegisteredEnvironmentShell("sql", "bash", sql.script, "migrated"),
            resolver.validateUpsert(missing, "sql", UpdateOnly, base = "bash", description = "migrated"),
        )
        assertEquals(
            RegisteredEnvironmentShell("sql", "bash", sql.script, sql.description),
            resolver.validateUpsert(missing, "sql", UpdateOnly, base = "bash"),
        )
        assertEquals("sql", resolver.validateDelete(missing, "sql"))
        val sync = resolver.filterAutoDetectedConflicts(listOf(bash.copy(name = "sql"), bash, python, bash), "sql", missing.registered)
        assertEquals(listOf("sql"), sync.skippedConflicts)
        assertEquals(listOf(bash, python), sync.surviving)
        assertEquals("bash", sync.resolvedHostDefault)
        val restored = missing.copy(autoDetected = sync.surviving, hostDefaultShell = sync.resolvedHostDefault)
        assertTrue(resolver.buildCatalog(restored).shells.all { it.available && it.unavailableReason == null })
        assertEquals("python", resolver.resolveLaunch(restored, "sql", "select 1").directShell.name)
    }

    test("derived command limits count UTF-8 bytes on each target OS and reject NUL") {
        rejected(BusinessErrorCode.INVALID_REQUEST) { resolver.resolveLaunch(state, "sql", "a\u0000b") }
        for ((os, max) in listOf(OsPlatform.Windows to 30_000, OsPlatform.Linux to 120_000, OsPlatform.Macos to 120_000)) {
            val target = state.copy(osPlatform = os)
            val exact = "界".repeat(max / 3)
            assertEquals(exact, resolver.resolveLaunch(target, "sql", exact).extraEnv["KODEX_CMD"])
            val message = rejected(BusinessErrorCode.INVALID_REQUEST) { resolver.resolveLaunch(target, "sql", exact + "x") }
            assertContains(message, "KODEX_CMD")
            assertContains(message, max.toString())
        }
    }
}
