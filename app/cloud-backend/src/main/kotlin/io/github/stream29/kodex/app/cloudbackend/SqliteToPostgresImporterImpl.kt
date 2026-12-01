@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.postgres.AgentAwaitDeadlinesTable
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PendingAskUserDeliveriesTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.SessionGroupsTable
import io.github.stream29.kodex.agentstorage.postgres.alignAgentIdSequence
import io.github.stream29.kodex.agentstorage.postgres.alignScheduleIdSequence
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.recomputeAllAskUserDeliveries
import io.github.stream29.kodex.agentstorage.postgres.recomputeAllAwaitDeadlines
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.sessionGroupCwdKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.selectAll

internal const val SqliteImportCommitChunkSize: Int = 500

private val CoreKodexBusinessTablesSet: Set<String> = linkedSetOf(
    AgentsTable.tableName,
    AgentCommitsTable.tableName,
    SessionCatalogViewTable.tableName,
    SessionGroupsTable.tableName,
    SchedulesTable.tableName,
)

private val KodexBusinessTableObjects: List<Table> = listOf(
    AgentsTable,
    AgentCommitsTable,
    SessionCatalogViewTable,
    SessionGroupsTable,
    SchedulesTable,
    PendingAskUserDeliveriesTable,
    AgentAwaitDeadlinesTable,
)

private val KodexBusinessTablesSet: Set<String> = KodexBusinessTableObjects.mapTo(linkedSetOf()) { it.tableName }

private val AllowedTargetTables: Set<String> = KodexBusinessTablesSet + CloudAuthTables.map { it.tableName }

/**
 * Performs a one-shot, fail-closed import from a read-only `v0.9.x` SQLite v5 database into an
 * empty PostgreSQL target database within a single atomic PostgreSQL transaction.
 *
 * Pass 1 validates schema, agent DAG, catalog/groups/schedules, and commit headers without
 * materializing historical `payload_json` strings into JVM heap. Pass 2 streams `agent_commits`
 * in bounded [SqliteImportCommitChunkSize]-row batches directly into PostgreSQL inside the single
 * atomic `database.suspendTransaction`.
 */
public suspend fun importSqliteV5ToPostgres(
    config: SqliteImportConfig,
    database: PostgresDatabase,
): SqliteImportReport = withContext(database.ioDispatcher) {
    // 1. Validate SQLite v5 source metadata & commit headers BEFORE touching PostgreSQL.
    val metadata = readAndValidateSqliteMetadata(config.sqliteDbPath)

    // 2. Inspect target schema & initialize if fresh (fail-closed on incompatible/partial targets).
    prepareAndValidateTargetSchema(database)

    // 3. Stream commits in bounded 500-row chunks inside one atomic PostgreSQL transaction.
    val schema = database.config.schema
    val schemaIdent = quotePgIdent(schema)
    try {
        database.suspendTransaction(database.ioDispatcher) {
            val lockList = KodexBusinessTableObjects.joinToString(", ") { "$schemaIdent.${quotePgIdent(it.tableName)}" }
            exec("LOCK TABLE $lockList IN SHARE ROW EXCLUSIVE MODE")

            for (table in KodexBusinessTableObjects) {
                if (!table.selectAll().limit(1).empty()) {
                    throw SqliteImportException(
                        code = SqliteImportErrorCode.TARGET_NOT_EMPTY,
                        message = "Target PostgreSQL table '$schema.${table.tableName}' is not empty; refusing to overwrite or merge.",
                    )
                }
            }

            exec("SET CONSTRAINTS ALL DEFERRED")

            insertAgentsBatched(metadata.agents)
            streamCommitsIntoPostgres(config.sqliteDbPath, metadata)
            recomputeAllAskUserDeliveries()
            recomputeAllAwaitDeadlines()
            insertCatalogBatched(config.environmentId, metadata.catalogEntries)
            insertSessionGroupsBatched(config.environmentId, metadata.sessionGroups)
            insertSchedulesBatched(metadata.schedules)

            exec("SET CONSTRAINTS ALL IMMEDIATE")

            alignAgentIdSequence(metadata.agentIdSequenceWatermark)
            alignScheduleIdSequence(metadata.scheduleIdSequenceWatermark)

            verifyImportedCounts(metadata)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: SqliteImportException) {
        throw error
    } catch (error: Throwable) {
        (error.cause as? SqliteImportException)?.let { throw it }
        throw SqliteImportException(
            code = SqliteImportErrorCode.IMPORT_FAILED,
            message = "PostgreSQL import transaction failed and was rolled back: ${error.message ?: error::class.simpleName}",
            cause = error,
        )
    }

    SqliteImportReport(
        agentsImported = metadata.agents.size,
        rootSessionsImported = metadata.rootSessionsCount,
        commitsImported = metadata.commitStats.commitsCount,
        catalogEntriesImported = metadata.catalogEntries.size,
        sessionGroupsImported = metadata.sessionGroups.size,
        schedulesImported = metadata.schedules.size,
        assistantMessagesMerged = metadata.commitStats.assistantMessagesMerged,
        skippedSteerRows = metadata.commitStats.skippedSteerRows,
        agentIdSequenceWatermark = metadata.agentIdSequenceWatermark,
        scheduleIdSequenceWatermark = metadata.scheduleIdSequenceWatermark,
        environmentId = config.environmentId,
    )
}

internal fun validateSqliteV5Source(sqliteDbPath: String) {
    readAndValidateSqliteMetadata(sqliteDbPath)
}

private fun readAndValidateSqliteMetadata(sqliteDbPath: String): ValidatedSourceMetadata =
    withReadOnlySqliteSource(sqliteDbPath) { sqlite, schema ->
        val sessionIds = readSqliteSessions(sqlite)
        val rawAgentsById = readSqliteAgents(sqlite, sessionIds)
        val (validatedAgents, rootAgentIds) = validateAgentGraph(sessionIds, rawAgentsById)

        val commitValidator = SqliteOrderedCommitValidator(rawAgentsById.keys)
        streamSqliteCommitHeaders(sqlite) { agentId, legacyType, commitIndex, payloadIsNull, createdAtRaw ->
            commitValidator.validateHeader(agentId, legacyType, commitIndex, payloadIsNull, createdAtRaw)
        }

        val validatedCatalog = readAndValidateCatalog(sqlite, rootAgentIds)
        val validatedSessionGroups = readAndValidateSessionGroups(sqlite, schema.hasSessionGroups, validatedCatalog)
        val validatedSchedules = readAndValidateSchedules(sqlite, rawAgentsById.keys)
        val sequences = readSqliteSequences(sqlite, schema.hasSqliteSequence)

        val maxImportedAgentId = validatedAgents.maxOfOrNull { it.agentId.toLong() }
        val agentWatermark = listOfNotNull(maxImportedAgentId, sequences.agentsSeq).maxOrNull()
        if (agentWatermark != null && agentWatermark > Int.MAX_VALUE.toLong()) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.CORRUPT_SOURCE_GRAPH,
                message = "Agent ID sequence watermark $agentWatermark exceeds PostgreSQL INTEGER maximum.",
            )
        }
        val maxImportedScheduleId = validatedSchedules.maxOfOrNull { it.scheduleId }
        val scheduleWatermark = listOfNotNull(
            maxImportedScheduleId,
            sequences.schedulesSeq?.takeIf { it >= 1L },
        ).maxOrNull()

        ValidatedSourceMetadata(
            validAgentIds = rawAgentsById.keys,
            agents = validatedAgents,
            rootSessionsCount = rootAgentIds.size,
            catalogEntries = validatedCatalog,
            sessionGroups = validatedSessionGroups,
            schedules = validatedSchedules,
            commitStats = commitValidator.stats(),
            agentIdSequenceWatermark = agentWatermark,
            scheduleIdSequenceWatermark = scheduleWatermark,
        )
    }

private fun JdbcTransaction.streamCommitsIntoPostgres(
    sqliteDbPath: String,
    metadata: ValidatedSourceMetadata,
) {
    withReadOnlySqliteSource(sqliteDbPath) { sqlite, _ ->
        val streamValidator = SqliteOrderedCommitValidator(metadata.validAgentIds)
        streamSqliteCommitChunks(
            sqlite = sqlite,
            chunkSize = SqliteImportCommitChunkSize,
            transformRow = { agentId, legacyType, commitIndex, payloadJson, createdAtRaw ->
                streamValidator.transformRow(agentId, legacyType, commitIndex, payloadJson, createdAtRaw)
            },
            onChunk = { chunk ->
                insertCommitChunk(chunk)
            },
        )
        val streamedStats = streamValidator.stats()
        if (streamedStats != metadata.commitStats) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.VERIFICATION_FAILED,
                message = "SQLite source commits changed concurrently during import: expected=${metadata.commitStats}, streamed=$streamedStats.",
            )
        }
    }
}

private fun prepareAndValidateTargetSchema(database: PostgresDatabase) {
    val schema = database.config.schema
    val existingTables = try {
        database.transaction {
            exec(
                """
                SELECT c.relname
                FROM pg_catalog.pg_class AS c
                JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relkind IN ('r', 'p')
                """.trimIndent(),
                listOf(VarCharColumnType() to schema),
            ) { rs ->
                buildSet {
                    while (rs.next()) add(rs.getString(1))
                }
            }.orEmpty()
        }
    } catch (error: Throwable) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.IMPORT_FAILED,
            message = "Failed to inspect PostgreSQL target schema '$schema': ${error.message ?: error::class.simpleName}",
            cause = error,
        )
    }

    val unknownTables = existingTables - AllowedTargetTables
    if (unknownTables.isNotEmpty()) {
        throw SqliteImportException(
            code = SqliteImportErrorCode.INCOMPATIBLE_TARGET,
            message = "Target PostgreSQL schema '$schema' contains unexpected non-Kodex tables: ${unknownTables.sorted()}.",
        )
    }

    val existingBusinessTables = existingTables.intersect(KodexBusinessTablesSet)
    when {
        existingBusinessTables.isEmpty() -> {
            try {
                ensureKodexCloudPostgresSchema(database)
            } catch (error: Throwable) {
                throw SqliteImportException(
                    code = SqliteImportErrorCode.INCOMPATIBLE_TARGET,
                    message = "Failed to initialize Kodex PostgreSQL schema '$schema': ${error.message ?: error::class.simpleName}",
                    cause = error,
                )
            }
        }
        existingBusinessTables.containsAll(CoreKodexBusinessTablesSet) -> {
            try {
                ensureKodexPostgresSchema(database)
                requireKodexPostgresSchema(database)
            } catch (error: Throwable) {
                throw SqliteImportException(
                    code = SqliteImportErrorCode.INCOMPATIBLE_TARGET,
                    message = "Incompatible Kodex PostgreSQL schema '$schema': ${error.message ?: error::class.simpleName}",
                    cause = error,
                )
            }
        }
        else -> {
            val missing = (KodexBusinessTablesSet - existingBusinessTables).sorted()
            throw SqliteImportException(
                code = SqliteImportErrorCode.INCOMPATIBLE_TARGET,
                message = "Target PostgreSQL schema '$schema' contains a partial Kodex schema (present=${existingBusinessTables.sorted()}, missing=$missing).",
            )
        }
    }
}

private fun JdbcTransaction.insertAgentsBatched(rows: List<ValidatedAgentRow>) {
    for (chunk in rows.chunked(SqliteImportCommitChunkSize)) {
        AgentsTable.batchInsert(chunk, shouldReturnGeneratedValues = false) { row ->
            this[AgentsTable.agentId] = row.agentId
            this[AgentsTable.rootAgentId] = row.rootAgentId
            this[AgentsTable.parentAgentId] = row.parentAgentId
            this[AgentsTable.completed] = row.completed
            this[AgentsTable.cacheNonce] = row.cacheNonce
        }
    }
}

private fun JdbcTransaction.insertCommitChunk(chunk: List<ValidatedCommitRow>) {
    AgentCommitsTable.batchInsert(chunk, shouldReturnGeneratedValues = false) { row ->
        this[AgentCommitsTable.agentId] = row.agentId
        this[AgentCommitsTable.commitIndex] = row.commitIndex
        this[AgentCommitsTable.type] = row.mappedType.wireName
        this[AgentCommitsTable.createdAt] = row.createdAt
        this[AgentCommitsTable.payloadJson] = row.payloadJson
    }
}

private fun JdbcTransaction.insertCatalogBatched(
    environmentId: String,
    rows: List<ValidatedCatalogRow>,
) {
    for (chunk in rows.chunked(SqliteImportCommitChunkSize)) {
        SessionCatalogViewTable.batchInsert(chunk, shouldReturnGeneratedValues = false) { row ->
            this[SessionCatalogViewTable.rootAgentId] = row.rootAgentId
            this[SessionCatalogViewTable.environmentId] = environmentId
            this[SessionCatalogViewTable.name] = row.name
            this[SessionCatalogViewTable.cwd] = row.cwd
            this[SessionCatalogViewTable.createdAt] = row.createdAt
            this[SessionCatalogViewTable.updatedAt] = row.updatedAt
        }
    }
}

private fun JdbcTransaction.insertSessionGroupsBatched(
    environmentId: String,
    rows: List<ValidatedSessionGroupRow>,
) {
    for (chunk in rows.chunked(SqliteImportCommitChunkSize)) {
        SessionGroupsTable.batchUpsert(
            chunk,
            SessionGroupsTable.environmentId,
            SessionGroupsTable.cwdKey,
            shouldReturnGeneratedValues = false,
        ) { row ->
            this[SessionGroupsTable.environmentId] = environmentId
            this[SessionGroupsTable.cwdKey] = sessionGroupCwdKey(row.cwd)
            this[SessionGroupsTable.cwd] = row.cwd
            this[SessionGroupsTable.groupNonce] = row.groupNonce
        }
    }
}

private fun JdbcTransaction.insertSchedulesBatched(rows: List<ValidatedScheduleRow>) {
    for (chunk in rows.chunked(SqliteImportCommitChunkSize)) {
        SchedulesTable.batchInsert(chunk, shouldReturnGeneratedValues = false) { row ->
            this[SchedulesTable.scheduleId] = row.scheduleId
            this[SchedulesTable.agentId] = row.agentId
            this[SchedulesTable.triggerAt] = row.triggerAt
            this[SchedulesTable.cron] = row.cron
            this[SchedulesTable.description] = row.description
            this[SchedulesTable.createdAt] = row.createdAt
        }
    }
}

private fun JdbcTransaction.verifyImportedCounts(metadata: ValidatedSourceMetadata) {
    fun assertCount(label: String, actual: Long, expected: Int) {
        if (actual != expected.toLong()) {
            throw SqliteImportException(
                code = SqliteImportErrorCode.VERIFICATION_FAILED,
                message = "Post-import count mismatch for $label: expected $expected, found $actual.",
            )
        }
    }

    assertCount("agents", AgentsTable.selectAll().count(), metadata.agents.size)
    assertCount(
        "root agents",
        AgentsTable.selectAll().where { AgentsTable.parentAgentId.isNull() }.count(),
        metadata.rootSessionsCount,
    )
    assertCount("agent_commits", AgentCommitsTable.selectAll().count(), metadata.commitStats.commitsCount)
    assertCount(
        "assistant_message_final commits",
        AgentCommitsTable.selectAll()
            .where { AgentCommitsTable.type eq AgentCommitType.AssistantMessageFinal.wireName }
            .count(),
        metadata.commitStats.expectedFinalAssistantCommitCount,
    )
    assertCount("session_catalog_view", SessionCatalogViewTable.selectAll().count(), metadata.catalogEntries.size)
    assertCount("session_groups", SessionGroupsTable.selectAll().count(), metadata.sessionGroups.size)
    assertCount("schedules", SchedulesTable.selectAll().count(), metadata.schedules.size)
}

private fun quotePgIdent(identifier: String): String {
    require(identifier.isNotBlank() && '\u0000' !in identifier) {
        "Invalid PostgreSQL identifier: '$identifier'"
    }
    return "\"" + identifier.replace("\"", "\"\"") + "\""
}
