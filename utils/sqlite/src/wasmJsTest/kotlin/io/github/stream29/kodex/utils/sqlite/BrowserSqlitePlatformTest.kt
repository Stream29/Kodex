@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.utils.sqlite

import de.infix.testBalloon.framework.core.testSuite
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.await

internal actual suspend fun withTempPersistentLocation(
    name: String,
    block: suspend (SqliteLocation.Persistent) -> Unit,
) {
    val poolDir = ".kodex-sqlite-test-$name-${Uuid.random()}"
    val location = SqliteLocation.Persistent(
        name = name,
        nativeFilePath = "/unused-in-browser/$name.db",
        browserPoolDirectory = poolDir,
    )
    try {
        block(location)
    } finally {
        clearTestOpfsPool(poolDir).await<JsAny?>()
    }
}

internal actual suspend fun corruptPersistentDatabase(location: SqliteLocation.Persistent) {
    corruptTestOpfsPool(location.browserPoolDirectory).await<JsAny?>()
}

val browserSqlitePlatformTest by testSuite {
    val schema = SqliteSchema(
        version = 1,
        createStatements = listOf(
            """
            CREATE TABLE records (
                id INTEGER PRIMARY KEY,
                big INTEGER NOT NULL,
                txt TEXT NOT NULL,
                raw BLOB NOT NULL
            ) STRICT
            """.trimIndent(),
        ),
    )

    test("multi-tab leader election preserves BigInt, Uint8Array, NUL text, structured errors, and hands off on leader exit") {
        withTempPersistentLocation("multi-tab") { location ->
            val config = SqliteOpenConfig(
                location = location,
                schema = schema,
                durability = SqliteDurabilityPolicy.Full,
                recovery = SqliteRecoveryPolicy.Strict,
            )
            val leader = BrowserSqliteDatabase(config, coordinate = true)
            val follower = BrowserSqliteDatabase(config, coordinate = true)
            try {
                // Prime leader so it wins navigator.locks before follower opens.
                val leaderRes = leader.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO records (id, big, txt, raw) VALUES (?, ?, ?, ?)",
                            listOf(
                                SqlValue.Int64(1L),
                                SqlValue.Int64(Long.MIN_VALUE),
                                SqlValue.Text("leader\u0000中文"),
                                SqlValue.Blob(byteArrayOf(0, 7, -1)),
                            ),
                        ),
                    ),
                    transactional = true,
                )
                assertEquals(SqliteDurability.Persistent, leaderRes.durability)

                // Follower executes through BroadcastChannel to Leader Worker.
                val payload = "follower\u0000汉字\u0000end"
                val blob = byteArrayOf(0x00, 0x10, 0x7F, -128, -1)
                val followerWrite = follower.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO records (id, big, txt, raw) VALUES (?, ?, ?, ?)",
                            listOf(
                                SqlValue.Int64(2L),
                                SqlValue.Int64(Long.MAX_VALUE),
                                SqlValue.Text(payload),
                                SqlValue.Blob(blob),
                            ),
                        ),
                        SqlStatement.Query("SELECT id, big, txt, raw FROM records ORDER BY id"),
                    ),
                    transactional = true,
                )
                assertEquals(SqliteDurability.Persistent, followerWrite.durability)
                val rows = followerWrite.results[1]
                assertEquals(2, rows.size)
                assertEquals(Long.MIN_VALUE, rows[0].getLong(1))
                assertEquals("leader\u0000中文", rows[0].getString(2))
                assertContentEquals(byteArrayOf(0, 7, -1), rows[0].getBlob(3))
                assertEquals(Long.MAX_VALUE, rows[1].getLong(1))
                assertEquals(payload, rows[1].getString(2))
                assertContentEquals(blob, rows[1].getBlob(3))

                // Deterministic constraint error must propagate structurally across BroadcastChannel.
                assertFailsWith<SqliteConstraintException> {
                    follower.execute(
                        "INSERT INTO records (id, big, txt, raw) VALUES (?, ?, ?, ?)",
                        listOf(
                            SqlValue.Int64(1L),
                            SqlValue.Int64(0L),
                            SqlValue.Text("dup"),
                            SqlValue.Blob(byteArrayOf()),
                        ),
                    )
                }

                // Close leader; follower must take over the lock and keep serving persistently.
                leader.closeAsync()
                realDelayMillis(100).await<JsAny?>()
                val handoffWrite = follower.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO records (id, big, txt, raw) VALUES (?, ?, ?, ?)",
                            listOf(
                                SqlValue.Int64(3L),
                                SqlValue.Int64(42L),
                                SqlValue.Text("after-handoff"),
                                SqlValue.Blob(byteArrayOf(9)),
                            ),
                        ),
                    ),
                    transactional = true,
                )
                assertEquals(SqliteDurability.Persistent, handoffWrite.durability)
            } finally {
                leader.closeAsync()
                follower.closeAsync()
            }

            // Reopen fresh to confirm all 3 rows persisted to OPFS.
            openSqliteDatabase(config).useAsync { reopened ->
                assertEquals(3L, reopened.query("SELECT COUNT(*) FROM records").single().getLong(0))
            }
        }
    }

    test("follower write batch is never replayed on RPC timeout or leader disconnect") {
        val poolDir = ".kodex-sqlite-test-noreplay-${Uuid.random()}"
        val location = SqliteLocation.Persistent(
            name = "noreplay",
            nativeFilePath = "/unused/noreplay.db",
            browserPoolDirectory = poolDir,
        )
        val config = SqliteOpenConfig(
            location = location,
            schema = schema,
            durability = SqliteDurabilityPolicy.Normal,
            recovery = SqliteRecoveryPolicy.Rebuild,
        )

        // Scenario A: Leader accepts rpc-req and stalls past rpcTimeoutMillis -> fails once, zero replay.
        val silentLeader = startSilentFakeLeader(poolDir, closeOnFirstRequest = false).await<JsAny>()
        val dbTimeout = BrowserSqliteDatabase(config, coordinate = true, rpcTimeoutMillis = 350)
        try {
            assertFailsWith<SqliteIOException> {
                dbTimeout.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO records (id, big, txt, raw) VALUES (?, ?, ?, ?)",
                            listOf(SqlValue.Int64(1), SqlValue.Int64(1), SqlValue.Text("once"), SqlValue.Blob(byteArrayOf())),
                        ),
                    ),
                    transactional = true,
                )
            }
            assertEquals(1, getFakeLeaderRequestCount(silentLeader))
        } finally {
            dbTimeout.closeAsync()
            stopFakeLeader(silentLeader).await<JsAny?>()
        }

        // Scenario B: Leader disconnects (leader-closing) mid-flight -> fails immediately, zero replay.
        val droppingLeader = startSilentFakeLeader(poolDir, closeOnFirstRequest = true).await<JsAny>()
        val dbDrop = BrowserSqliteDatabase(config, coordinate = true, rpcTimeoutMillis = 2000)
        try {
            assertFailsWith<SqliteIOException> {
                dbDrop.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO records (id, big, txt, raw) VALUES (?, ?, ?, ?)",
                            listOf(SqlValue.Int64(2), SqlValue.Int64(2), SqlValue.Text("drop"), SqlValue.Blob(byteArrayOf())),
                        ),
                    ),
                    transactional = true,
                )
            }
            assertEquals(1, getFakeLeaderRequestCount(droppingLeader))
        } finally {
            dbDrop.closeAsync()
            stopFakeLeader(droppingLeader).await<JsAny?>()
            clearTestOpfsPool(poolDir).await<JsAny?>()
        }
    }

    test("flushOnPageHide=false skips state flush hooks yet immediately releases navigator.locks on pagehide") {
        withTempPersistentLocation("cache-pagehide") { location ->
            val config = SqliteOpenConfig(
                location = location,
                schema = schema,
                durability = SqliteDurabilityPolicy.Normal,
                recovery = SqliteRecoveryPolicy.Rebuild,
                flushOnPageHide = false,
            )
            val db = openSqliteDatabase(config)
            val spyToken = registerStateFlushSpy()
            try {
                val res = db.exec(
                    listOf(SqlStatement.Query("SELECT 1")),
                    transactional = false,
                )
                assertEquals(SqliteDurability.Persistent, res.durability)
                assertFalse(
                    isLockImmediatelyAvailable(location.browserPoolDirectory).await<JsAny>().toString().toBoolean(),
                    "Expected leader lock to be held before pagehide.",
                )

                dispatchPageHideEvent()
                realDelayMillis(80).await<JsAny?>()

                assertFalse(wasStateFlushSpyCalled(spyToken), "flushOnPageHide=false must not invoke state flush hooks.")
                assertTrue(
                    isLockImmediatelyAvailable(location.browserPoolDirectory).await<JsAny>().toString().toBoolean(),
                    "Expected leader lock to be released immediately on pagehide even when flushOnPageHide=false.",
                )
            } finally {
                unregisterStateFlushSpy(spyToken)
                db.closeAsync()
            }
        }
    }

    test("falls back to InMemory durability when OPFS SAHPool VFS installation fails") {
        val blockedDir = ".kodex-sqlite-test-no-opfs-${Uuid.random()}"
        createBlockingOpfsFile(blockedDir).await<JsAny?>()
        try {
            val config = SqliteOpenConfig(
                location = SqliteLocation.Persistent(
                    name = "fallback",
                    nativeFilePath = "/unused/fallback.db",
                    browserPoolDirectory = blockedDir,
                ),
                schema = schema,
                durability = SqliteDurabilityPolicy.Full,
                recovery = SqliteRecoveryPolicy.Strict,
            )
            openSqliteDatabase(config).useAsync { db ->
                val res = db.exec(
                    listOf(
                        SqlStatement.Execute(
                            "INSERT INTO records (id, big, txt, raw) VALUES (?, ?, ?, ?)",
                            listOf(SqlValue.Int64(1), SqlValue.Int64(99), SqlValue.Text("mem"), SqlValue.Blob(byteArrayOf(1))),
                        ),
                        SqlStatement.Query("SELECT txt FROM records WHERE id = 1"),
                    ),
                    transactional = true,
                )
                assertEquals(SqliteDurability.InMemory, res.durability)
                assertEquals("mem", res.results[1].single().getString(0))
            }
        } finally {
            removeOpfsEntry(blockedDir).await<JsAny?>()
        }
    }
}

@JsFun("""async (poolDir) => {
    const lockName = poolDir.startsWith('.kodex-local-sqlite-v1')
        ? 'kodex-local-sqlite-leader-v1' + poolDir.slice('.kodex-local-sqlite-v1'.length)
        : 'kodex-sqlite-leader-v2:' + poolDir;
    await navigator.locks.request(lockName, async () => {
        const root = await navigator.storage.getDirectory();
        for (let attempt = 0; attempt < 25; attempt++) {
            try {
                await root.removeEntry(poolDir, { recursive: true });
                return;
            } catch (error) {
                if (error.name === 'NotFoundError') return;
                if (error.name === 'NoModificationAllowedError' && attempt < 24) {
                    await new Promise((r) => setTimeout(r, 50));
                    continue;
                }
                throw error;
            }
        }
    });
}""")
private external fun clearTestOpfsPool(poolDir: String): Promise<JsAny?>

@JsFun("""async (poolDir) => {
    const lockName = poolDir.startsWith('.kodex-local-sqlite-v1')
        ? 'kodex-local-sqlite-leader-v1' + poolDir.slice('.kodex-local-sqlite-v1'.length)
        : 'kodex-sqlite-leader-v2:' + poolDir;
    await navigator.locks.request(lockName, async () => {
        const root = await navigator.storage.getDirectory();
        const dir = await root.getDirectoryHandle(poolDir);
        // OpfsSAHPool stores SQLite DB content starting at byte offset 4096 inside opaque files.
        const opaque = await dir.getDirectoryHandle('.opaque');
        const garbage = new TextEncoder().encode('NOT-A-VALID-SQLITE-HEADER-CORRUPTED-BY-TEST');
        for await (const [, handle] of opaque.entries()) {
            if (handle.kind !== 'file') continue;
            const writable = await handle.createWritable({ keepExistingData: true });
            try {
                await writable.write({ type: 'write', position: 4096, data: garbage });
            } finally {
                await writable.close();
            }
        }
    });
}""")
private external fun corruptTestOpfsPool(poolDir: String): Promise<JsAny?>

@JsFun("""async (poolDir, closeOnFirstRequest) => {
    const lockName = 'kodex-sqlite-leader-v2:' + poolDir;
    const channelName = 'kodex-sqlite-v2:' + poolDir;
    const state = { count: 0, release: null, channel: null, lockPromise: null };
    const acquired = new Promise((resolveAcquired) => {
        state.lockPromise = navigator.locks.request(lockName, { mode: 'exclusive' }, async () => {
            const held = new Promise((resolveHeld) => { state.release = resolveHeld; });
            const epoch = 'fake-leader-' + Math.random();
            const ch = new BroadcastChannel(channelName);
            state.channel = ch;
            ch.onmessage = ({ data }) => {
                if (data?.type === 'leader-ping') {
                    ch.postMessage({ type: 'leader-ready', epoch });
                } else if (data?.type === 'rpc-req') {
                    state.count++;
                    if (closeOnFirstRequest) {
                        ch.postMessage({ type: 'leader-closing', epoch });
                    }
                }
            };
            resolveAcquired();
            await held;
            ch.close();
        });
    });
    await acquired;
    return state;
}""")
private external fun startSilentFakeLeader(poolDir: String, closeOnFirstRequest: Boolean): Promise<JsAny>

@JsFun("(state) => state.count")
private external fun getFakeLeaderRequestCount(state: JsAny): Int

@JsFun("""async (state) => {
    state.release?.();
    await state.lockPromise;
}""")
private external fun stopFakeLeader(state: JsAny): Promise<JsAny?>

@JsFun("""() => {
    let handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
    if (!(handlers instanceof Set)) {
        handlers = new Set(Array.isArray(handlers) ? handlers : []);
        globalThis.__kodexLocalSqliteBeforePageHideFlush = handlers;
    }
    const token = { called: false, fn: null };
    token.fn = () => { token.called = true; return Promise.resolve(); };
    handlers.add(token.fn);
    return token;
}""")
private external fun registerStateFlushSpy(): JsAny

@JsFun("(token) => Boolean(token.called)")
private external fun wasStateFlushSpyCalled(token: JsAny): Boolean

@JsFun("""(token) => {
    const handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
    if (handlers instanceof Set) handlers.delete(token.fn);
}""")
private external fun unregisterStateFlushSpy(token: JsAny)

@JsFun("() => { window.dispatchEvent(new Event('pagehide')); }")
private external fun dispatchPageHideEvent()

@JsFun("(ms) => new Promise((resolve) => setTimeout(() => resolve(null), ms))")
private external fun realDelayMillis(ms: Int): Promise<JsAny?>

@JsFun("""async (poolDir) => {
    const lockName = 'kodex-sqlite-leader-v2:' + poolDir;
    const available = await navigator.locks.request(lockName, { mode: 'exclusive', ifAvailable: true }, (lock) => Boolean(lock));
    return String(available);
}""")
private external fun isLockImmediatelyAvailable(poolDir: String): Promise<JsAny>

@JsFun("""async (name) => {
    const root = await navigator.storage.getDirectory();
    try { await root.removeEntry(name, { recursive: true }); } catch {}
    await root.getFileHandle(name, { create: true });
}""")
private external fun createBlockingOpfsFile(name: String): Promise<JsAny?>

@JsFun("""async (name) => {
    const root = await navigator.storage.getDirectory();
    try { await root.removeEntry(name, { recursive: true }); } catch {}
}""")
private external fun removeOpfsEntry(name: String): Promise<JsAny?>
