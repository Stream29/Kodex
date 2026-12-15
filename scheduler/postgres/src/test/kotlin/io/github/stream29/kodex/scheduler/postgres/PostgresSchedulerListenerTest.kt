package io.github.stream29.kodex.scheduler.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.scheduler.contract.FireId
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import org.postgresql.PGConnection
import java.sql.Connection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val postgresSchedulerListenerTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("LISTEN re-subscribes after disconnection and cancel-and-join returns the clean connection") {
        withSchedulerTestDatabase(clock = schedulerTestNow) {
            val def = PgTestJob()
            val wakeup = def.ref("wake-before-rescan")
            val interrupted = def.ref("interrupted")
            val entered = Channel<String>(Channel.UNLIMITED)
            val listeningConnection = AtomicReference<Connection>()
            val sessions = Channel<ListeningSession>(Channel.UNLIMITED)
            val disconnected = CompletableDeferred<Unit>()
            val prepareCancelled = CompletableDeferred<Unit>()
            val connections = object : DataSource by pool {
                override fun getConnection(): Connection = pool.connection.also(listeningConnection::set)
            }
            val expectedChannels = setOf(schedulerWakeupChannel(schema), schedulerDeadLetterChannel(schema))
            schedule(def, wakeup.key.value, at = schedulerTestNow + 60.seconds)
            lateinit var engine: SchedulerEngine
            var replacementPid = 0
            runEngine(
                options = schedulerTestOptions.copy(rescan = 2.seconds),
                connections = connections,
                diagnostics = { event ->
                    if (event is SchedulerDiagnostic.ListenerStatusChanged) when (event.status) {
                        SchedulerListenerStatus.Reconnecting -> disconnected.complete(Unit)
                        SchedulerListenerStatus.Listening -> {
                            // The callback runs on the LISTEN connection owner, before socket polling starts.
                            val connection = listeningConnection.get()
                            sessions.trySend(ListeningSession(connection.backendPid(), connection.listenChannels()))
                        }
                        else -> Unit
                    }
                },
                configure = {
                    bind(def) { firing ->
                        if (firing.id.key == interrupted.key) {
                            try {
                                entered.send(firing.payload)
                                awaitCancellation()
                            } finally {
                                prepareCancelled.complete(Unit)
                            }
                        }
                        entered.send(firing.payload)
                        PgEffect { }
                    }
                },
            ) { running ->
                engine = running
                awaitStatus(engine, SchedulerListenerStatus.Listening)
                val first = withTimeout(schedulerTestTimeout) { sessions.receive() }
                assertEquals(expectedChannels, first.channels)
                setClock(schedulerTestNow + 60.seconds)
                write { exec("SELECT pg_notify('${schedulerWakeupChannel(schema)}', '')") }
                assertEquals(wakeup.key.value, withTimeout(schedulerTestTimeout) { entered.receive() })
                eventually { Unit.takeIf { jobs { inspect(wakeup) == null } } }

                assertEquals(true, write {
                    exec("SELECT pg_terminate_backend(${first.pid}, 5000)") { check(it.next()); it.getBoolean(1) }
                })
                withTimeout(schedulerTestTimeout) { disconnected.await() }
                val renewed = withTimeout(schedulerTestTimeout) { sessions.receive() }
                replacementPid = renewed.pid
                assertNotEquals(first.pid, replacementPid)
                assertEquals(expectedChannels, renewed.channels)
                assertEquals(SchedulerListenerStatus.Listening, engine.schedulerDiagnostics().value)
                schedule(def, interrupted.key.value)
                assertEquals(interrupted.key.value, withTimeout(schedulerTestTimeout) { entered.receive() })
            }

            assertTrue(prepareCancelled.isCompleted, "engine join must include its in-flight preparations")
            assertEquals(SchedulerListenerStatus.Stopped, engine.schedulerDiagnostics().value)
            assertFalse(pool.isClosed)
            assertEquals(0, pool.hikariPoolMXBean.activeConnections)
            // Re-borrow every slot: the listener's physical session must have been returned
            // with its LISTEN state cleared, not left subscribed in a pooled connection.
            val borrowed = mutableListOf<Connection>()
            try {
                repeat(pool.maximumPoolSize) { borrowed += pool.connection }
                val formerListener = borrowed.single { it.backendPid() == replacementPid }
                assertEquals(emptySet(), formerListener.listenChannels(), "pooled connection retained a LISTEN subscription")
            } finally {
                borrowed.asReversed().forEach(Connection::close)
            }
            assertEquals(schedulerTestNow + 60.seconds, jobs { now })
        }
    }

    test("a one-slot Hikari pool degrades to notification-independent polling") {
        withSchedulerTestDatabase(poolSize = 1, clock = schedulerTestNow) {
            val def = PgTestJob()
            val ref = def.ref("poll-only")
            val fired = CompletableDeferred<FireId>()
            val version = schedule(def, ref.key.value, at = schedulerTestNow + 20.seconds)
            runEngine(configure = {
                bind(def) { firing ->
                    fired.complete(firing.id)
                    PgEffect { }
                }
            }) { engine ->
                awaitStatus(engine, SchedulerListenerStatus.Polling)
                // Advance eligibility without publishing a NOTIFY; rescan must find this job.
                setClock(schedulerTestNow + 20.seconds)
                assertEquals(FireId(def.kind, ref.key, version), withTimeout(schedulerTestTimeout) { fired.await() })
                eventually { Unit.takeIf { jobs { inspect(ref) == null } } }
                assertEquals(SchedulerListenerStatus.Polling, engine.schedulerDiagnostics().value)
            }
            assertFalse(pool.isClosed)
            assertEquals(0, pool.hikariPoolMXBean.activeConnections)
        }
    }

    test("an exhausted expired lease is not attempted again, and publishes a durable dead letter with an empty hint") {
        withSchedulerTestDatabase(clock = schedulerTestNow) {
            val def = PgTestJob(attempts = 1)
            val ref = def.ref("exhausted")
            val version = schedule(def, ref.key.value)
            markExpired(def, ref.key.value)
            val attempted = AtomicInteger()
            val diagnostic = CompletableDeferred<SchedulerDiagnostic.DeadLettered>()
            pool.connection.use { observer ->
                val channel = schedulerDeadLetterChannel(schema)
                observer.createStatement().use { it.execute("LISTEN $channel") }
                try {
                    runEngine(
                        diagnostics = { event ->
                            if (event is SchedulerDiagnostic.DeadLettered) {
                                diagnostic.complete(event)
                                error("diagnostic sink failure must not interrupt scheduling")
                            }
                        },
                        configure = {
                            bind(def) {
                                attempted.incrementAndGet()
                                PgEffect { }
                            }
                        },
                    ) {
                        val emitted = withTimeout(schedulerTestTimeout) { diagnostic.await() }.record
                        assertEquals(FireId(def.kind, ref.key, version), emitted.id)
                        assertEquals(schedulerTestNow, emitted.scheduledAt)
                        assertEquals(1, emitted.attempt)
                        assertEquals("LEASE_EXPIRED_UNKNOWN", emitted.lastError)
                        assertEquals(listOf(emitted), deadLetters { scan(kind = def.kind, limit = 10) })
                        assertEquals(JobStatus.DeadLetter, jobs { inspect(ref)?.status })
                        val hint = observer.unwrap(PGConnection::class.java).getNotifications(1_000).orEmpty().single()
                        assertEquals(channel, hint.name)
                        assertEquals("", hint.parameter)
                        val healthy = def.ref("after-dead-letter")
                        schedule(def, healthy.key.value)
                        eventually { Unit.takeIf { jobs { inspect(healthy) == null } } }
                        assertEquals(1, attempted.get(), "only the healthy follow-up job may run")
                    }
                } finally {
                    observer.createStatement().use { it.execute("UNLISTEN $channel") }
                }
            }
            assertEquals(FireId(def.kind, ref.key, version), deadLetters { scan(limit = 10) }.single().id)
        }
    }

    test("external wakeups disable internal LISTEN with zero borrowed connections and trigger immediate claim") {
        withSchedulerTestDatabase(clock = schedulerTestNow) {
            val def = PgTestJob()
            val wakeJob = def.ref("external-wake")
            val fired = Channel<String>(Channel.UNLIMITED)
            val externalWakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
            val borrowedConnections = AtomicInteger()
            val statuses = CopyOnWriteArrayList<SchedulerListenerStatus>()
            val guardConnections = object : DataSource by pool {
                override fun getConnection(): Connection {
                    borrowedConnections.incrementAndGet()
                    error("internal LISTEN must not borrow a connection when externalWakeups is injected")
                }

                override fun getConnection(username: String?, password: String?): Connection {
                    borrowedConnections.incrementAndGet()
                    error("internal LISTEN must not borrow a connection when externalWakeups is injected")
                }
            }
            schedule(def, wakeJob.key.value, at = schedulerTestNow + 60.seconds)
            lateinit var engine: SchedulerEngine
            runEngine(
                // Large rescan proves the external pulse triggers claiming immediately rather than via polling.
                options = schedulerTestOptions.copy(rescan = 30.seconds),
                connections = guardConnections,
                diagnostics = { event ->
                    if (event is SchedulerDiagnostic.ListenerStatusChanged) {
                        statuses += event.status
                    }
                },
                externalWakeups = externalWakeups,
                configure = {
                    bind(def) { firing ->
                        fired.send(firing.payload)
                        PgEffect { }
                    }
                },
            ) { running ->
                engine = running
                awaitStatus(engine, SchedulerListenerStatus.External)
                withTimeout(schedulerTestTimeout) { externalWakeups.subscriptionCount.first { it > 0 } }
                assertEquals(0, borrowedConnections.get())

                setClock(schedulerTestNow + 60.seconds)
                assertTrue(externalWakeups.tryEmit(Unit))
                assertEquals(wakeJob.key.value, withTimeout(3.seconds) { fired.receive() })
                eventually { Unit.takeIf { jobs { inspect(wakeJob) == null } } }
                assertEquals(0, borrowedConnections.get())
                assertEquals(SchedulerListenerStatus.External, engine.schedulerDiagnostics().value)
            }
            assertEquals(SchedulerListenerStatus.Stopped, engine.schedulerDiagnostics().value)
            assertEquals(listOf(SchedulerListenerStatus.External, SchedulerListenerStatus.Stopped), statuses)
            assertEquals(0, borrowedConnections.get())
            assertEquals(0, pool.hikariPoolMXBean.activeConnections)
        }
    }

    test("external wakeups preserve periodic rescans on small pools and degrade to Polling if the source completes") {
        withSchedulerTestDatabase(poolSize = 1, clock = schedulerTestNow) {
            val def = PgTestJob()
            val pollWhileExternal = def.ref("poll-while-external")
            val pollAfterComplete = def.ref("poll-after-complete")
            val fired = Channel<String>(Channel.UNLIMITED)
            val externalWakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
            val borrowedConnections = AtomicInteger()
            val guardConnections = object : DataSource by pool {
                override fun getConnection(): Connection {
                    borrowedConnections.incrementAndGet()
                    error("internal LISTEN must not borrow a connection when externalWakeups is injected")
                }

                override fun getConnection(username: String?, password: String?): Connection {
                    borrowedConnections.incrementAndGet()
                    error("internal LISTEN must not borrow a connection when externalWakeups is injected")
                }
            }
            schedule(def, pollWhileExternal.key.value, at = schedulerTestNow + 60.seconds)
            runEngine(
                options = schedulerTestOptions.copy(rescan = 150.milliseconds),
                connections = guardConnections,
                externalWakeups = externalWakeups,
                configure = {
                    bind(def) { firing ->
                        fired.send(firing.payload)
                        PgEffect { }
                    }
                },
            ) { engine ->
                awaitStatus(engine, SchedulerListenerStatus.External)
                withTimeout(schedulerTestTimeout) { externalWakeups.subscriptionCount.first { it > 0 } }
                // Advance eligibility without emitting an external pulse; periodic rescan must still claim it.
                setClock(schedulerTestNow + 60.seconds)
                assertEquals(pollWhileExternal.key.value, withTimeout(schedulerTestTimeout) { fired.receive() })
                eventually { Unit.takeIf { jobs { inspect(pollWhileExternal) == null } } }
                assertEquals(SchedulerListenerStatus.External, engine.schedulerDiagnostics().value)
                assertEquals(0, borrowedConnections.get())
            }

            // A finite external wakeup stream transitions External -> Polling and keeps periodic rescans working.
            schedule(def, pollAfterComplete.key.value, at = schedulerTestNow + 120.seconds)
            val completedStatuses = CopyOnWriteArrayList<SchedulerListenerStatus>()
            runEngine(
                options = schedulerTestOptions.copy(rescan = 150.milliseconds),
                connections = guardConnections,
                diagnostics = { event ->
                    if (event is SchedulerDiagnostic.ListenerStatusChanged) {
                        completedStatuses += event.status
                    }
                },
                externalWakeups = flowOf(Unit),
                configure = {
                    bind(def) { firing ->
                        fired.send(firing.payload)
                        PgEffect { }
                    }
                },
            ) { engine ->
                awaitStatus(engine, SchedulerListenerStatus.Polling)
                setClock(schedulerTestNow + 120.seconds)
                assertEquals(pollAfterComplete.key.value, withTimeout(schedulerTestTimeout) { fired.receive() })
                eventually { Unit.takeIf { jobs { inspect(pollAfterComplete) == null } } }
                assertEquals(0, borrowedConnections.get())
            }
            assertEquals(
                listOf(
                    SchedulerListenerStatus.External,
                    SchedulerListenerStatus.Polling,
                    SchedulerListenerStatus.Stopped,
                ),
                completedStatuses,
            )
            assertEquals(0, borrowedConnections.get())
            assertEquals(0, pool.hikariPoolMXBean.activeConnections)
        }
    }
}

private suspend fun awaitStatus(engine: SchedulerEngine, expected: SchedulerListenerStatus) =
    withTimeout(schedulerTestTimeout) { engine.schedulerDiagnostics().first { it == expected } }

private data class ListeningSession(val pid: Int, val channels: Set<String>)

private fun Connection.backendPid(): Int = unwrap(PGConnection::class.java).getBackendPID()

private fun Connection.listenChannels(): Set<String> = createStatement().use { sql ->
    sql.executeQuery("SELECT * FROM pg_listening_channels()").use { rows ->
        buildSet { while (rows.next()) add(rows.getString(1)) }
    }
}
