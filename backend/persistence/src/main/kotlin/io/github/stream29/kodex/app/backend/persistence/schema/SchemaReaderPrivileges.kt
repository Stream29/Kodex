package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.ReadOnlyFunctions
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import java.sql.Connection

/**
 * Separated verification outcome for `PUBLIC`, `WITH GRANT OPTION` (`is_grantable`),
 * the default read-only role (`kodex_sql_ro`), and an optional custom read-only role.
 *
 * Keeps default and custom reader findings strictly separate while exposing [allDifferences]
 * as a single flat list of [SchemaDifference].
 */
internal data class ReaderPrivilegeReport(
    val objectDifferences: List<SchemaDifference>,
    val publicDifferences: List<SchemaDifference>,
    val grantableDifferences: List<SchemaDifference>,
    val defaultReaderRoleName: String?,
    val defaultReaderDifferences: List<SchemaDifference>,
    val customReaderRoleName: String?,
    val customReaderDifferences: List<SchemaDifference>,
) {
    val allDifferences: List<SchemaDifference>
        get() = objectDifferences +
            publicDifferences +
            grantableDifferences +
            defaultReaderDifferences +
            customReaderDifferences

    val isValid: Boolean
        get() = allDifferences.isEmpty()

    fun formatSummary(schemaName: String): String =
        formatAclDifferencesSummary(
            header = "Read-only/PUBLIC privilege verification failed on schema '$schemaName'",
            differences = allDifferences,
        )
}

/**
 * Pure verifier for `PUBLIC`, `is_grantable`, default `kodex_sql_ro`, and custom read-only
 * SQL role privileges against a factual [SchemaAclProjection].
 *
 * Scope (kanban L37-L42, DBXYZ §3, R5 §2.1 & M4, RL33 §7/§8):
 * - Enforces zero privileges for `PUBLIC` across target schema `CREATE`, all managed relations
 *   (5 public relations, private tables including `projection_lane`, `projection_change`, and
 *   `agent_acp_session_cursors`, and `schema_version`), all sequences in the target schema, and
 *   all 13 managed functions (3 historical read-only, 2 policy, 2 v29 validators, 2 R5
 *   `SECURITY DEFINER` projection initializers, and 4 existing trigger functions), while rejecting
 *   retired R5 M4 legacy projection relations (`catalog_owner_revision`, `subagent_directory`)
 *   and all 7 retired legacy projection functions.
 * - Enforces zero `is_grantable` (`WITH GRANT OPTION`) entries on all managed objects.
 * - Verifies `kodex_sql_ro` (when present) and an optional caller-supplied `customReadOnlyRole`
 *   separately for safe role attributes, schema `USAGE` (no `CREATE`), `SELECT`-only access on
 *   the 5 public relations, `EXECUTE` on the 5 reader/policy functions, and zero access on all
 *   private relations, sequences, and non-reader managed functions.
 * - When `customReadOnlyRole` is `null` (e.g. `requireKodexPostgresSchema`), safe non-privileged
 *   third-party read-only roles holding `SELECT` on the 5 public relations or `EXECUTE` on the
 *   5 reader/policy functions are not rejected.
 *
 * Explicit exclusions:
 * - Performs no DDL, `GRANT`, `REVOKE`, or `ALTER ROLE` statements.
 * - Keeps reader/`PUBLIC`/`is_grantable` verification separate from non-owner runtime writer
 *   (`app_role`) verification and `aclexplode` grantee closure, which live in sibling
 *   [SchemaWriterPrivileges] in this file (reflecting `#3477:114475` / `#11078:4265:2` question 12).
 * - Per-object ownership uses `pg_has_role(roleOid, ownerOid, 'USAGE')` via [SchemaAclProjection]
 *   (`#3788:37013`); only the 4 v29 functions keep `MatchesRelationOwner("users")` in
 *   `SchemaCodeContract.kt`.
 * - Inspects `SchemaAclProjection.defaultAcls` (`pg_default_acl`, `defaclobjtype IN ('r', 'f')`)
 *   for `schema_version`, `projection_lane`, `projection_change`, and projection initializer
 *   creators/owners (DBXYZ §3, R5 M4), rejecting `PUBLIC`, `WITH GRANT OPTION`, default/custom
 *   read-only roles, unrelated grantees, over-broad non-owner writer grants, and unauthorized
 *   `SECURITY DEFINER` paths without touching unrelated cluster roles.
 */
internal object SchemaReaderPrivileges {
    private const val SchemaVersionRelation: String = "schema_version"
    private const val ProjectionLaneRelation: String = "projection_lane"
    private const val ProjectionChangeRelation: String = "projection_change"
    private const val PublicRoleLabel: String = "PUBLIC"

    private val PublicReadOnlyTableNames: Set<String> = setOf(
        "agents",
        "agent_commits",
        "acp_client_configs",
    )

    internal val PublicReadOnlyRelations: Set<String> =
        PublicReadOnlyTableNames + SchemaCodeContract.REQUIRED_VIEWS.map(SchemaCodeContract.ViewContract::name)

    internal val PolicyFunctionSignatures: List<String> = listOf(
        "agent_sql_owner_ids()",
        "agent_sql_owner_token(text)",
    )

    internal val ReaderAllowedFunctionSignatures: Set<String> =
        (ReadOnlyFunctions + PolicyFunctionSignatures).toSet()

    private val RequiredPrivateRelations: Set<String> =
        (ManagedPrivateTables - SchemaCodeContract.RETIRED_PROJECTION_RELATIONS) +
            setOf(SchemaVersionRelation, ProjectionLaneRelation, ProjectionChangeRelation)

    private val NonSelectTablePrivileges: Set<TablePrivilege> =
        TablePrivilege.entries.toSet() - TablePrivilege.SELECT

    private val ForbiddenReaderPublicColumnPrivileges: Set<ColumnPrivilege> = setOf(
        ColumnPrivilege.INSERT,
        ColumnPrivilege.UPDATE,
        ColumnPrivilege.REFERENCES,
    )

    private val AllColumnPrivileges: Set<ColumnPrivilege> = ColumnPrivilege.entries.toSet()
    private val AllSequencePrivileges: Set<SequencePrivilege> = SequencePrivilege.entries.toSet()

    fun verify(
        projection: SchemaAclProjection,
        customReadOnlyRole: String? = null,
    ): ReaderPrivilegeReport {
        if (customReadOnlyRole != null) {
            require(customReadOnlyRole.isNotBlank()) { "Custom read-only role name must not be blank." }
            require('\u0000' !in customReadOnlyRole) { "Custom read-only role name must not contain NUL bytes." }
        }

        val objectDiffs = mutableListOf<SchemaDifference>()
        val publicDiffs = mutableListOf<SchemaDifference>()
        val grantableDiffs = mutableListOf<SchemaDifference>()

        val publicRelations = resolveRelations(projection, PublicReadOnlyRelations, required = true, objectDiffs)
        val requiredPrivateRelations = resolveRelations(projection, RequiredPrivateRelations, required = true, objectDiffs)
        val presentRetiredRelations = buildList {
            for (retiredName in SchemaCodeContract.RETIRED_PROJECTION_RELATIONS.sorted()) {
                val rel = projection.relationsByName[retiredName] ?: continue
                objectDiffs.diff(
                    objectType = "retired_relation",
                    objectName = retiredName,
                    field = "exists",
                    expected = "absent (retired under R5 M4)",
                    actual = "present (relkind=${rel.kind})",
                )
                add(rel)
            }
        }
        val privateRelations = requiredPrivateRelations + presentRetiredRelations
        val allManagedRelations = publicRelations + privateRelations
        val allSequences = projection.sequencesByName.values.sortedBy(RelationAcl::name)

        val resolvedFunctions = resolveManagedFunctions(projection, objectDiffs)

        verifySchemaPublicAndGrantable(projection, publicDiffs, grantableDiffs)
        verifyRelationsPublicAndGrantable(projection, allManagedRelations, publicDiffs, grantableDiffs)
        verifySequencesPublicAndGrantable(projection, allSequences, publicDiffs, grantableDiffs)
        verifyFunctionsPublicAndGrantable(projection, resolvedFunctions.allFunctions, publicDiffs, grantableDiffs)
        SchemaWriterPrivileges.verifyProtectedDefaultAclsForPublicAndGrantable(
            projection = projection,
            publicDiffs = publicDiffs,
            grantableDiffs = grantableDiffs,
        )
        projection.relationsByName[SchemaVersionRelation]?.let { schemaVersionRel ->
            SchemaWriterPrivileges.verifySchemaVersionPublicSecurityDefinerEscalation(
                projection = projection,
                schemaVersionRel = schemaVersionRel,
                publicDiffs = publicDiffs,
                skipKnownForbiddenFunctions = true,
            )
        }

        val defaultReaderDiffs = verifyDefaultReaderRole(
            projection = projection,
            publicRelations = publicRelations,
            privateRelations = privateRelations,
            sequences = allSequences,
            allowedFunctions = resolvedFunctions.readerAllowed,
            forbiddenFunctions = resolvedFunctions.readerForbidden,
        )

        val customReaderDiffs = if (customReadOnlyRole != null) {
            verifyCustomReaderRole(
                projection = projection,
                roleName = customReadOnlyRole,
                publicRelations = publicRelations,
                privateRelations = privateRelations,
                sequences = allSequences,
                allowedFunctions = resolvedFunctions.readerAllowed,
                forbiddenFunctions = resolvedFunctions.readerForbidden,
            )
        } else {
            emptyList()
        }

        return ReaderPrivilegeReport(
            objectDifferences = objectDiffs,
            publicDifferences = publicDiffs,
            grantableDifferences = grantableDiffs,
            defaultReaderRoleName = projection.defaultReaderRole?.name
                ?: DefaultReadOnlyRoleName.takeIf { defaultReaderDiffs.isNotEmpty() },
            defaultReaderDifferences = defaultReaderDiffs,
            customReaderRoleName = customReadOnlyRole,
            customReaderDifferences = customReaderDiffs,
        )
    }

    private data class ResolvedFunctions(
        val readerAllowed: List<FunctionAcl>,
        val readerForbidden: List<FunctionAcl>,
    ) {
        val allFunctions: List<FunctionAcl>
            get() = readerAllowed + readerForbidden
    }

    private fun resolveRelations(
        projection: SchemaAclProjection,
        names: Set<String>,
        required: Boolean,
        objectDiffs: MutableList<SchemaDifference>,
    ): List<RelationAcl> = buildList {
        for (name in names.sorted()) {
            val relation = projection.relationsByName[name]
            if (relation == null) {
                if (required) {
                    objectDiffs.diff(
                        objectType = "relation",
                        objectName = name,
                        field = "exists",
                        expected = "present",
                        actual = "missing",
                    )
                }
            } else {
                add(relation)
            }
        }
    }

    private fun resolveManagedFunctions(
        projection: SchemaAclProjection,
        objectDiffs: MutableList<SchemaDifference>,
    ): ResolvedFunctions {
        val localFunctions = projection.functionsByOid.values.sortedWith(
            compareBy(FunctionAcl::name, FunctionAcl::identityArguments, FunctionAcl::oid),
        )
        val matchedOids = mutableSetOf<Long>()
        val allowed = linkedMapOf<Long, FunctionAcl>()
        val forbidden = linkedMapOf<Long, FunctionAcl>()

        fun record(fn: FunctionAcl, isAllowedForReaders: Boolean) {
            matchedOids += fn.oid
            if (isAllowedForReaders) {
                allowed[fn.oid] = fn
            } else {
                forbidden[fn.oid] = fn
            }
        }

        for (contract in SchemaCodeContract.REQUIRED_FUNCTIONS) {
            val label = "${contract.name}(${contract.identityArguments})"
            val matches = localFunctions.filter {
                it.name == contract.name && it.identityArguments == contract.identityArguments
            }
            when (matches.size) {
                0 -> objectDiffs.diff(
                    objectType = "function",
                    objectName = label,
                    field = "exists",
                    expected = "present",
                    actual = "missing",
                )
                1 -> {
                    val fn = matches[0]
                    record(fn, isAllowedForReaders = fn.regSignature in ReaderAllowedFunctionSignatures)
                }
                else -> {
                    objectDiffs.diff(
                        objectType = "function",
                        objectName = label,
                        field = "overload_count",
                        expected = "1",
                        actual = matches.size.toString(),
                    )
                    for (fn in matches) {
                        record(fn, isAllowedForReaders = fn.regSignature in ReaderAllowedFunctionSignatures)
                    }
                }
            }
        }

        // Unconditionally reject any retired R5 M4 legacy catalog/subagent_directory function overload,
        // while keeping it in forbidden so any leaked PUBLIC/reader EXECUTE is also surfaced.
        for (fn in localFunctions) {
            if (fn.name in SchemaCodeContract.RETIRED_FUNCTION_NAMES) {
                objectDiffs.diff(
                    objectType = "retired_function",
                    objectName = "${fn.name}(${fn.identityArguments})",
                    field = "exists",
                    expected = "absent (retired under R5 M4)",
                    actual = "present",
                )
                record(fn, isAllowedForReaders = false)
            }
        }

        // Fallback by canonical type signature so renamed parameter names cannot bypass ACL checks.
        for (sig in ReaderAllowedFunctionSignatures) {
            val matches = projection.functionsBySignature[sig].orEmpty()
            for (fn in matches) {
                if (fn.oid !in matchedOids) {
                    record(fn, isAllowedForReaders = true)
                }
            }
        }
        val forbiddenFallbackSignatures =
            SchemaWriterPrivileges.ProjectionPrivateFunctionSignatures +
                SchemaWriterPrivileges.V29ValidatorFunctionSignatures +
                SchemaWriterPrivileges.ExistingTriggerFunctionSignatures
        for (sig in forbiddenFallbackSignatures) {
            val matches = projection.functionsBySignature[sig].orEmpty()
            for (fn in matches) {
                if (fn.oid !in matchedOids) {
                    record(fn, isAllowedForReaders = false)
                }
            }
        }

        return ResolvedFunctions(
            readerAllowed = allowed.values.toList(),
            readerForbidden = forbidden.values.toList(),
        )
    }

    private fun verifySchemaPublicAndGrantable(
        projection: SchemaAclProjection,
        publicDiffs: MutableList<SchemaDifference>,
        grantableDiffs: MutableList<SchemaDifference>,
    ) {
        val schemaName = projection.schema.schemaName
        if (SchemaPrivilege.CREATE in projection.publicPrivileges.schemaPrivileges) {
            publicDiffs.diff(
                objectType = "schema_acl",
                objectName = schemaName,
                field = "effective_privileges[$PublicRoleLabel]",
                expected = "no CREATE",
                actual = "CREATE",
            )
        }
        for (entry in projection.schema.aclEntries) {
            if (entry.isPublic && entry.privilegeType == SchemaPrivilege.CREATE.name) {
                publicDiffs.diff(
                    objectType = "schema_acl",
                    objectName = schemaName,
                    field = "acl_entry[$PublicRoleLabel]",
                    expected = "absent",
                    actual = formatAclEntry(projection, entry),
                )
            }
            if (entry.isGrantable) {
                grantableDiffs.diff(
                    objectType = "schema_acl",
                    objectName = schemaName,
                    field = "is_grantable",
                    expected = "false",
                    actual = formatAclEntry(projection, entry),
                )
            }
        }
    }

    private fun verifyRelationsPublicAndGrantable(
        projection: SchemaAclProjection,
        relations: List<RelationAcl>,
        publicDiffs: MutableList<SchemaDifference>,
        grantableDiffs: MutableList<SchemaDifference>,
    ) {
        val publicRelPrivs = projection.publicPrivileges.relationPrivileges
        val allowedTablePrivs = relevantTablePrivileges(projection.supportsMaintainPrivilege)

        for (rel in relations) {
            val eff = publicRelPrivs[rel.oid]
            val effectiveTablePrivs = eff?.tablePrivileges.orEmpty().intersect(allowedTablePrivs)
            if (effectiveTablePrivs.isNotEmpty()) {
                publicDiffs.diff(
                    objectType = "relation_acl",
                    objectName = rel.name,
                    field = "effective_table_privileges[$PublicRoleLabel]",
                    expected = "none",
                    actual = formatPrivileges(effectiveTablePrivs),
                )
            }
            val effectiveAnyColPrivs = eff?.anyColumnPrivileges.orEmpty()
            if (effectiveAnyColPrivs.isNotEmpty()) {
                publicDiffs.diff(
                    objectType = "relation_acl",
                    objectName = rel.name,
                    field = "effective_any_column_privileges[$PublicRoleLabel]",
                    expected = "none",
                    actual = formatPrivileges(effectiveAnyColPrivs),
                )
            }
            val effectiveColPrivs = eff?.columnPrivileges.orEmpty()
            if (effectiveColPrivs.isNotEmpty()) {
                publicDiffs.diff(
                    objectType = "relation_acl",
                    objectName = rel.name,
                    field = "effective_column_privileges[$PublicRoleLabel]",
                    expected = "none",
                    actual = formatColumnPrivileges(effectiveColPrivs),
                )
            }
            for (entry in rel.aclEntries) {
                if (entry.isPublic) {
                    publicDiffs.diff(
                        objectType = "relation_acl",
                        objectName = rel.name,
                        field = "acl_entry[$PublicRoleLabel]",
                        expected = "absent",
                        actual = formatAclEntry(projection, entry),
                    )
                }
                if (entry.isGrantable) {
                    grantableDiffs.diff(
                        objectType = "relation_acl",
                        objectName = rel.name,
                        field = "is_grantable",
                        expected = "false",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
            for (colEntry in rel.columnAclEntries) {
                val targetName = "${rel.name}.${colEntry.columnName}"
                if (colEntry.grant.isPublic) {
                    publicDiffs.diff(
                        objectType = "column_acl",
                        objectName = targetName,
                        field = "acl_entry[$PublicRoleLabel]",
                        expected = "absent",
                        actual = formatAclEntry(projection, colEntry.grant),
                    )
                }
                if (colEntry.grant.isGrantable) {
                    grantableDiffs.diff(
                        objectType = "column_acl",
                        objectName = targetName,
                        field = "is_grantable",
                        expected = "false",
                        actual = formatAclEntry(projection, colEntry.grant),
                    )
                }
            }
        }
    }

    private fun verifySequencesPublicAndGrantable(
        projection: SchemaAclProjection,
        sequences: List<RelationAcl>,
        publicDiffs: MutableList<SchemaDifference>,
        grantableDiffs: MutableList<SchemaDifference>,
    ) {
        val publicSeqPrivs = projection.publicPrivileges.sequencePrivileges
        for (seq in sequences) {
            val effectiveSeqPrivs = publicSeqPrivs[seq.oid].orEmpty()
            if (effectiveSeqPrivs.isNotEmpty()) {
                publicDiffs.diff(
                    objectType = "sequence_acl",
                    objectName = seq.name,
                    field = "effective_privileges[$PublicRoleLabel]",
                    expected = "none",
                    actual = formatPrivileges(effectiveSeqPrivs),
                )
            }
            for (entry in seq.aclEntries) {
                if (entry.isPublic) {
                    publicDiffs.diff(
                        objectType = "sequence_acl",
                        objectName = seq.name,
                        field = "acl_entry[$PublicRoleLabel]",
                        expected = "absent",
                        actual = formatAclEntry(projection, entry),
                    )
                }
                if (entry.isGrantable) {
                    grantableDiffs.diff(
                        objectType = "sequence_acl",
                        objectName = seq.name,
                        field = "is_grantable",
                        expected = "false",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }
    }

    private fun verifyFunctionsPublicAndGrantable(
        projection: SchemaAclProjection,
        functions: List<FunctionAcl>,
        publicDiffs: MutableList<SchemaDifference>,
        grantableDiffs: MutableList<SchemaDifference>,
    ) {
        val publicFnPrivs = projection.publicPrivileges.functionPrivileges
        for (fn in functions) {
            val label = "${fn.name}(${fn.identityArguments})"
            val effectiveFnPrivs = publicFnPrivs[fn.oid].orEmpty()
            if (effectiveFnPrivs.isNotEmpty()) {
                publicDiffs.diff(
                    objectType = "function_acl",
                    objectName = label,
                    field = "effective_privileges[$PublicRoleLabel]",
                    expected = "none",
                    actual = formatPrivileges(effectiveFnPrivs),
                )
            }
            for (entry in fn.aclEntries) {
                if (entry.isPublic) {
                    publicDiffs.diff(
                        objectType = "function_acl",
                        objectName = label,
                        field = "acl_entry[$PublicRoleLabel]",
                        expected = "absent",
                        actual = formatAclEntry(projection, entry),
                    )
                }
                if (entry.isGrantable) {
                    grantableDiffs.diff(
                        objectType = "function_acl",
                        objectName = label,
                        field = "is_grantable",
                        expected = "false",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }
    }

    private fun verifyDefaultReaderRole(
        projection: SchemaAclProjection,
        publicRelations: List<RelationAcl>,
        privateRelations: List<RelationAcl>,
        sequences: List<RelationAcl>,
        allowedFunctions: List<FunctionAcl>,
        forbiddenFunctions: List<FunctionAcl>,
    ): List<SchemaDifference> {
        val role = projection.defaultReaderRole
        if (role == null) {
            val loadedDefault = projection.includeDefaultReaderIfPresent ||
                DefaultReadOnlyRoleName in projection.requestedRoleNames
            return if (!loadedDefault) {
                listOf(
                    SchemaDifference(
                        objectType = "reader_role[default]",
                        objectName = DefaultReadOnlyRoleName,
                        field = "projection_loaded",
                        expected = "includeDefaultReaderIfPresent=true or requested",
                        actual = "not_loaded",
                    ),
                )
            } else {
                emptyList()
            }
        }
        return verifySingleReaderRole(
            projection = projection,
            roleKindLabel = "reader_role[default]",
            role = role,
            publicRelations = publicRelations,
            privateRelations = privateRelations,
            sequences = sequences,
            allowedFunctions = allowedFunctions,
            forbiddenFunctions = forbiddenFunctions,
        )
    }

    private fun verifyCustomReaderRole(
        projection: SchemaAclProjection,
        roleName: String,
        publicRelations: List<RelationAcl>,
        privateRelations: List<RelationAcl>,
        sequences: List<RelationAcl>,
        allowedFunctions: List<FunctionAcl>,
        forbiddenFunctions: List<FunctionAcl>,
    ): List<SchemaDifference> {
        val role = projection.rolesByName[roleName]
        if (role == null) {
            val wasRequested = roleName in projection.requestedRoleNames ||
                roleName in projection.missingRequestedRoles ||
                (roleName == DefaultReadOnlyRoleName && projection.includeDefaultReaderIfPresent)
            return listOf(
                SchemaDifference(
                    objectType = "reader_role[custom]",
                    objectName = roleName,
                    field = if (wasRequested) "exists" else "projection_loaded",
                    expected = if (wasRequested) "present" else "requested",
                    actual = if (wasRequested) "missing" else "not_requested",
                ),
            )
        }
        return verifySingleReaderRole(
            projection = projection,
            roleKindLabel = "reader_role[custom]",
            role = role,
            publicRelations = publicRelations,
            privateRelations = privateRelations,
            sequences = sequences,
            allowedFunctions = allowedFunctions,
            forbiddenFunctions = forbiddenFunctions,
        )
    }

    private fun verifySingleReaderRole(
        projection: SchemaAclProjection,
        roleKindLabel: String,
        role: RoleProjection,
        publicRelations: List<RelationAcl>,
        privateRelations: List<RelationAcl>,
        sequences: List<RelationAcl>,
        allowedFunctions: List<FunctionAcl>,
        forbiddenFunctions: List<FunctionAcl>,
    ): List<SchemaDifference> = buildList {
        val roleName = role.name
        val unsafeAttributes = collectUnsafeReaderAttributes(role)
        if (unsafeAttributes.isNotEmpty()) {
            diff(
                objectType = roleKindLabel,
                objectName = roleName,
                field = "role_attributes",
                expected = "non-privileged, no BYPASSRLS, no role memberships",
                actual = unsafeAttributes.joinToString(","),
            )
        }
        if (!role.isSuperuser) {
            val ownedManagedObjects = buildList {
                if (projection.isSchemaOwner(role.oid)) {
                    add("schema:${projection.schema.schemaName}")
                }
                for (rel in publicRelations + privateRelations) {
                    if (projection.isRelationOwner(role.oid, rel.oid)) {
                        add("relation:${rel.name}")
                    }
                }
                for (seq in sequences) {
                    if (projection.isSequenceOwner(role.oid, seq.oid)) {
                        add("sequence:${seq.name}")
                    }
                }
                for (fn in allowedFunctions + forbiddenFunctions) {
                    if (projection.isFunctionOwner(role.oid, fn.oid)) {
                        add("function:${fn.regSignature}")
                    }
                }
            }
            if (ownedManagedObjects.isNotEmpty()) {
                diff(
                    objectType = roleKindLabel,
                    objectName = roleName,
                    field = "owned_managed_objects",
                    expected = "none",
                    actual = ownedManagedObjects.joinToString(","),
                )
            }
        }

        val eff = projection.rolePrivilegesByOid[role.oid]
        if (eff == null) {
            diff(
                objectType = roleKindLabel,
                objectName = roleName,
                field = "effective_privileges",
                expected = "probed",
                actual = "missing",
            )
            return@buildList
        }

        val schemaName = projection.schema.schemaName
        if (SchemaPrivilege.USAGE !in eff.schemaPrivileges) {
            diff(
                objectType = roleKindLabel,
                objectName = "$roleName@$schemaName",
                field = "schema_privileges",
                expected = "USAGE",
                actual = formatPrivileges(eff.schemaPrivileges),
            )
        }
        if (SchemaPrivilege.CREATE in eff.schemaPrivileges) {
            diff(
                objectType = roleKindLabel,
                objectName = "$roleName@$schemaName",
                field = "schema_privileges",
                expected = "no CREATE",
                actual = formatPrivileges(eff.schemaPrivileges),
            )
        }

        val allowedTablePrivs = relevantTablePrivileges(projection.supportsMaintainPrivilege)
        val forbiddenPublicWritePrivs = NonSelectTablePrivileges.intersect(allowedTablePrivs)

        for (rel in publicRelations) {
            val relEff = eff.relationPrivileges[rel.oid]
            val tablePrivs = relEff?.tablePrivileges.orEmpty().intersect(allowedTablePrivs)
            if (TablePrivilege.SELECT !in tablePrivs) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:${rel.name}",
                    field = "table_privileges",
                    expected = "SELECT",
                    actual = formatPrivileges(tablePrivs),
                )
            }
            val unexpectedWritePrivs = tablePrivs.intersect(forbiddenPublicWritePrivs)
            if (unexpectedWritePrivs.isNotEmpty()) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:${rel.name}",
                    field = "table_privileges",
                    expected = "SELECT only",
                    actual = formatPrivileges(unexpectedWritePrivs),
                )
            }
            val forbiddenAnyCols = relEff?.anyColumnPrivileges.orEmpty()
                .intersect(ForbiddenReaderPublicColumnPrivileges)
            if (forbiddenAnyCols.isNotEmpty()) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:${rel.name}",
                    field = "any_column_privileges",
                    expected = "no INSERT,UPDATE,REFERENCES",
                    actual = formatPrivileges(forbiddenAnyCols),
                )
            }
            val forbiddenCols = relEff?.columnPrivileges.orEmpty()
                .mapValues { (_, privs) -> privs.intersect(ForbiddenReaderPublicColumnPrivileges) }
                .filterValues { it.isNotEmpty() }
            if (forbiddenCols.isNotEmpty()) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:${rel.name}",
                    field = "column_privileges",
                    expected = "no INSERT,UPDATE,REFERENCES",
                    actual = formatColumnPrivileges(forbiddenCols),
                )
            }
        }

        for (rel in privateRelations) {
            val relEff = eff.relationPrivileges[rel.oid]
            val tablePrivs = relEff?.tablePrivileges.orEmpty().intersect(allowedTablePrivs)
            if (tablePrivs.isNotEmpty()) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:${rel.name}",
                    field = "private_table_privileges",
                    expected = "none",
                    actual = formatPrivileges(tablePrivs),
                )
            }
            val anyCols = relEff?.anyColumnPrivileges.orEmpty().intersect(AllColumnPrivileges)
            if (anyCols.isNotEmpty()) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:${rel.name}",
                    field = "private_any_column_privileges",
                    expected = "none",
                    actual = formatPrivileges(anyCols),
                )
            }
            val cols = relEff?.columnPrivileges.orEmpty()
            if (cols.isNotEmpty()) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:${rel.name}",
                    field = "private_column_privileges",
                    expected = "none",
                    actual = formatColumnPrivileges(cols),
                )
            }
        }

        for (seq in sequences) {
            val seqPrivs = eff.sequencePrivileges[seq.oid].orEmpty().intersect(AllSequencePrivileges)
            if (seqPrivs.isNotEmpty()) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:${seq.name}",
                    field = "sequence_privileges",
                    expected = "none",
                    actual = formatPrivileges(seqPrivs),
                )
            }
        }

        for (fn in allowedFunctions) {
            val fnLabel = "${fn.name}(${fn.identityArguments})"
            val fnPrivs = eff.functionPrivileges[fn.oid].orEmpty()
            if (FunctionPrivilege.EXECUTE !in fnPrivs) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:$fnLabel",
                    field = "function_privileges",
                    expected = "EXECUTE",
                    actual = "none",
                )
            }
        }

        for (fn in forbiddenFunctions) {
            val fnLabel = "${fn.name}(${fn.identityArguments})"
            val fnPrivs = eff.functionPrivileges[fn.oid].orEmpty()
            if (FunctionPrivilege.EXECUTE in fnPrivs) {
                diff(
                    objectType = roleKindLabel,
                    objectName = "$roleName:$fnLabel",
                    field = "function_privileges",
                    expected = "none",
                    actual = "EXECUTE",
                )
            }
        }

        SchemaWriterPrivileges.verifyReaderProtectedDefaultAclAndEscalation(
            projection = projection,
            roleKindLabel = roleKindLabel,
            readerRole = role,
            outDiffs = this,
            skipKnownForbiddenFunctions = true,
        )
    }

    internal fun collectUnsafeReaderAttributes(role: RoleProjection): List<String> = buildList {
        if (role.isSuperuser) add("SUPERUSER")
        if (role.bypassesRls) add("BYPASSRLS")
        if (role.canCreateRole) add("CREATEROLE")
        if (role.canCreateDb) add("CREATEDB")
        if (role.isReplication) add("REPLICATION")
        if (role.hasRoleMemberships) add("MEMBER_OF_ROLE")
    }

    private fun relevantTablePrivileges(supportsMaintain: Boolean): Set<TablePrivilege> =
        if (supportsMaintain) TablePrivilege.entries.toSet() else TablePrivilege.entries.toSet() - TablePrivilege.MAINTAIN

    private fun formatPrivileges(privileges: Set<Enum<*>>): String =
        if (privileges.isEmpty()) "none" else privileges.map(Enum<*>::name).sorted().joinToString(",")

    private fun formatColumnPrivileges(columnPrivileges: Map<String, Set<ColumnPrivilege>>): String =
        columnPrivileges.entries
            .sortedBy(Map.Entry<String, Set<ColumnPrivilege>>::key)
            .joinToString("; ") { (col, privs) -> "$col:${formatPrivileges(privs)}" }

    private fun formatAclEntry(projection: SchemaAclProjection, entry: AclGrantEntry): String {
        val grantee = if (entry.isPublic) {
            PublicRoleLabel
        } else {
            projection.rolesByOid[entry.granteeOid]?.name ?: "oid=${entry.granteeOid}"
        }
        val grantOption = if (entry.isGrantable) " WITH GRANT OPTION" else ""
        return "$grantee:${entry.privilegeType}$grantOption"
    }

    private fun MutableList<SchemaDifference>.diff(
        objectType: String,
        objectName: String,
        field: String,
        expected: String,
        actual: String,
    ) {
        add(
            SchemaDifference(
                objectType = objectType,
                objectName = objectName,
                field = field,
                expected = expected,
                actual = actual,
            ),
        )
    }
}

internal enum class RelationWriterPolicy {
    READ_ONLY_SELECT,
    AUDIT_SELECT_INSERT,
    POLICY_SELECT_UPDATE,
    PROJECTION_LANE_SELECT_UPDATE,
    PROJECTION_CHANGE_SELECT_INSERT_DELETE,
    FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL,
    WRITABLE_CRUD,
}

internal enum class SequenceWriterPolicy {
    AUDIT_USAGE_SELECT_FORBID_UPDATE,
    NON_AUDIT_USAGE_SELECT_UPDATE_OPTIONAL,
}

internal enum class FunctionWriterPolicy {
    REQUIRE_EFFECTIVE_NON_PUBLIC_EXECUTE,
    FORBID_EXECUTE,
    EXISTING_TRIGGER_EXECUTE_OPTIONAL,
}

internal data class AclCompatibilityObservation(
    val objectType: String,
    val objectName: String,
    val field: String,
    val detail: String,
)

internal data class LegacyConflictDiagnostic(
    val difference: SchemaDifference,
    val remediation: String,
)

internal data class PendingAclItem(
    val category: String,
    val target: String,
    val reason: String,
)

/**
 * Controls how `aclexplode` grantee closure handles non-owner, non-writer roles on the
 * 5 public read-only relations and 5 reader/policy functions (kanban L42):
 * - [ALLOW_SAFE_NON_PRIVILEGED_READERS]: used by `requireKodexPostgresSchema` (which does not
 *   accept a `ro_role` parameter), allowing safe non-privileged read-only roles holding only
 *   `SELECT`/`EXECUTE` on public relations and reader/policy functions (and zero access on
 *   private tables, sequences, or non-reader functions).
 * - [STRICT_WHITELIST]: used by `verifyReadOnlySqlRole` and `migrate`, allowing only object
 *   owners, authorized writers (within policy upper bounds), `kodex_sql_ro` (when present), and
 *   the explicitly supplied `customReadOnlyRole`.
 */
internal enum class ReaderClosureMode {
    ALLOW_SAFE_NON_PRIVILEGED_READERS,
    STRICT_WHITELIST,
}

/**
 * Pure declarative initial-grant specification for fresh empty databases (non-owner `app_role`).
 * Never executes DDL/GRANT/REVOKE directly; consumed by [SchemaAclFreshInitializer].
 */
internal data class FreshWriterGrantSpec(
    val schemaPrivileges: Set<SchemaPrivilege>,
    val relationPrivileges: Map<String, Set<TablePrivilege>>,
    val sequencePrivileges: Map<String, Set<SequencePrivilege>>,
    val functionExecuteSignatures: Set<String>,
    val functionDoNotGrantSignatures: Set<String>,
)

/**
 * Pure declarative initial-grant specification for fresh empty databases (`kodex_sql_ro` and
 * optional custom `ro_role`). Never executes DDL/GRANT/REVOKE directly; consumed by
 * [SchemaAclFreshInitializer].
 */
internal data class FreshReaderGrantSpec(
    val schemaPrivileges: Set<SchemaPrivilege>,
    val relationPrivileges: Map<String, Set<TablePrivilege>>,
    val sequencePrivileges: Map<String, Set<SequencePrivilege>>,
    val functionExecuteSignatures: Set<String>,
    val functionDoNotGrantSignatures: Set<String>,
)

/**
 * Pure SQL plan produced by [SchemaAclFreshInitializer] for one fresh-initialization step.
 * Inspection and planning never write to PostgreSQL.
 */
internal data class FreshAclStatementPlan(
    val stepName: String,
    val targetRoleName: String?,
    val statements: List<String>,
    val skippedOwnedObjects: List<String> = emptyList(),
    val missingRequiredObjects: List<String> = emptyList(),
    val missingTargetRole: String? = null,
    val unsafeTargetRoleAttributes: List<String> = emptyList(),
    val unexpectedRetiredObjects: List<String> = emptyList(),
) {
    val isReady: Boolean
        get() = missingRequiredObjects.isEmpty() &&
            unexpectedRetiredObjects.isEmpty() &&
            missingTargetRole == null &&
            unsafeTargetRoleAttributes.isEmpty()
}

/**
 * Combined fresh-database privilege bootstrap plan following kanban L43, DBXYZ §3, and R5 M4:
 * 1. [defaultRevokes] (`PUBLIC` and default `kodex_sql_ro` across all managed objects)
 * 2. [writerGrants] (per-object non-owner `app_role` grants, unifying `agent_frozen_outcomes`,
 *    `projection_lane` (`SELECT, UPDATE`), `projection_change` (`SELECT, INSERT, DELETE`),
 *    the 4 v29 functions, 7 sequences without `UPDATE`, and 3 historical functions; never granting
 *    the 2 R5 `SECURITY DEFINER` projection initializers or the 4 existing trigger functions)
 * 3. [defaultReaderGrants] (`kodex_sql_ro` when present)
 * 4. [customReaderGrants] (optional `readOnlyRole` when distinct from `kodex_sql_ro` or missing)
 */
internal data class FreshAclBootstrapPlan(
    val schemaName: String,
    val defaultRevokes: FreshAclStatementPlan,
    val writerGrants: FreshAclStatementPlan?,
    val defaultReaderGrants: FreshAclStatementPlan?,
    val customReaderGrants: FreshAclStatementPlan?,
) {
    val steps: List<FreshAclStatementPlan>
        get() = listOfNotNull(defaultRevokes, writerGrants, defaultReaderGrants, customReaderGrants)

    val allStatements: List<String>
        get() = steps.flatMap(FreshAclStatementPlan::statements)

    val isReady: Boolean
        get() = steps.all(FreshAclStatementPlan::isReady)

    fun formatNotReadyReasons(): String = steps
        .filterNot(FreshAclStatementPlan::isReady)
        .joinToString("; ") { step ->
            val parts = buildList {
                step.missingTargetRole?.let { add("missing role '$it'") }
                if (step.unsafeTargetRoleAttributes.isNotEmpty()) {
                    add("unsafe reader role '${step.targetRoleName}': ${step.unsafeTargetRoleAttributes.joinToString(",")}")
                }
                if (step.missingRequiredObjects.isNotEmpty()) {
                    add("missing managed objects: ${step.missingRequiredObjects.joinToString(",")}")
                }
                if (step.unexpectedRetiredObjects.isNotEmpty()) {
                    add("unexpected retired R5 M4 objects: ${step.unexpectedRetiredObjects.joinToString(",")}")
                }
            }
            "${step.stepName}: ${parts.joinToString(", ")}"
        }
}

/**
 * Result of applying a fresh empty-schema ACL bootstrap inside a caller-owned write transaction
 * and immediately rereading [SchemaAclProjection] before verification (kanban L15, L43).
 */
internal data class FreshAclApplyResult(
    val plan: FreshAclBootstrapPlan,
    val updatedProjection: SchemaAclProjection,
)

internal data class WriterPrivilegeReport(
    val writerRoleName: String,
    val objectDifferences: List<SchemaDifference>,
    val schemaDifferences: List<SchemaDifference>,
    val relationDifferences: List<SchemaDifference>,
    val sequenceDifferences: List<SchemaDifference>,
    val functionDifferences: List<SchemaDifference>,
    val legacyConflictDiagnostics: List<LegacyConflictDiagnostic>,
    val legacyCompatibleObservations: List<AclCompatibilityObservation>,
    val migrationRoleName: String?,
    val migrationRoleObservations: List<AclCompatibilityObservation>,
    val migrationRoleDifferences: List<SchemaDifference>,
    val pendingItems: List<PendingAclItem>,
) {
    val allWriterDifferences: List<SchemaDifference>
        get() = objectDifferences +
            schemaDifferences +
            relationDifferences +
            sequenceDifferences +
            functionDifferences

    val isWriterValid: Boolean
        get() = allWriterDifferences.isEmpty()

    fun formatSummary(schemaName: String): String =
        formatAclDifferencesSummary(
            header = "Runtime writer '$writerRoleName' privilege verification failed on schema '$schemaName'",
            differences = allWriterDifferences,
        )
}

internal data class FullAclMatrixReport(
    val readerReport: ReaderPrivilegeReport,
    val writerReport: WriterPrivilegeReport,
    val legacyConflictDiagnostics: List<LegacyConflictDiagnostic>,
    val pendingItems: List<PendingAclItem>,
    val closureDifferences: List<SchemaDifference> = emptyList(),
) {
    val allDifferences: List<SchemaDifference>
        get() = readerReport.allDifferences + writerReport.allWriterDifferences + closureDifferences

    val isValid: Boolean
        get() = readerReport.isValid && writerReport.isWriterValid && closureDifferences.isEmpty()

    fun formatSummary(schemaName: String): String =
        formatAclDifferencesSummary(
            header = "Full ACL matrix verification failed for writer '${writerReport.writerRoleName}' on schema '$schemaName'",
            differences = allDifferences,
        )
}

/**
 * Dedicated per-object privilege verification report scoped strictly to `schema_version` (DBXYZ §3):
 * - Single-role owner (`pg_has_role(writer, owner, 'USAGE')`) is legal unless explicitly invoked in
 *   split-role mode with a `SUPERUSER` writer.
 * - Split-role non-owner writer must hold per-object `SELECT` only (direct or inherited non-`PUBLIC`
 *   grant; zero write/DDL/column write privileges; zero `SET ROLE`, `ADMIN`, privileged role
 *   attribute, privileged built-in role, or unauthorized `SECURITY DEFINER` escalation paths).
 * - `PUBLIC`, default `kodex_sql_ro` (when present), optional `customReadOnlyRole`, and any
 *   unrelated non-owner role must hold zero table, column, and `pg_default_acl` privileges on
 *   `schema_version`, with zero `WITH GRANT OPTION` (`is_grantable`) entries.
 */
internal data class SchemaVersionPrivilegeReport(
    val writerRoleName: String,
    val isSingleRoleOwner: Boolean,
    val objectDifferences: List<SchemaDifference>,
    val publicDifferences: List<SchemaDifference>,
    val grantableDifferences: List<SchemaDifference>,
    val readerDifferences: List<SchemaDifference>,
    val writerDifferences: List<SchemaDifference>,
    val closureDifferences: List<SchemaDifference>,
    val defaultAclDifferences: List<SchemaDifference>,
    val escalationDifferences: List<SchemaDifference>,
) {
    val allDifferences: List<SchemaDifference>
        get() = objectDifferences +
            publicDifferences +
            grantableDifferences +
            readerDifferences +
            writerDifferences +
            closureDifferences +
            defaultAclDifferences +
            escalationDifferences

    val isValid: Boolean
        get() = allDifferences.isEmpty()

    fun formatSummary(schemaName: String): String =
        formatAclDifferencesSummary(
            header = "schema_version per-object privilege verification failed for writer '$writerRoleName' on schema '$schemaName'",
            differences = allDifferences,
        )
}

/**
 * Independent pure matrix, `aclexplode` closure, and diagnostics for non-owner runtime writer
 * (`app_role`) privileges and fresh-database grant rules, incorporating `#3477:114475` /
 * `#11078:4265:2` (question 12) and kanban L37-L43:
 * - Existing 4 trigger functions `EXECUTE` and 6 non-audit sequences `UPDATE`:
 *   NOT granted on fresh empty databases; OPTIONAL on existing non-owner runtime writers
 *   (presence or absence alone never produces a difference or startup rejection).
 * - 3 historical read-only functions (`agent_history_position`, `agent_history_frontier`,
 *   `is_public_agent_commit`): runtime writer MUST have effective `EXECUTE` without requiring
 *   a direct `GRANT`, without relying on `PUBLIC`, and without substituting the migrator role.
 *   Optional `migrationRole` is diagnosed separately.
 * - Decided bans remain enforced diagnostically (audit sequence forbids `UPDATE`; 2 R5
 *   `SECURITY DEFINER` projection initializers forbid `EXECUTE`; retired R5 M4 legacy projection
 *   relations `catalog_owner_revision`/`subagent_directory` and all 7 retired legacy functions
 *   are rejected unconditionally; `schema_version` (`SELECT` only), `projection_lane` (`SELECT, UPDATE`),
 *   `projection_change` (`SELECT, INSERT, DELETE`), `cloud_admin_audit_logs`, `cloud_system_policy`,
 *   `agent_frozen_outcomes`, and writable business tables keep their decided boundaries).
 * - `aclexplode` unknown-grantee closure ([verifyAclClosure] / [verifyFullMatrix]) aligns with
 *   `cloud-v29-verify.sql:81-98` and kanban L42: schema `CREATE` allows only owners/superusers;
 *   private relations, sequences, and non-reader functions allow only owners or authorized writers
 *   within their privilege upper bounds; 5 public relations and 5 reader/policy functions accept
 *   safe non-privileged readers when `customReadOnlyRole == null` ([ReaderClosureMode.ALLOW_SAFE_NON_PRIVILEGED_READERS])
 *   and enforce the explicit reader whitelist in [ReaderClosureMode.STRICT_WHITELIST].
 * - Conflicts with decided zero-privilege rules only produce read-only [LegacyConflictDiagnostic]
 *   records requiring separately approved explicit maintenance, dependency checks, convergence,
 *   and ACL reread — never startup/verify-only privilege mutation or automatic exemption.
 *
 * Ownership & scope boundaries (`#3788:37013` and `#3477:15151` resolved items cleared from [pendingItems]):
 * - Only the 4 v29 functions keep hard startup `proowner == users.relowner` in `SchemaCodeContract.kt`;
 *   the other 9 managed functions use per-object `pg_has_role(roleOid, proowner, 'USAGE')` via
 *   [SchemaAclProjection], separating effective `EXECUTE` and ACL verification from co-created
 *   relation provenance (never adding new startup equalities, never reversing membership, never
 *   using `current_user = ?` or single-table shortcuts).
 * - `FO30` (`agent_frozen_outcomes` and its validator functions) remains unapproved and is kept
 *   explicitly in [pendingItems] (never removed).
 * - Verification functions perform no DDL or SQL; fresh empty-schema ACL application lives
 *   strictly in [SchemaAclFreshInitializer] and is never called from startup or verify-only paths.
 */
internal object SchemaWriterPrivileges {
    private const val SchemaVersionRelation: String = "schema_version"
    private const val ProjectionLaneRelation: String = "projection_lane"
    private const val ProjectionChangeRelation: String = "projection_change"
    private const val CloudAdminAuditLogsRelation: String = "cloud_admin_audit_logs"
    private const val CloudSystemPolicyRelation: String = "cloud_system_policy"
    private const val AgentFrozenOutcomesRelation: String = "agent_frozen_outcomes"
    private const val AuditSequenceName: String = "cloud_admin_audit_logs_audit_id_seq"
    private const val AgentSqlOwnerIdsSignature: String = "agent_sql_owner_ids()"

    private val SchemaVersionPrivilegedBuiltInRoles: Set<String> = setOf(
        "pg_write_all_data",
        "pg_maintain",
        "pg_execute_server_program",
        "pg_write_server_files",
        "pg_read_server_files",
        "pg_signal_backend",
    )

    private const val LegacyConflictRemediation: String =
        "Requires separately approved explicit maintenance, dependency check, convergence, and ACL reread; " +
            "do not mutate privileges or auto-exempt during startup or verify-only re-entry."

    internal val NonAuditSequenceNames: Set<String> = setOf(
        "scheduler_ticket_seq",
        "terminal_ref_seq",
        "agents_agent_id_seq",
        "schedules_schedule_id_seq",
        "agent_commits_id_seq",
        "pg_wakeup_outbox_id_seq",
    )

    internal val AuditSequenceNames: Set<String> = setOf(AuditSequenceName)

    internal val ExistingTriggerFunctionSignatures: Set<String> = setOf(
        "require_provider_label()",
        "reject_identity_change()",
        "require_agent_owner()",
        "require_schedule_root_agent()",
    )

    internal val HistoricalReadOnlyFunctionSignatures: Set<String> = ReadOnlyFunctions.toSet()

    internal val V29ValidatorFunctionSignatures: Set<String> = setOf(
        "agent_frozen_outcome_valid(jsonb)",
        "agent_pending_items_valid(jsonb,boolean)",
    )

    internal val V29PolicyAndValidatorFunctionSignatures: Set<String> =
        SchemaReaderPrivileges.PolicyFunctionSignatures.toSet() + V29ValidatorFunctionSignatures

    /** R5 §2.1 `SECURITY DEFINER` projection lane initialization trigger functions (`#11591:2887`, `#11669:541`). */
    internal val ProjectionPrivateFunctionSignatures: Set<String> = setOf(
        "init_tenant_projection_lane()",
        "init_user_projection_lanes()",
    )

    private val RequiredWriterViewNames: Set<String> =
        SchemaCodeContract.REQUIRED_VIEWS.mapTo(linkedSetOf(), SchemaCodeContract.ViewContract::name)

    private val ReadOnlyWriterRelations: Set<String> =
        setOf(SchemaVersionRelation) + RequiredWriterViewNames

    private val SpecialPrivateRelations: Set<String> = setOf(
        CloudAdminAuditLogsRelation,
        CloudSystemPolicyRelation,
        ProjectionLaneRelation,
        ProjectionChangeRelation,
        AgentFrozenOutcomesRelation,
    ) + SchemaCodeContract.RETIRED_PROJECTION_RELATIONS

    private val WritableCrudRelations: Set<String> =
        (ManagedPrivateTables - SpecialPrivateRelations) +
            (SchemaReaderPrivileges.PublicReadOnlyRelations - RequiredWriterViewNames)

    internal val relationPolicies: Map<String, RelationWriterPolicy> = buildMap {
        for (name in ReadOnlyWriterRelations.sorted()) put(name, RelationWriterPolicy.READ_ONLY_SELECT)
        put(CloudAdminAuditLogsRelation, RelationWriterPolicy.AUDIT_SELECT_INSERT)
        put(CloudSystemPolicyRelation, RelationWriterPolicy.POLICY_SELECT_UPDATE)
        put(ProjectionLaneRelation, RelationWriterPolicy.PROJECTION_LANE_SELECT_UPDATE)
        put(ProjectionChangeRelation, RelationWriterPolicy.PROJECTION_CHANGE_SELECT_INSERT_DELETE)
        put(AgentFrozenOutcomesRelation, RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL)
        for (name in WritableCrudRelations.sorted()) put(name, RelationWriterPolicy.WRITABLE_CRUD)
    }

    internal val sequencePolicies: Map<String, SequenceWriterPolicy> = buildMap {
        put(AuditSequenceName, SequenceWriterPolicy.AUDIT_USAGE_SELECT_FORBID_UPDATE)
        for (name in NonAuditSequenceNames.sorted()) put(name, SequenceWriterPolicy.NON_AUDIT_USAGE_SELECT_UPDATE_OPTIONAL)
    }

    internal val functionPolicies: Map<String, FunctionWriterPolicy> = buildMap {
        for (sig in HistoricalReadOnlyFunctionSignatures.sorted()) {
            put(sig, FunctionWriterPolicy.REQUIRE_EFFECTIVE_NON_PUBLIC_EXECUTE)
        }
        for (sig in V29PolicyAndValidatorFunctionSignatures.sorted()) {
            put(sig, FunctionWriterPolicy.REQUIRE_EFFECTIVE_NON_PUBLIC_EXECUTE)
        }
        for (sig in ProjectionPrivateFunctionSignatures.sorted()) {
            put(sig, FunctionWriterPolicy.FORBID_EXECUTE)
        }
        for (sig in ExistingTriggerFunctionSignatures.sorted()) {
            put(sig, FunctionWriterPolicy.EXISTING_TRIGGER_EXECUTE_OPTIONAL)
        }
    }

    internal val freshWriterGrantSpec: FreshWriterGrantSpec = FreshWriterGrantSpec(
        schemaPrivileges = setOf(SchemaPrivilege.USAGE),
        relationPrivileges = relationPolicies.mapValues { (_, policy) ->
            when (policy) {
                RelationWriterPolicy.READ_ONLY_SELECT -> setOf(TablePrivilege.SELECT)
                RelationWriterPolicy.AUDIT_SELECT_INSERT,
                RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL,
                -> setOf(TablePrivilege.SELECT, TablePrivilege.INSERT)
                RelationWriterPolicy.POLICY_SELECT_UPDATE,
                RelationWriterPolicy.PROJECTION_LANE_SELECT_UPDATE,
                -> setOf(TablePrivilege.SELECT, TablePrivilege.UPDATE)
                RelationWriterPolicy.PROJECTION_CHANGE_SELECT_INSERT_DELETE -> setOf(
                    TablePrivilege.SELECT,
                    TablePrivilege.INSERT,
                    TablePrivilege.DELETE,
                )
                RelationWriterPolicy.WRITABLE_CRUD -> setOf(
                    TablePrivilege.SELECT,
                    TablePrivilege.INSERT,
                    TablePrivilege.UPDATE,
                    TablePrivilege.DELETE,
                )
            }
        },
        // Fresh empty DBs grant USAGE, SELECT only; never add UPDATE on audit or non-audit sequences.
        sequencePrivileges = sequencePolicies.keys.associateWith {
            setOf(SequencePrivilege.USAGE, SequencePrivilege.SELECT)
        },
        // Fresh empty DBs grant EXECUTE only on the 3 historical + 4 v29 functions.
        functionExecuteSignatures = (HistoricalReadOnlyFunctionSignatures + V29PolicyAndValidatorFunctionSignatures)
            .toSortedSet(),
        // Fresh empty DBs do NOT grant EXECUTE on the 2 projection initializers or 4 existing trigger functions.
        functionDoNotGrantSignatures = (
            ProjectionPrivateFunctionSignatures +
                ExistingTriggerFunctionSignatures
            ).toSortedSet(),
    )

    internal val pendingItems: List<PendingAclItem> = listOf(
        PendingAclItem(
            category = "scope_gate",
            target = "FO30 (agent_frozen_outcomes and validator functions)",
            reason = "FO30 is not approved; do not remove table or validator functions.",
        ),
    )

    private val WritableCrudForbiddenTablePrivileges: Set<TablePrivilege> = setOf(
        TablePrivilege.TRUNCATE,
        TablePrivilege.REFERENCES,
        TablePrivilege.TRIGGER,
        TablePrivilege.MAINTAIN,
    )

    private val ReadOnlyForbiddenTablePrivileges: Set<TablePrivilege> =
        TablePrivilege.entries.toSet() - TablePrivilege.SELECT

    private val AuditForbiddenTablePrivileges: Set<TablePrivilege> =
        TablePrivilege.entries.toSet() - setOf(TablePrivilege.SELECT, TablePrivilege.INSERT)

    private val PolicyForbiddenTablePrivileges: Set<TablePrivilege> =
        TablePrivilege.entries.toSet() - setOf(TablePrivilege.SELECT, TablePrivilege.UPDATE)

    private val ProjectionChangeForbiddenTablePrivileges: Set<TablePrivilege> =
        TablePrivilege.entries.toSet() - setOf(TablePrivilege.SELECT, TablePrivilege.INSERT, TablePrivilege.DELETE)

    private val ProjectionChangeForbiddenColumnPrivileges: Set<ColumnPrivilege> = setOf(
        ColumnPrivilege.UPDATE,
        ColumnPrivilege.REFERENCES,
    )

    private val ReadOnlyForbiddenColumnPrivileges: Set<ColumnPrivilege> = setOf(
        ColumnPrivilege.INSERT,
        ColumnPrivilege.UPDATE,
        ColumnPrivilege.REFERENCES,
    )

    private val AuditForbiddenColumnPrivileges: Set<ColumnPrivilege> = setOf(
        ColumnPrivilege.UPDATE,
        ColumnPrivilege.REFERENCES,
    )

    private val PolicyForbiddenColumnPrivileges: Set<ColumnPrivilege> = setOf(
        ColumnPrivilege.INSERT,
        ColumnPrivilege.REFERENCES,
    )

    private val WritableCrudForbiddenColumnPrivileges: Set<ColumnPrivilege> = setOf(
        ColumnPrivilege.REFERENCES,
    )

    fun verify(
        projection: SchemaAclProjection,
        writerRoleName: String,
        migrationRoleName: String? = null,
    ): WriterPrivilegeReport {
        require(writerRoleName.isNotBlank()) { "Runtime writer role name must not be blank." }
        require('\u0000' !in writerRoleName) { "Runtime writer role name must not contain NUL bytes." }
        if (migrationRoleName != null) {
            require(migrationRoleName.isNotBlank()) { "Migration role name must not be blank." }
            require('\u0000' !in migrationRoleName) { "Migration role name must not contain NUL bytes." }
        }

        val objectDiffs = mutableListOf<SchemaDifference>()
        val schemaDiffs = mutableListOf<SchemaDifference>()
        val relationDiffs = mutableListOf<SchemaDifference>()
        val sequenceDiffs = mutableListOf<SchemaDifference>()
        val functionDiffs = mutableListOf<SchemaDifference>()
        val conflicts = mutableListOf<LegacyConflictDiagnostic>()
        val observations = mutableListOf<AclCompatibilityObservation>()
        val migrationObservations = mutableListOf<AclCompatibilityObservation>()
        val migrationDiffs = mutableListOf<SchemaDifference>()

        val writerRole = projection.rolesByName[writerRoleName]
        val writerEff = writerRole?.oid?.let(projection.rolePrivilegesByOid::get)

        if (writerRole == null) {
            val wasRequested = writerRoleName in projection.requestedRoleNames ||
                writerRoleName in projection.missingRequestedRoles ||
                writerRoleName == projection.currentUserName
            objectDiffs.diff(
                objectType = "writer_role",
                objectName = writerRoleName,
                field = if (wasRequested) "exists" else "projection_loaded",
                expected = if (wasRequested) "present" else "requested",
                actual = if (wasRequested) "missing" else "not_requested",
            )
        } else if (writerEff == null) {
            objectDiffs.diff(
                objectType = "writer_role",
                objectName = writerRoleName,
                field = "effective_privileges",
                expected = "probed",
                actual = "missing",
            )
        } else {
            verifySchemaForWriter(projection, writerRole, writerEff, schemaDiffs, conflicts, observations)
            verifyRelationsForWriter(
                projection = projection,
                role = writerRole,
                eff = writerEff,
                migrationRoleName = migrationRoleName,
                objectDiffs = objectDiffs,
                relationDiffs = relationDiffs,
                conflicts = conflicts,
                observations = observations,
            )
            verifySequencesForWriter(
                projection = projection,
                role = writerRole,
                eff = writerEff,
                objectDiffs = objectDiffs,
                sequenceDiffs = sequenceDiffs,
                conflicts = conflicts,
                observations = observations,
            )
            verifyFunctionsForWriter(
                projection = projection,
                role = writerRole,
                eff = writerEff,
                objectDiffs = objectDiffs,
                functionDiffs = functionDiffs,
                conflicts = conflicts,
                observations = observations,
            )
        }

        if (migrationRoleName != null) {
            diagnoseMigrationRoleSeparately(
                projection = projection,
                migrationRoleName = migrationRoleName,
                outObservations = migrationObservations,
                outDifferences = migrationDiffs,
            )
        }

        return WriterPrivilegeReport(
            writerRoleName = writerRoleName,
            objectDifferences = objectDiffs,
            schemaDifferences = schemaDiffs,
            relationDifferences = relationDiffs,
            sequenceDifferences = sequenceDiffs,
            functionDifferences = functionDiffs,
            legacyConflictDiagnostics = conflicts,
            legacyCompatibleObservations = observations,
            migrationRoleName = migrationRoleName,
            migrationRoleObservations = migrationObservations,
            migrationRoleDifferences = migrationDiffs,
            pendingItems = pendingItems,
        )
    }

    fun verifyFullMatrix(
        projection: SchemaAclProjection,
        writerRoleName: String,
        customReadOnlyRole: String? = null,
        migrationRoleName: String? = null,
        readerClosureMode: ReaderClosureMode =
            if (customReadOnlyRole != null) {
                ReaderClosureMode.STRICT_WHITELIST
            } else {
                ReaderClosureMode.ALLOW_SAFE_NON_PRIVILEGED_READERS
            },
    ): FullAclMatrixReport {
        val readerReport = SchemaReaderPrivileges.verify(projection, customReadOnlyRole)
        val writerReport = verify(projection, writerRoleName, migrationRoleName)
        val closureDifferences = verifyAclClosure(
            projection = projection,
            writerRoleName = writerRoleName,
            customReadOnlyRole = customReadOnlyRole,
            readerClosureMode = readerClosureMode,
            migrationRoleName = migrationRoleName,
        )
        val combinedConflicts = buildList {
            addAll(readerReport.publicDifferences.map(::toLegacyConflict))
            addAll(readerReport.grantableDifferences.map(::toLegacyConflict))
            addAll(readerReport.defaultReaderDifferences.map(::toLegacyConflict))
            addAll(readerReport.customReaderDifferences.map(::toLegacyConflict))
            addAll(writerReport.legacyConflictDiagnostics)
            addAll(closureDifferences.map(::toLegacyConflict))
        }
        return FullAclMatrixReport(
            readerReport = readerReport,
            writerReport = writerReport,
            legacyConflictDiagnostics = combinedConflicts,
            pendingItems = writerReport.pendingItems,
            closureDifferences = closureDifferences,
        )
    }

    /**
     * Standalone pure per-object privilege verifier scoped strictly to `schema_version` (DBXYZ §3).
     *
     * Intended for version-gate callers (e.g. `PostgresSchema.kt`, `SchemaVersionGate.kt`, offline
     * `--verify-only` and `--source` paths) that verify `schema_version` privileges independently of
     * other managed relations, without mutating privileges or inspecting unrelated cluster roles or
     * projection private tables.
     */
    fun verifySchemaVersionPrivileges(
        projection: SchemaAclProjection,
        writerRoleName: String = projection.currentUserName,
        customReadOnlyRole: String? = null,
        migrationRoleName: String? = null,
    ): SchemaVersionPrivilegeReport {
        require(writerRoleName.isNotBlank() && '\u0000' !in writerRoleName) {
            "Runtime writer role name must not be blank or contain NUL bytes."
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
        if (migrationRoleName != null) {
            require(migrationRoleName.isNotBlank() && '\u0000' !in migrationRoleName) {
                "Migration role name must not be blank or contain NUL bytes."
            }
        }

        val objectDiffs = mutableListOf<SchemaDifference>()
        val publicDiffs = mutableListOf<SchemaDifference>()
        val grantableDiffs = mutableListOf<SchemaDifference>()
        val readerDiffs = mutableListOf<SchemaDifference>()
        val writerDiffs = mutableListOf<SchemaDifference>()
        val closureDiffs = mutableListOf<SchemaDifference>()
        val defaultAclDiffs = mutableListOf<SchemaDifference>()
        val escalationDiffs = mutableListOf<SchemaDifference>()

        val rel = projection.relationsByName[SchemaVersionRelation]
        if (rel == null) {
            objectDiffs.diff("relation", SchemaVersionRelation, "exists", "present", "missing")
            return SchemaVersionPrivilegeReport(
                writerRoleName = writerRoleName,
                isSingleRoleOwner = false,
                objectDifferences = objectDiffs,
                publicDifferences = publicDiffs,
                grantableDifferences = grantableDiffs,
                readerDifferences = readerDiffs,
                writerDifferences = writerDiffs,
                closureDifferences = closureDiffs,
                defaultAclDifferences = defaultAclDiffs,
                escalationDifferences = escalationDiffs,
            )
        }
        if (rel.kind != "r") {
            objectDiffs.diff("relation", SchemaVersionRelation, "relkind", "r", rel.kind)
        }
        if (rel.ownerOid !in projection.rolesByOid) {
            objectDiffs.diff(
                "relation",
                SchemaVersionRelation,
                "owner",
                "existing role in pg_roles",
                "missing role oid=${rel.ownerOid}",
            )
        }

        val allowedTablePrivs = relevantTablePrivileges(projection.supportsMaintainPrivilege)

        // 1. PUBLIC & WITH GRANT OPTION on schema_version table/column ACL, default ACL, and SECURITY DEFINER.
        val publicEff = projection.publicPrivileges.relationPrivileges[rel.oid]
        if (publicEff == null) {
            publicDiffs.diff("relation_acl", SchemaVersionRelation, "effective_privileges[PUBLIC]", "probed", "missing")
        } else {
            val effTable = publicEff.tablePrivileges.intersect(allowedTablePrivs)
            if (effTable.isNotEmpty()) {
                publicDiffs.diff(
                    "relation_acl",
                    SchemaVersionRelation,
                    "effective_table_privileges[PUBLIC]",
                    "none",
                    formatPrivileges(effTable),
                )
            }
            if (publicEff.anyColumnPrivileges.isNotEmpty()) {
                publicDiffs.diff(
                    "relation_acl",
                    SchemaVersionRelation,
                    "effective_any_column_privileges[PUBLIC]",
                    "none",
                    formatPrivileges(publicEff.anyColumnPrivileges),
                )
            }
            if (publicEff.columnPrivileges.isNotEmpty()) {
                publicDiffs.diff(
                    "relation_acl",
                    SchemaVersionRelation,
                    "effective_column_privileges[PUBLIC]",
                    "none",
                    formatColumnPrivileges(publicEff.columnPrivileges),
                )
            }
        }
        for (entry in rel.aclEntries) {
            if (entry.isPublic) {
                publicDiffs.diff("relation_acl", SchemaVersionRelation, "acl_entry[PUBLIC]", "absent", formatAclEntry(projection, entry))
            }
            if (entry.isGrantable) {
                grantableDiffs.diff("relation_acl", SchemaVersionRelation, "is_grantable", "false", formatAclEntry(projection, entry))
            }
        }
        for (colEntry in rel.columnAclEntries) {
            val targetName = "${rel.name}.${colEntry.columnName}"
            if (colEntry.grant.isPublic) {
                publicDiffs.diff("column_acl", targetName, "acl_entry[PUBLIC]", "absent", formatAclEntry(projection, colEntry.grant))
            }
            if (colEntry.grant.isGrantable) {
                grantableDiffs.diff("column_acl", targetName, "is_grantable", "false", formatAclEntry(projection, colEntry.grant))
            }
        }
        verifySchemaVersionPublicAndGrantableDefaultAcls(
            projection = projection,
            schemaVersionRel = rel,
            publicDiffs = publicDiffs,
            grantableDiffs = grantableDiffs,
            migrationRoleName = migrationRoleName,
        )
        verifySchemaVersionPublicSecurityDefinerEscalation(
            projection = projection,
            schemaVersionRel = rel,
            publicDiffs = publicDiffs,
            skipKnownForbiddenFunctions = false,
        )

        // 2. Default kodex_sql_ro (when present) and optional customReadOnlyRole: zero access + no escalation.
        val defaultReader = projection.defaultReaderRole
        if (defaultReader == null) {
            val loadedDefault = projection.includeDefaultReaderIfPresent ||
                DefaultReadOnlyRoleName in projection.requestedRoleNames
            if (!loadedDefault) {
                readerDiffs.diff(
                    "reader_role[default]",
                    DefaultReadOnlyRoleName,
                    "projection_loaded",
                    "includeDefaultReaderIfPresent=true or requested",
                    "not_loaded",
                )
            }
        } else {
            verifyReaderHasNoSchemaVersionPrivileges(
                projection = projection,
                roleKindLabel = "reader_role[default]",
                readerRole = defaultReader,
                schemaVersionRel = rel,
                allowedTablePrivs = allowedTablePrivs,
                migrationRoleName = migrationRoleName,
                readerDiffs = readerDiffs,
                defaultAclDiffs = defaultAclDiffs,
                escalationDiffs = escalationDiffs,
            )
        }
        if (customReadOnlyRole != null) {
            val customReader = projection.rolesByName[customReadOnlyRole]
            if (customReader == null) {
                val wasRequested = customReadOnlyRole in projection.requestedRoleNames ||
                    customReadOnlyRole in projection.missingRequestedRoles ||
                    (customReadOnlyRole == DefaultReadOnlyRoleName && projection.includeDefaultReaderIfPresent)
                readerDiffs.diff(
                    "reader_role[custom]",
                    customReadOnlyRole,
                    if (wasRequested) "exists" else "projection_loaded",
                    if (wasRequested) "present" else "requested",
                    if (wasRequested) "missing" else "not_requested",
                )
            } else {
                verifyReaderHasNoSchemaVersionPrivileges(
                    projection = projection,
                    roleKindLabel = "reader_role[custom]",
                    readerRole = customReader,
                    schemaVersionRel = rel,
                    allowedTablePrivs = allowedTablePrivs,
                    migrationRoleName = migrationRoleName,
                    readerDiffs = readerDiffs,
                    defaultAclDiffs = defaultAclDiffs,
                    escalationDiffs = escalationDiffs,
                )
            }
        }

        // 3. Runtime writer role: single-role owner legal; split-role non-owner SELECT only + escalation checks.
        val writerRole = projection.rolesByName[writerRoleName]
        val writerEff = writerRole?.oid?.let(projection.rolePrivilegesByOid::get)
        if (writerRole == null) {
            val wasRequested = writerRoleName in projection.requestedRoleNames ||
                writerRoleName in projection.missingRequestedRoles ||
                writerRoleName == projection.currentUserName
            objectDiffs.diff(
                "writer_role",
                writerRoleName,
                if (wasRequested) "exists" else "projection_loaded",
                if (wasRequested) "present" else "requested",
                if (wasRequested) "missing" else "not_requested",
            )
            return SchemaVersionPrivilegeReport(
                writerRoleName = writerRoleName,
                isSingleRoleOwner = false,
                objectDifferences = objectDiffs,
                publicDifferences = publicDiffs,
                grantableDifferences = grantableDiffs,
                readerDifferences = readerDiffs,
                writerDifferences = writerDiffs,
                closureDifferences = closureDiffs,
                defaultAclDifferences = defaultAclDiffs,
                escalationDifferences = escalationDiffs,
            )
        }
        val isExplicitSplitRole = migrationRoleName != null && migrationRoleName != writerRole.name
        val isSingleRoleOwner = !isExplicitSplitRole && projection.isRelationOwner(writerRole.oid, rel.oid)
        if (writerEff == null) {
            objectDiffs.diff("writer_role", writerRoleName, "effective_privileges", "probed", "missing")
        } else {
            if (isExplicitSplitRole && writerRole.isSuperuser) {
                escalationDiffs.diff(
                    "schema_version_escalation",
                    "${writerRole.name}:$SchemaVersionRelation",
                    "split_role_privileged_attributes",
                    "non-superuser split-role runtime writer",
                    "SUPERUSER",
                )
            }
            if (!projection.isRelationOwner(writerRole.oid, rel.oid)) {
                val label = "${writerRole.name}:$SchemaVersionRelation"
                val relEff = writerEff.relationPrivileges[rel.oid]
                val tablePrivs = relEff?.tablePrivileges.orEmpty().intersect(allowedTablePrivs)
                if (TablePrivilege.SELECT !in tablePrivs) {
                    writerDiffs.diff("writer_role", label, "table_privileges", "SELECT", formatPrivileges(tablePrivs))
                } else if (!hasNonPublicSelectAclFor(projection, rel, writerRole)) {
                    writerDiffs.diff(
                        "writer_role",
                        label,
                        "table_privileges_source",
                        "per-object non-PUBLIC SELECT grant (direct or inherited via USAGE)",
                        "unattributed_or_PUBLIC_or_cluster_bypass",
                    )
                }
                val forbiddenTable = tablePrivs.intersect(ReadOnlyForbiddenTablePrivileges.intersect(allowedTablePrivs))
                if (forbiddenTable.isNotEmpty()) {
                    writerDiffs.diff(
                        "writer_role",
                        label,
                        "forbidden_table_privileges",
                        "none of ${formatPrivileges(ReadOnlyForbiddenTablePrivileges.intersect(allowedTablePrivs))}",
                        formatPrivileges(forbiddenTable),
                    )
                }
                val forbiddenAnyCols = relEff?.anyColumnPrivileges.orEmpty().intersect(ReadOnlyForbiddenColumnPrivileges)
                if (forbiddenAnyCols.isNotEmpty()) {
                    writerDiffs.diff(
                        "writer_role",
                        label,
                        "forbidden_any_column_privileges",
                        "none of ${formatPrivileges(ReadOnlyForbiddenColumnPrivileges)}",
                        formatPrivileges(forbiddenAnyCols),
                    )
                }
                val forbiddenCols = relEff?.columnPrivileges.orEmpty()
                    .mapValues { (_, privs) -> privs.intersect(ReadOnlyForbiddenColumnPrivileges) }
                    .filterValues { it.isNotEmpty() }
                if (forbiddenCols.isNotEmpty()) {
                    writerDiffs.diff(
                        "writer_role",
                        label,
                        "forbidden_column_privileges",
                        "none of ${formatPrivileges(ReadOnlyForbiddenColumnPrivileges)}",
                        formatColumnPrivileges(forbiddenCols),
                    )
                }
                verifySplitRoleSchemaVersionEscalation(
                    projection = projection,
                    schemaVersionRel = rel,
                    writerRole = writerRole,
                    writerEff = writerEff,
                    outDiffs = escalationDiffs,
                    skipKnownForbiddenFunctions = false,
                )
            }
        }

        // 4. Non-PUBLIC table/column ACL grantee closure strictly on schema_version.
        val writerAllowedTable = setOf(TablePrivilege.SELECT.name)
        val writerAllowedColumn = setOf(ColumnPrivilege.SELECT.name)
        for (entry in rel.aclEntries) {
            if (entry.isPublic) continue
            verifySchemaVersionGranteeClosureEntry(
                projection = projection,
                rel = rel,
                writerRole = writerRole,
                customReadOnlyRole = customReadOnlyRole,
                targetName = rel.name,
                fieldPrefix = "private_relation",
                allowedWriterPrivs = writerAllowedTable,
                entry = entry,
                diffs = closureDiffs,
            )
        }
        for (colEntry in rel.columnAclEntries) {
            if (colEntry.grant.isPublic) continue
            verifySchemaVersionGranteeClosureEntry(
                projection = projection,
                rel = rel,
                writerRole = writerRole,
                customReadOnlyRole = customReadOnlyRole,
                targetName = "${rel.name}.${colEntry.columnName}",
                fieldPrefix = "private_column",
                allowedWriterPrivs = writerAllowedColumn,
                entry = colEntry.grant,
                diffs = closureDiffs,
            )
        }

        // 5. Non-PUBLIC default privileges (pg_default_acl, defaclobjtype = 'r') closure for schema_version.
        verifySchemaVersionDefaultAclClosure(
            projection = projection,
            schemaVersionRel = rel,
            writerRole = writerRole,
            customReadOnlyRole = customReadOnlyRole,
            migrationRoleName = migrationRoleName,
            diffs = defaultAclDiffs,
        )

        return SchemaVersionPrivilegeReport(
            writerRoleName = writerRoleName,
            isSingleRoleOwner = isSingleRoleOwner,
            objectDifferences = objectDiffs,
            publicDifferences = publicDiffs,
            grantableDifferences = grantableDiffs,
            readerDifferences = readerDiffs,
            writerDifferences = writerDiffs,
            closureDifferences = closureDiffs,
            defaultAclDifferences = defaultAclDiffs,
            escalationDifferences = escalationDiffs,
        )
    }

    /**
     * Pure `aclexplode` unknown-grantee closure check across target schema `CREATE`, all managed
     * private relations (table & column ACL), the 5 public relations (table & column ACL), all
     * target-schema sequences, and all managed functions.
     *
     * Aligns with `cloud-v29-verify.sql:81-98` and kanban L42:
     * - `PUBLIC` and `is_grantable` entries are reported by [SchemaReaderPrivileges.verify] and
     *   combined in [verifyFullMatrix]; this verifier enforces non-`PUBLIC` grantee authorization
     *   and per-entry privilege upper bounds.
     * - Never uses `current_user = ?` shortcuts and never uses `pg_has_role(superuser, target, 'USAGE')`
     *   to authorize third-party grantees.
     */
    fun verifyAclClosure(
        projection: SchemaAclProjection,
        writerRoleName: String,
        customReadOnlyRole: String? = null,
        readerClosureMode: ReaderClosureMode =
            if (customReadOnlyRole != null) {
                ReaderClosureMode.STRICT_WHITELIST
            } else {
                ReaderClosureMode.ALLOW_SAFE_NON_PRIVILEGED_READERS
            },
        migrationRoleName: String? = null,
    ): List<SchemaDifference> {
        require(writerRoleName.isNotBlank()) { "Runtime writer role name must not be blank." }
        require('\u0000' !in writerRoleName) { "Runtime writer role name must not contain NUL bytes." }
        if (customReadOnlyRole != null) {
            require(customReadOnlyRole.isNotBlank()) { "Custom read-only role name must not be blank." }
            require('\u0000' !in customReadOnlyRole) { "Custom read-only role name must not contain NUL bytes." }
        }

        val diffs = mutableListOf<SchemaDifference>()
        val writerRole = projection.rolesByName[writerRoleName]
        val publicRelations = SchemaReaderPrivileges.PublicReadOnlyRelations
            .sorted()
            .mapNotNull(projection.relationsByName::get)
        val privateRelations = (relationPolicies.keys - SchemaReaderPrivileges.PublicReadOnlyRelations)
            .sorted()
            .mapNotNull(projection.relationsByName::get)
        val allSequences = projection.sequencesByName.values.sortedBy(RelationAcl::name)
        val resolvedFunctions = resolveManagedFunctionPolicies(projection)
        val agentsRelation = projection.relationsByName["agents"]

        // Unconditionally reject retired R5 M4 legacy projection relations and functions if still present.
        for (retiredName in SchemaCodeContract.RETIRED_PROJECTION_RELATIONS.sorted()) {
            val rel = projection.relationsByName[retiredName] ?: continue
            diffs.diff(
                objectType = "acl_closure",
                objectName = retiredName,
                field = "retired_relation",
                expected = "absent (retired under R5 M4)",
                actual = "present (relkind=${rel.kind})",
            )
        }
        for (fn in projection.functionsByOid.values.sortedWith(compareBy(FunctionAcl::name, FunctionAcl::identityArguments, FunctionAcl::oid))) {
            if (fn.name in SchemaCodeContract.RETIRED_FUNCTION_NAMES) {
                diffs.diff(
                    objectType = "acl_closure",
                    objectName = "${fn.name}(${fn.identityArguments})",
                    field = "retired_function",
                    expected = "absent (retired under R5 M4)",
                    actual = "present",
                )
            }
        }

        // 1. Schema CREATE closure: only superusers or schema owners via pg_has_role(..., 'USAGE').
        for (entry in projection.schema.aclEntries) {
            if (entry.isPublic) continue
            if (entry.privilegeType == SchemaPrivilege.USAGE.name) continue
            val granteeRole = projection.rolesByOid[entry.granteeOid]
            val allowed = granteeRole != null &&
                !isNamedReaderRole(granteeRole, customReadOnlyRole) &&
                (granteeRole.isSuperuser || projection.isSchemaOwner(granteeRole.oid))
            if (!allowed) {
                diffs.diff(
                    objectType = "acl_closure",
                    objectName = projection.schema.schemaName,
                    field = "schema_acl_grantee",
                    expected = "schema owner or superuser only for ${entry.privilegeType}",
                    actual = formatAclEntry(projection, entry),
                )
            }
        }

        if (writerRole == null) {
            diffs.diff(
                objectType = "acl_closure",
                objectName = writerRoleName,
                field = "writer_role",
                expected = "present in projection for aclexplode closure",
                actual = "missing",
            )
            return diffs
        }

        val allowedTablePrivs = relevantTablePrivileges(projection.supportsMaintainPrivilege)
        val nonSelectAllowedTablePrivs = allowedTablePrivs - TablePrivilege.SELECT
        val safeReaderCache = mutableMapOf<Long, Boolean>()

        fun isSafeThirdPartyReader(role: RoleProjection): Boolean = safeReaderCache.getOrPut(role.oid) {
            if (SchemaReaderPrivileges.collectUnsafeReaderAttributes(role).isNotEmpty()) return@getOrPut false
            if (projection.isSchemaOwner(role.oid)) return@getOrPut false
            val allNonSequenceRelations = projection.relationsByOid.values.filter { it.kind != "S" }
            val allNonPublicRelations = allNonSequenceRelations.filter {
                it.name !in SchemaReaderPrivileges.PublicReadOnlyRelations
            }
            if (allNonSequenceRelations.any { projection.isRelationOwner(role.oid, it.oid) }) return@getOrPut false
            if (allSequences.any { projection.isSequenceOwner(role.oid, it.oid) }) return@getOrPut false
            if (projection.functionsByOid.values.any { projection.isFunctionOwner(role.oid, it.oid) }) {
                return@getOrPut false
            }
            val eff = projection.rolePrivilegesByOid[role.oid] ?: return@getOrPut false
            if (SchemaPrivilege.CREATE in eff.schemaPrivileges) return@getOrPut false
            for (privRel in allNonPublicRelations) {
                val relEff = eff.relationPrivileges[privRel.oid] ?: continue
                if (relEff.tablePrivileges.intersect(allowedTablePrivs).isNotEmpty()) return@getOrPut false
                if (relEff.anyColumnPrivileges.isNotEmpty() || relEff.columnPrivileges.isNotEmpty()) return@getOrPut false
            }
            for (seq in allSequences) {
                if (eff.sequencePrivileges[seq.oid].orEmpty().isNotEmpty()) return@getOrPut false
            }
            val allowedReaderFnOids = resolvedFunctions.values
                .filter { (fn, _) -> fn.regSignature in SchemaReaderPrivileges.ReaderAllowedFunctionSignatures }
                .mapTo(HashSet()) { (fn, _) -> fn.oid }
            for (fn in projection.functionsByOid.values) {
                if (fn.oid in allowedReaderFnOids) continue
                if (FunctionPrivilege.EXECUTE in eff.functionPrivileges[fn.oid].orEmpty()) return@getOrPut false
            }
            for (pubRel in publicRelations) {
                val relEff = eff.relationPrivileges[pubRel.oid] ?: continue
                if (relEff.tablePrivileges.intersect(nonSelectAllowedTablePrivs).isNotEmpty()) return@getOrPut false
                if (relEff.anyColumnPrivileges.any { it != ColumnPrivilege.SELECT }) return@getOrPut false
                if (relEff.columnPrivileges.values.any { privs -> privs.any { it != ColumnPrivilege.SELECT } }) {
                    return@getOrPut false
                }
            }
            true
        }

        fun isAuthorizedReader(role: RoleProjection, requireAgentsSelect: Boolean): Boolean {
            val isExplicitReader = isNamedReaderRole(role, customReadOnlyRole)
            val roleAllowed = when (readerClosureMode) {
                ReaderClosureMode.STRICT_WHITELIST -> isExplicitReader
                ReaderClosureMode.ALLOW_SAFE_NON_PRIVILEGED_READERS -> isExplicitReader || isSafeThirdPartyReader(role)
            }
            if (!roleAllowed) return false
            if (requireAgentsSelect && !isExplicitReader) {
                val agentsOid = agentsRelation?.oid ?: return false
                val eff = projection.rolePrivilegesByOid[role.oid] ?: return false
                if (TablePrivilege.SELECT !in eff.relationPrivileges[agentsOid]?.tablePrivileges.orEmpty()) {
                    return false
                }
            }
            return true
        }

        // 2. Managed private relations: owner or authorized writer within policy upper bound only.
        for (rel in privateRelations) {
            val policy = relationPolicies.getValue(rel.name)
            val writerAllowedTable = allowedWriterTablePrivilegeNames(policy)
            val writerAllowedColumn = allowedWriterColumnPrivilegeNames(policy)

            for (entry in rel.aclEntries) {
                if (entry.isPublic) continue
                val grantee = projection.rolesByOid[entry.granteeOid]
                if (grantee == null) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = rel.name,
                        field = "private_relation_grantee",
                        expected = "existing owner or authorized writer only",
                        actual = formatAclEntry(projection, entry),
                    )
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isRelationOwner(grantee.oid, rel.oid)) continue
                if (isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole)) {
                    if (entry.privilegeType !in writerAllowedTable) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = rel.name,
                            field = "private_relation_writer_bound",
                            expected = formatAllowedPrivilegeNames(writerAllowedTable),
                            actual = formatAclEntry(projection, entry),
                        )
                    }
                } else {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = rel.name,
                        field = "private_relation_grantee",
                        expected = "owner or authorized writer '$writerRoleName' only",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }

            for (colEntry in rel.columnAclEntries) {
                if (colEntry.grant.isPublic) continue
                val targetName = "${rel.name}.${colEntry.columnName}"
                if (policy == RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "private_column_acl",
                        expected = "no explicit column ACL on $AgentFrozenOutcomesRelation",
                        actual = formatAclEntry(projection, colEntry.grant),
                    )
                    continue
                }
                val grantee = projection.rolesByOid[colEntry.grant.granteeOid]
                if (grantee == null) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "private_column_grantee",
                        expected = "existing owner or authorized writer only",
                        actual = formatAclEntry(projection, colEntry.grant),
                    )
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isRelationOwner(grantee.oid, rel.oid)) continue
                if (isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole)) {
                    if (colEntry.grant.privilegeType !in writerAllowedColumn) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = targetName,
                            field = "private_column_writer_bound",
                            expected = formatAllowedPrivilegeNames(writerAllowedColumn),
                            actual = formatAclEntry(projection, colEntry.grant),
                        )
                    }
                } else {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "private_column_grantee",
                        expected = "owner or authorized writer '$writerRoleName' only",
                        actual = formatAclEntry(projection, colEntry.grant),
                    )
                }
            }
        }

        // 3. 5 public read-only relations: owner, authorized writer (within bound), or authorized reader (SELECT only).
        for (rel in publicRelations) {
            val policy = relationPolicies.getValue(rel.name)
            val writerAllowedTable = allowedWriterTablePrivilegeNames(policy)
            val writerAllowedColumn = allowedWriterColumnPrivilegeNames(policy)

            for (entry in rel.aclEntries) {
                if (entry.isPublic) continue
                val grantee = projection.rolesByOid[entry.granteeOid]
                if (grantee == null) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = rel.name,
                        field = "public_relation_grantee",
                        expected = "existing owner, authorized writer, or authorized reader only",
                        actual = formatAclEntry(projection, entry),
                    )
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isRelationOwner(grantee.oid, rel.oid)) continue
                if (isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole)) {
                    if (entry.privilegeType !in writerAllowedTable) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = rel.name,
                            field = "public_relation_writer_bound",
                            expected = formatAllowedPrivilegeNames(writerAllowedTable),
                            actual = formatAclEntry(projection, entry),
                        )
                    }
                } else if (isAuthorizedReader(grantee, requireAgentsSelect = false)) {
                    if (entry.privilegeType != TablePrivilege.SELECT.name) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = rel.name,
                            field = "public_relation_reader_bound",
                            expected = "SELECT only",
                            actual = formatAclEntry(projection, entry),
                        )
                    }
                } else {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = rel.name,
                        field = "public_relation_grantee",
                        expected = formatExpectedPublicReaderClosure(writerRoleName, customReadOnlyRole, readerClosureMode),
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }

            for (colEntry in rel.columnAclEntries) {
                if (colEntry.grant.isPublic) continue
                val targetName = "${rel.name}.${colEntry.columnName}"
                val grantee = projection.rolesByOid[colEntry.grant.granteeOid]
                if (grantee == null) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "public_column_grantee",
                        expected = "existing owner, authorized writer, or authorized reader only",
                        actual = formatAclEntry(projection, colEntry.grant),
                    )
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isRelationOwner(grantee.oid, rel.oid)) continue
                if (isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole)) {
                    if (colEntry.grant.privilegeType !in writerAllowedColumn) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = targetName,
                            field = "public_column_writer_bound",
                            expected = formatAllowedPrivilegeNames(writerAllowedColumn),
                            actual = formatAclEntry(projection, colEntry.grant),
                        )
                    }
                } else if (isAuthorizedReader(grantee, requireAgentsSelect = false)) {
                    if (colEntry.grant.privilegeType != ColumnPrivilege.SELECT.name) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = targetName,
                            field = "public_column_reader_bound",
                            expected = "SELECT only",
                            actual = formatAclEntry(projection, colEntry.grant),
                        )
                    }
                } else {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "public_column_grantee",
                        expected = formatExpectedPublicReaderClosure(writerRoleName, customReadOnlyRole, readerClosureMode),
                        actual = formatAclEntry(projection, colEntry.grant),
                    )
                }
            }
        }

        // 4. Sequences: owner or authorized writer (respecting audit vs Q12 non-audit UPDATE boundary).
        for (seq in allSequences) {
            val policy = sequencePolicies[seq.name]
            val writerAllowedSeqPrivs = when (policy) {
                SequenceWriterPolicy.AUDIT_USAGE_SELECT_FORBID_UPDATE -> setOf(
                    SequencePrivilege.USAGE.name,
                    SequencePrivilege.SELECT.name,
                )
                SequenceWriterPolicy.NON_AUDIT_USAGE_SELECT_UPDATE_OPTIONAL -> setOf(
                    SequencePrivilege.USAGE.name,
                    SequencePrivilege.SELECT.name,
                    SequencePrivilege.UPDATE.name,
                )
                null -> emptySet()
            }

            for (entry in seq.aclEntries) {
                if (entry.isPublic) continue
                val grantee = projection.rolesByOid[entry.granteeOid]
                if (grantee == null) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = seq.name,
                        field = "sequence_grantee",
                        expected = "existing owner or authorized writer only",
                        actual = formatAclEntry(projection, entry),
                    )
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isSequenceOwner(grantee.oid, seq.oid)) continue
                if (policy != null && isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole)) {
                    if (entry.privilegeType !in writerAllowedSeqPrivs) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = seq.name,
                            field = "sequence_writer_bound",
                            expected = formatAllowedPrivilegeNames(writerAllowedSeqPrivs),
                            actual = formatAclEntry(projection, entry),
                        )
                    }
                } else {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = seq.name,
                        field = "sequence_grantee",
                        expected = "owner or authorized writer '$writerRoleName' only",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }

        // 5. Managed functions: enforce per-function closure across reader/policy, v29 validators,
        //    existing triggers (Q12 optional for writer), and R5 SECURITY DEFINER projection initializers (owner only).
        for ((fn, policy) in resolvedFunctions.values) {
            val fnLabel = "${fn.name}(${fn.identityArguments})"
            val isReaderAllowedFn = fn.regSignature in SchemaReaderPrivileges.ReaderAllowedFunctionSignatures
            val isV29PolicyFn = fn.regSignature in SchemaReaderPrivileges.PolicyFunctionSignatures

            for (entry in fn.aclEntries) {
                if (entry.isPublic) continue
                val grantee = projection.rolesByOid[entry.granteeOid]
                if (grantee == null) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = fnLabel,
                        field = "function_grantee",
                        expected = "existing authorized role only",
                        actual = formatAclEntry(projection, entry),
                    )
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isFunctionOwner(grantee.oid, fn.oid)) continue

                val privOk = entry.privilegeType == FunctionPrivilege.EXECUTE.name
                val granteeAllowed = when {
                    !privOk -> false
                    policy == FunctionWriterPolicy.FORBID_EXECUTE -> false
                    isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole) -> true
                    isReaderAllowedFn && isAuthorizedReader(grantee, requireAgentsSelect = isV29PolicyFn) -> true
                    else -> false
                }
                if (!granteeAllowed) {
                    val expected = when {
                        policy == FunctionWriterPolicy.FORBID_EXECUTE -> "function owner only"
                        isReaderAllowedFn ->
                            formatExpectedPublicReaderClosure(writerRoleName, customReadOnlyRole, readerClosureMode) +
                                " (EXECUTE only)"
                        else -> "function owner or authorized writer '$writerRoleName' only (EXECUTE)"
                    }
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = fnLabel,
                        field = "function_grantee",
                        expected = expected,
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }

        // 6. Default privileges (pg_default_acl, defaclobjtype IN ('r', 'f')) non-PUBLIC closure for
        //    schema_version, projection_lane, projection_change, and projection initializers (DBXYZ §3, R5 M4).
        verifyProtectedDefaultAclClosure(
            projection = projection,
            writerRole = writerRole,
            customReadOnlyRole = customReadOnlyRole,
            migrationRoleName = migrationRoleName,
            diffs = diffs,
        )

        return diffs
    }

    /**
     * Verifies BOTH raw ACL entries and effective privileges for every runtime-subset extra object
     * accepted under RMF38 §1 Rules #1, #3, and #4:
     * - Extra columns (Rule #1): zero `PUBLIC`, zero `is_grantable`, zero newly granted reader
     *   privileges (and zero column privileges on private tables or non-SELECT on public tables).
     * - Extra private tables (Rule #3): zero `PUBLIC`, zero `is_grantable`, zero reader privileges
     *   (default, custom, or third-party), and non-owner access limited strictly to the actual
     *   runtime writer within CRUD (`SELECT/INSERT/UPDATE/DELETE` table, `SELECT/INSERT/UPDATE` col).
     * - Extra `kodex_expand_` trigger functions (Rule #4): zero `PUBLIC` `EXECUTE`, zero
     *   `is_grantable`, zero non-owner `EXECUTE` (raw ACL AND effective across all probed roles,
     *   including readers and non-owner runtime writer).
     */
    fun verifyExtraObjectPrivileges(
        projection: SchemaAclProjection,
        acceptedExtras: AcceptedRuntimeSubsetExtras,
        writerRoleName: String,
        customReadOnlyRole: String? = null,
    ): List<SchemaDifference> {
        if (
            acceptedExtras.extraColumns.isEmpty() &&
            acceptedExtras.extraPrivateTables.isEmpty() &&
            acceptedExtras.extraExpandFunctions.isEmpty()
        ) {
            return emptyList()
        }
        val diffs = mutableListOf<SchemaDifference>()
        val writerRole = projection.rolesByName[writerRoleName]
        if (writerRole == null) {
            diffs.diff(
                objectType = "extra_object_acl",
                objectName = writerRoleName,
                field = "writer_role",
                expected = "present in ACL projection",
                actual = "missing",
            )
            return diffs
        }

        val allowedTablePrivs = relevantTablePrivileges(projection.supportsMaintainPrivilege)
        val crudTableNames = setOf(
            TablePrivilege.SELECT.name,
            TablePrivilege.INSERT.name,
            TablePrivilege.UPDATE.name,
            TablePrivilege.DELETE.name,
        )
        val crudTablePrivs = setOf(
            TablePrivilege.SELECT,
            TablePrivilege.INSERT,
            TablePrivilege.UPDATE,
            TablePrivilege.DELETE,
        )
        val crudColNames = setOf(
            ColumnPrivilege.SELECT.name,
            ColumnPrivilege.INSERT.name,
            ColumnPrivilege.UPDATE.name,
        )
        val crudColPrivs = setOf(
            ColumnPrivilege.SELECT,
            ColumnPrivilege.INSERT,
            ColumnPrivilege.UPDATE,
        )

        // 1. Rule #1 extra columns on managed tables: no newly added reader column ACLs, no PUBLIC, no grantable.
        for (col in acceptedExtras.extraColumns) {
            val relAcl = projection.relationsByOid[col.relationOid] ?: continue
            val isPublicRel = relAcl.name in SchemaReaderPrivileges.PublicReadOnlyRelations
            val colEntries = relAcl.columnAclEntries.filter { it.columnName == col.name }
            val label = "${relAcl.name}.${col.name}"
            for (colEntry in colEntries) {
                if (colEntry.grant.isPublic) {
                    diffs.diff("extra_column_acl", label, "acl_entry[PUBLIC]", "absent", formatAclEntry(projection, colEntry.grant))
                }
                if (colEntry.grant.isGrantable) {
                    diffs.diff("extra_column_acl", label, "is_grantable", "false", formatAclEntry(projection, colEntry.grant))
                }
                if (!colEntry.grant.isPublic) {
                    val grantee = projection.rolesByOid[colEntry.grant.granteeOid]
                    if (grantee == null) {
                        diffs.diff(
                            "extra_column_acl",
                            label,
                            "column_acl_grantee",
                            "existing owner or authorized writer only",
                            formatAclEntry(projection, colEntry.grant),
                        )
                    } else if (isNamedReaderRole(grantee, customReadOnlyRole)) {
                        diffs.diff(
                            "extra_column_acl",
                            label,
                            "reader_column_acl",
                            "no newly granted column privilege for reader",
                            formatAclEntry(projection, colEntry.grant),
                        )
                    } else if (!projection.isRelationOwner(grantee.oid, relAcl.oid) &&
                        !isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole)
                    ) {
                        diffs.diff(
                            "extra_column_acl",
                            label,
                            "column_acl_grantee",
                            "no newly granted non-owner/non-writer column privilege",
                            formatAclEntry(projection, colEntry.grant),
                        )
                    }
                }
            }
            val pubEff = projection.publicPrivileges.relationPrivileges[relAcl.oid]?.columnPrivileges?.get(col.name).orEmpty()
            if (pubEff.isNotEmpty()) {
                diffs.diff("extra_column_acl", label, "effective_privileges[PUBLIC]", "none", formatPrivileges(pubEff))
            }
            for ((roleOid, eff) in projection.rolePrivilegesByOid) {
                val role = projection.rolesByOid[roleOid] ?: continue
                val effCols = eff.relationPrivileges[relAcl.oid]?.columnPrivileges?.get(col.name).orEmpty()
                if (effCols.isEmpty()) continue
                val isReader = isNamedReaderRole(role, customReadOnlyRole)
                if (!isReader && (
                    projection.isRelationOwner(role.oid, relAcl.oid) ||
                        isAuthorizedWriterGrantee(projection, writerRole, role, customReadOnlyRole)
                    )
                ) {
                    continue
                }
                val forbidden = if (isPublicRel) effCols - ColumnPrivilege.SELECT else effCols
                if (forbidden.isNotEmpty()) {
                    diffs.diff(
                        "extra_column_acl",
                        "${role.name}:$label",
                        "reader_effective_column_privileges",
                        if (isPublicRel) "at most inherited table SELECT" else "none",
                        formatPrivileges(forbidden),
                    )
                }
            }
        }

        // 2. Rule #3 extra private tables: raw & effective ACLs strictly private (owner or actual writer <= CRUD).
        for (extraTable in acceptedExtras.extraPrivateTables) {
            val relAcl = projection.relationsByOid[extraTable.oid]
            if (relAcl == null) {
                diffs.diff("extra_table_acl", extraTable.name, "projection", "present in ACL projection", "missing")
                continue
            }
            val pubEff = projection.publicPrivileges.relationPrivileges[relAcl.oid]
            val pubTablePrivs = pubEff?.tablePrivileges.orEmpty().intersect(allowedTablePrivs)
            if (pubTablePrivs.isNotEmpty()) {
                diffs.diff("extra_table_acl", relAcl.name, "effective_table_privileges[PUBLIC]", "none", formatPrivileges(pubTablePrivs))
            }
            val pubAnyCols = pubEff?.anyColumnPrivileges.orEmpty()
            if (pubAnyCols.isNotEmpty()) {
                diffs.diff("extra_table_acl", relAcl.name, "effective_column_privileges[PUBLIC]", "none", formatPrivileges(pubAnyCols))
            }
            for (entry in relAcl.aclEntries) {
                if (entry.isPublic) {
                    diffs.diff("extra_table_acl", relAcl.name, "acl_entry[PUBLIC]", "absent", formatAclEntry(projection, entry))
                    continue
                }
                if (entry.isGrantable) {
                    diffs.diff("extra_table_acl", relAcl.name, "is_grantable", "false", formatAclEntry(projection, entry))
                }
                val grantee = projection.rolesByOid[entry.granteeOid]
                if (grantee == null) {
                    diffs.diff("extra_table_acl", relAcl.name, "grantee", "owner or actual writer '$writerRoleName' only", formatAclEntry(projection, entry))
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isRelationOwner(grantee.oid, relAcl.oid)) continue
                if (!isReader && grantee.oid == writerRole.oid) {
                    if (entry.privilegeType !in crudTableNames) {
                        diffs.diff("extra_table_acl", relAcl.name, "writer_table_bound", "at most CRUD", formatAclEntry(projection, entry))
                    }
                } else {
                    diffs.diff("extra_table_acl", relAcl.name, "grantee", "owner or actual writer '$writerRoleName' only", formatAclEntry(projection, entry))
                }
            }
            for (colEntry in relAcl.columnAclEntries) {
                val targetName = "${relAcl.name}.${colEntry.columnName}"
                if (colEntry.grant.isPublic) {
                    diffs.diff("extra_table_acl", targetName, "column_acl[PUBLIC]", "absent", formatAclEntry(projection, colEntry.grant))
                    continue
                }
                if (colEntry.grant.isGrantable) {
                    diffs.diff("extra_table_acl", targetName, "is_grantable", "false", formatAclEntry(projection, colEntry.grant))
                }
                val grantee = projection.rolesByOid[colEntry.grant.granteeOid]
                if (grantee == null) {
                    diffs.diff("extra_table_acl", targetName, "column_grantee", "owner or actual writer '$writerRoleName' only", formatAclEntry(projection, colEntry.grant))
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isRelationOwner(grantee.oid, relAcl.oid)) continue
                if (!isReader && grantee.oid == writerRole.oid) {
                    if (colEntry.grant.privilegeType !in crudColNames) {
                        diffs.diff("extra_table_acl", targetName, "writer_column_bound", "at most SELECT,INSERT,UPDATE", formatAclEntry(projection, colEntry.grant))
                    }
                } else {
                    diffs.diff("extra_table_acl", targetName, "column_grantee", "owner or actual writer '$writerRoleName' only", formatAclEntry(projection, colEntry.grant))
                }
            }
            // Effective privileges across all probed non-owner roles (including readers and writer).
            for ((roleOid, eff) in projection.rolePrivilegesByOid) {
                val role = projection.rolesByOid[roleOid] ?: continue
                val relEff = eff.relationPrivileges[relAcl.oid] ?: continue
                val tablePrivs = relEff.tablePrivileges.intersect(allowedTablePrivs)
                val anyColPrivs = relEff.anyColumnPrivileges
                val isReader = isNamedReaderRole(role, customReadOnlyRole)
                if (!isReader && projection.isRelationOwner(role.oid, relAcl.oid)) continue
                if (!isReader && role.oid == writerRole.oid) {
                    val badTable = tablePrivs - crudTablePrivs
                    if (badTable.isNotEmpty()) {
                        diffs.diff("extra_table_acl", "${role.name}:${relAcl.name}", "effective_writer_table_bound", "at most CRUD", formatPrivileges(badTable))
                    }
                    val badCol = anyColPrivs - crudColPrivs
                    if (badCol.isNotEmpty()) {
                        diffs.diff("extra_table_acl", "${role.name}:${relAcl.name}", "effective_writer_column_bound", "at most SELECT,INSERT,UPDATE", formatPrivileges(badCol))
                    }
                } else if (tablePrivs.isNotEmpty() || anyColPrivs.isNotEmpty()) {
                    diffs.diff(
                        "extra_table_acl",
                        "${role.name}:${relAcl.name}",
                        "effective_non_writer_privileges",
                        "none",
                        "table=${formatPrivileges(tablePrivs)},cols=${formatPrivileges(anyColPrivs)}",
                    )
                }
            }
        }

        // 3. Rule #4 extra kodex_expand_ trigger functions: zero PUBLIC, zero grantable, zero non-owner EXECUTE (raw + effective).
        for (extraFn in acceptedExtras.extraExpandFunctions) {
            val fnAcl = projection.functionsByOid[extraFn.oid]
            val fnLabel = "${extraFn.name}(${extraFn.identityArguments})"
            if (fnAcl == null) {
                diffs.diff("extra_function_acl", fnLabel, "projection", "present in ACL projection", "missing")
                continue
            }
            val pubExec = projection.publicPrivileges.functionPrivileges[fnAcl.oid].orEmpty()
            if (pubExec.isNotEmpty()) {
                diffs.diff("extra_function_acl", fnLabel, "effective_privileges[PUBLIC]", "none", formatPrivileges(pubExec))
            }
            for (entry in fnAcl.aclEntries) {
                if (entry.isPublic) {
                    diffs.diff("extra_function_acl", fnLabel, "acl_entry[PUBLIC]", "absent", formatAclEntry(projection, entry))
                    continue
                }
                if (entry.isGrantable) {
                    diffs.diff("extra_function_acl", fnLabel, "is_grantable", "false", formatAclEntry(projection, entry))
                }
                val grantee = projection.rolesByOid[entry.granteeOid]
                val isReader = grantee != null && isNamedReaderRole(grantee, customReadOnlyRole)
                if (grantee == null || isReader || !projection.isFunctionOwner(grantee.oid, fnAcl.oid)) {
                    diffs.diff(
                        "extra_function_acl",
                        fnLabel,
                        "non_owner_execute_acl",
                        "function owner only (no non-owner EXECUTE)",
                        formatAclEntry(projection, entry),
                    )
                }
            }
            for ((roleOid, eff) in projection.rolePrivilegesByOid) {
                val role = projection.rolesByOid[roleOid] ?: continue
                if (FunctionPrivilege.EXECUTE !in eff.functionPrivileges[fnAcl.oid].orEmpty()) continue
                val isReader = isNamedReaderRole(role, customReadOnlyRole)
                if (isReader || !projection.isFunctionOwner(role.oid, fnAcl.oid)) {
                    diffs.diff(
                        "extra_function_acl",
                        "${role.name}:$fnLabel",
                        "effective_non_owner_execute",
                        "none",
                        "EXECUTE",
                    )
                }
            }
        }

        return diffs
    }

    private fun verifySchemaForWriter(
        projection: SchemaAclProjection,
        role: RoleProjection,
        eff: EffectiveRolePrivileges,
        schemaDiffs: MutableList<SchemaDifference>,
        conflicts: MutableList<LegacyConflictDiagnostic>,
        observations: MutableList<AclCompatibilityObservation>,
    ) {
        val schemaName = projection.schema.schemaName
        val label = "${role.name}@$schemaName"
        if (projection.isSchemaOwner(role.oid)) {
            observations.observe("schema_acl", label, "owner_exempt", "schema owner via pg_has_role(..., 'USAGE')")
            return
        }
        if (SchemaPrivilege.USAGE !in eff.schemaPrivileges) {
            schemaDiffs.diff("writer_role", label, "schema_privileges", "USAGE", formatPrivileges(eff.schemaPrivileges))
        }
        if (SchemaPrivilege.CREATE in eff.schemaPrivileges) {
            val d = SchemaDifference(
                objectType = "writer_role",
                objectName = label,
                field = "schema_privileges",
                expected = "no CREATE",
                actual = formatPrivileges(eff.schemaPrivileges),
            )
            schemaDiffs.add(d)
            conflicts.add(toLegacyConflict(d))
        }
    }

    private fun verifyRelationsForWriter(
        projection: SchemaAclProjection,
        role: RoleProjection,
        eff: EffectiveRolePrivileges,
        migrationRoleName: String?,
        objectDiffs: MutableList<SchemaDifference>,
        relationDiffs: MutableList<SchemaDifference>,
        conflicts: MutableList<LegacyConflictDiagnostic>,
        observations: MutableList<AclCompatibilityObservation>,
    ) {
        val allowedTablePrivs = if (projection.supportsMaintainPrivilege) {
            TablePrivilege.entries.toSet()
        } else {
            TablePrivilege.entries.toSet() - TablePrivilege.MAINTAIN
        }

        for (retiredName in SchemaCodeContract.RETIRED_PROJECTION_RELATIONS.sorted()) {
            val retiredRel = projection.relationsByName[retiredName] ?: continue
            val d = SchemaDifference(
                objectType = "retired_relation",
                objectName = retiredName,
                field = "exists",
                expected = "absent (retired under R5 M4)",
                actual = "present (relkind=${retiredRel.kind})",
            )
            objectDiffs.add(d)
            conflicts.add(toLegacyConflict(d))
        }

        for ((name, policy) in relationPolicies) {
            val rel = projection.relationsByName[name]
            if (rel == null) {
                objectDiffs.diff("relation", name, "exists", "present", "missing")
                continue
            }
            val label = "${role.name}:${rel.name}"

            // Explicit column ACLs on agent_frozen_outcomes remain prohibited regardless of owner (cloud-v29-verify.sql:97-99).
            if (
                policy == RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL &&
                (rel.explicitColumnAclColumns.isNotEmpty() || rel.columnAclEntries.isNotEmpty())
            ) {
                val d = SchemaDifference(
                    objectType = "writer_role",
                    objectName = rel.name,
                    field = "explicit_column_acl",
                    expected = "empty",
                    actual = rel.explicitColumnAclColumns.sorted().joinToString(",").ifEmpty { "present" },
                )
                relationDiffs.add(d)
                conflicts.add(toLegacyConflict(d))
            }

            if (rel.name == SchemaVersionRelation && migrationRoleName != null && migrationRoleName != role.name && role.isSuperuser) {
                val d = SchemaDifference(
                    objectType = "schema_version_escalation",
                    objectName = label,
                    field = "split_role_privileged_attributes",
                    expected = "non-superuser split-role runtime writer",
                    actual = "SUPERUSER",
                )
                relationDiffs.add(d)
                conflicts.add(toLegacyConflict(d))
            }

            if (projection.isRelationOwner(role.oid, rel.oid)) {
                observations.observe("relation_acl", label, "owner_exempt", "relation owner via pg_has_role(..., 'USAGE')")
                continue
            }

            val relEff = eff.relationPrivileges[rel.oid]
            val tablePrivs = relEff?.tablePrivileges.orEmpty().intersect(allowedTablePrivs)
            val anyColPrivs = relEff?.anyColumnPrivileges.orEmpty()
            val colPrivs = relEff?.columnPrivileges.orEmpty()

            val (requiredTable, forbiddenTable, forbiddenCols) = when (policy) {
                RelationWriterPolicy.READ_ONLY_SELECT -> Triple(
                    setOf(TablePrivilege.SELECT),
                    ReadOnlyForbiddenTablePrivileges,
                    ReadOnlyForbiddenColumnPrivileges,
                )
                RelationWriterPolicy.AUDIT_SELECT_INSERT -> Triple(
                    setOf(TablePrivilege.SELECT, TablePrivilege.INSERT),
                    AuditForbiddenTablePrivileges,
                    AuditForbiddenColumnPrivileges,
                )
                RelationWriterPolicy.POLICY_SELECT_UPDATE,
                RelationWriterPolicy.PROJECTION_LANE_SELECT_UPDATE,
                -> Triple(
                    setOf(TablePrivilege.SELECT, TablePrivilege.UPDATE),
                    PolicyForbiddenTablePrivileges,
                    PolicyForbiddenColumnPrivileges,
                )
                RelationWriterPolicy.PROJECTION_CHANGE_SELECT_INSERT_DELETE -> Triple(
                    setOf(TablePrivilege.SELECT, TablePrivilege.INSERT, TablePrivilege.DELETE),
                    ProjectionChangeForbiddenTablePrivileges,
                    ProjectionChangeForbiddenColumnPrivileges,
                )
                RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL -> Triple(
                    setOf(TablePrivilege.SELECT, TablePrivilege.INSERT),
                    AuditForbiddenTablePrivileges,
                    AuditForbiddenColumnPrivileges,
                )
                RelationWriterPolicy.WRITABLE_CRUD -> Triple(
                    setOf(TablePrivilege.SELECT, TablePrivilege.INSERT, TablePrivilege.UPDATE, TablePrivilege.DELETE),
                    WritableCrudForbiddenTablePrivileges,
                    WritableCrudForbiddenColumnPrivileges,
                )
            }

            val missingTable = requiredTable - tablePrivs
            if (missingTable.isNotEmpty()) {
                relationDiffs.diff(
                    objectType = "writer_role",
                    objectName = label,
                    field = "table_privileges",
                    expected = formatPrivileges(requiredTable),
                    actual = formatPrivileges(tablePrivs),
                )
            } else if (rel.name == SchemaVersionRelation && !hasNonPublicSelectAclFor(projection, rel, role)) {
                val d = SchemaDifference(
                    objectType = "writer_role",
                    objectName = label,
                    field = "table_privileges_source",
                    expected = "per-object non-PUBLIC SELECT grant (direct or inherited via USAGE)",
                    actual = "unattributed_or_PUBLIC_or_cluster_bypass",
                )
                relationDiffs.add(d)
                conflicts.add(toLegacyConflict(d))
            }
            val unexpectedTable = tablePrivs.intersect(forbiddenTable.intersect(allowedTablePrivs))
            if (unexpectedTable.isNotEmpty()) {
                val d = SchemaDifference(
                    objectType = "writer_role",
                    objectName = label,
                    field = "forbidden_table_privileges",
                    expected = "none of ${formatPrivileges(forbiddenTable.intersect(allowedTablePrivs))}",
                    actual = formatPrivileges(unexpectedTable),
                )
                relationDiffs.add(d)
                conflicts.add(toLegacyConflict(d))
            }
            val unexpectedAnyCols = anyColPrivs.intersect(forbiddenCols)
            if (unexpectedAnyCols.isNotEmpty()) {
                val d = SchemaDifference(
                    objectType = "writer_role",
                    objectName = label,
                    field = "forbidden_any_column_privileges",
                    expected = "none of ${formatPrivileges(forbiddenCols)}",
                    actual = formatPrivileges(unexpectedAnyCols),
                )
                relationDiffs.add(d)
                conflicts.add(toLegacyConflict(d))
            }
            val unexpectedCols = colPrivs
                .mapValues { (_, privs) -> privs.intersect(forbiddenCols) }
                .filterValues { it.isNotEmpty() }
            if (unexpectedCols.isNotEmpty()) {
                val d = SchemaDifference(
                    objectType = "writer_role",
                    objectName = label,
                    field = "forbidden_column_privileges",
                    expected = "none of ${formatPrivileges(forbiddenCols)}",
                    actual = formatColumnPrivileges(unexpectedCols),
                )
                relationDiffs.add(d)
                conflicts.add(toLegacyConflict(d))
            }
            if (rel.name == SchemaVersionRelation) {
                val escalationDiffs = mutableListOf<SchemaDifference>()
                verifySplitRoleSchemaVersionEscalation(
                    projection = projection,
                    schemaVersionRel = rel,
                    writerRole = role,
                    writerEff = eff,
                    outDiffs = escalationDiffs,
                    skipKnownForbiddenFunctions = true,
                )
                for (d in escalationDiffs) {
                    relationDiffs.add(d)
                    conflicts.add(toLegacyConflict(d))
                }
            }
        }
    }

    private fun verifySequencesForWriter(
        projection: SchemaAclProjection,
        role: RoleProjection,
        eff: EffectiveRolePrivileges,
        objectDiffs: MutableList<SchemaDifference>,
        sequenceDiffs: MutableList<SchemaDifference>,
        conflicts: MutableList<LegacyConflictDiagnostic>,
        observations: MutableList<AclCompatibilityObservation>,
    ) {
        for ((name, policy) in sequencePolicies) {
            val seq = projection.sequencesByName[name]
            if (seq == null) {
                objectDiffs.diff("sequence", name, "exists", "present", "missing")
                continue
            }
            val label = "${role.name}:${seq.name}"
            if (projection.isSequenceOwner(role.oid, seq.oid)) {
                observations.observe("sequence_acl", label, "owner_exempt", "sequence owner via pg_has_role(..., 'USAGE')")
                continue
            }
            val seqPrivs = eff.sequencePrivileges[seq.oid].orEmpty()
            val required = setOf(SequencePrivilege.USAGE, SequencePrivilege.SELECT)
            if (!seqPrivs.containsAll(required)) {
                sequenceDiffs.diff(
                    objectType = "writer_role",
                    objectName = label,
                    field = "sequence_privileges",
                    expected = formatPrivileges(required),
                    actual = formatPrivileges(seqPrivs),
                )
            }
            when (policy) {
                SequenceWriterPolicy.AUDIT_USAGE_SELECT_FORBID_UPDATE -> {
                    if (SequencePrivilege.UPDATE in seqPrivs) {
                        val d = SchemaDifference(
                            objectType = "writer_role",
                            objectName = label,
                            field = "forbidden_sequence_privileges",
                            expected = "no UPDATE",
                            actual = formatPrivileges(seqPrivs),
                        )
                        sequenceDiffs.add(d)
                        conflicts.add(toLegacyConflict(d))
                    }
                }
                SequenceWriterPolicy.NON_AUDIT_USAGE_SELECT_UPDATE_OPTIONAL -> {
                    // Question 12: UPDATE on the 6 non-audit sequences is optional on existing non-owner
                    // runtime writers (never granted on fresh empty DBs; neither presence nor absence fails).
                    observations.observe(
                        objectType = "sequence_acl",
                        objectName = label,
                        field = "legacy_optional_update",
                        detail = if (SequencePrivilege.UPDATE in seqPrivs) {
                            "present (compatibly accepted; not granted on fresh DB)"
                        } else {
                            "absent (compatibly accepted; not granted on fresh DB)"
                        },
                    )
                }
            }
        }

        // Report unexpected sequences explicitly rather than folding them into the 6 non-audit sequences.
        for (extraName in (projection.sequencesByName.keys - sequencePolicies.keys).sorted()) {
            objectDiffs.diff(
                objectType = "sequence",
                objectName = extraName,
                field = "policy_classification",
                expected = "in declared 7 sequences (1 audit + 6 non-audit)",
                actual = "unclassified",
            )
        }
    }

    private fun verifyFunctionsForWriter(
        projection: SchemaAclProjection,
        role: RoleProjection,
        eff: EffectiveRolePrivileges,
        objectDiffs: MutableList<SchemaDifference>,
        functionDiffs: MutableList<SchemaDifference>,
        conflicts: MutableList<LegacyConflictDiagnostic>,
        observations: MutableList<AclCompatibilityObservation>,
    ) {
        val localFunctions = projection.functionsByOid.values.sortedWith(
            compareBy(FunctionAcl::name, FunctionAcl::identityArguments, FunctionAcl::oid),
        )
        val matchedOids = mutableSetOf<Long>()
        val resolved = linkedMapOf<Long, Pair<FunctionAcl, FunctionWriterPolicy>>()

        fun record(fn: FunctionAcl, policy: FunctionWriterPolicy) {
            matchedOids += fn.oid
            resolved[fn.oid] = fn to policy
        }

        for (contract in SchemaCodeContract.REQUIRED_FUNCTIONS) {
            val label = "${contract.name}(${contract.identityArguments})"
            val matches = localFunctions.filter {
                it.name == contract.name && it.identityArguments == contract.identityArguments
            }
            when (matches.size) {
                0 -> objectDiffs.diff("function", label, "exists", "present", "missing")
                1 -> {
                    val fn = matches[0]
                    val policy = functionPolicies[fn.regSignature]
                    if (policy != null) record(fn, policy)
                }
                else -> {
                    objectDiffs.diff("function", label, "overload_count", "1", matches.size.toString())
                    for (fn in matches) {
                        val policy = functionPolicies[fn.regSignature]
                        if (policy != null) record(fn, policy)
                    }
                }
            }
        }

        // Unconditionally reject any retired R5 M4 legacy catalog/subagent_directory function overload.
        for (fn in localFunctions) {
            if (fn.name in SchemaCodeContract.RETIRED_FUNCTION_NAMES) {
                val d = SchemaDifference(
                    objectType = "retired_function",
                    objectName = "${fn.name}(${fn.identityArguments})",
                    field = "exists",
                    expected = "absent (retired under R5 M4)",
                    actual = "present",
                )
                objectDiffs.add(d)
                conflicts.add(toLegacyConflict(d))
                record(fn, FunctionWriterPolicy.FORBID_EXECUTE)
            }
        }

        for ((sig, policy) in functionPolicies) {
            for (fn in projection.functionsBySignature[sig].orEmpty()) {
                if (fn.oid !in matchedOids) {
                    record(fn, policy)
                }
            }
        }

        for ((fn, policy) in resolved.values) {
            val fnLabel = "${fn.name}(${fn.identityArguments})"
            val label = "${role.name}:$fnLabel"
            val fnPrivs = eff.functionPrivileges[fn.oid].orEmpty()
            val hasEffectiveExecute = FunctionPrivilege.EXECUTE in fnPrivs

            when (policy) {
                FunctionWriterPolicy.REQUIRE_EFFECTIVE_NON_PUBLIC_EXECUTE -> {
                    val source = resolveNonPublicExecuteSource(projection, role, fn)
                    if (!hasEffectiveExecute) {
                        functionDiffs.diff(
                            objectType = "writer_role",
                            objectName = label,
                            field = "function_privileges",
                            expected = "effective non-PUBLIC EXECUTE (not relying on PUBLIC or migrator)",
                            actual = "none",
                        )
                    } else if (source != null) {
                        observations.observe("function_acl", label, "effective_execute_source", source)
                    } else {
                        val publicHasExec = FunctionPrivilege.EXECUTE in
                            projection.publicPrivileges.functionPrivileges[fn.oid].orEmpty()
                        val d = SchemaDifference(
                            objectType = "writer_role",
                            objectName = label,
                            field = "function_privileges_source",
                            expected = "effective non-PUBLIC EXECUTE (owner or non-PUBLIC role grant; not PUBLIC or migrator)",
                            actual = if (publicHasExec) "relies_on_PUBLIC" else "unattributed_effective_execute",
                        )
                        functionDiffs.add(d)
                        conflicts.add(toLegacyConflict(d))
                    }
                }
                FunctionWriterPolicy.FORBID_EXECUTE -> {
                    if (projection.isFunctionOwner(role.oid, fn.oid)) {
                        observations.observe("function_acl", label, "owner_exempt", "function owner via pg_has_role(..., 'USAGE')")
                    } else if (hasEffectiveExecute) {
                        val d = SchemaDifference(
                            objectType = "writer_role",
                            objectName = label,
                            field = "forbidden_function_privileges",
                            expected = "no EXECUTE",
                            actual = "EXECUTE",
                        )
                        functionDiffs.add(d)
                        conflicts.add(toLegacyConflict(d))
                    }
                }
                FunctionWriterPolicy.EXISTING_TRIGGER_EXECUTE_OPTIONAL -> {
                    if (projection.isFunctionOwner(role.oid, fn.oid)) {
                        observations.observe("function_acl", label, "owner_exempt", "function owner via pg_has_role(..., 'USAGE')")
                    } else {
                        // Question 12: EXECUTE on the 4 existing trigger functions is optional on existing
                        // non-owner runtime writers (never granted on fresh empty DBs; neither presence nor absence fails).
                        observations.observe(
                            objectType = "function_acl",
                            objectName = label,
                            field = "legacy_optional_execute",
                            detail = if (hasEffectiveExecute) {
                                "present (compatibly accepted; not granted on fresh DB)"
                            } else {
                                "absent (compatibly accepted; not granted on fresh DB)"
                            },
                        )
                    }
                }
            }
        }
    }

    private fun diagnoseMigrationRoleSeparately(
        projection: SchemaAclProjection,
        migrationRoleName: String,
        outObservations: MutableList<AclCompatibilityObservation>,
        outDifferences: MutableList<SchemaDifference>,
    ) {
        val role = projection.rolesByName[migrationRoleName]
        if (role == null) {
            outDifferences.diff("migration_role", migrationRoleName, "exists", "present", "missing")
            return
        }
        val eff = projection.rolePrivilegesByOid[role.oid]
        if (eff == null) {
            outDifferences.diff("migration_role", migrationRoleName, "effective_privileges", "probed", "missing")
            return
        }
        for (sig in HistoricalReadOnlyFunctionSignatures.sorted()) {
            val matches = projection.functionsBySignature[sig].orEmpty()
            if (matches.isEmpty()) {
                outDifferences.diff("migration_role", "$migrationRoleName:$sig", "exists", "present", "missing")
                continue
            }
            for (fn in matches) {
                val label = "$migrationRoleName:${fn.name}(${fn.identityArguments})"
                val hasExec = FunctionPrivilege.EXECUTE in eff.functionPrivileges[fn.oid].orEmpty()
                val source = resolveNonPublicExecuteSource(projection, role, fn)
                if (hasExec && source != null) {
                    outObservations.observe(
                        "migration_function_acl",
                        label,
                        "effective_execute_source",
                        "$source (evaluated separately from runtime writer)",
                    )
                } else {
                    val actual = when {
                        !hasExec -> "none"
                        FunctionPrivilege.EXECUTE in projection.publicPrivileges.functionPrivileges[fn.oid].orEmpty() ->
                            "relies_on_PUBLIC"
                        else -> "unattributed_effective_execute"
                    }
                    outDifferences.diff(
                        "migration_role",
                        label,
                        "function_privileges",
                        "effective non-PUBLIC EXECUTE (separate from runtime writer)",
                        actual,
                    )
                }
            }
        }
    }

    /**
     * Attributes effective `EXECUTE` strictly without relying on `PUBLIC` or substituting migrator.
     *
     * Separates ACL grants from object ownership (`#3788:37013`): for non-superusers, even a
     * function owner must hold a non-`PUBLIC` `EXECUTE` ACL entry (default or explicit, direct or
     * inherited via `pg_has_role(..., 'USAGE')`) rather than relying on `PUBLIC`.
     */
    private fun resolveNonPublicExecuteSource(
        projection: SchemaAclProjection,
        role: RoleProjection,
        fn: FunctionAcl,
    ): String? {
        if (role.isSuperuser) return "superuser"
        val hasNonPublicExecuteEntry = fn.aclEntries.any { entry ->
            !entry.isPublic &&
                entry.privilegeType == FunctionPrivilege.EXECUTE.name &&
                projection.hasRoleUsage(role.oid, entry.granteeOid)
        }
        if (!hasNonPublicExecuteEntry) return null
        return if (projection.isFunctionOwner(role.oid, fn.oid)) "owner" else "non_public_grant"
    }

    private fun toLegacyConflict(difference: SchemaDifference): LegacyConflictDiagnostic =
        LegacyConflictDiagnostic(difference = difference, remediation = LegacyConflictRemediation)

    private fun MutableList<AclCompatibilityObservation>.observe(
        objectType: String,
        objectName: String,
        field: String,
        detail: String,
    ) {
        add(
            AclCompatibilityObservation(
                objectType = objectType,
                objectName = objectName,
                field = field,
                detail = detail,
            ),
        )
    }

    private fun formatPrivileges(privileges: Set<Enum<*>>): String =
        if (privileges.isEmpty()) "none" else privileges.map(Enum<*>::name).sorted().joinToString(",")

    private fun formatColumnPrivileges(columnPrivileges: Map<String, Set<ColumnPrivilege>>): String =
        columnPrivileges.entries
            .sortedBy(Map.Entry<String, Set<ColumnPrivilege>>::key)
            .joinToString("; ") { (col, privs) -> "$col:${formatPrivileges(privs)}" }

    private fun resolveManagedFunctionPolicies(
        projection: SchemaAclProjection,
    ): Map<Long, Pair<FunctionAcl, FunctionWriterPolicy>> {
        val localFunctions = projection.functionsByOid.values.sortedWith(
            compareBy(FunctionAcl::name, FunctionAcl::identityArguments, FunctionAcl::oid),
        )
        val matchedOids = mutableSetOf<Long>()
        val resolved = linkedMapOf<Long, Pair<FunctionAcl, FunctionWriterPolicy>>()

        fun record(fn: FunctionAcl, policy: FunctionWriterPolicy) {
            matchedOids += fn.oid
            resolved[fn.oid] = fn to policy
        }

        for (contract in SchemaCodeContract.REQUIRED_FUNCTIONS) {
            val matches = localFunctions.filter {
                it.name == contract.name && it.identityArguments == contract.identityArguments
            }
            for (fn in matches) {
                val policy = functionPolicies[fn.regSignature]
                if (policy != null) record(fn, policy)
            }
        }
        for (fn in localFunctions) {
            if (fn.name in SchemaCodeContract.RETIRED_FUNCTION_NAMES) {
                record(fn, FunctionWriterPolicy.FORBID_EXECUTE)
            }
        }
        for ((sig, policy) in functionPolicies) {
            for (fn in projection.functionsBySignature[sig].orEmpty()) {
                if (fn.oid !in matchedOids) {
                    record(fn, policy)
                }
            }
        }
        return resolved
    }

    private fun isNamedReaderRole(role: RoleProjection, customReadOnlyRole: String?): Boolean =
        role.name == DefaultReadOnlyRoleName || (customReadOnlyRole != null && role.name == customReadOnlyRole)

    private fun isAuthorizedWriterGrantee(
        projection: SchemaAclProjection,
        writerRole: RoleProjection,
        granteeRole: RoleProjection,
        customReadOnlyRole: String?,
    ): Boolean {
        if (isNamedReaderRole(granteeRole, customReadOnlyRole)) return false
        if (granteeRole.oid == writerRole.oid) return true
        // In PostgreSQL pg_has_role(superuser, any_role, 'USAGE') is always true; never use it
        // to attribute third-party non-owner grants to a superuser writer.
        if (writerRole.isSuperuser) return false
        return projection.hasRoleUsage(writerRole.oid, granteeRole.oid)
    }

    private fun allowedWriterTablePrivilegeNames(policy: RelationWriterPolicy): Set<String> = when (policy) {
        RelationWriterPolicy.READ_ONLY_SELECT -> setOf(TablePrivilege.SELECT.name)
        RelationWriterPolicy.AUDIT_SELECT_INSERT,
        RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL,
        -> setOf(TablePrivilege.SELECT.name, TablePrivilege.INSERT.name)
        RelationWriterPolicy.POLICY_SELECT_UPDATE,
        RelationWriterPolicy.PROJECTION_LANE_SELECT_UPDATE,
        -> setOf(TablePrivilege.SELECT.name, TablePrivilege.UPDATE.name)
        RelationWriterPolicy.PROJECTION_CHANGE_SELECT_INSERT_DELETE -> setOf(
            TablePrivilege.SELECT.name,
            TablePrivilege.INSERT.name,
            TablePrivilege.DELETE.name,
        )
        RelationWriterPolicy.WRITABLE_CRUD -> setOf(
            TablePrivilege.SELECT.name,
            TablePrivilege.INSERT.name,
            TablePrivilege.UPDATE.name,
            TablePrivilege.DELETE.name,
        )
    }

    private fun allowedWriterColumnPrivilegeNames(policy: RelationWriterPolicy): Set<String> = when (policy) {
        RelationWriterPolicy.READ_ONLY_SELECT -> setOf(ColumnPrivilege.SELECT.name)
        RelationWriterPolicy.AUDIT_SELECT_INSERT,
        RelationWriterPolicy.PROJECTION_CHANGE_SELECT_INSERT_DELETE,
        -> setOf(ColumnPrivilege.SELECT.name, ColumnPrivilege.INSERT.name)
        RelationWriterPolicy.POLICY_SELECT_UPDATE,
        RelationWriterPolicy.PROJECTION_LANE_SELECT_UPDATE,
        -> setOf(ColumnPrivilege.SELECT.name, ColumnPrivilege.UPDATE.name)
        RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL -> emptySet()
        RelationWriterPolicy.WRITABLE_CRUD -> setOf(
            ColumnPrivilege.SELECT.name,
            ColumnPrivilege.INSERT.name,
            ColumnPrivilege.UPDATE.name,
        )
    }

    private data class ProtectedDefaultAclBinding(
        val entry: DefaultAclEntry,
        val subjectLabel: String,
        val ownerRelationOids: Set<Long>,
        val ownerFunctionOids: Set<Long>,
        val allowedWriterTablePrivileges: Set<String>,
    )

    internal fun verifyProtectedDefaultAclsForPublicAndGrantable(
        projection: SchemaAclProjection,
        publicDiffs: MutableList<SchemaDifference>,
        grantableDiffs: MutableList<SchemaDifference>,
        migrationRoleName: String? = null,
    ) {
        for (binding in collectProtectedDefaultAclBindings(projection, migrationRoleName)) {
            val targetName = formatProtectedDefaultAclTarget(projection, binding)
            val fieldName = if (binding.entry.objectTypeCode == "f") {
                "default_function_acl[PUBLIC]"
            } else {
                "default_table_acl[PUBLIC]"
            }
            for (entry in binding.entry.aclEntries) {
                if (entry.isPublic) {
                    publicDiffs.diff(
                        objectType = "default_acl",
                        objectName = targetName,
                        field = fieldName,
                        expected = "absent",
                        actual = formatAclEntry(projection, entry),
                    )
                }
                if (entry.isGrantable) {
                    grantableDiffs.diff(
                        objectType = "default_acl",
                        objectName = targetName,
                        field = "is_grantable",
                        expected = "false",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }
    }

    internal fun verifyReaderProtectedDefaultAclAndEscalation(
        projection: SchemaAclProjection,
        roleKindLabel: String,
        readerRole: RoleProjection,
        outDiffs: MutableList<SchemaDifference>,
        migrationRoleName: String? = null,
        skipKnownForbiddenFunctions: Boolean,
    ) {
        val checkedDefaultAclOids = mutableSetOf<Long>()
        projection.relationsByName[SchemaVersionRelation]?.let { schemaVersionRel ->
            for (def in relevantSchemaVersionDefaultAcls(projection, schemaVersionRel, migrationRoleName)) {
                checkedDefaultAclOids += def.oid
            }
            verifyReaderSchemaVersionDefaultAclAndEscalation(
                projection = projection,
                roleKindLabel = roleKindLabel,
                readerRole = readerRole,
                schemaVersionRel = schemaVersionRel,
                outDiffs = outDiffs,
                migrationRoleName = migrationRoleName,
                skipKnownForbiddenFunctions = skipKnownForbiddenFunctions,
            )
        }
        for (binding in collectProtectedDefaultAclBindings(projection, migrationRoleName)) {
            if (binding.entry.oid in checkedDefaultAclOids) continue
            val targetName = formatProtectedDefaultAclTarget(projection, binding)
            val fieldName = if (binding.entry.objectTypeCode == "f") {
                "default_function_privileges"
            } else {
                "default_table_privileges"
            }
            for (entry in binding.entry.aclEntries) {
                if (entry.isPublic) continue
                val reachable = entry.granteeOid == readerRole.oid ||
                    projection.hasRoleUsage(readerRole.oid, entry.granteeOid) ||
                    projection.canSetRole(readerRole.oid, entry.granteeOid)
                if (reachable) {
                    outDiffs.diff(
                        objectType = roleKindLabel,
                        objectName = "${readerRole.name}:$targetName",
                        field = fieldName,
                        expected = "none",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }
    }

    private fun verifyProtectedDefaultAclClosure(
        projection: SchemaAclProjection,
        writerRole: RoleProjection,
        customReadOnlyRole: String?,
        migrationRoleName: String?,
        diffs: MutableList<SchemaDifference>,
    ) {
        val writerSetTargets = if (writerRole.isSuperuser) emptySet() else projection.setRoleTargetOidsFor(writerRole.oid)
        for (binding in collectProtectedDefaultAclBindings(projection, migrationRoleName)) {
            val def = binding.entry
            val targetName = formatProtectedDefaultAclTarget(projection, binding)
            val isFunctionDefault = def.objectTypeCode == "f"
            for (entry in def.aclEntries) {
                if (entry.isPublic) continue
                if (entry.granteeOid == def.roleOid && !entry.isGrantable) continue

                val grantee = projection.rolesByOid[entry.granteeOid]
                if (grantee == null) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = if (isFunctionDefault) "default_function_acl_grantee" else "default_acl_grantee",
                        expected = if (isFunctionDefault) {
                            "existing function owner only"
                        } else {
                            "existing owner or authorized writer '${writerRole.name}' (${formatAllowedPrivilegeNames(binding.allowedWriterTablePrivileges)})"
                        },
                        actual = formatAclEntry(projection, entry),
                    )
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                val isObjectOwner = !isReader && (
                    if (isFunctionDefault) {
                        binding.ownerFunctionOids.any { projection.isFunctionOwner(grantee.oid, it) } ||
                            binding.ownerRelationOids.any { projection.isRelationOwner(grantee.oid, it) } ||
                            projection.isSchemaOwner(grantee.oid)
                    } else {
                        binding.ownerRelationOids.isNotEmpty() &&
                            binding.ownerRelationOids.all { projection.isRelationOwner(grantee.oid, it) }
                    }
                    )
                if (isObjectOwner) continue

                if (isFunctionDefault) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "default_function_acl_grantee",
                        expected = "function owner only (no default EXECUTE for non-owner writer, reader, or third-party role)",
                        actual = formatAclEntry(projection, entry),
                    )
                    continue
                }

                val isWriterReachable = isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole) ||
                    (!isReader && grantee.oid in writerSetTargets)
                if (isWriterReachable) {
                    if (entry.privilegeType !in binding.allowedWriterTablePrivileges) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = targetName,
                            field = "default_acl_writer_bound",
                            expected = formatAllowedPrivilegeNames(binding.allowedWriterTablePrivileges),
                            actual = formatAclEntry(projection, entry),
                        )
                    }
                } else {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "default_acl_grantee",
                        expected = "owner or authorized writer '${writerRole.name}' (${formatAllowedPrivilegeNames(binding.allowedWriterTablePrivileges)})",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }
    }

    private fun collectProtectedDefaultAclBindings(
        projection: SchemaAclProjection,
        migrationRoleName: String?,
    ): List<ProtectedDefaultAclBinding> {
        val migrationRoleOid = migrationRoleName?.let { projection.rolesByName[it]?.oid }
        val protectedRelations = listOfNotNull(
            projection.relationsByName[SchemaVersionRelation],
            projection.relationsByName[ProjectionLaneRelation],
            projection.relationsByName[ProjectionChangeRelation],
        )
        val projectionInitFunctions = ProjectionPrivateFunctionSignatures
            .sorted()
            .flatMap { projection.functionsBySignature[it].orEmpty() }

        return buildList {
            for (def in projection.defaultAcls) {
                if (!def.isGlobal && def.namespaceOid != projection.schema.namespaceOid) continue
                when (def.objectTypeCode) {
                    "r" -> {
                        val matchedRels = protectedRelations.filter { rel ->
                            isProtectedRelationDefaultAclCreator(projection, rel, def, migrationRoleOid)
                        }
                        if (matchedRels.isEmpty()) continue
                        val allowedWriterPrivs = TablePrivilege.entries.mapTo(linkedSetOf(), TablePrivilege::name)
                        for (rel in matchedRels) {
                            val policy = relationPolicies[rel.name] ?: RelationWriterPolicy.READ_ONLY_SELECT
                            allowedWriterPrivs.retainAll(allowedWriterTablePrivilegeNames(policy))
                        }
                        add(
                            ProtectedDefaultAclBinding(
                                entry = def,
                                subjectLabel = matchedRels.joinToString("+") { it.name },
                                ownerRelationOids = matchedRels.mapTo(linkedSetOf(), RelationAcl::oid),
                                ownerFunctionOids = emptySet(),
                                allowedWriterTablePrivileges = allowedWriterPrivs,
                            ),
                        )
                    }
                    "f" -> {
                        val matchedFns = projectionInitFunctions.filter { fn ->
                            isProtectedFunctionDefaultAclCreator(projection, fn, def, migrationRoleOid)
                        }
                        val matchesSchemaOrVersionOwner =
                            def.roleOid == projection.schema.ownerOid ||
                                (migrationRoleOid != null && def.roleOid == migrationRoleOid) ||
                                protectedRelations.any { def.roleOid == it.ownerOid }
                        if (matchedFns.isEmpty() && !matchesSchemaOrVersionOwner) continue
                        add(
                            ProtectedDefaultAclBinding(
                                entry = def,
                                subjectLabel = if (matchedFns.isNotEmpty()) {
                                    matchedFns.map(FunctionAcl::name).distinct().sorted().joinToString("+")
                                } else {
                                    "projection_initializers"
                                },
                                ownerRelationOids = protectedRelations.mapTo(linkedSetOf(), RelationAcl::oid),
                                ownerFunctionOids = matchedFns.mapTo(linkedSetOf(), FunctionAcl::oid),
                                allowedWriterTablePrivileges = emptySet(),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun isProtectedRelationDefaultAclCreator(
        projection: SchemaAclProjection,
        rel: RelationAcl,
        def: DefaultAclEntry,
        migrationRoleOid: Long?,
    ): Boolean {
        if (def.roleOid == rel.ownerOid) return true
        if (def.roleOid == projection.schema.ownerOid) return true
        if (migrationRoleOid != null && def.roleOid == migrationRoleOid) return true
        if (!def.isGlobal) {
            val creator = projection.rolesByOid[def.roleOid]
            if (creator != null && !creator.isSuperuser) {
                if (projection.isRelationOwner(creator.oid, rel.oid)) return true
                if (projection.isSchemaOwner(creator.oid)) return true
            }
        }
        return false
    }

    private fun isProtectedFunctionDefaultAclCreator(
        projection: SchemaAclProjection,
        fn: FunctionAcl,
        def: DefaultAclEntry,
        migrationRoleOid: Long?,
    ): Boolean {
        if (def.roleOid == fn.ownerOid) return true
        if (def.roleOid == projection.schema.ownerOid) return true
        if (migrationRoleOid != null && def.roleOid == migrationRoleOid) return true
        if (!def.isGlobal) {
            val creator = projection.rolesByOid[def.roleOid]
            if (creator != null && !creator.isSuperuser) {
                if (projection.isFunctionOwner(creator.oid, fn.oid)) return true
                if (projection.isSchemaOwner(creator.oid)) return true
            }
        }
        return false
    }

    private fun formatProtectedDefaultAclTarget(
        projection: SchemaAclProjection,
        binding: ProtectedDefaultAclBinding,
    ): String {
        val creatorName = projection.rolesByOid[binding.entry.roleOid]?.name ?: "oid=${binding.entry.roleOid}"
        val scope = if (binding.entry.isGlobal) "<global>" else projection.schema.schemaName
        return "${binding.subjectLabel}(default_acl:$creatorName@$scope)"
    }

    internal fun verifySchemaVersionPublicAndGrantableDefaultAcls(
        projection: SchemaAclProjection,
        schemaVersionRel: RelationAcl,
        publicDiffs: MutableList<SchemaDifference>,
        grantableDiffs: MutableList<SchemaDifference>,
        migrationRoleName: String? = null,
    ) {
        for (def in relevantSchemaVersionDefaultAcls(projection, schemaVersionRel, migrationRoleName)) {
            val targetName = formatDefaultAclTarget(projection, def)
            for (entry in def.aclEntries) {
                if (entry.isPublic) {
                    publicDiffs.diff(
                        objectType = "default_acl",
                        objectName = targetName,
                        field = "default_table_acl[PUBLIC]",
                        expected = "absent",
                        actual = formatAclEntry(projection, entry),
                    )
                }
                if (entry.isGrantable) {
                    grantableDiffs.diff(
                        objectType = "default_acl",
                        objectName = targetName,
                        field = "is_grantable",
                        expected = "false",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }
    }

    internal fun verifySchemaVersionPublicSecurityDefinerEscalation(
        projection: SchemaAclProjection,
        schemaVersionRel: RelationAcl,
        publicDiffs: MutableList<SchemaDifference>,
        skipKnownForbiddenFunctions: Boolean,
    ) {
        val publicFnPrivs = projection.publicPrivileges.functionPrivileges
        for (fn in projection.functionsByOid.values.sortedWith(compareBy(FunctionAcl::name, FunctionAcl::oid))) {
            if (!isUnauthorizedSchemaVersionSecurityDefiner(projection, schemaVersionRel, fn, skipKnownForbiddenFunctions)) {
                continue
            }
            if (FunctionPrivilege.EXECUTE in publicFnPrivs[fn.oid].orEmpty()) {
                val fnLabel = "${fn.name}(${fn.identityArguments})"
                publicDiffs.diff(
                    objectType = "schema_version_escalation",
                    objectName = "PUBLIC:$fnLabel",
                    field = "security_definer_execute",
                    expected = "no PUBLIC EXECUTE on SECURITY DEFINER function owned by schema_version-privileged role",
                    actual = "EXECUTE",
                )
            }
        }
    }

    internal fun verifyReaderSchemaVersionDefaultAclAndEscalation(
        projection: SchemaAclProjection,
        roleKindLabel: String,
        readerRole: RoleProjection,
        schemaVersionRel: RelationAcl,
        outDiffs: MutableList<SchemaDifference>,
        migrationRoleName: String? = null,
        skipKnownForbiddenFunctions: Boolean,
    ) {
        for (def in relevantSchemaVersionDefaultAcls(projection, schemaVersionRel, migrationRoleName)) {
            val targetName = formatDefaultAclTarget(projection, def)
            for (entry in def.aclEntries) {
                if (entry.isPublic) continue
                val reachable = entry.granteeOid == readerRole.oid ||
                    projection.hasRoleUsage(readerRole.oid, entry.granteeOid) ||
                    projection.canSetRole(readerRole.oid, entry.granteeOid)
                if (reachable) {
                    outDiffs.diff(
                        objectType = roleKindLabel,
                        objectName = "${readerRole.name}:$targetName",
                        field = "default_table_privileges",
                        expected = "none",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }

        if (!readerRole.isSuperuser) {
            val escalationTargets = (
                projection.setRoleTargetOidsFor(readerRole.oid) +
                    projection.adminTargetOidsFor(readerRole.oid)
                ).sorted()
            for (targetOid in escalationTargets) {
                val target = projection.rolesByOid[targetOid]
                val reasons = if (target == null) {
                    listOf("missing_role_oid=$targetOid")
                } else {
                    val base = describeSchemaVersionEscalationReasons(projection, schemaVersionRel, target).toMutableList()
                    val targetRelEff = projection.rolePrivilegesByOid[target.oid]?.relationPrivileges?.get(schemaVersionRel.oid)
                    if (targetRelEff != null && (TablePrivilege.SELECT in targetRelEff.tablePrivileges || ColumnPrivilege.SELECT in targetRelEff.anyColumnPrivileges)) {
                        base += "$SchemaVersionRelation:SELECT"
                    }
                    base
                }
                if (reasons.isNotEmpty()) {
                    val targetName = target?.name ?: "oid=$targetOid"
                    val via = buildList {
                        if (projection.canSetRole(readerRole.oid, targetOid)) add("SET ROLE")
                        if (projection.hasRoleAdmin(readerRole.oid, targetOid)) add("ADMIN")
                    }.joinToString("/")
                    outDiffs.diff(
                        objectType = roleKindLabel,
                        objectName = "${readerRole.name}:$SchemaVersionRelation",
                        field = "schema_version_escalation",
                        expected = "no SET ROLE or ADMIN path to schema_version-accessible or privileged role",
                        actual = "$via $targetName (${reasons.joinToString(", ")})",
                    )
                }
            }
        }

        val readerEff = projection.rolePrivilegesByOid[readerRole.oid]
        if (readerEff != null) {
            for (fn in projection.functionsByOid.values.sortedWith(compareBy(FunctionAcl::name, FunctionAcl::oid))) {
                if (!isUnauthorizedSchemaVersionSecurityDefiner(projection, schemaVersionRel, fn, skipKnownForbiddenFunctions)) {
                    continue
                }
                if (FunctionPrivilege.EXECUTE in readerEff.functionPrivileges[fn.oid].orEmpty()) {
                    val fnLabel = "${fn.name}(${fn.identityArguments})"
                    outDiffs.diff(
                        objectType = roleKindLabel,
                        objectName = "${readerRole.name}:$fnLabel",
                        field = "security_definer_execute",
                        expected = "no EXECUTE on SECURITY DEFINER function owned by schema_version-privileged role",
                        actual = "EXECUTE",
                    )
                }
            }
        }
    }

    private fun verifyReaderHasNoSchemaVersionPrivileges(
        projection: SchemaAclProjection,
        roleKindLabel: String,
        readerRole: RoleProjection,
        schemaVersionRel: RelationAcl,
        allowedTablePrivs: Set<TablePrivilege>,
        migrationRoleName: String?,
        readerDiffs: MutableList<SchemaDifference>,
        defaultAclDiffs: MutableList<SchemaDifference>,
        escalationDiffs: MutableList<SchemaDifference>,
    ) {
        val unsafeAttributes = SchemaReaderPrivileges.collectUnsafeReaderAttributes(readerRole)
        if (unsafeAttributes.isNotEmpty()) {
            readerDiffs.diff(
                objectType = roleKindLabel,
                objectName = readerRole.name,
                field = "role_attributes",
                expected = "non-privileged, no BYPASSRLS, no role memberships",
                actual = unsafeAttributes.joinToString(","),
            )
        }
        if (!readerRole.isSuperuser) {
            if (projection.isSchemaOwner(readerRole.oid)) {
                readerDiffs.diff(
                    objectType = roleKindLabel,
                    objectName = "${readerRole.name}@${projection.schema.schemaName}",
                    field = "owned_schema",
                    expected = "non-owner",
                    actual = "owner",
                )
            }
            if (projection.isRelationOwner(readerRole.oid, schemaVersionRel.oid)) {
                readerDiffs.diff(
                    objectType = roleKindLabel,
                    objectName = "${readerRole.name}:$SchemaVersionRelation",
                    field = "ownership",
                    expected = "non-owner",
                    actual = "owner",
                )
            }
        }
        val eff = projection.rolePrivilegesByOid[readerRole.oid]
        if (eff == null) {
            readerDiffs.diff(roleKindLabel, readerRole.name, "effective_privileges", "probed", "missing")
        } else {
            val relEff = eff.relationPrivileges[schemaVersionRel.oid]
            val tablePrivs = relEff?.tablePrivileges.orEmpty().intersect(allowedTablePrivs)
            if (tablePrivs.isNotEmpty()) {
                readerDiffs.diff(
                    objectType = roleKindLabel,
                    objectName = "${readerRole.name}:$SchemaVersionRelation",
                    field = "private_table_privileges",
                    expected = "none",
                    actual = formatPrivileges(tablePrivs),
                )
            }
            val anyCols = relEff?.anyColumnPrivileges.orEmpty()
            if (anyCols.isNotEmpty()) {
                readerDiffs.diff(
                    objectType = roleKindLabel,
                    objectName = "${readerRole.name}:$SchemaVersionRelation",
                    field = "private_any_column_privileges",
                    expected = "none",
                    actual = formatPrivileges(anyCols),
                )
            }
            val cols = relEff?.columnPrivileges.orEmpty()
            if (cols.isNotEmpty()) {
                readerDiffs.diff(
                    objectType = roleKindLabel,
                    objectName = "${readerRole.name}:$SchemaVersionRelation",
                    field = "private_column_privileges",
                    expected = "none",
                    actual = formatColumnPrivileges(cols),
                )
            }
        }
        val combinedReaderExtra = mutableListOf<SchemaDifference>()
        verifyReaderSchemaVersionDefaultAclAndEscalation(
            projection = projection,
            roleKindLabel = roleKindLabel,
            readerRole = readerRole,
            schemaVersionRel = schemaVersionRel,
            outDiffs = combinedReaderExtra,
            migrationRoleName = migrationRoleName,
            skipKnownForbiddenFunctions = false,
        )
        for (diff in combinedReaderExtra) {
            if (diff.field == "default_table_privileges") {
                defaultAclDiffs.add(diff)
            } else {
                escalationDiffs.add(diff)
            }
        }
    }

    private fun verifySchemaVersionGranteeClosureEntry(
        projection: SchemaAclProjection,
        rel: RelationAcl,
        writerRole: RoleProjection,
        customReadOnlyRole: String?,
        targetName: String,
        fieldPrefix: String,
        allowedWriterPrivs: Set<String>,
        entry: AclGrantEntry,
        diffs: MutableList<SchemaDifference>,
    ) {
        val grantee = projection.rolesByOid[entry.granteeOid]
        if (grantee == null) {
            diffs.diff(
                objectType = "acl_closure",
                objectName = targetName,
                field = "${fieldPrefix}_grantee",
                expected = "existing owner or authorized writer only",
                actual = formatAclEntry(projection, entry),
            )
            return
        }
        val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
        if (!isReader && projection.isRelationOwner(grantee.oid, rel.oid)) return
        if (isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole)) {
            if (entry.privilegeType !in allowedWriterPrivs) {
                diffs.diff(
                    objectType = "acl_closure",
                    objectName = targetName,
                    field = "${fieldPrefix}_writer_bound",
                    expected = formatAllowedPrivilegeNames(allowedWriterPrivs),
                    actual = formatAclEntry(projection, entry),
                )
            }
        } else {
            diffs.diff(
                objectType = "acl_closure",
                objectName = targetName,
                field = "${fieldPrefix}_grantee",
                expected = "owner or authorized writer '${writerRole.name}' only",
                actual = formatAclEntry(projection, entry),
            )
        }
    }

    private fun verifySchemaVersionDefaultAclClosure(
        projection: SchemaAclProjection,
        schemaVersionRel: RelationAcl,
        writerRole: RoleProjection,
        customReadOnlyRole: String?,
        migrationRoleName: String?,
        diffs: MutableList<SchemaDifference>,
    ) {
        val writerSetTargets = if (writerRole.isSuperuser) emptySet() else projection.setRoleTargetOidsFor(writerRole.oid)
        for (def in relevantSchemaVersionDefaultAcls(projection, schemaVersionRel, migrationRoleName)) {
            val targetName = formatDefaultAclTarget(projection, def)
            for (entry in def.aclEntries) {
                if (entry.isPublic) continue
                // Creator's own non-grantable default ACL self-entry (e.g., after ALTER DEFAULT PRIVILEGES REVOKE) is valid.
                if (entry.granteeOid == def.roleOid && !entry.isGrantable) continue

                val grantee = projection.rolesByOid[entry.granteeOid]
                if (grantee == null) {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "default_acl_grantee",
                        expected = "existing owner or authorized writer '${writerRole.name}' (SELECT only)",
                        actual = formatAclEntry(projection, entry),
                    )
                    continue
                }
                val isReader = isNamedReaderRole(grantee, customReadOnlyRole)
                if (!isReader && projection.isRelationOwner(grantee.oid, schemaVersionRel.oid)) continue

                val isWriterReachable = isAuthorizedWriterGrantee(projection, writerRole, grantee, customReadOnlyRole) ||
                    (!isReader && grantee.oid in writerSetTargets)
                if (isWriterReachable) {
                    if (entry.privilegeType != TablePrivilege.SELECT.name) {
                        diffs.diff(
                            objectType = "acl_closure",
                            objectName = targetName,
                            field = "default_acl_writer_bound",
                            expected = TablePrivilege.SELECT.name,
                            actual = formatAclEntry(projection, entry),
                        )
                    }
                } else {
                    diffs.diff(
                        objectType = "acl_closure",
                        objectName = targetName,
                        field = "default_acl_grantee",
                        expected = "owner or authorized writer '${writerRole.name}' (SELECT only)",
                        actual = formatAclEntry(projection, entry),
                    )
                }
            }
        }
    }

    private fun verifySplitRoleSchemaVersionEscalation(
        projection: SchemaAclProjection,
        schemaVersionRel: RelationAcl,
        writerRole: RoleProjection,
        writerEff: EffectiveRolePrivileges,
        outDiffs: MutableList<SchemaDifference>,
        skipKnownForbiddenFunctions: Boolean,
    ) {
        val label = "${writerRole.name}:$SchemaVersionRelation"

        // 1. Direct privileged attributes on a split-role non-owner writer.
        val directPrivilegedAttrs = buildList {
            if (writerRole.isSuperuser) add("SUPERUSER")
            if (writerRole.canCreateRole) add("CREATEROLE")
            if (writerRole.bypassesRls) add("BYPASSRLS")
        }
        if (directPrivilegedAttrs.isNotEmpty()) {
            outDiffs.diff(
                objectType = "schema_version_escalation",
                objectName = label,
                field = "split_role_privileged_attributes",
                expected = "none of SUPERUSER,CREATEROLE,BYPASSRLS",
                actual = directPrivilegedAttrs.joinToString(","),
            )
        }

        // 2. Direct/inherited membership in privileged PostgreSQL built-in roles.
        for (targetOid in projection.memberTargetOidsFor(writerRole.oid).sorted()) {
            val target = projection.rolesByOid[targetOid] ?: continue
            if (target.name in SchemaVersionPrivilegedBuiltInRoles && projection.hasRoleUsage(writerRole.oid, targetOid)) {
                outDiffs.diff(
                    objectType = "schema_version_escalation",
                    objectName = label,
                    field = "privileged_builtin_membership",
                    expected = "no inherited membership in privileged PostgreSQL built-in roles",
                    actual = "USAGE on ${target.name}",
                )
            }
        }

        // 3. SET ROLE escalation paths (direct or transitive pg_has_role(..., 'SET')).
        val setTargets = projection.setRoleTargetOidsFor(writerRole.oid)
        for (targetOid in setTargets.sorted()) {
            val target = projection.rolesByOid[targetOid]
            val reasons = if (target == null) {
                listOf("missing_role_oid=$targetOid")
            } else {
                describeSchemaVersionEscalationReasons(projection, schemaVersionRel, target)
            }
            if (reasons.isNotEmpty()) {
                val targetName = target?.name ?: "oid=$targetOid"
                outDiffs.diff(
                    objectType = "schema_version_escalation",
                    objectName = label,
                    field = "set_role_escalation",
                    expected = "no SET ROLE path to schema_version owner, schema owner, privileged role, or schema_version writer",
                    actual = "SET ROLE $targetName (${reasons.joinToString(", ")})",
                )
            }
        }

        // 4. ADMIN OPTION escalation paths (can self-grant SET/INHERIT in PG16/17).
        val adminTargets = projection.adminTargetOidsFor(writerRole.oid)
        for (targetOid in adminTargets.sorted()) {
            val target = projection.rolesByOid[targetOid]
            val reasons = if (target == null) {
                listOf("missing_role_oid=$targetOid")
            } else {
                describeSchemaVersionEscalationReasons(projection, schemaVersionRel, target)
            }
            if (reasons.isNotEmpty()) {
                val targetName = target?.name ?: "oid=$targetOid"
                outDiffs.diff(
                    objectType = "schema_version_escalation",
                    objectName = label,
                    field = "admin_role_escalation",
                    expected = "no ADMIN OPTION on schema_version owner, schema owner, privileged role, or schema_version writer",
                    actual = "ADMIN on $targetName (${reasons.joinToString(", ")})",
                )
            }
        }

        // 5. Multi-hop alternating SET ROLE / ADMIN escalation closure (e.g. SET -> ADMIN -> SET).
        val directEscalationTargets = setTargets + adminTargets
        val visited = linkedSetOf(writerRole.oid).apply { addAll(directEscalationTargets) }
        val queue = ArrayDeque<Long>().apply { addAll(directEscalationTargets.sorted()) }
        val transitiveTargets = linkedSetOf<Long>()
        while (queue.isNotEmpty()) {
            val currentOid = queue.removeFirst()
            val nextOids = (projection.setRoleTargetOidsFor(currentOid) + projection.adminTargetOidsFor(currentOid)).sorted()
            for (nextOid in nextOids) {
                if (visited.add(nextOid)) {
                    transitiveTargets.add(nextOid)
                    queue.addLast(nextOid)
                }
            }
        }
        for (targetOid in transitiveTargets.sorted()) {
            val target = projection.rolesByOid[targetOid]
            val reasons = if (target == null) {
                listOf("missing_role_oid=$targetOid")
            } else {
                describeSchemaVersionEscalationReasons(projection, schemaVersionRel, target)
            }
            if (reasons.isNotEmpty()) {
                val targetName = target?.name ?: "oid=$targetOid"
                outDiffs.diff(
                    objectType = "schema_version_escalation",
                    objectName = label,
                    field = "transitive_role_escalation",
                    expected = "no multi-hop SET ROLE / ADMIN escalation path to schema_version owner or privileged role",
                    actual = "reachable $targetName (${reasons.joinToString(", ")})",
                )
            }
        }

        // 6. Unauthorized SECURITY DEFINER functions in target schema executable by writer or reachable SET/ADMIN targets.
        val reachableEscalationOids = (directEscalationTargets + transitiveTargets).sorted()
        for (fn in projection.functionsByOid.values.sortedWith(compareBy(FunctionAcl::name, FunctionAcl::oid))) {
            if (!isUnauthorizedSchemaVersionSecurityDefiner(projection, schemaVersionRel, fn, skipKnownForbiddenFunctions)) {
                continue
            }
            val fnLabel = "${fn.name}(${fn.identityArguments})"
            if (FunctionPrivilege.EXECUTE in writerEff.functionPrivileges[fn.oid].orEmpty()) {
                outDiffs.diff(
                    objectType = "schema_version_escalation",
                    objectName = "${writerRole.name}:$fnLabel",
                    field = "security_definer_execute",
                    expected = "no EXECUTE on SECURITY DEFINER function owned by schema_version-privileged role",
                    actual = "EXECUTE",
                )
                continue
            }
            for (targetOid in reachableEscalationOids) {
                val targetEff = projection.rolePrivilegesByOid[targetOid] ?: continue
                if (FunctionPrivilege.EXECUTE in targetEff.functionPrivileges[fn.oid].orEmpty()) {
                    val targetName = projection.rolesByOid[targetOid]?.name ?: "oid=$targetOid"
                    outDiffs.diff(
                        objectType = "schema_version_escalation",
                        objectName = "${writerRole.name}:$fnLabel",
                        field = "security_definer_indirect_execute",
                        expected = "no SET ROLE / ADMIN indirect EXECUTE on SECURITY DEFINER function owned by schema_version-privileged role",
                        actual = "via $targetName:EXECUTE",
                    )
                }
            }
        }
    }

    private fun hasNonPublicSelectAclFor(
        projection: SchemaAclProjection,
        rel: RelationAcl,
        role: RoleProjection,
    ): Boolean = rel.aclEntries.any { entry ->
        !entry.isPublic &&
            entry.privilegeType == TablePrivilege.SELECT.name &&
            (entry.granteeOid == role.oid || projection.hasRoleUsage(role.oid, entry.granteeOid))
    }

    private fun relevantSchemaVersionDefaultAcls(
        projection: SchemaAclProjection,
        schemaVersionRel: RelationAcl,
        migrationRoleName: String?,
    ): List<DefaultAclEntry> {
        val migrationRoleOid = migrationRoleName?.let { projection.rolesByName[it]?.oid }
        return projection.defaultAcls.filter { def ->
            def.objectTypeCode == "r" &&
                (def.isGlobal || def.namespaceOid == projection.schema.namespaceOid) &&
                isSchemaVersionDefaultAclCreator(projection, schemaVersionRel, def, migrationRoleOid)
        }
    }

    private fun isSchemaVersionDefaultAclCreator(
        projection: SchemaAclProjection,
        schemaVersionRel: RelationAcl,
        def: DefaultAclEntry,
        migrationRoleOid: Long?,
    ): Boolean {
        if (def.roleOid == schemaVersionRel.ownerOid) return true
        if (def.roleOid == projection.schema.ownerOid) return true
        if (migrationRoleOid != null && def.roleOid == migrationRoleOid) return true
        if (!def.isGlobal) {
            val creator = projection.rolesByOid[def.roleOid]
            if (creator != null && !creator.isSuperuser) {
                if (projection.isRelationOwner(creator.oid, schemaVersionRel.oid)) return true
                if (projection.isSchemaOwner(creator.oid)) return true
            }
        }
        return false
    }

    private fun formatDefaultAclTarget(projection: SchemaAclProjection, def: DefaultAclEntry): String {
        val creatorName = projection.rolesByOid[def.roleOid]?.name ?: "oid=${def.roleOid}"
        val scope = if (def.isGlobal) "<global>" else projection.schema.schemaName
        return "$SchemaVersionRelation(default_acl:$creatorName@$scope)"
    }

    private fun describeSchemaVersionEscalationReasons(
        projection: SchemaAclProjection,
        schemaVersionRel: RelationAcl,
        target: RoleProjection,
    ): List<String> = buildList {
        if (target.isSuperuser) add("SUPERUSER")
        if (target.canCreateRole) add("CREATEROLE")
        if (target.bypassesRls) add("BYPASSRLS")
        if (target.name in SchemaVersionPrivilegedBuiltInRoles) add("builtin:${target.name}")
        if (!target.isSuperuser) {
            if (projection.isRelationOwner(target.oid, schemaVersionRel.oid)) add("owns:$SchemaVersionRelation")
            if (projection.isSchemaOwner(target.oid)) add("owns_schema:${projection.schema.schemaName}")
            val targetEff = projection.rolePrivilegesByOid[target.oid]
            if (targetEff != null) {
                if (SchemaPrivilege.CREATE in targetEff.schemaPrivileges) add("schema:CREATE")
                val allowedTablePrivs = relevantTablePrivileges(projection.supportsMaintainPrivilege)
                val relEff = targetEff.relationPrivileges[schemaVersionRel.oid]
                val forbiddenTable = relEff?.tablePrivileges.orEmpty()
                    .intersect(ReadOnlyForbiddenTablePrivileges.intersect(allowedTablePrivs))
                if (forbiddenTable.isNotEmpty()) {
                    add("$SchemaVersionRelation:${formatPrivileges(forbiddenTable)}")
                }
                val forbiddenCols = relEff?.anyColumnPrivileges.orEmpty().intersect(ReadOnlyForbiddenColumnPrivileges)
                if (forbiddenCols.isNotEmpty()) {
                    add("$SchemaVersionRelation.col:${formatPrivileges(forbiddenCols)}")
                }
            }
            val hasGrantableOnSchemaVersion = schemaVersionRel.aclEntries.any { entry ->
                entry.isGrantable &&
                    !entry.isPublic &&
                    (entry.granteeOid == target.oid || projection.hasRoleUsage(target.oid, entry.granteeOid))
            } || schemaVersionRel.columnAclEntries.any { colEntry ->
                colEntry.grant.isGrantable &&
                    !colEntry.grant.isPublic &&
                    (colEntry.grant.granteeOid == target.oid || projection.hasRoleUsage(target.oid, colEntry.grant.granteeOid))
            }
            if (hasGrantableOnSchemaVersion) add("$SchemaVersionRelation:WITH_GRANT_OPTION")
        }
    }

    private fun isUnauthorizedSchemaVersionSecurityDefiner(
        projection: SchemaAclProjection,
        schemaVersionRel: RelationAcl,
        fn: FunctionAcl,
        skipKnownForbiddenFunctions: Boolean,
    ): Boolean {
        if (!fn.securityDefiner) return false
        if (fn.regSignature == AgentSqlOwnerIdsSignature) return false
        if (
            skipKnownForbiddenFunctions &&
            fn.regSignature in ProjectionPrivateFunctionSignatures
        ) {
            return false
        }
        val owner = projection.rolesByOid[fn.ownerOid] ?: return true
        return describeSchemaVersionEscalationReasons(projection, schemaVersionRel, owner).isNotEmpty()
    }

    private fun relevantTablePrivileges(supportsMaintain: Boolean): Set<TablePrivilege> =
        if (supportsMaintain) TablePrivilege.entries.toSet() else TablePrivilege.entries.toSet() - TablePrivilege.MAINTAIN

    private fun formatAllowedPrivilegeNames(names: Set<String>): String =
        if (names.isEmpty()) "none" else names.sorted().joinToString(",")

    private fun formatExpectedPublicReaderClosure(
        writerRoleName: String,
        customReadOnlyRole: String?,
        mode: ReaderClosureMode,
    ): String = when (mode) {
        ReaderClosureMode.ALLOW_SAFE_NON_PRIVILEGED_READERS ->
            "owner, authorized writer '$writerRoleName', or safe non-privileged read-only role"
        ReaderClosureMode.STRICT_WHITELIST -> buildList {
            add("owner")
            add("authorized writer '$writerRoleName'")
            add("'$DefaultReadOnlyRoleName'")
            if (customReadOnlyRole != null && customReadOnlyRole != DefaultReadOnlyRoleName) {
                add("'$customReadOnlyRole'")
            }
        }.joinToString(", ")
    }

    private fun formatAclEntry(projection: SchemaAclProjection, entry: AclGrantEntry): String {
        val grantee = if (entry.isPublic) {
            "PUBLIC"
        } else {
            projection.rolesByOid[entry.granteeOid]?.name ?: "oid=${entry.granteeOid}"
        }
        val grantOption = if (entry.isGrantable) " WITH GRANT OPTION" else ""
        return "$grantee:${entry.privilegeType}$grantOption"
    }

    private fun MutableList<SchemaDifference>.diff(
        objectType: String,
        objectName: String,
        field: String,
        expected: String,
        actual: String,
    ) {
        add(
            SchemaDifference(
                objectType = objectType,
                objectName = objectName,
                field = field,
                expected = expected,
                actual = actual,
            ),
        )
    }
}

/**
 * Fresh empty-schema ACL planning and fresh-initialization-only execution closure (kanban L37-L43,
 * `#3477:114475` / `#11078:4265:2` question 12, DBXYZ §3, and R5 §2.1 / M4).
 *
 * Strict usage boundaries:
 * - Pure `plan*` functions produce exact SQL statements without touching PostgreSQL.
 * - [applyFreshBootstrapAndReread] MUST ONLY be called from fresh empty-schema initialization in
 *   `migrateKodexPostgresSchema` AFTER `coreDdlForSchema` (including `kodex-fresh-projection.sql`)
 *   completes, inside the caller's read-write transaction.
 * - NEVER call [applyFreshBootstrapAndReread] during startup (`requireKodexPostgresSchema`),
 *   `verifyReadOnlySqlRole`, or verify-only `migrate` re-entry on an existing schema.
 * - Per-object ownership is checked strictly via `pg_has_role(..., 'USAGE')` (no `current_user = ?`
 *   shortcut and no single-table batch shortcut).
 * - Fresh empty DBs NEVER grant `UPDATE` on any sequence (audit or non-audit) and NEVER grant
 *   `EXECUTE` on the 2 R5 `SECURITY DEFINER` projection initializers or the 4 existing trigger
 *   functions; non-owner `app_role` receives `SELECT, UPDATE` on `projection_lane`,
 *   `SELECT, INSERT, DELETE` on `projection_change`, and `SELECT` only on `schema_version`.
 * - Rejects fresh planning/application if any retired R5 M4 object (`catalog_owner_revision`,
 *   `subagent_directory`, or any of the 7 retired legacy projection functions) is present.
 */
internal object SchemaAclFreshInitializer {
    internal val freshReaderGrantSpec: FreshReaderGrantSpec = FreshReaderGrantSpec(
        schemaPrivileges = setOf(SchemaPrivilege.USAGE),
        relationPrivileges = SchemaWriterPrivileges.relationPolicies.keys.sorted().associateWith { name ->
            if (name in SchemaReaderPrivileges.PublicReadOnlyRelations) setOf(TablePrivilege.SELECT) else emptySet()
        },
        sequencePrivileges = emptyMap(),
        functionExecuteSignatures = SchemaReaderPrivileges.ReaderAllowedFunctionSignatures.toSortedSet(),
        functionDoNotGrantSignatures = (
            SchemaWriterPrivileges.functionPolicies.keys - SchemaReaderPrivileges.ReaderAllowedFunctionSignatures
            ).toSortedSet(),
    )

    fun planDefaultRevokes(projection: SchemaAclProjection): FreshAclStatementPlan {
        val quotedSchema = quotePostgresIdentifier(projection.schema.schemaName)
        val defaultReader = projection.defaultReaderRole

        val missing = mutableListOf<String>()
        val unexpectedRetired = collectUnexpectedRetiredObjects(projection)
        val skipped = mutableListOf<String>()
        val statements = mutableListOf<String>()

        if (canManageSchemaAcl(projection)) {
            statements += "REVOKE CREATE ON SCHEMA $quotedSchema FROM PUBLIC"
            if (defaultReader != null) {
                if (projection.isSchemaOwner(defaultReader.oid)) {
                    skipped += "schema:${projection.schema.schemaName}"
                } else {
                    val quotedDefaultReader = quotePostgresIdentifier(defaultReader.name)
                    statements += "REVOKE CREATE ON SCHEMA $quotedSchema FROM $quotedDefaultReader"
                }
            }
        }

        val presentManagedRelations = collectManagedRelationsForPlanning(projection, missing)
        if (presentManagedRelations.isNotEmpty()) {
            statements += "REVOKE ALL PRIVILEGES ON TABLE ${formatQualifiedRelations(quotedSchema, presentManagedRelations)} FROM PUBLIC"
            if (defaultReader != null) {
                val revokableForReader = presentManagedRelations.filter { rel ->
                    if (projection.isRelationOwner(defaultReader.oid, rel.oid)) {
                        skipped += "relation:${rel.name}"
                        false
                    } else {
                        true
                    }
                }
                if (revokableForReader.isNotEmpty()) {
                    val quotedDefaultReader = quotePostgresIdentifier(defaultReader.name)
                    statements += "REVOKE ALL PRIVILEGES ON TABLE ${formatQualifiedRelations(quotedSchema, revokableForReader)} FROM $quotedDefaultReader"
                }
            }
        }

        val presentSequences = projection.sequencesByName.values.sortedBy(RelationAcl::name)
        for (seqName in SchemaWriterPrivileges.sequencePolicies.keys.sorted()) {
            if (seqName !in projection.sequencesByName) {
                missing += "sequence:$seqName"
            }
        }
        if (presentSequences.isNotEmpty()) {
            statements += "REVOKE ALL PRIVILEGES ON SEQUENCE ${formatQualifiedRelations(quotedSchema, presentSequences)} FROM PUBLIC"
            if (defaultReader != null) {
                val revokableSeqs = presentSequences.filter { seq ->
                    if (projection.isSequenceOwner(defaultReader.oid, seq.oid)) {
                        skipped += "sequence:${seq.name}"
                        false
                    } else {
                        true
                    }
                }
                if (revokableSeqs.isNotEmpty()) {
                    val quotedDefaultReader = quotePostgresIdentifier(defaultReader.name)
                    statements += "REVOKE ALL PRIVILEGES ON SEQUENCE ${formatQualifiedRelations(quotedSchema, revokableSeqs)} FROM $quotedDefaultReader"
                }
            }
        }

        val presentFunctions = collectManagedFunctionsForPlanning(projection, missing)
        for (fn in presentFunctions) {
            val fnTarget = formatQualifiedFunction(quotedSchema, fn)
            statements += "REVOKE ALL PRIVILEGES ON FUNCTION $fnTarget FROM PUBLIC"
            if (defaultReader != null) {
                if (projection.isFunctionOwner(defaultReader.oid, fn.oid)) {
                    skipped += "function:${fn.regSignature}"
                } else {
                    val quotedDefaultReader = quotePostgresIdentifier(defaultReader.name)
                    statements += "REVOKE ALL PRIVILEGES ON FUNCTION $fnTarget FROM $quotedDefaultReader"
                }
            }
        }

        return FreshAclStatementPlan(
            stepName = "default_revokes",
            targetRoleName = defaultReader?.name,
            statements = statements,
            skippedOwnedObjects = skipped,
            missingRequiredObjects = missing,
            unexpectedRetiredObjects = unexpectedRetired,
        )
    }

    fun planWriterGrants(
        projection: SchemaAclProjection,
        writerRoleName: String,
    ): FreshAclStatementPlan {
        require(writerRoleName.isNotBlank()) { "Writer role name must not be blank." }
        require('\u0000' !in writerRoleName) { "Writer role name must not contain NUL bytes." }
        require(writerRoleName != DefaultReadOnlyRoleName) {
            "Default read-only role '$DefaultReadOnlyRoleName' cannot be used as runtime writer role."
        }

        val role = projection.rolesByName[writerRoleName]
            ?: return FreshAclStatementPlan(
                stepName = "writer_grants",
                targetRoleName = writerRoleName,
                statements = emptyList(),
                missingTargetRole = writerRoleName,
            )

        val quotedSchema = quotePostgresIdentifier(projection.schema.schemaName)
        val quotedRole = quotePostgresIdentifier(role.name)
        val spec = SchemaWriterPrivileges.freshWriterGrantSpec

        val missing = mutableListOf<String>()
        val unexpectedRetired = collectUnexpectedRetiredObjects(projection)
        val skipped = mutableListOf<String>()
        val statements = mutableListOf<String>()

        if (projection.isSchemaOwner(role.oid)) {
            skipped += "schema:${projection.schema.schemaName}"
        } else {
            if (canManageSchemaAcl(projection)) {
                statements += "REVOKE CREATE ON SCHEMA $quotedSchema FROM $quotedRole"
            }
            statements += "GRANT USAGE ON SCHEMA $quotedSchema TO $quotedRole"
        }

        val presentManagedRelations = collectManagedRelationsForPlanning(projection, missing)
        val nonOwnedRelations = presentManagedRelations.filter { rel ->
            if (projection.isRelationOwner(role.oid, rel.oid)) {
                skipped += "relation:${rel.name}"
                false
            } else {
                true
            }
        }
        if (nonOwnedRelations.isNotEmpty()) {
            statements += "REVOKE ALL PRIVILEGES ON TABLE ${formatQualifiedRelations(quotedSchema, nonOwnedRelations)} FROM $quotedRole"
            val groupedByPrivileges = linkedMapOf<Set<TablePrivilege>, MutableList<RelationAcl>>()
            for (rel in nonOwnedRelations) {
                val grants = spec.relationPrivileges[rel.name].orEmpty()
                if (grants.isNotEmpty()) {
                    groupedByPrivileges.getOrPut(grants) { mutableListOf() }.add(rel)
                }
            }
            for ((grants, rels) in groupedByPrivileges) {
                val privSql = grants.sortedBy(TablePrivilege::ordinal).joinToString(", ", transform = TablePrivilege::name)
                statements += "GRANT $privSql ON TABLE ${formatQualifiedRelations(quotedSchema, rels)} TO $quotedRole"
            }
        }

        val nonOwnedSequences = mutableListOf<RelationAcl>()
        for (seqName in SchemaWriterPrivileges.sequencePolicies.keys.sorted()) {
            val seq = projection.sequencesByName[seqName]
            if (seq == null) {
                missing += "sequence:$seqName"
                continue
            }
            if (projection.isSequenceOwner(role.oid, seq.oid)) {
                skipped += "sequence:${seq.name}"
            } else {
                nonOwnedSequences += seq
            }
        }
        if (nonOwnedSequences.isNotEmpty()) {
            // Fresh empty DBs grant USAGE, SELECT only; never add UPDATE on audit or non-audit sequences.
            statements += "REVOKE ALL PRIVILEGES ON SEQUENCE ${formatQualifiedRelations(quotedSchema, nonOwnedSequences)} FROM $quotedRole"
            statements += "GRANT USAGE, SELECT ON SEQUENCE ${formatQualifiedRelations(quotedSchema, nonOwnedSequences)} TO $quotedRole"
        }

        val presentFunctions = collectManagedFunctionsForPlanning(projection, missing)
        for (fn in presentFunctions) {
            if (projection.isFunctionOwner(role.oid, fn.oid)) {
                skipped += "function:${fn.regSignature}"
                continue
            }
            val fnTarget = formatQualifiedFunction(quotedSchema, fn)
            statements += "REVOKE ALL PRIVILEGES ON FUNCTION $fnTarget FROM $quotedRole"
            if (fn.regSignature in spec.functionExecuteSignatures) {
                statements += "GRANT EXECUTE ON FUNCTION $fnTarget TO $quotedRole"
            }
        }

        return FreshAclStatementPlan(
            stepName = "writer_grants",
            targetRoleName = role.name,
            statements = statements,
            skippedOwnedObjects = skipped,
            missingRequiredObjects = missing,
            unexpectedRetiredObjects = unexpectedRetired,
        )
    }

    fun planReaderGrants(
        projection: SchemaAclProjection,
        readOnlyRoleName: String,
        enforceReadOnlyRole: Boolean = false,
    ): FreshAclStatementPlan {
        require(readOnlyRoleName.isNotBlank()) { "Read-only role name must not be blank." }
        require('\u0000' !in readOnlyRoleName) { "Read-only role name must not contain NUL bytes." }

        val role = projection.rolesByName[readOnlyRoleName]
            ?: return FreshAclStatementPlan(
                stepName = "reader_grants[$readOnlyRoleName]",
                targetRoleName = readOnlyRoleName,
                statements = emptyList(),
                missingTargetRole = readOnlyRoleName,
            )

        val unsafeAttrs = SchemaReaderPrivileges.collectUnsafeReaderAttributes(role).toMutableList()
        val missing = mutableListOf<String>()
        val unexpectedRetired = collectUnexpectedRetiredObjects(projection)

        val presentManagedRelations = collectManagedRelationsForPlanning(projection, missing)
        val presentSequences = projection.sequencesByName.values.sortedBy(RelationAcl::name)
        for (seqName in SchemaWriterPrivileges.sequencePolicies.keys.sorted()) {
            if (seqName !in projection.sequencesByName) {
                missing += "sequence:$seqName"
            }
        }
        val presentFunctions = collectManagedFunctionsForPlanning(projection, missing)

        if (projection.isSchemaOwner(role.oid)) {
            unsafeAttrs += "OWNS_SCHEMA(${projection.schema.schemaName})"
        }
        for (rel in presentManagedRelations) {
            if (projection.isRelationOwner(role.oid, rel.oid)) {
                unsafeAttrs += "OWNS_RELATION(${rel.name})"
            }
        }
        for (seq in presentSequences) {
            if (projection.isSequenceOwner(role.oid, seq.oid)) {
                unsafeAttrs += "OWNS_SEQUENCE(${seq.name})"
            }
        }
        for (fn in presentFunctions) {
            if (projection.isFunctionOwner(role.oid, fn.oid)) {
                unsafeAttrs += "OWNS_FUNCTION(${fn.regSignature})"
            }
        }
        if (unsafeAttrs.isNotEmpty()) {
            return FreshAclStatementPlan(
                stepName = "reader_grants[${role.name}]",
                targetRoleName = role.name,
                statements = emptyList(),
                missingRequiredObjects = missing,
                unsafeTargetRoleAttributes = unsafeAttrs,
                unexpectedRetiredObjects = unexpectedRetired,
            )
        }

        val quotedSchema = quotePostgresIdentifier(projection.schema.schemaName)
        val quotedRole = quotePostgresIdentifier(role.name)
        val statements = mutableListOf<String>()

        if (canManageSchemaAcl(projection)) {
            statements += "REVOKE CREATE ON SCHEMA $quotedSchema FROM $quotedRole"
        }
        if (presentManagedRelations.isNotEmpty()) {
            statements += "REVOKE ALL PRIVILEGES ON TABLE ${formatQualifiedRelations(quotedSchema, presentManagedRelations)} FROM $quotedRole"
        }
        if (presentSequences.isNotEmpty()) {
            statements += "REVOKE ALL PRIVILEGES ON SEQUENCE ${formatQualifiedRelations(quotedSchema, presentSequences)} FROM $quotedRole"
        }
        for (fn in presentFunctions) {
            statements += "REVOKE ALL PRIVILEGES ON FUNCTION ${formatQualifiedFunction(quotedSchema, fn)} FROM $quotedRole"
        }

        statements += "GRANT USAGE ON SCHEMA $quotedSchema TO $quotedRole"
        val publicRelations = presentManagedRelations.filter { it.name in SchemaReaderPrivileges.PublicReadOnlyRelations }
        if (publicRelations.isNotEmpty()) {
            statements += "GRANT SELECT ON TABLE ${formatQualifiedRelations(quotedSchema, publicRelations)} TO $quotedRole"
        }
        for (fn in presentFunctions) {
            if (fn.regSignature in freshReaderGrantSpec.functionExecuteSignatures) {
                statements += "GRANT EXECUTE ON FUNCTION ${formatQualifiedFunction(quotedSchema, fn)} TO $quotedRole"
            }
        }
        if (enforceReadOnlyRole) {
            statements += "ALTER ROLE $quotedRole SET default_transaction_read_only = on"
        }

        return FreshAclStatementPlan(
            stepName = "reader_grants[${role.name}]",
            targetRoleName = role.name,
            statements = statements,
            missingRequiredObjects = missing,
            unexpectedRetiredObjects = unexpectedRetired,
        )
    }

    fun planFreshBootstrap(
        projection: SchemaAclProjection,
        appRole: String? = null,
        readOnlyRole: String? = null,
    ): FreshAclBootstrapPlan {
        if (appRole != null) {
            require(appRole.isNotBlank()) { "App role name must not be blank." }
            require('\u0000' !in appRole) { "App role name must not contain NUL bytes." }
        }
        if (readOnlyRole != null) {
            require(readOnlyRole.isNotBlank()) { "Read-only role name must not be blank." }
            require('\u0000' !in readOnlyRole) { "Read-only role name must not contain NUL bytes." }
        }
        if (appRole != null && readOnlyRole != null) {
            require(appRole != readOnlyRole) {
                "Configured app role and read-only SQL role must be distinct (both were '$appRole')."
            }
        }

        val defaultRevokes = planDefaultRevokes(projection)
        val writerGrants = appRole?.let { planWriterGrants(projection, it) }
        val defaultReaderGrants = if (projection.defaultReaderRole != null) {
            planReaderGrants(projection, DefaultReadOnlyRoleName, enforceReadOnlyRole = false)
        } else {
            null
        }
        val customReaderGrants = when {
            readOnlyRole == null -> null
            readOnlyRole == DefaultReadOnlyRoleName && projection.defaultReaderRole != null -> null
            else -> planReaderGrants(projection, readOnlyRole, enforceReadOnlyRole = false)
        }

        return FreshAclBootstrapPlan(
            schemaName = projection.schema.schemaName,
            defaultRevokes = defaultRevokes,
            writerGrants = writerGrants,
            defaultReaderGrants = defaultReaderGrants,
            customReaderGrants = customReaderGrants,
        )
    }

    /**
     * Fresh empty-schema initialization ONLY. Applies [planFreshBootstrap] inside the caller's
     * active read-write transaction under a scoped `pg_catalog, pg_temp` `search_path`, then
     * immediately rereads [SchemaAclProjection] so callers never verify against stale ACL state.
     *
     * Must NEVER be invoked from startup gates (`requireKodexPostgresSchema`), `verifyReadOnlySqlRole`,
     * or verify-only `migrate` re-entry on an existing schema.
     */
    fun applyFreshBootstrapAndReread(
        connection: Connection,
        projection: SchemaAclProjection,
        appRole: String? = null,
        readOnlyRole: String? = null,
    ): FreshAclApplyResult {
        check(!connection.autoCommit) {
            "Fresh ACL bootstrap requires an active transaction (autoCommit = false)."
        }
        check(!connection.isReadOnly) {
            "Fresh ACL bootstrap must not run on a read-only connection."
        }
        check(projection.includeDefaultReaderIfPresent || DefaultReadOnlyRoleName in projection.requestedRoleNames) {
            "Fresh ACL bootstrap requires a projection that loaded '$DefaultReadOnlyRoleName' when present."
        }

        val plan = planFreshBootstrap(projection, appRole, readOnlyRole)
        check(plan.isReady) {
            "Cannot apply fresh ACL bootstrap on schema '${projection.schema.schemaName}': ${plan.formatNotReadyReasons()}."
        }

        if (plan.allStatements.isNotEmpty()) {
            val managedRelOids = SchemaWriterPrivileges.relationPolicies.keys
                .mapNotNull { projection.relationsByName[it]?.takeIf { rel -> rel.kind != "S" }?.oid }
            val managedSeqOids = projection.sequencesByName.values.map(RelationAcl::oid)
            val managedFnOids = collectManagedFunctionsForPlanning(projection, mutableListOf())
                .map(FunctionAcl::oid)
            check(projection.canCurrentUserManageObjects(managedRelOids, managedSeqOids, managedFnOids)) {
                "Current role '${projection.currentUserName}' lacks ownership required to apply fresh ACL bootstrap on schema '${projection.schema.schemaName}'."
            }
            withCatalogSearchPath(connection) {
                connection.createStatement().use { stmt ->
                    for (sql in plan.allStatements) {
                        stmt.execute(sql)
                    }
                }
            }
        }

        val extraRoles = buildSet {
            if (appRole != null) add(appRole)
            if (readOnlyRole != null) add(readOnlyRole)
        }
        val updatedProjection = projection.reread(connection, extraRoleNames = extraRoles)
        return FreshAclApplyResult(plan = plan, updatedProjection = updatedProjection)
    }

    private fun collectUnexpectedRetiredObjects(projection: SchemaAclProjection): List<String> = buildList {
        for (retiredName in SchemaCodeContract.RETIRED_PROJECTION_RELATIONS.sorted()) {
            if (retiredName in projection.relationsByName) {
                add("relation:$retiredName")
            }
        }
        val localFunctions = projection.functionsByOid.values.sortedWith(
            compareBy(FunctionAcl::name, FunctionAcl::identityArguments, FunctionAcl::oid),
        )
        for (fn in localFunctions) {
            if (fn.name in SchemaCodeContract.RETIRED_FUNCTION_NAMES) {
                add("function:${fn.name}(${fn.identityArguments})")
            }
        }
    }

    private fun collectManagedRelationsForPlanning(
        projection: SchemaAclProjection,
        missing: MutableList<String>,
    ): List<RelationAcl> = buildList {
        for (name in SchemaWriterPrivileges.relationPolicies.keys) {
            val rel = projection.relationsByName[name]?.takeIf { it.kind != "S" }
            if (rel == null) {
                missing += "relation:$name"
            } else {
                add(rel)
            }
        }
    }

    private fun collectManagedFunctionsForPlanning(
        projection: SchemaAclProjection,
        missing: MutableList<String>,
    ): List<FunctionAcl> {
        val localFunctions = projection.functionsByOid.values.sortedWith(
            compareBy(FunctionAcl::name, FunctionAcl::identityArguments, FunctionAcl::oid),
        )
        val matchedOids = mutableSetOf<Long>()
        val result = linkedMapOf<Long, FunctionAcl>()

        fun record(fn: FunctionAcl) {
            matchedOids += fn.oid
            result[fn.oid] = fn
        }

        for (contract in SchemaCodeContract.REQUIRED_FUNCTIONS) {
            val matches = localFunctions.filter {
                it.name == contract.name && it.identityArguments == contract.identityArguments
            }
            if (matches.isEmpty()) {
                missing += "function:${contract.name}(${contract.identityArguments})"
            } else {
                for (fn in matches) record(fn)
            }
        }
        for (sig in SchemaWriterPrivileges.functionPolicies.keys.sorted()) {
            for (fn in projection.functionsBySignature[sig].orEmpty()) {
                if (fn.oid !in matchedOids) record(fn)
            }
        }
        return result.values.toList()
    }

    private fun canManageSchemaAcl(projection: SchemaAclProjection): Boolean =
        projection.currentUserRole?.isSuperuser == true || projection.isSchemaOwner(projection.currentUserOid)

    private fun formatQualifiedRelations(quotedSchema: String, relations: List<RelationAcl>): String =
        relations.joinToString(", ") { "$quotedSchema.${quotePostgresIdentifier(it.name)}" }

    private fun formatQualifiedFunction(quotedSchema: String, fn: FunctionAcl): String =
        "$quotedSchema.${quotePostgresIdentifier(fn.name)}(${fn.argumentTypeNames.joinToString(", ")})"
}

private fun formatAclDifferencesSummary(
    header: String,
    differences: List<SchemaDifference>,
): String {
    if (differences.isEmpty()) return "$header: no differences."
    val details = differences.joinToString("; ") { diff ->
        "[${diff.objectType}] ${diff.objectName}.${diff.field}: expected=${diff.expected}, actual=${diff.actual}"
    }
    return "$header (${differences.size} difference(s)): $details"
}
