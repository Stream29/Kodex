package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.app.backend.persistence.schema.DefaultReadOnlyRoleName
import io.github.stream29.kodex.app.backend.persistence.schema.KodexPersistenceVersionSpec
import io.github.stream29.kodex.app.backend.persistence.schema.KodexSchemaSource
import io.github.stream29.kodex.app.backend.persistence.schema.PostgresSchemaCatalog
import io.github.stream29.kodex.app.backend.persistence.schema.SchemaVersionColumnLayout
import io.github.stream29.kodex.app.backend.persistence.schema.SchemaVersionGateResult
import io.github.stream29.kodex.app.backend.persistence.schema.observeSchemaVersionColumnLayout
import io.github.stream29.kodex.app.backend.persistence.schema.verifyNoTransitionLeftoversInFinalSchema
import io.github.stream29.kodex.app.backend.persistence.schema.verifyOfflineDirectPredecessorSchemaVersion
import io.github.stream29.kodex.app.backend.persistence.schema.verifyRuntimeSchemaVersion
import io.github.stream29.kodex.app.backend.persistence.schema.verifyTransitionLForSettingsPreflight
import io.github.stream29.kodex.app.backend.persistence.schema.withBuiltinSearchPath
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
 * Closed read-only version-gating mode for [preflightSharedSettings] (DBXYZ R4 §3).
 *
 * Neither variant accepts an arbitrary target schema or arbitrary database version from caller
 * input: the target schema is always bound to `PostgresDatabase.schema` and the allowed schema
 * version is always derived exclusively from `KodexPersistenceVersionSpec.current()`.
 */
public sealed interface SharedSettingsPreflightMode {
    /**
     * Ordinary same-`D` preflight enforcing exact artifact schema version `D` (`maintenance = false`).
     * Never reads `legacy33` or any older structural predecessor and never falls back across versions.
     */
    public data object TargetSchema : SharedSettingsPreflightMode

    /**
     * Restricted H3-bound `--source` offline preflight enforcing this artifact's fixed direct
     * structural predecessor (`legacy33` only on the initial edge, otherwise exact `Df` with
     * `maintenance = false`).
     *
     * [signedExpectedSource] does not select an arbitrary version; it MUST equal
     * `KodexPersistenceVersionSpec.current().directPredecessor` so multi-edge transitions cannot
     * impersonate the terminal structural edge.
     */
    public data class DirectPredecessor(
        public val signedExpectedSource: KodexSchemaSource,
    ) : SharedSettingsPreflightMode
}

/**
 * Parses a strict `--source` token (`legacy33` or strict ASCII `major.minor.patch`, no trimming)
 * and verifies that it matches this artifact's fixed direct structural predecessor before any
 * database connection is opened (DBXYZ R4 §3).
 */
public fun resolveDirectPredecessorPreflightMode(
    rawSignedExpectedSource: String,
): SharedSettingsPreflightMode.DirectPredecessor {
    val parsed = KodexSchemaSource.parseStrict(
        raw = rawSignedExpectedSource,
        sourceLabel = "signed expected schema source (--source)",
    )
    val spec = KodexPersistenceVersionSpec.current()
    requireFixedDirectPredecessor(parsed, spec)
    return SharedSettingsPreflightMode.DirectPredecessor(signedExpectedSource = parsed)
}

/**
 * Resolves the preflight mode from an optional `--source` token without fallback:
 * - `null` selects [SharedSettingsPreflightMode.TargetSchema] (ordinary same-`D` preflight).
 * - non-null requires a strict token equal to `KodexPersistenceVersionSpec.current().directPredecessor`.
 */
public fun resolveSharedSettingsPreflightMode(
    rawSignedExpectedSource: String?,
): SharedSettingsPreflightMode =
    if (rawSignedExpectedSource == null) {
        SharedSettingsPreflightMode.TargetSchema
    } else {
        resolveDirectPredecessorPreflightMode(rawSignedExpectedSource)
    }

/**
 * Check both complete layers in one read-only `REPEATABLE READ` snapshot against this artifact's
 * exact required PostgreSQL schema version `D` (`maintenance = false`) before switching writers.
 * Reports only invalid rows (`bytes == null` if unreadable; never leaks raw JSON). An incomplete
 * scan or gate rejection throws.
 */
public fun preflightSharedSettings(
    database: PostgresDatabase,
    report: (scope: ResourceScope, key: String, revision: Long, bytes: Int?) -> Unit,
): Boolean = preflightSharedSettings(
    database = database,
    mode = SharedSettingsPreflightMode.TargetSchema,
    writerRoleName = null,
    customReadOnlyRole = null,
    report = report,
)

/**
 * Restricted H3-bound `--source` read-only preflight against this artifact's fixed direct
 * structural predecessor (`legacy33` only on the initial edge, otherwise exact `Df` with
 * `maintenance = false`; DBXYZ R4 §3).
 *
 * Requires [signedExpectedSource] to equal `KodexPersistenceVersionSpec.current().directPredecessor`
 * before touching PostgreSQL; never falls back to target `D` or arbitrary versions.
 */
public fun preflightSharedSettingsForDirectPredecessor(
    database: PostgresDatabase,
    signedExpectedSource: KodexSchemaSource,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
    report: (scope: ResourceScope, key: String, revision: Long, bytes: Int?) -> Unit,
): Boolean = preflightSharedSettings(
    database = database,
    mode = SharedSettingsPreflightMode.DirectPredecessor(signedExpectedSource),
    writerRoleName = writerRoleName,
    customReadOnlyRole = customReadOnlyRole,
    report = report,
)

/**
 * Check both complete layers in one read-only `REPEATABLE READ` snapshot with
 * `SET LOCAL row_security = off`, measuring both layers against this artifact's target wire budget
 * (`1 MiB`) and emitting only desensitized `(scope, key, revision, bytes?)` violations (DBXYZ R4 §3).
 *
 * - Target database and schema are bound exclusively to [database] (`database.config.database` and
 *   `database.schema`), never chosen from user input.
 * - [SharedSettingsPreflightMode.TargetSchema] gates on exact artifact schema version `D`
 *   (`maintenance = false`) via [verifyRuntimeSchemaVersion] and rejects `legacy33` or any predecessor.
 * - [SharedSettingsPreflightMode.DirectPredecessor] gates on the artifact's fixed direct structural
 *   predecessor via [verifyOfflineDirectPredecessorSchemaVersion], verifying equality with
 *   [SharedSettingsPreflightMode.DirectPredecessor.signedExpectedSource].
 * - Optional [writerRoleName] and [customReadOnlyRole] are passed strictly for read-only
 *   `schema_version` ACL verification in split-role deployments without elevating privileges.
 */
public fun preflightSharedSettings(
    database: PostgresDatabase,
    mode: SharedSettingsPreflightMode,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
    report: (scope: ResourceScope, key: String, revision: Long, bytes: Int?) -> Unit,
): Boolean {
    validatePreflightInputs(
        expectedDatabase = database.config.database,
        targetSchema = database.schema,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    )
    val spec = KodexPersistenceVersionSpec.current()
    if (mode is SharedSettingsPreflightMode.DirectPredecessor) {
        requireFixedDirectPredecessor(mode.signedExpectedSource, spec)
    }

    return database.physicalTransaction(isolation = PostgresTransactionIsolation.RepeatableReadReadOnly) {
        val jdbc = connection.connection as Connection
        val physIdent = quotePostgresIdentifier(database.schema)
        jdbc.createStatement().use { statement ->
            // Fail rather than silently certifying a subset if row policies are in effect.
            statement.execute("SET LOCAL row_security = off")
            // Acquire ACCESS SHARE on physical schema_version BEFORE the RR snapshot.
            statement.execute("LOCK TABLE $physIdent.schema_version IN ACCESS SHARE MODE")
            statement.executeQuery("SELECT pg_catalog.current_database(), pg_catalog.current_schema()").use { row ->
                check(
                    row.next() &&
                        row.getString(1) == database.config.database &&
                        row.getString(2) == database.schema &&
                        !row.next(),
                ) {
                    "PostgreSQL session database/schema identity does not match configured database " +
                        "'${database.config.database}' and schema '${database.schema}'."
                }
            }
        }

        val verifiedSchemaName = when (mode) {
            SharedSettingsPreflightMode.TargetSchema -> {
                val probe = PostgresSchemaCatalog(jdbc, database.schema)
                when (observeSchemaVersionColumnLayout(jdbc, probe.namespaceOid)) {
                    SchemaVersionColumnLayout.SemVerFiveColumn -> {
                        val gateResult = verifyRuntimeSchemaVersion(
                            connection = jdbc,
                            targetSchema = database.schema,
                            expectedDatabase = database.config.database,
                            spec = spec,
                            verifyAcl = true,
                            writerRoleName = writerRoleName,
                            customReadOnlyRole = customReadOnlyRole,
                        )
                        val matched = when (gateResult) {
                            is SchemaVersionGateResult.Matched -> gateResult
                            is SchemaVersionGateResult.Rejected -> error(gateResult.formatMessage())
                        }
                        verifyNoTransitionLeftoversInFinalSchema(jdbc, matched.schemaName, matched.namespaceOid)
                        check(matched.databaseName == database.config.database && matched.schemaName == database.schema) {
                            "Verified schema_version identity (${matched.databaseName}.${matched.schemaName}) does not match " +
                                "configured target (${database.config.database}.${database.schema})."
                        }
                        matched.schemaName
                    }
                    SchemaVersionColumnLayout.LegacyTwoColumn -> {
                        // On the legacy33 -> 0.24.0 edge, read-only TargetSchema preflight explicitly
                        // supports signed L0/L1 transition states (never pure legacy33 or drifted states).
                        verifyTransitionLForSettingsPreflight(
                            connection = jdbc,
                            physicalSchema = database.schema,
                            expectedDatabase = database.config.database,
                            spec = spec,
                            writerRoleName = writerRoleName,
                            customReadOnlyRole = customReadOnlyRole,
                        )
                        database.schema
                    }
                    SchemaVersionColumnLayout.Unknown -> error(
                        "PostgreSQL schema '${database.schema}' has an unrecognized schema_version column layout.",
                    )
                }
            }
            is SharedSettingsPreflightMode.DirectPredecessor -> {
                val gateResult = verifyOfflineDirectPredecessorSchemaVersion(
                    connection = jdbc,
                    targetSchema = database.schema,
                    expectedDatabase = database.config.database,
                    spec = spec,
                    signedExpectedSource = mode.signedExpectedSource,
                    verifyAcl = true,
                    writerRoleName = writerRoleName,
                    customReadOnlyRole = customReadOnlyRole,
                )
                val matched = when (gateResult) {
                    is SchemaVersionGateResult.Matched -> gateResult
                    is SchemaVersionGateResult.Rejected -> error(gateResult.formatMessage())
                }
                check(matched.databaseName == database.config.database && matched.schemaName == database.schema) {
                    "Verified schema_version identity (${matched.databaseName}.${matched.schemaName}) does not match " +
                        "configured target (${database.config.database}.${database.schema})."
                }
                matched.schemaName
            }
        }

        val schema = quotePostgresIdentifier(verifiedSchemaName)
        var valid = true
        jdbc.withBuiltinSearchPath {
            fun scan(scope: ResourceScope, query: String, measure: ResultSet.(SharedSettingsPatch) -> Int) {
                jdbc.prepareStatement(query).use { statement ->
                    // A forward-only PostgreSQL cursor fetches bounded batches in primary key order.
                    statement.fetchSize = 4
                    statement.executeQuery().use { rows ->
                        while (rows.next()) {
                            val key = checkNotNull(rows.getString(1)) {
                                "Shared settings preflight encountered a null primary key in ${scope.name.lowercase()} layer."
                            }
                            val revision = rows.getLong(2)
                            check(!rows.wasNull()) {
                                "Shared settings preflight encountered a null revision in ${scope.name.lowercase()} layer."
                            }
                            val bytes = try {
                                rows.measure(decodeSettingsPatch(requireNotNull(rows.getString(3))))
                            } catch (_: IllegalArgumentException) {
                                null
                            }
                            if (bytes == null || bytes > SharedSettingsLayerMaxBytes) {
                                valid = false
                                report(scope, key, revision, bytes)
                            }
                        }
                    }
                }
            }
            scan(
                ResourceScope.User,
                """SELECT user_id, revision, settings_json, rejected_tenant_context_dirs_json, custom_context_dirs_json
                   FROM $schema.user_shared_settings ORDER BY user_id""",
            ) { patch ->
                userLayerBytes(
                    patch,
                    decodeSettingsDirsStrict(requireNotNull(getString(4))),
                    decodeSettingsDirsStrict(requireNotNull(getString(5))),
                )
            }
            scan(
                ResourceScope.Tenant,
                "SELECT tenant_id, revision, settings_json, context_dirs_json FROM $schema.tenant_shared_settings ORDER BY tenant_id",
            ) { patch ->
                tenantLayerBytes(patch, decodeSettingsDirsStrict(requireNotNull(getString(4))))
            }
        }
        valid
    }
}

private fun validatePreflightInputs(
    expectedDatabase: String,
    targetSchema: String,
    writerRoleName: String?,
    customReadOnlyRole: String?,
) {
    require(expectedDatabase.isNotBlank() && '\u0000' !in expectedDatabase) {
        "PostgreSQL database name must not be blank or contain NUL bytes."
    }
    require(targetSchema.isNotBlank() && '\u0000' !in targetSchema) {
        "PostgreSQL schema name must not be blank or contain NUL bytes."
    }
    if (writerRoleName != null) {
        require(writerRoleName.isNotBlank() && '\u0000' !in writerRoleName) {
            "Writer role name must not be blank or contain NUL bytes."
        }
        require(writerRoleName != DefaultReadOnlyRoleName) {
            "Default read-only role '$DefaultReadOnlyRoleName' cannot be used as runtime writer role."
        }
    }
    if (customReadOnlyRole != null) {
        require(customReadOnlyRole.isNotBlank() && '\u0000' !in customReadOnlyRole) {
            "Custom read-only role name must not be blank or contain NUL bytes."
        }
    }
    if (writerRoleName != null && customReadOnlyRole != null) {
        require(writerRoleName != customReadOnlyRole) {
            "Configured writer role and custom read-only SQL role must be distinct (both were '$writerRoleName')."
        }
    }
}

private fun requireFixedDirectPredecessor(
    signedExpectedSource: KodexSchemaSource,
    spec: KodexPersistenceVersionSpec,
) {
    val fixedPredecessor = spec.directPredecessor
    require(signedExpectedSource == fixedPredecessor) {
        "Signed source '${signedExpectedSource.token}' does not match this artifact's fixed direct " +
            "predecessor '${fixedPredecessor.token}' for target '${spec.schemaVersion.canonical}' " +
            "(edge scripts/maintenance/${spec.terminalEdgeDirectoryName}/); multi-edge transitions " +
            "cannot use --source and require an approved cumulative contract."
    }
}
