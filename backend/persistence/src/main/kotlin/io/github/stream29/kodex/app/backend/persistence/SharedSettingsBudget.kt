package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.schema.PostgresSchemaVersion
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import java.sql.Connection
import java.sql.ResultSet

internal const val SharedSettingsLayerMaxBytes: Int = 1024 * 1024

// Revisions are not part of the stored layer's budget. The actual request still has its own limit.
internal fun userLayerBytes(patch: SharedSettingsPatch, rejected: List<AgentCwd>, custom: List<AgentCwd>): Int =
    BusinessJson.encode(
        CompareAndSetUserSettingsRequest.serializer(), CompareAndSetUserSettingsRequest(0, patch, rejected, custom),
    ).encodeToByteArray().size

internal fun tenantLayerBytes(patch: SharedSettingsPatch, dirs: List<AgentCwd>): Int =
    BusinessJson.encode(
        CompareAndSetTenantSettingsRequest.serializer(), CompareAndSetTenantSettingsRequest(0, patch, dirs),
    ).encodeToByteArray().size

/**
 * Check both complete layers in one read-only snapshot before switching writers.
 * Reports only invalid rows (null bytes if unreadable). An incomplete scan throws.
 */
public fun preflightSharedSettings(
    database: PostgresDatabase,
    report: (scope: ResourceScope, key: String, revision: Long, bytes: Int?) -> Unit,
): Boolean = database.transaction {
    val jdbc = connection.connection as Connection
    val schema = quotePostgresIdentifier(database.schema)
    jdbc.createStatement().use { statement ->
        statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
        // Fail rather than silently certifying a subset if row policies are in effect.
        statement.execute("SET LOCAL row_security = off")
        statement.executeQuery("SELECT current_database(), current_schema(), singleton, version FROM $schema.schema_version")
            .use { row ->
                check(row.next() && row.getString(1) == database.config.database && row.getString(2) == database.schema)
                check(row.getBoolean(3) && row.getInt(4) == PostgresSchemaVersion && !row.next())
            }
    }
    var valid = true
    fun scan(scope: ResourceScope, query: String, measure: ResultSet.(SharedSettingsPatch) -> Int) {
        jdbc.prepareStatement(query).use { statement ->
            // A forward-only PostgreSQL cursor fetches bounded batches in primary key order.
            statement.fetchSize = 4
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val bytes = try {
                        rows.measure(decodeSettingsPatch(requireNotNull(rows.getString(3))))
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    if (bytes == null || bytes > SharedSettingsLayerMaxBytes) {
                        valid = false
                        report(scope, rows.getString(1), rows.getLong(2), bytes)
                    }
                }
            }
        }
    }
    scan(
        ResourceScope.User,
        """SELECT user_id, revision, settings_json, rejected_tenant_context_dirs_json, custom_context_dirs_json
           FROM $schema.user_shared_settings ORDER BY user_id""",
    ) { patch -> userLayerBytes(patch, decodeSettingsDirsStrict(requireNotNull(getString(4))), decodeSettingsDirsStrict(requireNotNull(getString(5)))) }
    scan(
        ResourceScope.Tenant,
        "SELECT tenant_id, revision, settings_json, context_dirs_json FROM $schema.tenant_shared_settings ORDER BY tenant_id",
    ) { patch -> tenantLayerBytes(patch, decodeSettingsDirsStrict(requireNotNull(getString(4)))) }
    valid
}
