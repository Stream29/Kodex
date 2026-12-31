package io.github.stream29.kodex.app.backend.persistence.schema

import java.sql.Connection

internal val RetiredLegacyAcpRelations: Set<String> = setOf(
    "acp_sessions",
    "acp_session_runtime",
    "acp_session_commits",
    "acp_submit_commands",
    "acp_session_id_seq",
)

private val ManagedRelationKinds: Set<String> = setOf("r", "p", "v", "m", "S", "f")
private val ActiveForeignKeyTriggerModes: Set<String> = setOf("O", "A")

/**
 * Catalog snapshot backed by [CatalogRelations] and, after lock/install, a full [CatalogProjection].
 *
 * Queries `pg_catalog` strictly by the target namespace OID under `SET LOCAL search_path = pg_catalog, pg_temp`
 * (and, for full post-lock/post-install projection, trusted `<quoted target schema>, pg_catalog, pg_temp`)
 * without pre-filtering `convalidated`, `indisvalid`, `indisready`, or `indislive`.
 */
public class PostgresSchemaCatalog internal constructor(
    internal val catalogRelations: CatalogRelations,
    internal val fullProjection: CatalogProjection? = null,
) {
    init {
        if (fullProjection != null) {
            require(fullProjection.objects === catalogRelations) {
                "PostgresSchemaCatalog fullProjection.objects must match catalogRelations."
            }
        }
    }

    public constructor(
        connection: Connection,
        targetSchema: String? = null,
    ) : this(
        catalogRelations = readCatalogRelations(connection, targetSchema),
        fullProjection = null,
    )

    public val namespaceOid: Long = catalogRelations.namespaceOid
    public val schema: String = catalogRelations.schema
    internal val sqlSchema: String = catalogRelations.sqlSchema

    private val relationsByOid: Map<Long, CatalogRelation> =
        catalogRelations.relations.values.associateBy(CatalogRelation::oid)

    private val columnsByRelationOid: Map<Long, Map<Int, CatalogColumn>> =
        catalogRelations.columns.values
            .filter(List<CatalogColumn>::isNotEmpty)
            .associate { tableColumns ->
                tableColumns.first().relationOid to tableColumns.associateBy(CatalogColumn::number)
            }

    private val indexesByOid: Map<Long, CatalogIndex> =
        catalogRelations.indexes.values.asSequence().flatten().associateBy(CatalogIndex::oid)

    internal companion object {
        /**
         * Reads the complete post-lock / post-install [CatalogProjection] (including trusted-`search_path`
         * views, schema-scoped CHECK definitions, policies, triggers, functions, and inheritance).
         */
        fun afterLockOrInstall(
            connection: Connection,
            targetSchema: String? = null,
            isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean = { oid, name ->
                connection.isTrustedSchemaNamespace(oid, name)
            },
        ): PostgresSchemaCatalog = fromProjection(
            readCatalogProjection(connection, targetSchema, isTrustedNamespace),
        )

        /**
         * Re-reads the complete post-lock / post-install [CatalogProjection] strictly bound to
         * ([namespaceOid], [schema]), rejecting namespace OID/name drift.
         */
        fun afterLockOrInstallForNamespace(
            connection: Connection,
            namespaceOid: Long,
            schema: String,
            isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean = { oid, name ->
                connection.isTrustedSchemaNamespace(oid, name)
            },
        ): PostgresSchemaCatalog = fromProjection(
            readCatalogProjectionForNamespace(connection, namespaceOid, schema, isTrustedNamespace),
        )

        fun fromProjection(projection: CatalogProjection): PostgresSchemaCatalog =
            PostgresSchemaCatalog(catalogRelations = projection.objects, fullProjection = projection)

        fun fromRelations(relations: CatalogRelations): PostgresSchemaCatalog =
            PostgresSchemaCatalog(catalogRelations = relations, fullProjection = null)
    }

    internal fun rereadRelations(connection: Connection): CatalogRelations =
        readCatalogRelationsForNamespace(connection, namespaceOid, schema)

    internal fun rereadProjection(
        connection: Connection,
        isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean = { oid, name ->
            connection.isTrustedSchemaNamespace(oid, name)
        },
    ): CatalogProjection =
        readCatalogProjectionForNamespace(connection, namespaceOid, schema, isTrustedNamespace)

    internal fun rereadAfterLockOrInstall(
        connection: Connection,
        isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean = { oid, name ->
            connection.isTrustedSchemaNamespace(oid, name)
        },
    ): PostgresSchemaCatalog = fromProjection(rereadProjection(connection, isTrustedNamespace))

    internal fun rereadAclProjection(
        connection: Connection,
        requestedRoles: Set<String> = emptySet(),
        includeDefaultReaderIfPresent: Boolean = true,
    ): SchemaAclProjection = readSchemaAclProjection(
        connection = connection,
        namespaceOid = namespaceOid,
        schema = schema,
        requestedRoles = requestedRoles,
        includeDefaultReaderIfPresent = includeDefaultReaderIfPresent,
    )

    internal fun <T> withTrustedSearchPath(
        connection: Connection,
        isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean = { oid, name ->
            connection.isTrustedSchemaNamespace(oid, name)
        },
        block: () -> T,
    ): T = connection.withTrustedSchemaSearchPath(namespaceOid, schema, isTrustedNamespace, block)

    internal fun <T> withBuiltinSearchPath(connection: Connection, block: () -> T): T =
        connection.withBuiltinSearchPath(block)

    internal fun requireProjection(): CatalogProjection = checkNotNull(fullProjection) {
        "Full catalog projection for PostgreSQL schema '$schema' (oid=$namespaceOid) has not been read after lock/install."
    }

    internal fun relation(name: String): CatalogRelation? = catalogRelations.relations[name]

    internal fun relationByOid(oid: Long): CatalogRelation? = relationsByOid[oid]

    internal fun columnsOf(table: String): List<CatalogColumn> = catalogRelations.columns[table].orEmpty()

    internal fun column(table: String, column: String): CatalogColumn? =
        columnsOf(table).singleOrNull { it.name == column }

    internal fun constraintsOf(table: String): List<CatalogConstraint> =
        catalogRelations.constraints[table].orEmpty()

    internal fun indexesOf(table: String): List<CatalogIndex> =
        catalogRelations.indexes[table].orEmpty()

    internal fun indexByOid(oid: Long): CatalogIndex? = indexesByOid[oid]

    internal fun sequence(name: String): CatalogSequence? = catalogRelations.sequences[name]

    internal fun inheritance(): List<CatalogInheritance> = requireProjection().inheritance

    internal fun triggers(): List<CatalogTrigger> = requireProjection().triggers

    internal fun triggersOf(table: String): List<CatalogTrigger> {
        val targetOid = catalogRelations.relations[table]?.oid ?: return emptyList()
        return requireProjection().triggers.filter { it.relationOid == targetOid }
    }

    internal fun internalForeignKeyTriggers(constraintOid: Long): List<CatalogTrigger> =
        requireProjection().triggers.filter { it.internal && it.constraintOid == constraintOid }

    internal fun functions(): Map<Long, CatalogFunction> = requireProjection().functions

    internal fun functionByOid(oid: Long): CatalogFunction? = requireProjection().functions[oid]

    internal fun viewDefinition(viewName: String): String? {
        val targetOid = catalogRelations.relations[viewName]?.oid ?: return null
        return requireProjection().viewDefinitions[targetOid]
    }

    internal fun schemaCheckDefinition(constraintOid: Long): String? =
        requireProjection().schemaCheckDefinitions[constraintOid]

    internal fun policiesOf(table: String): List<CatalogPolicy> {
        val targetOid = catalogRelations.relations[table]?.oid ?: return emptyList()
        return requireProjection().policies.filter { it.relationOid == targetOid }
    }

    public fun hasRelation(name: String): Boolean =
        catalogRelations.relations[name]?.kind in ManagedRelationKinds

    internal fun relationOid(name: String): Long? =
        catalogRelations.relations[name]?.takeIf { it.kind in ManagedRelationKinds }?.oid

    internal fun sequenceOids(): List<Pair<String, Long>> =
        catalogRelations.relations.values.filter { it.kind == "S" }.map { it.name to it.oid }

    internal fun rejectRelation(name: String) {
        requireLayout(!hasRelation(name)) { "Retired relation '$name' still exists." }
    }

    public fun rejectLegacySessions() {
        val catalogView = catalogRelations.relations["session_catalog_view"]
            ?.takeIf { it.kind in ManagedRelationKinds }
        if (catalogView != null) {
            requireLayout(catalogView.kind == "v") { "'session_catalog_view' is not a compatibility view." }
        }
        for (retired in RetiredLegacyAcpRelations) {
            requireLayout(!hasRelation(retired)) { "Retired legacy ACP relation '$retired' still exists." }
        }
    }

    /** Table columns are specified as `name:type`; `!` marks NOT NULL. */
    public fun requireTable(name: String, vararg expectedColumns: String) {
        requireLayout(catalogRelations.relations[name]?.kind == "r") { "Missing table '$name'." }
        val actual = columnsOf(name).map { "${it.name}:${it.type}${if (it.notNull) "!" else ""}" }
        requireLayout(actual.toSet() == expectedColumns.toSet()) { "Unexpected columns for '$name': $actual." }
    }

    internal fun requireSequence(name: String) {
        requireLayout(catalogRelations.relations[name]?.kind == "S") { "Missing sequence '$name'." }
    }

    internal fun requireNoCycleBigIntSequence(name: String) {
        requireSequence(name)
        val seq = catalogRelations.sequences[name]
        requireLayout(seq != null && seq.typeSchema == "pg_catalog" && seq.typeName == "int8" && !seq.cycle) {
            "Sequence '$name' must be BIGINT NO CYCLE (actual=$seq)."
        }
    }

    public fun requireReadOnlyView(name: String, vararg expectedColumns: String) {
        val relation = catalogRelations.relations[name]
        requireLayout(relation?.kind == "v" && !relation.updatable) { "Missing read-only view '$name'." }
        val actual = columnsOf(name).map { "${it.name}:${it.type}" }
        requireLayout(actual == expectedColumns.toList()) { "Unexpected columns for '$name': $actual." }
    }

    internal fun requireIdentityByDefault(table: String, column: String) {
        requireLayout(column(table, column)?.identity == "d") {
            "'$table.$column' must be GENERATED BY DEFAULT AS IDENTITY."
        }
    }

    internal fun requireDefault(table: String, column: String, expectedExpression: String) {
        val actual = column(table, column)?.defaultExpr
        requireLayout(actual == expectedExpression) {
            "'$table.$column' must have DEFAULT $expectedExpression (actual=$actual)."
        }
    }

    internal fun requireCollationC(table: String, column: String) {
        val actual = column(table, column)
        requireLayout(actual?.collation == CollationKind.C) {
            "'$table.$column' must use collation pg_catalog.\"C\" (actual=${actual?.collation}, oid=${actual?.collationOid})."
        }
    }

    internal fun rejectConstraint(table: String, name: String) {
        requireLayout(constraintsOf(table).none { it.name == name }) {
            "Retired constraint '$table.$name' still exists."
        }
    }

    public fun requireConstraint(table: String, definition: String, name: String? = null) {
        requireLayout(constraintsOf(table).any { constraint ->
            constraint.validated &&
                (name == null || name == constraint.name) &&
                matchesConstraintDefinition(constraint, definition)
        }) { "Missing or invalid constraint on '$table': ${name ?: definition}." }
    }

    public fun requireCheck(table: String, name: String, requiredLiterals: List<String> = emptyList()) {
        requireLayout(constraintsOf(table).any { constraint ->
            constraint.type == "c" &&
                constraint.validated &&
                constraint.name == name &&
                constraint.catalogCheckDefinition != null &&
                requiredLiterals.all(constraint.catalogCheckDefinition::contains)
        }) { "Missing or invalid CHECK '$table.$name'." }
    }

    public fun requireIndexes(table: String, vararg names: String) {
        val actualNames = indexesOf(table)
            .filter(CatalogIndex::isActive)
            .mapTo(HashSet(), CatalogIndex::name)
        val missing = names.toSet() - actualNames
        requireLayout(missing.isEmpty()) { "Missing indexes on '$table': $missing." }
    }

    internal fun requireUniqueIndex(table: String, name: String, requiredDefFragments: List<String> = emptyList()) {
        val info = indexesOf(table).singleOrNull { it.name == name && it.isActive() }
        requireLayout(info != null && info.unique && requiredDefFragments.all(info.definition::contains)) {
            "Missing or invalid unique index '$table.$name' (actual=${info?.definition})."
        }
    }

    internal fun rejectIndex(table: String, name: String) {
        requireLayout(indexesOf(table).none { it.name == name }) {
            "Retired index '$table.$name' still exists."
        }
    }

    private fun matchesConstraintDefinition(
        constraint: CatalogConstraint,
        expectedDefinition: String,
    ): Boolean = when (constraint.type) {
        "c" -> constraint.catalogCheckDefinition == expectedDefinition
        "p", "u", "f" -> formatStructuredConstraintDefinition(constraint) == expectedDefinition
        else -> false
    }

    private fun formatStructuredConstraintDefinition(constraint: CatalogConstraint): String? {
        val keyColumns = resolveColumnSqlNames(constraint.relationOid, constraint.key) ?: return null
        val deferSuffix = formatDeferrableClause(constraint) ?: return null
        return when (constraint.type) {
            "p" -> {
                val backing = indexesByOid[constraint.indexOid] ?: return null
                if (
                    backing.relationOid != constraint.relationOid ||
                    !backing.isActive() ||
                    !backing.primary ||
                    !backing.unique ||
                    backing.predicate != null ||
                    backing.keySlots.size != keyColumns.size
                ) {
                    return null
                }
                val includeClause = formatIncludeClause(constraint.relationOid, backing) ?: return null
                "PRIMARY KEY (${keyColumns.joinToString(", ")})$includeClause$deferSuffix"
            }
            "u" -> {
                val backing = indexesByOid[constraint.indexOid] ?: return null
                if (
                    backing.relationOid != constraint.relationOid ||
                    !backing.isActive() ||
                    !backing.unique ||
                    backing.predicate != null ||
                    backing.keySlots.size != keyColumns.size
                ) {
                    return null
                }
                val nullsDistinct = if (backing.nullsNotDistinct) " NULLS NOT DISTINCT" else ""
                val includeClause = formatIncludeClause(constraint.relationOid, backing) ?: return null
                "UNIQUE$nullsDistinct (${keyColumns.joinToString(", ")})$includeClause$deferSuffix"
            }
            "f" -> {
                val referencedRelation = relationsByOid[constraint.referencedRelationOid] ?: return null
                val referencedColumns = resolveColumnSqlNames(
                    constraint.referencedRelationOid,
                    constraint.referencedKey,
                ) ?: return null
                if (fullProjection != null && !hasActiveForeignKeyTriggers(constraint.oid)) return null
                val matchClause = when (constraint.matchType) {
                    "s" -> ""
                    "f" -> " MATCH FULL"
                    "p" -> " MATCH PARTIAL"
                    else -> return null
                }
                val updateClause = formatForeignKeyAction("ON UPDATE", constraint.updateAction) ?: return null
                val deleteActionClause = formatForeignKeyAction("ON DELETE", constraint.deleteAction) ?: return null
                val deleteSetColumnsClause = if (constraint.deleteSetColumns != null) {
                    val setCols = resolveColumnSqlNames(constraint.relationOid, constraint.deleteSetColumns)
                        ?: return null
                    " (${setCols.joinToString(", ")})"
                } else {
                    ""
                }
                "FOREIGN KEY (${keyColumns.joinToString(", ")}) REFERENCES " +
                    "${referencedRelation.sqlName}(${referencedColumns.joinToString(", ")})" +
                    "$matchClause$updateClause$deleteActionClause$deleteSetColumnsClause$deferSuffix"
            }
            else -> null
        }
    }

    private fun resolveColumnSqlNames(relationOid: Long, attributeNumbers: List<Int>?): List<String>? {
        if (attributeNumbers.isNullOrEmpty()) return null
        val relationColumns = columnsByRelationOid[relationOid] ?: return null
        return attributeNumbers.map { attnum -> relationColumns[attnum]?.sqlName ?: return null }
    }

    private fun formatIncludeClause(relationOid: Long, index: CatalogIndex): String? {
        if (index.includeColumns.isEmpty()) return ""
        val relationColumns = columnsByRelationOid[relationOid] ?: return null
        val names = index.includeColumns.map { include ->
            relationColumns[include.attributeNumber]?.sqlName ?: return null
        }
        return " INCLUDE (${names.joinToString(", ")})"
    }

    private fun formatDeferrableClause(constraint: CatalogConstraint): String? = when {
        !constraint.deferrable && !constraint.initiallyDeferred -> ""
        !constraint.deferrable -> null
        constraint.initiallyDeferred -> " DEFERRABLE INITIALLY DEFERRED"
        else -> " DEFERRABLE INITIALLY IMMEDIATE"
    }

    private fun formatForeignKeyAction(clause: String, code: String): String? = when (code) {
        "a" -> ""
        "r" -> " $clause RESTRICT"
        "c" -> " $clause CASCADE"
        "n" -> " $clause SET NULL"
        "d" -> " $clause SET DEFAULT"
        else -> null
    }

    private fun hasActiveForeignKeyTriggers(constraintOid: Long): Boolean {
        val triggers = internalForeignKeyTriggers(constraintOid)
        return triggers.isNotEmpty() && triggers.all { it.enabled in ActiveForeignKeyTriggerModes }
    }

    private inline fun requireLayout(ok: Boolean, detail: () -> String) {
        check(ok) {
            "PostgreSQL schema '$schema' is not current. ${detail()} Apply the applicable maintenance migrations before starting the backend."
        }
    }
}

private fun CatalogIndex.isActive(): Boolean = valid && ready && live
