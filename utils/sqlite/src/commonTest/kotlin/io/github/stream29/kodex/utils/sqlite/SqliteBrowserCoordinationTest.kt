package io.github.stream29.kodex.utils.sqlite

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val sqliteBrowserCoordinationTest by testSuite {
    test("pool partition lock and BroadcastChannel names preserve v1 special case and v2 names") {
        assertEquals("kodex-local-sqlite-leader-v1", browserLeaderLockName(".kodex-local-sqlite-v1"))
        assertEquals(
            "kodex-local-sqlite-leader-v1-instance-user",
            browserLeaderLockName(".kodex-local-sqlite-v1-instance-user"),
        )
        assertEquals(
            "kodex-sqlite-leader-v2:.kodex-sqlite-cache-v1",
            browserLeaderLockName(".kodex-sqlite-cache-v1"),
        )
        assertEquals("kodex-sqlite-v2:.kodex-local-sqlite-v1", browserBroadcastChannelName(".kodex-local-sqlite-v1"))
        assertEquals("kodex-sqlite-v2:.kodex-sqlite-cache-v1", browserBroadcastChannelName(".kodex-sqlite-cache-v1"))
    }

    test("undispatched batch dispatches once on leader ready and never re-dispatches or accepts early replies") {
        val state = SqliteBatchDispatchState()
        assertNull(state.dispatchedEpoch)
        assertFalse(state.canAcceptRpcResponse())

        // Closing a leader before this batch was ever dispatched keeps waiting.
        assertEquals(SqliteLeaderClosingDecision.KeepWaiting, state.onLeaderClosing("epoch-0"))
        assertNull(state.dispatchedEpoch)
        assertFalse(state.settled)

        // First leader ready dispatches once and records epoch.
        assertEquals(SqliteLeaderReadyDecision.Dispatch("epoch-1"), state.onLeaderReady("epoch-1"))
        assertEquals("epoch-1", state.dispatchedEpoch)
        assertTrue(state.canAcceptRpcResponse())
        assertFalse(state.markDispatched("epoch-1"))

        // Duplicate leader-ready for the same epoch keeps waiting without replaying.
        assertEquals(SqliteLeaderReadyDecision.KeepWaiting, state.onLeaderReady("epoch-1"))
        assertFalse(state.settled)

        // Closing an unrelated epoch keeps waiting.
        assertEquals(SqliteLeaderClosingDecision.KeepWaiting, state.onLeaderClosing("epoch-0"))
        assertFalse(state.settled)

        // Settling success blocks all subsequent transitions.
        assertTrue(state.settleSuccess())
        assertFalse(state.settleSuccess())
        assertFalse(state.canAcceptRpcResponse())
        assertEquals(SqliteLeaderReadyDecision.Ignore, state.onLeaderReady("epoch-2"))
        assertEquals(SqliteLeaderClosingDecision.Ignore, state.onLeaderClosing("epoch-1"))
        assertNull(state.settleTimeout())
        assertNull(state.settleClosed())
    }

    test("leadership change or closing after dispatch fails with definitelyNotDispatched=false and never replays") {
        val changed = SqliteBatchDispatchState()
        assertTrue(changed.markDispatched("epoch-1"))
        val changeDecision = assertIs<SqliteLeaderReadyDecision.Fail>(changed.onLeaderReady("epoch-2"))
        assertFalse(changeDecision.failure.definitelyNotDispatched)
        assertEquals(SqliteWorkerErrorKind.Io, changeDecision.failure.kind)
        assertTrue(changed.settled)
        assertEquals(SqliteLeaderReadyDecision.Ignore, changed.onLeaderReady("epoch-3"))

        val closedLeader = SqliteBatchDispatchState()
        assertTrue(closedLeader.markDispatched("epoch-1"))
        val closeDecision = assertIs<SqliteLeaderClosingDecision.Fail>(closedLeader.onLeaderClosing("epoch-1"))
        assertFalse(closeDecision.failure.definitelyNotDispatched)
        assertEquals(SqliteWorkerErrorKind.Io, closeDecision.failure.kind)
        assertTrue(closedLeader.settled)
    }

    test("close, timeout, fatal, and cancellation boundaries distinguish undispatched from dispatched batches") {
        // Timeout before dispatch -> definitelyNotDispatched = true
        val timedOutUndispatched = SqliteBatchDispatchState()
        val timeoutBefore = assertNotNull(timedOutUndispatched.settleTimeout())
        assertTrue(timeoutBefore.definitelyNotDispatched)
        val timeoutBeforeEx = assertIs<SqliteIOException>(timeoutBefore.toSqliteException())
        assertTrue(timeoutBeforeEx.definitelyNotDispatched)

        // Timeout after dispatch -> definitelyNotDispatched = false
        val timedOutDispatched = SqliteBatchDispatchState()
        assertTrue(timedOutDispatched.markDispatched("epoch-1"))
        val timeoutAfter = assertNotNull(timedOutDispatched.settleTimeout())
        assertFalse(timeoutAfter.definitelyNotDispatched)
        val timeoutAfterEx = assertIs<SqliteIOException>(timeoutAfter.toSqliteException())
        assertFalse(timeoutAfterEx.definitelyNotDispatched)

        // Close before vs after dispatch
        val closedUndispatched = SqliteBatchDispatchState()
        assertTrue(assertNotNull(closedUndispatched.settleClosed()).definitelyNotDispatched)

        val closedDispatched = SqliteBatchDispatchState()
        assertTrue(closedDispatched.markDispatched("epoch-1"))
        assertFalse(assertNotNull(closedDispatched.settleClosed()).definitelyNotDispatched)

        // Fatal error before dispatch degrades non-invalid_result kinds to IO with definitelyNotDispatched=true
        val fatalBefore = SqliteBatchDispatchState()
        val fatalBeforeFailure = assertNotNull(fatalBefore.settleFatal("corrupt", 11, "Init failed"))
        assertTrue(fatalBeforeFailure.definitelyNotDispatched)
        assertEquals(SqliteWorkerErrorKind.Io, fatalBeforeFailure.kind)

        val invalidBefore = SqliteBatchDispatchState()
        val invalidBeforeFailure = assertNotNull(invalidBefore.settleFatal("invalid_result", null, "Bad durability"))
        assertTrue(invalidBeforeFailure.definitelyNotDispatched)
        assertIs<SqliteIOException.InvalidResult>(invalidBeforeFailure.toSqliteException())

        // Cancellation before dispatch stops future dispatch; cancellation after dispatch preserves dispatched state
        val cancelledBefore = SqliteBatchDispatchState()
        assertTrue(cancelledBefore.cancelBeforeDispatch())
        assertTrue(cancelledBefore.settled)
        assertEquals(SqliteLeaderReadyDecision.Ignore, cancelledBefore.onLeaderReady("epoch-1"))

        val cancelledAfter = SqliteBatchDispatchState()
        assertTrue(cancelledAfter.markDispatched("epoch-1"))
        assertFalse(cancelledAfter.cancelBeforeDispatch())
        assertFalse(cancelledAfter.settled)
        assertEquals("epoch-1", cancelledAfter.dispatchedEpoch)
        // A subsequent leader change still treats it as already dispatched, never replaying.
        val laterDecision = assertIs<SqliteLeaderReadyDecision.Fail>(cancelledAfter.onLeaderReady("epoch-2"))
        assertFalse(laterDecision.failure.definitelyNotDispatched)
    }

    test("SQLite error classification and SQL scalar parsing handle primary/extended codes and 64-bit boundaries") {
        assertEquals(SqliteWorkerErrorKind.Constraint, classifySqlitePrimaryErrorCode(19))
        assertEquals(SqliteWorkerErrorKind.Constraint, classifySqlitePrimaryErrorCode(2067)) // SQLITE_CONSTRAINT_UNIQUE
        assertEquals(SqliteWorkerErrorKind.StorageFull, classifySqlitePrimaryErrorCode(13))
        assertEquals(SqliteWorkerErrorKind.Corrupt, classifySqlitePrimaryErrorCode(11))
        assertEquals(SqliteWorkerErrorKind.Corrupt, classifySqlitePrimaryErrorCode(26))
        assertEquals(SqliteWorkerErrorKind.Io, classifySqlitePrimaryErrorCode(5))
        assertEquals(SqliteWorkerErrorKind.Io, classifySqlitePrimaryErrorCode(null))

        val dispatched = SqliteBatchDispatchState().apply { markDispatched("epoch-1") }
        val constraint = assertNotNull(dispatched.settleFailure("constraint", 2067, "UNIQUE failed"))
        assertIs<SqliteConstraintException>(constraint.toSqliteException())

        val fullState = SqliteBatchDispatchState().apply { markDispatched("epoch-1") }
        val full = assertNotNull(fullState.settleFailure("storage_full", 13, "database or disk is full"))
        assertIs<SqliteStorageFullException>(full.toSqliteException())

        val invalidState = SqliteBatchDispatchState().apply { markDispatched("epoch-1") }
        val invalid = assertNotNull(invalidState.settleInvalidResult("Bad batch"))
        val invalidEx = assertIs<SqliteIOException.InvalidResult>(invalid.toSqliteException())
        assertFalse(invalidEx.definitelyNotDispatched)

        assertEquals(Long.MAX_VALUE, parseSqliteLongString("9223372036854775807"))
        assertEquals(Long.MIN_VALUE, parseSqliteLongString("-9223372036854775808"))
        assertEquals(0L, parseSqliteLongString(" 0 "))
        assertFailsWith<NumberFormatException> { parseSqliteLongString("9223372036854775808") }
        assertFailsWith<NumberFormatException> { parseSqliteLongString("1.5") }
        assertFailsWith<NumberFormatException> { parseSqliteLongString("") }
    }

    test("U6 SQLite worker URL resolution enforces strict production manifest alignment and explicit development mode") {
        val hashA = "a".repeat(64)
        val hashB = "b".repeat(64)
        val prodManifestUrl = "sqlite/$hashA/kodex-sqlite.worker.js"
        val prodAttr = "./sqlite/$hashA/kodex-sqlite.worker.js"

        // Valid production
        assertEquals(
            prodAttr,
            resolveSqliteWorkerRelativePath(
                assetMode = "production",
                manifestRaw = """{"release":"$hashA","model":{"schema":1}}""",
                manifestValidProduction = true,
                manifestSqliteWorkerUrls = listOf(prodManifestUrl),
                dataSqliteWorker = prodAttr,
            ),
        )

        // Valid explicit development with empty manifest {}
        assertEquals(
            "./kodex-sqlite.worker.js",
            resolveSqliteWorkerRelativePath(
                assetMode = "development",
                manifestRaw = "{}",
                manifestValidProduction = false,
                manifestSqliteWorkerUrls = emptyList(),
                dataSqliteWorker = null,
            ),
        )

        // Production rejects missing data-sqlite-worker (no fallback to root)
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath("production", """{"release":"$hashA"}""", true, listOf(prodManifestUrl), null)
        }
        // Production rejects root path ./kodex-sqlite.worker.js
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath(
                "production",
                """{"release":"$hashA"}""",
                true,
                listOf(prodManifestUrl),
                "./kodex-sqlite.worker.js",
            )
        }
        // Production rejects group mismatch between attribute and manifest
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath(
                "production",
                """{"release":"$hashA"}""",
                true,
                listOf(prodManifestUrl),
                "./sqlite/$hashB/kodex-sqlite.worker.js",
            )
        }
        // Production rejects duplicate or missing sqlite-worker entries in manifest
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath("production", """{"release":"$hashA"}""", true, emptyList(), prodAttr)
        }
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath(
                "production",
                """{"release":"$hashA"}""",
                true,
                listOf(prodManifestUrl, prodManifestUrl),
                prodAttr,
            )
        }
        // Production rejects empty manifest {} or uppercase hex
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath("production", "{}", false, emptyList(), prodAttr)
        }
        val upperHash = "A".repeat(64)
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath(
                "production",
                """{"release":"$hashA"}""",
                true,
                listOf("sqlite/$upperHash/kodex-sqlite.worker.js"),
                "./sqlite/$upperHash/kodex-sqlite.worker.js",
            )
        }
        // Development rejects non-{} manifest or contradictory attribute
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath("development", "", false, emptyList(), null)
        }
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath("development", """{"release":"$hashA"}""", true, listOf(prodManifestUrl), null)
        }
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath("development", "{}", false, emptyList(), prodAttr)
        }
        // Missing or unknown asset mode rejected
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath(null, "{}", false, emptyList(), null)
        }
        assertFailsWith<IllegalStateException> {
            resolveSqliteWorkerRelativePath("staging", "{}", false, emptyList(), null)
        }
    }

    test("deployment base URL validation preserves subpath prefix and rejects cross-origin or malformed bases") {
        assertEquals(
            "https://example.com/",
            validateDeploymentBaseUrlComponents(
                currentOrigin = "https://example.com",
                rawBase = "https://example.com",
                parsedProtocol = "https:",
                parsedOrigin = "https://example.com",
                parsedUsername = "",
                parsedPassword = "",
                parsedPathname = "/",
                parsedSearch = "",
                parsedHash = "",
            ),
        )
        assertEquals(
            "https://example.com/sub/kodex/",
            validateDeploymentBaseUrlComponents(
                currentOrigin = "https://example.com",
                rawBase = "https://example.com/sub/kodex",
                parsedProtocol = "https:",
                parsedOrigin = "https://example.com",
                parsedUsername = "",
                parsedPassword = "",
                parsedPathname = "/sub/kodex",
                parsedSearch = "",
                parsedHash = "",
            ),
        )
        // Reject cross-origin
        assertFailsWith<IllegalStateException> {
            validateDeploymentBaseUrlComponents(
                currentOrigin = "https://example.com",
                rawBase = "https://evil.example",
                parsedProtocol = "https:",
                parsedOrigin = "https://evil.example",
                parsedUsername = "",
                parsedPassword = "",
                parsedPathname = "/",
                parsedSearch = "",
                parsedHash = "",
            )
        }
        // Reject trailing slash
        assertFailsWith<IllegalStateException> {
            validateDeploymentBaseUrlComponents(
                currentOrigin = "https://example.com",
                rawBase = "https://example.com/sub/",
                parsedProtocol = "https:",
                parsedOrigin = "https://example.com",
                parsedUsername = "",
                parsedPassword = "",
                parsedPathname = "/sub/",
                parsedSearch = "",
                parsedHash = "",
            )
        }
        // Reject missing base or null origin
        assertFailsWith<IllegalStateException> {
            validateDeploymentBaseUrlComponents("null", "https://example.com", "https:", "https://example.com", "", "", "/", "", "")
        }
        assertFailsWith<IllegalStateException> {
            validateDeploymentBaseUrlComponents("https://example.com", null, "https:", "https://example.com", "", "", "/", "", "")
        }
    }

    test("worker pending registry settles every pending entry exactly once on fatal stop and ignores late timeouts") {
        val registry = SqliteWorkerPendingRegistry<String?>()
        val settled = mutableListOf<String>()
        var clearedTimers = 0
        var terminatedCount = 0

        val id1 = assertNotNull(
            registry.register(
                onClearTimer = { clearedTimers++ },
                onSuccess = { settled += "1:ok:$it" },
                onFailure = { settled += "1:err:${it.message}" },
            ),
        )
        val id2 = assertNotNull(
            registry.register(
                onClearTimer = { clearedTimers++ },
                onSuccess = { settled += "2:ok:$it" },
                onFailure = { settled += "2:err:${it.message}" },
            ),
        )
        val id3 = assertNotNull(
            registry.register(
                onClearTimer = { clearedTimers++ },
                onSuccess = { settled += "3:ok:$it" },
                onFailure = { settled += "3:err:${it.message}" },
            ),
        )
        assertEquals(3, registry.pendingCount)

        // Known error arrives for id1 before fatal stop; it must settle with its own error.
        assertTrue(registry.settleReply(id1, ok = false, result = null, error = ioFailure("known worker failure")))
        assertEquals(listOf("1:err:known worker failure"), settled)
        assertEquals(1, clearedTimers)
        assertEquals(2, registry.pendingCount)

        // Fatal stop terminates worker first, then settles all remaining entries (id2, id3) exactly once.
        assertTrue(
            registry.stop(ioFailure("SQLite worker closed after a fatal error.")) {
                terminatedCount++
                assertEquals(1, settled.size)
            },
        )
        assertTrue(registry.stopped)
        assertEquals(1, terminatedCount)
        assertEquals(0, registry.pendingCount)
        assertEquals(3, clearedTimers)
        assertEquals(
            listOf(
                "1:err:known worker failure",
                "2:err:SQLite worker closed after a fatal error.",
                "3:err:SQLite worker closed after a fatal error.",
            ),
            settled,
        )

        // Repeated stop, late timeouts, late replies, and new registrations are all no-ops / rejected.
        assertFalse(registry.stop(ioFailure("second stop")) { terminatedCount++ })
        assertEquals(1, terminatedCount)
        assertFalse(registry.settleFailure(id1, ioFailure("late timeout 1")))
        assertFalse(registry.settleFailure(id2, ioFailure("late timeout 2")))
        assertFalse(registry.settleReply(id3, ok = true, result = "late", error = null))
        assertNull(registry.register({}, {}, {}))
        assertEquals(3, settled.size)
        assertEquals(3, clearedTimers)
    }

    test("worker pending registry settles remaining entries on forced close and handles re-entrant stop safely") {
        val registry = SqliteWorkerPendingRegistry<String?>()
        val settled = mutableListOf<String>()
        var clearedTimers = 0

        registry.register(
            onClearTimer = { clearedTimers++ },
            onSuccess = { settled += "1:ok" },
            onFailure = { failure ->
                settled += "1:err:${failure.message}"
                // Re-entrant stop from inside onFailure (e.g., initCall failure -> failFatal) must be a no-op.
                registry.stop(ioFailure("re-entrant"))
            },
        )
        registry.register(
            onClearTimer = { clearedTimers++ },
            onSuccess = { settled += "2:ok" },
            onFailure = { failure -> settled += "2:err:${failure.message}" },
        )

        // Forced close (pagehide budget expiry or immediate close) passes reason = null.
        assertTrue(registry.stop(null))
        assertEquals(0, registry.pendingCount)
        assertEquals(2, clearedTimers)
        assertEquals(listOf("1:err:SQLite worker closed.", "2:err:SQLite worker closed."), settled)
    }

    test("fatal worker stop drains active follower serves before firing outer teardown and lock release") {
        val registry = SqliteWorkerPendingRegistry<String?>()
        val serveGate = SqliteServeDrainGate()
        val outerRpc = SqliteBatchDispatchState()
        val events = mutableListOf<String>()
        var channelClosed = false

        // Two active follower serves backed by pending worker requests.
        val finishServe1 = serveGate.enter()
        val workerReq1 = assertNotNull(
            registry.register(
                onClearTimer = {},
                onSuccess = {},
                onFailure = { failure ->
                    assertFalse(channelClosed)
                    events += "follower1:${failure.message}"
                    finishServe1()
                },
            ),
        )
        val finishServe2 = serveGate.enter()
        val workerReq2 = assertNotNull(
            registry.register(
                onClearTimer = {},
                onSuccess = {},
                onFailure = { failure ->
                    assertFalse(channelClosed)
                    events += "follower2:${failure.message}"
                    finishServe2()
                },
            ),
        )
        assertEquals(2, serveGate.activeCount)

        // Known error arrives on workerReq1 with fatal=true, followed by failFatal -> stop -> failSession.
        assertTrue(registry.settleReply(workerReq1, ok = false, result = null, error = ioFailure("rollback fatal")))
        assertEquals(1, serveGate.activeCount)

        val fatalReason = ioFailure("SQLite worker closed after a fatal error.")
        assertTrue(registry.stop(fatalReason))
        assertEquals(0, serveGate.activeCount)

        // Late timeout for workerReq2 must not re-fire anything.
        assertFalse(registry.settleFailure(workerReq2, ioFailure("SQLite worker request timed out.")))

        // Teardown triggers once activeServes reaches 0 and settles outer pending RPCs + closes channel.
        serveGate.awaitDrained {
            val outerFailure = assertNotNull(outerRpc.settleFatal("io", null, fatalReason.message))
            assertTrue(outerFailure.definitelyNotDispatched)
            channelClosed = true
            events += "teardown:lock-released"
        }
        assertTrue(channelClosed)
        assertEquals(
            listOf(
                "follower1:rollback fatal",
                "follower2:SQLite worker closed after a fatal error.",
                "teardown:lock-released",
            ),
            events,
        )
    }

    test("serve drain gate waits for asynchronous completion and invokes teardown exactly once with idempotent exits") {
        val serveGate = SqliteServeDrainGate()
        val exit1 = serveGate.enter()
        val exit2 = serveGate.enter()
        var teardownCount = 0

        serveGate.awaitDrained { teardownCount++ }
        assertEquals(0, teardownCount)
        assertEquals(2, serveGate.activeCount)

        exit1()
        exit1() // Idempotent second call must not decrement again.
        assertEquals(1, serveGate.activeCount)
        assertEquals(0, teardownCount)

        exit2()
        exit2()
        assertEquals(0, serveGate.activeCount)
        assertEquals(1, teardownCount)
    }
}
