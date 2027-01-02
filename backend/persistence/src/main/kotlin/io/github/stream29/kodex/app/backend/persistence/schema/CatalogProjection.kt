package io.github.stream29.kodex.app.backend.persistence.schema

import java.sql.Connection
import java.sql.ResultSet

/** Structure only. No connection, privilege decisions or inferred schema requirements survive the read. */
internal class CatalogProjection(
    val objects: CatalogRelations,
    val inheritance: List<CatalogInheritance>,
    val triggers: List<CatalogTrigger>,
    val functions: Map<Long, CatalogFunction>,
    val viewDefinitions: Map<Long, String>,
    val schemaCheckDefinitions: Map<Long, String>,
    val policies: List<CatalogPolicy>,
    val incomingForeignKeys: List<CatalogIncomingForeignKey> = emptyList(),
    val rules: List<CatalogRule> = emptyList(),
    val sequenceDependencies: List<CatalogSequenceDependency> = emptyList(),
    val objectDependencies: List<CatalogObjectDependency> = emptyList(),
    val types: List<CatalogType> = emptyList(),
    val standaloneSchemaObjects: List<CatalogStandaloneObject> = emptyList(),
)

/** The catalog-only part also serves callers that have not established trust in the target schema. */
internal class CatalogRelations(
    val namespaceOid: Long,
    val schema: String,
    val sqlSchema: String,
    val relations: Map<String, CatalogRelation>,
    val columns: Map<String, List<CatalogColumn>>,
    val constraints: Map<String, List<CatalogConstraint>>,
    val indexes: Map<String, List<CatalogIndex>>,
    val sequences: Map<String, CatalogSequence>,
)

internal data class CatalogRelation(
    val oid: Long,
    val name: String,
    val sqlName: String,
    val kind: String,
    val persistence: String,
    val rowSecurity: Boolean,
    val forceRowSecurity: Boolean,
    val ownerOid: Long,
    val updatable: Boolean,
    val securityInvoker: Boolean?,
    val securityBarrier: Boolean?,
    val reloptions: List<String>?,
)

internal data class CatalogInheritance(
    val childOid: Long,
    val parentOid: Long,
    val sequenceNumber: Int,
    val detachPending: Boolean,
)

internal enum class CollationKind { None, Default, C, Other }

internal data class CatalogColumn(
    val table: String,
    val relationOid: Long,
    val number: Int,
    val name: String,
    val sqlName: String,
    val typeOid: Long,
    val typeSchema: String,
    val type: String,
    val typeModifier: Int,
    val notNull: Boolean,
    val identity: String,
    val generated: String,
    val inheritanceCount: Int,
    val defaultTree: String?,
    val defaultExpr: String?,
    val collationOid: Long,
    val collation: CollationKind,
    val typeType: String = "b",
    val typeLength: Short = -1,
    val typeCategory: String = "",
    val typeElementOid: Long = 0L,
    val typeBaseOid: Long = 0L,
)

internal data class CatalogSequence(
    val oid: Long,
    val name: String,
    val typeOid: Long,
    val typeSchema: String,
    val typeName: String,
    val cycle: Boolean,
    val ownerOid: Long,
)

internal data class CatalogConstraint(
    val oid: Long,
    val table: String,
    val relationOid: Long,
    val name: String,
    val type: String,
    val validated: Boolean,
    val deferrable: Boolean,
    val initiallyDeferred: Boolean,
    val key: List<Int>?,
    val indexOid: Long,
    val referencedRelationOid: Long,
    val referencedKey: List<Int>?,
    val deleteAction: String,
    val updateAction: String,
    val matchType: String,
    val deleteSetColumns: List<Int>?,
    val noInherit: Boolean,
    val parentOid: Long,
    val catalogCheckDefinition: String?,
)

internal data class CatalogIndex(
    val oid: Long,
    val table: String,
    val relationOid: Long,
    val name: String,
    val methodOid: Long,
    val method: String,
    val unique: Boolean,
    val primary: Boolean,
    val exclusion: Boolean,
    val immediate: Boolean,
    val nullsNotDistinct: Boolean,
    val valid: Boolean,
    val ready: Boolean,
    val live: Boolean,
    val clustered: Boolean,
    val replicaIdentity: Boolean,
    val checkXmin: Boolean,
    val attributeCount: Int,
    val keyCount: Int,
    val keySlots: List<CatalogIndexKey>,
    val includeColumns: List<CatalogIndexInclude>,
    val predicate: String?,
    val definition: String,
)

internal data class IndexKeyOrder(val descending: Boolean, val nullsFirst: Boolean)

internal data class CatalogIndexKey(
    val ordinal: Int,
    val attributeNumber: Int,
    val column: String?,
    val expression: String?,
    val option: Int,
    val collationOid: Long,
    val collation: CollationKind,
    val opclass: CatalogOpclass,
) {
    val order: IndexKeyOrder
        get() = IndexKeyOrder(descending = (option and 1) != 0, nullsFirst = (option and 2) != 0)
}

internal data class CatalogIndexInclude(val ordinal: Int, val attributeNumber: Int, val name: String?)

/** Keep both the declared opclass input and the actual key type, including polymorphic/array evidence. */
internal data class CatalogOpclass(
    val oid: Long,
    val schema: String,
    val name: String,
    val methodOid: Long,
    val default: Boolean,
    val inputTypeOid: Long,
    val inputTypeSchema: String,
    val inputType: String,
    val keyTypeOid: Long,
    val keyTypeCategory: String,
    val keyElementTypeOid: Long,
    val keyBaseTypeOid: Long,
    val storageTypeOid: Long,
    val implicitBinaryCast: Boolean,
)

internal data class CatalogTrigger(
    val oid: Long,
    val relationOid: Long,
    val name: String,
    val internal: Boolean,
    val constraintOid: Long,
    val deferrable: Boolean,
    val initiallyDeferred: Boolean,
    val enabled: String,
    val type: Int,
    val attributes: List<Int>,
    val conditionTree: String?,
    val definitionWithCondition: String?,
    val oldTable: String?,
    val newTable: String?,
    val functionOid: Long,
    val argumentsHex: String,
    val relationNamespaceOid: Long = 0L,
    val relationSchema: String? = null,
    val relationName: String? = null,
)

internal data class CatalogFunction(
    val oid: Long,
    val namespaceOid: Long,
    val schema: String,
    val name: String,
    val argumentTypeOids: List<Long>,
    val identityArguments: String,
    val arguments: String,
    val returnTypeOid: Long,
    val returnTypeSchema: String,
    val returnTypeName: String,
    val returnsSet: Boolean,
    val result: String?,
    val languageOid: Long,
    val language: String,
    val kind: String,
    val parallel: String,
    val securityDefiner: Boolean,
    val leakProof: Boolean,
    val strict: Boolean,
    val volatility: String,
    val ownerOid: Long,
    val config: List<String>?,
    val sqlBody: String?,
    val sourceSha256: String,
    val shadowsPgCatalog: Boolean = false,
)

internal data class CatalogIncomingForeignKey(
    val oid: Long,
    val name: String,
    val constraintNamespaceOid: Long,
    val constraintSchema: String,
    val sourceRelationOid: Long,
    val sourceSchema: String,
    val sourceTable: String,
    val referencedRelationOid: Long,
    val referencedSchema: String,
    val referencedTable: String,
    val validated: Boolean,
)

internal data class CatalogRule(
    val oid: Long,
    val name: String,
    val relationOid: Long,
    val relationName: String,
    val eventType: String,
    val enabled: String,
    val instead: Boolean,
)

internal data class CatalogSequenceDependency(
    val sequenceOid: Long,
    val sequenceName: String,
    val tableOid: Long,
    val tableSchema: String,
    val tableName: String,
    val columnNumber: Int,
    val columnName: String?,
    val dependencyType: String,
)

internal data class CatalogObjectDependency(
    val objectClass: String,
    val objectOid: Long,
    val relationOid: Long,
    val refClass: String,
    val refOid: Long,
    val refSubId: Int,
    val dependencyType: String,
    val refNamespace: String?,
    val refName: String?,
    val refTypeRelId: Long,
    val refTypeElementRelId: Long,
    val refConstraintRelId: Long = 0L,
)

internal data class CatalogType(
    val oid: Long,
    val name: String,
    val type: String,
    val relationOid: Long,
    val relationKind: String?,
    val elementTypeOid: Long,
    val elementRelationOid: Long,
    val elementRelationKind: String?,
    val isArrayCompanion: Boolean,
)

internal data class CatalogStandaloneObject(
    val objectClass: String,
    val oid: Long,
    val name: String,
)

internal data class CatalogPolicy(
    val oid: Long,
    val relationOid: Long,
    val name: String,
    val command: String,
    val permissive: Boolean,
    val roleOids: List<Long>,
    val usingExpression: String?,
    val checkExpression: String?,
)

/**
 * Call after locking or completing installation. Trust is established by the caller (defaulting to
 * [Connection.isTrustedSchemaNamespace]) for this exact namespace, never inferred from its name or
 * from a successful catalog read.
 */
internal fun readCatalogProjection(
    connection: Connection,
    targetSchema: String? = null,
    isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean = { oid, name ->
        connection.isTrustedSchemaNamespace(oid, name)
    },
): CatalogProjection = withCatalogReader(connection, targetSchema) {
    readFullProjection(connection, isTrustedNamespace)
}

/**
 * Re-reads the full structure projection for an already resolved ([namespaceOid], [schema]) pair
 * after locking or completing installation, rejecting any namespace OID/name drift.
 */
internal fun readCatalogProjectionForNamespace(
    connection: Connection,
    namespaceOid: Long,
    schema: String,
    isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean = { oid, name ->
        connection.isTrustedSchemaNamespace(oid, name)
    },
): CatalogProjection = withNamespaceCatalogReader(connection, namespaceOid, schema) {
    readFullProjection(connection, isTrustedNamespace)
}

internal fun readCatalogRelations(connection: Connection, targetSchema: String? = null): CatalogRelations =
    withCatalogReader(connection, targetSchema) { readRelations() }

/**
 * Re-reads the catalog-only projection for an already resolved ([namespaceOid], [schema]) pair,
 * rejecting any namespace OID/name drift.
 */
internal fun readCatalogRelationsForNamespace(
    connection: Connection,
    namespaceOid: Long,
    schema: String,
): CatalogRelations = withNamespaceCatalogReader(connection, namespaceOid, schema) {
    readRelations()
}

private const val BuiltinPath = "pg_catalog, pg_temp"

private fun CatalogReader.readFullProjection(
    connection: Connection,
    isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean,
): CatalogProjection {
    val objects = readRelations()
    val inheritance = readInheritance()
    val triggers = readTriggers()
    val functions = readFunctions()
    val incomingForeignKeys = readIncomingForeignKeys()
    val rules = readRules()
    val sequenceDependencies = readSequenceDependencies()
    val objectDependencies = readObjectDependencies()
    val types = readTypes()
    val standaloneSchemaObjects = readStandaloneSchemaObjects()
    return connection.withTrustedSchemaSearchPath(namespaceOid, schema, isTrustedNamespace) {
        CatalogProjection(
            objects = objects,
            inheritance = inheritance,
            triggers = triggers,
            functions = functions,
            viewDefinitions = readViewDefinitions(),
            schemaCheckDefinitions = readSchemaCheckDefinitions(),
            policies = readPolicies(),
            incomingForeignKeys = incomingForeignKeys,
            rules = rules,
            sequenceDependencies = sequenceDependencies,
            objectDependencies = objectDependencies,
            types = types,
            standaloneSchemaObjects = standaloneSchemaObjects,
        )
    }
}

private fun <T> withCatalogReader(
    connection: Connection,
    targetSchema: String?,
    read: CatalogReader.() -> T,
): T {
    check(!connection.autoCommit) { "A transaction is required for a local PostgreSQL search_path." }
    // The fallback must be resolved before changing the path.
    val requested = targetSchema?.takeIf(String::isNotBlank)
        ?: connection.schema?.takeIf(String::isNotBlank)
        ?: connection.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_catalog.current_schema()").use { rows ->
                check(rows.next())
                checkNotNull(rows.getString(1)) { "No current PostgreSQL schema is active." }
            }
        }
    require('\u0000' !in requested) { "PostgreSQL schema name must not contain NUL bytes." }
    return connection.withLocalSearchPath(BuiltinPath) {
        val reader = connection.prepareStatement(
            """
            SELECT oid, pg_catalog.quote_ident(nspname)
            FROM pg_catalog.pg_namespace
            WHERE nspname::pg_catalog.text OPERATOR(pg_catalog.=) ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, requested)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "PostgreSQL schema '$requested' does not exist." }
                val resolved = CatalogReader(connection, rows.getLong(1), requested, rows.getString(2))
                check(!rows.next()) { "Ambiguous pg_namespace match for PostgreSQL schema '$requested'." }
                resolved
            }
        }
        reader.read()
    }
}

private fun <T> withNamespaceCatalogReader(
    connection: Connection,
    namespaceOid: Long,
    schema: String,
    read: CatalogReader.() -> T,
): T {
    require(namespaceOid > 0L) { "PostgreSQL namespace OID must be positive (actual=$namespaceOid)." }
    require(schema.isNotBlank() && '\u0000' !in schema) {
        "PostgreSQL schema name must not be blank or contain NUL bytes."
    }
    return connection.withLocalSearchPath(BuiltinPath) {
        val reader = connection.prepareStatement(
            """
            SELECT oid, pg_catalog.quote_ident(nspname)
            FROM pg_catalog.pg_namespace
            WHERE oid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
              AND nspname::pg_catalog.text OPERATOR(pg_catalog.=) ?
            """.trimIndent(),
        ).use { statement ->
            statement.setLong(1, namespaceOid)
            statement.setString(2, schema)
            statement.executeQuery().use { rows ->
                check(rows.next()) {
                    "PostgreSQL schema '$schema' (oid=$namespaceOid) no longer matches pg_namespace."
                }
                val resolved = CatalogReader(connection, rows.getLong(1), schema, rows.getString(2))
                check(!rows.next()) {
                    "Ambiguous pg_namespace match for PostgreSQL schema '$schema' (oid=$namespaceOid)."
                }
                resolved
            }
        }
        reader.read()
    }
}

/** Executes [block] under `SET LOCAL search_path = pg_catalog, pg_temp` with suppressed-safe restore. */
internal fun <T> Connection.withBuiltinSearchPath(block: () -> T): T =
    withLocalSearchPath(BuiltinPath, block)

/**
 * Executes [block] under `SET LOCAL search_path = <quoted schema>, pg_catalog, pg_temp` after
 * verifying [isTrustedNamespace] under `pg_catalog, pg_temp` and confirming `current_schema()`
 * resolves to [namespaceOid]. Restores the prior `search_path` in `finally` via `addSuppressed`.
 *
 * Also usable for the isolation script. PostgreSQL silently skips inaccessible search path entries.
 */
internal fun <T> Connection.withTrustedSchemaSearchPath(
    namespaceOid: Long,
    schema: String,
    isTrustedNamespace: (namespaceOid: Long, schema: String) -> Boolean = { oid, name ->
        isTrustedSchemaNamespace(oid, name)
    },
    block: () -> T,
): T {
    require(namespaceOid > 0L) { "PostgreSQL namespace OID must be positive (actual=$namespaceOid)." }
    require(schema.isNotBlank() && '\u0000' !in schema) {
        "PostgreSQL schema name must not be blank or contain NUL bytes."
    }
    return withLocalSearchPath(BuiltinPath) {
        check(isTrustedNamespace(namespaceOid, schema)) { "Untrusted PostgreSQL schema '$schema'." }
        setLocalTrustedSchemaSearchPath(schema)
        createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT oid FROM pg_catalog.pg_namespace
                WHERE nspname OPERATOR(pg_catalog.=) pg_catalog.current_schema()
                """.trimIndent(),
            ).use { rows ->
                check(rows.next() && rows.getLong(1) == namespaceOid && !rows.next()) {
                    "PostgreSQL schema '$schema' is not the active namespace."
                }
            }
        }
        block()
    }
}

private fun Connection.setLocalTrustedSchemaSearchPath(schema: String) {
    prepareStatement("SELECT pg_catalog.set_config('search_path', pg_catalog.quote_ident(?) || ', ' || ?, true)").use { statement ->
        statement.setString(1, schema)
        statement.setString(2, BuiltinPath)
        statement.execute()
    }
}

private fun Connection.setLocalSearchPath(path: String) {
    prepareStatement("SELECT pg_catalog.set_config('search_path', ?, true)").use { statement ->
        statement.setString(1, path)
        statement.execute()
    }
}

private fun <T> Connection.withLocalSearchPath(path: String, block: () -> T): T {
    check(!autoCommit) { "A transaction is required for a local PostgreSQL search_path." }
    val original = createStatement().use { statement ->
        statement.executeQuery("SELECT pg_catalog.current_setting('search_path')").use { rows ->
            check(rows.next()) { "Unable to read PostgreSQL search_path." }
            rows.getString(1)
        }
    }
    var primary: Throwable? = null
    try {
        setLocalSearchPath(path)
        return block()
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        try {
            setLocalSearchPath(original)
        } catch (restore: Throwable) {
            if (primary == null) throw restore
            if (restore !== primary) primary.addSuppressed(restore)
        }
    }
}

private class CatalogReader(
    private val jdbc: Connection,
    val namespaceOid: Long,
    val schema: String,
    val sqlSchema: String,
) {
    fun <T> query(sql: String, decode: (ResultSet) -> T): List<T> =
        buildList { forEachRow(sql) { add(decode(it)) } }

    fun forEachRow(sql: String, read: (ResultSet) -> Unit) {
        jdbc.prepareStatement(sql.trimIndent()).use { statement ->
            statement.setLong(1, namespaceOid)
            statement.executeQuery().use { rows ->
                while (rows.next()) read(rows)
            }
        }
    }
}

private fun ResultSet.strings(column: String): List<String>? {
    val sqlArray = getArray(column) ?: return null
    return try {
        (sqlArray.array as Array<*>).map { checkNotNull(it).toString() }
    } finally {
        sqlArray.free()
    }
}

private fun ResultSet.numbers(column: String): List<Int>? = strings(column)?.map(String::toInt)
private fun ResultSet.oids(column: String): List<Long> = checkNotNull(strings(column)).map(String::toLong)

private fun ResultSet.collationKind(): CollationKind = when {
    getLong("collation_oid") == 0L -> CollationKind.None
    getString("collation_schema") != "pg_catalog" -> CollationKind.Other
    getString("collname") == "default" -> CollationKind.Default
    getString("collname") == "C" -> CollationKind.C
    else -> CollationKind.Other
}

private fun CatalogReader.readRelations(): CatalogRelations {
    val relations = query(
        """
        SELECT c.oid, c.relname, pg_catalog.quote_ident(c.relname) AS sql_name,
               c.relkind, c.relpersistence, c.relrowsecurity, c.relforcerowsecurity, c.reloptions,
               c.relowner, CASE WHEN c.relkind IN ('r', 'p', 'v', 'f')
                    THEN pg_catalog.pg_relation_is_updatable(c.oid, true) <> 0 ELSE false END AS updatable,
               (SELECT option_value::boolean FROM pg_catalog.pg_options_to_table(c.reloptions)
                WHERE option_name = 'security_invoker') AS security_invoker,
               (SELECT option_value::boolean FROM pg_catalog.pg_options_to_table(c.reloptions)
                WHERE option_name = 'security_barrier') AS security_barrier
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ?::oid
        """,
    ) {
        CatalogRelation(
            oid = it.getLong("oid"),
            name = it.getString("relname"),
            sqlName = it.getString("sql_name"),
            kind = it.getString("relkind"),
            persistence = it.getString("relpersistence"),
            rowSecurity = it.getBoolean("relrowsecurity"),
            forceRowSecurity = it.getBoolean("relforcerowsecurity"),
            ownerOid = it.getLong("relowner"),
            updatable = it.getBoolean("updatable"),
            securityInvoker = it.getObject("security_invoker") as Boolean?,
            securityBarrier = it.getObject("security_barrier") as Boolean?,
            reloptions = it.strings("reloptions"),
        )
    }
    val sequences = query(
        """
        SELECT s.seqrelid, c.relname, s.seqtypid, n.nspname AS type_schema, t.typname, s.seqcycle, c.relowner
        FROM pg_catalog.pg_sequence s
        JOIN pg_catalog.pg_class c ON c.oid = s.seqrelid
        JOIN pg_catalog.pg_type t ON t.oid = s.seqtypid
        JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
        WHERE c.relnamespace = ?::oid
        """,
    ) {
        CatalogSequence(
            oid = it.getLong("seqrelid"),
            name = it.getString("relname"),
            typeOid = it.getLong("seqtypid"),
            typeSchema = it.getString("type_schema"),
            typeName = it.getString("typname"),
            cycle = it.getBoolean("seqcycle"),
            ownerOid = it.getLong("relowner"),
        )
    }
    return CatalogRelations(
        namespaceOid = namespaceOid,
        schema = schema,
        sqlSchema = sqlSchema,
        relations = relations.associateBy { it.name },
        columns = readColumns().groupBy { it.table },
        constraints = readConstraints().groupBy { it.table },
        indexes = readIndexes().groupBy { it.table },
        sequences = sequences.associateBy { it.name },
    )
}

private fun CatalogReader.readInheritance(): List<CatalogInheritance> = query(
    """
    SELECT h.inhrelid, h.inhparent, h.inhseqno, h.inhdetachpending
    FROM pg_catalog.pg_inherits h
    JOIN pg_catalog.pg_class child ON child.oid = h.inhrelid
    JOIN pg_catalog.pg_class parent ON parent.oid = h.inhparent
    WHERE ?::oid IN (child.relnamespace, parent.relnamespace)
    """,
) {
    CatalogInheritance(
        childOid = it.getLong("inhrelid"),
        parentOid = it.getLong("inhparent"),
        sequenceNumber = it.getInt("inhseqno"),
        detachPending = it.getBoolean("inhdetachpending"),
    )
}

private fun CatalogReader.readColumns(): List<CatalogColumn> = query(
    """
    SELECT c.relname, a.attrelid, a.attnum, a.attname, pg_catalog.quote_ident(a.attname) AS sql_name,
           a.atttypid, tn.nspname AS type_schema, t.typname,
           t.typtype::pg_catalog.text AS type_type, t.typlen AS type_length,
           t.typcategory::pg_catalog.text AS type_category,
           t.typelem AS type_element_oid, t.typbasetype AS type_base_oid,
           a.atttypmod, a.attnotnull, a.attidentity, a.attgenerated, a.attinhcount,
           d.adbin::text AS default_tree, pg_catalog.pg_get_expr(d.adbin, d.adrelid, false) AS default_expr,
           a.attcollation AS collation_oid, cn.nspname AS collation_schema, co.collname
    FROM pg_catalog.pg_class c
    JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace
    LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
    LEFT JOIN pg_catalog.pg_collation co ON co.oid = a.attcollation
    LEFT JOIN pg_catalog.pg_namespace cn ON cn.oid = co.collnamespace
    WHERE c.relnamespace = ?::oid AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
      AND a.attnum > 0 AND NOT a.attisdropped
    ORDER BY a.attrelid, a.attnum
    """,
) {
    CatalogColumn(
        table = it.getString("relname"),
        relationOid = it.getLong("attrelid"),
        number = it.getInt("attnum"),
        name = it.getString("attname"),
        sqlName = it.getString("sql_name"),
        typeOid = it.getLong("atttypid"),
        typeSchema = it.getString("type_schema"),
        type = it.getString("typname"),
        typeModifier = it.getInt("atttypmod"),
        notNull = it.getBoolean("attnotnull"),
        identity = it.getString("attidentity"),
        generated = it.getString("attgenerated"),
        inheritanceCount = it.getInt("attinhcount"),
        defaultTree = it.getString("default_tree"),
        defaultExpr = it.getString("default_expr"),
        collationOid = it.getLong("collation_oid"),
        collation = it.collationKind(),
        typeType = it.getString("type_type"),
        typeLength = it.getShort("type_length"),
        typeCategory = it.getString("type_category"),
        typeElementOid = it.getLong("type_element_oid"),
        typeBaseOid = it.getLong("type_base_oid"),
    )
}

private fun CatalogReader.readConstraints(): List<CatalogConstraint> = query(
    """
    SELECT k.oid, c.relname, k.conrelid, k.conname, k.contype, k.convalidated, k.condeferrable, k.condeferred,
           k.conkey, k.conindid, k.confrelid, k.confkey, k.confdeltype, k.confupdtype, k.confmatchtype,
           k.confdelsetcols, k.connoinherit, k.conparentid,
           CASE WHEN k.contype = 'c' THEN pg_catalog.pg_get_constraintdef(k.oid, false) END AS check_definition
    FROM pg_catalog.pg_constraint k
    JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
    WHERE c.relnamespace = ?::oid
    """,
) {
    CatalogConstraint(
        oid = it.getLong("oid"),
        table = it.getString("relname"),
        relationOid = it.getLong("conrelid"),
        name = it.getString("conname"),
        type = it.getString("contype"),
        validated = it.getBoolean("convalidated"),
        deferrable = it.getBoolean("condeferrable"),
        initiallyDeferred = it.getBoolean("condeferred"),
        key = it.numbers("conkey"),
        indexOid = it.getLong("conindid"),
        referencedRelationOid = it.getLong("confrelid"),
        referencedKey = it.numbers("confkey"),
        deleteAction = it.getString("confdeltype"),
        updateAction = it.getString("confupdtype"),
        matchType = it.getString("confmatchtype"),
        deleteSetColumns = it.numbers("confdelsetcols"),
        noInherit = it.getBoolean("connoinherit"),
        parentOid = it.getLong("conparentid"),
        catalogCheckDefinition = it.getString("check_definition"),
    )
}

private class IndexSlots {
    val keys = mutableListOf<CatalogIndexKey>()
    val included = mutableListOf<CatalogIndexInclude>()
}

// int2vector and oidvector have lower bound 0. Align by ordinality, not by subscripting arrays.
// Only indkey has entries beyond indnkeyatts. The left join keeps those INCLUDE entries.
private fun CatalogReader.readIndexSlots(): Map<Long, IndexSlots> {
    val slots = mutableMapOf<Long, IndexSlots>()
    forEachRow(
        """
        SELECT x.indexrelid, x.indnkeyatts, x.indnatts, k.ord, k.attnum, a.attname,
               CASE WHEN k.attnum = 0 AND k.ord <= x.indnkeyatts
                    THEN pg_catalog.pg_get_indexdef(x.indexrelid, k.ord::integer, false) END AS expression,
               o.opt, o.collation_oid, cn.nspname AS collation_schema, co.collname,
               o.class_oid, ons.nspname AS op_schema, op.opcname, op.opcmethod, op.opcdefault,
               op.opcintype, ins.nspname AS input_schema, it.typname AS input_type,
               kt.oid AS key_type, kt.typcategory, kt.typelem, kt.typbasetype, ia.atttypid AS storage_type,
               bc.oid IS NOT NULL AS implicit_binary_cast
        FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        CROSS JOIN LATERAL pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
        LEFT JOIN LATERAL ROWS FROM (
            pg_catalog.unnest(x.indoption::int2[]),
            pg_catalog.unnest(x.indcollation::oid[]),
            pg_catalog.unnest(x.indclass::oid[])
        ) WITH ORDINALITY AS o(opt, collation_oid, class_oid, ord) ON o.ord = k.ord AND k.ord <= x.indnkeyatts
        LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND k.attnum > 0
        LEFT JOIN pg_catalog.pg_attribute ia ON ia.attrelid = x.indexrelid AND ia.attnum = k.ord
        LEFT JOIN pg_catalog.pg_collation co ON co.oid = o.collation_oid
        LEFT JOIN pg_catalog.pg_namespace cn ON cn.oid = co.collnamespace
        LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.class_oid
        LEFT JOIN pg_catalog.pg_namespace ons ON ons.oid = op.opcnamespace
        LEFT JOIN pg_catalog.pg_type it ON it.oid = op.opcintype
        LEFT JOIN pg_catalog.pg_namespace ins ON ins.oid = it.typnamespace
        LEFT JOIN pg_catalog.pg_type kt ON kt.oid = COALESCE(a.atttypid, ia.atttypid)
        LEFT JOIN pg_catalog.pg_cast bc ON bc.castsource = kt.oid AND bc.casttarget = op.opcintype
                                      AND bc.castmethod = 'b' AND bc.castcontext = 'i'
        WHERE t.relnamespace = ?::oid
        ORDER BY x.indexrelid, k.ord
        """,
    ) {
        val index = slots.getOrPut(it.getLong("indexrelid")) { IndexSlots() }
        val ordinal = it.getInt("ord")
        val number = it.getInt("attnum")
        val name = it.getString("attname")
        val keyCount = it.getInt("indnkeyatts")
        when (ordinal) {
            in 1..keyCount -> index.keys += CatalogIndexKey(
                ordinal = ordinal,
                attributeNumber = number,
                column = name,
                expression = it.getString("expression"),
                option = it.getInt("opt"),
                collationOid = it.getLong("collation_oid"),
                collation = it.collationKind(),
                opclass = CatalogOpclass(
                    oid = it.getLong("class_oid"),
                    schema = it.getString("op_schema"),
                    name = it.getString("opcname"),
                    methodOid = it.getLong("opcmethod"),
                    default = it.getBoolean("opcdefault"),
                    inputTypeOid = it.getLong("opcintype"),
                    inputTypeSchema = it.getString("input_schema"),
                    inputType = it.getString("input_type"),
                    keyTypeOid = it.getLong("key_type"),
                    keyTypeCategory = it.getString("typcategory"),
                    keyElementTypeOid = it.getLong("typelem"),
                    keyBaseTypeOid = it.getLong("typbasetype"),
                    storageTypeOid = it.getLong("storage_type"),
                    implicitBinaryCast = it.getBoolean("implicit_binary_cast"),
                ),
            )
            in (keyCount + 1)..it.getInt("indnatts") -> index.included += CatalogIndexInclude(ordinal, number, name)
            else -> error("Unexpected index slot $ordinal for index ${it.getLong("indexrelid")}.")
        }
    }
    return slots
}

private fun CatalogReader.readIndexes(): List<CatalogIndex> {
    val slots = readIndexSlots()
    return query(
        """
        SELECT x.indexrelid, t.relname AS table_name, x.indrelid, i.relname, i.relam, am.amname,
               x.indisunique, x.indisprimary, x.indisexclusion, x.indimmediate, x.indnullsnotdistinct,
               x.indisvalid, x.indisready, x.indislive, x.indisclustered, x.indisreplident, x.indcheckxmin,
               x.indnatts, x.indnkeyatts, pg_catalog.pg_get_expr(x.indpred, x.indrelid, false) AS predicate,
               pg_catalog.pg_get_indexdef(x.indexrelid) AS definition
        FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        JOIN pg_catalog.pg_am am ON am.oid = i.relam
        WHERE t.relnamespace = ?::oid
        """,
    ) {
        val oid = it.getLong("indexrelid")
        val indexSlots = slots[oid]
        CatalogIndex(
            oid = oid,
            table = it.getString("table_name"),
            relationOid = it.getLong("indrelid"),
            name = it.getString("relname"),
            methodOid = it.getLong("relam"),
            method = it.getString("amname"),
            unique = it.getBoolean("indisunique"),
            primary = it.getBoolean("indisprimary"),
            exclusion = it.getBoolean("indisexclusion"),
            immediate = it.getBoolean("indimmediate"),
            nullsNotDistinct = it.getBoolean("indnullsnotdistinct"),
            valid = it.getBoolean("indisvalid"),
            ready = it.getBoolean("indisready"),
            live = it.getBoolean("indislive"),
            clustered = it.getBoolean("indisclustered"),
            replicaIdentity = it.getBoolean("indisreplident"),
            checkXmin = it.getBoolean("indcheckxmin"),
            attributeCount = it.getInt("indnatts"),
            keyCount = it.getInt("indnkeyatts"),
            keySlots = indexSlots?.keys.orEmpty(),
            includeColumns = indexSlots?.included.orEmpty(),
            predicate = it.getString("predicate"),
            definition = it.getString("definition"),
        )
    }
}

// An FK also installs triggers on its referenced relation, potentially outside this namespace;
// likewise, a trigger in another schema may bind a function residing in this target namespace.
private const val TriggerScope = """
    WITH target AS (SELECT ?::oid AS oid), scoped_triggers AS (
        SELECT t.*, c.relnamespace AS relation_namespace_oid, rn.nspname AS relation_schema, c.relname AS relation_name
        FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        JOIN pg_catalog.pg_namespace rn ON rn.oid = c.relnamespace
        LEFT JOIN pg_catalog.pg_constraint k ON k.oid = t.tgconstraint
        JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
        JOIN target ON (
            c.relnamespace = target.oid
            OR k.connamespace = target.oid
            OR p.pronamespace = target.oid
        )
    )
"""

private fun CatalogReader.readTriggers(): List<CatalogTrigger> = query(
    """
    $TriggerScope
    SELECT oid, tgrelid, tgname, tgisinternal, tgconstraint, tgdeferrable, tginitdeferred, tgenabled,
           tgtype, tgattr::int2[] AS attributes, tgqual::text AS condition_tree, tgoldtable, tgnewtable,
           -- Only the trigger deparser has both OLD and NEW range-table entries for tgqual.
           CASE WHEN tgqual IS NOT NULL THEN pg_catalog.pg_get_triggerdef(oid, false) END AS definition_with_condition,
           tgfoid, COALESCE(pg_catalog.encode(tgargs, 'hex'), '') AS arguments_hex,
           relation_namespace_oid, relation_schema, relation_name
    FROM scoped_triggers
    """,
) {
    CatalogTrigger(
        oid = it.getLong("oid"),
        relationOid = it.getLong("tgrelid"),
        name = it.getString("tgname"),
        internal = it.getBoolean("tgisinternal"),
        constraintOid = it.getLong("tgconstraint"),
        deferrable = it.getBoolean("tgdeferrable"),
        initiallyDeferred = it.getBoolean("tginitdeferred"),
        enabled = it.getString("tgenabled"),
        type = it.getInt("tgtype"),
        attributes = checkNotNull(it.numbers("attributes")),
        conditionTree = it.getString("condition_tree"),
        definitionWithCondition = it.getString("definition_with_condition"),
        oldTable = it.getString("tgoldtable"),
        newTable = it.getString("tgnewtable"),
        functionOid = it.getLong("tgfoid"),
        argumentsHex = it.getString("arguments_hex"),
        relationNamespaceOid = it.getLong("relation_namespace_oid"),
        relationSchema = it.getString("relation_schema"),
        relationName = it.getString("relation_name"),
    )
}

private fun CatalogReader.readFunctions(): Map<Long, CatalogFunction> = query(
    """
    $TriggerScope
    SELECT p.oid, p.pronamespace, n.nspname, p.proname, p.proargtypes::oid[] AS argument_types,
           pg_catalog.pg_get_function_identity_arguments(p.oid) AS identity_arguments,
           pg_catalog.pg_get_function_arguments(p.oid) AS arguments,
           p.prorettype, p.proretset, pg_catalog.pg_get_function_result(p.oid) AS result,
           rn.nspname AS return_type_schema, rt.typname AS return_type_name,
           p.prolang, l.lanname, p.prokind, p.proparallel, p.prosecdef, p.proleakproof, p.proisstrict,
           p.provolatile, p.proowner, p.proconfig, p.prosqlbody::text AS sql_body,
           pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(
               pg_catalog.replace(COALESCE(p.prosrc, ''), E'\r\n', E'\n'), 'UTF8')), 'hex') AS source_sha256,
           EXISTS (
               SELECT 1
               FROM pg_catalog.pg_proc bp
               WHERE bp.pronamespace = 'pg_catalog'::pg_catalog.regnamespace
                 AND bp.proname = p.proname
           ) AS shadows_pg_catalog
    FROM pg_catalog.pg_proc p
    JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
    JOIN pg_catalog.pg_language l ON l.oid = p.prolang
    JOIN pg_catalog.pg_type rt ON rt.oid = p.prorettype
    JOIN pg_catalog.pg_namespace rn ON rn.oid = rt.typnamespace
    WHERE p.pronamespace = (SELECT oid FROM target) OR p.oid IN (SELECT tgfoid FROM scoped_triggers)
    """,
) {
    CatalogFunction(
        oid = it.getLong("oid"),
        namespaceOid = it.getLong("pronamespace"),
        schema = it.getString("nspname"),
        name = it.getString("proname"),
        argumentTypeOids = it.oids("argument_types"),
        identityArguments = it.getString("identity_arguments"),
        arguments = it.getString("arguments"),
        returnTypeOid = it.getLong("prorettype"),
        returnTypeSchema = it.getString("return_type_schema"),
        returnTypeName = it.getString("return_type_name"),
        returnsSet = it.getBoolean("proretset"),
        result = it.getString("result"),
        languageOid = it.getLong("prolang"),
        language = it.getString("lanname"),
        kind = it.getString("prokind"),
        parallel = it.getString("proparallel"),
        securityDefiner = it.getBoolean("prosecdef"),
        leakProof = it.getBoolean("proleakproof"),
        strict = it.getBoolean("proisstrict"),
        volatility = it.getString("provolatile"),
        ownerOid = it.getLong("proowner"),
        config = it.strings("proconfig"),
        sqlBody = it.getString("sql_body"),
        sourceSha256 = it.getString("source_sha256"),
        shadowsPgCatalog = it.getBoolean("shadows_pg_catalog"),
    )
}.associateBy { it.oid }

private fun CatalogReader.readIncomingForeignKeys(): List<CatalogIncomingForeignKey> = query(
    """
    WITH target AS (SELECT ?::pg_catalog.oid AS oid)
    SELECT k.oid, k.conname, k.connamespace, kn.nspname AS constraint_schema,
           k.conrelid, cn.nspname AS source_schema, c.relname AS source_table,
           k.confrelid, tn.nspname AS target_schema, t.relname AS target_table,
           k.convalidated
    FROM pg_catalog.pg_constraint k
    JOIN pg_catalog.pg_namespace kn ON kn.oid = k.connamespace
    JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
    JOIN pg_catalog.pg_namespace cn ON cn.oid = c.relnamespace
    JOIN pg_catalog.pg_class t ON t.oid = k.confrelid
    JOIN pg_catalog.pg_namespace tn ON tn.oid = t.relnamespace
    JOIN target ON (c.relnamespace = target.oid OR t.relnamespace = target.oid)
    WHERE k.contype = 'f'
    ORDER BY k.oid
    """,
) {
    CatalogIncomingForeignKey(
        oid = it.getLong("oid"),
        name = it.getString("conname"),
        constraintNamespaceOid = it.getLong("connamespace"),
        constraintSchema = it.getString("constraint_schema"),
        sourceRelationOid = it.getLong("conrelid"),
        sourceSchema = it.getString("source_schema"),
        sourceTable = it.getString("source_table"),
        referencedRelationOid = it.getLong("confrelid"),
        referencedSchema = it.getString("target_schema"),
        referencedTable = it.getString("target_table"),
        validated = it.getBoolean("convalidated"),
    )
}

private fun CatalogReader.readRules(): List<CatalogRule> = query(
    """
    SELECT r.oid, r.rulename, r.ev_class, c.relname,
           r.ev_type::pg_catalog.text AS ev_type,
           r.ev_enabled::pg_catalog.text AS ev_enabled,
           r.is_instead
    FROM pg_catalog.pg_rewrite r
    JOIN pg_catalog.pg_class c ON c.oid = r.ev_class
    WHERE c.relnamespace = ?::pg_catalog.oid
    ORDER BY r.ev_class, r.rulename, r.oid
    """,
) {
    CatalogRule(
        oid = it.getLong("oid"),
        name = it.getString("rulename"),
        relationOid = it.getLong("ev_class"),
        relationName = it.getString("relname"),
        eventType = it.getString("ev_type"),
        enabled = it.getString("ev_enabled"),
        instead = it.getBoolean("is_instead"),
    )
}

private fun CatalogReader.readSequenceDependencies(): List<CatalogSequenceDependency> = query(
    """
    WITH target AS (SELECT ?::pg_catalog.oid AS oid)
    SELECT d.objid AS sequence_oid, s.relname AS sequence_name,
           d.refobjid AS table_oid, tn.nspname AS table_schema, t.relname AS table_name,
           d.refobjsubid AS column_number, a.attname AS column_name,
           d.deptype::pg_catalog.text AS dependency_type
    FROM pg_catalog.pg_depend d
    JOIN pg_catalog.pg_class s ON s.oid = d.objid AND s.relkind = 'S'
    JOIN pg_catalog.pg_class t ON t.oid = d.refobjid
    JOIN pg_catalog.pg_namespace tn ON tn.oid = t.relnamespace
    LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid
    JOIN target ON (s.relnamespace = target.oid OR t.relnamespace = target.oid)
    WHERE d.classid = 'pg_catalog.pg_class'::pg_catalog.regclass
      AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
      AND d.deptype IN ('a', 'i')
    ORDER BY d.objid, d.refobjid, d.refobjsubid
    """,
) {
    CatalogSequenceDependency(
        sequenceOid = it.getLong("sequence_oid"),
        sequenceName = it.getString("sequence_name"),
        tableOid = it.getLong("table_oid"),
        tableSchema = it.getString("table_schema"),
        tableName = it.getString("table_name"),
        columnNumber = it.getInt("column_number"),
        columnName = it.getString("column_name"),
        dependencyType = it.getString("dependency_type"),
    )
}

private fun CatalogReader.readObjectDependencies(): List<CatalogObjectDependency> = query(
    """
    WITH target AS (SELECT ?::pg_catalog.oid AS oid),
    scoped_objects AS (
        SELECT 'pg_class'::pg_catalog.text AS object_class, c.oid AS object_oid, c.oid AS relation_oid,
               'pg_catalog.pg_class'::pg_catalog.regclass AS dep_classid
        FROM pg_catalog.pg_class c, target
        WHERE c.relnamespace = target.oid AND c.relkind <> 'i'
        UNION ALL
        SELECT 'pg_attrdef'::pg_catalog.text, ad.oid, ad.adrelid,
               'pg_catalog.pg_attrdef'::pg_catalog.regclass
        FROM pg_catalog.pg_attrdef ad
        JOIN pg_catalog.pg_class c ON c.oid = ad.adrelid, target
        WHERE c.relnamespace = target.oid
        UNION ALL
        SELECT 'pg_constraint'::pg_catalog.text, k.oid, k.conrelid,
               'pg_catalog.pg_constraint'::pg_catalog.regclass
        FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid, target
        WHERE c.relnamespace = target.oid
        UNION ALL
        SELECT 'pg_index'::pg_catalog.text, x.indexrelid, x.indrelid,
               'pg_catalog.pg_class'::pg_catalog.regclass
        FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class c ON c.oid = x.indrelid, target
        WHERE c.relnamespace = target.oid
    )
    SELECT s.object_class,
           s.object_oid,
           s.relation_oid,
           CASE d.refclassid
               WHEN 'pg_catalog.pg_class'::pg_catalog.regclass THEN 'pg_class'
               WHEN 'pg_catalog.pg_proc'::pg_catalog.regclass THEN 'pg_proc'
               WHEN 'pg_catalog.pg_type'::pg_catalog.regclass THEN 'pg_type'
               WHEN 'pg_catalog.pg_constraint'::pg_catalog.regclass THEN 'pg_constraint'
               WHEN 'pg_catalog.pg_namespace'::pg_catalog.regclass THEN 'pg_namespace'
               WHEN 'pg_catalog.pg_operator'::pg_catalog.regclass THEN 'pg_operator'
               WHEN 'pg_catalog.pg_collation'::pg_catalog.regclass THEN 'pg_collation'
               WHEN 'pg_catalog.pg_opclass'::pg_catalog.regclass THEN 'pg_opclass'
               WHEN 'pg_catalog.pg_opfamily'::pg_catalog.regclass THEN 'pg_opfamily'
               WHEN 'pg_catalog.pg_conversion'::pg_catalog.regclass THEN 'pg_conversion'
               WHEN 'pg_catalog.pg_ts_config'::pg_catalog.regclass THEN 'pg_ts_config'
               WHEN 'pg_catalog.pg_ts_dict'::pg_catalog.regclass THEN 'pg_ts_dict'
               WHEN 'pg_catalog.pg_ts_parser'::pg_catalog.regclass THEN 'pg_ts_parser'
               WHEN 'pg_catalog.pg_ts_template'::pg_catalog.regclass THEN 'pg_ts_template'
               WHEN 'pg_catalog.pg_extension'::pg_catalog.regclass THEN 'pg_extension'
               WHEN 'pg_catalog.pg_language'::pg_catalog.regclass THEN 'pg_language'
               ELSE d.refclassid::pg_catalog.regclass::pg_catalog.text
           END AS ref_class,
           d.refobjid,
           d.refobjsubid,
           d.deptype::pg_catalog.text AS dependency_type,
           rn.nspname AS ref_namespace,
           COALESCE(
               rc.relname, rp.proname, rt.typname, rk.conname, rop.oprname, rco.collname,
               roc.opcname, rof.opfname, rcv.conname, rtc.cfgname, rtd.dictname, rtp.prsname,
               rtt.tmplname, rex.extname, rlg.lanname, rns.nspname
           ) AS ref_name,
           COALESCE(rt.typrelid, 0::pg_catalog.oid) AS ref_type_relid,
           COALESCE(ret.typrelid, 0::pg_catalog.oid) AS ref_type_elem_relid,
           COALESCE(rk.conrelid, 0::pg_catalog.oid) AS ref_constraint_relid
    FROM scoped_objects s
    JOIN pg_catalog.pg_depend d
      ON d.classid = s.dep_classid
     AND d.objid = s.object_oid
    CROSS JOIN target
    LEFT JOIN pg_catalog.pg_class rc ON d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass AND rc.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_proc rp ON d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass AND rp.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_type rt ON d.refclassid = 'pg_catalog.pg_type'::pg_catalog.regclass AND rt.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_type ret ON rt.typelem <> 0::pg_catalog.oid AND ret.oid = rt.typelem
    LEFT JOIN pg_catalog.pg_constraint rk ON d.refclassid = 'pg_catalog.pg_constraint'::pg_catalog.regclass AND rk.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_operator rop ON d.refclassid = 'pg_catalog.pg_operator'::pg_catalog.regclass AND rop.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_collation rco ON d.refclassid = 'pg_catalog.pg_collation'::pg_catalog.regclass AND rco.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_opclass roc ON d.refclassid = 'pg_catalog.pg_opclass'::pg_catalog.regclass AND roc.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_opfamily rof ON d.refclassid = 'pg_catalog.pg_opfamily'::pg_catalog.regclass AND rof.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_conversion rcv ON d.refclassid = 'pg_catalog.pg_conversion'::pg_catalog.regclass AND rcv.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_ts_config rtc ON d.refclassid = 'pg_catalog.pg_ts_config'::pg_catalog.regclass AND rtc.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_ts_dict rtd ON d.refclassid = 'pg_catalog.pg_ts_dict'::pg_catalog.regclass AND rtd.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_ts_parser rtp ON d.refclassid = 'pg_catalog.pg_ts_parser'::pg_catalog.regclass AND rtp.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_ts_template rtt ON d.refclassid = 'pg_catalog.pg_ts_template'::pg_catalog.regclass AND rtt.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_extension rex ON d.refclassid = 'pg_catalog.pg_extension'::pg_catalog.regclass AND rex.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_language rlg ON d.refclassid = 'pg_catalog.pg_language'::pg_catalog.regclass AND rlg.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_namespace rns ON d.refclassid = 'pg_catalog.pg_namespace'::pg_catalog.regclass AND rns.oid = d.refobjid
    LEFT JOIN pg_catalog.pg_namespace rn ON rn.oid = COALESCE(
        rc.relnamespace, rp.pronamespace, rt.typnamespace, rk.connamespace, rop.oprnamespace,
        rco.collnamespace, roc.opcnamespace, rof.opfnamespace, rcv.connamespace,
        rtc.cfgnamespace, rtd.dictnamespace, rtp.prsnamespace, rtt.tmplnamespace
    )
    WHERE d.deptype IN ('n', 'a', 'i', 'e')
      AND NOT (d.refclassid = 'pg_catalog.pg_namespace'::pg_catalog.regclass AND d.refobjid = target.oid)
      AND NOT (
          d.refclassid = 'pg_catalog.pg_am'::pg_catalog.regclass
          AND EXISTS (
              SELECT 1
              FROM pg_catalog.pg_am ram
              WHERE ram.oid = d.refobjid
                AND ram.amname IN ('heap', 'btree', 'hash', 'gist', 'gin', 'spgist', 'brin')
          )
      )
      AND (rn.nspname IS NULL OR rn.nspname <> 'pg_catalog')
    ORDER BY s.relation_oid, s.object_oid, d.refclassid, d.refobjid
    """,
) {
    CatalogObjectDependency(
        objectClass = it.getString("object_class"),
        objectOid = it.getLong("object_oid"),
        relationOid = it.getLong("relation_oid"),
        refClass = it.getString("ref_class"),
        refOid = it.getLong("refobjid"),
        refSubId = it.getInt("refobjsubid"),
        dependencyType = it.getString("dependency_type"),
        refNamespace = it.getString("ref_namespace"),
        refName = it.getString("ref_name"),
        refTypeRelId = it.getLong("ref_type_relid"),
        refTypeElementRelId = it.getLong("ref_type_elem_relid"),
        refConstraintRelId = it.getLong("ref_constraint_relid"),
    )
}

private fun CatalogReader.readTypes(): List<CatalogType> = query(
    """
    SELECT t.oid,
           t.typname,
           t.typtype::pg_catalog.text AS typ_type,
           t.typrelid,
           c.relkind::pg_catalog.text AS rel_kind,
           t.typelem,
           COALESCE(et.typrelid, 0::pg_catalog.oid) AS elem_relid,
           ec.relkind::pg_catalog.text AS elem_rel_kind,
           (et.oid IS NOT NULL AND et.typarray = t.oid) AS is_array_companion
    FROM pg_catalog.pg_type t
    LEFT JOIN pg_catalog.pg_class c ON t.typrelid <> 0::pg_catalog.oid AND c.oid = t.typrelid
    LEFT JOIN pg_catalog.pg_type et ON t.typelem <> 0::pg_catalog.oid AND et.oid = t.typelem
    LEFT JOIN pg_catalog.pg_class ec ON et.typrelid <> 0::pg_catalog.oid AND ec.oid = et.typrelid
    WHERE t.typnamespace = ?::pg_catalog.oid
    ORDER BY t.typname, t.oid
    """,
) {
    CatalogType(
        oid = it.getLong("oid"),
        name = it.getString("typname"),
        type = it.getString("typ_type"),
        relationOid = it.getLong("typrelid"),
        relationKind = it.getString("rel_kind"),
        elementTypeOid = it.getLong("typelem"),
        elementRelationOid = it.getLong("elem_relid"),
        elementRelationKind = it.getString("elem_rel_kind"),
        isArrayCompanion = it.getBoolean("is_array_companion"),
    )
}

private fun CatalogReader.readStandaloneSchemaObjects(): List<CatalogStandaloneObject> = query(
    """
    WITH target AS (SELECT ?::pg_catalog.oid AS oid)
    SELECT 'operator'::pg_catalog.text AS obj_class, o.oid, o.oprname::pg_catalog.text AS obj_name
    FROM pg_catalog.pg_operator o, target WHERE o.oprnamespace = target.oid
    UNION ALL
    SELECT 'collation', co.oid, co.collname::pg_catalog.text
    FROM pg_catalog.pg_collation co, target WHERE co.collnamespace = target.oid
    UNION ALL
    SELECT 'opclass', oc.oid, oc.opcname::pg_catalog.text
    FROM pg_catalog.pg_opclass oc, target WHERE oc.opcnamespace = target.oid
    UNION ALL
    SELECT 'opfamily', ofm.oid, ofm.opfname::pg_catalog.text
    FROM pg_catalog.pg_opfamily ofm, target WHERE ofm.opfnamespace = target.oid
    UNION ALL
    SELECT 'conversion', cv.oid, cv.conname::pg_catalog.text
    FROM pg_catalog.pg_conversion cv, target WHERE cv.connamespace = target.oid
    UNION ALL
    SELECT 'statistic_ext', st.oid, st.stxname::pg_catalog.text
    FROM pg_catalog.pg_statistic_ext st, target WHERE st.stxnamespace = target.oid
    UNION ALL
    SELECT 'ts_config', tc.oid, tc.cfgname::pg_catalog.text
    FROM pg_catalog.pg_ts_config tc, target WHERE tc.cfgnamespace = target.oid
    UNION ALL
    SELECT 'ts_dict', td.oid, td.dictname::pg_catalog.text
    FROM pg_catalog.pg_ts_dict td, target WHERE td.dictnamespace = target.oid
    UNION ALL
    SELECT 'ts_parser', tp.oid, tp.prsname::pg_catalog.text
    FROM pg_catalog.pg_ts_parser tp, target WHERE tp.prsnamespace = target.oid
    UNION ALL
    SELECT 'ts_template', tt.oid, tt.tmplname::pg_catalog.text
    FROM pg_catalog.pg_ts_template tt, target WHERE tt.tmplnamespace = target.oid
    ORDER BY obj_class, obj_name, oid
    """,
) {
    CatalogStandaloneObject(
        objectClass = it.getString("obj_class"),
        oid = it.getLong("oid"),
        name = it.getString("obj_name"),
    )
}

private fun CatalogReader.readViewDefinitions(): Map<Long, String> = query(
    """
    SELECT c.oid, pg_catalog.pg_get_viewdef(c.oid, false)
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
      AND c.relkind OPERATOR(pg_catalog.=) 'v'
    """,
) { it.getLong(1) to it.getString(2) }.toMap()

// Keep the two deparses separate by OID. Which CHECK references local objects belongs to the contract;
// never infer it from a string, remove qualifiers, or accept either rendering interchangeably.
private fun CatalogReader.readSchemaCheckDefinitions(): Map<Long, String> = query(
    """
    SELECT k.oid, pg_catalog.pg_get_constraintdef(k.oid, false)
    FROM pg_catalog.pg_constraint k
    JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) k.conrelid
    WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
      AND k.contype OPERATOR(pg_catalog.=) 'c'
    """,
) { it.getLong(1) to it.getString(2) }.toMap()

private fun CatalogReader.readPolicies(): List<CatalogPolicy> = query(
    """
    SELECT p.oid, p.polrelid, p.polname, p.polcmd, p.polpermissive, p.polroles,
           pg_catalog.pg_get_expr(p.polqual, p.polrelid, false) AS using_expr,
           pg_catalog.pg_get_expr(p.polwithcheck, p.polrelid, false) AS check_expr
    FROM pg_catalog.pg_policy p
    JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) p.polrelid
    WHERE c.relnamespace OPERATOR(pg_catalog.=) ?::pg_catalog.oid
    """,
) {
    CatalogPolicy(
        oid = it.getLong("oid"),
        relationOid = it.getLong("polrelid"),
        name = it.getString("polname"),
        command = it.getString("polcmd"),
        permissive = it.getBoolean("polpermissive"),
        roleOids = it.oids("polroles"),
        usingExpression = it.getString("using_expr"),
        checkExpression = it.getString("check_expr"),
    )
}
