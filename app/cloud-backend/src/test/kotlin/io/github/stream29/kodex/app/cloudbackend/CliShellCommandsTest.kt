package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.shell.*
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.cli.server.core.createCliCoreEngine
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val cliShellCommandsTest by testSuite {
    test("shell add, partial updates, list, refresh and remove preserve literal script input") {
        val env = EnvironmentDescriptor(EnvironmentId("env-test"), "local", OsPlatform.Linux, "host", EnvironmentStatus.Online)
        val direct = listOf(
            AutoDetectedShell("bash", ShellKind.Bash, "/bin/bash", version = "5.2"),
            AutoDetectedShell("sh", ShellKind.Sh, "/bin/sh", version = "ok"),
        )
        val store = object : EnvironmentShellStore {
            var state = EnvironmentShellState(env.environmentId, env.osPlatform, direct)
            override suspend fun read(environmentId: EnvironmentId) = state
            override suspend fun update(
                environmentId: EnvironmentId,
                transform: (EnvironmentShellState) -> EnvironmentShellState,
            ) = transform(state).also { state = it }
        }
        val shells = ShellCatalogService(store) { EnvironmentOperationResult.ShellsProbed(direct) }
        var refreshes = 0
        val script = "  printf '%s' \"\$KODEX_CMD\" | sqlite3\n"
        val replacement = "#!/bin/sh\n$script"
        val backend = object : CliCoreBackend by unusedPorts {
            override suspend fun getEnvironments() = listOf(env)
            override suspend fun listEnvironmentShells(environmentId: EnvironmentId) = shells.list(environmentId)
            override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest) = when (request.mode) {
                UpsertEnvironmentShellMode.CreateOnly -> shells.addDerived(request)
                UpsertEnvironmentShellMode.UpdateOnly -> shells.updateDerived(request)
            }
            override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest) = shells.removeDerived(request)
            override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog {
                refreshes++
                return shells.refresh(environmentId)
            }
        }
        val cli = createCliCoreEngine(backend, backend.testMedia(mapOf("script" to script, "replacement" to replacement)))
        suspend fun command(vararg args: String) =
            Json.decodeFromString<EnvironmentShellCatalog>(cli.runCliText("shell", *args))
        fun EnvironmentShellCatalog.entry() = this.shells.single { it.name == "sql" }
        val before = command("list", "--env=local")
        assertTrue(before.shells.all { it.spec is EnvironmentShellSpec.Direct })
        val added = command("add", "sql", "--base=bash", "--file=local:script", "--description=db")
        assertEquals(EnvironmentShellDescriptor("sql", EnvironmentShellSpec.Derived("bash", script), "db"), added.entry())
        val renamed = command("update", "sql", "--description=query")
        assertEquals(added.entry().copy(description = "query"), renamed.entry())
        val rebased = command("update", "sql", "--base=sh")
        assertEquals(renamed.entry().copy(spec = EnvironmentShellSpec.Derived("sh", script)), rebased.entry())
        val edited = command("update", "sql", "--file=local:replacement")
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
        cli.runCliText("shell", "update", "x", "--file= ", exit = 2)
    }
}
