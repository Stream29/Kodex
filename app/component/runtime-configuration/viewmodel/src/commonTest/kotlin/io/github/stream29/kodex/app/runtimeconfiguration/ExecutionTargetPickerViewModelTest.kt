@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val executionTargetPickerViewModelTest by testSuite {
    test("buildExecutionTargetOptions combines BuiltIn environments and ACP clients with online intersection") {
        val environments = listOf(
            envDescriptor("mac", "MacBook Pro", EnvironmentStatus.Online),
            envDescriptor("linux", "Ubuntu Box", EnvironmentStatus.Offline),
        )
        val clients = listOf(
            acpClient("claude-mac", "Claude Code", "mac", online = true),
            acpClient("claude-linux", "Claude Linux", "linux", online = true),
        )
        val options = buildExecutionTargetOptions(environments, clients)
        assertEquals(4, options.size)
        assertEquals(ExecutionTarget.BuiltIn("mac"), options[0].target)
        assertEquals(SessionRunnerKind.Responses, options[0].runnerKind)
        assertTrue(options[0].online)

        assertEquals(ExecutionTarget.BuiltIn("linux"), options[1].target)
        assertFalse(options[1].online)

        assertEquals(ExecutionTarget.AcpClient("claude-mac", "mac"), options[2].target)
        assertEquals(SessionRunnerKind.Acp, options[2].runnerKind)
        assertEquals("MacBook Pro", options[2].environmentLabel)
        assertTrue(options[2].online)

        // ACP client on an offline host is marked offline even if client.online was stale-true.
        assertEquals(ExecutionTarget.AcpClient("claude-linux", "linux"), options[3].target)
        assertFalse(options[3].online)
    }

    test("switching target preserves cwd on same host and resets cwd on cross-host switch") {
        runTest {
            val deps = FakeTargetDeps()
            val vm = createExecutionTargetPickerViewModel(deps, backgroundScope)
            runCurrent()

            assertEquals(ExecutionTarget.BuiltIn("mac"), vm.state.value.selectedTarget)
            assertEquals("/Users/dev/project", vm.state.value.cwd)

            // Same host (mac BuiltIn -> mac ACP): preserves current cwd.
            vm.selectTarget(ExecutionTarget.AcpClient("claude-mac", "mac"))
            assertEquals(ExecutionTarget.AcpClient("claude-mac", "mac"), vm.state.value.selectedTarget)
            assertEquals("/Users/dev/project", vm.state.value.cwd)

            // Cross host (mac -> linux): resets cwd to linux default so cross-host path cannot leak.
            vm.selectTarget(ExecutionTarget.BuiltIn("linux"))
            assertEquals(ExecutionTarget.BuiltIn("linux"), vm.state.value.selectedTarget)
            assertEquals("/home/dev", vm.state.value.cwd)

            vm.close()
        }
    }

    test("submit validates blank path, offline target, and commits atomic (environmentId, cwd, runner)") {
        runTest {
            val deps = FakeTargetDeps()
            val vm = createExecutionTargetPickerViewModel(deps, backgroundScope)
            runCurrent()

            // Blank cwd is rejected without calling commit.
            vm.updateCwd("   ")
            assertFalse(vm.submit())
            assertNotNull(vm.state.value.error)
            assertTrue(deps.committed.isEmpty())

            // Offline target is rejected without calling commit.
            vm.selectTarget(ExecutionTarget.BuiltIn("offline-host"))
            vm.updateCwd("/tmp")
            assertFalse(vm.submit())
            assertEquals("Selected target is offline.", vm.state.value.error)
            assertTrue(deps.committed.isEmpty())

            // Valid ACP switch commits atomic triple.
            vm.selectTarget(ExecutionTarget.AcpClient("claude-mac", "mac"))
            vm.updateCwd("  /Users/dev/repo  ")
            assertTrue(vm.submit())
            assertNull(vm.state.value.error)
            assertEquals(
                listOf(
                    ExecutionTargetSelection(
                        cwd = AgentCwd("mac", "/Users/dev/repo"),
                        providerConfig = AgentProviderConfig.Acp(clientConfigId = "claude-mac"),
                    ),
                ),
                deps.committed,
            )

            // Commit exception surfaces in error without crashing caller.
            deps.failure = IllegalStateException("Directory does not exist")
            assertFalse(vm.submit("/Users/dev/missing"))
            assertEquals("Directory does not exist", vm.state.value.error)
            assertFalse(vm.state.value.submitting)

            vm.close()
        }
    }

    test("close cancels in-flight submit wait and freezes picker state") {
        runTest {
            val deps = FakeTargetDeps()
            deps.gate = CompletableDeferred()
            val vm = createExecutionTargetPickerViewModel(deps, backgroundScope)
            runCurrent()
            val pending = async { vm.submit() }
            runCurrent()
            assertTrue(vm.state.value.submitting)
            vm.close()
            assertFailsWith<CancellationException> { pending.await() }
            assertTrue(vm.state.value.closed)
            assertFalse(vm.state.value.submitting)
            assertFalse(vm.submit())
        }
    }
}

private class FakeTargetDeps : ExecutionTargetPickerDependencies {
    override val targets = MutableStateFlow(
        listOf(
            ExecutionTargetOption(ExecutionTarget.BuiltIn("mac"), "MacBook Pro", "MacBook Pro", online = true),
            ExecutionTargetOption(ExecutionTarget.AcpClient("claude-mac", "mac"), "Claude Code", "MacBook Pro", online = true),
            ExecutionTargetOption(ExecutionTarget.BuiltIn("linux"), "Ubuntu Box", "Ubuntu Box", online = true),
            ExecutionTargetOption(ExecutionTarget.BuiltIn("offline-host"), "Offline Box", "Offline Box", online = false),
        ),
    )
    override val initialTarget: ExecutionTarget = ExecutionTarget.BuiltIn("mac")
    override val initialCwd: String = "/Users/dev/project"
    val committed = mutableListOf<ExecutionTargetSelection>()
    var gate: CompletableDeferred<Unit>? = null
    var failure: Throwable? = null

    override fun defaultCwdFor(target: ExecutionTarget): String = when (target.environmentId) {
        "mac" -> "/Users/dev"
        "linux" -> "/home/dev"
        else -> "/"
    }

    override fun resolveProviderFor(target: ExecutionTarget): AgentProviderConfig = when (target) {
        is ExecutionTarget.BuiltIn -> AgentProviderConfig.Responses(
            providerId = "p-oauth",
            model = OpenAiModelId("gpt-5.4"),
        )
        is ExecutionTarget.AcpClient -> AgentProviderConfig.Acp(clientConfigId = target.clientConfigId)
    }

    override suspend fun commit(selection: ExecutionTargetSelection): Boolean {
        failure?.let { throw it }
        gate?.await()
        committed += selection
        return true
    }
}

private fun envDescriptor(id: String, name: String, status: EnvironmentStatus) = EnvironmentDescriptor(
    environmentId = EnvironmentId(id),
    displayName = name,
    osPlatform = OsPlatform.Macos,
    hostname = "$id.local",
    capabilities = EnvironmentCapabilities(),
    status = status,
)

private fun acpClient(id: String, name: String, envId: String, online: Boolean) = AcpClientConfig(
    id = id,
    name = name,
    environmentId = envId,
    command = "claude",
    online = online,
    updatedAt = Instant.parse("2026-12-08T00:00:00Z"),
)
