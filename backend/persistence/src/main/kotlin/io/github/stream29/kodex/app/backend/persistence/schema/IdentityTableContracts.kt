package io.github.stream29.kodex.app.backend.persistence.schema

private val AscNullsLast: IndexKeyOrder = IndexKeyOrder(descending = false, nullsFirst = false)
private val TextOps: OpclassExpectation = OpclassExpectation(expectedName = "text_ops")

/**
 * Hand-written structural contracts for the five identity, tenant, invitation, and email
 * verification tables (`tenants`, `users`, `tenant_invitations`, `email_challenges`,
 * `email_send_limits`).
 *
 * Scope boundaries:
 * - Covers table attributes, columns, keys, constraints (including closed `contype` counts for
 *   `email_challenges` and `email_send_limits`), and indexes (with sort order, `INCLUDE`,
 *   collation, opclass, and partial-index predicates).
 * - Excludes independent sequence lists, RLS policies, triggers/functions, ACL/privilege rules,
 *   and comparison logic.
 * - Unnamed PK/UNIQUE constraints bind their backing indexes strictly via
 *   `pg_constraint.conindid` ([IndexBinding.ByConstraintOid]).
 * - Explicitly named constraints consumed at runtime (such as `users_username_key` and
 *   `users_email_key`) and v26/v30/v32 named constraints match `conname` verbatim.
 * - Baseline retired-table, retired-constraint, and retired-index lists contain no entries on
 *   these five tables (`retiredConstraints` and `retiredIndexes` remain empty).
 */
internal val identityTableContracts: List<TableStructureContract> = listOf(
    tenantsContract(),
    usersContract(),
    tenantInvitationsContract(),
    emailChallengesContract(),
    emailSendLimitsContract(),
)

private const val UuidDefaultExpression: String = "(gen_random_uuid())::text"
private const val ThreeRoleCheckSuffix: String = "= ANY (ARRAY['owner'::text, 'admin'::text, 'member'::text])))"

// Exact 28 Unicode whitespace code points evaluated from U&'...' in PostgresSchema.kt:1083 / cloud-v30.sql:62.
private const val DisplayNameWhitespaceChars: String =
    "\u0009\u000A\u000B\u000C\u000D\u001C\u001D\u001E\u001F\u0020\u00A0\u1680" +
        "\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A" +
        "\u2028\u2029\u202F\u205F\u3000"

private fun columnKey(
    ordinal: Int,
    column: String,
    collation: CollationKind,
    opclass: OpclassExpectation = OpclassExpectation(),
): IndexKeySlotContract = IndexKeySlotContract(
    ordinal = ordinal,
    target = IndexKeyTarget.Column(column),
    order = AscNullsLast,
    collation = collation,
    opclass = opclass,
)

private fun backingBtreeIndex(
    primary: Boolean,
    keySlots: List<IndexKeySlotContract>,
): IndexContract = IndexContract(
    binding = IndexBinding.ByConstraintOid,
    method = "btree",
    unique = true,
    primary = primary,
    exclusion = false,
    immediate = true,
    nullsNotDistinct = false,
    valid = true,
    ready = true,
    live = true,
    keySlots = keySlots,
    includeColumns = emptyList(),
    predicate = IndexPredicateExpectation.None,
)

private fun standaloneBtreeIndex(
    name: String,
    unique: Boolean,
    keySlots: List<IndexKeySlotContract>,
    predicate: IndexPredicateExpectation = IndexPredicateExpectation.None,
): IndexContract = IndexContract(
    binding = IndexBinding.ByName(name),
    method = "btree",
    unique = unique,
    primary = false,
    exclusion = false,
    immediate = true,
    nullsNotDistinct = false,
    valid = true,
    ready = true,
    live = true,
    keySlots = keySlots,
    includeColumns = emptyList(),
    predicate = predicate,
)

private fun builtinCheck(
    name: String,
    definition: String,
): CheckConstraint = CheckConstraint(
    name = name,
    searchPathScope = CheckDeparseScope.BUILTIN,
    definition = CheckDefinitionExpectation.ExactOneOf(setOf(definition)),
    validated = true,
    deferrable = false,
    initiallyDeferred = false,
    noInherit = false,
)

private fun tenantsContract(): TableStructureContract = TableStructureContract(
    name = "tenants",
    kind = "r",
    persistence = "p",
    optional = false,
    forbidInheritance = true,
    columns = setOf(
        ColumnContract(
            name = "tenant_id",
            type = "text",
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf(UuidDefaultExpression)),
            collation = CollationKind.Default,
        ),
        ColumnContract(name = "name", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "created_at", type = "timestamptz", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "updated_at", type = "timestamptz", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "deleting_at", type = "timestamptz", notNull = false, collation = CollationKind.None),
    ),
    constraints = listOf(
        PrimaryKeyConstraint(
            name = null,
            columns = listOf("tenant_id"),
            backingIndex = backingBtreeIndex(
                primary = true,
                keySlots = listOf(columnKey(1, "tenant_id", CollationKind.Default)),
            ),
        ),
        builtinCheck(
            name = "tenants_tenant_id_uuid_check",
            definition = "CHECK (((tenant_id COLLATE \"C\") ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}${'$'}'::text))",
        ),
    ),
    closedConstraintCounts = null,
    indexes = listOf(
        standaloneBtreeIndex(
            name = "tenants_deleting_at_idx",
            unique = false,
            keySlots = listOf(columnKey(1, "deleting_at", CollationKind.None)),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("(deleting_at IS NOT NULL)")),
        ),
    ),
    retiredConstraints = emptySet(),
    retiredIndexes = emptySet(),
)

private fun usersContract(): TableStructureContract = TableStructureContract(
    name = "users",
    kind = "r",
    persistence = "p",
    optional = false,
    forbidInheritance = true,
    columns = setOf(
        ColumnContract(
            name = "user_id",
            type = "text",
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf(UuidDefaultExpression)),
            collation = CollationKind.Default,
        ),
        ColumnContract(name = "tenant_id", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "username", type = "text", notNull = true, collation = CollationKind.C),
        ColumnContract(name = "email", type = "text", notNull = false, collation = CollationKind.C),
        ColumnContract(name = "email_verified_at", type = "timestamptz", notNull = false, collation = CollationKind.None),
        ColumnContract(name = "display_name", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "password_hash", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "password_updated_at", type = "timestamptz", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "tenant_role", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "deleting_at", type = "timestamptz", notNull = false, collation = CollationKind.None),
        ColumnContract(name = "created_at", type = "timestamptz", notNull = true, collation = CollationKind.None),
    ),
    constraints = listOf(
        PrimaryKeyConstraint(
            name = null,
            columns = listOf("user_id"),
            backingIndex = backingBtreeIndex(
                primary = true,
                keySlots = listOf(columnKey(1, "user_id", CollationKind.Default)),
            ),
        ),
        UniqueConstraint(
            name = null,
            columns = listOf("user_id", "tenant_id"),
            backingIndex = backingBtreeIndex(
                primary = false,
                keySlots = listOf(
                    columnKey(1, "user_id", CollationKind.Default),
                    columnKey(2, "tenant_id", CollationKind.Default),
                ),
            ),
        ),
        ForeignKeyConstraint(
            name = null,
            columns = listOf("tenant_id"),
            referencedTable = "tenants",
            referencedColumns = listOf("tenant_id"),
            deleteAction = ForeignKeyAction.Restrict,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            requireSameColumnTypeAndCollation = true,
        ),
        // Explicitly named UNIQUE constraints consumed by PostgresUserTenantStore.kt:109.
        UniqueConstraint(
            name = "users_username_key",
            columns = listOf("username"),
            backingIndex = backingBtreeIndex(
                primary = false,
                keySlots = listOf(columnKey(1, "username", CollationKind.C, TextOps)),
            ),
        ),
        UniqueConstraint(
            name = "users_email_key",
            columns = listOf("email"),
            backingIndex = backingBtreeIndex(
                primary = false,
                keySlots = listOf(columnKey(1, "email", CollationKind.C, TextOps)),
            ),
        ),
        builtinCheck(
            name = "users_tenant_role_check",
            definition = "CHECK ((tenant_role $ThreeRoleCheckSuffix",
        ),
        builtinCheck(
            name = "users_user_id_uuid_check",
            definition = "CHECK (((user_id COLLATE \"C\") ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}${'$'}'::text))",
        ),
        builtinCheck(
            name = "users_username_check",
            definition = "CHECK (((username ~ '^[a-z0-9][a-z0-9._-]{0,63}${'$'}'::text) AND (username !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}${'$'}'::text)))",
        ),
        builtinCheck(
            name = "users_email_check",
            definition = "CHECK (((email IS NULL) OR ((char_length(email) <= 254) AND (char_length(split_part(email, '@'::text, 1)) <= 64) AND (email ~ '^[a-z0-9_+%-]+(\\.[a-z0-9_+%-]+)*@[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+${'$'}'::text))))",
        ),
        builtinCheck(
            name = "users_display_name_check",
            definition = "CHECK (((display_name <> ''::text) AND (btrim(display_name, '$DisplayNameWhitespaceChars'::text) = display_name) AND ((display_name COLLATE \"C\") !~ '[\\u0001-\\u001f\\u007f-\\u009f]'::text)))",
        ),
        builtinCheck(
            name = "users_email_verified_at_check",
            definition = "CHECK (((email_verified_at IS NULL) OR (email IS NOT NULL)))",
        ),
    ),
    closedConstraintCounts = null,
    indexes = listOf(
        standaloneBtreeIndex(
            name = "users_single_active_owner_idx",
            unique = true,
            keySlots = listOf(columnKey(1, "tenant_id", CollationKind.Default)),
            predicate = IndexPredicateExpectation.ExactOneOf(
                setOf("((tenant_role = 'owner'::text) AND (deleting_at IS NULL))"),
            ),
        ),
        standaloneBtreeIndex(
            name = "users_active_tenant_user_idx",
            unique = false,
            keySlots = listOf(
                columnKey(1, "tenant_id", CollationKind.Default),
                columnKey(2, "user_id", CollationKind.Default),
            ),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("(deleting_at IS NULL)")),
        ),
    ),
    retiredConstraints = emptySet(),
    retiredIndexes = emptySet(),
)

private fun tenantInvitationsContract(): TableStructureContract = TableStructureContract(
    name = "tenant_invitations",
    kind = "r",
    persistence = "p",
    optional = false,
    forbidInheritance = true,
    columns = setOf(
        ColumnContract(name = "invite_id", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "tenant_id", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "role", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "token_hash", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "invited_by", type = "text", notNull = false, collation = CollationKind.Default),
        ColumnContract(name = "expires_at", type = "timestamptz", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "accepted_at", type = "timestamptz", notNull = false, collation = CollationKind.None),
        ColumnContract(name = "accepted_user_id", type = "text", notNull = false, collation = CollationKind.Default),
        ColumnContract(name = "created_at", type = "timestamptz", notNull = true, collation = CollationKind.None),
    ),
    constraints = listOf(
        PrimaryKeyConstraint(
            name = null,
            columns = listOf("invite_id"),
            backingIndex = backingBtreeIndex(
                primary = true,
                keySlots = listOf(columnKey(1, "invite_id", CollationKind.Default)),
            ),
        ),
        UniqueConstraint(
            name = null,
            columns = listOf("token_hash"),
            backingIndex = backingBtreeIndex(
                primary = false,
                keySlots = listOf(columnKey(1, "token_hash", CollationKind.Default)),
            ),
        ),
        ForeignKeyConstraint(
            name = null,
            columns = listOf("tenant_id"),
            referencedTable = "tenants",
            referencedColumns = listOf("tenant_id"),
            deleteAction = ForeignKeyAction.Cascade,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            requireSameColumnTypeAndCollation = true,
        ),
        ForeignKeyConstraint(
            name = null,
            columns = listOf("invited_by"),
            referencedTable = "users",
            referencedColumns = listOf("user_id"),
            deleteAction = ForeignKeyAction.SetNull,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            requireSameColumnTypeAndCollation = true,
        ),
        ForeignKeyConstraint(
            name = null,
            columns = listOf("accepted_user_id"),
            referencedTable = "users",
            referencedColumns = listOf("user_id"),
            deleteAction = ForeignKeyAction.SetNull,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            requireSameColumnTypeAndCollation = true,
        ),
        builtinCheck(
            name = "tenant_invitations_role_check",
            definition = "CHECK ((role $ThreeRoleCheckSuffix",
        ),
    ),
    closedConstraintCounts = null,
    indexes = emptyList(),
    retiredConstraints = emptySet(),
    retiredIndexes = emptySet(),
)

private fun emailChallengesContract(): TableStructureContract = TableStructureContract(
    name = "email_challenges",
    kind = "r",
    persistence = "p",
    optional = false,
    forbidInheritance = true,
    columns = setOf(
        ColumnContract(name = "invite_id", type = "text", notNull = false, collation = CollationKind.Default),
        ColumnContract(name = "user_id", type = "text", notNull = false, collation = CollationKind.Default),
        ColumnContract(name = "target_digest", type = "bytea", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "generation_salt", type = "bytea", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "code_mac", type = "bytea", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "expires_at", type = "timestamptz", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "attempts_left", type = "int4", notNull = true, collation = CollationKind.None),
    ),
    constraints = listOf(
        UniqueConstraint(
            name = "email_challenges_invite_id_key",
            columns = listOf("invite_id"),
            backingIndex = backingBtreeIndex(
                primary = false,
                keySlots = listOf(columnKey(1, "invite_id", CollationKind.Default, TextOps)),
            ),
        ),
        UniqueConstraint(
            name = "email_challenges_user_id_key",
            columns = listOf("user_id"),
            backingIndex = backingBtreeIndex(
                primary = false,
                keySlots = listOf(columnKey(1, "user_id", CollationKind.Default, TextOps)),
            ),
        ),
        ForeignKeyConstraint(
            name = "email_challenges_invite_id_fkey",
            columns = listOf("invite_id"),
            referencedTable = "tenant_invitations",
            referencedColumns = listOf("invite_id"),
            deleteAction = ForeignKeyAction.Cascade,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            requireSameColumnTypeAndCollation = true,
        ),
        ForeignKeyConstraint(
            name = "email_challenges_user_id_fkey",
            columns = listOf("user_id"),
            referencedTable = "users",
            referencedColumns = listOf("user_id"),
            deleteAction = ForeignKeyAction.Cascade,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            requireSameColumnTypeAndCollation = true,
        ),
        builtinCheck(
            name = "email_challenges_subject_check",
            definition = "CHECK (((invite_id IS NOT NULL) <> (user_id IS NOT NULL)))",
        ),
        builtinCheck(
            name = "email_challenges_target_digest_check",
            definition = "CHECK ((octet_length(target_digest) = 32))",
        ),
        builtinCheck(
            name = "email_challenges_generation_salt_check",
            definition = "CHECK ((octet_length(generation_salt) = 16))",
        ),
        builtinCheck(
            name = "email_challenges_code_mac_check",
            definition = "CHECK ((octet_length(code_mac) = 32))",
        ),
        builtinCheck(
            name = "email_challenges_attempts_left_check",
            definition = "CHECK (((attempts_left >= 1) AND (attempts_left <= 5)))",
        ),
    ),
    closedConstraintCounts = ConstraintTypeCounts(
        check = 5,
        primaryKey = 0,
        unique = 2,
        foreignKey = 2,
        exclusion = 0,
        trigger = 0,
    ),
    indexes = listOf(
        standaloneBtreeIndex(
            name = "idx_email_challenges_expires_at",
            unique = false,
            keySlots = listOf(columnKey(1, "expires_at", CollationKind.None)),
            predicate = IndexPredicateExpectation.None,
        ),
    ),
    retiredConstraints = emptySet(),
    retiredIndexes = emptySet(),
)

private fun emailSendLimitsContract(): TableStructureContract = TableStructureContract(
    name = "email_send_limits",
    kind = "r",
    persistence = "p",
    optional = false,
    forbidInheritance = true,
    columns = setOf(
        ColumnContract(name = "dimension", type = "text", notNull = true, collation = CollationKind.Default),
        ColumnContract(name = "key_digest", type = "bytea", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "window_start", type = "timestamptz", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "send_count", type = "int4", notNull = true, collation = CollationKind.None),
        ColumnContract(name = "last_sent_at", type = "timestamptz", notNull = true, collation = CollationKind.None),
    ),
    constraints = listOf(
        PrimaryKeyConstraint(
            name = "email_send_limits_pkey",
            columns = listOf("dimension", "key_digest"),
            backingIndex = backingBtreeIndex(
                primary = true,
                keySlots = listOf(
                    columnKey(1, "dimension", CollationKind.Default),
                    columnKey(2, "key_digest", CollationKind.None),
                ),
            ),
        ),
        builtinCheck(
            name = "email_send_limits_dimension_check",
            definition = "CHECK ((dimension = ANY (ARRAY['email'::text, 'invite'::text, 'user'::text])))",
        ),
        builtinCheck(
            name = "email_send_limits_key_digest_check",
            definition = "CHECK ((octet_length(key_digest) = 32))",
        ),
        builtinCheck(
            name = "email_send_limits_send_count_check",
            definition = "CHECK (((send_count >= 1) AND (send_count <= 5)))",
        ),
    ),
    closedConstraintCounts = ConstraintTypeCounts(
        check = 3,
        primaryKey = 1,
        unique = 0,
        foreignKey = 0,
        exclusion = 0,
        trigger = 0,
    ),
    indexes = listOf(
        standaloneBtreeIndex(
            name = "idx_email_send_limits_window_start",
            unique = false,
            keySlots = listOf(
                columnKey(1, "window_start", CollationKind.None),
                columnKey(2, "last_sent_at", CollationKind.None),
            ),
            predicate = IndexPredicateExpectation.None,
        ),
    ),
    retiredConstraints = emptySet(),
    retiredIndexes = emptySet(),
)
