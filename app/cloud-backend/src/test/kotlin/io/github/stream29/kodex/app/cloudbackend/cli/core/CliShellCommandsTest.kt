@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

val cliShellCommandsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val json = Json { ignoreUnknownKeys = true }

    test("kodex shell list, add (direct and derived with --stdin), update, set-default, refresh, and remove") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)

        // `kodex shell` commands appear in `kodex tool list`
        val toolList = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("tool", "list"))))
        assertEquals(0, toolList.exitCode)
        assertContains(toolList.body, "kodex shell list\t")

        // `kodex shell list` resolves sole online environment automatically
        val initialList = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("shell", "list"))))
        assertEquals(0, initialList.exitCode)
        val initialCatalog = json.decodeFromString(EnvironmentShellCatalog.serializer(), initialList.body)
        assertEquals(EnvironmentId("env-raw-1"), initialCatalog.environmentId)
        assertEquals("bash", initialCatalog.defaultShell)
        assertEquals(listOf("bash", "sh", "python"), initialCatalog.shells.map { it.name })

        // `kodex shell add` direct shell with args, env-var, and --no-login
        val addedDirect = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(
                    listOf(
                        "shell", "add", "custom-bash",
                        "--kind", "bash",
                        "--executable", "/usr/local/bin/bash",
                        "--arg", "--norc",
                        "--env-var", "FOO=bar",
                        "--no-login",
                        "--description", "Custom bash",
                    ),
                ),
            ),
        )
        assertEquals(0, addedDirect.exitCode)
        val afterDirect = json.decodeFromString(EnvironmentShellCatalog.serializer(), addedDirect.body)
        val customBash = afterDirect.shells.single { it.name == "custom-bash" }
        assertEquals(EnvironmentShellSource.Registered, customBash.source)
        assertEquals(ShellKind.Bash, customBash.kind)
        assertEquals("Custom bash", customBash.description)
        assertEquals(
            ShellLaunchSpec.Direct(
                executable = "/usr/local/bin/bash",
                args = listOf("--norc"),
                env = mapOf("FOO" to "bar"),
                login = false,
            ),
            customBash.spec,
        )

        // `kodex shell add` derived shell using --stdin and omitted --kind inherits base.kind (Python)
        val addedDerived = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(
                    listOf("shell", "add", "py-ml", "--base", "python", "--stdin", "--description", "ML python"),
                    stdin = "import math\nimport json\n",
                ),
            ),
        )
        assertEquals(0, addedDerived.exitCode)
        val afterDerived = json.decodeFromString(EnvironmentShellCatalog.serializer(), addedDerived.body)
        val pyMl = afterDerived.shells.single { it.name == "py-ml" }
        assertEquals(ShellKind.Python, pyMl.kind)
        assertEquals(ShellLaunchSpec.Derived(base = "python", script = "import math\nimport json\n"), pyMl.spec)

        // `kodex shell update` preserves existing description when --description is omitted
        val updated = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(
                    listOf("shell", "update", "py-ml", "--base", "python", "--stdin"),
                    stdin = "import statistics",
                ),
            ),
        )
        assertEquals(0, updated.exitCode)
        val afterUpdate = json.decodeFromString(EnvironmentShellCatalog.serializer(), updated.body)
        val updatedPyMl = afterUpdate.shells.single { it.name == "py-ml" }
        assertEquals("ML python", updatedPyMl.description)
        assertEquals(ShellLaunchSpec.Derived(base = "python", script = "import statistics"), updatedPyMl.spec)

        // `kodex shell set-default py-ml` and `kodex shell set-default --host-default`
        val setDefault = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("shell", "set-default", "py-ml"))),
        )
        assertEquals(0, setDefault.exitCode)
        val withDefault = json.decodeFromString(EnvironmentShellCatalog.serializer(), setDefault.body)
        assertEquals("py-ml", withDefault.defaultShell)
        assertEquals("py-ml", withDefault.defaultShellOverride)

        val resetDefault = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("shell", "set-default", "--host-default"))),
        )
        assertEquals(0, resetDefault.exitCode)
        val afterReset = json.decodeFromString(EnvironmentShellCatalog.serializer(), resetDefault.body)
        assertEquals("bash", afterReset.defaultShell)
        assertNull(afterReset.defaultShellOverride)

        // `kodex shell refresh` triggers probe and reflects newly discovered shells
        fake.refreshShellProbeOverride = {
            listOf(
                AutoDetectedShell("zsh", ShellKind.Zsh, "/bin/zsh", version = "5.9"),
                AutoDetectedShell("bash", ShellKind.Bash, "/bin/bash", version = "5.2.26"),
                AutoDetectedShell("python", ShellKind.Python, "/usr/bin/python3", version = "3.12.3"),
            ) to "zsh"
        }
        val refreshed = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("shell", "refresh"))))
        assertEquals(0, refreshed.exitCode)
        assertEquals(listOf(EnvironmentId("env-raw-1")), fake.refreshedShellEnvIds)
        val refreshedCatalog = json.decodeFromString(EnvironmentShellCatalog.serializer(), refreshed.body)
        assertEquals("zsh", refreshedCatalog.defaultShell)
        assertTrue(refreshedCatalog.shells.any { it.name == "zsh" })

        // `kodex shell remove` removes registered shell and rejects auto-detected shell
        val removed = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("shell", "remove", "py-ml"))))
        assertEquals(0, removed.exitCode)
        val afterRemove = json.decodeFromString(EnvironmentShellCatalog.serializer(), removed.body)
        assertTrue(afterRemove.shells.none { it.name == "py-ml" })

        val removeAuto = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("shell", "remove", "bash"))))
        assertEquals(1, removeAuto.exitCode)
        assertContains(removeAuto.body, "Auto-detected")
    }

    test("kodex shell enforces direct/derived exclusivity, reserved env keys, offline refresh error, and agent bound environment") {
        val fake = FakeCliCoreBackend()
        fake.environments += EnvironmentDescriptor(
            environmentId = EnvironmentId("env-raw-2"),
            displayName = "mac-studio",
            osPlatform = OsPlatform.Macos,
            hostname = "mac-host",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
            connectionGeneration = ConnectionGeneration(1L),
        )
        val engine = createCliCoreEngine(fake)

        // Operator with 2 online environments must pass --env
        val ambiguous = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("shell", "list"))))
        assertEquals(1, ambiguous.exitCode)
        assertContains(ambiguous.body, "--env")

        // Agent caller omits --env and resolves its bound environment automatically (env-raw-1)
        val agentListed = assertIs<CliResult.Text>(
            engine.execute(agentContext(FakeCliCoreBackend.SampleHost, listOf("shell", "list"))),
        )
        assertEquals(0, agentListed.exitCode)
        val agentCatalog = json.decodeFromString(EnvironmentShellCatalog.serializer(), agentListed.body)
        assertEquals(EnvironmentId("env-raw-1"), agentCatalog.environmentId)

        // Reject combining derived --base with direct --env-var or --login
        val mixedEnv = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(
                    listOf(
                        "shell", "add", "bad-mix",
                        "--env", "workstation",
                        "--base", "bash",
                        "--script", "echo hi",
                        "--env-var", "A=1",
                    ),
                ),
            ),
        )
        assertEquals(2, mixedEnv.exitCode)
        assertContains(mixedEnv.body, "cannot be combined")

        // Reject reserved KODEX_* env var on direct shell
        val reservedEnv = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(
                    listOf(
                        "shell", "add", "bad-env",
                        "--env", "workstation",
                        "--kind", "bash",
                        "--executable", "/bin/bash",
                        "--env-var", "KODEX_BACKEND_TOKEN=secret",
                    ),
                ),
            ),
        )
        assertEquals(2, reservedEnv.exitCode)
        assertContains(reservedEnv.body, "reserved")

        // Reject set-default specifying both <name> and --host-default
        val badDefault = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(listOf("shell", "set-default", "bash", "--host-default", "--env", "workstation")),
            ),
        )
        assertEquals(2, badDefault.exitCode)

        // Offline environment refresh returns 503 Unavailable error
        val macIdx = fake.environments.indexOfFirst { it.environmentId == EnvironmentId("env-raw-2") }
        fake.environments[macIdx] = fake.environments[macIdx].copy(status = EnvironmentStatus.Offline)
        val offlineRefresh = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("shell", "refresh", "--env", "mac-studio"))),
        )
        assertEquals(1, offlineRefresh.exitCode)
        assertEquals(HttpStatusCode.ServiceUnavailable, offlineRefresh.status)
        assertContains(offlineRefresh.body, "offline")
    }
}
