@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.rpc.server.BackendEnvironmentShells
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Clock

private val shellRepoLogger = KotlinLogging.logger {}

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
 * mutations never observe torn state or violate anti-shadowing/DAG invariants.
 */
public class EnvironmentShellRepository(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
) {
    public suspend fun getShellState(environmentId: EnvironmentId): EnvironmentShellState =
        withContext(database.ioDispatcher) {
            database.transaction { loadState(environmentId, forUpdate = false) }
        }

    public suspend fun getCatalog(environmentId: EnvironmentId): EnvironmentShellCatalog =
        EnvironmentShellResolver.buildCatalog(getShellState(environmentId))

    public suspend fun resolveShell(
        environmentId: EnvironmentId,
        requestedShell: String? = null,
    ): ResolvedShellSpec = EnvironmentShellResolver.resolve(getShellState(environmentId), requestedShell)

    internal fun resolveShellBlocking(
        environmentId: EnvironmentId,
        requestedShell: String? = null,
    ): ResolvedShellSpec = database.transaction {
        EnvironmentShellResolver.resolve(loadState(environmentId, forUpdate = false), requestedShell)
    }

    public suspend fun syncAutoDetectedShells(
        environmentId: EnvironmentId,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ): EnvironmentShellCatalog = withContext(database.ioDispatcher) {
        syncAutoDetectedShellsBlocking(environmentId, discoveredShells, hostDefaultShell)
    }

    internal fun syncAutoDetectedShellsBlocking(
        environmentId: EnvironmentId,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ): EnvironmentShellCatalog = database.transaction {
        val state = loadState(environmentId, forUpdate = true)
        val filtered = EnvironmentShellResolver.filterAutoDetectedConflicts(
            discovered = discoveredShells,
            hostDefaultShell = hostDefaultShell,
            registered = state.registered,
        )
        if (filtered.skippedConflicts.isNotEmpty()) {
            shellRepoLogger.warn {
                "Skipped auto-detected shell(s) on environment '${environmentId.value}' because they conflict " +
                    "with user-registered shell names: ${filtered.skippedConflicts.joinToString(", ")}"
            }
        }
        val encoded = ShellCatalogJson.encodeToString(AutoDetectedShellListSerializer, filtered.surviving)
        CloudEnvironmentsTable.update({ CloudEnvironmentsTable.environmentId eq environmentId.value }) {
            it[autoDetectedShellsJson] = encoded
            it[CloudEnvironmentsTable.hostDefaultShell] = filtered.resolvedHostDefault
        }
        EnvironmentShellResolver.buildCatalog(
            state.copy(
                autoDetected = filtered.surviving,
                hostDefaultShell = filtered.resolvedHostDefault,
            ),
        )
    }

    public suspend fun upsertShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
        withContext(database.ioDispatcher) {
            database.transaction {
                val state = loadState(request.environmentId, forUpdate = true)
                val validated = EnvironmentShellResolver.validateUpsert(state, request)
                val now = clock.now()
                val encodedSpec = ShellCatalogJson.encodeToString(ShellLaunchSpec.serializer(), validated.spec)
                val wireKind = EnvironmentShellResolver.kindWireName(validated.kind)
                when (request.mode) {
                    UpsertEnvironmentShellMode.CreateOnly -> {
                        CloudEnvironmentShellsTable.insert {
                            it[environmentId] = request.environmentId.value
                            it[name] = validated.name
                            it[kind] = wireKind
                            it[specJson] = encodedSpec
                            it[description] = validated.description
                            it[createdAt] = now
                            it[updatedAt] = now
                        }
                    }
                    UpsertEnvironmentShellMode.UpdateOnly -> {
                        val updatedRows = CloudEnvironmentShellsTable.update({
                            (CloudEnvironmentShellsTable.environmentId eq request.environmentId.value) and
                                (CloudEnvironmentShellsTable.name eq validated.name)
                        }) {
                            it[kind] = wireKind
                            it[specJson] = encodedSpec
                            it[description] = validated.description
                            it[updatedAt] = now
                        }
                        if (updatedRows == 0) {
                            rejectBusiness(
                                BusinessErrorCode.SHELL_NOT_REGISTERED,
                                "Registered shell '${validated.name}' was not found on environment '${request.environmentId.value}'.",
                            )
                        }
                    }
                }
                val updatedRegistered = state.registered.filterNot { it.name == validated.name } + validated
                EnvironmentShellResolver.buildCatalog(state.copy(registered = updatedRegistered))
            }
        }

    public suspend fun deleteShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog =
        withContext(database.ioDispatcher) {
            database.transaction {
                val state = loadState(request.environmentId, forUpdate = true)
                val targetName = EnvironmentShellResolver.validateDelete(state, request.name)
                val deleted = CloudEnvironmentShellsTable.deleteWhere {
                    (CloudEnvironmentShellsTable.environmentId eq request.environmentId.value) and
                        (CloudEnvironmentShellsTable.name eq targetName)
                }
                if (deleted == 0) {
                    rejectBusiness(
                        BusinessErrorCode.SHELL_NOT_REGISTERED,
                        "Registered shell '$targetName' was not found on environment '${request.environmentId.value}'.",
                    )
                }
                val nextOverride = if (state.defaultShellOverride == targetName) {
                    CloudEnvironmentsTable.update({ CloudEnvironmentsTable.environmentId eq request.environmentId.value }) {
                        it[defaultShellOverride] = null
                    }
                    null
                } else {
                    state.defaultShellOverride
                }
                EnvironmentShellResolver.buildCatalog(
                    state.copy(
                        defaultShellOverride = nextOverride,
                        registered = state.registered.filterNot { it.name == targetName },
                    ),
                )
            }
        }

    public suspend fun setDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog =
        withContext(database.ioDispatcher) {
            database.transaction {
                val state = loadState(request.environmentId, forUpdate = true)
                val validatedName = EnvironmentShellResolver.validateSetDefault(state, request.name)
                CloudEnvironmentsTable.update({ CloudEnvironmentsTable.environmentId eq request.environmentId.value }) {
                    it[defaultShellOverride] = validatedName
                }
                EnvironmentShellResolver.buildCatalog(state.copy(defaultShellOverride = validatedName))
            }
        }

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
        val overrideDefault = envRow[CloudEnvironmentsTable.defaultShellOverride]?.trim()?.takeIf(String::isNotEmpty)

        val registered = CloudEnvironmentShellsTable
            .selectAll()
            .where { CloudEnvironmentShellsTable.environmentId eq environmentId.value }
            .orderBy(CloudEnvironmentShellsTable.name to SortOrder.ASC)
            .map { row -> decodeRegisteredShell(environmentId, row) }

        return EnvironmentShellState(
            environmentId = environmentId,
            osPlatform = osPlatform,
            autoDetected = autoDetected,
            hostDefaultShell = hostDefault,
            defaultShellOverride = overrideDefault,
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

    private fun decodeRegisteredShell(
        environmentId: EnvironmentId,
        row: ResultRow,
    ): RegisteredEnvironmentShell {
        val name = row[CloudEnvironmentShellsTable.name]
        val kind = EnvironmentShellResolver.parseKindWireName(row[CloudEnvironmentShellsTable.kind])
        val spec = try {
            ShellCatalogJson.decodeFromString(ShellLaunchSpec.serializer(), row[CloudEnvironmentShellsTable.specJson])
        } catch (failure: Exception) {
            rejectBusiness(
                BusinessErrorCode.INTERNAL,
                "Failed to decode spec_json for shell '$name' on environment '${environmentId.value}': ${failure.message}",
                cause = failure,
            )
        }
        return RegisteredEnvironmentShell(
            name = name,
            kind = kind,
            spec = spec,
            description = row[CloudEnvironmentShellsTable.description],
        )
    }

    private fun parseShellOsPlatform(raw: String): OsPlatform =
        OsPlatform.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
            ?: error("Unknown os_platform in cloud_environments: '$raw'")
}

/**
 * Cloud-backend implementation of [BackendEnvironmentShells] pairing PG persistence with live
 * `EnvironmentOperation.ProbeShells` dispatch for on-demand refresh (`G114`).
 */
internal class CloudEnvironmentShells(
    private val repository: EnvironmentShellRepository,
    private val currentHub: () -> EnvironmentConnectionHub?,
) : BackendEnvironmentShells {
    override suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
        repository.getCatalog(environmentId)

    override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
        repository.upsertShell(request)

    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog =
        repository.deleteShell(request)

    override suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog =
        repository.setDefaultShell(request)

    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog {
        // Fail fast with INVALID_ENVIRONMENT_OR_DIRECTORY if environment does not exist or is revoked.
        repository.getCatalog(environmentId)
        val hub = currentHub()
            ?: rejectBusiness(
                BusinessErrorCode.UNAVAILABLE,
                "Environment hub is unavailable; cannot refresh shells for '${environmentId.value}'.",
            )
        return when (val outcome = hub.dispatchCall(environmentId, EnvironmentOperation.ProbeShells)) {
            is RemoteCallState.Succeeded -> {
                val probed = outcome.result as? EnvironmentOperationResult.ShellsProbed
                    ?: throw BusinessRejected(
                        BusinessErrorCode.INTERNAL,
                        BusinessEffect.NotApplied,
                        message = "Unexpected ProbeShells result type: ${outcome.result::class.simpleName}.",
                    )
                repository.syncAutoDetectedShells(
                    environmentId = environmentId,
                    discoveredShells = probed.discoveredShells,
                    hostDefaultShell = probed.hostDefaultShell,
                )
            }
            is RemoteCallState.FailedToolError -> {
                val code = if (outcome.code == "CONCURRENCY_LIMIT_REACHED") BusinessErrorCode.BUSY else BusinessErrorCode.UNAVAILABLE
                throw BusinessRejected(
                    code,
                    BusinessEffect.NotApplied,
                    message = "Failed to probe shells on environment '${environmentId.value}': ${outcome.message}",
                )
            }
            is RemoteCallState.FailedNotDispatched -> {
                val code = if (outcome.reason == NotDispatchedReason.ConcurrencyLimitReached) {
                    BusinessErrorCode.BUSY
                } else {
                    BusinessErrorCode.UNAVAILABLE
                }
                throw BusinessRejected(
                    code,
                    BusinessEffect.NotApplied,
                    message = "Environment '${environmentId.value}' is unavailable for shell refresh (${outcome.reason}): ${outcome.message}",
                )
            }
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
            RemoteCallState.PendingDispatch, is RemoteCallState.Dispatched, is RemoteCallState.Cancelling -> throw BusinessRejected(
                BusinessErrorCode.INTERNAL,
                BusinessEffect.Unknown,
                message = "Unexpected non-terminal ProbeShells call state: ${outcome::class.simpleName}.",
            )
        }
    }
}
