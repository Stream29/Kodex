@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.shell.ShellRejected
import io.github.stream29.kodex.shell.ShellRejectionReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.shell.*
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import kotlin.time.Clock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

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
public class PostgresEnvironmentShellStore(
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

    private fun updateBlocking(
        id: EnvironmentId,
        transform: (EnvironmentShellState) -> EnvironmentShellState,
    ): EnvironmentShellState = database.transaction {
        val before = loadState(id, forUpdate = true)
        val after = transform(before)
        if (before.autoDetected != after.autoDetected || before.hostDefaultShell != after.hostDefaultShell) {
            CloudEnvironmentsTable.update({ CloudEnvironmentsTable.environmentId eq id.value }) {
                it[autoDetectedShellsJson] = encodeAutoDetectedShells(after.autoDetected)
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

    private fun missingShell(name: String, id: EnvironmentId): Nothing = throw ShellRejected(
        ShellRejectionReason.NotRegistered,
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
            throw ShellRejected(
                ShellRejectionReason.EnvironmentMissingOrRevoked,
                "Environment '${environmentId.value}' does not exist or has been revoked.",
            )
        }
        return envRow.shellState(environmentId, parseShellOsPlatform(envRow[CloudEnvironmentsTable.osPlatform]))
    }

    private fun parseShellOsPlatform(raw: String): OsPlatform =
        OsPlatform.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
            ?: error("Unknown os_platform in cloud_environments: '$raw'")
}

internal fun encodeAutoDetectedShells(shells: List<AutoDetectedShell>): String =
    ShellCatalogJson.encodeToString(AutoDetectedShellListSerializer, shells)

/** Read the child rows in the transaction that selected the parent environment. */
internal fun ResultRow.shellState(environmentId: EnvironmentId, osPlatform: OsPlatform): EnvironmentShellState {
    val autoDetected = try {
        ShellCatalogJson.decodeFromString(AutoDetectedShellListSerializer, this[CloudEnvironmentsTable.autoDetectedShellsJson])
    } catch (failure: Exception) {
        throw ShellRejected(
            ShellRejectionReason.CatalogDecodeFailed,
            "Failed to decode auto_detected_shells_json for environment '${environmentId.value}': ${failure.message}",
            cause = failure,
        )
    }

    return EnvironmentShellState(
        environmentId = environmentId,
        osPlatform = osPlatform,
        autoDetected = autoDetected,
        hostDefaultShell = this[CloudEnvironmentsTable.hostDefaultShell]?.trim()?.takeIf(String::isNotEmpty),
        registered = CloudEnvironmentShellsTable.selectAll()
            .where { CloudEnvironmentShellsTable.environmentId eq environmentId.value }
            .map { row ->
                RegisteredEnvironmentShell(
                    name = row[CloudEnvironmentShellsTable.name],
                    base = row[CloudEnvironmentShellsTable.baseShell],
                    script = row[CloudEnvironmentShellsTable.script],
                    description = row[CloudEnvironmentShellsTable.description],
                )
            },
    )
}
