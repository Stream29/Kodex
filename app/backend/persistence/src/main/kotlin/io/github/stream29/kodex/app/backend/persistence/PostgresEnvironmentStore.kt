@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.environment.host.EnvironmentStore
import io.github.stream29.kodex.environment.host.PersistedEnvironmentRecord
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import org.jetbrains.exposed.v1.jdbc.upsertReturning

public class PostgresEnvironmentStore(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
    private val onRevoked: () -> Unit = {},
) : EnvironmentStore {
    override val ioDispatcher: CoroutineDispatcher get() = database.ioDispatcher
    private val env = CloudEnvironmentsTable
    private val fields = with(env) {
        listOf(environmentId, displayName, customDisplayName, osPlatform, hostname, revokedAt, lastHeartbeatAt, createdAt)
    }

    override fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ): PersistedEnvironmentRecord {
        val name = displayName.trim()
        val host = hostname.trim()
        require(name.isNotEmpty()) { "Environment displayName must not be blank." }
        require(host.isNotEmpty()) { "Environment hostname must not be blank." }
        val now = clock.now()
        return database.transaction {
            env.upsertReturning(
                env.environmentId,
                returning = fields,
                onUpdate = {
                    it[env.displayName] = name
                    it[env.osPlatform] = osPlatform.name
                    it[env.hostname] = host
                    it[env.lastHeartbeatAt] = now
                },
            ) {
                it[env.environmentId] = environmentId.value
                it[env.displayName] = name
                it[env.osPlatform] = osPlatform.name
                it[env.hostname] = host
                it[env.lastHeartbeatAt] = now
                it[env.createdAt] = now
            }.single().let(::record)
        }
    }

    override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? {
        val name = displayName.trim()
        require(name.isNotEmpty()) { "Environment displayName must not be blank." }
        require(name.length <= 128) { "Environment displayName exceeds maximum length of 128: ${name.length}" }
        return database.transaction {
            env.updateReturning(fields, where = {
                (env.environmentId eq environmentId.value) and env.revokedAt.isNull()
            }) {
                it[customDisplayName] = name
            }.singleOrNull()?.let(::record)
        }
    }

    override fun nextConnectionGeneration(environmentId: EnvironmentId): ConnectionGeneration? = database.transaction {
        env.updateReturning(listOf(env.nextConnectionGeneration), where = {
            (env.environmentId eq environmentId.value) and env.revokedAt.isNull()
        }) {
            it[nextConnectionGeneration] = nextConnectionGeneration + 1L
        }.singleOrNull()?.let { ConnectionGeneration(it[env.nextConnectionGeneration]) }
    }

    private fun current(environmentId: EnvironmentId, generation: ConnectionGeneration) =
        (env.environmentId eq environmentId.value) and env.revokedAt.isNull() and
            (env.nextConnectionGeneration eq generation.value)

    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean = database.transaction {
        env.select(env.environmentId).where { current(environmentId, generation) }.singleOrNull() != null
    }

    override fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant,
        generation: ConnectionGeneration,
    ): Boolean = database.transaction {
        env.update({ current(environmentId, generation) }) { it[lastHeartbeatAt] = heartbeatAt } > 0
    }

    override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = database.transaction {
        env.select(env.revokedAt).where { env.environmentId eq environmentId.value }.singleOrNull()?.get(env.revokedAt) != null
    }

    override fun listEnvironments(): List<PersistedEnvironmentRecord> = database.transaction {
        env.select(fields).orderBy(env.createdAt to SortOrder.ASC, env.environmentId to SortOrder.ASC).map(::record)
    }

    override fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? = database.transaction {
        env.select(fields).where { env.environmentId eq environmentId.value }.singleOrNull()?.let(::record)
    }

    public suspend fun isMcpStdioEnvironmentAvailable(value: String): Boolean {
        val id = runCatching { EnvironmentId(value) }.getOrElse { return false }
        return database.suspendTransaction {
            env.select(env.environmentId).where { (env.environmentId eq id.value) and env.revokedAt.isNull() }
                .singleOrNull() != null
        }
    }

    public fun revokeEnvironmentAndTokens(environmentId: EnvironmentId, tokens: PostgresAuthTokenStore): Pair<Boolean, List<String>> =
        database.transaction {
            val now = clock.now()
            val updated = env.update({ (env.environmentId eq environmentId.value) and env.revokedAt.isNull() }) {
                it[revokedAt] = now
            } > 0
            val revoked = tokens.revokeBoundTokens(this, environmentId, now)
            (updated || revoked.isNotEmpty()) to revoked
        }.also { if (it.first) onRevoked() }

    private fun record(row: ResultRow): PersistedEnvironmentRecord {
        val platform = row[env.osPlatform].trim()
        return PersistedEnvironmentRecord(
            environmentId = EnvironmentId(row[env.environmentId]),
            displayName = row[env.customDisplayName]?.trim()?.takeIf { it.isNotEmpty() } ?: row[env.displayName],
            osPlatform = OsPlatform.entries.firstOrNull { it.name.equals(platform, ignoreCase = true) }
                ?: error("Unknown os_platform in cloud_environments: '$platform'"),
            hostname = row[env.hostname],
            revokedAt = row[env.revokedAt],
            lastHeartbeatAt = row[env.lastHeartbeatAt],
            createdAt = row[env.createdAt],
        )
    }
}
