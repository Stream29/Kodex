package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.CatalogPrivateFunctions
import io.github.stream29.kodex.agentstorage.postgres.ReadOnlyFunctions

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
}

/**
 * Pure verifier for `PUBLIC`, `is_grantable`, default `kodex_sql_ro`, and custom read-only
 * SQL role privileges against a factual [SchemaAclProjection].
 *
 * Scope (kanban L37-L42):
 * - Enforces zero privileges for `PUBLIC` across target schema `CREATE`, all managed relations
 *   (5 public relations, private tables, `schema_version`, optional `subagent_directory`),
 *   all sequences in the target schema, and all managed functions (3 historical read-only,
 *   2 policy, 4 catalog private, 2 v29 validators, 4 existing trigger functions, and optional
 *   3 `subagent_directory` functions when present).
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
 * - Does not enforce writer (`app_role`) privileges, writer upper bounds, `aclexplode`
 *   unknown-grantee closure on private objects, or any unresolved compatibility policy
 *   from `public-9835-201.txt` (4 trigger functions, 3 historical functions, and 6 non-audit
 *   sequences for non-owner `app_role`).
 * - Does not inspect `SchemaAclProjection.defaultAcls` directly (no policy rule defined for
 *   global/schema `pg_default_acl` entries); effective grants created by default privileges on
 *   managed objects are caught through the effective privilege and raw ACL checks here.
 */
internal object SchemaReaderPrivileges {
    private const val SubagentDirectoryRelation: String = "subagent_directory"
    private const val SchemaVersionRelation: String = "schema_version"
    private const val PublicRoleLabel: String = "PUBLIC"

    private val PublicReadOnlyTableNames: Set<String> = setOf(
        "agents",
        "agent_commits",
        "acp_client_configs",
    )

    internal val PublicReadOnlyRelations: Set<String> =
        PublicReadOnlyTableNames + SchemaCodeContract.REQUIRED_VIEWS.map(SchemaCodeContract.ViewContract::name)

    private val PolicyFunctionSignatures: List<String> = listOf(
        "agent_sql_owner_ids()",
        "agent_sql_owner_token(text)",
    )

    internal val ReaderAllowedFunctionSignatures: Set<String> =
        (ReadOnlyFunctions + PolicyFunctionSignatures).toSet()

    private val RequiredPrivateRelations: Set<String> =
        (ManagedPrivateTables - SubagentDirectoryRelation) + SchemaVersionRelation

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

        val hasSubagentDirectory = SubagentDirectoryRelation in projection.relationsByName
        val publicRelations = resolveRelations(projection, PublicReadOnlyRelations, required = true, objectDiffs)
        val requiredPrivateRelations = resolveRelations(projection, RequiredPrivateRelations, required = true, objectDiffs)
        val optionalPrivateRelations = if (hasSubagentDirectory) {
            resolveRelations(projection, setOf(SubagentDirectoryRelation), required = true, objectDiffs)
        } else {
            emptyList()
        }
        val privateRelations = requiredPrivateRelations + optionalPrivateRelations
        val allManagedRelations = publicRelations + privateRelations
        val allSequences = projection.sequencesByName.values.sortedBy(RelationAcl::name)

        val resolvedFunctions = resolveManagedFunctions(projection, hasSubagentDirectory, objectDiffs)

        verifySchemaPublicAndGrantable(projection, publicDiffs, grantableDiffs)
        verifyRelationsPublicAndGrantable(projection, allManagedRelations, publicDiffs, grantableDiffs)
        verifySequencesPublicAndGrantable(projection, allSequences, publicDiffs, grantableDiffs)
        verifyFunctionsPublicAndGrantable(projection, resolvedFunctions.allFunctions, publicDiffs, grantableDiffs)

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
        hasSubagentDirectory: Boolean,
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

        val contractsToCheck = if (hasSubagentDirectory) {
            SchemaCodeContract.REQUIRED_FUNCTIONS + SchemaCodeContract.OPTIONAL_SUBAGENT_DIRECTORY_FUNCTIONS
        } else {
            SchemaCodeContract.REQUIRED_FUNCTIONS
        }

        for (contract in contractsToCheck) {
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

        // Also include any optional subagent_directory function left behind even if the table is absent.
        if (!hasSubagentDirectory) {
            for (contract in SchemaCodeContract.OPTIONAL_SUBAGENT_DIRECTORY_FUNCTIONS) {
                val matches = localFunctions.filter {
                    it.name == contract.name && it.identityArguments == contract.identityArguments
                }
                for (fn in matches) {
                    record(fn, isAllowedForReaders = false)
                }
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
        for (sig in CatalogPrivateFunctions) {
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
    }

    private fun collectUnsafeReaderAttributes(role: RoleProjection): List<String> = buildList {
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
