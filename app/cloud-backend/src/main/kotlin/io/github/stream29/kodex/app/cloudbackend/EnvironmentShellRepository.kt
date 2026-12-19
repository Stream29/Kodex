@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.shell.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Clock

private val ShellCatalogJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

private val AutoDetectedShellListSerializer = ListSerializer(AutoDetectedShell.serializer())

/**
 * PostgreSQL-backed repository for per-environment auto-detected and user-registered shells.
 *
 * Every mutation linearizes on the owning `cloud_environments` row via `SELECT ... FOR UPDATE`
 * inside a single database transaction so concurrent handshakes, on-demand refreshes, and CRUD
 * mutations cannot register a script over an existing direct shell.
 */
public class EnvironmentShellRepository(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
) : EnvironmentShellStore {
    override suspend fun read(environmentId: EnvironmentId): EnvironmentShellState = withContext(database.ioDispatcher) {
        database.transaction { loadState(environmentId, forUpdate = false) }
    }

    override suspend fun update(
        environmentId: EnvironmentId,
        transform: (EnvironmentShellState) -> EnvironmentShellState,
    ): EnvironmentShellState = withContext(database.ioDispatcher) { updateBlocking(environmentId, transform) }

    internal fun updateBlocking(
        id: EnvironmentId,
        transform: (EnvironmentShellState) -> EnvironmentShellState,
    ): EnvironmentShellState = database.transaction {
        val before = loadState(id, forUpdate = true)
        val after = transform(before)
        if (before.autoDetected != after.autoDetected || before.hostDefaultShell != after.hostDefaultShell) {
            CloudEnvironmentsTable.update({ CloudEnvironmentsTable.environmentId eq id.value }) {
                it[autoDetectedShellsJson] = ShellCatalogJson.encodeToString(AutoDetectedShellListSerializer, after.autoDetected)
                it[hostDefaultShell] = after.hostDefaultShell
            }
        }
        if (before.registered !== after.registered) {
            val old = before.registered.associateBy { it.name }
            val current = after.registered.associateBy { it.name }
            for (removed in old.keys - current.keys) {
                val deleted = CloudEnvironmentShellsTable.deleteWhere {
                    (CloudEnvironmentShellsTable.environmentId eq id.value) and (CloudEnvironmentShellsTable.name eq removed)
                }
                if (deleted == 0) missingShell(removed, id)
            }
            val now = clock.now()
            for ((key, shell) in current) {
                val previous = old[key]
                if (previous === shell) continue
                if (previous == null) {
                    CloudEnvironmentShellsTable.insert {
                        it[environmentId] = id.value
                        it[name] = shell.name
                        it[baseShell] = shell.base
                        it[script] = shell.script
                        it[description] = shell.description
                        it[createdAt] = now
                        it[updatedAt] = now
                    }
                } else {
                    val updated = CloudEnvironmentShellsTable.update({
                        (CloudEnvironmentShellsTable.environmentId eq id.value) and (CloudEnvironmentShellsTable.name eq key)
                    }) {
                        it[baseShell] = shell.base
                        it[script] = shell.script
                        it[description] = shell.description
                        it[updatedAt] = now
                    }
                    if (updated == 0) missingShell(key, id)
                }
            }
        }
        after
    }

    private fun missingShell(name: String, id: EnvironmentId): Nothing = rejectBusiness(
        BusinessErrorCode.SHELL_NOT_REGISTERED,
        "Registered shell '$name' was not found on environment '${id.value}'.",
    )

    private fun JdbcTransaction.loadState(
        environmentId: EnvironmentId,
        forUpdate: Boolean,
    ): EnvironmentShellState {
        val envQuery = CloudEnvironmentsTable
            .selectAll()
            .where { CloudEnvironmentsTable.environmentId eq environmentId.value }
            .limit(1)
        val envRow = (if (forUpdate) envQuery.forUpdate() else envQuery).singleOrNull()
        if (envRow == null || envRow[CloudEnvironmentsTable.revokedAt] != null) {
            rejectBusiness(
                BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                "Environment '${environmentId.value}' does not exist or has been revoked.",
            )
        }
        val osPlatform = parseShellOsPlatform(envRow[CloudEnvironmentsTable.osPlatform])
        val autoDetected = decodeAutoDetectedShells(
            environmentId = environmentId,
            rawJson = envRow[CloudEnvironmentsTable.autoDetectedShellsJson],
        )
        val hostDefault = envRow[CloudEnvironmentsTable.hostDefaultShell]?.trim()?.takeIf(String::isNotEmpty)

        val registered = CloudEnvironmentShellsTable
            .selectAll()
            .where { CloudEnvironmentShellsTable.environmentId eq environmentId.value }
            .map { row ->
                RegisteredEnvironmentShell(
                    name = row[CloudEnvironmentShellsTable.name],
                    base = row[CloudEnvironmentShellsTable.baseShell],
                    script = row[CloudEnvironmentShellsTable.script],
                    description = row[CloudEnvironmentShellsTable.description],
                )
            }

        return EnvironmentShellState(
            environmentId = environmentId,
            osPlatform = osPlatform,
            autoDetected = autoDetected,
            hostDefaultShell = hostDefault,
            registered = registered,
        )
    }

    private fun decodeAutoDetectedShells(
        environmentId: EnvironmentId,
        rawJson: String,
    ): List<AutoDetectedShell> = try {
        ShellCatalogJson.decodeFromString(AutoDetectedShellListSerializer, rawJson)
    } catch (failure: Exception) {
        rejectBusiness(
            BusinessErrorCode.INTERNAL,
            "Failed to decode auto_detected_shells_json for environment '${environmentId.value}': ${failure.message}",
            cause = failure,
        )
    }

    private fun parseShellOsPlatform(raw: String): OsPlatform =
        OsPlatform.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
            ?: error("Unknown os_platform in cloud_environments: '$raw'")
}

internal fun shellProbe(currentHub: () -> EnvironmentConnectionHub?): ShellProbePort =
    ShellProbePort { environmentId ->
        val hub = currentHub()
            ?: rejectBusiness(
                BusinessErrorCode.UNAVAILABLE,
                "Environment hub is unavailable; cannot refresh shells for '${environmentId.value}'.",
            )
        when (val outcome = hub.channel.dispatchCall(environmentId, EnvironmentOperation.ProbeShells)) {
            is RemoteCallState.Succeeded -> {
                val probed = outcome.result as? EnvironmentOperationResult.ShellsProbed
                    ?: throw BusinessRejected(
                        BusinessErrorCode.INTERNAL,
                        BusinessEffect.NotApplied,
                        message = "Unexpected ProbeShells result type: ${outcome.result::class.simpleName}.",
                    )
                probed
            }
            is RemoteCallState.FailedToolError -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.NotApplied,
                message = "Failed to probe shells on environment '${environmentId.value}': ${outcome.message}",
            )
            is RemoteCallState.FailedNotDispatched -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.NotApplied,
                message = "Environment '${environmentId.value}' is unavailable for shell refresh (${outcome.reason}): ${outcome.message}",
            )
            is RemoteCallState.FailedDisconnectedUnknownOutcome -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.Unknown,
                message = "Environment '${environmentId.value}' disconnected during shell refresh: ${outcome.message}",
            )
            is RemoteCallState.CancelledByBackend -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.NotApplied,
                message = "Shell refresh for environment '${environmentId.value}' was cancelled: ${outcome.reason ?: "cancelled"}",
            )
        }
    }
