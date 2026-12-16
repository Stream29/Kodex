package io.github.stream29.kodex.app.cloudbackend

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val credentialEnv = "KODEX_SSE_MAX_PER_CREDENTIAL"
private const val instanceEnv = "KODEX_SSE_MAX_PER_INSTANCE"

private fun CloudBusinessSubscriptions.hasNoReadersOrFrames(): Boolean =
    snapshot().let { it.pending == 0 && it.open == 0 && it.inFlightBytes == 0 }

private fun parseServeSse(env: Map<String, String> = emptyMap(), vararg flags: String): CloudBackendServerConfig {
    lateinit var config: CloudBackendServerConfig
    val serve = object : ServeCommand() {
        override fun serve(serverConfig: CloudBackendServerConfig) { config = serverConfig }
    }
    buildCloudBackendCli(serve).context { readEnvvar = { env[it] } }.parse(listOf("serve", "--insecure-http") + flags)
    return config
}

internal fun sseTestCredential(
    id: String,
    expiresAt: Instant? = null,
    verify: suspend () -> Boolean = { true },
) = BusinessCredential(BusinessCredentialKey.Device(id), id, expiresAt, verify)

val cloudBusinessSubscriptionsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("SSE waits for the four stateless snapshots but not the A54 live tap") {
        assertEquals(
            StatelessAgentRoutes.subscriptions,
            StatelessAgentRoutes.subscriptions.filter { it.awaitsFirstSnapshot() },
        )
        assertFalse(GlobalBusinessRoutes.turnErrors.awaitsFirstSnapshot())
    }

    test("A53 requires a snapshot and validates within one cold collection") {
        val spec = StatelessAgentRoutes.streamingContent
        val cursor = StreamingCursor(RevertClock(3), TurnClock(4), "stream-test", 7uL)
        val snapshot = StreamingContentFrame.Snapshot(cursor)
        val delta = StreamingContentFrame.Deltas(cursor, listOf(StreamingDelta.PartStarted(0u)))
        var collections = 0
        val frames = spec.validateStream(flow {
            collections++
            emit(snapshot)
            emit(delta)
        })
        assertEquals(0, collections)
        assertEquals(listOf(snapshot, delta), frames.toList())
        assertEquals(1, collections)

        assertFailsWith<IllegalStateException> { spec.validateStream(flowOf(delta)).toList() }
        assertEquals(
            BusinessErrorCode.UNAVAILABLE,
            assertFailsWith<BusinessRejected> { spec.validateStream(emptyFlow()).toList() }.code,
        )
        assertEquals(
            BusinessErrorCode.STREAM_NOT_RETAINED,
            assertFailsWith<BusinessRejected> {
                spec.validateStream(flow { rejectBusiness(BusinessErrorCode.STREAM_NOT_RETAINED) }).toList()
            }.code,
        )
    }

    test("SSE startup defaults, explicit CLI and env values, and CLI precedence") {
        fun CloudBackendServerConfig.limits() = sseMaxPerCredential to sseMaxPerInstance
        assertEquals(192 to 512, parseServeSse().limits())
        assertEquals(3 to 5, parseServeSse(mapOf(credentialEnv to "3", instanceEnv to "5")).limits())
        assertEquals(2 to 2, parseServeSse(emptyMap(), "--sse-max-per-credential=2", "--sse-max-per-instance=2").limits())
        val parsed = parseServeSse(mapOf(credentialEnv to "3", instanceEnv to "5"), "--sse-max-per-credential=1")
        assertEquals(1 to 5, parsed.limits())
        coroutineScope {
            val registry = CloudBusinessSubscriptions(this, parsed)
            val key = sseTestCredential("one")
            registry.registered(key, 1.seconds) {
                val rejected = assertFailsWith<BusinessRejected> { registry.registered(key, 1.seconds) {} }
                assertEquals(BusinessSseLimitReason.CredentialFull, rejected.sseLimit)
            }
        }
    }

    test("SSE startup rejects malformed integers, nonpositive limits and reversed limits before serving") {
        for ((credential, instance) in listOf(0 to 5, -1 to 5, 1 to 0, 1 to -1, 6 to 5)) {
            assertFailsWith<IllegalArgumentException> {
                CloudBackendServerConfig(sseMaxPerCredential = credential, sseMaxPerInstance = instance)
            }
            assertFailsWith<IllegalArgumentException> {
                parseServeSse(mapOf(credentialEnv to "$credential", instanceEnv to "$instance"))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            parseServeSse(emptyMap(), "--sse-max-per-credential=0")
        }
        assertFailsWith<UsageError> { parseServeSse(emptyMap(), "--sse-max-per-credential=2147483648") }
        assertFailsWith<UsageError> { parseServeSse(mapOf(instanceEnv to "not-an-int")) }
    }

    test("SSE frame reservations are bounded and double close cannot credit bytes twice") {
        coroutineScope {
            val registry = CloudBusinessSubscriptions(this, CloudBackendServerConfig(), frameBudget = 64)
            val first = registry.reserveFrame(48)
            registry.reserveFrame(16).use {
                val rejected = assertFailsWith<BusinessRejected> { registry.reserveFrame(1) }
                assertEquals(BusinessSseLimitReason.FrameBudget, rejected.sseLimit)
                first.close()
                first.close()
                assertEquals(16, registry.snapshot().inFlightBytes)
            }
            registry.reserveFrame(64).use { assertEquals(64, registry.snapshot().inFlightBytes) }
            assertEquals(64, registry.snapshot().peakInFlightBytes)
            assertTrue(registry.hasNoReadersOrFrames())
        }
    }

    for ((label, sameCredential, reason) in listOf(
        Triple("credential", true, BusinessSseLimitReason.CredentialFull),
        Triple("instance", false, BusinessSseLimitReason.InstanceFull),
    )) {
        test("SSE $label caps admit exactly N of concurrent N+1 and release on cancellation") {
            coroutineScope {
                val registry = CloudBusinessSubscriptions(
                    this, CloudBackendServerConfig(sseMaxPerCredential = 2, sseMaxPerInstance = if (sameCredential) 4 else 2),
                )
                val start = CompletableDeferred<Unit>()
                val admit = Channel<Boolean>(3)
                val requests = List(3) { i ->
                    launch(Dispatchers.Default) {
                        start.await()
                        val key = sseTestCredential(if (sameCredential) "same" else "$i")
                        try {
                            registry.registered(key, 2.seconds) { lease ->
                                lease.firstFrameWritten()
                                admit.send(true)
                                awaitCancellation()
                            }
                        } catch (failure: BusinessRejected) {
                            assertEquals(BusinessErrorCode.BUSY, failure.code)
                            assertEquals(reason, failure.sseLimit)
                            admit.send(false)
                        }
                    }
                }
                start.complete(Unit)
                assertEquals(2, withTimeout(3.seconds) { List(3) { admit.receive() }.count { it } })
                assertEquals(2, registry.snapshot().open)
                assertEquals(2, registry.snapshot().peakTotal)
                requests.forEach { it.cancelAndJoin() }
                assertTrue(registry.hasNoReadersOrFrames())
                registry.registered(sseTestCredential("same"), 1.seconds) {}
                assertTrue(registry.hasNoReadersOrFrames())
            }
        }
    }

    test("SSE revoke races registration recheck; pending lease retains its slot and never opens") {
        coroutineScope {
            val registry = CloudBusinessSubscriptions(this, CloudBackendServerConfig(sseMaxPerCredential = 1))
            val checking = CompletableDeferred<Unit>()
            val key = sseTestCredential("pending") { checking.complete(Unit); awaitCancellation() }
            val result = async {
                assertFailsWith<BusinessSubscriptionStopped> {
                    registry.registered(key, 2.seconds) { error("Revoked request opened") }
                }.reason
            }
            withTimeout(2.seconds) { checking.await() }
            assertEquals(1, registry.snapshot().pending)
            assertEquals(BusinessSseLimitReason.CredentialFull,
                assertFailsWith<BusinessRejected> { registry.registered(key, 1.seconds) {} }.sseLimit)
            registry.revokeDevice("pending")
            assertEquals(BusinessSubscriptionEnd.Revoked, result.await())
            assertEquals(1, registry.snapshot().peakPending)
            assertEquals(0, registry.snapshot().peakOpen)
            assertTrue(registry.hasNoReadersOrFrames())
        }
    }

    test("SSE arrivals during a read share the next check, periodic verification and shutdown cover the group") {
        coroutineScope {
            val registry = CloudBusinessSubscriptions(this, CloudBackendServerConfig())
            val checks = AtomicInteger()
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val ready = Channel<Unit>(3)
            val key = sseTestCredential("shared") {
                if (checks.incrementAndGet() == 1) {
                    reading.complete(Unit)
                    release.await()
                }
                true
            }
            val leases = List(3) { index ->
                if (index == 1) withTimeout(2.seconds) { reading.await() }
                async(start = CoroutineStart.UNDISPATCHED) {
                    assertFailsWith<BusinessSubscriptionStopped> {
                        registry.registered(key, 2.seconds) { lease ->
                            if (index > 0) assertEquals(2, checks.get())
                            lease.firstFrameWritten()
                            ready.send(Unit)
                            lease.whileValid { awaitCancellation() }
                        }
                    }.reason
                }
            }
            assertEquals(3, registry.snapshot().pending)
            release.complete(Unit)
            withTimeout(2.seconds) { repeat(leases.size) { ready.receive() } }
            assertEquals(2, checks.get(), "one read per registration batch")
            registry.reverifyActive()
            assertEquals(3, checks.get(), "one periodic check for the whole group")
            registry.stop()
            assertEquals(List(leases.size) { BusinessSubscriptionEnd.Stopping }, withTimeout(2.seconds) { leases.awaitAll() })
            assertTrue(registry.hasNoReadersOrFrames())
            assertEquals(BusinessErrorCode.UNAVAILABLE,
                assertFailsWith<BusinessRejected> { registry.registered(key, 1.seconds) {} }.code)
        }
    }

    test("SSE hard expiry interrupts an active lease without waiting for recheck") {
        coroutineScope {
            val registry = CloudBusinessSubscriptions(this, CloudBackendServerConfig())
            val key = sseTestCredential("expires", expiresAt = Clock.System.now() + 300.milliseconds)
            val end = withTimeout(2.seconds) {
                assertFailsWith<BusinessSubscriptionStopped> {
                    registry.registered(key, 1.seconds) { lease ->
                        lease.firstFrameWritten()
                        lease.whileValid { awaitCancellation() }
                    }
                }
            }
            assertEquals(BusinessSubscriptionEnd.Expired, end.reason)
            assertEquals(1, registry.snapshot().peakOpen)
            assertTrue(registry.hasNoReadersOrFrames())
        }
    }
}
