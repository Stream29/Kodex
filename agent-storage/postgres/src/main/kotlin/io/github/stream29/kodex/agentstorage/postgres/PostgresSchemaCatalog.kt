package io.github.stream29.kodex.agentstorage.postgres

import java.sql.Connection
import java.sql.ResultSet

/** Catalog snapshot used by the core and ACP startup gates. Reads only the current schema. */
public class PostgresSchemaCatalog(connection: Connection) {
    public val schema: String = connection.readCatalog("SELECT current_schema()") { it.getString(1) }.single()

    private data class Relation(val name: String, val kind: String, val updatable: Boolean)
    private data class Column(val table: String, val name: String, val type: String, val notNull: Boolean, val compression: String)
    private data class Constraint(val table: String, val name: String, val definition: String, val type: String)

    private val relations = connection.readCatalog(
        """
        SELECT c.relname, c.relkind, pg_relation_is_updatable(c.oid, true) <> 0
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
        """.trimIndent(),
    ) { Relation(it.getString(1), it.getString(2), it.getBoolean(3)) }.associateBy { it.name }

    private val columns = connection.readCatalog(
        """
        SELECT c.relname, a.attname, t.typname, a.attnotnull, a.attcompression
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        JOIN pg_attribute a ON a.attrelid = c.oid
        JOIN pg_type t ON t.oid = a.atttypid
        WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'v')
            AND a.attnum > 0 AND NOT a.attisdropped
        ORDER BY a.attnum
        """.trimIndent(),
    ) { Column(it.getString(1), it.getString(2), it.getString(3), it.getBoolean(4), it.getString(5)) }.groupBy { it.table }

    private val constraints = connection.readCatalog(
        """
        SELECT c.relname, k.conname, pg_get_constraintdef(k.oid), k.contype
        FROM pg_constraint k JOIN pg_class c ON c.oid = k.conrelid
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = current_schema() AND k.convalidated
        """.trimIndent(),
    ) { Constraint(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }.groupBy { it.table }

    private val indexes = connection.readCatalog(
        """
        SELECT t.relname, i.relname
        FROM pg_index x JOIN pg_class t ON t.oid = x.indrelid
        JOIN pg_class i ON i.oid = x.indexrelid
        JOIN pg_namespace n ON n.oid = t.relnamespace
        WHERE n.nspname = current_schema() AND x.indisvalid AND x.indisready
        """.trimIndent(),
    ) { it.getString(1) to it.getString(2) }.groupBy({ it.first }, { it.second })

    public fun hasRelation(name: String): Boolean = name in relations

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

    public fun requireReadOnlyView(name: String, vararg expectedColumns: String) {
        val relation = relations[name]
        requireLayout(relation?.kind == "v" && !relation.updatable) { "Missing read-only view '$name'." }
        val actual = columns[name].orEmpty().map { "${it.name}:${it.type}" }
        requireLayout(actual == expectedColumns.toList()) { "Unexpected columns for '$name': $actual." }
    }

    public fun requireCompression(table: String, column: String, compression: String) {
        requireLayout(columns[table]?.singleOrNull { it.name == column }?.compression == compression) {
            "Unexpected compression for '$table.$column'."
        }
    }

    public fun requireConstraint(table: String, definition: String, name: String? = null) {
        requireLayout(constraints[table].orEmpty().any {
            (name == null || name == it.name) && it.definition == definition
        }) { "Missing or invalid constraint on '$table': ${name ?: definition}." }
    }

    public fun requireCheck(table: String, name: String, requiredLiterals: List<String> = emptyList()) {
        requireLayout(constraints[table].orEmpty().any {
            it.type == "c" && it.name == name && requiredLiterals.all(it.definition::contains)
        }) { "Missing or invalid CHECK '$table.$name'." }
    }

    public fun requireIndexes(table: String, vararg names: String) {
        val missing = names.toSet() - indexes[table].orEmpty().toSet()
        requireLayout(missing.isEmpty()) { "Missing indexes on '$table': $missing." }
    }

    private inline fun requireLayout(ok: Boolean, detail: () -> String) {
        check(ok) {
            "PostgreSQL schema '$schema' is not current. ${detail()} Apply the one-time unified Sessions migration before starting the backend."
        }
    }
}

private fun <T> Connection.readCatalog(sql: String, decode: (ResultSet) -> T): List<T> =
    createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            buildList { while (rows.next()) add(decode(rows)) }
        }
    }
