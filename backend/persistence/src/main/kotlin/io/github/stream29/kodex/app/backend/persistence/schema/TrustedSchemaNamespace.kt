package io.github.stream29.kodex.app.backend.persistence.schema

import java.sql.Connection

/**
 * Checks whether ([namespaceOid], [schema]) identifies a trusted application namespace before
 * switching `search_path` to target-first order (for `CatalogProjection.readCatalogProjection`
 * and `withTrustedSchemaSearchPath`).
 *
 * Rules strictly mirror `cloud-v29-isolation.sql` (L5-L21) and design ruling `public-9835-216.txt`
 * (L45-L74):
 * 1. The target namespace must exist with matching OID and name; blank names, `pg_*`, and
 *    `information_schema` are rejected.
 * 2. `PUBLIC` must not hold `CREATE` on the target namespace.
 * 3. Every direct `CREATE` grantee in `nspacl` (falling back to `acldefault('n', nspowner)` when
 *    `nspacl` is null) must exist in `pg_roles` and be either a superuser or satisfy
 *    `pg_has_role(grantee, nspowner, 'USAGE')`. The current connection role is never treated as
 *    the grantee being authorized.
 *
 * All catalog relations, functions, casts, and operators are explicitly `pg_catalog`-qualified so
 * the predicate does not depend on the caller's `search_path`. Re-verifying the effective namespace
 * OID after switching `search_path` remains the caller's responsibility
 * (`withTrustedSchemaSearchPath`).
 */
internal fun Connection.isTrustedSchemaNamespace(
    namespaceOid: Long,
    schema: String,
): Boolean {
    if (namespaceOid <= 0L) return false
    if (schema.isBlank() || schema.startsWith("pg_") || schema == "information_schema") return false

    return prepareStatement(TrustedSchemaNamespaceQuery).use { statement ->
        statement.setLong(1, namespaceOid)
        statement.setString(2, schema)
        statement.executeQuery().use { rows ->
            rows.next() && rows.getBoolean(1) && !rows.next()
        }
    }
}

private val TrustedSchemaNamespaceQuery: String = """
    SELECT NOT pg_catalog.has_schema_privilege('public', n.oid, 'CREATE')
           AND NOT EXISTS (
               SELECT 1
               FROM pg_catalog.aclexplode(
                   COALESCE(n.nspacl, pg_catalog.acldefault('n'::pg_catalog."char", n.nspowner))
               ) AS a
               LEFT JOIN pg_catalog.pg_roles AS r
                 ON r.oid OPERATOR(pg_catalog.=) a.grantee
               WHERE a.privilege_type OPERATOR(pg_catalog.=) 'CREATE'
                 AND (
                     a.grantee OPERATOR(pg_catalog.=) 0::pg_catalog.oid
                     OR r.oid IS NULL
                     OR (
                         NOT r.rolsuper
                         AND NOT pg_catalog.pg_has_role(r.oid, n.nspowner, 'USAGE')
                     )
                 )
           ) AS trusted
    FROM pg_catalog.pg_namespace AS n
    WHERE n.oid OPERATOR(pg_catalog.=) ?::pg_catalog.oid
      AND n.nspname::pg_catalog.text OPERATOR(pg_catalog.=) ?
      AND pg_catalog.btrim(n.nspname::pg_catalog.text) OPERATOR(pg_catalog.<>) ''
      AND pg_catalog.left(n.nspname::pg_catalog.text, 3) OPERATOR(pg_catalog.<>) 'pg_'
      AND n.nspname::pg_catalog.text OPERATOR(pg_catalog.<>) 'information_schema'
""".trimIndent()
