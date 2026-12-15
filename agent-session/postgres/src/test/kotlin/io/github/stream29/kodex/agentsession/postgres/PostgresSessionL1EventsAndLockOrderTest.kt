package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventErrorCode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventException
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ensurePendingDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerBuiltinWaitLockedInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerOwnerInterestInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.scheduleFireJobRef
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.postgres.withJobs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.coroutines.use
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insertReturning
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

private val cwd = AgentCwd(TestDaemonId, ".")
private val provider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
private val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Question", "Proceed?")))

private suspend fun withRepository(block: suspend (PostgresDatabase, PostgresKodexSessionRepository) -> Unit) {
    withIsolatedSessionPostgres { db ->
        withPgDependencies { dependencies ->
            kotlinx.coroutines.coroutineScope {
                val repoJob = kotlinx.coroutines.SupervisorJob(coroutineContext[kotlinx.coroutines.Job])
                val repoScope = kotlinx.coroutines.CoroutineScope(coroutineContext + repoJob)
                try {
                    repoScope.PostgresKodexSessionRepository(db, dependencies).use { block(db, it) }
                } finally {
                    repoJob.cancel()
                    repoJob.join()
                }
            }
        }
    }
}

private suspend fun PostgresDatabase.initialized(id: AgentId) = PostgresAgentStorage.open(this, id).also {
    it.initialize(KodexAgentSettings(cwd, "session", AgentRunnerSettings.fresh(provider)))
}

private fun JdbcTransaction.strings(sql: String): List<String> = checkNotNull(exec(sql) { rows ->
    buildList { while (rows.next()) add(rows.getString(1)) }
})

private fun PostgresDatabase.waitFor(receiver: AgentId, event: String) = transaction {
    val now = pgClockTimestamp()
    val (id, outcome) = registerBuiltinWaitLockedInTx(
        config.schema, receiver, RevertClock(1), "wait-$event", listOf(event), now + 1.hours, now,
    )
    assertNull(outcome)
    id
}

private fun JdbcTransaction.schedule(root: AgentId): String {
    val now = pgClockTimestamp()
    val id = SchedulesTable.insertReturning(listOf(SchedulesTable.scheduleId)) {
        it[rootAgentId] = root.value
        it[description] = "retire with tree"
        it[createdAt] = now
    }.single()[SchedulesTable.scheduleId]
    val event = DynamicEventId.Fired(id, 1L).encode()
    ensurePendingDynamicEventInTx(event)
    registerOwnerInterestInTx(event, root, null)
    assertIs<Mutation.Written>(withJobs {
        upsert(scheduleFireJobRef(id).definition, id, ScheduleSpec.OneShot(now + 1.hours), Guard.Missing)
    })
    return event
}

val postgresSessionL1EventsAndLockOrderTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("only a real reopen advances the child epoch; revert preserves it and fork starts at zero") {
        withRepository { db, repo ->
            val root = repo.create(cwd, provider)
            val child = repo.createChild(root, cwd, provider)
            val id = child.agentId
            val storage = db.initialized(id)
            assertEquals(0L, child.completionEpoch)
            val first = repo.completeAgent(id, AgentCompletionOutcome.Success, null)
            assertTrue(first.transitioned)
            assertEquals(0L, first.completionEpoch)
            assertEquals("agent:${id.value}:completed:0", first.completionEventId)
            assertEquals(first.copy(transitioned = false), repo.completeAgent(id, AgentCompletionOutcome.Failure, "ignored"))
            val reopened = repo.reopenAgentWithResult(id)
            assertTrue(reopened.transitioned)
            assertEquals(1L, reopened.completionEpoch)
            assertEquals("agent:${id.value}:completed:1", reopened.completionEventId)
            assertFalse(repo.reopenAgentWithResult(id).transitioned)
            db.transaction {
                assertEquals(listOf(root.value.toString()), strings(
                    "SELECT owner_agent_id FROM event_interests WHERE event_id = '${reopened.completionEventId}'",
                ))
                assertEquals(listOf(assertNotNull(first.completionEventId)), strings("SELECT event_id FROM dynamic_events WHERE occurred_at IS NOT NULL"))
            }
            storage.createAskUser(questions)
            val at = storage.currentMainTrackFrontier()
            storage.revertTo(at.revertClock, at.turnClock, 0)
            assertEquals(1L, assertNotNull(repo.getAgentRecord(id)).completionEpoch)
            val fork = assertNotNull(repo.createAgentFork(id, untilExclusive = null))
            assertEquals(0L, assertNotNull(repo.getAgentRecord(fork.rootAgentId)).completionEpoch)
            assertEquals(reopened.completionEventId, repo.completeAgent(id, AgentCompletionOutcome.Success, null).completionEventId)
        }
    }

    test("exhausted child generation rejects interactive admission before calling Redis") {
        withRepository { db, repo ->
            val root = repo.create(cwd, provider)
            val child = repo.createChild(root, cwd, provider).agentId
            repo.completeAgent(child, AgentCompletionOutcome.Success, null)
            db.transaction { exec("UPDATE agents SET completion_epoch = ${Long.MAX_VALUE} WHERE agent_id = ${child.value}") }
            var redisCalls = 0
            val failure = assertFailsWith<DynamicEventException> {
                repo.admitInteractiveControl(child) {
                    redisCalls++
                    ControlAdmission.Accepted
                }
            }
            assertEquals(0, redisCalls)
            assertEquals(DynamicEventErrorCode.GenerationExhausted, failure.code)
            val record = assertNotNull(repo.getAgentRecord(child))
            assertEquals(Long.MAX_VALUE, record.completionEpoch)
            assertEquals(AgentCompletionOutcome.Success, record.completionStatus)
        }
    }

    test("discard retires completion and first stopped subscriptions throughout the uninitialized subtree") {
        withRepository { db, repo ->
            val outside = repo.create(cwd, provider)
            val root = repo.create(cwd, provider)
            val child = repo.createChild(root, cwd, provider).agentId
            val grandchild = repo.createChild(child, cwd, provider).agentId
            val targets = listOf(child, grandchild).flatMap { id ->
                listOf(
                    DynamicEventId.Completed(id, 0L).encode(),
                    DynamicEventId.Stopped(id, io.github.stream29.kodex.agentstorage.contract.TurnClock(1)).encode(),
                )
            }
            val waits = targets.associateBy { db.waitFor(outside, it) }
            assertTrue(repo.discardUninitializedChild(child))
            db.transaction {
                val notices = strings("SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ${outside.value}").map {
                    assertIs<TurnControl.BuiltinAwaitEvent>(TurnControlJson.decodeFromString(TurnControl.serializer(), it))
                }
                assertEquals(waits.keys, notices.map { it.awaitId }.toSet())
                for (notice in notices) {
                    assertEquals(EventOutcome.Retired(waits.getValue(notice.awaitId), "AGENT_DELETED"), notice.outcome)
                }
            }
        }
    }

    test("delete retires child, Ask and schedule to external recipients and cancels all jobs in C order") {
        withRepository { db, repo ->
            val outside = repo.create(cwd, provider)
            val root = repo.create(cwd, provider)
            val child = repo.createChild(root, cwd, provider).agentId
            val ask = db.initialized(root).createAskUser(questions)
            val completed = DynamicEventId.Completed(child, 0L).encode()
            val resolved = DynamicEventId.Resolved(root, RevertClock(1), ask.askId).encode()
            val fired = db.transaction { schedule(root) }
            db.waitFor(root, completed)
            val targets = listOf(completed, resolved, fired)
            val external = targets.associateBy { db.waitFor(outside, it) }
            val jobs = db.transaction {
                exec("CREATE TABLE cancellations (seq BIGSERIAL PRIMARY KEY, job TEXT NOT NULL)")
                exec("""
                    CREATE FUNCTION record_cancel() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        INSERT INTO cancellations(job) VALUES (OLD.kind || ':' || OLD.job_key);
                        RETURN OLD;
                    END;
                    $$
                """.trimIndent())
                exec("CREATE TRIGGER record_cancel AFTER DELETE ON scheduled_jobs FOR EACH ROW EXECUTE FUNCTION record_cancel()")
                strings("SELECT kind || ':' || job_key FROM scheduled_jobs WHERE kind IN ('await.expire','schedule.fire') ORDER BY kind, job_key")
            }
            assertEquals(4, jobs.count { it.startsWith("await.expire:") })
            assertEquals(1, jobs.count { it.startsWith("schedule.fire:") })
            repo.delete(root)
            db.transaction {
                assertEquals(jobs, strings("SELECT job FROM cancellations ORDER BY seq"))
                assertTrue(strings("SELECT job_key FROM scheduled_jobs WHERE kind IN ('await.expire','schedule.fire')").isEmpty())
                assertTrue(strings("SELECT event_id FROM dynamic_events WHERE occurred_at IS NULL").isEmpty())
                assertTrue(strings("SELECT event_id FROM event_interests").isEmpty())
                assertTrue(strings("SELECT await_id FROM event_awaits WHERE agent_id <> ${outside.value} OR result_json IS NULL").isEmpty())
                val notices = strings("SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = ${outside.value}").map {
                    assertIs<TurnControl.BuiltinAwaitEvent>(TurnControlJson.decodeFromString(TurnControl.serializer(), it))
                }
                assertEquals(external.size, notices.size)
                assertEquals(external.keys, notices.map { it.awaitId }.toSet())
                for (notice in notices) {
                    assertEquals(EventOutcome.Retired(external.getValue(notice.awaitId), "AGENT_DELETED"), notice.outcome)
                }
            }
        }
    }

    test("two repositories delete mutually subscribed trees while a child admission holds parent and child locks") {
        withRepository { db, repo ->
            withPgDependencies { other ->
                PostgresKodexSessionRepository(db, other).use { peer ->
                    val a = repo.create(cwd, provider)
                    val b = peer.create(cwd, provider)
                    val childA = repo.createChild(a, cwd, provider).agentId
                    val childB = peer.createChild(b, cwd, provider).agentId
                    db.waitFor(a, DynamicEventId.Completed(childB, 0).encode())
                    db.waitFor(b, DynamicEventId.Completed(childA, 0).encode())
                    val sibling = repo.createChild(a, cwd, provider).agentId
                    repo.completeAgent(sibling, AgentCompletionOutcome.Success, null)
                    withTimeout(15_000) {
                        val locked = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        val admission = async(Dispatchers.IO) {
                            peer.admitInteractiveControl(sibling) {
                                locked.complete(Unit)
                                release.await()
                                ControlAdmission.Accepted
                            }
                        }
                        locked.await()
                        val left = async(Dispatchers.IO) { repo.delete(a) }
                        // Confirm the exclusive tree lock is blocked by admission before racing the reverse delete.
                        while (db.transaction {
                            strings("""
                                SELECT pid FROM pg_locks
                                WHERE locktype = 'advisory' AND NOT granted AND mode = 'ExclusiveLock'
                                  AND objid = ${a.value} AND objsubid = 2
                            """.trimIndent()).isEmpty()
                        }) delay(10)
                        val right = async(Dispatchers.IO) { peer.delete(b) }
                        release.complete(Unit)
                        assertTrue(assertNotNull(admission.await()).firstAdmission)
                        left.await()
                        right.await()
                    }
                    db.transaction {
                        assertTrue(strings("SELECT agent_id FROM agents").isEmpty())
                        assertTrue(strings("SELECT await_id FROM event_awaits").isEmpty())
                        assertTrue(strings("SELECT event_id FROM event_interests").isEmpty())
                        assertTrue(strings("SELECT job_key FROM scheduled_jobs WHERE kind = 'await.expire'").isEmpty())
                    }
                }
            }
        }
    }
}
