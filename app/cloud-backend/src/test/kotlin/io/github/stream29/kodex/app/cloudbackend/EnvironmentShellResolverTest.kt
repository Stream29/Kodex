package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellHop
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val environmentShellResolverTest by testSuite {
    val envId = EnvironmentId("env-shell-unit")
    val autoBash = AutoDetectedShell("bash", ShellKind.Bash, "/bin/bash", version = "5.2.26")
    val autoPython = AutoDetectedShell("python", ShellKind.Python, "/usr/bin/python3", version = "3.12.3")

    test("resolver expands direct, multi-hop derived, and python-to-python chains strictly") {
        val state = EnvironmentShellState(
            environmentId = envId,
            osPlatform = OsPlatform.Linux,
            autoDetected = listOf(autoBash, autoPython),
            hostDefaultShell = "bash",
            registered = listOf(
                RegisteredEnvironmentShell(
                    name = "ml-env",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived(base = "bash", script = "source /opt/ml/activate"),
                    description = "ML bash env",
                ),
                RegisteredEnvironmentShell(
                    name = "ml-py",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived(base = "ml-env", script = "exec python3 -q"),
                    description = "ML python",
                ),
                RegisteredEnvironmentShell(
                    name = "py-preloaded",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived(base = "python", script = "import math"),
                    description = "Preloaded math module",
                ),
                RegisteredEnvironmentShell(
                    name = "custom-bash",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Direct(
                        executable = "/usr/local/bin/bash",
                        args = listOf("--norc"),
                        env = mapOf("APP_ENV" to "dev"),
                        login = false,
                    ),
                ),
            ),
        )

        assertEquals(
            ResolvedShellSpec(
                name = "bash",
                kind = ShellKind.Bash,
                baseKind = ShellKind.Bash,
                baseExecutable = "/bin/bash",
            ),
            EnvironmentShellResolver.resolve(state, requestedShell = null),
        )

        assertEquals(
            ResolvedShellSpec(
                name = "ml-py",
                kind = ShellKind.Python,
                baseKind = ShellKind.Bash,
                baseExecutable = "/bin/bash",
                hops = listOf(
                    ResolvedShellHop(ShellKind.Bash, "source /opt/ml/activate"),
                    ResolvedShellHop(ShellKind.Python, "exec python3 -q"),
                ),
            ),
            EnvironmentShellResolver.resolve(state, requestedShell = "ml-py"),
        )

        assertEquals(
            ResolvedShellSpec(
                name = "py-preloaded",
                kind = ShellKind.Python,
                baseKind = ShellKind.Python,
                baseExecutable = "/usr/bin/python3",
                hops = listOf(ResolvedShellHop(ShellKind.Python, "import math")),
            ),
            EnvironmentShellResolver.resolve(state, requestedShell = "py-preloaded"),
        )

        assertEquals(
            ResolvedShellSpec(
                name = "custom-bash",
                kind = ShellKind.Bash,
                baseKind = ShellKind.Bash,
                baseExecutable = "/usr/local/bin/bash",
                baseArgs = listOf("--norc"),
                baseEnv = mapOf("APP_ENV" to "dev"),
                baseLogin = false,
            ),
            EnvironmentShellResolver.resolve(state, requestedShell = "custom-bash"),
        )
    }

    test("resolver enforces max derived depth of 16, cycle detection, python closure, and reserved KODEX env keys") {
        val baseState = EnvironmentShellState(
            environmentId = envId,
            osPlatform = OsPlatform.Linux,
            autoDetected = listOf(autoBash, autoPython),
            hostDefaultShell = "bash",
        )

        // Build chain of depth 16: bash -> hop1 -> ... -> hop16 (allowed)
        var chainState = baseState
        var previous = "bash"
        for (index in 1..16) {
            val next = "hop$index"
            val req = UpsertEnvironmentShellRequest(
                environmentId = envId,
                name = next,
                kind = ShellKind.Bash,
                spec = ShellLaunchSpec.Derived(base = previous, script = "export HOP=$index"),
                mode = UpsertEnvironmentShellMode.CreateOnly,
            )
            val validated = EnvironmentShellResolver.validateUpsert(chainState, req)
            chainState = chainState.copy(registered = chainState.registered + validated)
            previous = next
        }
        assertEquals(16, EnvironmentShellResolver.resolve(chainState, "hop16").hops.size)

        // Depth 17 must be rejected.
        val depth17 = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.validateUpsert(
                chainState,
                UpsertEnvironmentShellRequest(
                    environmentId = envId,
                    name = "hop17",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived(base = "hop16", script = "export HOP=17"),
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, depth17.code)
        assertContains(depth17.message.orEmpty(), "16")

        // Cycle on update must be rejected (a -> b, then update a -> derived from b).
        val cycleBase = baseState.copy(
            registered = listOf(
                RegisteredEnvironmentShell("a", ShellKind.Bash, ShellLaunchSpec.Derived("bash", "echo a")),
                RegisteredEnvironmentShell("b", ShellKind.Bash, ShellLaunchSpec.Derived("a", "echo b")),
            ),
        )
        val cycleErr = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.validateUpsert(
                cycleBase,
                UpsertEnvironmentShellRequest(
                    environmentId = envId,
                    name = "a",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived("b", "echo cycle"),
                    mode = UpsertEnvironmentShellMode.UpdateOnly,
                ),
            )
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, cycleErr.code)
        assertContains(cycleErr.message.orEmpty().lowercase(), "cycle")

        // Python -> Bash directly rejected.
        val pyToBash = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.validateUpsert(
                baseState,
                UpsertEnvironmentShellRequest(
                    environmentId = envId,
                    name = "bad-py-child",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived("python", "import os"),
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, pyToBash.code)
        assertContains(pyToBash.message.orEmpty(), "Python")

        // Updating a base shell to Python when a Bash child depends on it must also be rejected!
        val parentChangedToPy = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.validateUpsert(
                cycleBase,
                UpsertEnvironmentShellRequest(
                    environmentId = envId,
                    name = "a",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived("bash", "exec python3"),
                    mode = UpsertEnvironmentShellMode.UpdateOnly,
                ),
            )
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, parentChangedToPy.code)
        assertContains(parentChangedToPy.message.orEmpty(), "Python")

        // Reserved KODEX_* / _KODEX_* env keys (case-insensitive) are rejected.
        for (reservedKey in listOf("KODEX_BACKEND_TOKEN", "kodex_agent_id", "_KODEX_INTERNAL", "_kodex_foo")) {
            assertFailsWith<IllegalArgumentException> {
                ShellLaunchSpec.Direct(executable = "/bin/bash", env = mapOf(reservedKey to "1"))
            }
        }
    }

    test("resolver never silently falls back on broken default override and lists available shells on unknown name") {
        val brokenState = EnvironmentShellState(
            environmentId = envId,
            osPlatform = OsPlatform.Linux,
            autoDetected = listOf(autoBash),
            hostDefaultShell = "bash",
            defaultShellOverride = "broken-py",
            registered = listOf(
                RegisteredEnvironmentShell(
                    name = "broken-py",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived(base = "python", script = "import sys"),
                ),
            ),
        )

        val brokenDefaultErr = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.resolve(brokenState, requestedShell = null)
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, brokenDefaultErr.code)
        assertContains(brokenDefaultErr.message.orEmpty(), "broken-py")
        assertContains(brokenDefaultErr.message.orEmpty(), "python")

        val unknownErr = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.resolve(brokenState, requestedShell = "nonexistent")
        }
        assertEquals(BusinessErrorCode.SHELL_NOT_REGISTERED, unknownErr.code)
        assertContains(unknownErr.message.orEmpty(), "nonexistent")
        assertContains(unknownErr.message.orEmpty(), "bash")

        val catalog = EnvironmentShellResolver.buildCatalog(brokenState)
        val brokenDescriptor = catalog.shells.single { it.name == "broken-py" }
        assertFalse(brokenDescriptor.available)
        assertNotNull(brokenDescriptor.unavailableReason)
        assertTrue(brokenDescriptor.isDefault)
    }
}
