@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.scheduler.inmemory

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.testing.SchedulerContractFixture
import io.github.stream29.kodex.scheduler.testing.SchedulerContractTest
import io.github.stream29.kodex.scheduler.testing.SchedulerEngineContractTest
import io.github.stream29.kodex.scheduler.testing.SchedulerEngineFixture
import io.github.stream29.kodex.scheduler.testing.ref
import io.github.stream29.kodex.scheduler.testing.stringJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val initialTime = Instant.parse("2026-01-01T00:00:00Z")
private val options = EngineOptions(capacity = 1, lease = 1.seconds, heartbeat = 250.milliseconds, rescan = 10.milliseconds)

private open class MemoryFixture(protected val store: InMemoryScheduler) : SchedulerContractFixture {
    override suspend fun <R> jobs(block: JobScheduler.() -> R): R = store.withJobs(block)

    override suspend fun <R> admin(block: JobAdministration.() -> R): R = store.withJobAdministration(block)

    override suspend fun <R> deadLetters(block: JobDeadLetters.() -> R): R = store.withDeadLetters(block)
}

val inMemorySchedulerContractTest by testSuite(compartment = { TestCompartment.RealTime }) {
    object : SchedulerContractTest() {
        override suspend fun withScheduler(block: suspend SchedulerContractFixture.() -> Unit) =
            MemoryFixture(inMemoryScheduler(initialTime)).block()
    }.register(this)

    object : SchedulerEngineContractTest() {
        override suspend fun withSchedulerEngine(
            definitions: List<JobDefinition<String>>,
            prepare: suspend (Firing<String>) -> Unit,
            block: suspend SchedulerEngineFixture.() -> Unit,
        ) {
            runTest {
                val store = inMemoryScheduler(initialTime)
                val engine = store.engine(options) {
                    for (def in definitions) {
                        bind(def) { firing ->
                            prepare(firing)
                            InMemoryEffect { }
                        }
                    }
                }
                val worker = launch { engine.run() }
                try {
                    val fixture = object : MemoryFixture(store), SchedulerEngineFixture {
                        override suspend fun elapse(duration: Duration) {
                            store.advanceBy(duration)
                            testScheduler.runCurrent()
                        }
                    }
                    fixture.block()
                } finally {
                    worker.cancelAndJoin()
                }
            }
        }
    }.register(this)
}

val inMemorySchedulerVirtualTimeTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("a self-cancelled effect rolls back and retry cannot run before the logical due") {
        runTest {
            val store = inMemoryScheduler(initialTime)
            val job = stringJob("memory.rewind")
            val related = stringJob("memory.effect")
            val ref = job.ref("job")
            val firings = mutableListOf<Firing<String>>()
            val failFirst = CompletableDeferred<Unit>()
            val worker = launch {
                store.engine(options) {
                    bind(job) { firing ->
                        firings += firing
                        if (firings.size == 1) {
                            failFirst.await()
                            InMemoryEffect { now ->
                                assertIs<Mutation.Written>(upsert(related, "partial", ScheduleSpec.OneShot(now), Guard.Missing))
                                throw CancellationException("abort effect, not the worker")
                            }
                        } else InMemoryEffect { }
                    }
                }.run()
            }
            try {
                store.withJobs { upsert(job, "job", ScheduleSpec.OneShot(now), Guard.Missing) }
                testScheduler.runCurrent()
                assertEquals(1, firings.size)
                store.setTime(initialTime - 1.minutes)
                failFirst.complete(Unit)
                testScheduler.runCurrent()
                val retry = assertNotNull(store.withJobs { inspect(ref) })
                assertEquals(JobStatus.Scheduled, retry.status)
                assertEquals("EFFECT_FAILED", retry.lastError)
                assertNull(store.withJobs { inspect(related.ref("partial")) })

                store.setTime(initialTime - 1.milliseconds)
                testScheduler.runCurrent()
                assertEquals(1, firings.size)
                store.setTime(initialTime)
                testScheduler.runCurrent()
                assertEquals(listOf(firings.first(), firings.first()), firings)
                assertNull(store.withJobs { inspect(ref) })
            } finally {
                worker.cancelAndJoin()
            }
        }
    }

    test("advancing through a heartbeat renews a live claim but advancing to its expiry dead-letters it") {
        runTest {
            val store = inMemoryScheduler(initialTime)
            val def = stringJob("memory.heartbeat", attempts = 1)
            val ref = def.ref("stalled")
            val exited = CompletableDeferred<Unit>()
            val worker = launch {
                store.engine(options) {
                    bind(def) {
                        try {
                            awaitCancellation()
                        } finally {
                            exited.complete(Unit)
                        }
                    }
                }.run()
            }
            try {
                val version = store.withJobs {
                    assertIs<Mutation.Written>(upsert(def, "stalled", ScheduleSpec.OneShot(now), Guard.Missing)).version
                }
                testScheduler.runCurrent()
                assertEquals(JobStatus.Claimed, store.withJobs { inspect(ref) }?.status)
                store.advanceBy(options.heartbeat)
                testScheduler.runCurrent()
                store.advanceBy(options.lease - options.heartbeat)
                testScheduler.runCurrent()
                assertEquals(JobStatus.Claimed, store.withJobs { inspect(ref) }?.status)
                store.advanceBy(options.lease)
                testScheduler.runCurrent()
                assertTrue(exited.isCompleted)
                val dead = store.withDeadLetters { scan(limit = 1) }.single()
                assertEquals(version, dead.id.version)
                assertEquals(1, dead.attempt)
                assertEquals("LEASE_EXPIRED_UNKNOWN", dead.lastError)
            } finally {
                worker.cancelAndJoin()
            }
        }
    }

    test("one slot alternates reclaimed and scheduled work after an engine stops") {
        runTest {
            val store = inMemoryScheduler(initialTime)
            val def = stringJob("memory.fairness")
            store.withJobs {
                upsert(def, "expired-1", ScheduleSpec.OneShot(now), Guard.Missing)
                upsert(def, "expired-2", ScheduleSpec.OneShot(now), Guard.Missing)
            }
            val abandoned = launch {
                store.engine(options.copy(capacity = 2)) { bind(def) { awaitCancellation() } }.run()
            }
            testScheduler.runCurrent()
            assertEquals(JobStatus.Claimed, store.withJobs { inspect(def.ref("expired-1")) }?.status)
            assertEquals(JobStatus.Claimed, store.withJobs { inspect(def.ref("expired-2")) }?.status)
            abandoned.cancelAndJoin()
            store.advanceBy(options.lease)
            store.withJobs { upsert(def, "scheduled", ScheduleSpec.OneShot(now), Guard.Missing) }
            val order = mutableListOf<String>()
            val resumed = launch {
                store.engine(options) {
                    bind(def) { firing ->
                        order += firing.payload
                        InMemoryEffect { }
                    }
                }.run()
            }
            try {
                testScheduler.runCurrent()
                assertEquals(3, order.size)
                assertEquals("scheduled", order[1])
                assertEquals(setOf("expired-1", "expired-2"), setOf(order.first(), order.last()))
            } finally {
                resumed.cancelAndJoin()
            }
        }
    }

    test("scoped job capability cannot escape and a canceled firing cannot settle into its replacement") {
        runTest {
            val store = inMemoryScheduler(initialTime)
            val def = stringJob("memory.scope")
            val ref = def.ref("job")
            val escaped = store.withJobs { this }
            assertFailsWith<IllegalStateException> { escaped.inspect(ref) }
            val effectRan = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val worker = launch {
                store.engine(options) {
                    bind(def) {
                        finish.await()
                        InMemoryEffect { effectRan.complete(Unit) }
                    }
                }.run()
            }
            try {
                val original = store.withJobs {
                    assertIs<Mutation.Written>(upsert(def, "job", ScheduleSpec.OneShot(now), Guard.Missing)).version
                }
                testScheduler.runCurrent()
                val newer = store.withJobs {
                    assertEquals(JobStatus.Claimed, inspect(ref)?.status)
                    assertIs<Mutation.Written>(cancel(ref, original))
                    assertIs<Mutation.Written>(
                        upsert(def, "job", ScheduleSpec.OneShot(now + 1.minutes), Guard.Missing),
                    ).version
                }
                finish.complete(Unit)
                testScheduler.runCurrent()
                assertEquals(newer, assertNotNull(store.withJobs { inspect(ref) }).version)
                assertTrue(!effectRan.isCompleted)
            } finally {
                worker.cancelAndJoin()
            }
        }
    }
}
