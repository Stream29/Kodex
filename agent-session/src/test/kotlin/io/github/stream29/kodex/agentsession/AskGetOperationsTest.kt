package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private inline fun <reified T> unusedAskGetPort(): T = Proxy.newProxyInstance(
    T::class.java.classLoader, arrayOf(T::class.java),
) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as T

private fun askGetQuestion(id: String): RequestUserInputArgs =
    RequestUserInputArgs(listOf(RequestUserInputQuestion(id, "Header $id", "Question $id?")))

private fun askGetAnswer(epoch: RevertClock?, answeredAt: Instant, value: String = "yes"): AskUserAnswer =
    AskUserAnswer(
        response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf(value)))),
        answeredAt = answeredAt,
        resolvedEpoch = epoch,
    )

val askGetOperationsTest by testSuite {
    test("readAskUserAtCurrentEpoch enforces live caller, admission, and permissions and reads via readAskUserAt without getLastCommitsIn") {
        val root = AgentId(1)
        val child = AgentId(2)
        val sibling = AgentId(3)
        val grandchild = AgentId(4)
        val missing = AgentId(99)
        val snapshotGone = AgentId(100)
        val records = mapOf(
            root to StoredAgent(root, root, null),
            child to StoredAgent(child, root, root),
            sibling to StoredAgent(sibling, root, root),
            grandchild to StoredAgent(grandchild, root, child),
            snapshotGone to StoredAgent(snapshotGone, root, root),
        )
        val headByAgent = mapOf(
            root to TimelineHead(RevertClock(2), 11L),
            child to TimelineHead(RevertClock(5), 22L),
            grandchild to TimelineHead(RevertClock(7), 33L),
        )
        val rootAnswered = AskUserEntry(
            AskId(1),
            askGetQuestion("r1"),
            answer = askGetAnswer(RevertClock(2), Instant.fromEpochSeconds(15)),
            createdAt = Instant.fromEpochSeconds(10),
        )
        val childPending = AskUserEntry(AskId(2), askGetQuestion("c2"), createdAt = Instant.fromEpochSeconds(20))
        val grandchildPending = AskUserEntry(AskId(3), askGetQuestion("gc3"), createdAt = Instant.fromEpochSeconds(30))
        val entries = mapOf(
            (root to AskId(1)) to rootAnswered,
            (child to AskId(2)) to childPending,
            (grandchild to AskId(3)) to grandchildPending,
        )

        val events = mutableListOf<String>()
        val sessions = object : SessionApplicationService by unusedAskGetPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? {
                events += "record:${agentId.value}"
                return records[agentId]
            }

            override suspend fun <T> withAgentReadSnapshot(
                agentId: AgentId,
                block: suspend AgentSnapshotReadScope.() -> T,
            ): T? {
                events += "snapshot:${agentId.value}"
                val head = headByAgent[agentId] ?: return null
                // Deliberately do not override getLastCommitsIn: unusedAskGetPort fails if full-snapshot reads are invoked.
                val storage = object : KodexAgentStorage by unusedAskGetPort<KodexAgentStorage>() {
                    override suspend fun currentHead(): TimelineHead = head
                    override suspend fun readAskUserAt(askId: AskId, head: TimelineHead): AskUserEntry? {
                        events += "readAskUserAt:${agentId.value}:${askId.value}:${head.revertClock.value}:${head.headIndex}"
                        return entries[agentId to askId]
                    }
                }
                return object : AgentSnapshotReadScope by unusedAskGetPort<AgentSnapshotReadScope>() {
                    override val storage: KodexAgentStorage = storage
                }.block()
            }
        }
        var currentCaller: AuthenticatedCaller? = AuthenticatedCaller(root, "inv-root")
        val asks = AskOperations(
            sessions = sessions,
            headBus = unusedAskGetPort(),
            invocations = InvocationVerifierPort { id, invocationId ->
                events += "live:${id.value}:$invocationId"
                true
            },
            callerContext = CallerContextPort { currentCaller },
            checkAdmission = { events += "admission" },
        )

        // Direct parent reads direct child's pending ask -> exact call order and single-entry read.
        assertEquals(childPending to RevertClock(5), asks.readAskUserAtCurrentEpoch(child, AskId(2)))
        assertEquals(
            listOf(
                "live:1:inv-root",
                "admission",
                "record:1",
                "admission",
                "record:2",
                "snapshot:2",
                "readAskUserAt:2:2:5:22",
            ),
            events,
        )

        // Existing Agent with absent/withdrawn ask returns null (not AgentNotFound).
        assertNull(asks.readAskUserAtCurrentEpoch(child, AskId(999)))

        // Own answered ask succeeds.
        assertEquals(rootAnswered to RevertClock(2), asks.readAskUserAtCurrentEpoch(root, AskId(1)))

        // User caller can read root, child, and grandchild by full address.
        currentCaller = null
        assertEquals(rootAnswered to RevertClock(2), asks.readAskUserAtCurrentEpoch(root, AskId(1)))
        assertEquals(childPending to RevertClock(5), asks.readAskUserAtCurrentEpoch(child, AskId(2)))
        assertEquals(grandchildPending to RevertClock(7), asks.readAskUserAtCurrentEpoch(grandchild, AskId(3)))

        // Missing Agent throws AgentNotFound (both missing record and snapshot disappearing before read).
        assertFailsWith<AgentNotFound> { asks.readAskUserAtCurrentEpoch(missing, AskId(1)) }
        assertFailsWith<AgentNotFound> { asks.readAskUserAtCurrentEpoch(snapshotGone, AskId(1)) }

        // Unauthorized Agent callers are rejected with FORBIDDEN before opening a snapshot.
        events.clear()
        val forbiddenPairs = listOf(
            AuthenticatedCaller(root, "inv-root") to grandchild,
            AuthenticatedCaller(sibling, "inv-sibling") to child,
            AuthenticatedCaller(child, "inv-child") to root,
            AuthenticatedCaller(grandchild, "inv-gc") to root,
        )
        for ((caller, target) in forbiddenPairs) {
            currentCaller = caller
            val rejection = assertFailsWith<AgentOperationRejected> {
                asks.readAskUserAtCurrentEpoch(target, AskId(1))
            }
            assertEquals(BusinessErrorCode.FORBIDDEN, rejection.code)
        }
        assertEquals(0, events.count { it.startsWith("snapshot:") || it.startsWith("readAskUserAt:") })

        // Dead invocation is rejected with AgentNotActive before admission or storage.
        val deadAsks = AskOperations(
            sessions = unusedAskGetPort(),
            headBus = unusedAskGetPort(),
            invocations = InvocationVerifierPort { _, _ -> false },
            callerContext = CallerContextPort { AuthenticatedCaller(root, "stale-inv") },
            checkAdmission = { error("Must reject dead invocation before admission") },
        )
        assertFailsWith<AgentNotActive> { deadAsks.readAskUserAtCurrentEpoch(root, AskId(1)) }

        // Admission failure rejects before storage.
        val blockedAsks = AskOperations(
            sessions = unusedAskGetPort(),
            headBus = unusedAskGetPort(),
            invocations = InvocationVerifierPort { _, _ -> true },
            callerContext = CallerContextPort { AuthenticatedCaller(root, "inv-root") },
            checkAdmission = { throw IllegalStateException("admission blocked") },
        )
        assertEquals(
            "admission blocked",
            assertFailsWith<IllegalStateException> { blockedAsks.readAskUserAtCurrentEpoch(root, AskId(1)) }.message,
        )

        // RevertClockMismatchException from readAskUserAt maps to REVERT_CLOCK_MISMATCH.
        val mismatchSessions = object : SessionApplicationService by unusedAskGetPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = records[agentId]
            override suspend fun <T> withAgentReadSnapshot(
                agentId: AgentId,
                block: suspend AgentSnapshotReadScope.() -> T,
            ): T {
                val storage = object : KodexAgentStorage by unusedAskGetPort<KodexAgentStorage>() {
                    override suspend fun currentHead(): TimelineHead = TimelineHead(RevertClock(2), 5L)
                    override suspend fun readAskUserAt(askId: AskId, head: TimelineHead): AskUserEntry? {
                        throw RevertClockMismatchException(head.revertClock, RevertClock(3))
                    }
                }
                return object : AgentSnapshotReadScope by unusedAskGetPort<AgentSnapshotReadScope>() {
                    override val storage: KodexAgentStorage = storage
                }.block()
            }
        }
        val mismatchAsks = AskOperations(mismatchSessions, unusedAskGetPort(), InvocationVerifierPort { _, _ -> true })
        val mismatch = assertFailsWith<AgentOperationRejected> { mismatchAsks.readAskUserAtCurrentEpoch(root, AskId(1)) }
        assertEquals(BusinessErrorCode.REVERT_CLOCK_MISMATCH, mismatch.code)
    }

    test("awaitAskUserAnswer uses readAskUserAt exclusively and preserves immediate answer, wait, withdrawal, epoch mismatch, and forbidden") {
        val root = AgentId(1)
        val child = AgentId(2)
        val askId = AskId(7)
        val epoch = RevertClock(3)
        val createdAt = Instant.fromEpochSeconds(100)
        val answeredAt = Instant.fromEpochSeconds(150)
        val pendingEntry = AskUserEntry(askId, askGetQuestion("q"), createdAt = createdAt)
        val answeredEntry = pendingEntry.copy(answer = askGetAnswer(epoch, answeredAt, "done"))

        var currentHead = TimelineHead(epoch, 10L)
        var currentEntry: AskUserEntry? = pendingEntry
        var readCalls = 0
        val subscribed = CompletableDeferred<Unit>()
        val readAfterSubscribe = CompletableDeferred<Unit>()
        val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

        val sessions = object : SessionApplicationService by unusedAskGetPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = when (agentId) {
                root -> StoredAgent(root, root, null)
                child -> StoredAgent(child, root, root)
                else -> null
            }

            override suspend fun <T> withAgentReadSnapshot(
                agentId: AgentId,
                block: suspend AgentSnapshotReadScope.() -> T,
            ): T {
                // Deliberately do not override getLastCommitsIn.
                val storage = object : KodexAgentStorage by unusedAskGetPort<KodexAgentStorage>() {
                    override suspend fun currentHead(): TimelineHead = currentHead
                    override suspend fun readAskUserAt(askId: AskId, head: TimelineHead): AskUserEntry? {
                        assertEquals(currentHead, head)
                        readCalls++
                        if (subscribed.isCompleted) readAfterSubscribe.complete(Unit)
                        return currentEntry?.takeIf { it.askId == askId }
                    }
                }
                return object : AgentSnapshotReadScope by unusedAskGetPort<AgentSnapshotReadScope>() {
                    override val storage: KodexAgentStorage = storage
                }.block()
            }
        }
        val bus = object : TimelineHeadBus by unusedAskGetPort<TimelineHeadBus>() {
            override fun headInvalidations(agentId: AgentId): Flow<Unit> = flow {
                subscribed.complete(Unit)
                emit(Unit)
                invalidations.collect { emit(Unit) }
            }
        }
        var caller: AuthenticatedCaller? = null
        val asks = AskOperations(
            sessions = sessions,
            headBus = bus,
            invocations = InvocationVerifierPort { _, _ -> true },
            callerContext = CallerContextPort { caller },
        )

        // 1) Pending ask waits and returns when answered.
        coroutineScope {
            val deferred = async { asks.awaitAskUserAnswer(root, askId, epoch, reconcileInterval = Duration.INFINITE) }
            withTimeout(5.seconds) { readAfterSubscribe.await() }
            currentHead = TimelineHead(epoch, 11L)
            currentEntry = answeredEntry
            invalidations.tryEmit(Unit)
            assertEquals(answeredEntry, withTimeout(5.seconds) { deferred.await() })
        }
        assertEquals(3, readCalls)

        // 2) Already answered ask returns immediately without blocking for another invalidation.
        readCalls = 0
        assertEquals(answeredEntry, asks.awaitAskUserAnswer(root, askId, epoch, reconcileInterval = Duration.INFINITE))
        assertEquals(2, readCalls)

        // 3) Initial epoch mismatch or missing entry throws ASK_UNAVAILABLE before subscribing.
        val initialEpochMismatch = assertFailsWith<AgentOperationRejected> {
            asks.awaitAskUserAnswer(root, askId, RevertClock(epoch.value + 1), reconcileInterval = Duration.INFINITE)
        }
        assertEquals(BusinessErrorCode.ASK_UNAVAILABLE, initialEpochMismatch.code)

        currentEntry = null
        val initialMissing = assertFailsWith<AgentOperationRejected> {
            asks.awaitAskUserAnswer(root, askId, epoch, reconcileInterval = Duration.INFINITE)
        }
        assertEquals(BusinessErrorCode.ASK_UNAVAILABLE, initialMissing.code)

        // 4) Withdrawal during wait throws ASK_UNAVAILABLE on re-read.
        val withdrawReRead = CompletableDeferred<Unit>()
        val withdrawBus = object : TimelineHeadBus by unusedAskGetPort<TimelineHeadBus>() {
            override fun headInvalidations(agentId: AgentId): Flow<Unit> = flow {
                emit(Unit)
                withdrawReRead.await()
                emit(Unit)
            }
        }
        val withdrawAsks = AskOperations(sessions, withdrawBus, InvocationVerifierPort { _, _ -> true })
        currentEntry = pendingEntry
        coroutineScope {
            val waiting = async {
                assertFailsWith<AgentOperationRejected> {
                    withdrawAsks.awaitAskUserAnswer(root, askId, epoch, reconcileInterval = Duration.INFINITE)
                }
            }
            currentEntry = null
            withdrawReRead.complete(Unit)
            assertEquals(BusinessErrorCode.ASK_UNAVAILABLE, withTimeout(5.seconds) { waiting.await() }.code)
        }

        // 5) Epoch change during wait throws ASK_UNAVAILABLE on re-read.
        val epochReRead = CompletableDeferred<Unit>()
        val epochBus = object : TimelineHeadBus by unusedAskGetPort<TimelineHeadBus>() {
            override fun headInvalidations(agentId: AgentId): Flow<Unit> = flow {
                emit(Unit)
                epochReRead.await()
                emit(Unit)
            }
        }
        val epochAsks = AskOperations(sessions, epochBus, InvocationVerifierPort { _, _ -> true })
        currentEntry = pendingEntry
        currentHead = TimelineHead(epoch, 12L)
        coroutineScope {
            val waiting = async {
                assertFailsWith<AgentOperationRejected> {
                    epochAsks.awaitAskUserAnswer(root, askId, epoch, reconcileInterval = Duration.INFINITE)
                }
            }
            currentHead = TimelineHead(RevertClock(epoch.value + 1), 13L)
            epochReRead.complete(Unit)
            assertEquals(BusinessErrorCode.ASK_UNAVAILABLE, withTimeout(5.seconds) { waiting.await() }.code)
        }

        // 6) Unauthorized caller is rejected with FORBIDDEN.
        currentHead = TimelineHead(epoch, 12L)
        currentEntry = pendingEntry
        caller = AuthenticatedCaller(child, "inv-child")
        val forbidden = assertFailsWith<AgentOperationRejected> {
            asks.awaitAskUserAnswer(root, askId, epoch, reconcileInterval = Duration.INFINITE)
        }
        assertEquals(BusinessErrorCode.FORBIDDEN, forbidden.code)
    }

    test("disconnectSynchronousAsk pre-checks via readAskUserAt without getLastCommitsIn and only removes matching pending synchronous asks") {
        val root = AgentId(1)
        val askId = AskId(5)
        val epoch = RevertClock(4)
        val fixedNow = Instant.fromEpochSeconds(500)
        val pendingSync = AskUserEntry(
            askId,
            askGetQuestion("sync"),
            createdAt = Instant.fromEpochSeconds(400),
            deliveryMode = AskUserDeliveryMode.SynchronousCli,
        )
        val answeredSync = pendingSync.copy(answer = askGetAnswer(epoch, Instant.fromEpochSeconds(450)))
        val pendingAsync = pendingSync.copy(deliveryMode = AskUserDeliveryMode.SteerTurn)

        suspend fun runDisconnect(
            head: TimelineHead,
            storedEntry: AskUserEntry?,
            removeResult: Boolean = true,
        ): Triple<List<Pair<AskId, TimelineHead>>, List<Triple<AskId, RevertClock, Instant>>, List<Pair<AgentId, TimelineHead>>> {
            val readCalls = mutableListOf<Pair<AskId, TimelineHead>>()
            val removeCalls = mutableListOf<Triple<AskId, RevertClock, Instant>>()
            val publishedHeads = mutableListOf<Pair<AgentId, TimelineHead>>()
            var currentHead = head
            // Deliberately do not override getLastCommitsIn.
            val storage = object : MutableKodexAgentStorage by unusedAskGetPort<MutableKodexAgentStorage>() {
                override suspend fun currentHead(): TimelineHead = currentHead
                override suspend fun readAskUserAt(askId: AskId, head: TimelineHead): AskUserEntry? {
                    readCalls += askId to head
                    return storedEntry?.takeIf { it.askId == askId }
                }

                override suspend fun removePendingAskUser(
                    askId: AskId,
                    expectedRevertClock: RevertClock,
                    timestamp: Instant,
                ): Boolean {
                    removeCalls += Triple(askId, expectedRevertClock, timestamp)
                    if (removeResult) currentHead = currentHead.copy(headIndex = currentHead.headIndex + 1)
                    return removeResult
                }
            }
            val sessions = object : SessionApplicationService by unusedAskGetPort<SessionApplicationService>() {
                override suspend fun getAgentStorage(agentId: AgentId): MutableKodexAgentStorage? =
                    if (agentId == root) storage else null
            }
            val bus = object : TimelineHeadBus by unusedAskGetPort<TimelineHeadBus>() {
                override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
                    publishedHeads += agentId to head
                }
            }
            val asks = AskOperations(
                sessions = sessions,
                headBus = bus,
                invocations = InvocationVerifierPort { _, _ -> error("No caller verification for disconnect") },
                clock = object : Clock {
                    override fun now(): Instant = fixedNow
                },
            )
            asks.disconnectSynchronousAsk(root, askId, epoch)
            return Triple(readCalls, removeCalls, publishedHeads)
        }

        // 1) Matching epoch + SynchronousCli + pending -> reads via readAskUserAt, removes, and publishes head.
        val initialHead = TimelineHead(epoch, 9L)
        val (reads1, removes1, pubs1) = runDisconnect(initialHead, pendingSync, removeResult = true)
        assertEquals(listOf(askId to initialHead), reads1)
        assertEquals(listOf(Triple(askId, epoch, fixedNow)), removes1)
        assertEquals(listOf(root to TimelineHead(epoch, 10L)), pubs1)

        // 2) Raced removal returning false -> does not publish head.
        val (reads2, removes2, pubs2) = runDisconnect(initialHead, pendingSync, removeResult = false)
        assertEquals(listOf(askId to initialHead), reads2)
        assertEquals(listOf(Triple(askId, epoch, fixedNow)), removes2)
        assertEquals(emptyList(), pubs2)

        // 3) Asynchronous SteerTurn pending ask -> never calls removePendingAskUser.
        val (reads3, removes3, pubs3) = runDisconnect(initialHead, pendingAsync)
        assertEquals(listOf(askId to initialHead), reads3)
        assertEquals(emptyList(), removes3)
        assertEquals(emptyList(), pubs3)

        // 4) Already answered SynchronousCli ask -> never calls removePendingAskUser.
        val (reads4, removes4, pubs4) = runDisconnect(initialHead, answeredSync)
        assertEquals(listOf(askId to initialHead), reads4)
        assertEquals(emptyList(), removes4)
        assertEquals(emptyList(), pubs4)

        // 5) Absent/already-withdrawn ask -> never calls removePendingAskUser.
        val (reads5, removes5, pubs5) = runDisconnect(initialHead, null)
        assertEquals(listOf(askId to initialHead), reads5)
        assertEquals(emptyList(), removes5)
        assertEquals(emptyList(), pubs5)

        // 6) Different epoch -> short-circuits before readAskUserAt and removePendingAskUser.
        val (reads6, removes6, pubs6) = runDisconnect(TimelineHead(RevertClock(epoch.value + 1), 9L), pendingSync)
        assertEquals(emptyList(), reads6)
        assertEquals(emptyList(), removes6)
        assertEquals(emptyList(), pubs6)
    }
}
