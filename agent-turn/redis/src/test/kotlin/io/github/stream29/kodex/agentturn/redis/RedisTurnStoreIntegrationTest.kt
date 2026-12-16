package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryStatus
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.agentturn.test.toDequeueCandidate
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.FlushMode
import io.lettuce.core.Limit
import io.lettuce.core.Range
import io.lettuce.core.SetArgs
import io.lettuce.core.XAddArgs
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private class RedisFixture(val uri: String, private val container: String? = null) : AutoCloseable {
    override fun close() {
        container?.let { docker("rm", "-f", it) }
    }

    companion object {
        fun open(): RedisFixture {
            val uri = sequenceOf(System.getProperty("kodex.test.redis.uri"), System.getenv("KODEX_TEST_REDIS_URI"))
                .filterNotNull().firstOrNull { it.isNotBlank() }
            if (uri != null) return RedisFixture(uri)

            val name = "kodex-turn-test-${UUID.randomUUID()}"
            docker("run", "-d", "--name", name, "-p", "127.0.0.1::6379", "redis:7-alpine")
            try {
                val port = docker("port", name, "6379/tcp").substringAfterLast(':').toInt()
                for (attempt in 1..50) {
                    if (runCatching { docker("exec", name, "redis-cli", "ping") }.getOrNull() == "PONG") {
                        return RedisFixture("redis://127.0.0.1:$port", name)
                    }
                    Thread.sleep(100L)
                }
                error("Redis 7 container did not become ready")
            } catch (error: Throwable) {
                runCatching { docker("rm", "-f", name) }
                throw error
            }
        }

        private fun docker(vararg args: String): String {
            val process = ProcessBuilder(listOf("docker", *args)).redirectErrorStream(true).start()
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("Docker ${args.first()} timed out")
            }
            val text = process.inputStream.bufferedReader().use { it.readText() }.trim()
            check(process.exitValue() == 0) { "Docker ${args.first()} failed: $text" }
            return text
        }
    }

    fun openClient(): SharedRedisClient =
        SharedRedisClient.open(RedisConnectionConfig(uri, password = System.getenv("KODEX_TEST_REDIS_PASSWORD")))

    suspend fun flushScriptCacheIfOwned(connection: StatefulRedisConnection<String, String>): Boolean {
        if (container == null) return false
        connection.async().scriptFlush(FlushMode.SYNC).awaitRedisCancellable()
        return true
    }

    suspend fun withStore(
        now: AtomicLong? = null,
        dedupTtlMs: Long = 86_400_000L,
        block: suspend (RedisTurnStoreHandle) -> Unit,
    ) {
        val keys = uniqueKeys()
        openClient().use { client ->
            RedisTurnStore(
                client, keys.prefix, keys.wakeupStreamKey, nowMs = now?.let { clock -> clock::get },
                dedupTtlMs = dedupTtlMs,
            ).use { block(it) }
        }
    }
}

private fun uniqueKeys() = RedisTurnKeys("kodex:turn:test:${UUID.randomUUID()}")

private suspend fun <T> contend(count: Int = 64, action: suspend (Int) -> T): List<T> = coroutineScope {
    val start = CompletableDeferred<Unit>()
    val jobs = List(count) { index -> async { start.await(); action(index) } }
    start.complete(Unit)
    jobs.awaitAll()
}

val redisTurnStoreConfigTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("validates required configuration and TTLs") {
        val uri = "redis://127.0.0.1:6379"
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri = " ") }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri, keyPrefix = ":::") }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri, leaseTtlMs = 0L) }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri, claimTtlMs = 0L) }
        assertFailsWith<IllegalArgumentException> { RedisTurnStoreConfig(uri, dedupTtlMs = 0L) }
    }

    test("redacts URI, explicit and TLS credentials") {
        val config = RedisTurnStoreConfig(
            uri = "redis://alice:secret-pass@127.0.0.1:6379/0?password=query-secret&client=kodex",
            username = "acl-user",
            password = "explicit-password",
            tls = RedisTlsConfig(trustStorePath = "/tmp/trust.p12", trustStorePassword = "tls-store-secret"),
        )
        val rendered = config.toString()
        for (secret in listOf("alice", "secret-pass", "query-secret", "acl-user", "explicit-password", "tls-store-secret")) {
            assertFalse(secret in rendered)
        }
    }
}

val redisTurnStoreIntegrationTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    val redis = testFixture { RedisFixture.open() } closeWith { close() }
    val contract = TurnStoreContractTests

    test("ACP exact tickets, same-version wake with a corrupt head, sealing and watchdog handoff") {
        val keys = uniqueKeys()
        val agent = AgentId(551)
        val lease = TurnLeaseId("acp")
        val clock = AtomicLong(1_000_000)
        val big = 9_007_199_254_740_993L
        val epoch = RevertClock(Long.MAX_VALUE)
        val id = AwaitId(big)
        val loser = AwaitId(big + 1)
        val ticket = AcpWaitTicket(big, big, "h")
        val next = AcpWaitTicket(big + 1, big + 1, "new-h")
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = clock::get).use { store ->
                    store.startTurn(agent, lease)
                    val state = TurnState.Active(lease, TurnClock(big), TurnPhase.RequestLlm(), big)
                    assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
                    assertNull(store.openAcpPromptScope(agent, state, 1, "id", big, epoch))
                    val p = assertNotNull(store.openAcpPromptScope(agent, state, 0, "id", big, epoch))
                    assertEquals(big + 1, p.promptSeq)
                    assertEquals(p to AcpScopeStatus.Open, store.inspectCurrentAcpPromptScope(agent))
                    assertEquals(state.copy(promptSeq = big + 1), store.getTurnState(agent))
                    assertNull(store.openAcpPromptScope(agent, state.copy(promptSeq = big + 1), 0, "id", big, epoch))
                    val event = TurnControl.AcpAwaitEvent(
                        "wait:$big", epoch, id, lease, p.turnClock, p.promptSeq,
                        EventOutcome.Occurred("event", Instant.fromEpochSeconds(1_700_000_000), """{"id":$big}""", agent),
                        enqueuedAtEpochMs = big,
                    )
                    suspend fun rejected(reason: AcpNotLiveReason) {
                        assertEquals(AcpControlAdmission.NotLiveAwait(reason), store.enqueueAcpAwaitControl(agent, event))
                    }
                    rejected(AcpNotLiveReason.Unarmed)
                    assertEquals(AcpControlAdmission.WindowExpired, store.enqueueAcpAwaitControl(agent, event, notAfterMs = 0))
                    assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, id, ticket, 5))
                    clock.addAndGet(4)
                    assertEquals(AcpWaitArmResult.AlreadyLiveSameTicket, store.armOrResumeAcpWait(agent, p, id, ticket, 500))
                    clock.addAndGet(2)
                    rejected(AcpNotLiveReason.PausedOrActiveExpired)
                    assertEquals(AcpWaitPauseResult.Paused, store.pauseAcpWait(agent, p, id, ticket))
                    assertEquals(AcpWaitArmResult.RejectedStaleTicket, store.armOrResumeAcpWait(agent, p, id, ticket, 500))
                    assertEquals(AcpWaitArmResult.RejectedStaleTicket,
                        store.armOrResumeAcpWait(agent, p, id, next.copy(attachVersion = big - 1), 500))
                    assertEquals(AcpWaitHeartbeatResult.RejectedNotLive, store.heartbeatAcpWait(agent, p, id, ticket, 500))
                    commands.rpush(keys.controlsKey(agent), "bad").awaitRedisCancellable()
                    var first = true
                    val updates = withTimeout(5_000) {
                        store.subscribeControls(agent).onEach {
                            if (first) {
                                first = false
                                assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, id, next, 500))
                            }
                        }.take(2).toList()
                    }
                    assertEquals(List(2) { ControlsSnapshot(0, emptyList()) }, updates)
                    assertTrue(store.ackControl(agent, lease, "bad"))
                    assertEquals(AcpWaitPauseResult.Superseded, store.pauseAcpWait(agent, p, id, ticket))
                    assertEquals(AcpWaitRevokeResult.NotMatched, store.revokeAcpWait(agent, p, id, big, big))
                    assertEquals(AcpWaitHeartbeatResult.Renewed, store.heartbeatAcpWait(agent, p, id, next, 500))
                    assertEquals(AcpWaitRevokeResult.Revoked, store.revokeAcpWait(agent, p, loser))
                    assertEquals(AcpWaitArmResult.RejectedRevoked, store.armOrResumeAcpWait(agent, p, loser, next, 500))
                    assertEquals(AcpControlAdmission.NotLiveAwait(AcpNotLiveReason.RevokedOrScopeClosed),
                        store.enqueueAcpAwaitControl(agent, event.copy(awaitId = loser)))
                    store.enqueueControl(agent, TurnControl.Resume("old", RevertClock(big)))
                    assertEquals(AcpControlAdmission.Accepted, store.enqueueAcpAwaitControl(agent, event))
                    val q = store.inspectControlsAndAcpScope(agent, p)
                    assertEquals(setOf(id), q.liveAwaitIds)
                    val raw = q.controls.entries[1].rawToken
                    suspend fun claim(index: Int, token: String) = store.tryClaimAcpAwaitWinner(
                        agent, p, q.controls.version, index, token, id, event.commandId,
                    )
                    assertIs<AcpWinnerClaimResult.Rejected>(claim(0, raw))
                    assertIs<AcpWinnerClaimResult.Rejected>(claim(1, raw + " "))
                    assertEquals(AcpWinnerClaimResult.Won(id), claim(1, raw))
                    assertEquals(AcpWinnerClaimResult.AlreadyWinner(id), claim(1, raw))
                    assertTrue(store.checkAcpWinnerStillValid(agent, p, id))
                    assertEquals(AcpWaitPauseResult.AlreadyWinner, store.pauseAcpWait(agent, p, id, next))
                    assertEquals(AcpWaitRevokeResult.ProtectedWinner, store.revokeAcpWait(agent, p, id))
                    assertEquals(AcpControlAdmission.AlreadyAccepted, store.enqueueAcpAwaitControl(agent, event, notAfterMs = 0))
                    val pgOnly = AwaitId(Long.MAX_VALUE)
                    val seal = AcpScopeArbitrationMode.SealWinner(p, id, event.commandId, setOf(id, pgOnly))
                    val recover = AcpScopeArbitrationMode.RecoverStaleScope(p, setOf(pgOnly))
                    val expected = AcpScopeArbitrationResult.SealedWinner(id, listOf(AcpClosableWait(p, loser), AcpClosableWait(p, pgOnly)))
                    val results = contend(2) { store.arbitrateAcpPromptScope(agent, if (it == 0) seal else recover) }
                    assertEquals(expected, results[0])
                    assertTrue(results[1] == expected || results[1] == AcpScopeArbitrationResult.StillActive)
                    assertEquals(expected, store.arbitrateAcpPromptScope(agent, recover))
                    val after = store.listRawControlsWithVersion(agent)
                    assertEquals(q.controls.version + 1, after.version)
                    val proof = assertIs<QueuedControlEntry.Valid>(after.entries[1])
                    assertEquals(p, proof.sealedScope)
                    assertEquals(event, proof.control)
                    val envelope = TurnControlJson.parseToJsonElement(proof.rawToken).jsonObject
                    assertEquals(raw, envelope.getValue("raw").jsonPrimitive.content)
                    assertTrue(envelope.getValue("p").jsonObject.values.all { it.jsonPrimitive.isString })
                    assertEquals("PayloadConflict", connection.evalLuaScript<String, String, String>(
                        LUA_ENQUEUE_CONTROL, ScriptOutputType.VALUE, Array(14) { keys.controlsKey(agent) },
                        arrayOf("", "551", "5000", "10000", "100", "10000", proof.rawToken, "f", ""),
                    ))
                    store.pruneClosedAcpWaits(agent, listOf(AcpClosableWait(p, id)))
                    store.pruneControls(agent, RevertClock(big))
                    assertEquals(listOf(event), store.listControlsWithVersion(agent).commands)
                    store.releaseAndWake(agent, lease)
                    clock.addAndGet(10_001)
                    assertTrue(store.wakeWatchdogWorkIfClaimed(store.claimExpiredWatchdog().single()))
                    val replacement = TurnLeaseId("replacement")
                    store.startTurn(agent, replacement)
                    val claim = assertNotNull(store.peekHeadEntry(agent, replacement)).toDequeueCandidate()
                    assertEquals(proof.rawToken, claim.rawToken)
                    assertEquals(p, claim.sealedScope)
                    assertFalse(store.dequeueHead(agent, replacement, claim))
                    assertFalse(store.ackControl(agent, replacement, raw))
                    assertEquals(expected, store.arbitrateAcpPromptScope(agent, recover))
                    assertEquals(1, store.ackTerminatedAcpControls(agent, replacement, setOf(id)))
                    assertIs<AcpScopeArbitrationResult.SealedEmpty>(store.arbitrateAcpPromptScope(agent, recover))
                    assertEquals(0L, commands.exists("${keys.prefix}:{${agent.value}}:acp_sealed").awaitRedisCancellable())
                    clock.addAndGet(5_001)
                    assertTrue(store.discardWatchdogWorkIfClaimed(store.claimExpiredWatchdog().single()))
                    assertEquals(0L, commands.exists(keys.acpScopeKey(agent), keys.acpWaitsKey(agent)).awaitRedisCancellable())
                }
            }
        }
    }

    test("ACP rechecks a resumed predecessor and consumes only the indexed winner proof") {
        redis().withStore { store ->
            val agent = AgentId(553)
            val lease = TurnLeaseId("resume")
            store.startTurn(agent, lease)
            val state = TurnState.Active(lease, TurnClock(1), TurnPhase.RequestLlm())
            assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
            val p = assertNotNull(store.openAcpPromptScope(agent, state, 0, "first", 1, RevertClock(1)))
            val ticket = AcpWaitTicket(1, 1, "a")
            val a = AwaitId(1)
            val b = AwaitId(2)
            for (id in listOf(a, b)) {
                assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, id, ticket, 60_000))
                val event = TurnControl.AcpAwaitEvent("wait:${id.value}", p.epoch, id, lease, p.turnClock, p.promptSeq,
                    EventOutcome.DeliveryFailed("no delivery"))
                assertEquals(AcpControlAdmission.Accepted, store.enqueueAcpAwaitControl(agent, event))
            }
            assertEquals(AcpWaitPauseResult.Paused, store.pauseAcpWait(agent, p, a, ticket))
            val observed = store.inspectControlsAndAcpScope(agent, p)
            assertEquals(setOf(b), observed.liveAwaitIds)
            val q = observed.controls
            val next = AcpWaitTicket(2, 2, "resumed")
            assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, a, next, 60_000))
            suspend fun claimB() = store.tryClaimAcpAwaitWinner(
                agent, p, q.version, 1, q.entries[1].rawToken, b, "wait:2", skippedPrecedingAwaitIds = setOf(a),
            )
            assertEquals(AcpWinnerClaimResult.Rejected("preceding_wait_became_live"), claimB())
            assertEquals(AcpWaitPauseResult.Paused, store.pauseAcpWait(agent, p, a, next))
            assertEquals(AcpWinnerClaimResult.Won(b), claimB())
            val won = store.inspectControlsAndAcpScope(agent, p)
            assertEquals(b, won.winnerAwaitId)
            assertEquals("wait:2", won.winnerCommandId)
            val seal = AcpScopeArbitrationMode.SealWinner(p, b, "wait:2")
            assertIs<AcpScopeArbitrationResult.SealedWinner>(store.arbitrateAcpPromptScope(agent, seal))
            val sealed = store.listRawControlsWithVersion(agent)
            val proof = sealed.entries[1].rawToken
            assertFalse(store.ackControl(agent, lease, proof, sealed.version, 0))
            assertFalse(store.ackControl(agent, lease, proof, q.version, 1))
            assertTrue(store.ackControl(agent, lease, proof, sealed.version, 1))
            assertEquals(q.entries.first().rawToken, store.listRawControlsWithVersion(agent).entries.single().rawToken)
            assertEquals(AcpWaitRevokeResult.NotMatched, store.revokeAcpWait(agent, p, b))
            assertNull(store.inspectControlsAndAcpScope(agent, p).winnerCommandId)
            assertIs<AcpScopeArbitrationResult.SealedEmpty>(
                store.arbitrateAcpPromptScope(agent, AcpScopeArbitrationMode.RecoverStaleScope(p)))
            assertIs<AcpScopeArbitrationResult.CannotSealWinner>(store.arbitrateAcpPromptScope(agent, seal))
            assertEquals(1, store.ackTerminatedAcpControls(agent, lease, setOf(a)))
            assertEquals(AcpWaitRevokeResult.NotMatched, store.revokeAcpWait(agent, p, a))
        }
    }

    test("ACP recovery pauses an expired older ticket without letting a heartbeat revive it") {
        val clock = AtomicLong(1_000_000)
        redis().withStore(clock) { store ->
            val agent = AgentId(554)
            val lease = TurnLeaseId("pause-recovery")
            store.startTurn(agent, lease)
            val state = TurnState.Active(lease, TurnClock(1), TurnPhase.RequestLlm())
            assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
            val p = assertNotNull(store.openAcpPromptScope(agent, state, 0, "first", 1, RevertClock(1)))
            val id = AwaitId(1)
            val old = AcpWaitTicket(0, 1, "old")
            val recovered = AcpWaitTicket(1, 2, "recovered")
            assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, id, old, 100))
            assertEquals(AcpWaitPauseResult.Superseded, store.pauseAcpWait(agent, p, id, recovered))
            clock.addAndGet(101)
            assertEquals(AcpWaitPauseResult.Paused, store.pauseAcpWait(agent, p, id, recovered))
            for (ticket in listOf(old, recovered)) {
                assertEquals(AcpWaitHeartbeatResult.RejectedNotLive, store.heartbeatAcpWait(agent, p, id, ticket, 500))
                assertEquals(AcpWaitArmResult.RejectedStaleTicket, store.armOrResumeAcpWait(agent, p, id, ticket, 500))
            }
            assertTrue(store.inspectControlsAndAcpScope(agent, p).liveAwaitIds.isEmpty())
            val next = AcpWaitTicket(1, 3, "reconnected")
            assertEquals(AcpWaitArmResult.Armed, store.armOrResumeAcpWait(agent, p, id, next, 500))
            assertEquals(AcpWaitPauseResult.Superseded, store.pauseAcpWait(agent, p, id, recovered))
            assertEquals(setOf(id), store.inspectControlsAndAcpScope(agent, p).liveAwaitIds)
        }
    }

    test("ACP active recovery, explicit termination, cancellation and expired scope recovery") {
        val clock = AtomicLong(1_000_000)
        redis().withStore(clock) { store ->
            val agent = AgentId(552)
            val lease = TurnLeaseId("recover")
            store.startTurn(agent, lease)
            val state = TurnState.Active(lease, TurnClock(Long.MAX_VALUE), TurnPhase.RequestLlm(), Long.MAX_VALUE - 2)
            assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
            val p = assertNotNull(store.openAcpPromptScope(agent, state, 0, "one", 1, RevertClock(1)))
            val id = AwaitId(1)
            val event = TurnControl.AcpAwaitEvent("wait:1", p.epoch, id, lease, p.turnClock, p.promptSeq,
                EventOutcome.DeliveryFailed("no delivery"))
            store.armOrResumeAcpWait(agent, p, id, AcpWaitTicket(0, 1, "h"), 100)
            assertEquals(AcpControlAdmission.Accepted, store.enqueueAcpAwaitControl(agent, event))
            val q = store.listRawControlsWithVersion(agent)
            assertEquals(AcpWinnerClaimResult.Won(id),
                store.tryClaimAcpAwaitWinner(agent, p, q.version, 0, q.entries.single().rawToken, id, event.commandId))
            val recover = AcpScopeArbitrationMode.RecoverStaleScope(p)
            assertEquals(AcpScopeArbitrationResult.StillActive, store.arbitrateAcpPromptScope(agent, recover))
            val closed = assertIs<AcpScopeArbitrationResult.SealedEmpty>(
                store.arbitrateAcpPromptScope(agent, AcpScopeArbitrationMode.ForbidNewSeal()))
            assertIs<AcpScopeArbitrationResult.CannotSealWinner>(store.arbitrateAcpPromptScope(agent,
                AcpScopeArbitrationMode.SealWinner(p, id, event.commandId)))
            assertEquals(1, store.pruneClosedAcpWaits(agent, closed.closableLosers))
            val second = assertNotNull(store.openAcpPromptScope(agent, state.copy(promptSeq = p.promptSeq),
                q.version + 1, "two", 2, p.epoch))
            assertEquals(Long.MAX_VALUE, second.promptSeq)
            store.signalCancel(agent, lease)
            assertEquals(state.copy(phase = TurnPhase.Cancelling, promptSeq = Long.MAX_VALUE), store.getTurnState(agent))
            clock.addAndGet(5_001)
            assertIs<AcpScopeArbitrationResult.SealedEmpty>(store.arbitrateAcpPromptScope(agent, recover.copy(scope = second)))
        }
    }

    test("active lease snapshot uses EVALSHA for a thousand candidates, falls back on NOSCRIPT, and excludes expired or missing leases") {
        val clock = AtomicLong(1_000_000L)
        val keys = uniqueKeys()
        val fixture = redis()
        fixture.openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                suspend fun scriptCalls(section: String): Long =
                    Regex("""(?m)^cmdstat_${Regex.escape(section)}:calls=(\d+)""")
                        .find(commands.info("commandstats").awaitRedisCancellable())?.groupValues?.get(1)?.toLong() ?: 0

                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = clock::get).use { store ->
                    val ids = (1..1_000).map(::AgentId)
                    val (expired, running, missingKey) = ids
                    val lease = TurnLeaseId("catalog")
                    val deadline = store.startTurn(expired, lease).deadlineEpochMs
                    clock.incrementAndGet()
                    store.startTurn(running, lease)
                    store.startTurn(missingKey, lease)
                    store.signalCancel(running, lease)
                    commands.del(keys.turnKey(missingKey)).awaitRedisCancellable()
                    clock.set(deadline)

                    val expected = setOf(running)
                    // Warm the script cache before opening the hot-hit commandstats window.
                    assertEquals(expected, store.listActiveAgents(ids))

                    val warmEval = scriptCalls("eval")
                    val warmEvalsha = scriptCalls("evalsha")
                    val warmResult = store.listActiveAgents(ids)
                    assertEquals(0L, scriptCalls("eval") - warmEval)
                    assertEquals(1L, scriptCalls("evalsha") - warmEvalsha)
                    assertEquals(expected, warmResult)

                    if (fixture.flushScriptCacheIfOwned(connection)) {
                        assertEquals(
                            listOf(false),
                            commands.scriptExists(LUA_LIST_ACTIVE_AGENTS.sha1).awaitRedisCancellable(),
                        )

                        val coldEval = scriptCalls("eval")
                        val coldEvalsha = scriptCalls("evalsha")
                        val coldResult = store.listActiveAgents(ids)
                        assertEquals(1L, scriptCalls("eval") - coldEval)
                        assertEquals(1L, scriptCalls("evalsha") - coldEvalsha)
                        assertEquals(
                            listOf(true),
                            commands.scriptExists(LUA_LIST_ACTIVE_AGENTS.sha1).awaitRedisCancellable(),
                        )

                        val rewarmedEval = scriptCalls("eval")
                        val rewarmedEvalsha = scriptCalls("evalsha")
                        val rewarmedResult = store.listActiveAgents(ids)
                        assertEquals(0L, scriptCalls("eval") - rewarmedEval)
                        assertEquals(1L, scriptCalls("evalsha") - rewarmedEvalsha)

                        assertEquals(expected, coldResult)
                        assertEquals(expected, rewarmedResult)
                        assertEquals(warmResult, coldResult)
                        assertEquals(coldResult, rewarmedResult)
                    }

                    val emptyEval = scriptCalls("eval")
                    val emptyEvalsha = scriptCalls("evalsha")
                    assertEquals(emptySet(), store.listActiveAgents(emptyList()))
                    assertEquals(0L, scriptCalls("eval") - emptyEval)
                    assertEquals(0L, scriptCalls("evalsha") - emptyEvalsha)

                    assertEquals(ids.filter { store.getTurnState(it) is TurnState.Active }.toSet(), store.listActiveAgents())
                    assertEquals(emptySet(), store.listActiveAgents(listOf(expired, missingKey)))
                }
            }
        }
    }

    test("admission fingerprint ignores observations and survives dequeue") {
        redis().withStore(block = contract::testAdmissionFingerprint)
    }
    test("AwaitTimeout deduplicates by commandId before and after dequeue") {
        redis().withStore { store ->
            val agent = AgentId(1)
            val timeout = TurnControl.AwaitTimeout("await-timeout:1:call", RevertClock(1), "call")
            val retry = timeout.copy(traceparent = "retry-trace", enqueuedAtEpochMs = 2L)
            val other = timeout.copy(commandId = "other-command-id")

            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, timeout))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry))
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, timeout.copy(callId = "other-call")))
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, timeout.copy(targetEpoch = RevertClock(2))))
            assertEquals(ControlsSnapshot(1L, listOf(timeout)), store.listControlsWithVersion(agent))

            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, other))
            assertEquals(ControlsSnapshot(2L, listOf(timeout, other)), store.listControlsWithVersion(agent))
            val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId
            val claim = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
            assertEquals(timeout, claim.control)
            assertTrue(store.dequeueHead(agent, lease, claim))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry))
            assertEquals(ControlsSnapshot(3L, listOf(other)), store.listControlsWithVersion(agent))
        }
    }
    test("Redis expires the admission fingerprint") {
        val ttlMs = 1_000L
        redis().withStore(dedupTtlMs = ttlMs) { contract.testDeduplicationExpires(it, ttlMs) { ms -> delay(ms) } }
    }
    test("dequeue checks lease, version and command") {
        redis().withStore(block = contract::testDequeueCas)
    }
    test("Resume bypasses a leading Steer prefix but not a Compact") {
        redis().withStore(block = contract::testResumeBehindSteers)
    }
    val timeout = TurnControl.AwaitTimeout("await-timeout:1:call", RevertClock(1), "call")
    val steer = TurnControl.Steer("steer", events = listOf(StableUserMessage(listOf(ContentItem.InputText("input")))))
    val resume = TurnControl.Resume("resume")
    for ((name, prefix) in listOf(
        "AwaitTimeout, Steer" to listOf(timeout, steer),
        "Steer, AwaitTimeout" to listOf(steer, timeout),
    )) {
        test("ToolPending: ResumeBehindSteers claims Resume after [$name] without reordering them") {
            redis().withStore { store ->
                val agent = AgentId(1)
                val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId
                val queued = prefix + resume
                for (control in queued) assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, control))

                // The runtime chooses ResumeBehindSteers in ToolPending; Redis doesn't store that durable state.
                val claim = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers)).toDequeueCandidate()
                assertEquals(resume, claim.control)
                assertEquals(queued, store.listControlsWithVersion(agent).commands)
                assertTrue(store.dequeueHead(agent, lease, claim))
                assertEquals(prefix, store.listControlsWithVersion(agent).commands)
            }
        }
    }
    test("AwaitPending: Head claims AwaitTimeout in FIFO order") {
        redis().withStore { store ->
            val agent = AgentId(1)
            val laterTimeout = timeout.copy(commandId = "await-timeout:1:later", callId = "later")
            val queued = listOf(steer, timeout, laterTimeout, resume)
            for (control in queued) assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, control))
            val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId

            // AwaitPending uses Head; neither a timeout nor a Resume may jump ahead.
            for (control in queued) {
                val claim = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
                assertEquals(control, claim.control)
                assertTrue(store.dequeueHead(agent, lease, claim))
            }
            assertNull(store.peekHeadEntry(agent, lease))
            assertTrue(store.finishTurnIfIdle(agent, lease))
        }
    }
    test("Stop parks the FIFO without moving commands") {
        redis().withStore(block = contract::testPureStop)
    }
    test("controls version survives an observation gap") {
        redis().withStore(block = contract::testVersionedControls)
    }
    test("prune is one versioned mutation and keeps fingerprints") {
        redis().withStore(block = contract::testPruneControls)
    }
    test("TurnState CAS fences lease, phase and durable clock") {
        redis().withStore(block = contract::testTurnStateCas)
    }
    test("head merges monotonically by revert clock and index") {
        redis().withStore(block = contract::testHeadMerge)
    }
    test("TurnError delivers live without replay") {
        redis().withStore(block = contract::testLiveTurnErrors)
    }
    test("lease is exclusive and heartbeat renews it") {
        val now = AtomicLong(1_000_000L)
        redis().withStore(now) { contract.testStartTurnAndHeartbeat(it) { ms -> now.addAndGet(ms) } }
    }
    test("Watchdog fences and reclaims expired recovery work") {
        val now = AtomicLong(1_000_000L)
        redis().withStore(now) { contract.testWatchdogRecovery(it) { ms -> now.addAndGet(ms) } }
    }
    test("Watchdog preserves stopped work unless admission supersedes the claim") {
        val now = AtomicLong(1_000_000L)
        redis().withStore(now) { contract.testStoppedWatchdogAndReadmission(it) { ms -> now.addAndGet(ms) } }
    }
    test("BuiltinAwaitEvent non-destructive peek/ack and Relay notAfterMs window contract holds on Redis 7") {
        val now = AtomicLong(1_000_000L)
        redis().withStore(now) { contract.testBuiltinAwaitNonDestructiveAndRelayWindow(it) { ms -> now.addAndGet(ms) } }
    }

    test("empty live and expired lease records are corrupt, not absent") {
        val now = AtomicLong(1_000_000L)
        val leaseTtlMs = 5_000L
        val keys = uniqueKeys()
        val agent = AgentId(96)
        val lease = TurnLeaseId("owner")
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                val turnKey = keys.turnKey(agent)
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = leaseTtlMs, nowMs = now::get).use { store ->
                    try {
                        assertEquals(TurnState.NotActive, store.getTurnState(agent))
                        store.startTurn(agent, lease)
                        commands.set(turnKey, "").awaitRedisCancellable()
                        assertStoredDecodeFailure(agent, turnKey) { store.getTurnState(agent) }
                        assertStoredDecodeFailure(agent, turnKey) { store.signalCancel(agent, lease) }
                        assertEquals("", commands.get(turnKey).awaitRedisCancellable())

                        commands.hset(keys.watchdogStatesKey, agent.value.toString(), "").awaitRedisCancellable()
                        now.addAndGet(leaseTtlMs)
                        assertStoredDecodeFailure(agent, keys.watchdogStatesKey) { store.claimExpiredWatchdog() }
                        assertEquals("", commands.hget(keys.watchdogStatesKey, agent.value.toString()).awaitRedisCancellable())
                    } finally {
                        commands.del(turnKey, keys.watchdogKey, keys.watchdogStatesKey, keys.watchdogClaimsKey)
                            .awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("malformed controls remain visible in peek and cannot be bypassed or pruned") {
        val keys = uniqueKeys()
        val agent = AgentId(97)
        val lease = TurnLeaseId("owner")
        val valid = TurnControl.Resume("valid", RevertClock(1))
        val malformed = """{"type":"compact","targetEpoch":"1"}"""
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                val controlsKey = keys.controlsKey(agent)
                val versionKey = keys.controlsVersionKey(agent)
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    try {
                        store.startTurn(agent, lease)
                        assertNull(store.peekHeadEntry(agent, lease))
                        val rawQueue = listOf(malformed, encodeControl(valid))
                        commands.rpush(controlsKey, *rawQueue.toTypedArray()).awaitRedisCancellable()
                        assertStoredDecodeFailure(agent, controlsKey) { store.listControlsWithVersion(agent) }
                        val head = assertNotNull(store.peekHeadEntry(agent, lease))
                        assertEquals(malformed, assertIs<QueuedControlEntry.Corrupted>(head.entry).rawToken)
                        assertNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers))
                        assertStoredDecodeFailure(agent, controlsKey) { store.pruneControls(agent, RevertClock(1)) }
                        assertEquals(rawQueue, commands.lrange(controlsKey, 0, -1).awaitRedisCancellable())
                        assertNull(commands.get(versionKey).awaitRedisCancellable())
                    } finally {
                        commands.del(
                            keys.turnKey(agent), controlsKey, versionKey,
                            keys.watchdogKey, keys.watchdogStatesKey, keys.watchdogClaimsKey,
                        ).awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("concurrent admission, compensating wakeups, finish and dequeue share one FIFO") {
        val keys = uniqueKeys()
        val agent = AgentId(78)
        val command = TurnControl.Resume("same")
        val conflict = command.copy(targetEpoch = RevertClock(1))
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { peer ->
                        val initialAdmissions = contend { (if (it % 2 == 0) store else peer).enqueueControl(agent, command) }
                        assertEquals(1, initialAdmissions.count { it == ControlAdmission.Accepted })
                        assertEquals(initialAdmissions.size - 1, initialAdmissions.count { it == ControlAdmission.AlreadyAccepted })
                        assertEquals(listOf(command), store.listControlsWithVersion(agent).commands)
                        assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                        store.clearPendingWakeup(agent)
                        assertNull(commands.get(keys.wakeupQueuedKey(agent)).awaitRedisCancellable())
                        assertEquals(listOf(ControlAdmission.PayloadConflict), contend { peer.enqueueControl(agent, conflict) }.distinct())
                        assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                        assertEquals(listOf(ControlAdmission.AlreadyAccepted), contend { peer.enqueueControl(agent, command) }.distinct())
                        assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                        assertEquals(1L, store.listControlsWithVersion(agent).version)

                        val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId
                        assertNull(commands.get(keys.wakeupQueuedKey(agent)).awaitRedisCancellable())
                        assertTrue(contend { peer.finishTurnIfIdle(agent, lease) }.none { it })
                        val claim = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
                        assertEquals(1, contend { (if (it % 2 == 0) store else peer).dequeueHead(agent, lease, claim) }.count { it })
                        assertEquals(2L, store.listControlsWithVersion(agent).version)
                        assertTrue(store.finishTurnIfIdle(agent, lease))
                        assertEquals(ControlAdmission.AlreadyAccepted, peer.enqueueControl(agent, command))
                        assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    }
                }
            }
        }
    }

    test("only one Watchdog claim wins and a renewed or replacement lease is not evicted") {
        val keys = uniqueKeys()
        val now = AtomicLong(1_000_000L)
        val due = AgentId(91)
        val renewed = AgentId(92)
        redis().openClient().use { client ->
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = now::get).use { store ->
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = now::get).use { peer ->
                    val oldLease = store.startTurn(due, TurnLeaseId("old")).leaseId
                    val live = store.startTurn(renewed, TurnLeaseId("renewed")).leaseId
                    now.addAndGet(4_000L)
                    peer.heartbeatTurn(renewed, live)
                    now.addAndGet(1_000L)
                    val winner = contend { (if (it % 2 == 0) store else peer).claimExpiredWatchdog() }.flatten().single()
                    assertEquals(due, winner.agentId)
                    assertEquals(TurnState.Active(oldLease), winner.expiredTurn)
                    assertEquals(TurnState.Active(live), store.getTurnState(renewed))
                    assertFailsWith<TurnInvalidException> { peer.heartbeatTurn(due, oldLease) }
                    // Retained expired state blocks concurrent startTurn until Watchdog resolves the claim.
                    val blocked = contend {
                        assertFailsWith<TurnRecoveryPendingException> {
                            (if (it % 2 == 0) store else peer).startTurn(due, TurnLeaseId("blocked-$it"))
                        }
                    }
                    assertEquals(64, blocked.size)
                    assertTrue(peer.removeWatchdogIfClaimed(winner))
                    val owners = contend {
                        try {
                            (if (it % 2 == 0) store else peer).startTurn(due, TurnLeaseId("replacement-$it"))
                        } catch (_: TurnAlreadyActiveException) {
                            null
                        }
                    }
                    assertEquals(TurnState.Active(owners.filterNotNull().single().leaseId), peer.getTurnState(due))
                    assertFalse(peer.discardWatchdogWorkIfClaimed(winner))
                }
            }
        }
    }

    test("Stop and phase CAS keep the physical lease TTL and exact durable clock") {
        val keys = uniqueKeys()
        val agent = AgentId(93)
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = 600L).use { store ->
                    val lease = store.startTurn(agent, TurnLeaseId("ttl")).leaseId
                    val agentKey = keys.turnKey(agent)
                    val expiresAt = commands.pexpiretime(agentKey).awaitRedisCancellable()
                    assertTrue(expiresAt > 0L)
                    val state = TurnState.Active(lease, TurnClock(9_007_199_254_740_993L), TurnPhase.Compacting)
                    assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), state))
                    assertEquals(expiresAt, commands.pexpiretime(agentKey).awaitRedisCancellable())
                    assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
                    assertEquals(expiresAt, commands.pexpiretime(agentKey).awaitRedisCancellable())
                    val cancelled = state.copy(phase = TurnPhase.Cancelling)
                    assertEquals(cancelled, store.getTurnState(agent))
                    withTimeout(5_000L) {
                        while (commands.exists(agentKey).awaitRedisCancellable() != 0L) delay(10L)
                    }
                    assertEquals(cancelled, store.claimExpiredWatchdog().single().expiredTurn)
                }
            }
        }
    }

    test("Watchdog recovers a lost wakeup after marker TTL; Stop release wakes remaining queued controls") {
        val keys = uniqueKeys()
        val agent = AgentId(94)
        val ttlMs = 600L
        val now = AtomicLong(1_000_000L)
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, claimTtlMs = ttlMs, nowMs = now::get).use { store ->
                    val command = TurnControl.Resume("waiting")
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
                    assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    now.addAndGet(ttlMs)
                    val entry = store.claimExpiredWatchdog().single()
                    assertTrue(store.wakeWatchdogWorkIfClaimed(entry))
                    assertEquals(2L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    assertFalse(store.wakeWatchdogWorkIfClaimed(entry), "handed-off claim cannot re-fire")
                    withTimeout(5_000L) {
                        while (commands.exists(keys.wakeupQueuedKey(agent)).awaitRedisCancellable() != 0L) delay(10L)
                    }
                    now.addAndGet(ttlMs)
                    val reclaimed = store.claimExpiredWatchdog().single()
                    assertNull(reclaimed.expiredTurn)
                    assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("queued-claim")) }
                    assertTrue(store.wakeWatchdogWorkIfClaimed(reclaimed))
                    assertEquals(3L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    val running = store.startTurn(agent, TurnLeaseId("run")).leaseId
                    assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, running))
                    assertEquals(4L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    val stopping = store.startTurn(agent, TurnLeaseId("stop")).leaseId
                    assertEquals(StopResult.Requested, store.signalCancel(agent, stopping))
                    assertFailsWith<TurnCancellingException> {
                        store.releaseAndWake(agent, stopping, stopSettled = false)
                    }
                    assertEquals(TurnState.Active(stopping, phase = TurnPhase.Cancelling), store.getTurnState(agent))
                    assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, stopping, stopSettled = true))
                    assertFailsWith<TurnInvalidException> { store.releaseAndWake(agent, stopping, stopSettled = true) }
                    assertEquals(5L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    now.addAndGet(ttlMs)
                    assertEquals(1, store.claimExpiredWatchdog().size)
                    assertEquals(listOf(command), store.listControlsWithVersion(agent).commands)
                }
            }
        }
    }

    test("Watchdog writes a stream wakeup only for tools-only ClearPending recovery after Stop") {
        val keys = uniqueKeys()
        val now = AtomicLong(1_000_000L)
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = now::get).use { store ->
                    contract.testStoppedWatchdogClearPending(store, { now.addAndGet(it) }) {
                        connection.async().xlen(keys.wakeupStreamKey).awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("a store wakeup reclaimed by its own worker is dispatched only once") {
        val keys = uniqueKeys()
        val agent = AgentId(95)
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    RedisTurnWakeups(
                        client, keys.wakeupStreamKey, blockTimeoutMs = 20L,
                        minIdleTimeForClaimMs = 50L, autoclaimIntervalMs = 10L,
                    ).use { wakeups ->
                        val entered = CompletableDeferred<String>()
                        val finish = CompletableDeferred<Unit>()
                        val dispatches = AtomicInteger()
                        val job = launch {
                            wakeups.runConsumer(prefetch = 2) {
                                dispatches.incrementAndGet()
                                store.clearPendingWakeup(agent)
                                entered.complete(it)
                                finish.await()
                                true
                            }
                        }
                        try {
                            withTimeout(5_000L) {
                                while (!wakeups.isReady) delay(10L)
                                store.enqueueControl(agent, TurnControl.Resume("queued"))
                                assertEquals(agent.value.toString(), entered.await())
                                val msg = commands.xrange(keys.wakeupStreamKey, Range.unbounded())
                                    .awaitRedisCancellable().single()
                                val range = Range.create(msg.id, msg.id)
                                while (commands.xpending(keys.wakeupStreamKey, wakeups.consumerGroup, range, Limit.from(1))
                                        .awaitRedisCancellable().single().redeliveryCount < 3L
                                ) delay(10L)
                                assertEquals(1, dispatches.get())
                                finish.complete(Unit)
                                while (commands.xpending(keys.wakeupStreamKey, wakeups.consumerGroup)
                                        .awaitRedisCancellable().count != 0L
                                ) delay(10L)
                            }
                        } finally {
                            job.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }

    test("state subscriptions multiplex and closing the store leaves a borrowed client open") {
        val keys = uniqueKeys()
        redis().openClient().use { client ->
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                val first = CompletableDeferred<Unit>()
                val second = CompletableDeferred<Unit>()
                coroutineScope {
                    val a = launch { store.subscribeTurnState(AgentId(96)).collect { first.complete(Unit) } }
                    // No persisted Head exists yet. The first signal still follows the SUBSCRIBE ACK.
                    val b = launch { store.headInvalidations(AgentId(97)).collect { second.complete(Unit) } }
                    withTimeout(5_000L) {
                        first.await()
                        second.await()
                        val multiplexed = store as MultiplexedRedisTurnStore
                        assertEquals(1, multiplexed.activePubSubConnectionCount)
                        assertEquals(2, multiplexed.activeSubscribedChannelCount)
                        assertEquals(2, multiplexed.activeLocalSubscriberCount)
                        client.bus.withSubscription(keys.headChannel(AgentId(97))) { survivor ->
                            assertEquals(3, client.bus.activeSubscriberCount)
                            store.close()
                            a.join()
                            b.join()
                            assertEquals(1, client.bus.activeSubscriberCount)
                            client.connectStrings().async().publish(keys.headChannel(AgentId(97)), "dirty")
                                .awaitRedisCancellable()
                            survivor.receive()
                        }
                    }
                }
                assertTrue(client.ping())
                assertFailsWith<IllegalStateException> { store.subscribeTurnState(AgentId(96)).first() }
            }
        }
    }

    test("legacy unscoped admission fallback is read-only without extending TTL or guessing prefixes") {
        val keys = uniqueKeys()
        val legacyTtlMs = 1_200L
        val agents = listOf(AgentId(117), AgentId(118), AgentId(119), AgentId(120))
        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, dedupTtlMs = 60_000L).use { store ->
                    try {
                        contract.testLegacyUnscopedAdmissionFallback(
                            store = store,
                            legacyTtlMs = legacyTtlMs,
                            seedLegacyUnscoped = { agent, control, ttlMs ->
                                commands.set(
                                    keys.legacyAdmissionKey(agent, control.commandId),
                                    controlFingerprint(control),
                                    SetArgs.Builder.px(ttlMs),
                                ).awaitRedisCancellable()
                            },
                            readLegacyTtlMs = { agent, commandId ->
                                commands.pttl(keys.legacyAdmissionKey(agent, commandId))
                                    .awaitRedisCancellable()
                                    .takeIf { it > 0L }
                            },
                            hasScopedAdmission = { agent, scope, commandId ->
                                commands.exists(keys.admissionKey(agent, scope, commandId))
                                    .awaitRedisCancellable() == 1L
                            },
                            advanceMs = { ms ->
                                // Neither initial seeding nor read-only fallback hits may emit a wakeup.
                                assertEquals(0L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                                delay(ms + if (ms >= legacyTtlMs) 150L else 0L)
                            },
                        )
                        assertEquals(agents.size.toLong(), commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    } finally {
                        val cleanup = buildList {
                            add(keys.wakeupStreamKey)
                            add(keys.watchdogKey)
                            add(keys.watchdogStatesKey)
                            add(keys.watchdogClaimsKey)
                            for (agent in agents) {
                                add(keys.controlsKey(agent))
                                add(keys.controlsVersionKey(agent))
                                add(keys.wakeupQueuedKey(agent))
                            }
                        }
                        commands.del(*cleanup.toTypedArray()).awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("drainLegacyCompletionClearPending drains v8 completion clears across undelivered, delivered, and same-epoch reopen prefixes") {
        val keys = uniqueKeys()
        val undeliveredAgent = AgentId(201)
        val deliveredAgent = AgentId(202)
        val deliveredOnlyAgent = AgentId(203)
        val predicateBoundaryAgent = AgentId(204)
        val sameEpochReopenAgent = AgentId(205)
        val allAgents = listOf(
            undeliveredAgent,
            deliveredAgent,
            deliveredOnlyAgent,
            predicateBoundaryAgent,
            sameEpochReopenAgent,
        )

        val epoch7 = RevertClock(7L)
        val steerWithLiteralFlag = TurnControl.Steer(
            commandId = "steer-literal",
            targetEpoch = epoch7,
            events = listOf(StableUserMessage(listOf(ContentItem.InputText("""{"from_completion":true}""")))),
        )
        val userClearNormal = TurnControl.ClearPending(commandId = "user-clear-normal", targetEpoch = epoch7, includeAwaits = true)
        val sharedClearId = "shared-clear-cmd"
        val userClearSameId = TurnControl.ClearPending(commandId = sharedClearId, targetEpoch = epoch7, includeAwaits = false)
        val resumeAfter = TurnControl.Resume(commandId = "resume-after", targetEpoch = epoch7)
        val reopenedUserClear = TurnControl.ClearPending(commandId = "reopen-clear-epoch7", targetEpoch = epoch7, includeAwaits = true)
        val reopenedSteer = TurnControl.Steer(
            commandId = "reopen-steer-epoch7",
            targetEpoch = epoch7,
            events = listOf(StableUserMessage(listOf(ContentItem.InputText("continue after reopen")))),
        )

        val legacyClearAll4 =
            """{"type":"clear_pending","commandId":"$sharedClearId","targetEpoch":"7","include_awaits":true,"completed_by_terminal_id":"AAAAAAAAAAAAAAAAAAAAAA","from_completion":true,"allowed_pending_keys":["await_terminal:AAAAAAAAAAAAAAAAAAAAAA"],"completion_head_index":17}"""
        val legacyClearOnly =
            """{"type":"clear_pending","commandId":"legacy-only-clear","targetEpoch":"7","from_completion":true}"""
        val legacyClearEpoch7 =
            """{"type":"clear_pending","commandId":"legacy-epoch7-clear","targetEpoch":"7","from_completion":true,"allowed_pending_keys":[]}"""
        val boundaryStringTrue = """{"type":"clear_pending","commandId":"str-true","from_completion":"true"}"""
        val boundaryBoolFalse = """{"type":"clear_pending","commandId":"bool-false","from_completion":false}"""
        val boundaryWrongType = """{"type":"resume","commandId":"wrong-type","from_completion":true}"""

        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    try {
                        // 1) Undelivered prefix: only regular controls in Redis :controls, no legacy completion clear yet.
                        commands.set(keys.controlsVersionKey(undeliveredAgent), "5").awaitRedisCancellable()
                        commands.rpush(
                            keys.controlsKey(undeliveredAgent),
                            encodeControl(steerWithLiteralFlag),
                            encodeControl(userClearNormal),
                        ).awaitRedisCancellable()

                        // 2) Delivered prefix: legacy completion clear mixed with regular controls and same-commandId user ClearPending.
                        commands.set(keys.controlsVersionKey(deliveredAgent), "10").awaitRedisCancellable()
                        commands.rpush(
                            keys.controlsKey(deliveredAgent),
                            encodeControl(steerWithLiteralFlag),
                            legacyClearAll4,
                            encodeControl(userClearSameId),
                            encodeControl(resumeAfter),
                        ).awaitRedisCancellable()

                        // 2b) Delivered-only queue: becomes empty when drained.
                        commands.set(keys.controlsVersionKey(deliveredOnlyAgent), "3").awaitRedisCancellable()
                        commands.rpush(keys.controlsKey(deliveredOnlyAgent), legacyClearOnly).awaitRedisCancellable()

                        // 2c) Exact JSON predicate boundary: non-boolean from_completion or non-clear_pending type must stay untouched.
                        commands.set(keys.controlsVersionKey(predicateBoundaryAgent), "8").awaitRedisCancellable()
                        commands.rpush(
                            keys.controlsKey(predicateBoundaryAgent),
                            boundaryStringTrue,
                            boundaryBoolFalse,
                            boundaryWrongType,
                        ).awaitRedisCancellable()

                        // 3) Same-epoch reopen prefix: legacy completion clear and post-reopen user ClearPending share epoch 7.
                        commands.set(keys.controlsVersionKey(sameEpochReopenAgent), "20").awaitRedisCancellable()
                        commands.rpush(
                            keys.controlsKey(sameEpochReopenAgent),
                            legacyClearEpoch7,
                            encodeControl(reopenedUserClear),
                            encodeControl(reopenedSteer),
                        ).awaitRedisCancellable()

                        // Legacy unscoped admission:* keys and Watchdog keys must survive untouched.
                        val legacyAdmissionA = keys.legacyAdmissionKey(undeliveredAgent, "undelivered-cmd")
                        val legacyAdmissionB = keys.legacyAdmissionKey(deliveredAgent, sharedClearId)
                        val legacyAdmissionC = keys.legacyAdmissionKey(sameEpochReopenAgent, "legacy-epoch7-clear")
                        for ((key, value) in listOf(
                            legacyAdmissionA to "fp-a",
                            legacyAdmissionB to "fp-b",
                            legacyAdmissionC to "fp-c",
                        )) {
                            commands.set(key, value, SetArgs.Builder.px(30_000L)).awaitRedisCancellable()
                        }
                        commands.zadd(keys.watchdogKey, 9_999_999_999_000.0, deliveredAgent.value.toString()).awaitRedisCancellable()
                        commands.hset(keys.watchdogStatesKey, deliveredAgent.value.toString(), """{"type":"active","leaseId":"l1","phase":{"type":"running"}}""").awaitRedisCancellable()
                        commands.hset(keys.watchdogClaimsKey, deliveredAgent.value.toString(), "claim-1").awaitRedisCancellable()

                        val firstDrain = drainLegacyCompletionClearPending(client, keys.prefix)
                        assertEquals(
                            LegacyCompletionClearPendingDrainResult(
                                scannedControlsKeys = 5,
                                modifiedControlsKeys = 3,
                                removedCommands = 3,
                            ),
                            firstDrain,
                        )

                        // Undelivered agent: untouched queue and controls_ver.
                        assertEquals(
                            ControlsSnapshot(5L, listOf(steerWithLiteralFlag, userClearNormal)),
                            store.listControlsWithVersion(undeliveredAgent),
                        )
                        // Delivered agent: legacy clear removed, controls_ver incremented, same-id user ClearPending & order preserved.
                        assertEquals(
                            ControlsSnapshot(11L, listOf(steerWithLiteralFlag, userClearSameId, resumeAfter)),
                            store.listControlsWithVersion(deliveredAgent),
                        )
                        // Delivered-only agent: queue empty and controls_ver incremented.
                        assertEquals(
                            ControlsSnapshot(4L, emptyList()),
                            store.listControlsWithVersion(deliveredOnlyAgent),
                        )
                        // Predicate boundary agent: all 3 non-matching raw JSON entries preserved, controls_ver untouched.
                        assertEquals("8", commands.get(keys.controlsVersionKey(predicateBoundaryAgent)).awaitRedisCancellable())
                        assertEquals(
                            listOf(boundaryStringTrue, boundaryBoolFalse, boundaryWrongType),
                            commands.lrange(keys.controlsKey(predicateBoundaryAgent), 0, -1).awaitRedisCancellable(),
                        )
                        // Same-epoch reopen agent: legacy clear removed, post-reopen same-epoch user ClearPending & Steer preserved.
                        assertEquals(
                            ControlsSnapshot(21L, listOf(reopenedUserClear, reopenedSteer)),
                            store.listControlsWithVersion(sameEpochReopenAgent),
                        )

                        // Legacy unscoped admission:* keys and Watchdog keys remain intact.
                        assertEquals("fp-a", commands.get(legacyAdmissionA).awaitRedisCancellable())
                        assertEquals("fp-b", commands.get(legacyAdmissionB).awaitRedisCancellable())
                        assertEquals("fp-c", commands.get(legacyAdmissionC).awaitRedisCancellable())
                        assertTrue(commands.pttl(legacyAdmissionB).awaitRedisCancellable() > 0L)
                        assertEquals(9_999_999_999_000.0, commands.zscore(keys.watchdogKey, deliveredAgent.value.toString()).awaitRedisCancellable())
                        assertNotNull(commands.hget(keys.watchdogStatesKey, deliveredAgent.value.toString()).awaitRedisCancellable())
                        assertEquals("claim-1", commands.hget(keys.watchdogClaimsKey, deliveredAgent.value.toString()).awaitRedisCancellable())

                        // Idempotent second run via RedisTurnStoreHandle modifies nothing and leaves versions untouched.
                        val secondDrain = store.drainLegacyCompletionClearPending()
                        assertEquals(0, secondDrain.modifiedControlsKeys)
                        assertEquals(0, secondDrain.removedCommands)
                        assertEquals("5", commands.get(keys.controlsVersionKey(undeliveredAgent)).awaitRedisCancellable())
                        assertEquals("11", commands.get(keys.controlsVersionKey(deliveredAgent)).awaitRedisCancellable())
                        assertEquals("4", commands.get(keys.controlsVersionKey(deliveredOnlyAgent)).awaitRedisCancellable())
                        assertEquals("8", commands.get(keys.controlsVersionKey(predicateBoundaryAgent)).awaitRedisCancellable())
                        assertEquals("21", commands.get(keys.controlsVersionKey(sameEpochReopenAgent)).awaitRedisCancellable())
                    } finally {
                        val cleanup = buildList {
                            add(keys.watchdogKey)
                            add(keys.watchdogStatesKey)
                            add(keys.watchdogClaimsKey)
                            add(keys.legacyAdmissionKey(undeliveredAgent, "undelivered-cmd"))
                            add(keys.legacyAdmissionKey(deliveredAgent, sharedClearId))
                            add(keys.legacyAdmissionKey(sameEpochReopenAgent, "legacy-epoch7-clear"))
                            for (agent in allAgents) {
                                add(keys.controlsKey(agent))
                                add(keys.controlsVersionKey(agent))
                            }
                        }
                        commands.del(*cleanup.toTypedArray()).awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("appendTurnStreamBatch pre-validates full batch in 1 Lua RTT with 64-bit clocks beyond 2^53 and fences stale leases/flows") {
        val keys = uniqueKeys()
        val now = AtomicLong(1_000_000L)
        val leaseTtlMs = 5_000L
        val agent = AgentId(250)
        val bigRevert = RevertClock(9_007_199_254_740_993L)
        val bigTurn = TurnClock(9_007_199_254_740_994L)
        val stream1 = TurnStream(bigRevert, bigTurn, "flow-1", 42)
        val stream2 = TurnStream(bigRevert, bigTurn, "flow-2", 43)
        val streamKey = "${keys.prefix}:stream:${agent.value}:${bigRevert.value}:${bigTurn.value}:${stream1.flowId}"
        val wakeupChannel = "$streamKey:wakeup"
        val lease1 = TurnLeaseId("lease-stream-1")
        val lease2 = TurnLeaseId("lease-stream-2")

        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                suspend fun scriptCalls(section: String): Long =
                    Regex("""(?m)^cmdstat_${Regex.escape(section)}:calls=(\d+)""")
                        .find(commands.info("commandstats").awaitRedisCancellable())?.groupValues?.get(1)?.toLong() ?: 0L

                RedisTurnStore(
                    client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = leaseTtlMs, nowMs = now::get,
                ).use { store ->
                    try {
                        val started = store.startTurn(agent, lease1)
                        assertEquals(leaseTtlMs, started.ttlMs)
                        val active1 = TurnState.Active(lease1, bigTurn, TurnPhase.RequestLlm(stream1))
                        assertTrue(store.transitionTurnState(agent, TurnState.Active(lease1), active1))
                        // Existing Redis TurnState JSON encoding preserved untouched.
                        assertEquals(active1, store.getTurnState(agent))

                        // Missing stream log returns GapOrConflict before any write.
                        val missing = assertIs<RedisTurnStreamAppendResult.GapOrConflict>(
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                0uL, listOf("""{"type":"part_started","partIndex":0}"""), 60_000L,
                            ),
                        )
                        assertEquals("stream_not_retained", missing.reason)

                        // Initialize header entry 1-0.
                        commands.xadd(streamKey, XAddArgs().id("1-0"), mapOf("header" to "1")).awaitRedisCancellable()
                        commands.pexpire(streamKey, 60_000L).awaitRedisCancellable()

                        // Warm script cache on first batch of 3 frames.
                        val batch1 = listOf("frame-0", "frame-1", "frame-2")
                        assertEquals(
                            RedisTurnStreamAppendResult.Appended(3uL),
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                0uL, batch1, 60_000L,
                            ),
                        )
                        assertEquals(4L, commands.xlen(streamKey).awaitRedisCancellable())

                        // Second multi-frame batch executes in exactly 1 warm EVALSHA RTT (0 EVAL).
                        val batch2 = listOf("frame-3", "frame-4")
                        val evalBefore = scriptCalls("eval")
                        val evalshaBefore = scriptCalls("evalsha")
                        assertEquals(
                            RedisTurnStreamAppendResult.Appended(5uL),
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                3uL, batch2, 60_000L,
                            ),
                        )
                        assertEquals(0L, scriptCalls("eval") - evalBefore)
                        assertEquals(1L, scriptCalls("evalsha") - evalshaBefore)
                        assertEquals(6L, commands.xlen(streamKey).awaitRedisCancellable())

                        // Exact duplicate batch is idempotent without adding entries.
                        assertEquals(
                            RedisTurnStreamAppendResult.DuplicateIdempotent(5uL),
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                3uL, batch2, 60_000L,
                            ),
                        )
                        assertEquals(6L, commands.xlen(streamKey).awaitRedisCancellable())

                        // Pre-validation rejects partial overlap, payload mismatch, offset gap, and overflow with 0 partial writes.
                        val partial = assertIs<RedisTurnStreamAppendResult.GapOrConflict>(
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                4uL, listOf("frame-4", "frame-5"), 60_000L,
                            ),
                        )
                        assertEquals("partial_overlap", partial.reason)
                        val mismatch = assertIs<RedisTurnStreamAppendResult.GapOrConflict>(
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                3uL, listOf("frame-3", "DIFFERENT"), 60_000L,
                            ),
                        )
                        assertEquals("payload_mismatch", mismatch.reason)
                        val gap = assertIs<RedisTurnStreamAppendResult.GapOrConflict>(
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                6uL, listOf("frame-6"), 60_000L,
                            ),
                        )
                        assertEquals("offset_gap", gap.reason)
                        val overflow = assertIs<RedisTurnStreamAppendResult.GapOrConflict>(
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                ULong.MAX_VALUE, listOf("overflow"), 60_000L,
                            ),
                        )
                        assertEquals("offset_overflow", overflow.reason)
                        assertEquals(6L, commands.xlen(streamKey).awaitRedisCancellable())

                        // renewTurnStream extends TTL in 1 Lua RTT and rejects wrong flowId / wrong lease.
                        commands.pexpire(streamKey, 200L).awaitRedisCancellable()
                        assertTrue(store.renewTurnStream(agent, lease1, stream1.flowId, streamKey, 60_000L))
                        assertTrue(commands.pttl(streamKey).awaitRedisCancellable() > 1_000L)
                        assertFalse(store.renewTurnStream(agent, lease1, "wrong-flow", streamKey, 60_000L))
                        assertFalse(store.renewTurnStream(agent, lease2, stream1.flowId, streamKey, 60_000L))

                        // Flow switch fences old flowId immediately.
                        val active2 = active1.copy(phase = TurnPhase.RequestLlm(stream2))
                        assertTrue(store.transitionTurnState(agent, active1, active2))
                        assertEquals(
                            RedisTurnStreamAppendResult.FencedRejected,
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                5uL, listOf("stale-flow"), 60_000L,
                            ),
                        )
                        assertFalse(store.renewTurnStream(agent, lease1, stream1.flowId, streamKey, 60_000L))

                        // Switch back to stream1, then verify signalCancel and expiry both return FencedRejected.
                        assertTrue(store.transitionTurnState(agent, active2, active1))
                        assertEquals(StopResult.Requested, store.signalCancel(agent, lease1))
                        assertEquals(
                            RedisTurnStreamAppendResult.FencedRejected,
                            store.appendTurnStreamBatch(
                                agent, lease1, stream1.flowId, streamKey, wakeupChannel,
                                5uL, listOf("after-cancel"), 60_000L,
                            ),
                        )
                        assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, lease1, stopSettled = true))

                        // Replacement lease fences zombie closeTurnStream and appendTurnStreamBatch.
                        store.startTurn(agent, lease2)
                        assertFalse(store.closeTurnStream(agent, lease1, stream1.flowId, streamKey, wakeupChannel))
                        assertTrue(store.closeTurnStream(agent, lease2, stream1.flowId, streamKey, wakeupChannel))
                        now.addAndGet(leaseTtlMs)
                        assertEquals(
                            RedisTurnStreamAppendResult.FencedRejected,
                            store.appendTurnStreamBatch(
                                agent, lease2, stream1.flowId, streamKey, wakeupChannel,
                                5uL, listOf("after-expiry"), 60_000L,
                            ),
                        )
                    } finally {
                        commands.del(
                            streamKey,
                            keys.turnKey(agent),
                            keys.watchdogKey,
                            keys.watchdogStatesKey,
                            keys.watchdogClaimsKey,
                        ).awaitRedisCancellable()
                    }
                }
            }
        }
    }

    test("enqueueControl notAfterMs fence enforces Redis TIME boundary without mutating state on WindowExpired") {
        val keys = uniqueKeys()
        val now = AtomicLong(2_000_000L)
        val agent = AgentId(260)
        val cmdExpired = TurnControl.Resume("window-expired", RevertClock(1))
        val cmdBoundary = TurnControl.Resume("window-exact", RevertClock(1))

        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, nowMs = now::get).use { store ->
                    assertEquals(2_000_000L, store.currentTimeMs())
                    // Late packet (now > notAfterMs) returns WindowExpired with zero Redis side effects.
                    assertEquals(
                        ControlAdmission.WindowExpired,
                        store.enqueueControl(agent, cmdExpired, ControlDeduplicationScope.System, notAfterMs = 1_999_999L),
                    )
                    assertFalse(store.hasAdmissionRecord(agent, ControlDeduplicationScope.System, cmdExpired.commandId))
                    assertEquals(ControlsSnapshot(0L, emptyList()), store.listControlsWithVersion(agent))
                    assertEquals(0L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())

                    // Exact boundary (now == notAfterMs) is admitted.
                    assertEquals(
                        ControlAdmission.Accepted,
                        store.enqueueControl(agent, cmdBoundary, ControlDeduplicationScope.System, notAfterMs = 2_000_000L),
                    )
                    assertTrue(store.hasAdmissionRecord(agent, ControlDeduplicationScope.System, cmdBoundary.commandId))
                    assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())

                    // Once admitted inside window, a later retry past notAfterMs still sees AlreadyAccepted (dedup wins first).
                    now.set(2_005_000L)
                    assertEquals(
                        ControlAdmission.AlreadyAccepted,
                        store.enqueueControl(agent, cmdBoundary, ControlDeduplicationScope.System, notAfterMs = 2_000_000L),
                    )
                    assertEquals(
                        ControlAdmission.PayloadConflict,
                        store.enqueueControl(
                            agent,
                            cmdBoundary.copy(targetEpoch = RevertClock(2)),
                            ControlDeduplicationScope.System,
                            notAfterMs = 2_000_000L,
                        ),
                    )
                    assertEquals(1L, commands.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                }
                // Verify real Redis TIME sampling works when nowMs override is omitted.
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { liveStore ->
                    val redisNow = liveStore.currentTimeMs()
                    assertTrue(redisNow > 1_000_000_000_000L, "Expected real Redis epoch ms, got $redisNow")
                }
            }
        }
    }

    test("peekHeadEntry isolates corrupted JSON and ackControl removes exact rawToken despite concurrent tail enqueues") {
        val keys = uniqueKeys()
        val agent = AgentId(261)
        val lease = TurnLeaseId("peek-ack-owner")
        val syntaxBad = "{not-valid-json"
        val schemaBad = """{"type":"builtin_await_event","commandId":"wait:777","await_id":"777","missing_fields":true}"""
        val firstValid = TurnControl.Steer("first-valid", RevertClock(1), listOf(StableUserMessage(listOf(ContentItem.InputText("a")))))
        val tailValid = TurnControl.Steer("tail-valid", RevertClock(1), listOf(StableUserMessage(listOf(ContentItem.InputText("b")))))
        val resumeTail = TurnControl.Resume("resume-tail", RevertClock(1))

        redis().openClient().use { client ->
            client.connectStrings().let { connection ->
                val commands = connection.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    store.startTurn(agent, lease)
                    commands.rpush(keys.controlsKey(agent), syntaxBad, schemaBad).awaitRedisCancellable()
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, firstValid))
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, resumeTail))

                    // listRawControlsWithVersion returns all entries without throwing on corrupted JSON.
                    val rawSnapshot = store.listRawControlsWithVersion(agent)
                    assertEquals(4, rawSnapshot.entries.size)
                    val firstBad = assertIs<QueuedControlEntry.Corrupted>(rawSnapshot.entries[0])
                    assertEquals(syntaxBad, firstBad.rawToken)
                    assertNull(firstBad.commandId)
                    assertNull(firstBad.awaitId)
                    val secondBad = assertIs<QueuedControlEntry.Corrupted>(rawSnapshot.entries[1])
                    assertEquals(schemaBad, secondBad.rawToken)
                    assertEquals("wait:777", secondBad.commandId)
                    assertEquals(AwaitId(777L), secondBad.awaitId)

                    // ResumeBehindSteers stops cleanly at unparseable JSON head instead of crashing.
                    assertNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers))

                    // Peek corrupted head, verify wrong expectedVersion fails, then remove with exact expectedVersion.
                    val peekBad1 = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.Head))
                    assertEquals(syntaxBad, assertIs<QueuedControlEntry.Corrupted>(peekBad1.entry).rawToken)
                    assertFalse(store.ackControl(agent, lease, syntaxBad, expectedVersion = peekBad1.version + 99))
                    assertTrue(store.ackControl(agent, lease, syntaxBad, expectedVersion = peekBad1.version))

                    // Peek second corrupted entry and evict it via ackControl(expectedVersion = null).
                    val peekBad2 = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.Head))
                    assertEquals(schemaBad, assertIs<QueuedControlEntry.Corrupted>(peekBad2.entry).rawToken)
                    assertTrue(store.ackControl(agent, lease, schemaBad, expectedVersion = null))

                    // Peek firstValid, concurrently append tailValid (bumping version), then ackControl(expectedVersion = null)
                    // still removes ONLY firstValid while preserving resumeTail and tailValid in exact order.
                    val peekValid = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.Head))
                    val validEntry = assertIs<QueuedControlEntry.Valid>(peekValid.entry)
                    assertEquals(firstValid, validEntry.control)
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, tailValid))
                    assertFalse(
                        store.ackControl(agent, lease, validEntry.rawToken, expectedVersion = peekValid.version),
                        "expectedVersion must reject stale version after concurrent tail enqueue",
                    )
                    assertTrue(
                        store.ackControl(agent, lease, validEntry.rawToken, expectedVersion = null),
                        "expectedVersion=null must remove the exact peeked rawToken despite tail enqueue",
                    )
                    assertFalse(store.ackControl(agent, lease, validEntry.rawToken, expectedVersion = null))
                    assertEquals(listOf(resumeTail, tailValid), store.listControlsWithVersion(agent).commands)

                    // Cancelling lease still permits ackControl for an already-settled item and allowCancellingForFailTurn=true peek.
                    val failCmd = TurnControl.FailTurn("fail-cancel", RevertClock(1), "stopped")
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, failCmd, ControlDeduplicationScope.System))
                    assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
                    assertFailsWith<TurnCancellingException> {
                        store.peekHeadEntry(agent, lease, allowCancellingForFailTurn = false)
                    }
                    val peekFail = assertNotNull(store.peekHeadEntry(agent, lease, allowCancellingForFailTurn = true))
                    val failEntry = assertIs<QueuedControlEntry.Valid>(peekFail.entry)
                    assertEquals(failCmd, failEntry.control)
                    assertTrue(store.ackControl(agent, lease, failEntry.rawToken))
                    assertFailsWith<TurnInvalidException> {
                        store.ackControl(agent, TurnLeaseId("wrong-lease"), failEntry.rawToken)
                    }
                    assertFailsWith<TurnCancellingException> {
                        store.releaseAndWake(agent, lease, stopSettled = false)
                    }
                    assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, lease, stopSettled = true))
                }
            }
        }
    }

    test("BuiltinAwaitEvent preserves large Int64 AwaitId through Redis Lua, ResumeBehindSteers, and pruneControls") {
        val keys = uniqueKeys()
        val agent = AgentId(262)
        val lease = TurnLeaseId("await-int64-owner")
        val bigEpoch = RevertClock(9_007_199_254_740_993L)
        val nextEpoch = RevertClock(9_007_199_254_740_994L)
        val bigAwaitId = AwaitId(9_007_199_254_740_997L)
        val maxAwaitId = AwaitId(Long.MAX_VALUE)

        val awaitBig = TurnControl.BuiltinAwaitEvent(
            commandId = "wait:${bigAwaitId.value}",
            targetEpoch = bigEpoch,
            awaitId = bigAwaitId,
            callId = "call-big",
            outcome = EventOutcome.Occurred(
                eventId = "agent:9:completed:0",
                occurredAt = Instant.fromEpochSeconds(1_700_000_000L),
                payloadJson = """{"outcome":"success"}""",
                ownerAgentId = agent,
            ),
        )
        val awaitMax = TurnControl.BuiltinAwaitEvent(
            commandId = "wait:${maxAwaitId.value}",
            targetEpoch = nextEpoch,
            awaitId = maxAwaitId,
            callId = "call-max",
            outcome = EventOutcome.TimedOut(
                eventId = "await:${maxAwaitId.value}:timeout",
                occurredAt = Instant.fromEpochSeconds(1_700_000_060L),
            ),
        )
        val leadingSteer = TurnControl.Steer(
            commandId = "lead-steer",
            targetEpoch = nextEpoch,
            events = listOf(StableUserMessage(listOf(ContentItem.InputText("hi")))),
        )
        val trailingResume = TurnControl.Resume("bypass-resume", targetEpoch = nextEpoch)

        redis().openClient().use { client ->
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, leadingSteer))
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, awaitBig, ControlDeduplicationScope.System))
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, awaitMax, ControlDeduplicationScope.System))
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, trailingResume))

                // Exact Int64 round-trip via listControlsWithVersion.
                assertEquals(
                    listOf(leadingSteer, awaitBig, awaitMax, trailingResume),
                    store.listControlsWithVersion(agent).commands,
                )

                // ToolPending ResumeBehindSteers bypasses [Steer, BuiltinAwaitEvent, BuiltinAwaitEvent] without reordering.
                store.startTurn(agent, lease)
                val peekBypass = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers))
                val bypassEntry = assertIs<QueuedControlEntry.Valid>(peekBypass.entry)
                assertEquals(trailingResume, bypassEntry.control)
                assertEquals(3, bypassEntry.index)
                assertTrue(store.ackControl(agent, lease, bypassEntry.rawToken))
                assertEquals(listOf(leadingSteer, awaitBig, awaitMax), store.listControlsWithVersion(agent).commands)

                // Exact 64-bit pruneControls removes bigEpoch (2^53 + 1) while retaining nextEpoch (2^53 + 2).
                assertEquals(listOf(awaitBig), store.pruneControls(agent, bigEpoch))
                assertEquals(listOf(leadingSteer, awaitMax), store.listControlsWithVersion(agent).commands)

                // Peek and ACK the Long.MAX_VALUE BuiltinAwaitEvent losslessly.
                val headSteer = assertNotNull(store.peekHeadEntry(agent, lease))
                assertTrue(store.ackControl(agent, lease, headSteer.entry.rawToken))
                val headMax = assertNotNull(store.peekHeadEntry(agent, lease))
                val maxEntry = assertIs<QueuedControlEntry.Valid>(headMax.entry)
                assertEquals(awaitMax, maxEntry.control)
                assertEquals(Long.MAX_VALUE, (maxEntry.control as TurnControl.BuiltinAwaitEvent).awaitId.value)
                assertTrue(store.ackControl(agent, lease, maxEntry.rawToken))
                assertTrue(store.finishTurnIfIdle(agent, lease))
            }
        }
    }

    test("Stop recovery repairs missing FailTurn with matching admission and keeps conflicting payload fenced") {
        val keys = uniqueKeys()
        val now = AtomicLong(2_000_000L)
        val agent = AgentId(264)
        redis().openClient().use { client ->
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = 5_000L, nowMs = now::get).use { store ->
                val lease = store.startTurn(agent, TurnLeaseId("lost")).leaseId
                val fail = TurnControl.FailTurn("stop-recovery:lost", RevertClock(1), "cancel")
                val tail = TurnControl.Resume("tail")
                store.enqueueControl(agent, fail, ControlDeduplicationScope.System)
                val head = assertNotNull(store.peekHeadEntry(agent, lease))
                assertTrue(store.ackControl(agent, lease, head.entry.rawToken, head.version))
                store.enqueueControl(agent, tail)
                assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
                now.addAndGet(5_001L)
                val claim = store.claimExpiredWatchdog().single()
                assertFalse(store.wakeWatchdogWorkIfClaimed(claim, fail.copy(message = "other")))
                val before = store.listControlsWithVersion(agent)
                assertEquals(listOf(tail), before.commands)
                assertTrue(store.wakeWatchdogWorkIfClaimed(claim, fail))
                assertFalse(store.wakeWatchdogWorkIfClaimed(claim, fail))
                val after = store.listControlsWithVersion(agent)
                assertEquals(listOf(fail, tail), after.commands)
                assertEquals(before.version + 1, after.version)
                assertEquals(TurnRecoveryStatus(null, null, false), store.inspectTurnRecoveryState(agent))
            }
        }
    }

    test("TurnRecoveryPendingException blocks concurrent startTurn and inspectTurnRecoveryState reflects atomic Redis state") {
        val keys = uniqueKeys()
        val now = AtomicLong(3_000_000L)
        val leaseTtlMs = 5_000L
        val agent = AgentId(263)
        val lease1 = TurnLeaseId("expired-lease")

        redis().openClient().use { client ->
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = leaseTtlMs, nowMs = now::get).use { store ->
                assertEquals(
                    TurnRecoveryStatus(liveTurn = null, retainedState = null, hasActiveClaim = false),
                    store.inspectTurnRecoveryState(agent),
                )
                store.startTurn(agent, lease1)
                val bound = TurnState.Active(lease1, TurnClock(11), TurnPhase.RequestLlm())
                assertTrue(store.transitionTurnState(agent, TurnState.Active(lease1), bound))
                assertEquals(
                    TurnRecoveryStatus(liveTurn = bound, retainedState = bound, hasActiveClaim = false),
                    store.inspectTurnRecoveryState(agent),
                )

                // Lease expires: liveTurn becomes null, retainedState stays until Watchdog resolves.
                now.addAndGet(leaseTtlMs)
                assertEquals(
                    TurnRecoveryStatus(liveTurn = null, retainedState = bound, hasActiveClaim = false),
                    store.inspectTurnRecoveryState(agent),
                )
                assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("too-early")) }

                val claimed = store.claimExpiredWatchdog().single()
                assertEquals(
                    TurnRecoveryStatus(liveTurn = null, retainedState = bound, hasActiveClaim = true),
                    store.inspectTurnRecoveryState(agent),
                )
                assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("still-claimed")) }

                // Watchdog resolves empty queue via removeWatchdogIfClaimed -> startTurn immediately unblocks.
                assertTrue(store.removeWatchdogIfClaimed(claimed))
                assertEquals(
                    TurnRecoveryStatus(liveTurn = null, retainedState = null, hasActiveClaim = false),
                    store.inspectTurnRecoveryState(agent),
                )
                val lease2 = store.startTurn(agent, TurnLeaseId("after-recovery")).leaseId
                assertEquals(TurnState.Active(lease2), store.getTurnState(agent))
                assertTrue(store.finishTurnIfIdle(agent, lease2))
            }
        }
    }
}

private inline fun assertStoredDecodeFailure(agentId: AgentId, key: String, block: () -> Unit) {
    val failure = assertFailsWith<IllegalStateException>(block = block)
    assertTrue("agentId=${agentId.value}" in failure.message.orEmpty(), failure.message)
    assertTrue(key in failure.message.orEmpty(), failure.message)
    assertNotNull(failure.cause)
}
