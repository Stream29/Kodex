package io.github.stream29.kodex.scheduler.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.scheduler.contract.FireId
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val postgresSchedulerTransactionsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    for (invalidate in StaleClaim.entries) {
        test("settlement rolls back an already written effect after ${invalidate.description}") {
            withSchedulerTestDatabase(clock = schedulerTestNow) {
                val def = PgTestJob()
                val target = def.ref("target")
                val witness = def.ref("witness")
                val original = schedule(def, target.key.value)
                val effectWritten = CompletableDeferred<Unit>()
                val allowSettlement = CountDownLatch(1)

                runEngine(configure = {
                    bind(def) { firing ->
                        PgEffect {
                            recordEffect(firing.payload)
                            if (firing.id.key == target.key) {
                                effectWritten.complete(Unit)
                                check(allowSettlement.await(12, TimeUnit.SECONDS)) { "test did not release the effect" }
                            }
                        }
                    }
                }) {
                    val survivingVersion = try {
                        withTimeout(schedulerTestTimeout) { effectWritten.await() }
                        assertTrue(effects().isEmpty(), "business effect became visible before job settlement")
                        val version = when (invalidate) {
                            StaleClaim.Recreated -> jobs {
                                assertEquals(Mutation.Written(original), cancel(target, original))
                                // Same key and instant; only the new revision distinguishes the new incarnation.
                                assertIs<Mutation.Written>(upsert(def, target.key.value, ScheduleSpec.OneShot(now), Guard.Missing))
                                    .version.also { assertNotEquals(original.revision, it.revision) }
                            }
                            StaleClaim.ReLeased -> {
                                // Preserve version, status and an unexpired deadline, replacing only the lease ticket.
                                write {
                                    exec(
                                        "UPDATE scheduled_jobs SET lease_owner = nextval('scheduler_ticket_seq') WHERE kind = ? AND job_key = ?",
                                        args = jobArgs(def, target.key.value),
                                    )
                                }
                                original
                            }
                        }
                        // Leave the original due time unchanged on recreation, but don't let it fire
                        // again before the completion of the independently eligible witness.
                        setClock(schedulerTestNow - 1.seconds)
                        schedule(def, witness.key.value)
                        version
                    } finally {
                        allowSettlement.countDown()
                    }

                    eventually { Unit.takeIf { jobs { inspect(witness) == null } } }
                    val survivor = assertNotNull(jobs { inspect(target) })
                    assertEquals(survivingVersion, survivor.version)
                    assertEquals(listOf(witness.key.value), effects())
                }
            }
        }
    }

    test("retry after a server clock rollback clamps ready_at to the original scheduled_at") {
        withSchedulerTestDatabase(clock = schedulerTestNow) {
            val def = PgTestJob(backoff = 1.seconds)
            val ref = def.ref("rollback")
            val version = schedule(def, ref.key.value)
            val entered = CompletableDeferred<FireId>()
            val failNow = CompletableDeferred<Unit>()
            runEngine(configure = {
                bind(def) { firing ->
                    entered.complete(firing.id)
                    failNow.await()
                    error("transient failure after wall clock rollback")
                }
            }) {
                assertEquals(FireId(def.kind, ref.key, version), withTimeout(schedulerTestTimeout) { entered.await() })
                val movedBack = schedulerTestNow - 30.seconds
                setClock(movedBack)
                assertEquals(movedBack, jobs { now })
                failNow.complete(Unit)
                val retried = eventually { jobs { inspect(ref)?.takeIf { it.status == JobStatus.Scheduled } } }
                assertEquals(version, retried.version)
                assertEquals(1, retried.attempt)
                assertNotNull(retried.lastError)
                assertEquals(schedulerTestNow, retried.scheduledAt)
                assertEquals(schedulerTestNow, write {
                    exec(
                        "SELECT ready_at FROM scheduled_jobs WHERE kind = ? AND job_key = ?",
                        args = jobArgs(def, ref.key.value),
                    ) { check(it.next()); it.instant(1) }
                })
            }
        }
    }

    for (expired in listOf(false, true)) {
        val queue = if (expired) "expired claims" else "due jobs"
        test("$queue: a free row behind two locked heads can be claimed") {
            withSchedulerTestDatabase(clock = schedulerTestNow) {
                val def = PgTestJob()
                val heads = listOf("head-1", "head-2")
                val tail = "tail"
                val keys = heads + tail
                keys.forEachIndexed { index, key ->
                    schedule(def, key, at = schedulerTestNow - (keys.size - index).seconds)
                    if (expired) markExpired(def, key)
                }
                pool.connection.use { locker ->
                    locker.autoCommit = false
                    locker.prepareStatement(
                        "SELECT job_key FROM scheduled_jobs WHERE kind = ? AND job_key IN (?, ?) ORDER BY job_key FOR UPDATE",
                    ).use { sql ->
                        sql.setString(1, def.kind.value)
                        sql.setString(2, heads[0])
                        sql.setString(3, heads[1])
                        sql.executeQuery().use { locked ->
                            assertEquals(heads, buildList { while (locked.next()) add(locked.getString(1)) })
                        }
                    }
                    val first = CompletableDeferred<String>()
                    try {
                        runEngine(configure = {
                            bind(def) { firing ->
                                first.complete(firing.payload)
                                PgEffect { }
                            }
                        }) {
                            assertEquals(tail, withTimeout(schedulerTestTimeout) { first.await() })
                            eventually { Unit.takeIf { jobs { inspect(def.ref(tail)) == null } } }
                            val lockedStatus = if (expired) JobStatus.Claimed else JobStatus.Scheduled
                            assertEquals(listOf(lockedStatus, lockedStatus), jobs {
                                heads.map { inspect(def.ref(it))?.status }
                            })
                        }
                    } finally {
                        locker.rollback()
                    }
                }
            }
        }
    }

    test("capacity one services both queues before either continuously eligible queue can monopolize the slot") {
        withSchedulerTestDatabase(clock = schedulerTestNow) {
            val def = PgTestJob()
            val expired = (1..6).map { "expired-$it" }.toSet()
            val due = (1..6).map { "due-$it" }.toSet()
            (expired + due).forEach { key -> schedule(def, key) }
            expired.forEach { key -> markExpired(def, key) }
            val entered = Channel<String>(Channel.UNLIMITED)
            val allowNext = Channel<Unit>()
            runEngine(configure = {
                bind(def) { firing ->
                    entered.send(firing.payload)
                    allowNext.receive()
                    PgEffect { }
                }
            }) {
                val first = withTimeout(schedulerTestTimeout) { entered.receive() }
                withTimeout(schedulerTestTimeout) { allowNext.send(Unit) }
                val second = withTimeout(schedulerTestTimeout) { entered.receive() }
                assertEquals(1, listOf(first, second).count { it in due })
                assertEquals(1, listOf(first, second).count { it in expired })
                // The opposite queue did not win merely because the first queue was exhausted.
                assertEquals(setOf(JobStatus.Claimed), jobs {
                    inspectAll(def, (expired - setOf(first, second)).map(def::key).toSet()).values.map { it.status }.toSet()
                })
                assertEquals(setOf(JobStatus.Scheduled), jobs {
                    inspectAll(def, (due - setOf(first, second)).map(def::key).toSet()).values.map { it.status }.toSet()
                })
            }
        }
    }
}

private enum class StaleClaim(val description: String) {
    Recreated("delete and recreation at the same instant"),
    ReLeased("replacement of the lease ticket without changing the version"),
}

internal fun jobArgs(def: PgTestJob, key: String) = listOf(TextColumnType() to def.kind.value, TextColumnType() to key)

private fun JdbcTransaction.recordEffect(marker: String) {
    exec("INSERT INTO scheduler_test_effects VALUES (?)", args = listOf(TextColumnType() to marker))
}

private suspend fun PostgresSchedulerTestDatabase.effects(): List<String> = write {
    checkNotNull(exec("SELECT marker FROM scheduler_test_effects ORDER BY marker") { rows ->
        buildList { while (rows.next()) add(rows.getString(1)) }
    })
}

internal suspend fun PostgresSchedulerTestDatabase.markExpired(def: PgTestJob, key: String) = write {
    exec(
        """
        UPDATE scheduled_jobs SET status = 'claimed', lease_owner = nextval('scheduler_ticket_seq'),
            lease_until = clock_timestamp() - interval '1 second', attempt = 1
        WHERE kind = ? AND job_key = ?
        """.trimIndent(),
        args = jobArgs(def, key),
    )
}
