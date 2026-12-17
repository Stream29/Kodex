package io.github.stream29.kodex.scheduler.testing

import de.infix.testBalloon.framework.core.TestSuiteScope
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.DeadLetterCursor
import io.github.stream29.kodex.scheduler.contract.FireId
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.PermanentJobFailure
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal interface SchedulerEngineFixture : SchedulerContractFixture {
    /** Lets a real engine move forward or advances a virtual engine by the same amount. */
    suspend fun elapse(duration: Duration)
}

internal abstract class SchedulerEngineContractTest {
    protected abstract suspend fun withSchedulerEngine(
        definitions: List<JobDefinition<String>>,
        prepare: suspend (Firing<String>) -> Unit,
        block: suspend SchedulerEngineFixture.() -> Unit,
    )

    fun register(scope: TestSuiteScope) = with(scope) {
        test("one-shot is removed and fixed-delay keeps revision while advancing firing identity") {
            val def = stringJob("contract.progress")
            val observed = Channel<Firing<String>>(Channel.UNLIMITED)
            val secondFixed = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            try {
                withSchedulerEngine(listOf(def), { firing ->
                    observed.send(firing)
                    if (firing.payload == "periodic" && firing.id.version.fireSeq == 2L) {
                        secondFixed.complete(Unit)
                        releaseSecond.await()
                    }
                }) {
                    val interval = 60.milliseconds
                    val (one, fixed) = jobs {
                        val first = now
                        val one = assertIs<Mutation.Written>(upsert(def, "once", ScheduleSpec.OneShot(first), Guard.Missing)).version
                        val fixed = assertIs<Mutation.Written>(upsert(def, "periodic", ScheduleSpec.FixedDelay(interval, first), Guard.Missing)).version
                        one to fixed
                    }
                    val attempts = mutableListOf<Firing<String>>()
                    await("once and two periodic firings") {
                        while (true) attempts.add(observed.tryReceive().getOrNull() ?: break)
                        secondFixed.isCompleted && attempts.any { it.payload == "once" } &&
                            attempts.any { it.payload == "periodic" && it.id.version.fireSeq == 2L }
                    }
                    await("one-shot settlement") { jobs { inspect(def.ref("once")) == null } }
                    assertEquals(one, attempts.single { it.payload == "once" }.id.version)
                    val periodic = attempts.filter { it.payload == "periodic" }
                    assertEquals(fixed, periodic.first().id.version)
                    assertEquals(fixed.copy(fireSeq = 2), periodic.last().id.version)
                    assertTrue(periodic.last().due >= periodic.first().due + interval)
                    val snapshot = assertNotNull(jobs { inspect(def.ref("periodic")) })
                    assertEquals(periodic.last().due, assertIs<ScheduleSpec.FixedDelay>(snapshot.spec).first)
                    assertEquals(JobStatus.Claimed, snapshot.status)
                    assertIs<Mutation.Written>(jobs { cancel(def.ref("periodic"), snapshot.version) })
                }
            } finally {
                releaseSecond.complete(Unit)
                observed.cancel()
            }
        }

        test("retry keeps the original firing, exhausts the stored budget and redrives the same version") {
            val def = stringJob("contract.retry", attempts = 2)
            val binding = stringJob("contract.retry", attempts = 5)
            val observed = Channel<Firing<String>>(Channel.UNLIMITED)
            val allowSuccess = CompletableDeferred<Unit>()
            try {
                withSchedulerEngine(listOf(binding), { firing ->
                    observed.send(firing)
                    if (!allowSuccess.isCompleted) throw CancellationException("private handler details")
                }) {
                    val ref = def.ref("retry")
                    val version = jobs {
                        assertIs<Mutation.Written>(upsert(def, "retry", ScheduleSpec.OneShot(now), Guard.Missing)).version
                    }
                    await("retry budget exhausted") { jobs { inspect(ref)?.status == JobStatus.DeadLetter } }
                    val original = assertNotNull(observed.tryReceive().getOrNull())
                    assertEquals(FireId(def.kind, ref.key, version), original.id)
                    assertEquals(original, observed.tryReceive().getOrNull())
                    assertTrue(observed.tryReceive().isFailure, "budget allowed an extra attempt")
                    val dead = deadLetters { scan(kind = def.kind, limit = 10) }.single()
                    assertEquals(original.id, dead.id)
                    assertEquals(original.due, dead.scheduledAt)
                    assertEquals(2, dead.attempt)
                    assertEquals("PREPARE_FAILED", dead.lastError)
                    assertEquals(Mutation.Conflict, jobs { upsert(def, "retry", ScheduleSpec.OneShot(now), Guard.At(version)) })
                    assertEquals(Mutation.Conflict, jobs { upsert(def, "retry", ScheduleSpec.OneShot(now), Guard.Missing) })
                    allowSuccess.complete(Unit)
                    assertEquals(Mutation.Written(version), admin { redrive(ref, version) })
                    await("redriven firing settlement") { jobs { inspect(ref) == null } }
                    assertEquals(original, observed.tryReceive().getOrNull())
                    assertEquals(emptyList(), deadLetters { scan(limit = 10) })
                    assertEquals(Mutation.Absent, admin { redrive(ref, version) })
                }
            } finally {
                observed.cancel()
            }
        }

        test("dead letters scan by kind and cursor, and replacement fixes an unsatisfiable cron") {
            val a = stringJob("contract.dead.a")
            val b = stringJob("contract.dead.b")
            withSchedulerEngine(listOf(a, b), { firing ->
                if (firing.payload == "poison") throw PermanentJobFailure("TEST_POISON")
            }) {
                val badCron = a.ref("bad-cron")
                val poisonedA = a.ref("poison")
                val poisonedB = b.ref("poison")
                val old = jobs {
                    val bad = ScheduleSpec.Cron(CronExpression("0 0 31 2 *"), TimeZone.UTC, now)
                    assertIs<Mutation.Written>(upsert(a, "poison", ScheduleSpec.OneShot(now), Guard.Missing))
                    assertIs<Mutation.Written>(upsert(b, "poison", ScheduleSpec.OneShot(now), Guard.Missing))
                    assertIs<Mutation.Written>(upsert(a, "healthy", ScheduleSpec.OneShot(now), Guard.Missing))
                    assertIs<Mutation.Written>(upsert(a, "bad-cron", bad, Guard.Missing)).version
                }
                await("poison isolation and scan visibility") {
                    val snapshots = jobs { listOf(inspect(badCron), inspect(poisonedA), inspect(poisonedB), inspect(a.ref("healthy"))) }
                    snapshots.take(3).all { it?.status == JobStatus.DeadLetter } && snapshots.last() == null
                }
                val first = deadLetters { scan(limit = 1) }.single()
                assertEquals(FireId(a.kind, badCron.key, old), first.id)
                val firstCursor = DeadLetterCursor(first.id.kind, first.id.key)
                val secondPage = deadLetters { scan(after = firstCursor, limit = 4) }
                assertEquals(listOf(a.kind to poisonedA.key, b.kind to poisonedB.key), secondPage.map { it.id.kind to it.id.key })
                assertEquals(listOf(secondPage.first()), deadLetters { scan(kind = a.kind, after = firstCursor, limit = 4) })
                assertEquals(1, secondPage.first().attempt)
                assertEquals("TEST_POISON", secondPage.first().lastError)
                val spec = jobs { ScheduleSpec.OneShot(now) }
                val replaced = assertIs<Mutation.Written>(admin { replaceDeadLetter(badCron, old, "bad-cron", spec) }).version
                assertNotEquals(old.revision, replaced.revision)
                assertEquals(old.fireSeq, replaced.fireSeq)
                await("replacement successfully settled") { jobs { inspect(badCron) == null } }
                assertEquals(secondPage, deadLetters { scan(limit = 8) })
            }
        }
    }
}

private suspend fun SchedulerEngineFixture.await(description: String, satisfied: suspend () -> Boolean) {
    withTimeout(10.seconds) {
        repeat(500) {
            if (satisfied()) return@withTimeout
            elapse(10.milliseconds)
        }
        error("Scheduler did not reach $description")
    }
}
