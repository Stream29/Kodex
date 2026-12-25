package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.schema.requireCloudSettingsSchema
import io.github.stream29.kodex.backend.http.serializationDiagnostic
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration.StreamableHttp
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import java.sql.Connection
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.selectAll

private val settingsLogger = KotlinLogging.logger {}
private val cloudSettingsJson = Json { encodeDefaults = true }

/** Equal merges skip the settings CAS. Hold its row until the attempt is settled instead. */
internal fun JdbcTransaction.lockMcpServer(name: String): StreamableHttp? =
    (connection.connection as Connection).prepareStatement(
        "SELECT backend_json FROM cloud_settings WHERE singleton_key=1 FOR SHARE",
    ).use { statement ->
        statement.executeQuery().use { rows ->
            if (!rows.next()) null
            else cloudSettingsJson.decodeFromString<BackendSettings>(rows.getString(1)).mcpServers[name] as? StreamableHttp
        }
    }

internal class SettingsRows(
    internal val database: PostgresDatabase,
    private val redis: SharedRedisClient? = null,
    private val namespace: String = "",
    private val onMcpLiveChanged: suspend () -> Unit = { publishMcpOAuthLiveChanged(redis, namespace) },
) : UnifiedSettingsPersistence {
    override val mcpRefresh = PostgresMcpRefresh(this)
    internal val bus get() = redis?.bus
    internal val channel = "kodex:settings:$namespace"

    override val revisions: Flow<Long?> = flow<Long?> {
        bus?.withSubscription(channel, capacity = 1) { events ->
            // Confirm subscription before the first read; reconcile missed publishes on idle connections.
            emit(null)
            while (true) {
                val event = withTimeoutOrNull(30.seconds) { events.receive() }
                emit((event as? RedisPubSubEvent.Message)?.payload?.toLongOrNull())
            }
        }
    }.retryWhen { failure, _ ->
        currentCoroutineContext().ensureActive()
        settingsLogger.warn { "Settings subscription interrupted: ${failure.javaClass.simpleName}" }
        emit(null)
        delay(1.seconds)
        true
    }

    /** Verifies `cloud_settings` schema without running any DDL or table locks. */
    internal suspend fun verifySchema() {
        withContext(database.ioDispatcher) {
            requireCloudSettingsSchema(database)
        }
    }

    /**
     * Startup gate called when opening unified settings. Legacy `frontend_json` DDL migration
     * (`LOCK TABLE` / `ALTER TABLE`) is stripped from `serve` startup and must be executed via
     * `ensureCloudSettingsMigration(database)` in an explicit migration job.
     */
    internal suspend fun migrateLegacyFrontendColumnIfNeeded(): Boolean {
        verifySchema()
        return false
    }

    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings =
        read() ?: defaults.copy(revision = 0)

    internal suspend fun read(): UnifiedSettings? = database.suspendTransaction {
        val row = CloudSettingsTable.selectAll()
            .where { CloudSettingsTable.singletonKey eq 1 }.singleOrNull() ?: return@suspendTransaction null
        UnifiedSettings(
            backend = decodeColumn(BackendSettings.serializer(), row[CloudSettingsTable.backendJson], "backend_json"),
            revision = row[CloudSettingsTable.revision],
        )
    }

    override suspend fun save(
        value: UnifiedSettings,
        invalidateOAuthTargets: Set<OAuthTarget.Mcp>,
    ): Long? {
        val expected = value.revision
        require(expected >= 0)
        val backend = cloudSettingsJson.encodeToString(BackendSettings.serializer(), value.backend)
        val oauthCommit = currentCoroutineContext()[OAuthCommit]?.takeIf { it.mcp }
        val refresh = currentCoroutineContext()[RefreshClaim]
        val result = database.suspendTransaction {
            val sql = if (expected == 0L) {
                """INSERT INTO cloud_settings(singleton_key, backend_json, updated_at)
                   VALUES (1, ?, now()) ON CONFLICT (singleton_key) DO NOTHING RETURNING revision"""
            } else {
                """UPDATE cloud_settings SET backend_json = ?, updated_at = now(),
                   revision = revision + 1 WHERE singleton_key = 1 AND revision = ? RETURNING revision"""
            }
            val jdbc = connection.connection as Connection
            val next = jdbc.prepareStatement(sql).use { statement ->
                statement.setString(1, backend)
                if (expected != 0L) statement.setLong(2, expected)
                statement.executeQuery().use { if (it.next()) it.getLong(1) else null }
            } ?: return@suspendTransaction null
            oauthCommit?.complete(this)
            if (refresh != null) check(refresh.finish(jdbc, committed = true)) { "MCP refresh claim expired." }
            val cancelledRefs = cancelLiveInteractiveAttempts(invalidateOAuthTargets)
            next to cancelledRefs
        } ?: return null
        val (revision, cancelledRefs) = result
        refresh?.persisted = true
        signal(channel, revision.toString())
        if (cancelledRefs.isNotEmpty()) {
            publishOAuthAttemptChanged(redis, namespace, cancelledRefs)
            withContext(NonCancellable) { onMcpLiveChanged() }
        }
        return revision
    }

    internal suspend fun signal(target: String, payload: String) {
        if (redis == null) return
        try {
            val delivered = withTimeoutOrNull(2.seconds) {
                redis.connectStrings().async().publish(target, payload).awaitRedisCancellable()
            }
            if (delivered == null) settingsLogger.warn { "Settings wakeup timed out after commit." }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            settingsLogger.warn { "Settings wakeup failed after commit: ${failure.javaClass.simpleName}" }
        }
    }

    private fun <T> decodeColumn(serializer: KSerializer<T>, raw: String, column: String): T =
        try {
            cloudSettingsJson.decodeFromString(serializer, raw)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid cloud_settings.$column: ${failure.serializationDiagnostic()} (${failure.javaClass.simpleName}).")
        }
}
