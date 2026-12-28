package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import java.sql.Connection
import java.sql.ResultSet

/**
 * Catalog snapshot used by the core and ACP startup gates.
 *
 * Queries `pg_catalog` strictly by the target namespace OID (`targetSchema`, or `connection.schema` /
 * `current_schema()` when omitted) so schema validation never depends on `search_path`.
 */
public class PostgresSchemaCatalog(
    connection: Connection,
    targetSchema: String? = null,
) {
    private val resolvedNamespace: Pair<Long, String> = resolveNamespace(connection, targetSchema)
    public val namespaceOid: Long = resolvedNamespace.first
    public val schema: String = resolvedNamespace.second

    private val cCollationOid: Long = connection.prepareStatement(
        """
        SELECT oid FROM pg_catalog.pg_collation
        WHERE collnamespace = 'pg_catalog'::regnamespace AND collname = 'C'
        """.trimIndent(),
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "PostgreSQL collation pg_catalog.\"C\" is missing." }
            rs.getLong(1)
        }
    }

    private data class Relation(val oid: Long, val name: String, val kind: String, val updatable: Boolean)
    private data class Column(
        val table: String,
        val name: String,
        val type: String,
        val notNull: Boolean,
        val identity: String,
        val defaultExpr: String?,
        val collationOid: Long,
    )
    private data class Constraint(val table: String, val name: String, val definition: String, val type: String)
    private data class IndexInfo(val table: String, val name: String, val unique: Boolean, val definition: String)
    private data class SequenceInfo(val name: String, val typeName: String, val cycle: Boolean)

    private val relations = connection.readCatalogWithOid(
        """
        SELECT c.oid, c.relname, c.relkind, pg_catalog.pg_relation_is_updatable(c.oid, true) <> 0
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ? AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
        """.trimIndent(),
        namespaceOid,
    ) { Relation(it.getLong(1), it.getString(2), it.getString(3), it.getBoolean(4)) }.associateBy { it.name }

    private val columns = connection.readCatalogWithOid(
        """
        SELECT c.relname, a.attname, t.typname, a.attnotnull, a.attidentity,
               pg_catalog.pg_get_expr(d.adbin, d.adrelid), a.attcollation
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
        LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE c.relnamespace = ? AND c.relkind IN ('r', 'v')
            AND a.attnum > 0 AND NOT a.attisdropped
        ORDER BY a.attnum
        """.trimIndent(),
        namespaceOid,
    ) {
        Column(
            table = it.getString(1),
            name = it.getString(2),
            type = it.getString(3),
            notNull = it.getBoolean(4),
            identity = it.getString(5),
            defaultExpr = it.getString(6),
            collationOid = it.getLong(7),
        )
    }.groupBy { it.table }

    private val constraints = connection.readCatalogWithOid(
        """
        SELECT c.relname, k.conname, pg_catalog.pg_get_constraintdef(k.oid), k.contype
        FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ? AND k.convalidated
        """.trimIndent(),
        namespaceOid,
    ) { Constraint(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }.groupBy { it.table }

    private val indexInfos = connection.readCatalogWithOid(
        """
        SELECT t.relname, i.relname, x.indisunique, pg_catalog.pg_get_indexdef(x.indexrelid)
        FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE t.relnamespace = ? AND x.indisvalid AND x.indisready
        """.trimIndent(),
        namespaceOid,
    ) { IndexInfo(it.getString(1), it.getString(2), it.getBoolean(3), it.getString(4)) }.groupBy { it.table }

    private val sequences = connection.readCatalogWithOid(
        """
        SELECT c.relname, t.typname, s.seqcycle
        FROM pg_catalog.pg_sequence s
        JOIN pg_catalog.pg_class c ON c.oid = s.seqrelid
        JOIN pg_catalog.pg_type t ON t.oid = s.seqtypid
        WHERE c.relnamespace = ?
        """.trimIndent(),
        namespaceOid,
    ) { SequenceInfo(it.getString(1), it.getString(2), it.getBoolean(3)) }.associateBy { it.name }

    public fun hasRelation(name: String): Boolean = name in relations

    public fun hasColumn(table: String, column: String): Boolean =
        columns[table].orEmpty().any { it.name == column }

    internal fun relationOid(name: String): Long? = relations[name]?.oid

    internal fun sequenceOids(): List<Pair<String, Long>> =
        relations.values.filter { it.kind == "S" }.map { it.name to it.oid }

    internal fun rejectRelation(name: String) {
        requireLayout(!hasRelation(name)) { "Retired relation '$name' still exists." }
    }

    public fun rejectLegacySessions() {
        val catalogView = relations["session_catalog_view"]
        if (catalogView != null) {
            requireLayout(catalogView.kind == "v") { "'session_catalog_view' is not a compatibility view." }
        }
        for (retired in listOf("acp_sessions", "acp_session_runtime", "acp_session_commits", "acp_submit_commands", "acp_session_id_seq")) {
            requireLayout(retired !in relations) { "Retired legacy ACP relation '$retired' still exists." }
        }
    }

    /** Table columns are specified as `name:type`; `!` marks NOT NULL. */
    public fun requireTable(name: String, vararg expectedColumns: String) {
        requireLayout(relations[name]?.kind == "r") { "Missing table '$name'." }
        val actual = columns[name].orEmpty().map { "${it.name}:${it.type}${if (it.notNull) "!" else ""}" }
        requireLayout(actual.toSet() == expectedColumns.toSet()) { "Unexpected columns for '$name': $actual." }
    }

    public fun requireSequence(name: String) {
        requireLayout(relations[name]?.kind == "S") { "Missing sequence '$name'." }
    }

    internal fun requireNoCycleBigIntSequence(name: String) {
        requireSequence(name)
        val seq = sequences[name]
        requireLayout(seq != null && seq.typeName == "int8" && !seq.cycle) {
            "Sequence '$name' must be BIGINT NO CYCLE (actual=$seq)."
        }
    }

    public fun requireReadOnlyView(name: String, vararg expectedColumns: String) {
        val relation = relations[name]
        requireLayout(relation?.kind == "v" && !relation.updatable) { "Missing read-only view '$name'." }
        val actual = columns[name].orEmpty().map { "${it.name}:${it.type}" }
        requireLayout(actual == expectedColumns.toList()) { "Unexpected columns for '$name': $actual." }
    }

    internal fun requireIdentityByDefault(table: String, column: String) {
        requireLayout(columns[table]?.singleOrNull { it.name == column }?.identity == "d") {
            "'$table.$column' must be GENERATED BY DEFAULT AS IDENTITY."
        }
    }

    internal fun requireDefault(table: String, column: String, expectedExpression: String) {
        val actual = columns[table]?.singleOrNull { it.name == column }?.defaultExpr
        requireLayout(actual == expectedExpression) {
            "'$table.$column' must have DEFAULT $expectedExpression (actual=$actual)."
        }
    }

    internal fun requireCollationC(table: String, column: String) {
        val actual = columns[table]?.singleOrNull { it.name == column }?.collationOid
        requireLayout(actual == cCollationOid) {
            "'$table.$column' must use collation pg_catalog.\"C\" (actual OID=$actual, expected OID=$cCollationOid)."
        }
    }

    internal fun rejectConstraint(table: String, name: String) {
        requireLayout(constraints[table].orEmpty().none { it.name == name }) { "Retired constraint '$table.$name' still exists." }
    }

    public fun requireConstraint(table: String, definition: String, name: String? = null) {
        val schemaPrefix = "${quotePostgresIdentifier(schema)}."
        val unquotedPrefix = "$schema."
        requireLayout(constraints[table].orEmpty().any {
            (name == null || name == it.name) &&
                (it.definition == definition ||
                    it.definition.replace(schemaPrefix, "").replace(unquotedPrefix, "") == definition)
        }) { "Missing or invalid constraint on '$table': ${name ?: definition}." }
    }

    public fun requireCheck(table: String, name: String, requiredLiterals: List<String> = emptyList()) {
        requireLayout(constraints[table].orEmpty().any {
            it.type == "c" && it.name == name && requiredLiterals.all(it.definition::contains)
        }) { "Missing or invalid CHECK '$table.$name'." }
    }

    public fun requireIndexes(table: String, vararg names: String) {
        val actualNames = indexInfos[table].orEmpty().mapTo(HashSet()) { it.name }
        val missing = names.toSet() - actualNames
        requireLayout(missing.isEmpty()) { "Missing indexes on '$table': $missing." }
    }

    internal fun requireUniqueIndex(table: String, name: String, requiredDefFragments: List<String> = emptyList()) {
        val info = indexInfos[table].orEmpty().singleOrNull { it.name == name }
        requireLayout(info != null && info.unique && requiredDefFragments.all(info.definition::contains)) {
            "Missing or invalid unique index '$table.$name' (actual=${info?.definition})."
        }
    }

    internal fun rejectIndex(table: String, name: String) {
        requireLayout(indexInfos[table].orEmpty().none { it.name == name }) { "Retired index '$table.$name' still exists." }
    }

    private inline fun requireLayout(ok: Boolean, detail: () -> String) {
        check(ok) {
            "PostgreSQL schema '$schema' is not current. ${detail()} Apply the applicable maintenance migrations before starting the backend."
        }
    }
}

private fun resolveNamespace(connection: Connection, targetSchema: String?): Pair<Long, String> {
    val requested = targetSchema?.takeIf(String::isNotBlank)
        ?: connection.schema?.takeIf(String::isNotBlank)
    return if (requested != null) {
        connection.prepareStatement("SELECT oid, nspname FROM pg_catalog.pg_namespace WHERE nspname = ?").use { stmt ->
            stmt.setString(1, requested)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "PostgreSQL schema '$requested' does not exist." }
                rs.getLong(1) to rs.getString(2)
            }
        }
    } else {
        connection.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT oid, nspname FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema()",
            ).use { rs ->
                check(rs.next()) { "No current PostgreSQL schema is active." }
                rs.getLong(1) to rs.getString(2)
            }
        }
    }
}

private fun <T> Connection.readCatalogWithOid(sql: String, namespaceOid: Long, decode: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.setLong(1, namespaceOid)
        statement.executeQuery().use { rows ->
            buildList { while (rows.next()) add(decode(rows)) }
        }
    }
