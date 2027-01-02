package io.github.stream29.kodex.utils.sqlite

internal const val LOCAL_SQLITE_POOL_PREFIX: String = ".kodex-local-sqlite-v1"
internal const val BROWSER_WORKER_TIMEOUT_MILLIS: Int = 10_000
internal const val BROWSER_RPC_TIMEOUT_MILLIS: Int = 6_500
internal const val BROWSER_GRACEFUL_CLOSE_TIMEOUT_MILLIS: Int = 500
internal const val BROWSER_PAGE_HIDE_DRAIN_MILLIS: Double = 350.0
internal const val BROWSER_PAGE_HIDE_MAX_DRAIN_ROUNDS: Int = 4

private val hex64LowerRegex = Regex("^[0-9a-f]{64}$")
private val prodWorkerManifestUrlRegex = Regex("^sqlite/[0-9a-f]{64}/kodex-sqlite\\.worker\\.js$")
private val prodWorkerAttrRegex = Regex("^\\./sqlite/[0-9a-f]{64}/kodex-sqlite\\.worker\\.js$")

internal fun browserLeaderLockName(poolDirectory: String): String =
    if (poolDirectory.startsWith(LOCAL_SQLITE_POOL_PREFIX)) "kodex-local-sqlite-leader-v1${poolDirectory.removePrefix(LOCAL_SQLITE_POOL_PREFIX)}"
    else "kodex-sqlite-leader-v2:$poolDirectory"

internal fun browserBroadcastChannelName(poolDirectory: String): String = "kodex-sqlite-v2:$poolDirectory"
internal fun isHex64Lower(value: String?): Boolean = value != null && hex64LowerRegex.matches(value)

internal enum class SqliteWorkerErrorKind(val wireName: String) {
    Constraint("constraint"), StorageFull("storage_full"), Corrupt("corrupt"), InvalidResult("invalid_result"), Io("io")
}

internal fun parseSqliteWorkerErrorKind(raw: String?): SqliteWorkerErrorKind = when (raw) {
    "constraint" -> SqliteWorkerErrorKind.Constraint
    "storage_full" -> SqliteWorkerErrorKind.StorageFull
    "corrupt" -> SqliteWorkerErrorKind.Corrupt
    "invalid_result" -> SqliteWorkerErrorKind.InvalidResult
    else -> SqliteWorkerErrorKind.Io
}

internal fun classifySqlitePrimaryErrorCode(sqliteCode: Int?): SqliteWorkerErrorKind = when (sqliteCode?.and(0xFF)) {
    19 -> SqliteWorkerErrorKind.Constraint
    13 -> SqliteWorkerErrorKind.StorageFull
    11, 26 -> SqliteWorkerErrorKind.Corrupt
    else -> SqliteWorkerErrorKind.Io
}

internal data class SqliteBatchFailure(
    val kind: SqliteWorkerErrorKind = SqliteWorkerErrorKind.Io,
    val sqliteCode: Int? = null,
    val message: String,
    val definitelyNotDispatched: Boolean = false,
)

internal fun ioFailure(message: String, definitelyNotDispatched: Boolean = false): SqliteBatchFailure =
    SqliteBatchFailure(SqliteWorkerErrorKind.Io, null, message, definitelyNotDispatched)

internal fun SqliteBatchFailure.toSqliteException(): RuntimeException = when (kind) {
    SqliteWorkerErrorKind.Constraint -> SqliteConstraintException(message)
    SqliteWorkerErrorKind.StorageFull -> SqliteStorageFullException(message)
    SqliteWorkerErrorKind.InvalidResult -> SqliteIOException.InvalidResult(message, definitelyNotDispatched)
    SqliteWorkerErrorKind.Corrupt, SqliteWorkerErrorKind.Io -> SqliteIOException(message, null, definitelyNotDispatched)
}

internal fun beforeDispatchFailure(
    rawKind: String?,
    rawMessage: String?,
    fallbackMessage: String = "SQLite initialization failed.",
): SqliteBatchFailure = SqliteBatchFailure(
    kind = if (rawKind == SqliteWorkerErrorKind.InvalidResult.wireName) SqliteWorkerErrorKind.InvalidResult else SqliteWorkerErrorKind.Io,
    message = rawMessage?.takeIf(String::isNotEmpty) ?: fallbackMessage,
    definitelyNotDispatched = true,
)

internal sealed interface SqliteLeaderReadyDecision {
    data object Ignore : SqliteLeaderReadyDecision
    data class Dispatch(val targetEpoch: String) : SqliteLeaderReadyDecision
    data object KeepWaiting : SqliteLeaderReadyDecision
    data class Fail(val failure: SqliteBatchFailure) : SqliteLeaderReadyDecision
}

internal sealed interface SqliteLeaderClosingDecision {
    data object Ignore : SqliteLeaderClosingDecision
    data object KeepWaiting : SqliteLeaderClosingDecision
    data class Fail(val failure: SqliteBatchFailure) : SqliteLeaderClosingDecision
}

internal class SqliteBatchDispatchState {
    var dispatchedEpoch: String? = null; private set
    var settled: Boolean = false; private set

    fun markDispatched(targetEpoch: String): Boolean {
        if (settled || dispatchedEpoch != null) return false
        dispatchedEpoch = targetEpoch
        return true
    }

    fun onLeaderReady(newLeaderEpoch: String): SqliteLeaderReadyDecision {
        if (settled) return SqliteLeaderReadyDecision.Ignore
        return when (dispatchedEpoch) {
            null -> { dispatchedEpoch = newLeaderEpoch; SqliteLeaderReadyDecision.Dispatch(newLeaderEpoch) }
            newLeaderEpoch -> SqliteLeaderReadyDecision.KeepWaiting
            else -> {
                settled = true
                SqliteLeaderReadyDecision.Fail(ioFailure("SQLite leader changed after batch dispatch; commit outcome is unknown."))
            }
        }
    }

    fun onLeaderClosing(closingEpoch: String): SqliteLeaderClosingDecision {
        if (settled) return SqliteLeaderClosingDecision.Ignore
        if (dispatchedEpoch != closingEpoch) return SqliteLeaderClosingDecision.KeepWaiting
        settled = true
        return SqliteLeaderClosingDecision.Fail(ioFailure("SQLite leader closed while batch was in flight; commit outcome is unknown."))
    }

    fun canAcceptRpcResponse(): Boolean = !settled && dispatchedEpoch != null

    fun cancelBeforeDispatch(): Boolean {
        if (settled || dispatchedEpoch != null) return false
        settled = true
        return true
    }

    fun settleSuccess(): Boolean {
        if (settled) return false
        settled = true
        return true
    }

    fun settleInvalidResult(message: String): SqliteBatchFailure? {
        if (settled) return null
        settled = true
        return SqliteBatchFailure(SqliteWorkerErrorKind.InvalidResult, null, message, false)
    }

    fun settleFailure(
        rawKind: String?,
        sqliteCode: Int?,
        rawMessage: String?,
        fallbackMessage: String = "SQLite operation failed.",
    ): SqliteBatchFailure? {
        if (settled) return null
        settled = true
        if (dispatchedEpoch == null) return beforeDispatchFailure(rawKind, rawMessage, fallbackMessage)
        return SqliteBatchFailure(
            kind = parseSqliteWorkerErrorKind(rawKind),
            sqliteCode = sqliteCode,
            message = rawMessage?.takeIf(String::isNotEmpty) ?: fallbackMessage,
            definitelyNotDispatched = false,
        )
    }

    fun settleTimeout(): SqliteBatchFailure? = settleFailure(
        SqliteWorkerErrorKind.Io.wireName,
        null,
        if (dispatchedEpoch == null) "SQLite RPC timed out before leader dispatch."
        else "SQLite RPC timed out without response; commit outcome is unknown.",
    )

    fun settleClosed(): SqliteBatchFailure? = settleFailure(SqliteWorkerErrorKind.Io.wireName, null, "SQLite database is closed.")
    fun settleFatal(rawKind: String?, sqliteCode: Int?, rawMessage: String?): SqliteBatchFailure? =
        settleFailure(rawKind, sqliteCode, rawMessage, "SQLite session failed.")
}

/**
 * Tracks in-flight SQLite Worker requests so every pending entry settles exactly once across
 * normal replies, timeouts, post failures, fatal crashes, and forced closes, clearing timers
 * before invoking callbacks and ignoring late arrivals.
 */
internal class SqliteWorkerPendingRegistry<T> {
    private class Entry<T>(
        val onClearTimer: () -> Unit,
        val onSuccess: (T) -> Unit,
        val onFailure: (SqliteBatchFailure) -> Unit,
        var settled: Boolean = false,
    )

    private val pending = LinkedHashMap<Int, Entry<T>>()
    private var seq: Int = 0
    var stopped: Boolean = false
        private set

    val pendingCount: Int
        get() = pending.size

    fun register(
        onClearTimer: () -> Unit,
        onSuccess: (T) -> Unit,
        onFailure: (SqliteBatchFailure) -> Unit,
    ): Int? {
        if (stopped) return null
        val id = ++seq
        pending[id] = Entry(onClearTimer, onSuccess, onFailure)
        return id
    }

    fun settleReply(id: Int, ok: Boolean?, result: T, error: SqliteBatchFailure?): Boolean {
        val entry = pending.remove(id) ?: return false
        if (entry.settled) return false
        entry.settled = true
        runCatching { entry.onClearTimer() }
        when (ok) {
            true -> entry.onSuccess(result)
            false -> entry.onFailure(error ?: ioFailure("SQLite worker operation failed."))
            null -> entry.onFailure(
                SqliteBatchFailure(SqliteWorkerErrorKind.InvalidResult, null, "Invalid SQLite worker response."),
            )
        }
        return true
    }

    fun settleFailure(id: Int, failure: SqliteBatchFailure): Boolean {
        val entry = pending.remove(id) ?: return false
        if (entry.settled) return false
        entry.settled = true
        runCatching { entry.onClearTimer() }
        entry.onFailure(failure)
        return true
    }

    fun stop(reason: SqliteBatchFailure?, beforeSettle: () -> Unit = {}): Boolean {
        if (stopped) return false
        stopped = true
        beforeSettle()
        val failure = reason ?: ioFailure("SQLite worker closed.")
        val snapshot = pending.entries.map { it.key to it.value }
        for ((id, entry) in snapshot) {
            if (pending.remove(id) === entry && !entry.settled) {
                entry.settled = true
                runCatching { entry.onClearTimer() }
                entry.onFailure(failure)
            }
        }
        pending.clear()
        return true
    }
}

/**
 * Tracks active leader `serve()` tasks so fatal teardown waits until follower responses settle
 * (while the BroadcastChannel is still open) and fires exactly once when active count hits zero.
 */
internal class SqliteServeDrainGate {
    var activeCount: Int = 0
        private set
    private var onDrained: (() -> Unit)? = null

    fun enter(): () -> Unit {
        activeCount += 1
        var exited = false
        return {
            if (!exited) {
                exited = true
                activeCount -= 1
                if (activeCount == 0) {
                    val callback = onDrained
                    onDrained = null
                    callback?.invoke()
                }
            }
        }
    }

    fun awaitDrained(callback: () -> Unit) {
        if (activeCount == 0) {
            callback()
            return
        }
        val previous = onDrained
        if (previous == null) {
            onDrained = callback
        } else {
            onDrained = {
                previous()
                callback()
            }
        }
    }
}

internal fun validateDeploymentBaseUrlComponents(
    currentOrigin: String?,
    rawBase: String?,
    parsedProtocol: String,
    parsedOrigin: String,
    parsedUsername: String,
    parsedPassword: String,
    parsedPathname: String,
    parsedSearch: String,
    parsedHash: String,
): String {
    check(!currentOrigin.isNullOrEmpty() && currentOrigin != "null") { "Browser location origin is unavailable." }
    check(!rawBase.isNullOrEmpty() && rawBase == rawBase.trim() && rawBase.none { it.isISOControl() || it.isWhitespace() }) {
        "Browser deployment base URL (kodexBrowserAuth.baseUrl) is missing or invalid."
    }
    check(!rawBase.endsWith("/") && '?' !in rawBase && '#' !in rawBase && '\\' !in rawBase) {
        "Browser deployment base URL must not contain a trailing slash, query, fragment, or backslash."
    }
    check(
        (parsedProtocol == "http:" || parsedProtocol == "https:") &&
            parsedUsername.isEmpty() && parsedPassword.isEmpty() && parsedSearch.isEmpty() && parsedHash.isEmpty(),
    ) { "Browser deployment base URL must be a clean http(s) URL without credentials, query, or fragment." }
    check(parsedOrigin == currentOrigin) { "Browser deployment base URL is not same-origin with current location." }
    val basePrefix = if (parsedPathname == "/") "" else parsedPathname
    check(!basePrefix.endsWith("/")) { "Browser deployment base path must not end with a slash." }
    return "$parsedOrigin$basePrefix/"
}

internal fun resolveSqliteWorkerRelativePath(
    assetMode: String?,
    manifestRaw: String?,
    manifestValidProduction: Boolean,
    manifestSqliteWorkerUrls: List<String>,
    dataSqliteWorker: String?,
): String {
    val mode = assetMode?.trim()
    val rawManifest = manifestRaw?.trim()
    val attr = dataSqliteWorker?.trim()
    return when (mode) {
        "production" -> {
            check(!rawManifest.isNullOrEmpty() && rawManifest != "{}" && manifestValidProduction) {
                "Production SQLite worker requires a valid non-empty embedded manifest."
            }
            check(manifestSqliteWorkerUrls.size == 1) {
                "Embedded manifest must contain exactly one sqlite-worker entry, found ${manifestSqliteWorkerUrls.size}."
            }
            val manifestUrl = manifestSqliteWorkerUrls.single()
            check(prodWorkerManifestUrlRegex.matches(manifestUrl)) { "Invalid production manifest sqlite-worker URL: '$manifestUrl'." }
            check(attr != null && prodWorkerAttrRegex.matches(attr)) { "Missing or invalid production data-sqlite-worker attribute." }
            check(attr == "./$manifestUrl") { "Production data-sqlite-worker does not match embedded manifest sqlite-worker URL." }
            attr
        }
        "development" -> {
            check(rawManifest == "{}") { "Development SQLite worker requires an empty embedded manifest '{}'." }
            check(attr.isNullOrEmpty() || attr == "./kodex-sqlite.worker.js") {
                "Contradictory data-sqlite-worker attribute in development mode: '$attr'."
            }
            "./kodex-sqlite.worker.js"
        }
        else -> throw IllegalStateException("Missing or unsupported data-asset-mode for SQLite worker: '${mode.orEmpty()}'.")
    }
}
