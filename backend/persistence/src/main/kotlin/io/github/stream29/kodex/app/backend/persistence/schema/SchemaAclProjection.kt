package io.github.stream29.kodex.app.backend.persistence.schema

import java.sql.Array as SqlArray
import java.sql.Connection
import java.sql.ResultSet

internal const val DefaultReadOnlyRoleName: String = "kodex_sql_ro"
internal const val PublicGranteeOid: Long = 0L

private const val MaintainMinServerVersionNum: Int = 170_000
private const val RoleSetPrivilegeMinServerVersionNum: Int = 160_000
private const val CatalogSearchPath: String = "pg_catalog, pg_temp"

internal enum class SchemaPrivilege {
    USAGE,
    CREATE,
}

internal enum class TablePrivilege {
    SELECT,
    INSERT,
    UPDATE,
    DELETE,
    TRUNCATE,
    REFERENCES,
    TRIGGER,
    MAINTAIN,
}

internal enum class ColumnPrivilege {
    SELECT,
    INSERT,
    UPDATE,
    REFERENCES,
}

internal enum class SequencePrivilege {
    USAGE,
    SELECT,
    UPDATE,
}

internal enum class FunctionPrivilege {
    EXECUTE,
}

internal data class AclGrantEntry(
    val grantorOid: Long,
    val granteeOid: Long,
    val privilegeType: String,
    val isGrantable: Boolean,
) {
    val isPublic: Boolean
        get() = granteeOid == PublicGranteeOid
}

internal data class ColumnAclGrantEntry(
    val attnum: Short,
    val columnName: String,
    val grant: AclGrantEntry,
)

internal data class QualifiedTypeName(
    val schema: String,
    val name: String,
)

internal data class RoleProjection(
    val oid: Long,
    val name: String,
    val isSuperuser: Boolean,
    val inherits: Boolean,
    val canCreateRole: Boolean,
    val canCreateDb: Boolean,
    val canLogin: Boolean,
    val isReplication: Boolean,
    val bypassesRls: Boolean,
    val hasRoleMemberships: Boolean,
)

internal data class RoleMembershipPair(
    val memberOid: Long,
    val roleOid: Long,
)

internal data class SchemaObjectAcl(
    val namespaceOid: Long,
    val schemaName: String,
    val ownerOid: Long,
    val hasExplicitAcl: Boolean,
    val aclEntries: List<AclGrantEntry>,
)

internal data class RelationAcl(
    val oid: Long,
    val name: String,
    val kind: String,
    val ownerOid: Long,
    val hasExplicitAcl: Boolean,
    val aclEntries: List<AclGrantEntry>,
    val explicitColumnAclColumns: Set<String>,
    val columnAclEntries: List<ColumnAclGrantEntry>,
)

internal data class FunctionAcl(
    val oid: Long,
    val name: String,
    val identityArguments: String,
    val argumentTypes: List<QualifiedTypeName>,
    val argumentTypeNames: List<String>,
    val kind: String,
    val securityDefiner: Boolean,
    val ownerOid: Long,
    val hasExplicitAcl: Boolean,
    val aclEntries: List<AclGrantEntry>,
) {
    val regSignature: String
        get() = "$name(${argumentTypeNames.joinToString(",")})"
}

internal data class DefaultAclEntry(
    val oid: Long,
    val roleOid: Long,
    val namespaceOid: Long,
    val objectTypeCode: String,
    val aclEntries: List<AclGrantEntry>,
) {
    val isGlobal: Boolean
        get() = namespaceOid == 0L
}

internal data class EffectiveRelationPrivileges(
    val relationOid: Long,
    val relationName: String,
    val tablePrivileges: Set<TablePrivilege>,
    val anyColumnPrivileges: Set<ColumnPrivilege>,
    val columnPrivileges: Map<String, Set<ColumnPrivilege>>,
)

internal data class EffectiveRolePrivileges(
    val roleName: String,
    val roleOid: Long?,
    val isPublic: Boolean,
    val schemaPrivileges: Set<SchemaPrivilege>,
    val relationPrivileges: Map<Long, EffectiveRelationPrivileges>,
    val sequencePrivileges: Map<Long, Set<SequencePrivilege>>,
    val functionPrivileges: Map<Long, Set<FunctionPrivilege>>,
)

/**
 * Pure factual snapshot of raw PostgreSQL ACL entries and effective privileges for one schema.
 *
 * Reads catalog families in set-based queries under a locally scoped `pg_catalog, pg_temp`
 * `search_path` restored in `try/finally` with `addSuppressed`. Performs no DDL, GRANT, REVOKE,
 * or policy decisions. Call [reread] or [readSchemaAclProjection] after any privilege change
 * rather than reusing a pre-grant snapshot.
 */
internal data class SchemaAclProjection(
    val schema: SchemaObjectAcl,
    val serverVersionNum: Int,
    val supportsMaintainPrivilege: Boolean,
    val currentUserName: String,
    val currentUserOid: Long,
    val includeDefaultReaderIfPresent: Boolean,
    val requestedRoleNames: Set<String>,
    val missingRequestedRoles: Set<String>,
    val rolesByOid: Map<Long, RoleProjection>,
    val rolesByName: Map<String, RoleProjection>,
    val relationsByOid: Map<Long, RelationAcl>,
    val relationsByName: Map<String, RelationAcl>,
    val sequencesByName: Map<String, RelationAcl>,
    val functionsByOid: Map<Long, FunctionAcl>,
    val functionsBySignature: Map<String, List<FunctionAcl>>,
    val defaultAcls: List<DefaultAclEntry>,
    val aclGranteeOids: Set<Long>,
    val publicPrivileges: EffectiveRolePrivileges,
    val rolePrivilegesByOid: Map<Long, EffectiveRolePrivileges>,
    val roleUsageMemberships: Set<RoleMembershipPair>,
    val currentUserAdminMemberships: Set<Long>,
    val supportsRoleSetPrivilege: Boolean = serverVersionNum >= RoleSetPrivilegeMinServerVersionNum,
    val roleSetMemberships: Set<RoleMembershipPair> = emptySet(),
    val roleAdminMemberships: Set<RoleMembershipPair> = emptySet(),
    val roleMemberMemberships: Set<RoleMembershipPair> = emptySet(),
) {
    val currentUserRole: RoleProjection?
        get() = rolesByOid[currentUserOid]

    val defaultReaderRole: RoleProjection?
        get() = rolesByName[DefaultReadOnlyRoleName]

    val defaultReaderPrivileges: EffectiveRolePrivileges?
        get() = defaultReaderRole?.oid?.let(rolePrivilegesByOid::get)

    fun hasRoleUsage(memberOid: Long, targetRoleOid: Long): Boolean =
        RoleMembershipPair(memberOid, targetRoleOid) in roleUsageMemberships

    fun canSetRole(memberOid: Long, targetRoleOid: Long): Boolean =
        RoleMembershipPair(memberOid, targetRoleOid) in roleSetMemberships

    fun hasRoleAdmin(memberOid: Long, targetRoleOid: Long): Boolean =
        RoleMembershipPair(memberOid, targetRoleOid) in roleAdminMemberships

    fun isRoleMember(memberOid: Long, targetRoleOid: Long): Boolean =
        RoleMembershipPair(memberOid, targetRoleOid) in roleMemberMemberships

    fun setRoleTargetOidsFor(memberOid: Long): Set<Long> =
        roleSetMemberships.asSequence()
            .filter { it.memberOid == memberOid && it.roleOid != memberOid }
            .mapTo(linkedSetOf(), RoleMembershipPair::roleOid)

    fun adminTargetOidsFor(memberOid: Long): Set<Long> =
        roleAdminMemberships.asSequence()
            .filter { it.memberOid == memberOid && it.roleOid != memberOid }
            .mapTo(linkedSetOf(), RoleMembershipPair::roleOid)

    fun memberTargetOidsFor(memberOid: Long): Set<Long> =
        roleMemberMemberships.asSequence()
            .filter { it.memberOid == memberOid && it.roleOid != memberOid }
            .mapTo(linkedSetOf(), RoleMembershipPair::roleOid)

    fun hasCurrentUserAdminOn(roleOid: Long): Boolean =
        roleOid in currentUserAdminMemberships

    // Ownership is determined strictly via pg_has_role(member, owner, 'USAGE'), never current_user shortcuts.
    fun isSchemaOwner(roleOid: Long): Boolean =
        hasRoleUsage(roleOid, schema.ownerOid)

    fun isSchemaOwner(roleName: String): Boolean {
        val roleOid = rolesByName[roleName]?.oid ?: return false
        return isSchemaOwner(roleOid)
    }

    fun isRelationOwner(roleOid: Long, relationOid: Long): Boolean {
        val ownerOid = relationsByOid[relationOid]?.ownerOid ?: return false
        return hasRoleUsage(roleOid, ownerOid)
    }

    fun isRelationOwner(roleName: String, relationOid: Long): Boolean {
        val roleOid = rolesByName[roleName]?.oid ?: return false
        return isRelationOwner(roleOid, relationOid)
    }

    fun isSequenceOwner(roleOid: Long, sequenceOid: Long): Boolean {
        val seq = relationsByOid[sequenceOid] ?: return false
        if (seq.kind != "S") return false
        return hasRoleUsage(roleOid, seq.ownerOid)
    }

    fun isSequenceOwner(roleName: String, sequenceOid: Long): Boolean {
        val roleOid = rolesByName[roleName]?.oid ?: return false
        return isSequenceOwner(roleOid, sequenceOid)
    }

    fun isFunctionOwner(roleOid: Long, functionOid: Long): Boolean {
        val ownerOid = functionsByOid[functionOid]?.ownerOid ?: return false
        return hasRoleUsage(roleOid, ownerOid)
    }

    fun isFunctionOwner(roleName: String, functionOid: Long): Boolean {
        val roleOid = rolesByName[roleName]?.oid ?: return false
        return isFunctionOwner(roleOid, functionOid)
    }

    fun canCurrentUserAlterRole(roleName: String): Boolean {
        val current = currentUserRole ?: return false
        val target = rolesByName[roleName] ?: return false
        return current.isSuperuser || (current.canCreateRole && hasCurrentUserAdminOn(target.oid))
    }

    fun canCurrentUserManageObjects(
        relationOids: Collection<Long>,
        sequenceOids: Collection<Long>,
        functionOids: Collection<Long>,
    ): Boolean {
        val current = currentUserRole ?: return false
        if (current.isSuperuser) return true
        if (!isSchemaOwner(current.oid)) return false
        return relationOids.all { isRelationOwner(current.oid, it) } &&
            sequenceOids.all { isSequenceOwner(current.oid, it) } &&
            functionOids.all { isFunctionOwner(current.oid, it) }
    }

    fun effectivePrivilegesFor(roleName: String): EffectiveRolePrivileges? =
        rolesByName[roleName]?.oid?.let(rolePrivilegesByOid::get)

    fun reread(
        connection: Connection,
        extraRoleNames: Set<String> = emptySet(),
    ): SchemaAclProjection = readSchemaAclProjection(
        connection = connection,
        namespaceOid = schema.namespaceOid,
        schema = schema.schemaName,
        requestedRoles = requestedRoleNames + extraRoleNames,
        includeDefaultReaderIfPresent = includeDefaultReaderIfPresent,
    )
}

internal fun readSchemaAclProjection(
    connection: Connection,
    targetSchema: String,
    requestedRoles: Set<String> = emptySet(),
    includeDefaultReaderIfPresent: Boolean = true,
): SchemaAclProjection {
    requireValidIdentifier(targetSchema, "Target schema")
    val normalizedRoles = normalizeRequestedRoles(requestedRoles)
    return withCatalogSearchPath(connection) {
        val (namespaceOid, resolvedSchemaName) = resolveNamespace(connection, targetSchema)
        readSchemaAclProjectionInScopedPath(
            connection = connection,
            namespaceOid = namespaceOid,
            schema = resolvedSchemaName,
            requestedRoles = normalizedRoles,
            includeDefaultReaderIfPresent = includeDefaultReaderIfPresent,
        )
    }
}

internal fun readSchemaAclProjection(
    connection: Connection,
    namespaceOid: Long,
    schema: String,
    requestedRoles: Set<String> = emptySet(),
    includeDefaultReaderIfPresent: Boolean = true,
): SchemaAclProjection {
    requireValidIdentifier(schema, "Target schema")
    val normalizedRoles = normalizeRequestedRoles(requestedRoles)
    return withCatalogSearchPath(connection) {
        readSchemaAclProjectionInScopedPath(
            connection = connection,
            namespaceOid = namespaceOid,
            schema = schema,
            requestedRoles = normalizedRoles,
            includeDefaultReaderIfPresent = includeDefaultReaderIfPresent,
        )
    }
}

private fun requireValidIdentifier(value: String, label: String) {
    require(value.isNotBlank()) { "$label must not be blank." }
    require('\u0000' !in value) { "$label must not contain NUL bytes." }
}

private fun normalizeRequestedRoles(requestedRoles: Set<String>): Set<String> = buildSet {
    for (role in requestedRoles) {
        requireValidIdentifier(role, "Role name")
        add(role)
    }
}

internal fun <T> withCatalogSearchPath(
    connection: Connection,
    block: () -> T,
): T {
    check(!connection.autoCommit) {
        "Schema ACL projection requires an active transaction (autoCommit = false) to safely scope search_path."
    }
    val previousSearchPath = connection.createStatement().use { stmt ->
        stmt.executeQuery("SELECT pg_catalog.current_setting('search_path')").use { rs ->
            check(rs.next()) { "Unable to read current PostgreSQL search_path." }
            rs.getString(1)
        }
    }
    connection.prepareStatement("SELECT pg_catalog.set_config('search_path', ?, true)").use { stmt ->
        stmt.setString(1, CatalogSearchPath)
        stmt.execute()
    }
    var primaryFailure: Throwable? = null
    return try {
        block()
    } catch (error: Throwable) {
        primaryFailure = error
        throw error
    } finally {
        try {
            connection.prepareStatement("SELECT pg_catalog.set_config('search_path', ?, true)").use { stmt ->
                stmt.setString(1, previousSearchPath)
                stmt.execute()
            }
        } catch (restoreError: Throwable) {
            val failure = primaryFailure
            if (failure != null) {
                failure.addSuppressed(restoreError)
            } else {
                throw restoreError
            }
        }
    }
}

private inline fun <T> Connection.withTextArray(
    values: Collection<String>,
    block: (SqlArray) -> T,
): T {
    val array = createArrayOf("text", values.toTypedArray())
    var primaryFailure: Throwable? = null
    return try {
        block(array)
    } catch (error: Throwable) {
        primaryFailure = error
        throw error
    } finally {
        try {
            array.free()
        } catch (freeError: Throwable) {
            val failure = primaryFailure
            if (failure != null) {
                failure.addSuppressed(freeError)
            } else {
                throw freeError
            }
        }
    }
}

private inline fun <T> Connection.withOidArray(
    values: Collection<Long>,
    block: (SqlArray) -> T,
): T = withTextArray(values.map(Long::toString), block)

private fun resolveNamespace(connection: Connection, targetSchema: String): Pair<Long, String> =
    connection.prepareStatement(
        "SELECT oid, nspname FROM pg_catalog.pg_namespace WHERE nspname = ?",
    ).use { stmt ->
        stmt.setString(1, targetSchema)
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "PostgreSQL schema '$targetSchema' does not exist." }
            rs.getLong(1) to rs.getString(2)
        }
    }

private data class HeaderState(
    val serverVersionNum: Int,
    val currentUserName: String,
    val currentUserOid: Long,
    val namespaceOid: Long,
    val schemaName: String,
    val schemaOwnerOid: Long,
    val schemaHasExplicitAcl: Boolean,
)

private data class RelationHeader(
    val oid: Long,
    val name: String,
    val kind: String,
    val ownerOid: Long,
    val hasExplicitAcl: Boolean,
)

private data class FunctionHeader(
    val oid: Long,
    val name: String,
    val identityArguments: String,
    val kind: String,
    val securityDefiner: Boolean,
    val ownerOid: Long,
    val hasExplicitAcl: Boolean,
)

private data class DefaultAclHeader(
    val oid: Long,
    val roleOid: Long,
    val namespaceOid: Long,
    val objectTypeCode: String,
)

private data class RelationPrivilegeKey(
    val roleOid: Long,
    val relationOid: Long,
)

private fun readSchemaAclProjectionInScopedPath(
    connection: Connection,
    namespaceOid: Long,
    schema: String,
    requestedRoles: Set<String>,
    includeDefaultReaderIfPresent: Boolean,
): SchemaAclProjection {
    val header = readHeaderState(connection, namespaceOid, schema)
    val supportsMaintain = header.serverVersionNum >= MaintainMinServerVersionNum
    val supportsRoleSet = header.serverVersionNum >= RoleSetPrivilegeMinServerVersionNum
    val schemaAclEntries = readSchemaAclEntries(connection, namespaceOid)
    val schemaObjectAcl = SchemaObjectAcl(
        namespaceOid = header.namespaceOid,
        schemaName = header.schemaName,
        ownerOid = header.schemaOwnerOid,
        hasExplicitAcl = header.schemaHasExplicitAcl,
        aclEntries = schemaAclEntries,
    )

    val relations = readRelations(connection, namespaceOid)
    val functions = readFunctions(connection, namespaceOid)
    val defaultAcls = readDefaultAcls(connection, namespaceOid)

    val aclGranteeOids = collectNonPublicGranteeOids(schemaAclEntries, relations, functions)
    val defaultAclGranteeOids = collectDefaultAclNonPublicGranteeOids(defaultAcls)
    val candidateRoleNames = buildSet {
        addAll(requestedRoles)
        if (includeDefaultReaderIfPresent) add(DefaultReadOnlyRoleName)
        add(header.currentUserName)
    }
    val candidateRoleOids = buildSet {
        add(header.currentUserOid)
        add(header.schemaOwnerOid)
        for (rel in relations) {
            add(rel.ownerOid)
            for (entry in rel.aclEntries) {
                if (!entry.isPublic) add(entry.granteeOid)
                if (entry.grantorOid != PublicGranteeOid) add(entry.grantorOid)
            }
            for (colEntry in rel.columnAclEntries) {
                if (!colEntry.grant.isPublic) add(colEntry.grant.granteeOid)
                if (colEntry.grant.grantorOid != PublicGranteeOid) add(colEntry.grant.grantorOid)
            }
        }
        for (fn in functions) {
            add(fn.ownerOid)
            for (entry in fn.aclEntries) {
                if (!entry.isPublic) add(entry.granteeOid)
                if (entry.grantorOid != PublicGranteeOid) add(entry.grantorOid)
            }
        }
        for (entry in schemaAclEntries) {
            if (!entry.isPublic) add(entry.granteeOid)
            if (entry.grantorOid != PublicGranteeOid) add(entry.grantorOid)
        }
        for (def in defaultAcls) {
            add(def.roleOid)
            for (entry in def.aclEntries) {
                if (!entry.isPublic) add(entry.granteeOid)
                if (entry.grantorOid != PublicGranteeOid) add(entry.grantorOid)
            }
        }
    }

    val initialRolesByOid = readRoles(connection, candidateRoleOids, candidateRoleNames)
    val initialRolesByName = initialRolesByOid.values.associateBy { it.name }

    val initialProbeRoleOids = buildSet {
        add(header.currentUserOid)
        for (roleName in requestedRoles) {
            initialRolesByName[roleName]?.let { add(it.oid) }
        }
        if (includeDefaultReaderIfPresent) {
            initialRolesByName[DefaultReadOnlyRoleName]?.let { add(it.oid) }
        }
        for (granteeOid in aclGranteeOids) {
            if (granteeOid in initialRolesByOid) add(granteeOid)
        }
        for (granteeOid in defaultAclGranteeOids) {
            if (granteeOid in initialRolesByOid) add(granteeOid)
        }
        // Include relation/function default-ACL creators and SECURITY DEFINER function owners so ownership
        // and split-role escalation verification can evaluate their USAGE and effective privileges.
        for (def in defaultAcls) {
            if ((def.objectTypeCode == "r" || def.objectTypeCode == "f") && def.roleOid in initialRolesByOid) {
                add(def.roleOid)
            }
        }
        for (fn in functions) {
            if (fn.securityDefiner && fn.ownerOid in initialRolesByOid) add(fn.ownerOid)
        }
    }

    val discoveredMemberTargetOids = readNonSuperuserMemberTargetOids(connection, initialProbeRoleOids)
    val missingDiscoveredOids = discoveredMemberTargetOids - initialRolesByOid.keys
    val rolesByOid = if (missingDiscoveredOids.isEmpty()) {
        initialRolesByOid
    } else {
        initialRolesByOid + readRoles(connection, missingDiscoveredOids, emptySet())
    }
    val rolesByName = rolesByOid.values.associateBy { it.name }
    val missingRequestedRoles = requestedRoles.filterTo(linkedSetOf()) { it !in rolesByName }

    val probeRoleOids = buildSet {
        addAll(initialProbeRoleOids)
        for (targetOid in discoveredMemberTargetOids) {
            if (targetOid in rolesByOid) add(targetOid)
        }
    }
    val usageTargetRoleOids = buildSet {
        if (header.schemaOwnerOid in rolesByOid) add(header.schemaOwnerOid)
        for (rel in relations) {
            if (rel.ownerOid in rolesByOid) add(rel.ownerOid)
        }
        for (fn in functions) {
            if (fn.ownerOid in rolesByOid) add(fn.ownerOid)
        }
        for (def in defaultAcls) {
            if (def.roleOid in rolesByOid) add(def.roleOid)
        }
        // Include non-PUBLIC ACL & default-ACL grantee roles and all probed roles (including
        // transitive SET/MEMBER/ADMIN targets) so ownership, inheritance, and escalation paths
        // resolve accurately via pg_has_role(...).
        for (granteeOid in aclGranteeOids) {
            if (granteeOid in rolesByOid) add(granteeOid)
        }
        for (granteeOid in defaultAclGranteeOids) {
            if (granteeOid in rolesByOid) add(granteeOid)
        }
        addAll(probeRoleOids)
    }

    val roleMemberships = readRoleMemberships(
        connection = connection,
        memberOids = probeRoleOids,
        targetRoleOids = usageTargetRoleOids,
        supportsRoleSet = supportsRoleSet,
    )
    val currentUserAdminMemberships = readAdminMemberships(connection, header.currentUserOid, rolesByOid.keys)
    val publicPrivileges = readPublicEffectivePrivileges(connection, namespaceOid, supportsMaintain)
    val rolePrivilegesByOid = readNamedRolesEffectivePrivileges(
        connection = connection,
        namespaceOid = namespaceOid,
        probeRoles = probeRoleOids.mapNotNull(rolesByOid::get),
        supportsMaintain = supportsMaintain,
    )

    val relationsByOid = relations.associateBy { it.oid }
    val relationsByName = relations.associateBy { it.name }
    val sequencesByName = relations.filter { it.kind == "S" }.associateBy { it.name }
    val functionsByOid = functions.associateBy { it.oid }
    val functionsBySignature = functions.groupBy { it.regSignature }

    return SchemaAclProjection(
        schema = schemaObjectAcl,
        serverVersionNum = header.serverVersionNum,
        supportsMaintainPrivilege = supportsMaintain,
        currentUserName = header.currentUserName,
        currentUserOid = header.currentUserOid,
        includeDefaultReaderIfPresent = includeDefaultReaderIfPresent,
        requestedRoleNames = requestedRoles,
        missingRequestedRoles = missingRequestedRoles,
        rolesByOid = rolesByOid,
        rolesByName = rolesByName,
        relationsByOid = relationsByOid,
        relationsByName = relationsByName,
        sequencesByName = sequencesByName,
        functionsByOid = functionsByOid,
        functionsBySignature = functionsBySignature,
        defaultAcls = defaultAcls,
        aclGranteeOids = aclGranteeOids,
        publicPrivileges = publicPrivileges,
        rolePrivilegesByOid = rolePrivilegesByOid,
        roleUsageMemberships = roleMemberships.usage,
        currentUserAdminMemberships = currentUserAdminMemberships,
        supportsRoleSetPrivilege = supportsRoleSet,
        roleSetMemberships = roleMemberships.setRole,
        roleAdminMemberships = roleMemberships.admin,
        roleMemberMemberships = roleMemberships.member,
    )
}

private fun readHeaderState(
    connection: Connection,
    namespaceOid: Long,
    expectedSchema: String,
): HeaderState = connection.prepareStatement(
    """
    SELECT pg_catalog.current_setting('server_version_num')::int,
           current_user,
           cr.oid,
           n.oid,
           n.nspname,
           n.nspowner,
           n.nspacl IS NOT NULL
    FROM pg_catalog.pg_namespace n
    JOIN pg_catalog.pg_roles cr ON cr.rolname = current_user
    WHERE n.oid = ?
    """.trimIndent(),
).use { stmt ->
    stmt.setLong(1, namespaceOid)
    stmt.executeQuery().use { rs ->
        check(rs.next()) { "PostgreSQL namespace OID $namespaceOid does not exist." }
        val actualSchema = rs.getString(5)
        check(actualSchema == expectedSchema) {
            "PostgreSQL namespace OID $namespaceOid resolved to '$actualSchema', expected '$expectedSchema'."
        }
        HeaderState(
            serverVersionNum = rs.getInt(1),
            currentUserName = rs.getString(2),
            currentUserOid = rs.getLong(3),
            namespaceOid = rs.getLong(4),
            schemaName = actualSchema,
            schemaOwnerOid = rs.getLong(6),
            schemaHasExplicitAcl = rs.getBoolean(7),
        )
    }
}

private fun readSchemaAclEntries(connection: Connection, namespaceOid: Long): List<AclGrantEntry> =
    connection.prepareStatement(
        """
        SELECT a.grantor, a.grantee, a.privilege_type, a.is_grantable
        FROM pg_catalog.pg_namespace n
        CROSS JOIN LATERAL pg_catalog.aclexplode(
            COALESCE(n.nspacl, pg_catalog.acldefault('n'::"char", n.nspowner))
        ) AS a
        WHERE n.oid = ?
        ORDER BY a.grantee, a.privilege_type, a.grantor, a.is_grantable
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(decodeAclGrantEntry(rs, startIndex = 1))
                }
            }
        }
    }

private fun readRelations(connection: Connection, namespaceOid: Long): List<RelationAcl> {
    val headers = connection.prepareStatement(
        """
        SELECT c.oid,
               c.relname,
               c.relkind::text,
               c.relowner,
               c.relacl IS NOT NULL
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ?
          AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
        ORDER BY c.relname, c.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        RelationHeader(
                            oid = rs.getLong(1),
                            name = rs.getString(2),
                            kind = rs.getString(3),
                            ownerOid = rs.getLong(4),
                            hasExplicitAcl = rs.getBoolean(5),
                        ),
                    )
                }
            }
        }
    }

    val aclEntriesByRelOid = mutableMapOf<Long, MutableList<AclGrantEntry>>()
    connection.prepareStatement(
        """
        SELECT c.oid,
               a.grantor,
               a.grantee,
               a.privilege_type,
               a.is_grantable
        FROM pg_catalog.pg_class c
        CROSS JOIN LATERAL pg_catalog.aclexplode(
            COALESCE(
                c.relacl,
                pg_catalog.acldefault(
                    CASE WHEN c.relkind = 'S' THEN 's'::"char" ELSE 'r'::"char" END,
                    c.relowner
                )
            )
        ) AS a
        WHERE c.relnamespace = ?
          AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
        ORDER BY c.oid, a.grantee, a.privilege_type, a.grantor, a.is_grantable
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val relOid = rs.getLong(1)
                aclEntriesByRelOid.getOrPut(relOid) { mutableListOf() }
                    .add(decodeAclGrantEntry(rs, startIndex = 2))
            }
        }
    }

    val explicitColsByRelOid = mutableMapOf<Long, MutableSet<String>>()
    val colAclEntriesByRelOid = mutableMapOf<Long, MutableList<ColumnAclGrantEntry>>()
    connection.prepareStatement(
        """
        SELECT a.attrelid,
               a.attnum,
               a.attname,
               e.grantor,
               e.grantee,
               e.privilege_type,
               e.is_grantable
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        LEFT JOIN LATERAL pg_catalog.aclexplode(a.attacl) AS e ON TRUE
        WHERE c.relnamespace = ?
          AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
          AND a.attnum > 0
          AND NOT a.attisdropped
          AND a.attacl IS NOT NULL
          AND pg_catalog.cardinality(a.attacl) > 0
        ORDER BY a.attrelid, a.attnum, e.grantee, e.privilege_type, e.grantor, e.is_grantable
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val relOid = rs.getLong(1)
                val attnum = rs.getShort(2)
                val colName = rs.getString(3)
                explicitColsByRelOid.getOrPut(relOid) { linkedSetOf() }.add(colName)
                val privType = rs.getString(6)
                if (privType != null) {
                    colAclEntriesByRelOid.getOrPut(relOid) { mutableListOf() }.add(
                        ColumnAclGrantEntry(
                            attnum = attnum,
                            columnName = colName,
                            grant = AclGrantEntry(
                                grantorOid = rs.getLong(4),
                                granteeOid = rs.getLong(5),
                                privilegeType = privType,
                                isGrantable = rs.getBoolean(7),
                            ),
                        ),
                    )
                }
            }
        }
    }

    return headers.map { rel ->
        RelationAcl(
            oid = rel.oid,
            name = rel.name,
            kind = rel.kind,
            ownerOid = rel.ownerOid,
            hasExplicitAcl = rel.hasExplicitAcl,
            aclEntries = aclEntriesByRelOid[rel.oid]?.toList().orEmpty(),
            explicitColumnAclColumns = explicitColsByRelOid[rel.oid]?.toSet().orEmpty(),
            columnAclEntries = colAclEntriesByRelOid[rel.oid]?.toList().orEmpty(),
        )
    }
}

private fun readFunctions(connection: Connection, namespaceOid: Long): List<FunctionAcl> {
    val headers = connection.prepareStatement(
        """
        SELECT p.oid,
               p.proname,
               pg_catalog.pg_get_function_identity_arguments(p.oid),
               p.prokind::text,
               p.prosecdef,
               p.proowner,
               p.proacl IS NOT NULL
        FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = ?
        ORDER BY p.proname, p.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        FunctionHeader(
                            oid = rs.getLong(1),
                            name = rs.getString(2),
                            identityArguments = rs.getString(3),
                            kind = rs.getString(4),
                            securityDefiner = rs.getBoolean(5),
                            ownerOid = rs.getLong(6),
                            hasExplicitAcl = rs.getBoolean(7),
                        ),
                    )
                }
            }
        }
    }

    val argTypesByFnOid = mutableMapOf<Long, MutableList<QualifiedTypeName>>()
    val argTypeNamesByFnOid = mutableMapOf<Long, MutableList<String>>()
    connection.prepareStatement(
        """
        SELECT p.oid,
               tn.nspname,
               t.typname,
               pg_catalog.format_type(u.arg_oid, NULL)
        FROM pg_catalog.pg_proc p
        CROSS JOIN LATERAL pg_catalog.unnest(p.proargtypes::oid[]) WITH ORDINALITY AS u(arg_oid, ord)
        JOIN pg_catalog.pg_type t ON t.oid = u.arg_oid
        JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace
        WHERE p.pronamespace = ?
        ORDER BY p.oid, u.ord
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val fnOid = rs.getLong(1)
                argTypesByFnOid.getOrPut(fnOid) { mutableListOf() }.add(
                    QualifiedTypeName(schema = rs.getString(2), name = rs.getString(3)),
                )
                argTypeNamesByFnOid.getOrPut(fnOid) { mutableListOf() }.add(rs.getString(4))
            }
        }
    }

    val aclEntriesByFnOid = mutableMapOf<Long, MutableList<AclGrantEntry>>()
    connection.prepareStatement(
        """
        SELECT p.oid,
               a.grantor,
               a.grantee,
               a.privilege_type,
               a.is_grantable
        FROM pg_catalog.pg_proc p
        CROSS JOIN LATERAL pg_catalog.aclexplode(
            COALESCE(p.proacl, pg_catalog.acldefault('f'::"char", p.proowner))
        ) AS a
        WHERE p.pronamespace = ?
        ORDER BY p.oid, a.grantee, a.privilege_type, a.grantor, a.is_grantable
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val fnOid = rs.getLong(1)
                aclEntriesByFnOid.getOrPut(fnOid) { mutableListOf() }
                    .add(decodeAclGrantEntry(rs, startIndex = 2))
            }
        }
    }

    return headers.map { fn ->
        FunctionAcl(
            oid = fn.oid,
            name = fn.name,
            identityArguments = fn.identityArguments,
            argumentTypes = argTypesByFnOid[fn.oid]?.toList().orEmpty(),
            argumentTypeNames = argTypeNamesByFnOid[fn.oid]?.toList().orEmpty(),
            kind = fn.kind,
            securityDefiner = fn.securityDefiner,
            ownerOid = fn.ownerOid,
            hasExplicitAcl = fn.hasExplicitAcl,
            aclEntries = aclEntriesByFnOid[fn.oid]?.toList().orEmpty(),
        )
    }
}

private fun readDefaultAcls(connection: Connection, namespaceOid: Long): List<DefaultAclEntry> {
    val headers = linkedMapOf<Long, DefaultAclHeader>()
    val entriesByDefOid = mutableMapOf<Long, MutableList<AclGrantEntry>>()
    connection.prepareStatement(
        """
        SELECT d.oid,
               d.defaclrole,
               d.defaclnamespace,
               d.defaclobjtype::text,
               a.grantor,
               a.grantee,
               a.privilege_type,
               a.is_grantable
        FROM pg_catalog.pg_default_acl d
        LEFT JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) AS a ON TRUE
        WHERE d.defaclnamespace = 0 OR d.defaclnamespace = ?
        ORDER BY d.oid, a.grantee, a.privilege_type, a.grantor, a.is_grantable
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val oid = rs.getLong(1)
                headers.getOrPut(oid) {
                    DefaultAclHeader(
                        oid = oid,
                        roleOid = rs.getLong(2),
                        namespaceOid = rs.getLong(3),
                        objectTypeCode = rs.getString(4),
                    )
                }
                val privType = rs.getString(7)
                if (privType != null) {
                    entriesByDefOid.getOrPut(oid) { mutableListOf() }.add(
                        AclGrantEntry(
                            grantorOid = rs.getLong(5),
                            granteeOid = rs.getLong(6),
                            privilegeType = privType,
                            isGrantable = rs.getBoolean(8),
                        ),
                    )
                }
            }
        }
    }
    return headers.values.map { def ->
        DefaultAclEntry(
            oid = def.oid,
            roleOid = def.roleOid,
            namespaceOid = def.namespaceOid,
            objectTypeCode = def.objectTypeCode,
            aclEntries = entriesByDefOid[def.oid]?.toList().orEmpty(),
        )
    }
}

private fun collectNonPublicGranteeOids(
    schemaAclEntries: List<AclGrantEntry>,
    relations: List<RelationAcl>,
    functions: List<FunctionAcl>,
): Set<Long> = buildSet {
    for (entry in schemaAclEntries) {
        if (!entry.isPublic) add(entry.granteeOid)
    }
    for (rel in relations) {
        for (entry in rel.aclEntries) {
            if (!entry.isPublic) add(entry.granteeOid)
        }
        for (colEntry in rel.columnAclEntries) {
            if (!colEntry.grant.isPublic) add(colEntry.grant.granteeOid)
        }
    }
    for (fn in functions) {
        for (entry in fn.aclEntries) {
            if (!entry.isPublic) add(entry.granteeOid)
        }
    }
}

private fun collectDefaultAclNonPublicGranteeOids(defaultAcls: List<DefaultAclEntry>): Set<Long> = buildSet {
    for (def in defaultAcls) {
        for (entry in def.aclEntries) {
            if (!entry.isPublic) add(entry.granteeOid)
        }
    }
}

private fun readNonSuperuserMemberTargetOids(
    connection: Connection,
    memberOids: Set<Long>,
): Set<Long> {
    if (memberOids.isEmpty()) return emptySet()
    return connection.withOidArray(memberOids) { memberArray ->
        connection.prepareStatement(
            """
            SELECT DISTINCT t.oid
            FROM pg_catalog.pg_roles m
            CROSS JOIN pg_catalog.pg_roles t
            WHERE m.oid = ANY (?::text[]::oid[])
              AND NOT m.rolsuper
              AND t.oid <> m.oid
              AND (
                  pg_catalog.pg_has_role(m.oid, t.oid, 'MEMBER')
                  OR pg_catalog.pg_has_role(m.oid, t.oid, 'MEMBER WITH ADMIN OPTION')
              )
            ORDER BY t.oid
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, memberArray)
            stmt.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) {
                        add(rs.getLong(1))
                    }
                }
            }
        }
    }
}

private fun readRoles(
    connection: Connection,
    roleOids: Set<Long>,
    roleNames: Set<String>,
): Map<Long, RoleProjection> = connection.withOidArray(roleOids) { oidArray ->
    connection.withTextArray(roleNames) { nameArray ->
        connection.prepareStatement(
            """
            SELECT r.oid,
                   r.rolname,
                   r.rolsuper,
                   r.rolinherit,
                   r.rolcreaterole,
                   r.rolcreatedb,
                   r.rolcanlogin,
                   r.rolreplication,
                   r.rolbypassrls,
                   EXISTS (SELECT FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid)
            FROM pg_catalog.pg_roles r
            WHERE r.oid = ANY (?::text[]::oid[])
               OR r.rolname = ANY (?::text[])
            ORDER BY r.rolname, r.oid
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, oidArray)
            stmt.setArray(2, nameArray)
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val role = RoleProjection(
                            oid = rs.getLong(1),
                            name = rs.getString(2),
                            isSuperuser = rs.getBoolean(3),
                            inherits = rs.getBoolean(4),
                            canCreateRole = rs.getBoolean(5),
                            canCreateDb = rs.getBoolean(6),
                            canLogin = rs.getBoolean(7),
                            isReplication = rs.getBoolean(8),
                            bypassesRls = rs.getBoolean(9),
                            hasRoleMemberships = rs.getBoolean(10),
                        )
                        put(role.oid, role)
                    }
                }
            }
        }
    }
}

private data class RoleMembershipMatrix(
    val usage: Set<RoleMembershipPair>,
    val setRole: Set<RoleMembershipPair>,
    val admin: Set<RoleMembershipPair>,
    val member: Set<RoleMembershipPair>,
)

private fun readRoleMemberships(
    connection: Connection,
    memberOids: Set<Long>,
    targetRoleOids: Set<Long>,
    supportsRoleSet: Boolean,
): RoleMembershipMatrix {
    if (memberOids.isEmpty() || targetRoleOids.isEmpty()) {
        return RoleMembershipMatrix(emptySet(), emptySet(), emptySet(), emptySet())
    }
    val setPrivilegeExpr = if (supportsRoleSet) {
        "pg_catalog.pg_has_role(m.oid, t.oid, 'SET')"
    } else {
        "pg_catalog.pg_has_role(m.oid, t.oid, 'MEMBER')"
    }
    return connection.withOidArray(memberOids) { memberArray ->
        connection.withOidArray(targetRoleOids) { targetArray ->
            connection.prepareStatement(
                """
                SELECT m.oid,
                       t.oid,
                       pg_catalog.pg_has_role(m.oid, t.oid, 'USAGE'),
                       $setPrivilegeExpr,
                       pg_catalog.pg_has_role(m.oid, t.oid, 'MEMBER WITH ADMIN OPTION'),
                       pg_catalog.pg_has_role(m.oid, t.oid, 'MEMBER')
                FROM pg_catalog.pg_roles m
                CROSS JOIN pg_catalog.pg_roles t
                WHERE m.oid = ANY (?::text[]::oid[])
                  AND t.oid = ANY (?::text[]::oid[])
                  AND (
                      pg_catalog.pg_has_role(m.oid, t.oid, 'USAGE')
                      OR $setPrivilegeExpr
                      OR pg_catalog.pg_has_role(m.oid, t.oid, 'MEMBER WITH ADMIN OPTION')
                      OR pg_catalog.pg_has_role(m.oid, t.oid, 'MEMBER')
                  )
                """.trimIndent(),
            ).use { stmt ->
                stmt.setArray(1, memberArray)
                stmt.setArray(2, targetArray)
                stmt.executeQuery().use { rs ->
                    val usage = linkedSetOf<RoleMembershipPair>()
                    val setRole = linkedSetOf<RoleMembershipPair>()
                    val admin = linkedSetOf<RoleMembershipPair>()
                    val member = linkedSetOf<RoleMembershipPair>()
                    while (rs.next()) {
                        val pair = RoleMembershipPair(memberOid = rs.getLong(1), roleOid = rs.getLong(2))
                        if (rs.getBoolean(3)) usage.add(pair)
                        if (rs.getBoolean(4)) setRole.add(pair)
                        if (rs.getBoolean(5)) admin.add(pair)
                        if (rs.getBoolean(6)) member.add(pair)
                    }
                    RoleMembershipMatrix(
                        usage = usage,
                        setRole = setRole,
                        admin = admin,
                        member = member,
                    )
                }
            }
        }
    }
}

private fun readAdminMemberships(
    connection: Connection,
    currentUserOid: Long,
    targetRoleOids: Set<Long>,
): Set<Long> {
    if (targetRoleOids.isEmpty()) return emptySet()
    return connection.withOidArray(targetRoleOids) { targetArray ->
        connection.prepareStatement(
            """
            SELECT t.oid
            FROM pg_catalog.pg_roles t
            WHERE t.oid = ANY (?::text[]::oid[])
              AND pg_catalog.pg_has_role(?::oid, t.oid, 'MEMBER WITH ADMIN OPTION')
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, targetArray)
            stmt.setLong(2, currentUserOid)
            stmt.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) {
                        add(rs.getLong(1))
                    }
                }
            }
        }
    }
}

private fun readPublicEffectivePrivileges(
    connection: Connection,
    namespaceOid: Long,
    supportsMaintain: Boolean,
): EffectiveRolePrivileges {
    val schemaPrivs = connection.prepareStatement(
        """
        SELECT pg_catalog.has_schema_privilege('public', ?::oid, 'USAGE'),
               pg_catalog.has_schema_privilege('public', ?::oid, 'CREATE')
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setLong(2, namespaceOid)
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "Unable to query PUBLIC schema privileges for namespace OID $namespaceOid." }
            decodeSchemaPrivileges(rs, startIndex = 1)
        }
    }

    val colPrivsByRel = mutableMapOf<Long, MutableMap<String, Set<ColumnPrivilege>>>()
    connection.prepareStatement(
        """
        SELECT s.rel_oid, s.attname, s.can_sel, s.can_ins, s.can_upd, s.can_ref
        FROM (
            SELECT a.attrelid AS rel_oid,
                   a.attname,
                   pg_catalog.has_column_privilege('public', a.attrelid, a.attnum, 'SELECT') AS can_sel,
                   pg_catalog.has_column_privilege('public', a.attrelid, a.attnum, 'INSERT') AS can_ins,
                   pg_catalog.has_column_privilege('public', a.attrelid, a.attnum, 'UPDATE') AS can_upd,
                   pg_catalog.has_column_privilege('public', a.attrelid, a.attnum, 'REFERENCES') AS can_ref
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
            WHERE c.relnamespace = ?
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND a.attnum > 0
              AND NOT a.attisdropped
        ) AS s
        WHERE s.can_sel OR s.can_ins OR s.can_upd OR s.can_ref
        ORDER BY s.rel_oid, s.attname
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val relOid = rs.getLong(1)
                val colName = rs.getString(2)
                colPrivsByRel.getOrPut(relOid) { linkedMapOf() }[colName] =
                    decodeColumnPrivileges(rs, startIndex = 3)
            }
        }
    }

    val maintainExpr = if (supportsMaintain) {
        "pg_catalog.has_table_privilege('public', c.oid, 'MAINTAIN')"
    } else {
        "FALSE"
    }
    val relPrivs = connection.prepareStatement(
        """
        SELECT c.oid,
               c.relname,
               pg_catalog.has_table_privilege('public', c.oid, 'SELECT'),
               pg_catalog.has_table_privilege('public', c.oid, 'INSERT'),
               pg_catalog.has_table_privilege('public', c.oid, 'UPDATE'),
               pg_catalog.has_table_privilege('public', c.oid, 'DELETE'),
               pg_catalog.has_table_privilege('public', c.oid, 'TRUNCATE'),
               pg_catalog.has_table_privilege('public', c.oid, 'REFERENCES'),
               pg_catalog.has_table_privilege('public', c.oid, 'TRIGGER'),
               $maintainExpr,
               pg_catalog.has_any_column_privilege('public', c.oid, 'SELECT'),
               pg_catalog.has_any_column_privilege('public', c.oid, 'INSERT'),
               pg_catalog.has_any_column_privilege('public', c.oid, 'UPDATE'),
               pg_catalog.has_any_column_privilege('public', c.oid, 'REFERENCES')
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ?
          AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
        ORDER BY c.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    val relOid = rs.getLong(1)
                    put(
                        relOid,
                        EffectiveRelationPrivileges(
                            relationOid = relOid,
                            relationName = rs.getString(2),
                            tablePrivileges = decodeTablePrivileges(rs, startIndex = 3),
                            anyColumnPrivileges = decodeColumnPrivileges(rs, startIndex = 11),
                            columnPrivileges = colPrivsByRel[relOid]?.toMap().orEmpty(),
                        ),
                    )
                }
            }
        }
    }

    val seqPrivs = connection.prepareStatement(
        """
        SELECT c.oid,
               pg_catalog.has_sequence_privilege('public', c.oid, 'USAGE'),
               pg_catalog.has_sequence_privilege('public', c.oid, 'SELECT'),
               pg_catalog.has_sequence_privilege('public', c.oid, 'UPDATE')
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ?
          AND c.relkind = 'S'
        ORDER BY c.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    put(rs.getLong(1), decodeSequencePrivileges(rs, startIndex = 2))
                }
            }
        }
    }

    val fnPrivs = connection.prepareStatement(
        """
        SELECT p.oid,
               pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')
        FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = ?
        ORDER BY p.oid
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    val privs = if (rs.getBoolean(2)) setOf(FunctionPrivilege.EXECUTE) else emptySet()
                    put(rs.getLong(1), privs)
                }
            }
        }
    }

    return EffectiveRolePrivileges(
        roleName = "public",
        roleOid = null,
        isPublic = true,
        schemaPrivileges = schemaPrivs,
        relationPrivileges = relPrivs,
        sequencePrivileges = seqPrivs,
        functionPrivileges = fnPrivs,
    )
}

private fun readNamedRolesEffectivePrivileges(
    connection: Connection,
    namespaceOid: Long,
    probeRoles: List<RoleProjection>,
    supportsMaintain: Boolean,
): Map<Long, EffectiveRolePrivileges> {
    if (probeRoles.isEmpty()) return emptyMap()
    val roleOids = probeRoles.map { it.oid }
    return connection.withOidArray(roleOids) { roleArray ->
        val schemaPrivsByRole = mutableMapOf<Long, Set<SchemaPrivilege>>()
        connection.prepareStatement(
            """
            SELECT r.oid,
                   pg_catalog.has_schema_privilege(r.oid, ?::oid, 'USAGE'),
                   pg_catalog.has_schema_privilege(r.oid, ?::oid, 'CREATE')
            FROM pg_catalog.pg_roles r
            WHERE r.oid = ANY (?::text[]::oid[])
            ORDER BY r.oid
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, namespaceOid)
            stmt.setLong(2, namespaceOid)
            stmt.setArray(3, roleArray)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    schemaPrivsByRole[rs.getLong(1)] = decodeSchemaPrivileges(rs, startIndex = 2)
                }
            }
        }

        val colPrivsByKey = mutableMapOf<RelationPrivilegeKey, MutableMap<String, Set<ColumnPrivilege>>>()
        connection.prepareStatement(
            """
            SELECT s.role_oid, s.rel_oid, s.attname, s.can_sel, s.can_ins, s.can_upd, s.can_ref
            FROM (
                SELECT r.oid AS role_oid,
                       a.attrelid AS rel_oid,
                       a.attname,
                       pg_catalog.has_column_privilege(r.oid, a.attrelid, a.attnum, 'SELECT') AS can_sel,
                       pg_catalog.has_column_privilege(r.oid, a.attrelid, a.attnum, 'INSERT') AS can_ins,
                       pg_catalog.has_column_privilege(r.oid, a.attrelid, a.attnum, 'UPDATE') AS can_upd,
                       pg_catalog.has_column_privilege(r.oid, a.attrelid, a.attnum, 'REFERENCES') AS can_ref
                FROM pg_catalog.pg_roles r
                CROSS JOIN pg_catalog.pg_class c
                JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
                WHERE r.oid = ANY (?::text[]::oid[])
                  AND c.relnamespace = ?
                  AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                  AND a.attnum > 0
                  AND NOT a.attisdropped
            ) AS s
            WHERE s.can_sel OR s.can_ins OR s.can_upd OR s.can_ref
            ORDER BY s.role_oid, s.rel_oid, s.attname
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, roleArray)
            stmt.setLong(2, namespaceOid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = RelationPrivilegeKey(roleOid = rs.getLong(1), relationOid = rs.getLong(2))
                    val colName = rs.getString(3)
                    colPrivsByKey.getOrPut(key) { linkedMapOf() }[colName] =
                        decodeColumnPrivileges(rs, startIndex = 4)
                }
            }
        }

        val maintainExpr = if (supportsMaintain) {
            "pg_catalog.has_table_privilege(r.oid, c.oid, 'MAINTAIN')"
        } else {
            "FALSE"
        }
        val relPrivsByRole = mutableMapOf<Long, MutableMap<Long, EffectiveRelationPrivileges>>()
        connection.prepareStatement(
            """
            SELECT r.oid,
                   c.oid,
                   c.relname,
                   pg_catalog.has_table_privilege(r.oid, c.oid, 'SELECT'),
                   pg_catalog.has_table_privilege(r.oid, c.oid, 'INSERT'),
                   pg_catalog.has_table_privilege(r.oid, c.oid, 'UPDATE'),
                   pg_catalog.has_table_privilege(r.oid, c.oid, 'DELETE'),
                   pg_catalog.has_table_privilege(r.oid, c.oid, 'TRUNCATE'),
                   pg_catalog.has_table_privilege(r.oid, c.oid, 'REFERENCES'),
                   pg_catalog.has_table_privilege(r.oid, c.oid, 'TRIGGER'),
                   $maintainExpr,
                   pg_catalog.has_any_column_privilege(r.oid, c.oid, 'SELECT'),
                   pg_catalog.has_any_column_privilege(r.oid, c.oid, 'INSERT'),
                   pg_catalog.has_any_column_privilege(r.oid, c.oid, 'UPDATE'),
                   pg_catalog.has_any_column_privilege(r.oid, c.oid, 'REFERENCES')
            FROM pg_catalog.pg_roles r
            CROSS JOIN pg_catalog.pg_class c
            WHERE r.oid = ANY (?::text[]::oid[])
              AND c.relnamespace = ?
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
            ORDER BY r.oid, c.oid
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, roleArray)
            stmt.setLong(2, namespaceOid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val roleOid = rs.getLong(1)
                    val relOid = rs.getLong(2)
                    val key = RelationPrivilegeKey(roleOid = roleOid, relationOid = relOid)
                    relPrivsByRole.getOrPut(roleOid) { linkedMapOf() }[relOid] = EffectiveRelationPrivileges(
                        relationOid = relOid,
                        relationName = rs.getString(3),
                        tablePrivileges = decodeTablePrivileges(rs, startIndex = 4),
                        anyColumnPrivileges = decodeColumnPrivileges(rs, startIndex = 12),
                        columnPrivileges = colPrivsByKey[key]?.toMap().orEmpty(),
                    )
                }
            }
        }

        val seqPrivsByRole = mutableMapOf<Long, MutableMap<Long, Set<SequencePrivilege>>>()
        connection.prepareStatement(
            """
            SELECT r.oid,
                   c.oid,
                   pg_catalog.has_sequence_privilege(r.oid, c.oid, 'USAGE'),
                   pg_catalog.has_sequence_privilege(r.oid, c.oid, 'SELECT'),
                   pg_catalog.has_sequence_privilege(r.oid, c.oid, 'UPDATE')
            FROM pg_catalog.pg_roles r
            CROSS JOIN pg_catalog.pg_class c
            WHERE r.oid = ANY (?::text[]::oid[])
              AND c.relnamespace = ?
              AND c.relkind = 'S'
            ORDER BY r.oid, c.oid
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, roleArray)
            stmt.setLong(2, namespaceOid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val roleOid = rs.getLong(1)
                    seqPrivsByRole.getOrPut(roleOid) { linkedMapOf() }[rs.getLong(2)] =
                        decodeSequencePrivileges(rs, startIndex = 3)
                }
            }
        }

        val fnPrivsByRole = mutableMapOf<Long, MutableMap<Long, Set<FunctionPrivilege>>>()
        connection.prepareStatement(
            """
            SELECT r.oid,
                   p.oid,
                   pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
            FROM pg_catalog.pg_roles r
            CROSS JOIN pg_catalog.pg_proc p
            WHERE r.oid = ANY (?::text[]::oid[])
              AND p.pronamespace = ?
            ORDER BY r.oid, p.oid
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, roleArray)
            stmt.setLong(2, namespaceOid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val roleOid = rs.getLong(1)
                    val privs = if (rs.getBoolean(3)) setOf(FunctionPrivilege.EXECUTE) else emptySet()
                    fnPrivsByRole.getOrPut(roleOid) { linkedMapOf() }[rs.getLong(2)] = privs
                }
            }
        }

        probeRoles.associate { role ->
            role.oid to EffectiveRolePrivileges(
                roleName = role.name,
                roleOid = role.oid,
                isPublic = false,
                schemaPrivileges = schemaPrivsByRole[role.oid].orEmpty(),
                relationPrivileges = relPrivsByRole[role.oid]?.toMap().orEmpty(),
                sequencePrivileges = seqPrivsByRole[role.oid]?.toMap().orEmpty(),
                functionPrivileges = fnPrivsByRole[role.oid]?.toMap().orEmpty(),
            )
        }
    }
}

private fun decodeAclGrantEntry(rs: ResultSet, startIndex: Int): AclGrantEntry =
    AclGrantEntry(
        grantorOid = rs.getLong(startIndex),
        granteeOid = rs.getLong(startIndex + 1),
        privilegeType = rs.getString(startIndex + 2),
        isGrantable = rs.getBoolean(startIndex + 3),
    )

private fun decodeSchemaPrivileges(rs: ResultSet, startIndex: Int): Set<SchemaPrivilege> = buildSet {
    if (rs.getBoolean(startIndex)) add(SchemaPrivilege.USAGE)
    if (rs.getBoolean(startIndex + 1)) add(SchemaPrivilege.CREATE)
}

private fun decodeTablePrivileges(rs: ResultSet, startIndex: Int): Set<TablePrivilege> = buildSet {
    if (rs.getBoolean(startIndex)) add(TablePrivilege.SELECT)
    if (rs.getBoolean(startIndex + 1)) add(TablePrivilege.INSERT)
    if (rs.getBoolean(startIndex + 2)) add(TablePrivilege.UPDATE)
    if (rs.getBoolean(startIndex + 3)) add(TablePrivilege.DELETE)
    if (rs.getBoolean(startIndex + 4)) add(TablePrivilege.TRUNCATE)
    if (rs.getBoolean(startIndex + 5)) add(TablePrivilege.REFERENCES)
    if (rs.getBoolean(startIndex + 6)) add(TablePrivilege.TRIGGER)
    if (rs.getBoolean(startIndex + 7)) add(TablePrivilege.MAINTAIN)
}

private fun decodeColumnPrivileges(rs: ResultSet, startIndex: Int): Set<ColumnPrivilege> = buildSet {
    if (rs.getBoolean(startIndex)) add(ColumnPrivilege.SELECT)
    if (rs.getBoolean(startIndex + 1)) add(ColumnPrivilege.INSERT)
    if (rs.getBoolean(startIndex + 2)) add(ColumnPrivilege.UPDATE)
    if (rs.getBoolean(startIndex + 3)) add(ColumnPrivilege.REFERENCES)
}

private fun decodeSequencePrivileges(rs: ResultSet, startIndex: Int): Set<SequencePrivilege> = buildSet {
    if (rs.getBoolean(startIndex)) add(SequencePrivilege.USAGE)
    if (rs.getBoolean(startIndex + 1)) add(SequencePrivilege.SELECT)
    if (rs.getBoolean(startIndex + 2)) add(SequencePrivilege.UPDATE)
}
