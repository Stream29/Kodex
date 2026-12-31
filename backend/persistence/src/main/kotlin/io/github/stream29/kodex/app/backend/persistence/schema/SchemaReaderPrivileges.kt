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
 * - Keeps reader/`PUBLIC`/`is_grantable` verification separate from non-owner runtime writer
 *   (`app_role`) verification, which lives in sibling [SchemaWriterPrivileges] in this file
 *   (reflecting `#3477:114475` / `#11078:4265:2` question 12).
 * - Does not enforce `aclexplode` unknown-grantee closure on private objects or bind the 14
 *   `PendingOwnerPolicy` function owners.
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

internal enum class RelationWriterPolicy {
    READ_ONLY_SELECT,
    AUDIT_SELECT_INSERT,
    POLICY_SELECT_UPDATE,
    FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL,
    OPTIONAL_DIRECTORY_SELECT_ONLY,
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
 * Pure declarative initial-grant specification for fresh empty databases.
 * Never executes DDL/GRANT/REVOKE and is not wired into `PostgresSchema.kt`.
 */
internal data class FreshWriterGrantSpec(
    val schemaPrivileges: Set<SchemaPrivilege>,
    val relationPrivileges: Map<String, Set<TablePrivilege>>,
    val sequencePrivileges: Map<String, Set<SequencePrivilege>>,
    val functionExecuteSignatures: Set<String>,
    val functionDoNotGrantSignatures: Set<String>,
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
}

internal data class FullAclMatrixReport(
    val readerReport: ReaderPrivilegeReport,
    val writerReport: WriterPrivilegeReport,
    val legacyConflictDiagnostics: List<LegacyConflictDiagnostic>,
    val pendingItems: List<PendingAclItem>,
) {
    val isValid: Boolean
        get() = readerReport.isValid && writerReport.isWriterValid
}

/**
 * Independent pure matrix and diagnostics for non-owner runtime writer (`app_role`) privileges
 * and fresh-database grant rules, incorporating `#3477:114475` / `#11078:4265:2` (question 12):
 * - Existing 4 trigger functions `EXECUTE` and 6 non-audit sequences `UPDATE`:
 *   NOT granted on fresh empty databases; OPTIONAL on existing non-owner runtime writers
 *   (presence or absence alone never produces a difference or startup rejection).
 * - 3 historical read-only functions (`agent_history_position`, `agent_history_frontier`,
 *   `is_public_agent_commit`): runtime writer MUST have effective `EXECUTE` without requiring
 *   a direct `GRANT`, without relying on `PUBLIC`, and without substituting the migrator role.
 *   Optional `migrationRole` is diagnosed separately.
 * - Decided bans remain enforced diagnostically (audit sequence forbids `UPDATE`; 4 catalog
 *   private functions and 3 optional `subagent_directory` functions forbid `EXECUTE`;
 *   read-only relations, `subagent_directory`, `cloud_admin_audit_logs`, `cloud_system_policy`,
 *   `agent_frozen_outcomes`, and writable business tables keep their decided boundaries).
 * - Conflicts with decided zero-privilege rules only produce read-only [LegacyConflictDiagnostic]
 *   records requiring separately approved explicit maintenance, dependency checks, convergence,
 *   and ACL reread — never startup/verify-only privilege mutation or automatic exemption.
 *
 * Explicit exclusions / unresolved items (kept in [pendingItems], never guessed or dropped):
 * - Does not bind the 14 `PendingOwnerPolicy` functions (4 v29 functions remain bound to `users`
 *   owner in `SchemaCodeContract.kt`).
 * - Does not delete `FO30` (`agent_frozen_outcomes` or its validators).
 * - Does not guess historical structural evidence (v18 12 items, `#9185:198` directory 3 items,
 *   or 3 trigger `WHEN` exact deparses).
 * - Not wired into `PostgresSchema.kt` or `PostgresSchemaCatalog.kt`; performs no DDL or SQL.
 */
internal object SchemaWriterPrivileges {
    private const val SubagentDirectoryRelation: String = "subagent_directory"
    private const val SchemaVersionRelation: String = "schema_version"
    private const val CatalogOwnerRevisionRelation: String = "catalog_owner_revision"
    private const val CloudAdminAuditLogsRelation: String = "cloud_admin_audit_logs"
    private const val CloudSystemPolicyRelation: String = "cloud_system_policy"
    private const val AgentFrozenOutcomesRelation: String = "agent_frozen_outcomes"
    private const val AuditSequenceName: String = "cloud_admin_audit_logs_audit_id_seq"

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

    internal val V29PolicyAndValidatorFunctionSignatures: Set<String> = setOf(
        "agent_sql_owner_ids()",
        "agent_sql_owner_token(text)",
        "agent_frozen_outcome_valid(jsonb)",
        "agent_pending_items_valid(jsonb,boolean)",
    )

    internal val CatalogPrivateFunctionSignatures: Set<String> = CatalogPrivateFunctions.toSet()

    internal val SubagentDirectoryFunctionSignatures: Set<String> = setOf(
        "subagent_head(integer)",
        "subagent_membership_changed()",
        "subagent_history_changed()",
    )

    private val RequiredWriterViewNames: Set<String> =
        SchemaCodeContract.REQUIRED_VIEWS.mapTo(linkedSetOf(), SchemaCodeContract.ViewContract::name)

    private val ReadOnlyWriterRelations: Set<String> =
        setOf(SchemaVersionRelation, CatalogOwnerRevisionRelation) + RequiredWriterViewNames

    private val SpecialPrivateRelations: Set<String> = setOf(
        CatalogOwnerRevisionRelation,
        CloudAdminAuditLogsRelation,
        CloudSystemPolicyRelation,
        AgentFrozenOutcomesRelation,
        SubagentDirectoryRelation,
    )

    private val WritableCrudRelations: Set<String> =
        (ManagedPrivateTables - SpecialPrivateRelations) +
            (SchemaReaderPrivileges.PublicReadOnlyRelations - RequiredWriterViewNames)

    internal val relationPolicies: Map<String, RelationWriterPolicy> = buildMap {
        for (name in ReadOnlyWriterRelations.sorted()) put(name, RelationWriterPolicy.READ_ONLY_SELECT)
        put(CloudAdminAuditLogsRelation, RelationWriterPolicy.AUDIT_SELECT_INSERT)
        put(CloudSystemPolicyRelation, RelationWriterPolicy.POLICY_SELECT_UPDATE)
        put(AgentFrozenOutcomesRelation, RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL)
        put(SubagentDirectoryRelation, RelationWriterPolicy.OPTIONAL_DIRECTORY_SELECT_ONLY)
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
        for (sig in CatalogPrivateFunctionSignatures.sorted()) {
            put(sig, FunctionWriterPolicy.FORBID_EXECUTE)
        }
        for (sig in SubagentDirectoryFunctionSignatures.sorted()) {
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
                RelationWriterPolicy.POLICY_SELECT_UPDATE -> setOf(TablePrivilege.SELECT, TablePrivilege.UPDATE)
                RelationWriterPolicy.OPTIONAL_DIRECTORY_SELECT_ONLY -> emptySet()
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
        // Fresh empty DBs do NOT grant EXECUTE on the 4 catalog private, 4 existing trigger, or 3 directory functions.
        functionDoNotGrantSignatures = (
            CatalogPrivateFunctionSignatures +
                ExistingTriggerFunctionSignatures +
                SubagentDirectoryFunctionSignatures
            ).toSortedSet(),
    )

    internal val pendingItems: List<PendingAclItem> = listOf(
        PendingAclItem(
            category = "owner_policy",
            target = "14 PendingOwnerPolicy functions (3 historical, 4 catalog revision, 4 existing trigger, 3 optional subagent_directory)",
            reason = "Question 12 does not decide proowner bindings; verify per installation/upgrade chain before pinning. " +
                "The 4 v29 functions keep MatchesRelationOwner(\"users\") in SchemaCodeContract.kt.",
        ),
        PendingAclItem(
            category = "structural_evidence",
            target = "v18 original 12 items (3 defaults, 7 CHECKs, 2 predicates)",
            reason = "Require independent full definitions or frozen historical proof; fresh samples do not substitute.",
        ),
        PendingAclItem(
            category = "structural_evidence",
            target = "#9185:198 optional subagent_directory 3 items (child_count>=0 CHECK, idx_subagent_waiting and idx_subagent_history predicates)",
            reason = "Tracked separately from v18 original 12 items; awaiting frozen PG17 deparse evidence.",
        ),
        PendingAclItem(
            category = "structural_evidence",
            target = "3 trigger WHEN clauses (tenants_fixed_identity, users_fixed_identity, optional subagent_moved)",
            reason = "Exact PG17 deparsed WHEN expressions remain pending; definitions/presence bits do not substitute.",
        ),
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

        val hasSubagentDirectory = SubagentDirectoryRelation in projection.relationsByName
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
                hasSubagentDirectory = hasSubagentDirectory,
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
                hasSubagentDirectory = hasSubagentDirectory,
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
    ): FullAclMatrixReport {
        val readerReport = SchemaReaderPrivileges.verify(projection, customReadOnlyRole)
        val writerReport = verify(projection, writerRoleName, migrationRoleName)
        val combinedConflicts = buildList {
            addAll(readerReport.publicDifferences.map(::toLegacyConflict))
            addAll(readerReport.grantableDifferences.map(::toLegacyConflict))
            addAll(readerReport.defaultReaderDifferences.map(::toLegacyConflict))
            addAll(readerReport.customReaderDifferences.map(::toLegacyConflict))
            addAll(writerReport.legacyConflictDiagnostics)
        }
        return FullAclMatrixReport(
            readerReport = readerReport,
            writerReport = writerReport,
            legacyConflictDiagnostics = combinedConflicts,
            pendingItems = writerReport.pendingItems,
        )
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
        hasSubagentDirectory: Boolean,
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

        for ((name, policy) in relationPolicies) {
            val rel = projection.relationsByName[name]
            if (rel == null) {
                if (policy != RelationWriterPolicy.OPTIONAL_DIRECTORY_SELECT_ONLY || hasSubagentDirectory) {
                    objectDiffs.diff("relation", name, "exists", "present", "missing")
                }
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
                RelationWriterPolicy.POLICY_SELECT_UPDATE -> Triple(
                    setOf(TablePrivilege.SELECT, TablePrivilege.UPDATE),
                    PolicyForbiddenTablePrivileges,
                    PolicyForbiddenColumnPrivileges,
                )
                RelationWriterPolicy.FROZEN_OUTCOME_SELECT_INSERT_NO_COLUMN_ACL -> Triple(
                    setOf(TablePrivilege.SELECT, TablePrivilege.INSERT),
                    AuditForbiddenTablePrivileges,
                    AuditForbiddenColumnPrivileges,
                )
                RelationWriterPolicy.OPTIONAL_DIRECTORY_SELECT_ONLY -> {
                    val hasSelect = TablePrivilege.SELECT in tablePrivs
                    observations.observe(
                        "relation_acl",
                        label,
                        "optional_select",
                        if (hasSelect) "present" else "absent (fallback allowed)",
                    )
                    Triple(emptySet(), ReadOnlyForbiddenTablePrivileges, ReadOnlyForbiddenColumnPrivileges)
                }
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
            if (projection.isRelationOwner(role.oid, seq.oid)) {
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
        hasSubagentDirectory: Boolean,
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

        val contracts = if (hasSubagentDirectory) {
            SchemaCodeContract.REQUIRED_FUNCTIONS + SchemaCodeContract.OPTIONAL_SUBAGENT_DIRECTORY_FUNCTIONS
        } else {
            SchemaCodeContract.REQUIRED_FUNCTIONS
        }

        for (contract in contracts) {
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

        if (!hasSubagentDirectory) {
            for (contract in SchemaCodeContract.OPTIONAL_SUBAGENT_DIRECTORY_FUNCTIONS) {
                val matches = localFunctions.filter {
                    it.name == contract.name && it.identityArguments == contract.identityArguments
                }
                for (fn in matches) {
                    record(fn, FunctionWriterPolicy.FORBID_EXECUTE)
                }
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
     * Direct and inherited non-owner grants are both accepted through `pg_has_role(..., 'USAGE')`.
     */
    private fun resolveNonPublicExecuteSource(
        projection: SchemaAclProjection,
        role: RoleProjection,
        fn: FunctionAcl,
    ): String? = when {
        projection.isFunctionOwner(role.oid, fn.oid) -> "owner"
        role.isSuperuser -> "superuser"
        fn.aclEntries.any { entry ->
            !entry.isPublic &&
                entry.privilegeType == FunctionPrivilege.EXECUTE.name &&
                projection.hasRoleUsage(role.oid, entry.granteeOid)
        } -> "non_public_grant"
        else -> null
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
