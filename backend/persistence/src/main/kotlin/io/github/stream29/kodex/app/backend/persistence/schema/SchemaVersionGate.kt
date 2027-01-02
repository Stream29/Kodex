package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import java.sql.Connection
import java.sql.ResultSet

/**
 * Strict three-part PostgreSQL schema / application semantic version (`major.minor.patch`)
 * compared component-wise as three non-negative 32-bit integers (DBXYZ §2–§3).
 *
 * Never packs components into a single integer and never compares canonical strings
 * lexicographically.
 */
public data class KodexSchemaVersion(
    public val major: Int,
    public val minor: Int,
    public val patch: Int,
) : Comparable<KodexSchemaVersion> {
    init {
        require(major >= 0) { "Schema version major component must be non-negative (actual=$major)." }
        require(minor >= 0) { "Schema version minor component must be non-negative (actual=$minor)." }
        require(patch >= 0) { "Schema version patch component must be non-negative (actual=$patch)." }
    }

    public val canonical: String
        get() = "$major.$minor.$patch"

    override fun compareTo(other: KodexSchemaVersion): Int {
        val majorCmp = major.compareTo(other.major)
        if (majorCmp != 0) return majorCmp
        val minorCmp = minor.compareTo(other.minor)
        if (minorCmp != 0) return minorCmp
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = canonical

    public companion object {
        /**
         * Parses a strict ASCII three-part version (`0|[1-9][0-9]*` per segment, `0..Int.MAX_VALUE`).
         * Rejects BOM, CR, LF, whitespace, signs, `v` prefix, leading zeros, Unicode digits,
         * extra or missing segments, suffixes, and Int32 overflow without trimming.
         */
        public fun parseStrict(raw: String, sourceLabel: String = "schema version"): KodexSchemaVersion {
            require(raw.isNotEmpty()) { "$sourceLabel must not be empty." }
            val segments = IntArray(3)
            var segmentIndex = 0
            var segmentLength = 0
            var firstDigit = -1
            var accumulator = 0L

            for (index in raw.indices) {
                val ch = raw[index]
                if (ch == '.') {
                    require(segmentLength > 0) {
                        "$sourceLabel has an empty numeric segment at character index $index."
                    }
                    require(segmentIndex < 2) {
                        "$sourceLabel must contain exactly three dot-separated ASCII segments."
                    }
                    segments[segmentIndex] = accumulator.toInt()
                    segmentIndex += 1
                    segmentLength = 0
                    firstDigit = -1
                    accumulator = 0L
                } else if (ch in '0'..'9') {
                    val digit = ch.code - '0'.code
                    if (segmentLength == 0) {
                        firstDigit = digit
                    } else {
                        require(firstDigit != 0) {
                            "$sourceLabel must not have leading zeros in segment ${segmentIndex + 1}."
                        }
                    }
                    accumulator = accumulator * 10L + digit.toLong()
                    require(accumulator <= Int.MAX_VALUE.toLong()) {
                        "$sourceLabel segment ${segmentIndex + 1} overflows Int32 (0..${Int.MAX_VALUE})."
                    }
                    segmentLength += 1
                } else {
                    throw IllegalArgumentException(
                        "$sourceLabel contains illegal character U+${ch.code.toString(16).padStart(4, '0')} " +
                            "at index $index; expected strict ASCII major.minor.patch without whitespace, " +
                            "prefix, suffix, or non-ASCII digits.",
                    )
                }
            }

            require(segmentLength > 0 && segmentIndex == 2) {
                "$sourceLabel must contain exactly three dot-separated ASCII segments (major.minor.patch)."
            }
            segments[2] = accumulator.toInt()
            return KodexSchemaVersion(segments[0], segments[1], segments[2])
        }

        public fun parseStrictOrNull(raw: String): KodexSchemaVersion? =
            try {
                parseStrict(raw)
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}

/**
 * Source node of a structural migration edge (DBXYZ §1–§2).
 *
 * [Legacy33] is strictly the root predecessor of the initial structural edge and is NEVER
 * numerically comparable to a three-part [KodexSchemaVersion].
 */
public sealed interface KodexSchemaSource {
    public val token: String

    public data object Legacy33 : KodexSchemaSource {
        public const val LEGACY_VERSION_INT: Int = 33
        override val token: String = "legacy33"
        override fun toString(): String = token
    }

    public data class SemVer(
        public val version: KodexSchemaVersion,
    ) : KodexSchemaSource {
        override val token: String
            get() = version.canonical

        override fun toString(): String = token
    }

    public companion object {
        public fun parseStrict(raw: String, sourceLabel: String = "schema source"): KodexSchemaSource =
            if (raw == Legacy33.token) {
                Legacy33
            } else {
                SemVer(KodexSchemaVersion.parseStrict(raw, sourceLabel))
            }
    }
}

/** Single ordered structural migration edge `source -> target` under `scripts/maintenance/<directoryName>/`. */
public data class KodexSchemaEdge(
    public val directoryName: String,
    public val source: KodexSchemaSource,
    public val target: KodexSchemaVersion,
) {
    init {
        require(directoryName == "to-${target.major}-${target.minor}-${target.patch}") {
            "Edge directory '$directoryName' must match canonical target 'to-${target.major}-${target.minor}-${target.patch}'."
        }
        if (source is KodexSchemaSource.SemVer) {
            require(source.version < target) {
                "Structural edge '$directoryName' must strictly increase (${source.version.canonical} -> ${target.canonical})."
            }
        }
    }
}

/**
 * Immutable artifact version contract combining application version `A`, sparse required
 * PostgreSQL schema version `D`, direct structural predecessor `Df` (or `legacy33`), and
 * the complete ordered structural edge chain (DBXYZ §1–§3).
 *
 * Use [current] to load the build-generated artifact spec from `GeneratedKodexPersistenceVersions`
 * without leaking generated internal classes outside `:backend-persistence`.
 */
public data class KodexPersistenceVersionSpec(
    public val applicationVersion: KodexSchemaVersion,
    public val schemaEdgeChain: List<KodexSchemaEdge>,
) {
    init {
        require(schemaEdgeChain.isNotEmpty()) {
            "schemaEdgeChain must not be empty."
        }
        require(schemaEdgeChain.first().source == KodexSchemaSource.Legacy33) {
            "schemaEdgeChain must begin from legacy33 (actual=${schemaEdgeChain.first().source.token})."
        }
        for (i in 1 until schemaEdgeChain.size) {
            val previous = schemaEdgeChain[i - 1]
            val current = schemaEdgeChain[i]
            require(current.source == KodexSchemaSource.SemVer(previous.target)) {
                "Disconnected structural edge chain between '${previous.directoryName}' " +
                    "(${previous.target.canonical}) and '${current.directoryName}' (${current.source.token})."
            }
            require(previous.target < current.target) {
                "Non-monotonic structural edge chain: ${previous.target.canonical} -> ${current.target.canonical}."
            }
        }
        require(schemaEdgeChain.last().target <= applicationVersion) {
            "Terminal schema version ${schemaEdgeChain.last().target.canonical} exceeds " +
                "application version ${applicationVersion.canonical}."
        }
    }

    public val schemaVersion: KodexSchemaVersion
        get() = schemaEdgeChain.last().target

    public val directPredecessor: KodexSchemaSource
        get() = schemaEdgeChain.last().source

    public val terminalEdgeDirectoryName: String
        get() = schemaEdgeChain.last().directoryName

    public fun applicableEdgeHintForLegacyLayout(): String {
        val firstEdge = schemaEdgeChain.first()
        return if (schemaEdgeChain.size == 1 && directPredecessor == KodexSchemaSource.Legacy33) {
            "Apply offline paired migration scripts/maintenance/${firstEdge.directoryName}/ " +
                "(legacy33 -> ${schemaVersion.canonical})."
        } else {
            val path = schemaEdgeChain.joinToString(" -> ") { it.directoryName }
            "Legacy schema requires an approved cumulative offline upgrade plan across structural edges " +
                "[$path] (legacy33 -> ${schemaVersion.canonical}); do not bypass intermediate steps."
        }
    }

    public fun applicableEdgeHintForObserved(observed: ObservedSchemaVersion): String = when (observed) {
        ObservedSchemaVersion.Legacy33 -> applicableEdgeHintForLegacyLayout()
        is ObservedSchemaVersion.LegacyInteger ->
            "Observed unsupported legacy integer schema_version=${observed.version} " +
                "(expected ${schemaVersion.canonical}; app ${applicationVersion.canonical}). " +
                "Only exact legacy33 is a valid root predecessor for scripts/maintenance/${schemaEdgeChain.first().directoryName}/; " +
                "remediate offline to legacy33 first or inspect database integrity."
        is ObservedSchemaVersion.SemVer -> when {
            observed.maintenance ->
                "Database schema ${observed.version.canonical} is currently in maintenance mode (maintenance=true). " +
                    "Verify the active operation/maintenance transaction and complete or roll back offline before startup."
            observed.version == schemaVersion ->
                "Schema version matches expected ${schemaVersion.canonical}."
            observed.version > schemaVersion ->
                "Database schema ${observed.version.canonical} is newer than this artifact's required schema " +
                    "${schemaVersion.canonical} (app ${applicationVersion.canonical}). " +
                    "Refusing to run an older artifact against a newer schema; never auto-downgrade."
            else -> {
                val directMatch = directPredecessor as? KodexSchemaSource.SemVer
                if (directMatch != null && directMatch.version == observed.version) {
                    "Apply offline paired migration scripts/maintenance/$terminalEdgeDirectoryName/ " +
                        "(${observed.version.canonical} -> ${schemaVersion.canonical})."
                } else {
                    val startIdx = schemaEdgeChain.indexOfFirst {
                        val src = it.source as? KodexSchemaSource.SemVer
                        src?.version == observed.version
                    }
                    if (startIdx >= 0) {
                        val remaining = schemaEdgeChain.subList(startIdx, schemaEdgeChain.size)
                            .joinToString(" -> ") { it.directoryName }
                        "Database schema ${observed.version.canonical} trails ${schemaVersion.canonical} by multiple " +
                            "structural edges [$remaining]; an approved cumulative offline upgrade contract is required."
                    } else {
                        "Database schema ${observed.version.canonical} is below ${schemaVersion.canonical} and does not " +
                            "match any known edge predecessor in this artifact's structural chain; manual inspection required."
                    }
                }
            }
        }
    }

    public companion object {
        /** Reads the artifact's generated version contract from U1 [GeneratedKodexPersistenceVersions]. */
        public fun current(): KodexPersistenceVersionSpec = KodexPersistenceVersionSpec(
            applicationVersion = GeneratedKodexPersistenceVersions.applicationVersion.toPublic(),
            schemaEdgeChain = GeneratedKodexPersistenceVersions.schemaEdgeChain.map { edge ->
                KodexSchemaEdge(
                    directoryName = edge.directoryName,
                    source = edge.source.toPublic(),
                    target = edge.target.toPublic(),
                )
            },
        )
    }
}

private fun GeneratedKodexSemVer.toPublic(): KodexSchemaVersion =
    KodexSchemaVersion(major = major, minor = minor, patch = patch)

private fun GeneratedKodexSchemaSource.toPublic(): KodexSchemaSource = when (this) {
    GeneratedKodexSchemaSource.Legacy33 -> KodexSchemaSource.Legacy33
    is GeneratedKodexSchemaSource.SemVer -> KodexSchemaSource.SemVer(version.toPublic())
}

/** Observed row payload from a structurally and ACL-verified `schema_version` table. */
public sealed interface ObservedSchemaVersion {
    public val displayToken: String

    public data class SemVer(
        public val version: KodexSchemaVersion,
        public val maintenance: Boolean,
    ) : ObservedSchemaVersion {
        override val displayToken: String
            get() = if (maintenance) "${version.canonical} (maintenance=true)" else version.canonical
    }

    /** Exact `legacy33` (`version = 33`, `singleton = true`) recognized ONLY by designated offline entry points. */
    public data object Legacy33 : ObservedSchemaVersion {
        override val displayToken: String = KodexSchemaSource.Legacy33.token
    }

    /** Non-33 integer value observed in a legacy 2-column table (always rejected, including `-1` sentinels). */
    public data class LegacyInteger(
        public val version: Int,
    ) : ObservedSchemaVersion {
        override val displayToken: String
            get() = "legacy_int($version)"
    }
}

/** Version comparison direction reported on every gate outcome (DBXYZ §3). */
public enum class SchemaVersionDirection {
    MATCHED,
    BELOW_EXPECTED,
    ABOVE_EXPECTED,
    IN_MAINTENANCE,
    UNKNOWN,
}

/** Machine-readable rejection category for strict `schema_version` validation (DBXYZ §3). */
public enum class SchemaVersionRejectionReason {
    DATABASE_MISMATCH,
    NAMESPACE_NOT_FOUND,
    UNTRUSTED_NAMESPACE,
    TABLE_MISSING,
    MIXED_OR_CORRUPT_LAYOUT,
    LEGACY_LAYOUT_REJECTED_AT_RUNTIME,
    INVALID_STRUCTURE,
    INVALID_ACL,
    MISSING_ROW,
    MULTIPLE_ROWS,
    INVALID_SINGLETON,
    NULL_COLUMN_VALUE,
    NEGATIVE_VERSION_COMPONENT,
    LEGACY_UNSUPPORTED_INTEGER_VERSION,
    IN_MAINTENANCE,
    BELOW_EXPECTED,
    ABOVE_EXPECTED,
    PREDECESSOR_MISMATCH,
    UNEXPECTED_LAYOUT_FOR_PREDECESSOR,
}

/** Structured outcome for runtime and offline `schema_version` gates without swallowing cancellation. */
public sealed interface SchemaVersionGateResult {
    public data class Matched(
        public val databaseName: String,
        public val schemaName: String,
        public val namespaceOid: Long,
        public val observed: ObservedSchemaVersion,
        public val expectedTarget: String,
        public val applicationVersion: KodexSchemaVersion,
    ) : SchemaVersionGateResult

    public data class Rejected(
        public val reason: SchemaVersionRejectionReason,
        public val direction: SchemaVersionDirection,
        public val databaseName: String?,
        public val schemaName: String?,
        public val namespaceOid: Long?,
        public val observed: ObservedSchemaVersion?,
        public val expectedTarget: String,
        public val applicationVersion: KodexSchemaVersion,
        public val applicableEdgeHint: String?,
        public val details: List<String>,
    ) : SchemaVersionGateResult {
        public fun formatMessage(): String {
            val location = buildString {
                if (databaseName != null) append("db='").append(databaseName).append("'")
                if (schemaName != null) {
                    if (isNotEmpty()) append(", ")
                    append("schema='").append(schemaName).append("'")
                    if (namespaceOid != null) append(" (oid=").append(namespaceOid).append(")")
                }
            }.ifEmpty { "unknown target" }
            val observedText = observed?.displayToken ?: "unknown"
            val detailPreview = if (details.isEmpty()) {
                ""
            } else {
                val shown = details.take(10).joinToString("; ")
                val extra = if (details.size > 10) "; ... (+${details.size - 10} more)" else ""
                " Details: $shown$extra."
            }
            val hintText = applicableEdgeHint?.let { " $it" }.orEmpty()
            return "PostgreSQL schema_version check failed [$reason, direction=$direction] on $location: " +
                "observed=$observedText, expected=$expectedTarget, app=${applicationVersion.canonical}.$detailPreview$hintText"
        }
    }
}

/** Structured result of offline `schema_version` inspection before target/predecessor matching. */
public sealed interface OfflineSchemaVersionInspection {
    public data class Valid(
        public val databaseName: String,
        public val schemaName: String,
        public val namespaceOid: Long,
        public val observed: ObservedSchemaVersion,
    ) : OfflineSchemaVersionInspection

    public data class Invalid(
        public val rejected: SchemaVersionGateResult.Rejected,
    ) : OfflineSchemaVersionInspection
}

/** Fixed advisory lock domain for `migrate` and offline schema initialization (DBXYZ §3). */
internal const val SchemaInitAdvisoryLockDomain: String = "kodex.schema.init"

/**
 * Acquires the transaction-scoped schema initialization advisory lock using PG-catalog-qualified
 * `pg_advisory_xact_lock(hashtext('kodex.schema.init'), namespaceOid::oid::int4)` (DBXYZ §3).
 */
internal fun acquireSchemaInitAdvisoryLock(
    connection: Connection,
    namespaceOid: Long,
) {
    require(namespaceOid > 0L) { "PostgreSQL namespace OID must be positive (actual=$namespaceOid)." }
    check(!connection.autoCommit) {
        "Acquiring the schema initialization advisory lock requires an active transaction."
    }
    connection.prepareStatement(
        """
        SELECT pg_catalog.pg_advisory_xact_lock(
            pg_catalog.hashtext(?::pg_catalog.text),
            (?::pg_catalog.oid)::pg_catalog.int4
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, SchemaInitAdvisoryLockDomain)
        stmt.setLong(2, namespaceOid)
        stmt.execute()
    }
}

/**
 * Builds the exact DBXYZ §3 fresh empty-schema DDL + single initial row `(D, false)` for
 * `schema_version`, matching [schemaVersionTableContract] verbatim.
 */
internal fun schemaVersionFreshDdl(
    schema: String,
    targetVersion: KodexSchemaVersion = KodexPersistenceVersionSpec.current().schemaVersion,
): List<String> {
    require(schema.isNotBlank() && '\u0000' !in schema) {
        "PostgreSQL schema name must not be blank or contain NUL bytes."
    }
    val s = quotePostgresIdentifier(schema)
    return listOf(
        "CREATE TABLE $s.schema_version (" +
            "singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton), " +
            "major INTEGER NOT NULL CONSTRAINT schema_version_major_nonnegative CHECK (major >= 0), " +
            "minor INTEGER NOT NULL CONSTRAINT schema_version_minor_nonnegative CHECK (minor >= 0), " +
            "patch INTEGER NOT NULL CONSTRAINT schema_version_patch_nonnegative CHECK (patch >= 0), " +
            "maintenance BOOLEAN NOT NULL" +
            ")",
        "INSERT INTO $s.schema_version (singleton, major, minor, patch, maintenance) " +
            "VALUES (TRUE, ${targetVersion.major}, ${targetVersion.minor}, ${targetVersion.patch}, FALSE)",
    )
}

/**
 * Offline-only structural contract for the historical PG33 2-column `schema_version` layout.
 *
 * NEVER added to `coreTableContracts` or `managedTableContracts`, and NEVER accepted by runtime
 * startup gates. Used exclusively by designated offline inspection/predecessor readers.
 */
internal fun legacy33SchemaVersionTableContract(): TableStructureContract = TableStructureContract(
    name = SchemaVersionTableName,
    columns = setOf(
        ColumnContract(
            name = "singleton",
            type = "bool",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf("true")),
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "version",
            type = "int4",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.None,
            collation = CollationKind.None,
        ),
    ),
    constraints = listOf(
        PrimaryKeyConstraint(
            name = null,
            columns = listOf("singleton"),
            backingIndex = IndexContract(
                binding = IndexBinding.ByConstraintOid,
                unique = true,
                primary = true,
                keySlots = listOf(
                    IndexKeySlotContract(
                        ordinal = 1,
                        target = IndexKeyTarget.Column("singleton"),
                        order = IndexKeyOrder(descending = false, nullsFirst = false),
                        collation = CollationKind.None,
                    ),
                ),
                includeColumns = emptyList(),
            ),
        ),
        CheckConstraint(
            name = null,
            searchPathScope = CheckDeparseScope.BUILTIN,
            definition = CheckDefinitionExpectation.ExactOneOf(setOf("CHECK (singleton)")),
        ),
    ),
    closedConstraintCounts = ConstraintTypeCounts(
        check = 1,
        primaryKey = 1,
        unique = 0,
        foreignKey = 0,
        exclusion = 0,
        trigger = 0,
    ),
    indexes = emptyList(),
)

/**
 * Strict runtime `schema_version` gate (DBXYZ §3):
 * - Verifies database identity, trusted namespace OID/name, ordinary permanent table without
 *   inheritance/partitioning, exact 3-part columns/constraints/closed counts, single valid PK
 *   backing index, valid owner, zero RLS/FORCE RLS/policies/triggers/rules, and PG54 ACL matrix
 *   on `schema_version` BEFORE reading any row.
 * - Reads the entire table without `WHERE` and without coercing SQL `NULL` to `0`/`false`.
 * - NEVER recognizes or permits `legacy33` compatibility startup.
 * - Rejects `maintenance = true`, missing/multiple/invalid rows, negative components, and any
 *   version other than exact `spec.schemaVersion` (`D`).
 */
public fun verifyRuntimeSchemaVersion(
    connection: Connection,
    targetSchema: String? = null,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): SchemaVersionGateResult = evaluateRuntimeSchemaVersion(
    connection = connection,
    preloadedProjection = null,
    targetSchema = targetSchema,
    expectedDatabase = expectedDatabase,
    spec = spec,
    preloadedAcl = null,
    verifyAcl = verifyAcl,
    writerRoleName = writerRoleName,
    customReadOnlyRole = customReadOnlyRole,
)

/** Throwing wrapper over [verifyRuntimeSchemaVersion] returning the verified exact `D`. */
public fun requireRuntimeSchemaVersion(
    connection: Connection,
    targetSchema: String? = null,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): KodexSchemaVersion = unwrapMatchedSemVer(
    verifyRuntimeSchemaVersion(
        connection = connection,
        targetSchema = targetSchema,
        expectedDatabase = expectedDatabase,
        spec = spec,
        verifyAcl = verifyAcl,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    ),
)

/**
 * Designated offline `schema_version` inspector (for `migrate`, `migrate --verify-only`, and
 * offline maintenance tools).
 *
 * Recognizes ONLY:
 * - Exact valid 3-part layout (`singleton`, `major`, `minor`, `patch`, `maintenance`)
 * - Exact valid `legacy33` 2-column layout (`singleton`, `version`), distinguishing `version = 33`
 *   ([ObservedSchemaVersion.Legacy33]) from any unsupported integer value
 *   ([ObservedSchemaVersion.LegacyInteger])
 *
 * Rejects mixed columns, missing/corrupt constraints or indexes, unexpected RLS/policies/triggers/
 * rules, untrusted namespaces, ACL violations, and missing/multiple/null/invalid rows.
 */
public fun inspectOfflineSchemaVersion(
    connection: Connection,
    targetSchema: String? = null,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): OfflineSchemaVersionInspection = evaluateOfflineInspection(
    connection = connection,
    preloadedProjection = null,
    targetSchema = targetSchema,
    expectedDatabase = expectedDatabase,
    spec = spec,
    preloadedAcl = null,
    verifyAcl = verifyAcl,
    writerRoleName = writerRoleName,
    customReadOnlyRole = customReadOnlyRole,
)

/**
 * Designated offline `migrate` / `migrate --verify-only` target gate on an existing schema.
 *
 * Uses [inspectOfflineSchemaVersion] to diagnose `legacy33`, older/newer versions, and maintenance
 * state accurately, while ONLY returning [SchemaVersionGateResult.Matched] for exact
 * `(spec.schemaVersion, maintenance = false)` in the 3-part layout. NEVER accepts `legacy33` as
 * current and NEVER performs writes or auto-upgrades.
 */
public fun verifyOfflineMigrateTargetSchemaVersion(
    connection: Connection,
    targetSchema: String? = null,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): SchemaVersionGateResult = evaluateOfflineMigrateTarget(
    inspection = inspectOfflineSchemaVersion(
        connection = connection,
        targetSchema = targetSchema,
        expectedDatabase = expectedDatabase,
        spec = spec,
        verifyAcl = verifyAcl,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    ),
    spec = spec,
)

/** Throwing wrapper over [verifyOfflineMigrateTargetSchemaVersion] returning verified exact `D`. */
public fun requireOfflineMigrateTargetSchemaVersion(
    connection: Connection,
    targetSchema: String? = null,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): KodexSchemaVersion = unwrapMatchedSemVer(
    verifyOfflineMigrateTargetSchemaVersion(
        connection = connection,
        targetSchema = targetSchema,
        expectedDatabase = expectedDatabase,
        spec = spec,
        verifyAcl = verifyAcl,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    ),
)

/**
 * Designated offline direct-predecessor gate for H3-bound `preflight-shared-settings --source`
 * (DBXYZ §3).
 *
 * - Reads strictly `spec.directPredecessor` (`legacy33` ONLY when the artifact's terminal edge
 *   starts from `legacy33`, otherwise exact `Df` with `maintenance = false`).
 * - When [signedExpectedSource] is supplied, asserts `signedExpectedSource == spec.directPredecessor`
 *   before touching the database so multi-edge upgrades can never impersonate a single edge.
 */
public fun verifyOfflineDirectPredecessorSchemaVersion(
    connection: Connection,
    targetSchema: String? = null,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    signedExpectedSource: KodexSchemaSource? = null,
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): SchemaVersionGateResult {
    val expectedSource = spec.directPredecessor
    if (signedExpectedSource != null && signedExpectedSource != expectedSource) {
        return SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.PREDECESSOR_MISMATCH,
            direction = SchemaVersionDirection.UNKNOWN,
            databaseName = expectedDatabase,
            schemaName = targetSchema,
            namespaceOid = null,
            observed = null,
            expectedTarget = expectedSource.token,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = "Signed source '${signedExpectedSource.token}' does not match this artifact's " +
                "fixed direct predecessor '${expectedSource.token}' for target '${spec.schemaVersion.canonical}' " +
                "(edge scripts/maintenance/${spec.terminalEdgeDirectoryName}/); multi-edge transitions require " +
                "an approved cumulative contract.",
            details = listOf(
                "signedExpectedSource=${signedExpectedSource.token}",
                "artifactDirectPredecessor=${expectedSource.token}",
            ),
        )
    }

    val inspection = inspectOfflineSchemaVersion(
        connection = connection,
        targetSchema = targetSchema,
        expectedDatabase = expectedDatabase,
        spec = spec,
        verifyAcl = verifyAcl,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    )
    return evaluateOfflineDirectPredecessor(inspection = inspection, spec = spec)
}

/** Throwing wrapper over [verifyOfflineDirectPredecessorSchemaVersion] returning verified direct predecessor. */
public fun requireOfflineDirectPredecessorSchemaVersion(
    connection: Connection,
    targetSchema: String? = null,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    signedExpectedSource: KodexSchemaSource? = null,
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): KodexSchemaSource {
    val result = verifyOfflineDirectPredecessorSchemaVersion(
        connection = connection,
        targetSchema = targetSchema,
        expectedDatabase = expectedDatabase,
        spec = spec,
        signedExpectedSource = signedExpectedSource,
        verifyAcl = verifyAcl,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    )
    return when (result) {
        is SchemaVersionGateResult.Matched -> when (val obs = result.observed) {
            ObservedSchemaVersion.Legacy33 -> KodexSchemaSource.Legacy33
            is ObservedSchemaVersion.SemVer -> KodexSchemaSource.SemVer(obs.version)
            is ObservedSchemaVersion.LegacyInteger -> error(
                "Unexpected non-33 legacy integer in matched predecessor result: ${obs.version}",
            )
        }
        is SchemaVersionGateResult.Rejected -> error(result.formatMessage())
    }
}

/** Composable internal overload reusing a pre-read PG54 [CatalogProjection] and optional [SchemaAclProjection]. */
internal fun verifyRuntimeSchemaVersionWithCatalog(
    connection: Connection,
    projection: CatalogProjection,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    aclProjection: SchemaAclProjection? = null,
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): SchemaVersionGateResult = evaluateRuntimeSchemaVersion(
    connection = connection,
    preloadedProjection = projection,
    targetSchema = projection.objects.schema,
    expectedDatabase = expectedDatabase,
    spec = spec,
    preloadedAcl = aclProjection,
    verifyAcl = verifyAcl,
    writerRoleName = writerRoleName,
    customReadOnlyRole = customReadOnlyRole,
)

/** Throwing wrapper over [verifyRuntimeSchemaVersionWithCatalog]. */
internal fun requireRuntimeSchemaVersionWithCatalog(
    connection: Connection,
    projection: CatalogProjection,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    aclProjection: SchemaAclProjection? = null,
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): KodexSchemaVersion = unwrapMatchedSemVer(
    verifyRuntimeSchemaVersionWithCatalog(
        connection = connection,
        projection = projection,
        expectedDatabase = expectedDatabase,
        spec = spec,
        aclProjection = aclProjection,
        verifyAcl = verifyAcl,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    ),
)

/** Composable internal overload reusing a pre-read PG54 [CatalogProjection] for offline inspection. */
internal fun inspectOfflineSchemaVersionWithCatalog(
    connection: Connection,
    projection: CatalogProjection,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    aclProjection: SchemaAclProjection? = null,
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): OfflineSchemaVersionInspection = evaluateOfflineInspection(
    connection = connection,
    preloadedProjection = projection,
    targetSchema = projection.objects.schema,
    expectedDatabase = expectedDatabase,
    spec = spec,
    preloadedAcl = aclProjection,
    verifyAcl = verifyAcl,
    writerRoleName = writerRoleName,
    customReadOnlyRole = customReadOnlyRole,
)

/** Composable internal overload reusing a pre-read PG54 [CatalogProjection] for offline migrate verification. */
internal fun verifyOfflineMigrateTargetSchemaVersionWithCatalog(
    connection: Connection,
    projection: CatalogProjection,
    expectedDatabase: String? = null,
    spec: KodexPersistenceVersionSpec = KodexPersistenceVersionSpec.current(),
    aclProjection: SchemaAclProjection? = null,
    verifyAcl: Boolean = true,
    writerRoleName: String? = null,
    customReadOnlyRole: String? = null,
): SchemaVersionGateResult = evaluateOfflineMigrateTarget(
    inspection = inspectOfflineSchemaVersionWithCatalog(
        connection = connection,
        projection = projection,
        expectedDatabase = expectedDatabase,
        spec = spec,
        aclProjection = aclProjection,
        verifyAcl = verifyAcl,
        writerRoleName = writerRoleName,
        customReadOnlyRole = customReadOnlyRole,
    ),
    spec = spec,
)

/**
 * Pure structural, index-closure, non-RLS, zero-policy, zero-trigger, zero-rule, and owner
 * validator for `schema_version`, reusing PG54's [SchemaComparator.compare].
 */
internal fun verifySchemaVersionStructure(
    projection: CatalogProjection,
    rewriteRuleNames: List<String>,
    ownerRoleExists: Boolean,
    expectedContract: TableStructureContract = schemaVersionTableContract(),
): List<SchemaDifference> = buildList {
    require(expectedContract.name == SchemaVersionTableName) {
        "Expected contract for '$SchemaVersionTableName' (actual='${expectedContract.name}')."
    }
    addAll(
        SchemaComparator.compare(
            projection = projection,
            contract = SchemaContract(
                tables = listOf(expectedContract),
                sequences = emptyList(),
                retiredRelations = emptySet(),
            ),
        ),
    )

    val relation = projection.objects.relations[SchemaVersionTableName] ?: return@buildList

    if (relation.ownerOid <= 0L || !ownerRoleExists) {
        add(
            SchemaDifference(
                objectType = "table",
                objectName = SchemaVersionTableName,
                field = "owner",
                expected = "valid existing pg_roles owner OID",
                actual = "ownerOid=${relation.ownerOid}, exists=$ownerRoleExists",
            ),
        )
    }

    if (relation.rowSecurity) {
        add(
            SchemaDifference(
                objectType = "table",
                objectName = SchemaVersionTableName,
                field = "relrowsecurity",
                expected = "false",
                actual = "true",
            ),
        )
    }
    if (relation.forceRowSecurity) {
        add(
            SchemaDifference(
                objectType = "table",
                objectName = SchemaVersionTableName,
                field = "relforcerowsecurity",
                expected = "false",
                actual = "true",
            ),
        )
    }

    val unexpectedPolicies = projection.policies
        .filter { it.relationOid == relation.oid }
        .sortedWith(compareBy(CatalogPolicy::name, CatalogPolicy::oid))
    for (policy in unexpectedPolicies) {
        add(
            SchemaDifference(
                objectType = "rls_policy",
                objectName = "$SchemaVersionTableName.${policy.name}",
                field = "exists",
                expected = "absent",
                actual = "present (polcmd=${policy.command}, polpermissive=${policy.permissive})",
            ),
        )
    }

    val unexpectedTriggers = projection.triggers
        .filter { it.relationOid == relation.oid }
        .sortedWith(compareBy(CatalogTrigger::name, CatalogTrigger::oid))
    for (trigger in unexpectedTriggers) {
        add(
            SchemaDifference(
                objectType = "trigger",
                objectName = "$SchemaVersionTableName.${trigger.name}",
                field = "exists",
                expected = "absent",
                actual = "present (internal=${trigger.internal}, enabled=${trigger.enabled})",
            ),
        )
    }

    for (ruleName in rewriteRuleNames.sorted()) {
        add(
            SchemaDifference(
                objectType = "rule",
                objectName = "$SchemaVersionTableName.$ruleName",
                field = "exists",
                expected = "absent",
                actual = "present",
            ),
        )
    }

    // Closed index set: only the primary key backing index (bound via pg_constraint.conindid) is permitted.
    val pkBackingOids = projection.objects.constraints[SchemaVersionTableName]
        .orEmpty()
        .filter { it.type == "p" && it.indexOid != 0L }
        .mapTo(HashSet(), CatalogConstraint::indexOid)
    val actualIndexes = projection.objects.indexes[SchemaVersionTableName]
        .orEmpty()
        .sortedWith(compareBy(CatalogIndex::name, CatalogIndex::oid))
    for (index in actualIndexes) {
        if (index.oid !in pkBackingOids) {
            add(
                SchemaDifference(
                    objectType = "index",
                    objectName = "$SchemaVersionTableName.${index.name}",
                    field = "unexpected",
                    expected = "only primary key backing index",
                    actual = "present (unique=${index.unique}, primary=${index.primary}, " +
                        "valid=${index.valid}, ready=${index.ready}, live=${index.live}, oid=${index.oid})",
                ),
            )
        }
    }
}

/**
 * Pure PG54-aligned owner & ACL verifier scoped strictly to `schema_version` (DBXYZ §3):
 * - Single-role owner is legal (`pg_has_role(writer, owner, 'USAGE')`).
 * - Split-role non-owner writer must hold `SELECT` ONLY (no `INSERT`/`UPDATE`/`DELETE`/`TRUNCATE`/
 *   `REFERENCES`/`TRIGGER`/`MAINTAIN`, no column write/reference grants).
 * - `PUBLIC`, default `kodex_sql_ro` (when present), optional [customReadOnlyRole], and any
 *   unrelated non-owner role must hold ZERO table and column privileges on `schema_version`.
 * - Zero `WITH GRANT OPTION` (`is_grantable`) entries on table or column ACLs.
 */
internal fun verifySchemaVersionAcl(
    projection: SchemaAclProjection,
    writerRoleName: String = projection.currentUserName,
    customReadOnlyRole: String? = null,
): List<SchemaDifference> {
    require(writerRoleName.isNotBlank() && '\u0000' !in writerRoleName) {
        "Writer role name must not be blank or contain NUL bytes."
    }
    require(writerRoleName != DefaultReadOnlyRoleName) {
        "Default read-only role '$DefaultReadOnlyRoleName' cannot be used as runtime writer role."
    }
    if (customReadOnlyRole != null) {
        require(customReadOnlyRole.isNotBlank() && '\u0000' !in customReadOnlyRole) {
            "Custom read-only role name must not be blank or contain NUL bytes."
        }
        require(writerRoleName != customReadOnlyRole) {
            "Configured writer role and custom read-only SQL role must be distinct (both were '$writerRoleName')."
        }
    }

    val diffs = mutableListOf<SchemaDifference>()
    val rel = projection.relationsByName[SchemaVersionTableName]
    if (rel == null) {
        diffs += SchemaDifference("table", SchemaVersionTableName, "exists", "present", "missing")
        return diffs
    }
    if (rel.kind != "r") {
        diffs += SchemaDifference("table", SchemaVersionTableName, "relkind", "r", rel.kind)
    }
    if (rel.ownerOid !in projection.rolesByOid) {
        diffs += SchemaDifference(
            "table",
            SchemaVersionTableName,
            "owner",
            "existing role in pg_roles",
            "missing role oid=${rel.ownerOid}",
        )
    }

    // 1. PUBLIC must hold zero effective table/column privileges and zero explicit PUBLIC ACL entries.
    val publicEff = projection.publicPrivileges.relationPrivileges[rel.oid]
    if (publicEff == null) {
        diffs += SchemaDifference("acl_public", SchemaVersionTableName, "effective_privileges", "probed", "missing")
    } else {
        if (publicEff.tablePrivileges.isNotEmpty()) {
            diffs += SchemaDifference(
                "acl_public",
                SchemaVersionTableName,
                "table_privileges",
                "none",
                publicEff.tablePrivileges.map(TablePrivilege::name).sorted().joinToString(","),
            )
        }
        if (publicEff.anyColumnPrivileges.isNotEmpty()) {
            diffs += SchemaDifference(
                "acl_public",
                SchemaVersionTableName,
                "column_privileges",
                "none",
                publicEff.anyColumnPrivileges.map(ColumnPrivilege::name).sorted().joinToString(","),
            )
        }
    }
    for (entry in rel.aclEntries) {
        if (entry.isPublic) {
            diffs += SchemaDifference(
                "acl_public",
                SchemaVersionTableName,
                "raw_table_acl",
                "none",
                "PUBLIC:${entry.privilegeType}",
            )
        }
        if (entry.isGrantable) {
            diffs += SchemaDifference(
                "acl_grantable",
                SchemaVersionTableName,
                "table_grant_option",
                "none",
                formatVersionAclEntry(projection, entry),
            )
        }
    }
    for (colEntry in rel.columnAclEntries) {
        val target = "$SchemaVersionTableName.${colEntry.columnName}"
        if (colEntry.grant.isPublic) {
            diffs += SchemaDifference(
                "acl_public",
                target,
                "raw_column_acl",
                "none",
                "PUBLIC:${colEntry.grant.privilegeType}",
            )
        }
        if (colEntry.grant.isGrantable) {
            diffs += SchemaDifference(
                "acl_grantable",
                target,
                "column_grant_option",
                "none",
                formatVersionAclEntry(projection, colEntry.grant),
            )
        }
    }

    // 2. Named read-only roles (default kodex_sql_ro and optional customReadOnlyRole) must have zero access.
    val defaultReader = projection.defaultReaderRole
    if (defaultReader != null) {
        verifyReaderHasNoSchemaVersionAccess(projection, rel, defaultReader, "acl_default_reader", diffs)
    }
    if (customReadOnlyRole != null) {
        val customReader = projection.rolesByName[customReadOnlyRole]
        if (customReader == null) {
            val wasRequested = customReadOnlyRole in projection.requestedRoleNames ||
                customReadOnlyRole in projection.missingRequestedRoles
            diffs += SchemaDifference(
                "reader_role",
                customReadOnlyRole,
                if (wasRequested) "exists" else "projection_loaded",
                if (wasRequested) "present" else "requested",
                if (wasRequested) "missing" else "not_requested",
            )
        } else {
            verifyReaderHasNoSchemaVersionAccess(projection, rel, customReader, "acl_custom_reader", diffs)
        }
    }

    // 3. Runtime writer role: owner is legal; non-owner must hold SELECT only.
    val writerRole = projection.rolesByName[writerRoleName]
    if (writerRole == null) {
        val wasRequested = writerRoleName in projection.requestedRoleNames ||
            writerRoleName in projection.missingRequestedRoles ||
            writerRoleName == projection.currentUserName
        diffs += SchemaDifference(
            "writer_role",
            writerRoleName,
            if (wasRequested) "exists" else "projection_loaded",
            if (wasRequested) "present" else "requested",
            if (wasRequested) "missing" else "not_requested",
        )
        return diffs
    }
    val writerEff = projection.rolePrivilegesByOid[writerRole.oid]?.relationPrivileges?.get(rel.oid)
    if (writerEff == null) {
        diffs += SchemaDifference("writer_role", writerRoleName, "effective_privileges", "probed", "missing")
    } else if (!projection.isRelationOwner(writerRole.oid, rel.oid)) {
        if (TablePrivilege.SELECT !in writerEff.tablePrivileges) {
            diffs += SchemaDifference(
                "acl_writer",
                SchemaVersionTableName,
                "table_privileges",
                "SELECT",
                writerEff.tablePrivileges.map(TablePrivilege::name).sorted().joinToString(",").ifEmpty { "none" },
            )
        }
        val relevantTablePrivs = if (projection.supportsMaintainPrivilege) {
            TablePrivilege.entries.toSet()
        } else {
            TablePrivilege.entries.toSet() - TablePrivilege.MAINTAIN
        }
        val forbiddenTable = (writerEff.tablePrivileges intersect (relevantTablePrivs - TablePrivilege.SELECT))
        if (forbiddenTable.isNotEmpty()) {
            diffs += SchemaDifference(
                "acl_writer",
                SchemaVersionTableName,
                "forbidden_table_privileges",
                "none (SELECT only)",
                forbiddenTable.map(TablePrivilege::name).sorted().joinToString(","),
            )
        }
        val forbiddenColumn = writerEff.anyColumnPrivileges intersect ForbiddenNonOwnerColumnPrivileges
        if (forbiddenColumn.isNotEmpty()) {
            diffs += SchemaDifference(
                "acl_writer",
                SchemaVersionTableName,
                "forbidden_column_privileges",
                "none (SELECT only)",
                forbiddenColumn.map(ColumnPrivilege::name).sorted().joinToString(","),
            )
        }
    }

    // 4. Non-PUBLIC grantee closure on table and column ACL entries.
    for (entry in rel.aclEntries) {
        if (entry.isPublic) continue
        verifyNonPublicVersionAclEntry(
            projection = projection,
            rel = rel,
            writerRole = writerRole,
            customReadOnlyRole = customReadOnlyRole,
            targetName = SchemaVersionTableName,
            fieldPrefix = "table",
            entry = entry,
            diffs = diffs,
        )
    }
    for (colEntry in rel.columnAclEntries) {
        if (colEntry.grant.isPublic) continue
        verifyNonPublicVersionAclEntry(
            projection = projection,
            rel = rel,
            writerRole = writerRole,
            customReadOnlyRole = customReadOnlyRole,
            targetName = "$SchemaVersionTableName.${colEntry.columnName}",
            fieldPrefix = "column",
            entry = colEntry.grant,
            diffs = diffs,
        )
    }

    return diffs
}

private const val SchemaVersionTableName: String = "schema_version"

private val ThreePartColumnNames: Set<String> = setOf("singleton", "major", "minor", "patch", "maintenance")
private val ThreePartVersionColumnNames: Set<String> = setOf("major", "minor", "patch", "maintenance")
private val LegacyIntegerColumnNames: Set<String> = setOf("singleton", "version")

private val ForbiddenNonOwnerColumnPrivileges: Set<ColumnPrivilege> = setOf(
    ColumnPrivilege.INSERT,
    ColumnPrivilege.UPDATE,
    ColumnPrivilege.REFERENCES,
)

private enum class SchemaVersionTableLayout {
    THREE_PART,
    LEGACY_INTEGER,
    MIXED,
    CORRUPT,
}

private sealed interface SnapshotLookupResult {
    data class Ready(
        val databaseName: String,
        val projection: CatalogProjection,
        val rewriteRuleNames: List<String>,
        val ownerRoleExists: Boolean,
    ) : SnapshotLookupResult

    data class Failed(
        val rejected: SchemaVersionGateResult.Rejected,
    ) : SnapshotLookupResult
}

private data class RawThreePartRow(
    val singleton: Boolean?,
    val major: Int?,
    val minor: Int?,
    val patch: Int?,
    val maintenance: Boolean?,
)

private data class RawLegacyRow(
    val singleton: Boolean?,
    val version: Int?,
)

private fun unwrapMatchedSemVer(result: SchemaVersionGateResult): KodexSchemaVersion = when (result) {
    is SchemaVersionGateResult.Matched -> when (val obs = result.observed) {
        is ObservedSchemaVersion.SemVer -> obs.version
        ObservedSchemaVersion.Legacy33,
        is ObservedSchemaVersion.LegacyInteger,
        -> error("Unexpected non-semver observed value in matched result: ${obs.displayToken}")
    }
    is SchemaVersionGateResult.Rejected -> error(result.formatMessage())
}

private fun classifyTableLayout(columnNames: Set<String>): SchemaVersionTableLayout = when {
    columnNames == ThreePartColumnNames -> SchemaVersionTableLayout.THREE_PART
    columnNames == LegacyIntegerColumnNames -> SchemaVersionTableLayout.LEGACY_INTEGER
    "version" in columnNames && columnNames.any { it in ThreePartVersionColumnNames } -> SchemaVersionTableLayout.MIXED
    else -> SchemaVersionTableLayout.CORRUPT
}

private fun evaluateRuntimeSchemaVersion(
    connection: Connection,
    preloadedProjection: CatalogProjection?,
    targetSchema: String?,
    expectedDatabase: String?,
    spec: KodexPersistenceVersionSpec,
    preloadedAcl: SchemaAclProjection?,
    verifyAcl: Boolean,
    writerRoleName: String?,
    customReadOnlyRole: String?,
): SchemaVersionGateResult {
    val lookup = loadSchemaVersionSnapshot(
        connection = connection,
        preloadedProjection = preloadedProjection,
        targetSchema = targetSchema,
        expectedDatabase = expectedDatabase,
        expectedTargetDisplay = spec.schemaVersion.canonical,
        spec = spec,
    )
    val snapshot = when (lookup) {
        is SnapshotLookupResult.Ready -> lookup
        is SnapshotLookupResult.Failed -> return lookup.rejected
    }

    val objects = snapshot.projection.objects
    val actualColumnNames = objects.columns[SchemaVersionTableName].orEmpty().mapTo(HashSet(), CatalogColumn::name)
    val layout = classifyTableLayout(actualColumnNames)

    if (layout == SchemaVersionTableLayout.LEGACY_INTEGER) {
        return SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.LEGACY_LAYOUT_REJECTED_AT_RUNTIME,
            direction = SchemaVersionDirection.BELOW_EXPECTED,
            databaseName = snapshot.databaseName,
            schemaName = objects.schema,
            namespaceOid = objects.namespaceOid,
            observed = null,
            expectedTarget = spec.schemaVersion.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = spec.applicableEdgeHintForLegacyLayout(),
            details = listOf(
                "schema_version uses legacy integer layout (columns=${actualColumnNames.sorted()}); " +
                    "runtime startup requires three-part semver layout (no legacy compatibility startup)",
            ),
        )
    }

    val structureDiffs = verifySchemaVersionStructure(
        projection = snapshot.projection,
        rewriteRuleNames = snapshot.rewriteRuleNames,
        ownerRoleExists = snapshot.ownerRoleExists,
        expectedContract = schemaVersionTableContract(),
    )
    if (layout == SchemaVersionTableLayout.MIXED || layout == SchemaVersionTableLayout.CORRUPT) {
        return SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.MIXED_OR_CORRUPT_LAYOUT,
            direction = SchemaVersionDirection.UNKNOWN,
            databaseName = snapshot.databaseName,
            schemaName = objects.schema,
            namespaceOid = objects.namespaceOid,
            observed = null,
            expectedTarget = spec.schemaVersion.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = "Inspect incomplete or corrupted schema_version layout offline; do not auto-repair.",
            details = listOf("columns=${actualColumnNames.sorted()}") + structureDiffs.map(::formatSchemaVersionDiff),
        )
    }
    if (structureDiffs.isNotEmpty()) {
        return SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.INVALID_STRUCTURE,
            direction = SchemaVersionDirection.UNKNOWN,
            databaseName = snapshot.databaseName,
            schemaName = objects.schema,
            namespaceOid = objects.namespaceOid,
            observed = null,
            expectedTarget = spec.schemaVersion.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = "Verify schema_version DDL, constraints, indexes, rules, triggers, RLS, and owner offline.",
            details = structureDiffs.map(::formatSchemaVersionDiff),
        )
    }

    if (verifyAcl) {
        val aclRejection = checkSchemaVersionAclForSnapshot(
            connection = connection,
            snapshot = snapshot,
            preloadedAcl = preloadedAcl,
            writerRoleName = writerRoleName,
            customReadOnlyRole = customReadOnlyRole,
            expectedTargetDisplay = spec.schemaVersion.canonical,
            spec = spec,
        )
        if (aclRejection != null) return aclRejection
    }

    val rowInspection = readThreePartSchemaVersionRow(
        connection = connection,
        snapshot = snapshot,
        expectedTargetDisplay = spec.schemaVersion.canonical,
        spec = spec,
    )
    val observed = when (rowInspection) {
        is OfflineSchemaVersionInspection.Valid -> rowInspection.observed as ObservedSchemaVersion.SemVer
        is OfflineSchemaVersionInspection.Invalid -> return rowInspection.rejected
    }

    return matchExpectedSemVer(
        snapshot = snapshot,
        observed = observed,
        expectedVersion = spec.schemaVersion,
        spec = spec,
    )
}

private fun evaluateOfflineInspection(
    connection: Connection,
    preloadedProjection: CatalogProjection?,
    targetSchema: String?,
    expectedDatabase: String?,
    spec: KodexPersistenceVersionSpec,
    preloadedAcl: SchemaAclProjection?,
    verifyAcl: Boolean,
    writerRoleName: String?,
    customReadOnlyRole: String?,
): OfflineSchemaVersionInspection {
    val lookup = loadSchemaVersionSnapshot(
        connection = connection,
        preloadedProjection = preloadedProjection,
        targetSchema = targetSchema,
        expectedDatabase = expectedDatabase,
        expectedTargetDisplay = spec.schemaVersion.canonical,
        spec = spec,
    )
    val snapshot = when (lookup) {
        is SnapshotLookupResult.Ready -> lookup
        is SnapshotLookupResult.Failed -> return OfflineSchemaVersionInspection.Invalid(lookup.rejected)
    }

    val objects = snapshot.projection.objects
    val actualColumnNames = objects.columns[SchemaVersionTableName].orEmpty().mapTo(HashSet(), CatalogColumn::name)
    val layout = classifyTableLayout(actualColumnNames)

    val expectedContract = when (layout) {
        SchemaVersionTableLayout.THREE_PART -> schemaVersionTableContract()
        SchemaVersionTableLayout.LEGACY_INTEGER -> legacy33SchemaVersionTableContract()
        SchemaVersionTableLayout.MIXED,
        SchemaVersionTableLayout.CORRUPT,
        -> {
            val diffs = verifySchemaVersionStructure(
                projection = snapshot.projection,
                rewriteRuleNames = snapshot.rewriteRuleNames,
                ownerRoleExists = snapshot.ownerRoleExists,
                expectedContract = schemaVersionTableContract(),
            )
            return OfflineSchemaVersionInspection.Invalid(
                SchemaVersionGateResult.Rejected(
                    reason = SchemaVersionRejectionReason.MIXED_OR_CORRUPT_LAYOUT,
                    direction = SchemaVersionDirection.UNKNOWN,
                    databaseName = snapshot.databaseName,
                    schemaName = objects.schema,
                    namespaceOid = objects.namespaceOid,
                    observed = null,
                    expectedTarget = spec.schemaVersion.canonical,
                    applicationVersion = spec.applicationVersion,
                    applicableEdgeHint = "Inspect mixed or partially migrated schema_version columns offline; never auto-repair.",
                    details = listOf("columns=${actualColumnNames.sorted()}") + diffs.map(::formatSchemaVersionDiff),
                ),
            )
        }
    }

    val structureDiffs = verifySchemaVersionStructure(
        projection = snapshot.projection,
        rewriteRuleNames = snapshot.rewriteRuleNames,
        ownerRoleExists = snapshot.ownerRoleExists,
        expectedContract = expectedContract,
    )
    if (structureDiffs.isNotEmpty()) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.INVALID_STRUCTURE,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = spec.schemaVersion.canonical,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Verify schema_version structure, constraints, indexes, rules, triggers, RLS, and owner offline.",
                details = structureDiffs.map(::formatSchemaVersionDiff),
            ),
        )
    }

    if (verifyAcl) {
        val aclRejection = checkSchemaVersionAclForSnapshot(
            connection = connection,
            snapshot = snapshot,
            preloadedAcl = preloadedAcl,
            writerRoleName = writerRoleName,
            customReadOnlyRole = customReadOnlyRole,
            expectedTargetDisplay = spec.schemaVersion.canonical,
            spec = spec,
        )
        if (aclRejection != null) return OfflineSchemaVersionInspection.Invalid(aclRejection)
    }

    return when (layout) {
        SchemaVersionTableLayout.THREE_PART -> readThreePartSchemaVersionRow(
            connection = connection,
            snapshot = snapshot,
            expectedTargetDisplay = spec.schemaVersion.canonical,
            spec = spec,
        )
        SchemaVersionTableLayout.LEGACY_INTEGER -> readLegacySchemaVersionRow(
            connection = connection,
            snapshot = snapshot,
            expectedTargetDisplay = spec.schemaVersion.canonical,
            spec = spec,
        )
        SchemaVersionTableLayout.MIXED,
        SchemaVersionTableLayout.CORRUPT,
        -> error("Unreachable mixed/corrupt layout after guard.")
    }
}

private fun evaluateOfflineMigrateTarget(
    inspection: OfflineSchemaVersionInspection,
    spec: KodexPersistenceVersionSpec,
): SchemaVersionGateResult {
    val valid = when (inspection) {
        is OfflineSchemaVersionInspection.Valid -> inspection
        is OfflineSchemaVersionInspection.Invalid -> return inspection.rejected
    }
    return when (val obs = valid.observed) {
        is ObservedSchemaVersion.SemVer -> matchExpectedSemVerValues(
            databaseName = valid.databaseName,
            schemaName = valid.schemaName,
            namespaceOid = valid.namespaceOid,
            observed = obs,
            expectedVersion = spec.schemaVersion,
            spec = spec,
        )
        ObservedSchemaVersion.Legacy33 -> SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.BELOW_EXPECTED,
            direction = SchemaVersionDirection.BELOW_EXPECTED,
            databaseName = valid.databaseName,
            schemaName = valid.schemaName,
            namespaceOid = valid.namespaceOid,
            observed = obs,
            expectedTarget = spec.schemaVersion.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = spec.applicableEdgeHintForObserved(obs),
            details = listOf("Automatic upgrade from legacy33 is disabled."),
        )
        is ObservedSchemaVersion.LegacyInteger -> SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.LEGACY_UNSUPPORTED_INTEGER_VERSION,
            direction = SchemaVersionDirection.UNKNOWN,
            databaseName = valid.databaseName,
            schemaName = valid.schemaName,
            namespaceOid = valid.namespaceOid,
            observed = obs,
            expectedTarget = spec.schemaVersion.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = spec.applicableEdgeHintForObserved(obs),
            details = listOf("Unsupported legacy integer schema_version=${obs.version} (expected 33 for root predecessor or ${spec.schemaVersion.canonical})."),
        )
    }
}

private fun evaluateOfflineDirectPredecessor(
    inspection: OfflineSchemaVersionInspection,
    spec: KodexPersistenceVersionSpec,
): SchemaVersionGateResult {
    val expectedSource = spec.directPredecessor
    val valid = when (inspection) {
        is OfflineSchemaVersionInspection.Valid -> inspection
        is OfflineSchemaVersionInspection.Invalid -> return inspection.rejected.copy(
            expectedTarget = expectedSource.token,
        )
    }
    return when (expectedSource) {
        KodexSchemaSource.Legacy33 -> when (val obs = valid.observed) {
            ObservedSchemaVersion.Legacy33 -> SchemaVersionGateResult.Matched(
                databaseName = valid.databaseName,
                schemaName = valid.schemaName,
                namespaceOid = valid.namespaceOid,
                observed = obs,
                expectedTarget = expectedSource.token,
                applicationVersion = spec.applicationVersion,
            )
            is ObservedSchemaVersion.LegacyInteger -> SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.LEGACY_UNSUPPORTED_INTEGER_VERSION,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = valid.databaseName,
                schemaName = valid.schemaName,
                namespaceOid = valid.namespaceOid,
                observed = obs,
                expectedTarget = expectedSource.token,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Offline --source preflight for scripts/maintenance/${spec.terminalEdgeDirectoryName}/ " +
                    "requires exact legacy33 (version=33), not integer ${obs.version}.",
                details = listOf("observed_legacy_integer=${obs.version}"),
            )
            is ObservedSchemaVersion.SemVer -> SchemaVersionGateResult.Rejected(
                reason = if (obs.maintenance) {
                    SchemaVersionRejectionReason.IN_MAINTENANCE
                } else {
                    SchemaVersionRejectionReason.UNEXPECTED_LAYOUT_FOR_PREDECESSOR
                },
                direction = if (obs.maintenance) SchemaVersionDirection.IN_MAINTENANCE else SchemaVersionDirection.ABOVE_EXPECTED,
                databaseName = valid.databaseName,
                schemaName = valid.schemaName,
                namespaceOid = valid.namespaceOid,
                observed = obs,
                expectedTarget = expectedSource.token,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Database already uses three-part schema version ${obs.displayToken}; " +
                    "if it already matches target ${spec.schemaVersion.canonical}, run ordinary target preflight instead of --source.",
                details = listOf("expected_source=legacy33", "observed=${obs.displayToken}"),
            )
        }
        is KodexSchemaSource.SemVer -> when (val obs = valid.observed) {
            is ObservedSchemaVersion.SemVer -> matchExpectedPredecessorSemVer(
                databaseName = valid.databaseName,
                schemaName = valid.schemaName,
                namespaceOid = valid.namespaceOid,
                observed = obs,
                expectedPredecessor = expectedSource.version,
                spec = spec,
            )
            ObservedSchemaVersion.Legacy33 -> SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.BELOW_EXPECTED,
                direction = SchemaVersionDirection.BELOW_EXPECTED,
                databaseName = valid.databaseName,
                schemaName = valid.schemaName,
                namespaceOid = valid.namespaceOid,
                observed = obs,
                expectedTarget = expectedSource.token,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Artifact direct predecessor is ${expectedSource.token}, not legacy33; " +
                    "do not use --source across multiple structural edges.",
                details = listOf("observed=legacy33", "expected_direct_predecessor=${expectedSource.token}"),
            )
            is ObservedSchemaVersion.LegacyInteger -> SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.LEGACY_UNSUPPORTED_INTEGER_VERSION,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = valid.databaseName,
                schemaName = valid.schemaName,
                namespaceOid = valid.namespaceOid,
                observed = obs,
                expectedTarget = expectedSource.token,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Artifact direct predecessor is ${expectedSource.token}; " +
                    "legacy integer schema_version=${obs.version} is not valid.",
                details = listOf("observed_legacy_integer=${obs.version}"),
            )
        }
    }
}

private fun matchExpectedPredecessorSemVer(
    databaseName: String,
    schemaName: String,
    namespaceOid: Long,
    observed: ObservedSchemaVersion.SemVer,
    expectedPredecessor: KodexSchemaVersion,
    spec: KodexPersistenceVersionSpec,
): SchemaVersionGateResult {
    if (observed.maintenance) {
        return SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.IN_MAINTENANCE,
            direction = SchemaVersionDirection.IN_MAINTENANCE,
            databaseName = databaseName,
            schemaName = schemaName,
            namespaceOid = namespaceOid,
            observed = observed,
            expectedTarget = expectedPredecessor.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = "Database schema ${observed.version.canonical} is in maintenance mode (maintenance=true); " +
                "cannot run offline --source preflight for predecessor ${expectedPredecessor.canonical}.",
            details = listOf("schema_version.maintenance=true"),
        )
    }
    val cmp = observed.version.compareTo(expectedPredecessor)
    return when {
        cmp == 0 -> SchemaVersionGateResult.Matched(
            databaseName = databaseName,
            schemaName = schemaName,
            namespaceOid = namespaceOid,
            observed = observed,
            expectedTarget = expectedPredecessor.canonical,
            applicationVersion = spec.applicationVersion,
        )
        cmp < 0 -> SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.BELOW_EXPECTED,
            direction = SchemaVersionDirection.BELOW_EXPECTED,
            databaseName = databaseName,
            schemaName = schemaName,
            namespaceOid = namespaceOid,
            observed = observed,
            expectedTarget = expectedPredecessor.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = "Database schema ${observed.version.canonical} is below artifact direct predecessor " +
                "${expectedPredecessor.canonical} (edge scripts/maintenance/${spec.terminalEdgeDirectoryName}/); " +
                "do not use --source across multiple structural edges.",
            details = listOf("observed=${observed.version.canonical} < expected_direct_predecessor=${expectedPredecessor.canonical}"),
        )
        else -> {
            val hint = if (observed.version == spec.schemaVersion) {
                "Database already matches target schema ${spec.schemaVersion.canonical}; " +
                    "run ordinary target preflight instead of --source."
            } else {
                "Database schema ${observed.version.canonical} is above artifact direct predecessor " +
                    "${expectedPredecessor.canonical} (target ${spec.schemaVersion.canonical})."
            }
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.ABOVE_EXPECTED,
                direction = SchemaVersionDirection.ABOVE_EXPECTED,
                databaseName = databaseName,
                schemaName = schemaName,
                namespaceOid = namespaceOid,
                observed = observed,
                expectedTarget = expectedPredecessor.canonical,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = hint,
                details = listOf("observed=${observed.version.canonical} > expected_direct_predecessor=${expectedPredecessor.canonical}"),
            )
        }
    }
}

private fun matchExpectedSemVer(
    snapshot: SnapshotLookupResult.Ready,
    observed: ObservedSchemaVersion.SemVer,
    expectedVersion: KodexSchemaVersion,
    spec: KodexPersistenceVersionSpec,
): SchemaVersionGateResult = matchExpectedSemVerValues(
    databaseName = snapshot.databaseName,
    schemaName = snapshot.projection.objects.schema,
    namespaceOid = snapshot.projection.objects.namespaceOid,
    observed = observed,
    expectedVersion = expectedVersion,
    spec = spec,
)

private fun matchExpectedSemVerValues(
    databaseName: String,
    schemaName: String,
    namespaceOid: Long,
    observed: ObservedSchemaVersion.SemVer,
    expectedVersion: KodexSchemaVersion,
    spec: KodexPersistenceVersionSpec,
): SchemaVersionGateResult {
    if (observed.maintenance) {
        return SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.IN_MAINTENANCE,
            direction = SchemaVersionDirection.IN_MAINTENANCE,
            databaseName = databaseName,
            schemaName = schemaName,
            namespaceOid = namespaceOid,
            observed = observed,
            expectedTarget = expectedVersion.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = spec.applicableEdgeHintForObserved(observed),
            details = listOf("schema_version.maintenance=true"),
        )
    }
    val cmp = observed.version.compareTo(expectedVersion)
    return when {
        cmp == 0 -> SchemaVersionGateResult.Matched(
            databaseName = databaseName,
            schemaName = schemaName,
            namespaceOid = namespaceOid,
            observed = observed,
            expectedTarget = expectedVersion.canonical,
            applicationVersion = spec.applicationVersion,
        )
        cmp < 0 -> SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.BELOW_EXPECTED,
            direction = SchemaVersionDirection.BELOW_EXPECTED,
            databaseName = databaseName,
            schemaName = schemaName,
            namespaceOid = namespaceOid,
            observed = observed,
            expectedTarget = expectedVersion.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = spec.applicableEdgeHintForObserved(observed),
            details = listOf("observed=${observed.version.canonical} < expected=${expectedVersion.canonical}"),
        )
        else -> SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.ABOVE_EXPECTED,
            direction = SchemaVersionDirection.ABOVE_EXPECTED,
            databaseName = databaseName,
            schemaName = schemaName,
            namespaceOid = namespaceOid,
            observed = observed,
            expectedTarget = expectedVersion.canonical,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = spec.applicableEdgeHintForObserved(observed),
            details = listOf("observed=${observed.version.canonical} > expected=${expectedVersion.canonical}"),
        )
    }
}

private fun checkSchemaVersionAclForSnapshot(
    connection: Connection,
    snapshot: SnapshotLookupResult.Ready,
    preloadedAcl: SchemaAclProjection?,
    writerRoleName: String?,
    customReadOnlyRole: String?,
    expectedTargetDisplay: String,
    spec: KodexPersistenceVersionSpec,
): SchemaVersionGateResult.Rejected? {
    val objects = snapshot.projection.objects
    val acl = preloadedAcl ?: readSchemaAclProjection(
        connection = connection,
        namespaceOid = objects.namespaceOid,
        schema = objects.schema,
        requestedRoles = buildSet {
            if (writerRoleName != null) add(writerRoleName)
            if (customReadOnlyRole != null) add(customReadOnlyRole)
        },
        includeDefaultReaderIfPresent = true,
    )
    if (acl.schema.namespaceOid != objects.namespaceOid || acl.schema.schemaName != objects.schema) {
        return SchemaVersionGateResult.Rejected(
            reason = SchemaVersionRejectionReason.INVALID_ACL,
            direction = SchemaVersionDirection.UNKNOWN,
            databaseName = snapshot.databaseName,
            schemaName = objects.schema,
            namespaceOid = objects.namespaceOid,
            observed = null,
            expectedTarget = expectedTargetDisplay,
            applicationVersion = spec.applicationVersion,
            applicableEdgeHint = "ACL projection namespace does not match schema_version namespace.",
            details = listOf(
                "aclSchema=${acl.schema.schemaName}(oid=${acl.schema.namespaceOid})",
                "targetSchema=${objects.schema}(oid=${objects.namespaceOid})",
            ),
        )
    }
    val resolvedWriter = writerRoleName ?: acl.currentUserName
    val aclDiffs = verifySchemaVersionAcl(
        projection = acl,
        writerRoleName = resolvedWriter,
        customReadOnlyRole = customReadOnlyRole,
    )
    if (aclDiffs.isEmpty()) return null
    return SchemaVersionGateResult.Rejected(
        reason = SchemaVersionRejectionReason.INVALID_ACL,
        direction = SchemaVersionDirection.UNKNOWN,
        databaseName = snapshot.databaseName,
        schemaName = objects.schema,
        namespaceOid = objects.namespaceOid,
        observed = null,
        expectedTarget = expectedTargetDisplay,
        applicationVersion = spec.applicationVersion,
        applicableEdgeHint = "Fix schema_version owner/privileges offline; never auto-grant or auto-revoke during reads.",
        details = aclDiffs.map(::formatSchemaVersionDiff),
    )
}

private fun loadSchemaVersionSnapshot(
    connection: Connection,
    preloadedProjection: CatalogProjection?,
    targetSchema: String?,
    expectedDatabase: String?,
    expectedTargetDisplay: String,
    spec: KodexPersistenceVersionSpec,
): SnapshotLookupResult {
    check(!connection.autoCommit) {
        "Strict schema_version verification requires an active transaction (autoCommit = false)."
    }
    if (expectedDatabase != null) {
        require(expectedDatabase.isNotBlank() && '\u0000' !in expectedDatabase) {
            "Expected database name must not be blank or contain NUL bytes."
        }
    }

    // Resolve implicit schema fallback before switching search_path to pg_catalog, pg_temp.
    val requestedSchema = preloadedProjection?.objects?.schema
        ?: targetSchema?.takeIf(String::isNotBlank)
        ?: connection.schema?.takeIf(String::isNotBlank)
        ?: connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT pg_catalog.current_schema()").use { rs ->
                if (rs.next()) rs.getString(1) else null
            }
        }
    if (requestedSchema.isNullOrBlank()) {
        return SnapshotLookupResult.Failed(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.NAMESPACE_NOT_FOUND,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = expectedDatabase,
                schemaName = null,
                namespaceOid = null,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Specify an explicit trusted target PostgreSQL schema.",
                details = listOf("No active PostgreSQL schema could be resolved."),
            ),
        )
    }
    require('\u0000' !in requestedSchema) { "PostgreSQL schema name must not contain NUL bytes." }

    return connection.withBuiltinSearchPath {
        val actualDatabase = connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT pg_catalog.current_database()").use { rs ->
                check(rs.next()) { "Unable to read pg_catalog.current_database()." }
                checkNotNull(rs.getString(1)) { "pg_catalog.current_database() returned null." }
            }
        }
        if (expectedDatabase != null && actualDatabase != expectedDatabase) {
            return@withBuiltinSearchPath SnapshotLookupResult.Failed(
                SchemaVersionGateResult.Rejected(
                    reason = SchemaVersionRejectionReason.DATABASE_MISMATCH,
                    direction = SchemaVersionDirection.UNKNOWN,
                    databaseName = actualDatabase,
                    schemaName = requestedSchema,
                    namespaceOid = null,
                    observed = null,
                    expectedTarget = expectedTargetDisplay,
                    applicationVersion = spec.applicationVersion,
                    applicableEdgeHint = "Connect to the configured target database '$expectedDatabase'.",
                    details = listOf("expectedDatabase='$expectedDatabase'", "actualDatabase='$actualDatabase'"),
                ),
            )
        }

        val resolvedNamespace = if (preloadedProjection != null) {
            resolveVerifiedNamespace(connection, preloadedProjection.objects.namespaceOid, preloadedProjection.objects.schema)
        } else {
            resolveNamespaceByName(connection, requestedSchema)
        }
        if (resolvedNamespace == null) {
            return@withBuiltinSearchPath SnapshotLookupResult.Failed(
                SchemaVersionGateResult.Rejected(
                    reason = SchemaVersionRejectionReason.NAMESPACE_NOT_FOUND,
                    direction = SchemaVersionDirection.UNKNOWN,
                    databaseName = actualDatabase,
                    schemaName = requestedSchema,
                    namespaceOid = preloadedProjection?.objects?.namespaceOid,
                    observed = null,
                    expectedTarget = expectedTargetDisplay,
                    applicationVersion = spec.applicationVersion,
                    applicableEdgeHint = "Ensure target schema '$requestedSchema' exists in database '$actualDatabase'.",
                    details = listOf("pg_namespace match not found or drifted for '$requestedSchema'."),
                ),
            )
        }
        val (namespaceOid, schemaName, sqlSchema) = resolvedNamespace

        if (!connection.isTrustedSchemaNamespace(namespaceOid, schemaName)) {
            return@withBuiltinSearchPath SnapshotLookupResult.Failed(
                SchemaVersionGateResult.Rejected(
                    reason = SchemaVersionRejectionReason.UNTRUSTED_NAMESPACE,
                    direction = SchemaVersionDirection.UNKNOWN,
                    databaseName = actualDatabase,
                    schemaName = schemaName,
                    namespaceOid = namespaceOid,
                    observed = null,
                    expectedTarget = expectedTargetDisplay,
                    applicationVersion = spec.applicationVersion,
                    applicableEdgeHint = "Revoke CREATE on schema '$schemaName' from PUBLIC and untrusted roles.",
                    details = listOf("Schema '$schemaName' (oid=$namespaceOid) failed PG54 trust check."),
                ),
            )
        }

        val projection = preloadedProjection
            ?: readSingleTableSchemaVersionProjection(connection, namespaceOid, schemaName, sqlSchema)
        val relation = projection.objects.relations[SchemaVersionTableName]
            ?: return@withBuiltinSearchPath SnapshotLookupResult.Failed(
                SchemaVersionGateResult.Rejected(
                    reason = SchemaVersionRejectionReason.TABLE_MISSING,
                    direction = SchemaVersionDirection.UNKNOWN,
                    databaseName = actualDatabase,
                    schemaName = schemaName,
                    namespaceOid = namespaceOid,
                    observed = null,
                    expectedTarget = expectedTargetDisplay,
                    applicationVersion = spec.applicationVersion,
                    applicableEdgeHint = "Initialize an empty schema with authorized migrate or inspect target schema '$schemaName'.",
                    details = listOf("Table '$schemaName.$SchemaVersionTableName' does not exist."),
                ),
            )

        val rewriteRuleNames = readRewriteRuleNames(connection, relation.oid)
        val ownerRoleExists = checkRoleExists(connection, relation.ownerOid)
        SnapshotLookupResult.Ready(
            databaseName = actualDatabase,
            projection = projection,
            rewriteRuleNames = rewriteRuleNames,
            ownerRoleExists = ownerRoleExists,
        )
    }
}

private fun readThreePartSchemaVersionRow(
    connection: Connection,
    snapshot: SnapshotLookupResult.Ready,
    expectedTargetDisplay: String,
    spec: KodexPersistenceVersionSpec,
): OfflineSchemaVersionInspection {
    val objects = snapshot.projection.objects
    val quotedSchema = quotePostgresIdentifier(objects.schema)
    val rows = connection.withBuiltinSearchPath {
        val collected = mutableListOf<RawThreePartRow>()
        connection.createStatement().use { stmt ->
            // Full table scan without WHERE so false/null singleton or extra bad rows are never hidden.
            stmt.executeQuery(
                "SELECT singleton, major, minor, patch, maintenance FROM $quotedSchema.$SchemaVersionTableName",
            ).use { rs ->
                while (rs.next()) {
                    collected += RawThreePartRow(
                        singleton = rs.readStrictBoolean(1, "singleton"),
                        major = rs.readStrictInt(2, "major"),
                        minor = rs.readStrictInt(3, "minor"),
                        patch = rs.readStrictInt(4, "patch"),
                        maintenance = rs.readStrictBoolean(5, "maintenance"),
                    )
                    if (collected.size >= 2) break
                }
            }
        }
        collected
    }

    if (rows.isEmpty()) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.MISSING_ROW,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Table schema_version contains 0 rows; never auto-insert missing version rows.",
                details = listOf("row_count=0"),
            ),
        )
    }
    if (rows.size > 1) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.MULTIPLE_ROWS,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Table schema_version contains multiple rows; inspect and remediate offline.",
                details = listOf("row_count>=2"),
            ),
        )
    }

    val row = rows.single()
    if (row.singleton != true) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.INVALID_SINGLETON,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Expected single row with singleton=true in schema_version.",
                details = listOf("singleton=${row.singleton}"),
            ),
        )
    }
    val major = row.major
    val minor = row.minor
    val patch = row.patch
    val maintenance = row.maintenance
    if (major == null || minor == null || patch == null || maintenance == null) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.NULL_COLUMN_VALUE,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "NULL values in schema_version are invalid and never coerced to 0 or false.",
                details = listOf("major=$major", "minor=$minor", "patch=$patch", "maintenance=$maintenance"),
            ),
        )
    }
    if (major < 0 || minor < 0 || patch < 0) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.NEGATIVE_VERSION_COMPONENT,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Negative or sentinel version components (e.g. -1) are forbidden.",
                details = listOf("major=$major", "minor=$minor", "patch=$patch"),
            ),
        )
    }

    return OfflineSchemaVersionInspection.Valid(
        databaseName = snapshot.databaseName,
        schemaName = objects.schema,
        namespaceOid = objects.namespaceOid,
        observed = ObservedSchemaVersion.SemVer(
            version = KodexSchemaVersion(major = major, minor = minor, patch = patch),
            maintenance = maintenance,
        ),
    )
}

private fun readLegacySchemaVersionRow(
    connection: Connection,
    snapshot: SnapshotLookupResult.Ready,
    expectedTargetDisplay: String,
    spec: KodexPersistenceVersionSpec,
): OfflineSchemaVersionInspection {
    val objects = snapshot.projection.objects
    val quotedSchema = quotePostgresIdentifier(objects.schema)
    val rows = connection.withBuiltinSearchPath {
        val collected = mutableListOf<RawLegacyRow>()
        connection.createStatement().use { stmt ->
            // Full table scan without WHERE so bad singleton or extra rows are never hidden.
            stmt.executeQuery(
                "SELECT singleton, version FROM $quotedSchema.$SchemaVersionTableName",
            ).use { rs ->
                while (rs.next()) {
                    collected += RawLegacyRow(
                        singleton = rs.readStrictBoolean(1, "singleton"),
                        version = rs.readStrictInt(2, "version"),
                    )
                    if (collected.size >= 2) break
                }
            }
        }
        collected
    }

    if (rows.isEmpty()) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.MISSING_ROW,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Legacy schema_version contains 0 rows; never auto-insert missing rows.",
                details = listOf("row_count=0"),
            ),
        )
    }
    if (rows.size > 1) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.MULTIPLE_ROWS,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Legacy schema_version contains multiple rows; inspect offline.",
                details = listOf("row_count>=2"),
            ),
        )
    }
    val row = rows.single()
    if (row.singleton != true) {
        return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.INVALID_SINGLETON,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "Expected single row with singleton=true in legacy schema_version.",
                details = listOf("singleton=${row.singleton}"),
            ),
        )
    }
    val version = row.version
        ?: return OfflineSchemaVersionInspection.Invalid(
            SchemaVersionGateResult.Rejected(
                reason = SchemaVersionRejectionReason.NULL_COLUMN_VALUE,
                direction = SchemaVersionDirection.UNKNOWN,
                databaseName = snapshot.databaseName,
                schemaName = objects.schema,
                namespaceOid = objects.namespaceOid,
                observed = null,
                expectedTarget = expectedTargetDisplay,
                applicationVersion = spec.applicationVersion,
                applicableEdgeHint = "NULL version in legacy schema_version is invalid and never coerced to 0.",
                details = listOf("version=null"),
            ),
        )

    val observed = if (version == KodexSchemaSource.Legacy33.LEGACY_VERSION_INT) {
        ObservedSchemaVersion.Legacy33
    } else {
        ObservedSchemaVersion.LegacyInteger(version)
    }
    return OfflineSchemaVersionInspection.Valid(
        databaseName = snapshot.databaseName,
        schemaName = objects.schema,
        namespaceOid = objects.namespaceOid,
        observed = observed,
    )
}

private fun verifyReaderHasNoSchemaVersionAccess(
    projection: SchemaAclProjection,
    rel: RelationAcl,
    readerRole: RoleProjection,
    objectType: String,
    diffs: MutableList<SchemaDifference>,
) {
    if (projection.isRelationOwner(readerRole.oid, rel.oid)) {
        diffs += SchemaDifference(
            objectType = objectType,
            objectName = "${readerRole.name}:$SchemaVersionTableName",
            field = "ownership",
            expected = "non-owner",
            actual = "owner",
        )
    }
    val eff = projection.rolePrivilegesByOid[readerRole.oid]?.relationPrivileges?.get(rel.oid)
    if (eff == null) {
        diffs += SchemaDifference(
            objectType = objectType,
            objectName = "${readerRole.name}:$SchemaVersionTableName",
            field = "effective_privileges",
            expected = "probed",
            actual = "missing",
        )
        return
    }
    if (eff.tablePrivileges.isNotEmpty()) {
        diffs += SchemaDifference(
            objectType = objectType,
            objectName = "${readerRole.name}:$SchemaVersionTableName",
            field = "table_privileges",
            expected = "none",
            actual = eff.tablePrivileges.map(TablePrivilege::name).sorted().joinToString(","),
        )
    }
    if (eff.anyColumnPrivileges.isNotEmpty()) {
        diffs += SchemaDifference(
            objectType = objectType,
            objectName = "${readerRole.name}:$SchemaVersionTableName",
            field = "column_privileges",
            expected = "none",
            actual = eff.anyColumnPrivileges.map(ColumnPrivilege::name).sorted().joinToString(","),
        )
    }
}

private fun verifyNonPublicVersionAclEntry(
    projection: SchemaAclProjection,
    rel: RelationAcl,
    writerRole: RoleProjection,
    customReadOnlyRole: String?,
    targetName: String,
    fieldPrefix: String,
    entry: AclGrantEntry,
    diffs: MutableList<SchemaDifference>,
) {
    val grantee = projection.rolesByOid[entry.granteeOid]
    if (grantee == null) {
        diffs += SchemaDifference(
            objectType = "acl_closure",
            objectName = targetName,
            field = "${fieldPrefix}_grantee",
            expected = "existing owner or authorized writer only",
            actual = formatVersionAclEntry(projection, entry),
        )
        return
    }
    val isNamedReader = grantee.name == DefaultReadOnlyRoleName ||
        (customReadOnlyRole != null && grantee.name == customReadOnlyRole)
    if (!isNamedReader && projection.isRelationOwner(grantee.oid, rel.oid)) return

    val isAuthorizedWriter = !isNamedReader && (
        grantee.oid == writerRole.oid ||
            (!writerRole.isSuperuser && projection.hasRoleUsage(writerRole.oid, grantee.oid))
        )
    if (isAuthorizedWriter) {
        if (entry.privilegeType != TablePrivilege.SELECT.name) {
            diffs += SchemaDifference(
                objectType = "acl_closure",
                objectName = targetName,
                field = "${fieldPrefix}_writer_bound",
                expected = "SELECT",
                actual = formatVersionAclEntry(projection, entry),
            )
        }
    } else {
        diffs += SchemaDifference(
            objectType = "acl_closure",
            objectName = targetName,
            field = "${fieldPrefix}_grantee",
            expected = "owner or authorized writer '${writerRole.name}' (SELECT only)",
            actual = formatVersionAclEntry(projection, entry),
        )
    }
}

private fun formatVersionAclEntry(projection: SchemaAclProjection, entry: AclGrantEntry): String {
    val grantee = if (entry.isPublic) {
        "PUBLIC"
    } else {
        projection.rolesByOid[entry.granteeOid]?.name ?: "oid=${entry.granteeOid}"
    }
    val grantOption = if (entry.isGrantable) " WITH GRANT OPTION" else ""
    return "$grantee:${entry.privilegeType}$grantOption"
}

private fun formatSchemaVersionDiff(diff: SchemaDifference): String =
    "${diff.objectType}[${diff.objectName}].${diff.field}: expected=${diff.expected}, actual=${diff.actual}"

private fun resolveNamespaceByName(
    connection: Connection,
    schema: String,
): Triple<Long, String, String>? = connection.prepareStatement(
    """
    SELECT oid, nspname::pg_catalog.text, pg_catalog.quote_ident(nspname)
    FROM pg_catalog.pg_namespace
    WHERE nspname::pg_catalog.text OPERATOR(pg_catalog.=) ?
    """.trimIndent(),
).use { stmt ->
    stmt.setString(1, schema)
    stmt.executeQuery().use { rs ->
        if (!rs.next()) return null
        val result = Triple(rs.getLong(1), rs.getString(2), rs.getString(3))
        if (rs.next()) return null
        result
    }
}

private fun resolveVerifiedNamespace(
    connection: Connection,
    namespaceOid: Long,
    schema: String,
): Triple<Long, String, String>? {
    if (namespaceOid <= 0L) return null
    return connection.prepareStatement(
        """
        SELECT oid, nspname::pg_catalog.text, pg_catalog.quote_ident(nspname)
        FROM pg_catalog.pg_namespace
        WHERE oid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND nspname::pg_catalog.text OPERATOR(pg_catalog.=) ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setString(2, schema)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            val result = Triple(rs.getLong(1), rs.getString(2), rs.getString(3))
            if (rs.next()) return null
            result
        }
    }
}

private fun readRewriteRuleNames(connection: Connection, relationOid: Long): List<String> =
    connection.prepareStatement(
        """
        SELECT r.rulename::pg_catalog.text
        FROM pg_catalog.pg_rewrite AS r
        WHERE r.ev_class OPERATOR(pg_catalog.=) ?::pg_catalog.oid
        ORDER BY r.rulename
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, relationOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(rs.getString(1))
            }
        }
    }

private fun checkRoleExists(connection: Connection, roleOid: Long): Boolean {
    if (roleOid <= 0L) return false
    return connection.prepareStatement(
        "SELECT 1 FROM pg_catalog.pg_roles WHERE oid OPERATOR(pg_catalog.=) ?::pg_catalog.oid",
    ).use { stmt ->
        stmt.setLong(1, roleOid)
        stmt.executeQuery().use { it.next() }
    }
}

/**
 * Reads a minimal `pg_catalog`-only [CatalogProjection] scoped strictly to `schema_version` under
 * `pg_catalog, pg_temp` (never putting the target schema on `search_path`).
 */
private fun readSingleTableSchemaVersionProjection(
    connection: Connection,
    namespaceOid: Long,
    schemaName: String,
    sqlSchema: String,
): CatalogProjection {
    val relation = connection.prepareStatement(
        """
        SELECT c.oid, c.relname, pg_catalog.quote_ident(c.relname) AS sql_name,
               c.relkind, c.relpersistence, c.relrowsecurity, c.relforcerowsecurity, c.reloptions,
               c.relowner, CASE WHEN c.relkind IN ('r', 'p', 'v', 'f')
                    THEN pg_catalog.pg_relation_is_updatable(c.oid, true) <> 0 ELSE false END AS updatable,
               (SELECT option_value::boolean FROM pg_catalog.pg_options_to_table(c.reloptions)
                WHERE option_name = 'security_invoker') AS security_invoker,
               (SELECT option_value::boolean FROM pg_catalog.pg_options_to_table(c.reloptions)
                WHERE option_name = 'security_barrier') AS security_barrier
        FROM pg_catalog.pg_class AS c
        WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND c.relname::pg_catalog.text OPERATOR(pg_catalog.=) ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setString(2, SchemaVersionTableName)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                CatalogRelation(
                    oid = rs.getLong("oid"),
                    name = rs.getString("relname"),
                    sqlName = rs.getString("sql_name"),
                    kind = rs.getString("relkind"),
                    persistence = rs.getString("relpersistence"),
                    rowSecurity = rs.getBoolean("relrowsecurity"),
                    forceRowSecurity = rs.getBoolean("relforcerowsecurity"),
                    ownerOid = rs.getLong("relowner"),
                    updatable = rs.getBoolean("updatable"),
                    securityInvoker = rs.getObject("security_invoker") as Boolean?,
                    securityBarrier = rs.getObject("security_barrier") as Boolean?,
                    reloptions = rs.readStringArrayOrNull("reloptions"),
                )
            }
        }
    }

    if (relation == null) {
        return CatalogProjection(
            objects = CatalogRelations(
                namespaceOid = namespaceOid,
                schema = schemaName,
                sqlSchema = sqlSchema,
                relations = emptyMap(),
                columns = emptyMap(),
                constraints = emptyMap(),
                indexes = emptyMap(),
                sequences = emptyMap(),
            ),
            inheritance = emptyList(),
            triggers = emptyList(),
            functions = emptyMap(),
            viewDefinitions = emptyMap(),
            schemaCheckDefinitions = emptyMap(),
            policies = emptyList(),
        )
    }

    val columns = readSingleRelationColumns(connection, relation.oid)
    val constraints = readSingleRelationConstraints(connection, relation.oid)
    val indexes = readSingleRelationIndexes(connection, relation.oid)
    val inheritance = readSingleRelationInheritance(connection, relation.oid)
    val triggers = readSingleRelationTriggers(connection, relation.oid)
    val policies = readSingleRelationPolicies(connection, relation.oid)

    return CatalogProjection(
        objects = CatalogRelations(
            namespaceOid = namespaceOid,
            schema = schemaName,
            sqlSchema = sqlSchema,
            relations = mapOf(relation.name to relation),
            columns = mapOf(relation.name to columns),
            constraints = mapOf(relation.name to constraints),
            indexes = mapOf(relation.name to indexes),
            sequences = emptyMap(),
        ),
        inheritance = inheritance,
        triggers = triggers,
        functions = emptyMap(),
        viewDefinitions = emptyMap(),
        schemaCheckDefinitions = emptyMap(),
        policies = policies,
    )
}

private fun readSingleRelationColumns(connection: Connection, relationOid: Long): List<CatalogColumn> =
    connection.prepareStatement(
        """
        SELECT c.relname, a.attrelid, a.attnum, a.attname, pg_catalog.quote_ident(a.attname) AS sql_name,
               a.atttypid, tn.nspname AS type_schema, t.typname,
               a.atttypmod, a.attnotnull, a.attidentity, a.attgenerated, a.attinhcount,
               d.adbin::text AS default_tree, pg_catalog.pg_get_expr(d.adbin, d.adrelid, false) AS default_expr,
               a.attcollation AS collation_oid, cn.nspname AS collation_schema, co.collname
        FROM pg_catalog.pg_class AS c
        JOIN pg_catalog.pg_attribute AS a ON a.attrelid OPERATOR(pg_catalog.=) c.oid
        JOIN pg_catalog.pg_type AS t ON t.oid OPERATOR(pg_catalog.=) a.atttypid
        JOIN pg_catalog.pg_namespace AS tn ON tn.oid OPERATOR(pg_catalog.=) t.typnamespace
        LEFT JOIN pg_catalog.pg_attrdef AS d
          ON d.adrelid OPERATOR(pg_catalog.=) a.attrelid AND d.adnum OPERATOR(pg_catalog.=) a.attnum
        LEFT JOIN pg_catalog.pg_collation AS co ON co.oid OPERATOR(pg_catalog.=) a.attcollation
        LEFT JOIN pg_catalog.pg_namespace AS cn ON cn.oid OPERATOR(pg_catalog.=) co.collnamespace
        WHERE c.oid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
          AND a.attnum > 0 AND NOT a.attisdropped
        ORDER BY a.attnum
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, relationOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        CatalogColumn(
                            table = rs.getString("relname"),
                            relationOid = rs.getLong("attrelid"),
                            number = rs.getInt("attnum"),
                            name = rs.getString("attname"),
                            sqlName = rs.getString("sql_name"),
                            typeOid = rs.getLong("atttypid"),
                            typeSchema = rs.getString("type_schema"),
                            type = rs.getString("typname"),
                            typeModifier = rs.getInt("atttypmod"),
                            notNull = rs.getBoolean("attnotnull"),
                            identity = rs.getString("attidentity"),
                            generated = rs.getString("attgenerated"),
                            inheritanceCount = rs.getInt("attinhcount"),
                            defaultTree = rs.getString("default_tree"),
                            defaultExpr = rs.getString("default_expr"),
                            collationOid = rs.getLong("collation_oid"),
                            collation = rs.readCollationKind(),
                        ),
                    )
                }
            }
        }
    }

private fun readSingleRelationConstraints(connection: Connection, relationOid: Long): List<CatalogConstraint> =
    connection.prepareStatement(
        """
        SELECT k.oid, c.relname, k.conrelid, k.conname, k.contype, k.convalidated, k.condeferrable, k.condeferred,
               k.conkey, k.conindid, k.confrelid, k.confkey, k.confdeltype, k.confupdtype, k.confmatchtype,
               k.confdelsetcols, k.connoinherit, k.conparentid,
               CASE WHEN k.contype = 'c' THEN pg_catalog.pg_get_constraintdef(k.oid, false) END AS check_definition
        FROM pg_catalog.pg_constraint AS k
        JOIN pg_catalog.pg_class AS c ON c.oid OPERATOR(pg_catalog.=) k.conrelid
        WHERE k.conrelid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, relationOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        CatalogConstraint(
                            oid = rs.getLong("oid"),
                            table = rs.getString("relname"),
                            relationOid = rs.getLong("conrelid"),
                            name = rs.getString("conname"),
                            type = rs.getString("contype"),
                            validated = rs.getBoolean("convalidated"),
                            deferrable = rs.getBoolean("condeferrable"),
                            initiallyDeferred = rs.getBoolean("condeferred"),
                            key = rs.readIntArrayOrNull("conkey"),
                            indexOid = rs.getLong("conindid"),
                            referencedRelationOid = rs.getLong("confrelid"),
                            referencedKey = rs.readIntArrayOrNull("confkey"),
                            deleteAction = rs.getString("confdeltype"),
                            updateAction = rs.getString("confupdtype"),
                            matchType = rs.getString("confmatchtype"),
                            deleteSetColumns = rs.readIntArrayOrNull("confdelsetcols"),
                            noInherit = rs.getBoolean("connoinherit"),
                            parentOid = rs.getLong("conparentid"),
                            catalogCheckDefinition = rs.getString("check_definition"),
                        ),
                    )
                }
            }
        }
    }

private class SingleRelationIndexSlots {
    val keys = mutableListOf<CatalogIndexKey>()
    val included = mutableListOf<CatalogIndexInclude>()
}

private fun readSingleRelationIndexes(connection: Connection, relationOid: Long): List<CatalogIndex> {
    val slots = mutableMapOf<Long, SingleRelationIndexSlots>()
    connection.prepareStatement(
        """
        SELECT x.indexrelid, x.indnkeyatts, x.indnatts, k.ord, k.attnum, a.attname,
               CASE WHEN k.attnum = 0 AND k.ord <= x.indnkeyatts
                    THEN pg_catalog.pg_get_indexdef(x.indexrelid, k.ord::integer, false) END AS expression,
               o.opt, o.collation_oid, cn.nspname AS collation_schema, co.collname,
               o.class_oid, ons.nspname AS op_schema, op.opcname, op.opcmethod, op.opcdefault,
               op.opcintype, ins.nspname AS input_schema, it.typname AS input_type,
               kt.oid AS key_type, kt.typcategory, kt.typelem, kt.typbasetype, ia.atttypid AS storage_type,
               bc.oid IS NOT NULL AS implicit_binary_cast
        FROM pg_catalog.pg_index AS x
        CROSS JOIN LATERAL pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
        LEFT JOIN LATERAL ROWS FROM (
            pg_catalog.unnest(x.indoption::int2[]),
            pg_catalog.unnest(x.indcollation::oid[]),
            pg_catalog.unnest(x.indclass::oid[])
        ) WITH ORDINALITY AS o(opt, collation_oid, class_oid, ord) ON o.ord = k.ord AND k.ord <= x.indnkeyatts
        LEFT JOIN pg_catalog.pg_attribute AS a
          ON a.attrelid OPERATOR(pg_catalog.=) x.indrelid AND a.attnum = k.attnum AND k.attnum > 0
        LEFT JOIN pg_catalog.pg_attribute AS ia
          ON ia.attrelid OPERATOR(pg_catalog.=) x.indexrelid AND ia.attnum = k.ord
        LEFT JOIN pg_catalog.pg_collation AS co ON co.oid OPERATOR(pg_catalog.=) o.collation_oid
        LEFT JOIN pg_catalog.pg_namespace AS cn ON cn.oid OPERATOR(pg_catalog.=) co.collnamespace
        LEFT JOIN pg_catalog.pg_opclass AS op ON op.oid OPERATOR(pg_catalog.=) o.class_oid
        LEFT JOIN pg_catalog.pg_namespace AS ons ON ons.oid OPERATOR(pg_catalog.=) op.opcnamespace
        LEFT JOIN pg_catalog.pg_type AS it ON it.oid OPERATOR(pg_catalog.=) op.opcintype
        LEFT JOIN pg_catalog.pg_namespace AS ins ON ins.oid OPERATOR(pg_catalog.=) it.typnamespace
        LEFT JOIN pg_catalog.pg_type AS kt ON kt.oid OPERATOR(pg_catalog.=) COALESCE(a.atttypid, ia.atttypid)
        LEFT JOIN pg_catalog.pg_cast AS bc
          ON bc.castsource OPERATOR(pg_catalog.=) kt.oid AND bc.casttarget OPERATOR(pg_catalog.=) op.opcintype
         AND bc.castmethod = 'b' AND bc.castcontext = 'i'
        WHERE x.indrelid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
        ORDER BY x.indexrelid, k.ord
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, relationOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val indexSlots = slots.getOrPut(rs.getLong("indexrelid")) { SingleRelationIndexSlots() }
                val ordinal = rs.getInt("ord")
                val number = rs.getInt("attnum")
                val name = rs.getString("attname")
                val keyCount = rs.getInt("indnkeyatts")
                when (ordinal) {
                    in 1..keyCount -> indexSlots.keys += CatalogIndexKey(
                        ordinal = ordinal,
                        attributeNumber = number,
                        column = name,
                        expression = rs.getString("expression"),
                        option = rs.getInt("opt"),
                        collationOid = rs.getLong("collation_oid"),
                        collation = rs.readCollationKind(),
                        opclass = CatalogOpclass(
                            oid = rs.getLong("class_oid"),
                            schema = rs.getString("op_schema"),
                            name = rs.getString("opcname"),
                            methodOid = rs.getLong("opcmethod"),
                            default = rs.getBoolean("opcdefault"),
                            inputTypeOid = rs.getLong("opcintype"),
                            inputTypeSchema = rs.getString("input_schema"),
                            inputType = rs.getString("input_type"),
                            keyTypeOid = rs.getLong("key_type"),
                            keyTypeCategory = rs.getString("typcategory"),
                            keyElementTypeOid = rs.getLong("typelem"),
                            keyBaseTypeOid = rs.getLong("typbasetype"),
                            storageTypeOid = rs.getLong("storage_type"),
                            implicitBinaryCast = rs.getBoolean("implicit_binary_cast"),
                        ),
                    )
                    in (keyCount + 1)..rs.getInt("indnatts") ->
                        indexSlots.included += CatalogIndexInclude(ordinal, number, name)
                    else -> error("Unexpected index slot $ordinal for index ${rs.getLong("indexrelid")}.")
                }
            }
        }
    }

    return connection.prepareStatement(
        """
        SELECT x.indexrelid, t.relname AS table_name, x.indrelid, i.relname, i.relam, am.amname,
               x.indisunique, x.indisprimary, x.indisexclusion, x.indimmediate, x.indnullsnotdistinct,
               x.indisvalid, x.indisready, x.indislive, x.indisclustered, x.indisreplident, x.indcheckxmin,
               x.indnatts, x.indnkeyatts, pg_catalog.pg_get_expr(x.indpred, x.indrelid, false) AS predicate,
               pg_catalog.pg_get_indexdef(x.indexrelid) AS definition
        FROM pg_catalog.pg_index AS x
        JOIN pg_catalog.pg_class AS t ON t.oid OPERATOR(pg_catalog.=) x.indrelid
        JOIN pg_catalog.pg_class AS i ON i.oid OPERATOR(pg_catalog.=) x.indexrelid
        JOIN pg_catalog.pg_am AS am ON am.oid OPERATOR(pg_catalog.=) i.relam
        WHERE x.indrelid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, relationOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val oid = rs.getLong("indexrelid")
                    val indexSlots = slots[oid]
                    add(
                        CatalogIndex(
                            oid = oid,
                            table = rs.getString("table_name"),
                            relationOid = rs.getLong("indrelid"),
                            name = rs.getString("relname"),
                            methodOid = rs.getLong("relam"),
                            method = rs.getString("amname"),
                            unique = rs.getBoolean("indisunique"),
                            primary = rs.getBoolean("indisprimary"),
                            exclusion = rs.getBoolean("indisexclusion"),
                            immediate = rs.getBoolean("indimmediate"),
                            nullsNotDistinct = rs.getBoolean("indnullsnotdistinct"),
                            valid = rs.getBoolean("indisvalid"),
                            ready = rs.getBoolean("indisready"),
                            live = rs.getBoolean("indislive"),
                            clustered = rs.getBoolean("indisclustered"),
                            replicaIdentity = rs.getBoolean("indisreplident"),
                            checkXmin = rs.getBoolean("indcheckxmin"),
                            attributeCount = rs.getInt("indnatts"),
                            keyCount = rs.getInt("indnkeyatts"),
                            keySlots = indexSlots?.keys.orEmpty(),
                            includeColumns = indexSlots?.included.orEmpty(),
                            predicate = rs.getString("predicate"),
                            definition = rs.getString("definition"),
                        ),
                    )
                }
            }
        }
    }
}

private fun readSingleRelationInheritance(connection: Connection, relationOid: Long): List<CatalogInheritance> =
    connection.prepareStatement(
        """
        SELECT h.inhrelid, h.inhparent, h.inhseqno, h.inhdetachpending
        FROM pg_catalog.pg_inherits AS h
        WHERE h.inhrelid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
           OR h.inhparent OPERATOR(pg_catalog.=) ?::pg_catalog.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, relationOid)
        stmt.setLong(2, relationOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        CatalogInheritance(
                            childOid = rs.getLong("inhrelid"),
                            parentOid = rs.getLong("inhparent"),
                            sequenceNumber = rs.getInt("inhseqno"),
                            detachPending = rs.getBoolean("inhdetachpending"),
                        ),
                    )
                }
            }
        }
    }

private fun readSingleRelationTriggers(connection: Connection, relationOid: Long): List<CatalogTrigger> =
    connection.prepareStatement(
        """
        SELECT t.oid, t.tgrelid, t.tgname, t.tgisinternal, t.tgconstraint, t.tgdeferrable,
               t.tginitdeferred, t.tgenabled, t.tgtype, t.tgattr::int2[] AS attributes,
               t.tgqual::text AS condition_tree, t.tgoldtable, t.tgnewtable,
               t.tgfoid, COALESCE(pg_catalog.encode(t.tgargs, 'hex'), '') AS arguments_hex
        FROM pg_catalog.pg_trigger AS t
        WHERE t.tgrelid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, relationOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        CatalogTrigger(
                            oid = rs.getLong("oid"),
                            relationOid = rs.getLong("tgrelid"),
                            name = rs.getString("tgname"),
                            internal = rs.getBoolean("tgisinternal"),
                            constraintOid = rs.getLong("tgconstraint"),
                            deferrable = rs.getBoolean("tgdeferrable"),
                            initiallyDeferred = rs.getBoolean("tginitdeferred"),
                            enabled = rs.getString("tgenabled"),
                            type = rs.getInt("tgtype"),
                            attributes = checkNotNull(rs.readIntArrayOrNull("attributes")),
                            conditionTree = rs.getString("condition_tree"),
                            definitionWithCondition = null,
                            oldTable = rs.getString("tgoldtable"),
                            newTable = rs.getString("tgnewtable"),
                            functionOid = rs.getLong("tgfoid"),
                            argumentsHex = rs.getString("arguments_hex"),
                        ),
                    )
                }
            }
        }
    }

private fun readSingleRelationPolicies(connection: Connection, relationOid: Long): List<CatalogPolicy> =
    connection.prepareStatement(
        """
        SELECT p.oid, p.polrelid, p.polname, p.polcmd, p.polpermissive, p.polroles
        FROM pg_catalog.pg_policy AS p
        WHERE p.polrelid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, relationOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        CatalogPolicy(
                            oid = rs.getLong("oid"),
                            relationOid = rs.getLong("polrelid"),
                            name = rs.getString("polname"),
                            command = rs.getString("polcmd"),
                            permissive = rs.getBoolean("polpermissive"),
                            roleOids = checkNotNull(rs.readStringArrayOrNull("polroles")).map(String::toLong),
                            usingExpression = null,
                            checkExpression = null,
                        ),
                    )
                }
            }
        }
    }

private fun ResultSet.readStrictBoolean(columnIndex: Int, columnName: String): Boolean? {
    val value = getObject(columnIndex)
    if (value == null || wasNull()) return null
    return value as? Boolean
        ?: error("Unexpected JDBC type ${value::class.java.name} for $SchemaVersionTableName.$columnName (expected Boolean).")
}

private fun ResultSet.readStrictInt(columnIndex: Int, columnName: String): Int? {
    val value = getObject(columnIndex)
    if (value == null || wasNull()) return null
    return value as? Int
        ?: error("Unexpected JDBC type ${value::class.java.name} for $SchemaVersionTableName.$columnName (expected Int).")
}

private fun ResultSet.readStringArrayOrNull(column: String): List<String>? {
    val sqlArray = getArray(column) ?: return null
    return try {
        (sqlArray.array as Array<*>).map { checkNotNull(it).toString() }
    } finally {
        sqlArray.free()
    }
}

private fun ResultSet.readIntArrayOrNull(column: String): List<Int>? =
    readStringArrayOrNull(column)?.map(String::toInt)

private fun ResultSet.readCollationKind(): CollationKind = when {
    getLong("collation_oid") == 0L -> CollationKind.None
    getString("collation_schema") != "pg_catalog" -> CollationKind.Other
    getString("collname") == "default" -> CollationKind.Default
    getString("collname") == "C" -> CollationKind.C
    else -> CollationKind.Other
}
