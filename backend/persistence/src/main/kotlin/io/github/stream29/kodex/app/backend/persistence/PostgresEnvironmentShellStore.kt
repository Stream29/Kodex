@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.shell.ShellRejected
import io.github.stream29.kodex.shell.ShellRejectionReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.shell.*
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import java.sql.Connection
import kotlin.time.Clock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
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
    private val caller get() = currentUser()

    override suspend fun read(environmentId: EnvironmentId): EnvironmentShellState = database.suspendTransaction {
        loadState(environmentId, expectedOwner = null, forLaunch = false)
    }

    override suspend fun requireWritable(environmentId: EnvironmentId, expectedOwner: ResourceOwner) {
        database.suspendTransaction {
            loadState(environmentId, expectedOwner = expectedOwner, forLaunch = false)
        }
    }

    /** Pass [probe] directly; [ShellCatalogService.refresh] verifies ownership before dispatch and before persist. */
    public fun catalog(probe: ShellProbePort): ShellCatalogService = ShellCatalogService(this, runtimeResolver(), probe)

    /** A launch needs the actual script. Do not expose the unredacted store to catalog callers. */
    private fun runtimeResolver(): EnvironmentShellResolver {
        val store = object : EnvironmentShellStore by this@PostgresEnvironmentShellStore {
            override suspend fun read(environmentId: EnvironmentId): EnvironmentShellState = database.suspendTransaction {
                loadState(environmentId, expectedOwner = null, forLaunch = true)
            }
        }
        return EnvironmentShellResolver(store)
    }

    override suspend fun update(
        environmentId: EnvironmentId,
        expectedOwner: ResourceOwner,
        transform: (EnvironmentShellState) -> EnvironmentShellState,
    ): EnvironmentShellState = database.suspendTransaction {
        val id = environmentId
        val before = loadState(id, expectedOwner = expectedOwner, forLaunch = false)
        val after = transform(before)
        require(after.environmentId == id)
        if (before.autoDetected != after.autoDetected || before.hostDefaultShell != after.hostDefaultShell) {
            OwnedEnvironments.update({ OwnedEnvironments.environmentId eq id.value }) {
                it[autoDetectedShellsJson] = encodeAutoDetectedShells(after.autoDetected)
                it[hostDefaultShell] = after.hostDefaultShell
            }
        }
        if (before.registered !== after.registered) {
            val old = before.registered.associateBy { it.name }
            val current = after.registered.associateBy { it.name }
            require(current.size == after.registered.size)
            requireUnusedNames(id, current.keys - old.keys)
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
                        it[CloudEnvironmentShellsTable.environmentId] = id.value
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

    /** v22 stores registered names under the environment PK. Serialize adds across this tenant's environments. */
    private fun JdbcTransaction.requireUnusedNames(id: EnvironmentId, added: Set<String>) {
        if (added.isEmpty()) return
        (connection.connection as Connection).prepareStatement(
            "SELECT pg_advisory_xact_lock('cloud_environment_shells'::regclass::int, hashtext(?))",
        ).use { ps ->
            ps.setString(1, caller.tenantId.value)
            ps.execute()
        }
        val shells = CloudEnvironmentShellsTable
        val env = OwnedEnvironments
        val conflict = shells.join(env, JoinType.INNER, shells.environmentId, env.environmentId).select(shells.name).where {
            (env.tenantId eq caller.tenantId.value) and env.revokedAt.isNull() and
                (env.environmentId neq id.value) and (shells.name inList added)
        }.limit(1).any()
        if (conflict) throw ShellRejected(ShellRejectionReason.InvalidRequest, "Shell name is already in use.")
    }

    private fun missingShell(name: String, id: EnvironmentId): Nothing = throw ShellRejected(
        ShellRejectionReason.NotRegistered,
        "Registered shell '$name' was not found on environment '${id.value}'.",
    )

    private fun JdbcTransaction.loadState(
        environmentId: EnvironmentId,
        expectedOwner: ResourceOwner?,
        forLaunch: Boolean,
    ): EnvironmentShellState {
        val env = OwnedEnvironments
        val row = if (expectedOwner != null) writableEnvironment(caller, environmentId, expectedOwner) else env.selectAll().where {
            (env.environmentId eq environmentId.value) and env.revokedAt.isNull() and (env.tenantId eq caller.tenantId.value)
        }.singleOrNull()
        if (row == null || !row.environmentOwner().isVisibleTo(caller)) unavailable(environmentId)
        val state = row.shellState(environmentId, parseShellOsPlatform(row[env.osPlatform]))
        return if (forLaunch || row.environmentOwner().canWriteBy(caller)) state else state.copy(
            autoDetected = state.autoDetected.map { it.copy(executable = "", args = emptyList()) },
            registered = state.registered.map { it.copy(script = "", description = "") },
        )
    }

    private fun unavailable(id: EnvironmentId): Nothing = throw ShellRejected(
        ShellRejectionReason.EnvironmentMissingOrRevoked,
        "Environment '${id.value}' is unavailable.",
    )

    private fun parseShellOsPlatform(raw: String): OsPlatform =
        OsPlatform.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
            ?: error("Unknown os_platform in cloud_environments: '$raw'")
}

internal fun encodeAutoDetectedShells(shells: List<AutoDetectedShell>): String =
    ShellCatalogJson.encodeToString(AutoDetectedShellListSerializer, shells)

/** Read the child rows in the transaction that selected the parent environment. */
internal fun ResultRow.shellState(environmentId: EnvironmentId, osPlatform: OsPlatform): EnvironmentShellState {
    val autoDetected = try {
        ShellCatalogJson.decodeFromString(AutoDetectedShellListSerializer, this[OwnedEnvironments.autoDetectedShellsJson])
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
        hostDefaultShell = this[OwnedEnvironments.hostDefaultShell]?.trim()?.takeIf(String::isNotEmpty),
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
