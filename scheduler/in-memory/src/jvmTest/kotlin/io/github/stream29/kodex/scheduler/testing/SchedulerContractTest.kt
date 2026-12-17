package io.github.stream29.kodex.scheduler.testing

import de.infix.testBalloon.framework.core.TestSuiteScope
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobCodec
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobKey
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.RetryPolicy
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal interface SchedulerContractFixture {
    suspend fun <R> jobs(block: JobScheduler.() -> R): R
    suspend fun <R> admin(block: JobAdministration.() -> R): R
    suspend fun <R> deadLetters(block: JobDeadLetters.() -> R): R
}

internal fun stringJob(kindName: String, attempts: Int = 2): JobDefinition<String> = object : JobDefinition<String> {
    override val kind = JobKind(kindName)
    override val retry = RetryPolicy(attempts, 40.milliseconds, 80.milliseconds)
    override val codec = object : JobCodec<String> {
        override fun encode(value: String) = "\"$value\""
        override fun decode(encoded: String): String = encoded.removeSurrounding("\"")
    }

    override fun key(value: String) = JobKey(value)
}

internal fun JobDefinition<String>.ref(payload: String): JobRef<String> = JobRef(this, key(payload))

private class RollBack : RuntimeException()

internal abstract class SchedulerContractTest {
    protected abstract suspend fun withScheduler(block: suspend SchedulerContractFixture.() -> Unit)

    fun register(scope: TestSuiteScope) = with(scope) {
        test("Missing and At each admit exactly one concurrent writer") {
            withScheduler {
                val def = stringJob("contract.cas")
                val ref = def.ref("race")
                val first = ScheduleSpec.OneShot(Instant.parse("2026-01-01T00:00:00Z"))
                val moved = ScheduleSpec.OneShot(Instant.parse("2026-01-02T00:00:00Z"))

                suspend fun race(guard: Guard, spec: ScheduleSpec): Mutation.Written = coroutineScope {
                    val start = CompletableDeferred<Unit>()
                    val ready = List(4) { CompletableDeferred<Unit>() }
                    val writes = ready.map { waiting ->
                        async(Dispatchers.Default) {
                            waiting.complete(Unit)
                            start.await()
                            jobs { upsert(def, "race", spec, guard) }
                        }
                    }
                    ready.awaitAll()
                    start.complete(Unit)
                    val results = writes.awaitAll()
                    assertEquals(3, results.count { it == Mutation.Conflict })
                    results.filterIsInstance<Mutation.Written>().single()
                }

                val inserted = race(Guard.Missing, first).version
                val changed = race(Guard.At(inserted), moved).version
                assertNotEquals(inserted.revision, changed.revision)
                assertEquals(inserted.fireSeq, changed.fireSeq)
                jobs {
                    val snapshot = assertNotNull(inspect(ref))
                    assertEquals(changed, snapshot.version)
                    assertEquals(moved, snapshot.spec)
                    assertEquals(moved.at, snapshot.scheduledAt)
                    assertEquals(0, snapshot.attempt)
                    assertEquals(JobStatus.Scheduled, snapshot.status)
                }
            }
        }

        test("cancel and recreate at the same instant reject all old versions and preserve kind scope") {
            withScheduler {
                val def = stringJob("contract.aba")
                val other = stringJob("contract.other")
                val ref = def.ref("same-key")
                jobs {
                    val spec = ScheduleSpec.OneShot(now)
                    val original = assertIs<Mutation.Written>(upsert(def, "same-key", spec, Guard.Missing)).version
                    val changed = assertIs<Mutation.Written>(upsert(def, "same-key", spec, Guard.At(original))).version
                    assertEquals(Mutation.Conflict, cancel(ref, original))
                    assertIs<Mutation.Written>(cancel(ref, changed))
                    assertEquals(Mutation.Absent, cancel(ref, changed))
                    assertEquals(Mutation.Conflict, upsert(def, "same-key", spec, Guard.At(changed)))
                    val recreated = assertIs<Mutation.Written>(upsert(def, "same-key", spec, Guard.Missing)).version
                    assertNotEquals(original.revision, recreated.revision)
                    assertNotEquals(changed.revision, recreated.revision)
                    assertEquals(1L, recreated.fireSeq)
                    assertEquals(Mutation.Conflict, cancel(ref, changed))
                    upsert(other, "same-key", spec, Guard.Missing)
                    upsert(other, "only-other", spec, Guard.Missing)
                    assertEquals(emptyMap(), inspectAll(def, emptySet()))
                    assertEquals(mapOf(ref.key to assertNotNull(inspect(ref))), inspectAll(def, setOf(ref.key, JobKey("only-other"))))
                    assertIs<Mutation.Written>(cancelIfPresent(ref))
                    assertEquals(Mutation.Absent, cancelIfPresent(ref))
                    assertNotNull(inspect(other.ref("same-key")))
                }
            }
        }

        test("write transactions roll back and persisted times round up to microseconds") {
            withScheduler {
                val def = stringJob("contract.time")
                val ref = def.ref("round-up")
                val justBeforeEpoch = Instant.parse("1969-12-31T23:59:59.999999999Z")
                val epoch = Instant.parse("1970-01-01T00:00:00Z")
                assertFailsWith<RollBack> {
                    jobs {
                        assertIs<Mutation.Written>(upsert(def, "round-up", ScheduleSpec.OneShot(justBeforeEpoch), Guard.Missing))
                        assertEquals(epoch, assertNotNull(inspect(ref)).scheduledAt)
                        throw RollBack()
                    }
                }
                assertNull(jobs { inspect(ref) })
                val tooEarlyForPostgres = Instant.parse("-10000-01-01T00:00:00Z")
                assertFailsWith<IllegalArgumentException> {
                    jobs { upsert(def, "round-up", ScheduleSpec.OneShot(tooEarlyForPostgres), Guard.Missing) }
                }
                assertNull(jobs { inspect(ref) })
                jobs {
                    assertIs<Mutation.Written>(upsert(def, "round-up", ScheduleSpec.OneShot(justBeforeEpoch), Guard.Missing))
                    val snapshot = assertNotNull(inspect(ref))
                    assertEquals(epoch, snapshot.scheduledAt)
                    assertEquals(ScheduleSpec.OneShot(epoch), snapshot.spec)
                }
            }
        }
    }
}
