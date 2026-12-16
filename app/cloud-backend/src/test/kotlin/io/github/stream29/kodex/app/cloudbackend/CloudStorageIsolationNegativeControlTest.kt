@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.insert
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Negative controls for P3 dual-namespace isolation, PG pool/schema isolation,
 * borrowed SharedRedisClient ownership, real server-side Redis connection reclamation,
 * mid-construction failure zero-residue cleanup, and bounded slot concurrency.
 *
 * Suite name matches `*cloudBackendEndToEndTest*` in `storageIntegrationTest`.
 */
val cloudBackendEndToEndTestStorageIsolation by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("dual Redis namespace guard rejects defaults, overlaps, and concurrent duplicate turnKeyPrefix or commandAdmissionNamespace leases") {
        withTimeout(30.seconds) {
            val base = CloudRedisNamespaces.fresh("neg_ns")

            // Default values and overlapping prefixes must fail fast at construction time.
            assertFailsWith<IllegalArgumentException> {
                base.copy(turnKeyPrefix = CloudBackendServerConfig.DefaultTurnKeyPrefix)
            }
            assertFailsWith<IllegalArgumentException> {
                base.copy(commandAdmissionNamespace = "default")
            }
            assertFailsWith<IllegalArgumentException> {
                base.copy(turnKeyPrefix = "$CommandAdmissionRedisRoot:${base.commandAdmissionNamespace}")
            }
            assertFailsWith<IllegalArgumentException> {
                base.copy(turnKeyPrefix = "kodex:test:*:turn")
            }
            assertFailsWith<IllegalArgumentException> {
                base.copy(commandAdmissionNamespace = "kodex")
            }

            // Concurrent lease reuse of either commandAdmissionNamespace or turnKeyPrefix must be rejected immediately.
            val localSlots = Semaphore(2)
            val leaseHeld = CompletableDeferred<Unit>()
            val releaseLease = CompletableDeferred<Unit>()
            coroutineScope {
                val holder = launch {
                    withIsolatedRedisNamespaces(
                        sharedRedis = sharedRedis(),
                        namespaces = base,
                        semaphore = localSlots,
                    ) { _, _ ->
                        leaseHeld.complete(Unit)
                        releaseLease.await()
                    }
                }
                try {
                    leaseHeld.await()
                    val sameAdmission = CloudRedisNamespaces.fresh("neg_dup_adm").copy(
                        commandAdmissionNamespace = base.commandAdmissionNamespace,
                    )
                    val admissionCollision = assertFailsWith<IllegalStateException> {
                        withIsolatedRedisNamespaces(
                            sharedRedis = sharedRedis(),
                            namespaces = sameAdmission,
                            semaphore = localSlots,
                        ) { _, _ -> }
                    }
                    assertTrue(
                        admissionCollision.message.orEmpty().contains("commandAdmissionNamespace collision"),
                        "Unexpected collision message: ${admissionCollision.message}",
                    )

                    val sameTurnPrefix = CloudRedisNamespaces.fresh("neg_dup_turn").copy(
                        turnKeyPrefix = base.turnKeyPrefix,
                    )
                    val turnCollision = assertFailsWith<IllegalStateException> {
                        withIsolatedRedisNamespaces(
                            sharedRedis = sharedRedis(),
                            namespaces = sameTurnPrefix,
                            semaphore = localSlots,
                        ) { _, _ -> }
                    }
                    assertTrue(
                        turnCollision.message.orEmpty().contains("turnKeyPrefix collision"),
                        "Unexpected collision message: ${turnCollision.message}",
                    )
                } finally {
                    releaseLease.complete(Unit)
                    holder.join()
                }
            }

            // Real Redis collision proof: identical namespace/prefix collides; distinct CloudRedisNamespaces do not.
            val distinct = CloudRedisNamespaces.fresh("neg_distinct")
            val redisUri = sharedRedis().redisUri
            withContext(Dispatchers.IO) {
                SharedRedisClient.open(RedisConnectionConfig(uri = redisUri))
            }.use { dedicated ->
                try {
                    val nonce = "${System.currentTimeMillis()}.${UUID.randomUUID()}"
                    val admissionA = CloudCommandAdmission(dedicated, base.commandAdmissionNamespace)
                    val admissionDuplicate = CloudCommandAdmission(dedicated, base.commandAdmissionNamespace)
                    val admissionIsolated = CloudCommandAdmission(dedicated, distinct.commandAdmissionNamespace)

                    admissionA.requireFirst(listOf(nonce))
                    val dupRejection = assertFailsWith<BusinessRejected> {
                        admissionDuplicate.requireFirst(listOf(nonce))
                    }
                    assertEquals(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, dupRejection.code)
                    admissionIsolated.requireFirst(listOf(nonce))

                    val probeAgent = AgentId(910_001)
                    RedisTurnStore(dedicated, keyPrefix = base.turnKeyPrefix, wakeupStreamKey = base.wakeupStreamKey).use { turnA ->
                        RedisTurnStore(dedicated, keyPrefix = base.turnKeyPrefix, wakeupStreamKey = base.wakeupStreamKey).use { turnDuplicate ->
                            RedisTurnStore(dedicated, keyPrefix = distinct.turnKeyPrefix, wakeupStreamKey = distinct.wakeupStreamKey).use { turnIsolated ->
                                turnA.startTurn(probeAgent, TurnLeaseId("lease-a"))
                                assertFailsWith<TurnAlreadyActiveException> {
                                    turnDuplicate.startTurn(probeAgent, TurnLeaseId("lease-dup"))
                                }
                                turnIsolated.startTurn(probeAgent, TurnLeaseId("lease-isolated"))
                            }
                        }
                    }
                    val commands = dedicated.connectStrings().async()
                    val otherKey = "${distinct.commandAdmissionNamespace}:env:owner:probe"
                    commands.set(otherKey, "peer").awaitRedisCancellable()
                    cleanupRedisKeys(dedicated, base.cleanupKeyPatterns())
                    assertEquals("peer", commands.get(otherKey).awaitRedisCancellable())
                    assertFailsWith<BusinessRejected> { admissionIsolated.requireFirst(listOf(nonce)) }
                } finally {
                    withContext(NonCancellable) {
                        val patterns = base.cleanupKeyPatterns() + distinct.cleanupKeyPatterns()
                        cleanupRedisKeys(dedicated, patterns)
                        assertEquals(0L, countRedisKeys(dedicated, patterns))
                    }
                }
            }
        }
    }

    test("wrong PostgreSQL schema reader isolation blocks cross-schema app and RO SQL reads and enforces minimumIdle=0 unique pool names") {
        withTimeout(30.seconds) {
            var schemaA = ""
            var schemaB = ""
            var schemaNoRo = ""

            withCloudStorageSlot("neg:pg-cross-schema") {
                val initWithRo: suspend (io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase) -> Unit = { db ->
                    withContext(Dispatchers.IO) {
                        ensureKodexPostgresSchema(db)
                        grantReadOnlySqlRole(db, adminPool().postgres.roUser, enforceReadOnlyRole = false)
                    }
                }
                withIsolatedPostgresSchemaOnHeldSlot(
                    adminPool = adminPool(),
                    schemaPrefix = "neg_pg_a",
                    enableReadOnlyPool = true,
                    initializeSchema = initWithRo,
                ) { dbA, nameA ->
                    schemaA = nameA
                    withIsolatedPostgresSchemaOnHeldSlot(
                        adminPool = adminPool(),
                        schemaPrefix = "neg_pg_b",
                        enableReadOnlyPool = true,
                        initializeSchema = initWithRo,
                    ) { dbB, nameB ->
                        schemaB = nameB
                        assertNotEquals(nameA, nameB)
                        assertTrue(dbA.hasReadOnlyPool)
                        assertTrue(dbB.hasReadOnlyPool)
                        assertEquals(0, dbA.config.appPool.minimumIdle)
                        assertEquals(0, dbA.config.readOnlyPool.minimumIdle)
                        assertEquals(0, dbB.config.appPool.minimumIdle)
                        assertEquals(0, dbB.config.readOnlyPool.minimumIdle)
                        assertTrue(dbA.config.appPool.poolName.endsWith(nameA))
                        assertTrue(dbA.config.readOnlyPool.poolName.endsWith(nameA))
                        assertTrue(dbB.config.appPool.poolName.endsWith(nameB))
                        assertTrue(dbB.config.readOnlyPool.poolName.endsWith(nameB))
                        assertNotEquals(dbA.config.appPool.poolName, dbB.config.appPool.poolName)
                        assertNotEquals(dbA.config.readOnlyPool.poolName, dbB.config.readOnlyPool.poolName)

                        // Seed token and agent row exclusively in schema A.
                        val tokenStoreA = PostgresDeviceTokenStore(dbA)
                        val tokenStoreB = PostgresDeviceTokenStore(dbB)
                        tokenStoreA.createToken("schema-a-only-token")
                        val seededAgentId = AgentId(42_101)
                        val cwd = AgentCwd("neg-env", "/schema-a-work")
                        val providerCfg = AgentProviderConfig.Responses("neg-provider", OpenAiModelId("test-model"))
                        withContext(Dispatchers.IO) {
                            dbA.transaction {
                                AgentsTable.insert {
                                    it[agentId] = seededAgentId.value
                                    it[rootAgentId] = seededAgentId.value
                                    it[cwdEnvironment] = cwd.environmentId
                                    it[cwdPath] = cwd.path
                                    it[providerConfig] = providerCfg
                                }
                                SessionsTable.insert {
                                    it[rootAgentId] = seededAgentId.value
                                }
                            }
                        }

                        // Reader pointing at schema B must see neither schema A's tokens nor schema A's agents via RO SQL.
                        assertEquals(1, tokenStoreA.listTokens().size)
                        assertTrue(tokenStoreB.listTokens().isEmpty())

                        val sqlA = PostgresBackendAgentSqlService(dbA, dbA.ioDispatcher)
                        val sqlB = PostgresBackendAgentSqlService(dbB, dbB.ioDispatcher)
                        val resA = sqlA.query("SELECT agent_id FROM agents WHERE agent_id = ${seededAgentId.value}")
                        assertNull(resA.error, "Expected schema A RO SQL query to succeed: $resA")
                        assertEquals(1, resA.rows?.size)

                        val resB = sqlB.query("SELECT agent_id FROM agents WHERE agent_id = ${seededAgentId.value}")
                        assertNull(resB.error, "Expected schema B RO SQL query to succeed with 0 rows: $resB")
                        assertEquals(0, resB.rows?.size)
                    }
                }

                // On-demand RO pool omission: default enableReadOnlyPool = false opens no RO pool.
                withIsolatedPostgresSchemaOnHeldSlot(
                    adminPool = adminPool(),
                    schemaPrefix = "neg_pg_noro",
                    enableReadOnlyPool = false,
                    initializeSchema = { db ->
                        withContext(Dispatchers.IO) { ensureKodexPostgresSchema(db) }
                    },
                ) { dbNoRo, nameNoRo ->
                    schemaNoRo = nameNoRo
                    assertFalse(dbNoRo.hasReadOnlyPool)
                    val noRoResult = PostgresBackendAgentSqlService(dbNoRo, dbNoRo.ioDispatcher).query("SELECT 1")
                    assertEquals(AgentSqlError.UNAVAILABLE, noRoResult.error?.code)
                }
            }

            // All isolated schemas must be cleanly dropped on teardown.
            assertFalse(adminPool().schemaExists(schemaA))
            assertFalse(adminPool().schemaExists(schemaB))
            assertFalse(adminPool().schemaExists(schemaNoRo))
        }
    }

    test("borrowed SharedRedisClient guard kills consumer close attempts, preserves primary exceptions, and forbids re-entrant slots") {
        withTimeout(30.seconds) {
            // 1. Consumer closing a borrowed SharedRedisClient is caught immediately.
            val fixture1 = openCloudSharedRedis()
            try {
                val violation = assertFailsWith<IllegalStateException> {
                    fixture1.withBorrowedRedis { borrowed ->
                        borrowed.close()
                    }
                }
                assertTrue(
                    violation.message.orEmpty().contains("Borrowed suite-owned SharedRedisClient was closed"),
                    "Unexpected violation message: ${violation.message}",
                )
            } finally {
                fixture1.closeAsync()
            }

            // 2. When consumer throws a primary exception AND closes the borrowed handle, both exceptions remain visible.
            val fixture2 = openCloudSharedRedis()
            try {
                val primary = assertFailsWith<IllegalArgumentException> {
                    fixture2.withBorrowedRedis { borrowed ->
                        borrowed.close()
                        throw IllegalArgumentException("primary business failure")
                    }
                }
                assertEquals("primary business failure", primary.message)
                val suppressed = primary.suppressedExceptions.firstOrNull {
                    it is IllegalStateException && it.message.orEmpty().contains("Borrowed suite-owned SharedRedisClient was closed")
                }
                assertNotNull(suppressed, "Expected close-violation exception attached as suppressed on primary failure")
            } finally {
                fixture2.closeAsync()
            }

            // 3. Re-entrant slot acquisition inside an already-held slot fails loudly instead of deadlocking.
            val localSlots = Semaphore(1)
            withCloudStorageSlot("outer-owner", localSlots) {
                val reentrant = assertFailsWith<IllegalStateException> {
                    withCloudStorageSlot("inner-owner", localSlots) { }
                }
                assertTrue(
                    reentrant.message.orEmpty().contains("Re-entrant cloud storage slot acquisition is forbidden"),
                    "Unexpected re-entrant message: ${reentrant.message}",
                )
            }
        }
    }

    test("SharedRedisClient keeps the socket after borrower cancellation and reclaims it on owner close") {
        withTimeout(30.seconds) {
            val tagPrefix = "kodex-neg-${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val activeTag = "$tagPrefix-active"

            sharedRedis().withBorrowedRedis { observer ->
                coroutineScope {
                    val obsAsync = observer.connectStrings().async()
                    suspend fun serverConnectionsWithPrefix(prefix: String): List<String> =
                        obsAsync.clientList().awaitRedisCancellable()
                            .lineSequence()
                            .filter { line ->
                                val nameToken = line.split(' ').firstOrNull { it.startsWith("name=") }
                                nameToken?.removePrefix("name=")?.startsWith(prefix) == true
                            }
                            .toList()

                    val victim = withContext(Dispatchers.IO) {
                        SharedRedisClient.open(RedisConnectionConfig(uri = sharedRedis().redisUri))
                    }
                    try {
                        assertTrue(victim.ping())
                        val activeConn = victim.connectStrings()
                        assertEquals("OK", activeConn.async().clientSetname(activeTag).awaitRedisCancellable())

                        // Verify the real Redis server actually tracks our active tagged connection.
                        assertTrue(
                            serverConnectionsWithPrefix(activeTag).isNotEmpty(),
                            "Expected active connection '$activeTag' to appear in real Redis CLIENT LIST",
                        )

                        // Cancelling borrowers must not close the tagged shared connection.
                        val ready = List(6) { CompletableDeferred<Unit>() }
                        val cancelBurst = ready.map { connected ->
                            launch {
                                val conn = victim.connectStrings()
                                assertSame(activeConn, conn)
                                conn.async().ping().awaitRedisCancellable()
                                connected.complete(Unit)
                                awaitCancellation()
                            }
                        }
                        ready.awaitAll()
                        cancelBurst.forEach { it.cancel() }
                        cancelBurst.forEach { it.join() }
                        assertSame(activeConn, victim.connectStrings())
                        assertTrue(victim.ping())
                        assertEquals(1, serverConnectionsWithPrefix(activeTag).size)

                        // Intentionally leave activeConn open and close victim to verify real shutdown reclamation.
                        withContext(NonCancellable + Dispatchers.IO) { victim.close() }
                        assertTrue(victim.isClosed)
                        assertFalse(victim.ping())
                        assertFailsWith<IllegalStateException> { victim.connectStrings() }

                        // Verify real server-side socket/connection disappearance via CLIENT LIST (not just isClosed).
                        withTimeout(10.seconds) {
                            while (serverConnectionsWithPrefix(tagPrefix).isNotEmpty()) {
                                delay(25L)
                            }
                        }
                        assertTrue(serverConnectionsWithPrefix(tagPrefix).isEmpty())
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) { victim.close() }
                    }
                }
            }
        }
    }

    test("mid-construction failure leaves zero PG schema, zero Redis keys, zero child processes, zero tempDir, and returns slot permit") {
        withTimeout(30.seconds) {
            var capturedSchema = ""
            var capturedNamespaces: CloudRedisNamespaces? = null
            var capturedTempDir: File? = null
            var capturedProcess: Process? = null
            val localSlots = Semaphore(1)

            val failure = assertFailsWith<IllegalStateException> {
                withIsolatedCloudStorage(
                    adminPool = adminPool(),
                    sharedRedis = sharedRedis(),
                    prefix = "neg_fail",
                    enableReadOnlyPool = false,
                    semaphore = localSlots,
                ) { lease ->
                    assertEquals(0, localSlots.availablePermits, "Expected slot permit to be held inside lease")
                    capturedSchema = lease.schema
                    capturedNamespaces = lease.namespaces
                    capturedTempDir = lease.tempDir

                    // Seed PG data, keys across all Redis isolation patterns, and a real child process.
                    PostgresDeviceTokenStore(lease.database).createToken("mid-failure-token")
                    val probeKeys = listOf(
                        "${lease.turnKeyPrefix}:probe",
                        "${lease.commandAdmissionNamespace}:agent-cli:probe",
                        "${lease.commandAdmissionNamespace}:env:owner:probe",
                        "${lease.commandAdmissionNamespace}:env:cmd:probe:1",
                        "${lease.commandAdmissionNamespace}:env:stdio:probe",
                        "${lease.commandAdmissionNamespace}:acp:owner:probe",
                        "${lease.commandAdmissionNamespace}:bytes:probe",
                        "${lease.commandAdmissionNamespace}:chunks:probe",
                        "$CommandAdmissionRedisRoot:${lease.commandAdmissionNamespace}:probe",
                        "$CommandAdmissionRedisRoot:${lease.commandAdmissionNamespace}:ip:password:probe",
                        "$SubscriptionMuxRedisRootForTest:${lease.commandAdmissionNamespace}:probe",
                        "$EnvironmentConnectRedisRootForTest:${lease.commandAdmissionNamespace}:probe",
                    )
                    val commands = lease.redis.connectStrings().async()
                    for (key in probeKeys) {
                        commands.set(key, "1").awaitRedisCancellable()
                    }

                    val child = ProcessBuilder("/bin/sh", "-c", "sleep 30").start()
                    capturedProcess = child
                    try {
                        assertTrue(adminPool().schemaExists(lease.schema))
                        assertEquals(probeKeys.size.toLong(), countRedisKeys(lease.redis, lease.namespaces.cleanupKeyPatterns()))
                        assertTrue(child.isAlive)
                        assertTrue(lease.tempDir.exists())
                        error("injected mid-construction failure")
                    } finally {
                        if (child.isAlive) {
                            child.destroyForcibly()
                            check(child.waitFor(5, TimeUnit.SECONDS)) { "Child process failed to terminate during teardown" }
                        }
                    }
                }
            }

            assertEquals("injected mid-construction failure", failure.message)
            val namespaces = assertNotNull(capturedNamespaces)
            val tempDir = assertNotNull(capturedTempDir)
            val process = assertNotNull(capturedProcess)

            assertFalse(adminPool().schemaExists(capturedSchema), "PG schema '$capturedSchema' leaked after failure")
            val remainingKeys = sharedRedis().withBorrowedRedis { redis ->
                countRedisKeys(redis, namespaces.cleanupKeyPatterns())
            }
            assertEquals(0L, remainingKeys, "Redis keys leaked after mid-construction failure")
            assertFalse(process.isAlive, "Child process survived mid-construction failure teardown")
            assertFalse(tempDir.exists(), "Temp directory '${tempDir.absolutePath}' leaked after failure")
            assertEquals(1, localSlots.availablePermits, "Cloud storage slot permit leaked after failure")
        }
    }

    test("slot concurrency semaphore caps peak workers to configured slots, achieves 2-slot overlap, and validates -Dkodex.cloud.slots") {
        withTimeout(15.seconds) {
            assertEquals(1, resolveCloudStorageSlots(null))
            assertEquals(1, resolveCloudStorageSlots(""))
            assertEquals(1, resolveCloudStorageSlots("   "))
            assertEquals(1, resolveCloudStorageSlots("1"))
            assertEquals(2, resolveCloudStorageSlots("2"))
            assertEquals(MaxCloudStorageSlots, resolveCloudStorageSlots(MaxCloudStorageSlots.toString()))
            assertFailsWith<IllegalArgumentException> { resolveCloudStorageSlots("0") }
            assertFailsWith<IllegalArgumentException> { resolveCloudStorageSlots("-1") }
            assertFailsWith<IllegalArgumentException> { resolveCloudStorageSlots("${MaxCloudStorageSlots + 1}") }
            assertFailsWith<IllegalStateException> { resolveCloudStorageSlots("two") }

            val localSlots = Semaphore(2)
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val releasePair = CompletableDeferred<Unit>()

            coroutineScope {
                List(3) { idx ->
                    async {
                        withCloudStorageSlot("cap-probe-$idx", localSlots) {
                            val current = active.incrementAndGet()
                            peak.accumulateAndGet(current, ::maxOf)
                            try {
                                assertTrue(current <= 2, "Observed $current concurrent slots exceeding Semaphore(2)")
                                if (current == 2) {
                                    releasePair.complete(Unit)
                                } else {
                                    releasePair.await()
                                }
                                delay(25L)
                            } finally {
                                active.decrementAndGet()
                            }
                        }
                    }
                }.awaitAll()
            }

            assertEquals(2, peak.get(), "Expected true 2-slot concurrent overlap under Semaphore(2)")
            assertEquals(0, active.get())
            assertEquals(2, localSlots.availablePermits)
        }
    }
}
