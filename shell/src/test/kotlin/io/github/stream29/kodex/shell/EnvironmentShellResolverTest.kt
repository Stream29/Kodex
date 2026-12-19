package io.github.stream29.kodex.shell

import io.github.stream29.kodex.backend.http.BusinessRejected
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode.CreateOnly
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode.UpdateOnly
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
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
    val sql = UpsertEnvironmentShellRequest(
        id, "sql", "python",
        "import os, sqlite3\nprint(sqlite3.connect(':memory:').execute(os.environ['KODEX_CMD']).fetchall())",
        "SQL as Shell", CreateOnly,
    )
    val patch = UpsertEnvironmentShellRequest(
        id, "git-apply", "bash", "printf '%s' \"\$KODEX_CMD\" | git apply -", mode = CreateOnly,
    )
    val state = host.copy(registered = listOf(sql, patch).map { resolver.validateUpsert(host, it) })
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
        for (request in listOf(
            sql, sql.copy(name = "bad name"), sql.copy(name = "bash"), sql.copy(name = "node", mode = UpdateOnly),
            sql.copy(name = "child", base = "sql"), sql.copy(name = "missing", base = "sh"),
            sql.copy(mode = UpdateOnly, base = "git-apply"), sql.copy(mode = UpdateOnly, script = "\n "),
            sql.copy(mode = UpdateOnly, script = "x\u0000y"), sql.copy(mode = UpdateOnly, description = "\u0000"),
        )) {
            rejected(BusinessErrorCode.INVALID_REQUEST) { resolver.validateUpsert(state, request) }
        }
        rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) { resolver.validateUpsert(host, sql.copy(mode = UpdateOnly)) }
        val updated = resolver.validateUpsert(state, sql.copy(mode = UpdateOnly, base = "node", script = "process.env.KODEX_CMD"))
        assertEquals(RegisteredEnvironmentShell("sql", "node", "process.env.KODEX_CMD", sql.description), updated)
        rejected(BusinessErrorCode.INVALID_REQUEST) { resolver.validateDelete(state, "bash") }
        rejected(BusinessErrorCode.SHELL_NOT_REGISTERED) { resolver.validateDelete(host, "sql") }
        assertEquals("sql", resolver.validateDelete(state, "sql"))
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
        rejected(BusinessErrorCode.INVALID_REQUEST) { resolver.validateUpsert(missing, sql.copy(mode = UpdateOnly)) }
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
