package io.github.stream29.kodex.frontend.rpc.cache

import io.github.stream29.kodex.utils.sqlite.SqliteDurabilityPolicy
import io.github.stream29.kodex.utils.sqlite.SqliteIOException
import io.github.stream29.kodex.utils.sqlite.SqliteLocation
import io.github.stream29.kodex.utils.sqlite.SqliteOpenConfig
import io.github.stream29.kodex.utils.sqlite.SqliteRecoveryPolicy
import io.github.stream29.kodex.utils.sqlite.SqliteSchema

internal const val ClientCacheSchemaVersion: Int = 1

internal const val CreateCacheScopeTableSql: String = """
CREATE TABLE IF NOT EXISTS cache_scope (
    scope_key TEXT NOT NULL PRIMARY KEY CHECK (length(scope_key) > 0),
    backend_address TEXT NOT NULL CHECK (length(backend_address) > 0),
    backend_instance_id TEXT NOT NULL CHECK (length(backend_instance_id) > 0),
    tenant_id TEXT NOT NULL CHECK (length(tenant_id) > 0),
    user_id TEXT NOT NULL CHECK (length(user_id) > 0),
    epoch TEXT NOT NULL CHECK (length(epoch) > 0),
    updated_at_epoch_ms INTEGER NOT NULL CHECK (updated_at_epoch_ms >= 0)
) STRICT
"""

internal const val CreateHistoryEntryTableSql: String = """
CREATE TABLE IF NOT EXISTS history_entry (
    scope_key TEXT NOT NULL CHECK (length(scope_key) > 0),
    business_protocol TEXT NOT NULL CHECK (length(business_protocol) > 0),
    projection_kind TEXT NOT NULL CHECK (length(projection_kind) > 0),
    format_version INTEGER NOT NULL CHECK (format_version >= 1),
    agent_id INTEGER NOT NULL CHECK (agent_id >= 0),
    revert_clock INTEGER NOT NULL CHECK (revert_clock >= 0),
    record_key TEXT NOT NULL CHECK (length(record_key) > 0),
    anchor_commit_index INTEGER NOT NULL CHECK (anchor_commit_index > 0),
    anchor_part_index INTEGER NOT NULL CHECK (anchor_part_index >= 0),
    write_seq INTEGER NOT NULL CHECK (write_seq > 0),
    written_at_epoch_ms INTEGER NOT NULL CHECK (written_at_epoch_ms >= 0),
    expires_at_epoch_ms INTEGER NOT NULL CHECK (expires_at_epoch_ms > written_at_epoch_ms),
    logical_bytes INTEGER NOT NULL CHECK (logical_bytes > 0 AND logical_bytes <= ${ClientCacheBudget.MaxEntryBytes}),
    value_payload TEXT NOT NULL CHECK (
        length(CAST(value_payload AS BLOB)) > 0 AND
        length(CAST(value_payload AS BLOB)) <= ${ClientCacheBudget.MaxEntryBytes}
    ),
    checksum TEXT NOT NULL CHECK (length(checksum) = 16),
    PRIMARY KEY (
        scope_key,
        business_protocol,
        projection_kind,
        format_version,
        agent_id,
        revert_clock,
        record_key
    ),
    FOREIGN KEY (scope_key) REFERENCES cache_scope(scope_key) ON DELETE CASCADE
) STRICT
"""

internal const val CreateHistoryOlderLookupIndexSql: String = """
CREATE INDEX IF NOT EXISTS idx_history_entry_older_lookup
ON history_entry (
    scope_key,
    business_protocol,
    projection_kind,
    format_version,
    agent_id,
    revert_clock,
    anchor_commit_index DESC,
    anchor_part_index DESC
)
"""

internal const val CreateHistoryExpiresIndexSql: String = """
CREATE INDEX IF NOT EXISTS idx_history_entry_expires
ON history_entry (expires_at_epoch_ms)
"""

internal const val CreateHistoryWriteSeqIndexSql: String = """
CREATE INDEX IF NOT EXISTS idx_history_entry_write_seq
ON history_entry (write_seq ASC)
"""

internal val ClientCacheSqliteSchema: SqliteSchema = SqliteSchema(
    version = ClientCacheSchemaVersion,
    createStatements = listOf(
        CreateCacheScopeTableSql,
        CreateHistoryEntryTableSql,
        CreateHistoryOlderLookupIndexSql,
        CreateHistoryExpiresIndexSql,
        CreateHistoryWriteSeqIndexSql,
    ),
)

internal const val ReadinessProbeSql: String = "SELECT 1"

internal const val ReadScopeEpochSql: String =
    "SELECT epoch FROM cache_scope WHERE scope_key = ?"

internal const val InsertScopeEpochIfAbsentSql: String = """
INSERT OR IGNORE INTO cache_scope (
    scope_key,
    backend_address,
    backend_instance_id,
    tenant_id,
    user_id,
    epoch,
    updated_at_epoch_ms
) VALUES (?, ?, ?, ?, ?, ?, ?)
"""

internal const val RotateScopeEpochSql: String = """
INSERT INTO cache_scope (
    scope_key,
    backend_address,
    backend_instance_id,
    tenant_id,
    user_id,
    epoch,
    updated_at_epoch_ms
) VALUES (?, ?, ?, ?, ?, ?, ?)
ON CONFLICT (scope_key) DO UPDATE SET
    backend_address = excluded.backend_address,
    backend_instance_id = excluded.backend_instance_id,
    tenant_id = excluded.tenant_id,
    user_id = excluded.user_id,
    epoch = excluded.epoch,
    updated_at_epoch_ms = excluded.updated_at_epoch_ms
"""

internal const val DeleteScopeEntriesSql: String =
    "DELETE FROM history_entry WHERE scope_key = ?"

internal const val RotateAllScopeEpochsSql: String =
    "UPDATE cache_scope SET epoch = ? || '-' || hex(randomblob(8)), updated_at_epoch_ms = ?"

internal const val DeleteAllEntriesSql: String =
    "DELETE FROM history_entry"

internal const val SelectOlderHistoryEntriesSql: String = """
SELECT
    h.record_key,
    h.anchor_commit_index,
    h.anchor_part_index,
    h.logical_bytes,
    h.value_payload,
    h.checksum
FROM history_entry h
INNER JOIN cache_scope s ON s.scope_key = h.scope_key
WHERE s.scope_key = ?
    AND s.epoch = ?
    AND h.business_protocol = ?
    AND h.projection_kind = ?
    AND h.format_version = ?
    AND h.agent_id = ?
    AND h.revert_clock = ?
    AND h.anchor_commit_index <= ?
    AND h.expires_at_epoch_ms > ?
ORDER BY h.anchor_commit_index DESC, h.anchor_part_index DESC
LIMIT ?
"""

internal const val SelectLatestContextAxisEntrySql: String = """
SELECT
    h.revert_clock,
    h.record_key,
    h.anchor_commit_index,
    h.anchor_part_index,
    h.logical_bytes,
    h.value_payload,
    h.checksum
FROM history_entry h
INNER JOIN cache_scope s ON s.scope_key = h.scope_key
WHERE s.scope_key = ?
    AND s.epoch = ?
    AND h.business_protocol = ?
    AND h.projection_kind = ?
    AND h.format_version = ?
    AND h.agent_id = ?
    AND h.record_key = ?
    AND h.expires_at_epoch_ms > ?
ORDER BY h.revert_clock DESC, h.anchor_commit_index DESC
LIMIT 1
"""

internal const val DeleteExpiredEntriesIfEpochMatchesSql: String = """
DELETE FROM history_entry
WHERE expires_at_epoch_ms <= ?
    AND EXISTS (SELECT 1 FROM cache_scope WHERE scope_key = ? AND epoch = ?)
"""

internal const val DeleteSingleEntryIfEpochMatchesSql: String = """
DELETE FROM history_entry
WHERE scope_key = ?
    AND business_protocol = ?
    AND projection_kind = ?
    AND format_version = ?
    AND agent_id = ?
    AND revert_clock = ?
    AND record_key = ?
    AND EXISTS (SELECT 1 FROM cache_scope WHERE scope_key = ? AND epoch = ?)
"""

internal const val DeleteExactContextAxisEntryIfEpochMatchesSql: String = """
DELETE FROM history_entry
WHERE scope_key = ?
    AND business_protocol = ?
    AND projection_kind = ?
    AND format_version = ?
    AND agent_id = ?
    AND revert_clock = ?
    AND record_key = ?
    AND anchor_commit_index = ?
    AND EXISTS (SELECT 1 FROM cache_scope WHERE scope_key = ? AND epoch = ?)
"""

internal const val DeleteSupersededContextAxisEntriesIfEpochMatchesSql: String = """
DELETE FROM history_entry
WHERE scope_key = ?
    AND business_protocol = ?
    AND projection_kind = ?
    AND format_version = ?
    AND agent_id = ?
    AND record_key = ?
    AND (
        revert_clock < ?
        OR (revert_clock = ? AND anchor_commit_index < ?)
    )
    AND EXISTS (SELECT 1 FROM cache_scope WHERE scope_key = ? AND epoch = ?)
    AND NOT EXISTS (
        SELECT 1 FROM history_entry AS newer
        WHERE newer.scope_key = ?
            AND newer.business_protocol = ?
            AND newer.projection_kind = ?
            AND newer.format_version = ?
            AND newer.agent_id = ?
            AND newer.record_key = ?
            AND (
                newer.revert_clock > ?
                OR (newer.revert_clock = ? AND newer.anchor_commit_index > ?)
            )
    )
"""

internal const val UpsertContextAxisEntryMonotonicIfEpochMatchesSql: String = """
WITH input(
    scope_key,
    business_protocol,
    projection_kind,
    format_version,
    agent_id,
    revert_clock,
    record_key,
    anchor_commit_index,
    anchor_part_index,
    written_at_epoch_ms,
    expires_at_epoch_ms,
    logical_bytes,
    value_payload,
    checksum,
    expected_epoch
) AS (VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?))
INSERT INTO history_entry (
    scope_key,
    business_protocol,
    projection_kind,
    format_version,
    agent_id,
    revert_clock,
    record_key,
    anchor_commit_index,
    anchor_part_index,
    write_seq,
    written_at_epoch_ms,
    expires_at_epoch_ms,
    logical_bytes,
    value_payload,
    checksum
)
SELECT
    input.scope_key,
    input.business_protocol,
    input.projection_kind,
    input.format_version,
    input.agent_id,
    input.revert_clock,
    input.record_key,
    input.anchor_commit_index,
    input.anchor_part_index,
    COALESCE((SELECT MAX(write_seq) FROM history_entry), 0) + 1,
    input.written_at_epoch_ms,
    input.expires_at_epoch_ms,
    input.logical_bytes,
    input.value_payload,
    input.checksum
FROM input
WHERE EXISTS (
    SELECT 1 FROM cache_scope
    WHERE scope_key = input.scope_key AND epoch = input.expected_epoch
)
AND NOT EXISTS (
    SELECT 1 FROM history_entry AS existing
    WHERE existing.scope_key = input.scope_key
        AND existing.business_protocol = input.business_protocol
        AND existing.projection_kind = input.projection_kind
        AND existing.format_version = input.format_version
        AND existing.agent_id = input.agent_id
        AND existing.record_key = input.record_key
        AND (
            existing.revert_clock > input.revert_clock
            OR (
                existing.revert_clock = input.revert_clock
                AND existing.anchor_commit_index > input.anchor_commit_index
            )
        )
)
ON CONFLICT (
    scope_key,
    business_protocol,
    projection_kind,
    format_version,
    agent_id,
    revert_clock,
    record_key
) DO UPDATE SET
    anchor_commit_index = excluded.anchor_commit_index,
    anchor_part_index = excluded.anchor_part_index,
    write_seq = excluded.write_seq,
    written_at_epoch_ms = excluded.written_at_epoch_ms,
    expires_at_epoch_ms = excluded.expires_at_epoch_ms,
    logical_bytes = excluded.logical_bytes,
    value_payload = excluded.value_payload,
    checksum = excluded.checksum
WHERE excluded.anchor_commit_index > history_entry.anchor_commit_index
    OR (
        excluded.anchor_commit_index = history_entry.anchor_commit_index
        AND (
            history_entry.checksum <> excluded.checksum
            OR history_entry.logical_bytes <> excluded.logical_bytes
            OR history_entry.value_payload <> excluded.value_payload
        )
    )
"""

internal const val UpsertHistoryEntryIfEpochMatchesSql: String = """
WITH input(
    scope_key,
    business_protocol,
    projection_kind,
    format_version,
    agent_id,
    revert_clock,
    record_key,
    anchor_commit_index,
    anchor_part_index,
    written_at_epoch_ms,
    expires_at_epoch_ms,
    logical_bytes,
    value_payload,
    checksum,
    expected_epoch
) AS (VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?))
INSERT INTO history_entry (
    scope_key,
    business_protocol,
    projection_kind,
    format_version,
    agent_id,
    revert_clock,
    record_key,
    anchor_commit_index,
    anchor_part_index,
    write_seq,
    written_at_epoch_ms,
    expires_at_epoch_ms,
    logical_bytes,
    value_payload,
    checksum
)
SELECT
    input.scope_key,
    input.business_protocol,
    input.projection_kind,
    input.format_version,
    input.agent_id,
    input.revert_clock,
    input.record_key,
    input.anchor_commit_index,
    input.anchor_part_index,
    COALESCE((SELECT MAX(write_seq) FROM history_entry), 0) + 1,
    input.written_at_epoch_ms,
    input.expires_at_epoch_ms,
    input.logical_bytes,
    input.value_payload,
    input.checksum
FROM input
WHERE EXISTS (
    SELECT 1 FROM cache_scope
    WHERE scope_key = input.scope_key AND epoch = input.expected_epoch
)
ON CONFLICT (
    scope_key,
    business_protocol,
    projection_kind,
    format_version,
    agent_id,
    revert_clock,
    record_key
) DO UPDATE SET
    anchor_commit_index = excluded.anchor_commit_index,
    anchor_part_index = excluded.anchor_part_index,
    write_seq = excluded.write_seq,
    written_at_epoch_ms = excluded.written_at_epoch_ms,
    expires_at_epoch_ms = excluded.expires_at_epoch_ms,
    logical_bytes = excluded.logical_bytes,
    value_payload = excluded.value_payload,
    checksum = excluded.checksum
"""

internal const val EvictOldestBeyondBudgetIfEpochMatchesSql: String = """
DELETE FROM history_entry
WHERE rowid IN (
    SELECT rowid
    FROM (
        SELECT
            rowid,
            ROW_NUMBER() OVER (ORDER BY write_seq DESC, rowid DESC) AS newest_rank,
            SUM(logical_bytes) OVER (
                ORDER BY write_seq DESC, rowid DESC
                ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
            ) AS cumulative_bytes
        FROM history_entry
    )
    WHERE newest_rank > ? OR cumulative_bytes > ?
)
AND EXISTS (SELECT 1 FROM cache_scope WHERE scope_key = ? AND epoch = ?)
"""

internal const val IncrementalVacuumStepSql: String = "PRAGMA incremental_vacuum(64)"

internal fun ClientCacheAccountScope.canonicalScopeKey(): String =
    encodeLengthPrefixedFields(
        backendAddress,
        backendInstanceId,
        tenantId.value,
        userId.value,
    )

internal fun encodeLengthPrefixedFields(vararg fields: String): String = buildString {
    for ((index, field) in fields.withIndex()) {
        if (index > 0) append('|')
        append(field.length)
        append(':')
        append(field)
    }
}

internal fun toSqliteOpenConfig(config: ClientCacheOpenConfig): SqliteOpenConfig {
    val (location, recovery) = when (val target = config.location) {
        ClientCacheLocation.Memory -> SqliteLocation.Memory to SqliteRecoveryPolicy.Strict
        is ClientCacheLocation.BrowserPersistent -> SqliteLocation.Persistent(
            name = ClientCacheDatabaseName,
            nativeFilePath = ClientCacheDatabaseFileName,
            browserPoolDirectory = target.poolDirectory,
        ) to SqliteRecoveryPolicy.Rebuild
        is ClientCacheLocation.NativePersistent -> SqliteLocation.Persistent(
            name = ClientCacheDatabaseName,
            nativeFilePath = target.filePath,
            browserPoolDirectory = ClientCacheBrowserPoolDirectory,
        ) to SqliteRecoveryPolicy.Strict
    }
    return SqliteOpenConfig(
        location = location,
        schema = ClientCacheSqliteSchema,
        durability = SqliteDurabilityPolicy.Normal,
        recovery = recovery,
        incrementalVacuum = true,
        flushOnPageHide = false,
    )
}

internal fun isStrictDisableFailure(failure: Throwable, recovery: SqliteRecoveryPolicy): Boolean {
    if (recovery != SqliteRecoveryPolicy.Strict) return false
    var current: Throwable? = failure
    while (current != null) {
        if (current is SqliteIOException.InvalidResult) {
            return false
        }
        val message = current.message?.lowercase().orEmpty()
        if (
            "database disk image is malformed" in message ||
            "file is not a database" in message ||
            "unsupported sqlite schema version" in message ||
            "sqlite_corrupt" in message ||
            "sqlite_notadb" in message ||
            "corrupt" in message
        ) {
            return true
        }
        current = current.cause?.takeIf { it !== current }
    }
    return false
}
