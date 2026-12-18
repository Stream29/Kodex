package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.createCliCoreEngine
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.rpc.server.InMemoryBackendEnvironmentShells
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val cliShellCommandsTest by testSuite {
    test("shell add, partial updates, list, refresh and remove preserve literal script input") {
        val env = EnvironmentDescriptor(EnvironmentId("env-test"), "local", OsPlatform.Linux, "host", EnvironmentStatus.Online)
        val shells = InMemoryBackendEnvironmentShells { listOf(env) }
        var refreshes = 0
        val cli = createCliCoreEngine(object : CliCoreBackend by unusedPorts {
            override suspend fun getEnvironments() = listOf(env)
            override suspend fun listEnvironmentShells(environmentId: EnvironmentId) = shells.listEnvironmentShells(environmentId)
            override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest) = shells.upsertEnvironmentShell(request)
            override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest) = shells.deleteEnvironmentShell(request)
            override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog {
                refreshes++
                return shells.refreshEnvironmentShells(environmentId)
            }
        })
        suspend fun command(vararg args: String, stdin: String? = null) =
            Json.decodeFromString<EnvironmentShellCatalog>(cli.runCliText("shell", *args, stdin = stdin))
        fun EnvironmentShellCatalog.entry() = this.shells.single { it.name == "sql" }
        val before = command("list", "--env=local")
        assertTrue(before.shells.all { it.spec is EnvironmentShellSpec.Direct })
        val script = "  printf '%s' \"\$KODEX_CMD\" | sqlite3\n"
        val added = command("add", "sql", "--base=bash", "--stdin", "--description=db", stdin = script)
        assertEquals(EnvironmentShellDescriptor("sql", EnvironmentShellSpec.Derived("bash", script), "db"), added.entry())
        val renamed = command("update", "sql", "--description=query")
        assertEquals(added.entry().copy(description = "query"), renamed.entry())
        val rebased = command("update", "sql", "--base=sh")
        assertEquals(renamed.entry().copy(spec = EnvironmentShellSpec.Derived("sh", script)), rebased.entry())
        val replacement = "#!/bin/sh\n$script"
        val edited = command("update", "sql", "--stdin", stdin = replacement)
        assertEquals(rebased.entry().copy(spec = EnvironmentShellSpec.Derived("sh", replacement)), edited.entry())
        assertEquals(rebased, command("update", "sql", "--script", script))
        assertEquals(rebased, command("list"))
        assertEquals(rebased, command("refresh"))
        assertEquals(1, refreshes)
        assertEquals(before, command("remove", "sql"))
    }

    test("retired commands and direct options are rejected before backend access") {
        val cli = createCliCoreEngine(unusedPorts)
        cli.runCliText("shell", "set-default", "bash", exit = 2)
        cli.runCliText("shell", "add", "x", "--executable=/bin/bash", "--kind=bash", exit = 2)
        cli.runCliText("shell", "update", "x", "--kind=python", exit = 2)
        cli.runCliText("shell", "update", "x", "--stdin", stdin = " \n", exit = 2)
    }
}
