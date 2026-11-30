@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.environmentsettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.createBuiltInLocalEnvironmentDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val environmentSettingsViewModelTest by testSuite {
    test("lists local first followed by remote environments in deterministic order") {
        runTest {
            val remoteOnline = EnvironmentDescriptor(
                environmentId = EnvironmentId("env-mac"),
                displayName = "Mac Studio",
                osPlatform = OsPlatform.Macos,
                hostname = "studio.local",
                capabilities = EnvironmentCapabilities(emptySet()),
                status = EnvironmentStatus.Online,
            )
            val remoteRevoked = EnvironmentDescriptor(
                environmentId = EnvironmentId("env-old"),
                displayName = "Old Laptop",
                osPlatform = OsPlatform.Linux,
                hostname = "old.local",
                capabilities = EnvironmentCapabilities(emptySet()),
                status = EnvironmentStatus.Revoked,
            )
            val local = createBuiltInLocalEnvironmentDescriptor(OsPlatform.Linux, "workstation")
            val ports = FakeEnvironmentPorts(listOf(remoteRevoked, remoteOnline, local))
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            val entries = vm.environments.value
            assertEquals(
                listOf(BuiltInLocalEnvironmentId, EnvironmentId("env-mac"), EnvironmentId("env-old")),
                entries.map { it.environmentId },
            )
            assertTrue(vm.revokingEnvironmentIds.value.isEmpty())
            vm.close()
        }
    }

    test("revoking remote environment tracks revokingEnvironmentIds invokes revoke RPC and protects local and revoked entries") {
        runTest {
            val local = createBuiltInLocalEnvironmentDescriptor(OsPlatform.Linux, "localhost")
            val remote = EnvironmentDescriptor(
                environmentId = EnvironmentId("env-remote"),
                displayName = "Remote Worker",
                osPlatform = OsPlatform.Linux,
                hostname = "worker-1",
                capabilities = EnvironmentCapabilities(emptySet()),
                status = EnvironmentStatus.Online,
            )
            val alreadyRevoked = EnvironmentDescriptor(
                environmentId = EnvironmentId("env-revoked"),
                displayName = "Revoked Worker",
                osPlatform = OsPlatform.Windows,
                hostname = "win-old",
                capabilities = EnvironmentCapabilities(emptySet()),
                status = EnvironmentStatus.Revoked,
            )
            val gate = CompletableDeferred<Boolean>()
            val ports = FakeEnvironmentPorts(listOf(local, remote, alreadyRevoked)).apply {
                revokeBody = { id ->
                    val outcome = gate.await()
                    if (outcome) {
                        environments.update { list ->
                            list.map { if (it.environmentId == id) it.copy(status = EnvironmentStatus.Revoked) else it }
                        }
                    }
                    outcome
                }
            }
            val vm = createEnvironmentSettingsViewModel(ports, backgroundScope)

            // Protected built-in 'local' and already-revoked entries are immediate no-ops.
            vm.revokeEnvironment(BuiltInLocalEnvironmentId)
            vm.revokeEnvironment(EnvironmentId("env-revoked"))
            vm.revokeEnvironment(EnvironmentId("unknown"))
            runCurrent()
            assertTrue(ports.revokedIds.isEmpty())

            // Revoke active remote environment; duplicate click while in-flight is ignored.
            val targetId = EnvironmentId("env-remote")
            vm.revokeEnvironment(targetId)
            vm.revokeEnvironment(targetId)
            runCurrent()
            assertEquals(setOf(targetId), vm.revokingEnvironmentIds.value)
            assertEquals(listOf(targetId), ports.revokedIds)

            gate.complete(true)
            runCurrent()
            assertTrue(vm.revokingEnvironmentIds.value.isEmpty())
            val updated = vm.environments.value.single { it.environmentId == targetId }
            assertEquals(EnvironmentStatus.Revoked, updated.status)
            assertEquals(1, ports.dismissals)
            vm.close()
        }
    }

    test("revoke RPC errors surface via operationFailure while cancellation and close remain clean") {
        runTest {
            val targetId = EnvironmentId("env-fail")
            val remote = EnvironmentDescriptor(
                environmentId = targetId,
                displayName = "Failing Env",
                osPlatform = OsPlatform.Linux,
                hostname = "fail.local",
                capabilities = EnvironmentCapabilities(emptySet()),
                status = EnvironmentStatus.Offline,
            )
            val expectedError = IllegalStateException("backend revoke failed")
            val ports = FakeEnvironmentPorts(listOf(remote)).apply {
                revokeBody = { throw expectedError }
            }
            val parent = Job()
            val vm = createEnvironmentSettingsViewModel(ports, CoroutineScope(coroutineContext + parent))

            vm.revokeEnvironment(targetId)
            runCurrent()
            assertEquals(listOf<Throwable>(expectedError), ports.failures)
            assertTrue(ports.operationFailure.value)
            assertTrue(vm.revokingEnvironmentIds.value.isEmpty())

            ports.dismissFailure()
            assertFalse(ports.operationFailure.value)

            ports.revokeBody = { throw CancellationException("cancelled") }
            vm.revokeEnvironment(targetId)
            runCurrent()
            assertEquals(1, ports.failures.size)

            vm.close()
            vm.revokeEnvironment(targetId)
            runCurrent()
            assertEquals(2, ports.revokedIds.size)
            parent.cancel()
        }
    }
}

private class FakeEnvironmentPorts(
    initial: List<EnvironmentDescriptor>,
) : EnvironmentSettingsDependencies {
    override val environments = MutableStateFlow(initial)
    override val operationFailure = MutableStateFlow(false)
    val revokedIds = mutableListOf<EnvironmentId>()
    val failures = mutableListOf<Throwable>()
    var dismissals = 0
    var revokeBody: suspend (EnvironmentId) -> Boolean = { true }

    override suspend fun revoke(environmentId: EnvironmentId): Boolean {
        revokedIds += environmentId
        return revokeBody(environmentId)
    }

    override fun reportFailure(failure: Throwable) {
        failures += failure
        operationFailure.value = true
    }

    override fun dismissFailure() {
        dismissals++
        operationFailure.value = false
    }
}
