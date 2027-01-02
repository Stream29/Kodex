package io.github.stream29.kodex.app.backend.persistence.schema

private val ascOrder = IndexKeyOrder(descending = false, nullsFirst = false)
private val descNullsLastOrder = IndexKeyOrder(descending = true, nullsFirst = false)
private val descNullsFirstOrder = IndexKeyOrder(descending = true, nullsFirst = true)

/**
 * Hand-written structural contracts for the 10 Agent tables under the unified 0.24.0 cutover
 * (R5 §2.1 / M4 + RL33 §3/§7/§8): `agents`, `agent_commits`, `agent_frozen_outcomes`,
 * `agent_compact_receipts`, `agent_acp_session_cursors`, `acp_client_configs`, `scheduled_jobs`,
 * `schedules`, `pending_events`, and `pg_wakeup_outbox`.
 * Legacy projection tables `catalog_owner_revision` and `subagent_directory` are removed from
 * this contract list (table-level retirement is supplied via `retiredRelations` in
 * `managedSchemaContract`).
 *
 * Scope boundaries:
 * - Reuses `SchemaContract.kt` and `CatalogProjection.kt` types without modifying them.
 * - Declares columns, constraints, constraint backing indexes (`ByConstraintOid`), standalone
 *   indexes (`ByName`, including `IndexKeyOrder`, `INCLUDE`, and predicates), and explicit
 *   retired constraints/indexes.
 * - Excludes independent sequence lists, RLS flags/policies, ACLs/privileges, and comparators.
 * - Expectations are authored manually from `PostgresSchema.kt`, `cloud-v29-verify.sql`,
 *   historical migration scripts, verified local Git history (`public-10702-67.txt`),
 *   `54-pg-observe` dual-schema PG17.12 facts
 *   (`facts_single_public.json` / `facts_custom_schema.json`), `unblock27/pg17-observed`
 *   PG17.12 observations (`historical.json` from `v0.15.0` `ab7bbd742`, `fresh.json`, and
 *   `memberddl.json`), and `matrix.md` §5.3; never parsed or generated from DDL or facts.
 * - All 10 Agent tables' column defaults, CHECK constraints, and index predicates
 *   remain exact hand-written expectations (`None` / `ExactOneOf`, zero `PendingObservation`).
 * - R5 §2.1 / M4 / U03 + RL33 §3/§7/§8 target state on `agents`: the 7 durable projection columns
 *   (`durable_phase`, `has_pending_ask`, `root_agent_id`, `head_commit_index`, `durable_version`,
 *   `child_count`, `activity_at`) have explicit no-default expectations
 *   (`ColumnDefaultExpectation.None`, with only `activity_at` nullable); `cancelling_handoff_pending`
 *   is `NOT NULL DEFAULT false`; legacy `catalog_frontier` and `agents_catalog_frontier_check` are
 *   removed (`agents_catalog_frontier_check` is in `retiredConstraints`); RL33 replaces boolean
 *   `turn_open` / `agents_turn_open_check` / `idx_agents_turn_open` with three-state `turn_status`
 *   (`'parked'`, `'open'`, `'interrupted'`, `NOT NULL DEFAULT 'parked'`), `agents_turn_status_check`,
 *   and `idx_agents_turn_non_parked` (retiring `agents_turn_open_check` and `idx_agents_turn_open`),
 *   and adds private table `agent_acp_session_cursors` (K); all 15 standalone `agents` indexes
 *   include the 4 M4 root paths, 2 §6.3 direct-subagent partial indexes, `idx_agents_turn_non_parked`,
 *   and `idx_agents_cancelling_handoff` (moving superseded `idx_agents_owner_unarchived_updated`,
 *   `idx_agents_roots_owner_env_cwd`, and `idx_agents_turn_open` to `retiredIndexes`); `schedules`
 *   adds `version int8 NOT NULL` (no default) and `schedules_version_positive`
 *   (`CHECK ((version >= 1))`). New R5/RL33 CHECK/predicate/default deparses await PG17 runtime confirmation.
 *
 * Historical naming and retirement notes:
 * - Unnamed PK/FK/UNIQUE constraints set `name = null` and bind backing indexes strictly via
 *   `pg_constraint.conindid` ([IndexBinding.ByConstraintOid]).
 * - Unnamed CHECKs from `agent-tables-v18.sql:4-6,68-72`, `JobSchema.kt:19-46`, and
 *   `PostgresSchema.kt:175` set `name = null` (kanban L29).
 * - `agents.agents_revert_clock_check` was explicitly renamed from `agents_cache_nonce_check`
 *   in `v11-to-v12.sql:52`, and explicitly dropped/recreated with `revert_clock >= 0` (and
 *   `DEFAULT 0`, replacing pre-v18 `DEFAULT 1` / `>= 1`) by `V17ToV18MigrationMain.kt`
 *   (`0672ae0d1:103-104`, `v0.15.0:145-146`).
 * - `agents.agents_turn_clock_check` and `schedules.schedules_schedule_id_check` omit an
 *   explicit `CONSTRAINT` clause in fresh DDL (`PostgresSchema.kt:192,241`) and historical
 *   `v6-to-v7.sql:62`, relying on PostgreSQL default naming; they retain the explicit names
 *   expected by `PostgresSchema.kt:566,597` pending frozen-upgrade confirmation (`matrix.md:224`).
 * - `agent_commits.idx_agent_commits_agent_index_part` is an explicitly named UNIQUE constraint
 *   with `indnkeyatts = 3`, `indnatts = 4`, and `INCLUDE (commit_type)`.
 * - `agent_frozen_outcomes`, `agent_commits.agent_commits_pending_public_check`, and
 *   `pending_events.terminal_environment_id` absorb the structural rules from
 *   `cloud-v29-verify.sql:12-55` (retired from startup once absorbed).
 */
internal val agentTableContracts: List<TableStructureContract> = listOf(
    agentsContract(),
    agentCommitsContract(),
    agentFrozenOutcomesContract(),
    agentCompactReceiptsContract(),
    agentAcpSessionCursorsContract(),
    acpClientConfigsContract(),
    scheduledJobsContract(),
    schedulesContract(),
    pendingEventsContract(),
    pgWakeupOutboxContract(),
)

private fun nonTextCol(
    name: String,
    type: String,
    notNull: Boolean,
    identity: String = "",
    default: ColumnDefaultExpectation = ColumnDefaultExpectation.None,
): ColumnContract = ColumnContract(
    name = name,
    type = type,
    typeModifier = -1,
    notNull = notNull,
    identity = identity,
    default = default,
    collation = CollationKind.None,
)

private fun textCol(
    name: String,
    notNull: Boolean,
    collation: CollationKind = CollationKind.Default,
    default: ColumnDefaultExpectation = ColumnDefaultExpectation.None,
): ColumnContract = ColumnContract(
    name = name,
    type = "text",
    typeModifier = -1,
    notNull = notNull,
    default = default,
    collation = collation,
)

private fun keySlot(
    ordinal: Int,
    column: String,
    collation: CollationKind = CollationKind.None,
    order: IndexKeyOrder = ascOrder,
): IndexKeySlotContract = IndexKeySlotContract(
    ordinal = ordinal,
    target = IndexKeyTarget.Column(column),
    order = order,
    collation = collation,
)

private fun exactDefault(expression: String): ColumnDefaultExpectation.ExactOneOf =
    ColumnDefaultExpectation.ExactOneOf(setOf(expression))

private fun exactCheck(definition: String): CheckDefinitionExpectation.ExactOneOf =
    CheckDefinitionExpectation.ExactOneOf(setOf(definition))

private fun exactPredicate(predicate: String): IndexPredicateExpectation.ExactOneOf =
    IndexPredicateExpectation.ExactOneOf(setOf(predicate))

private fun pkConstraint(
    name: String? = null,
    keySlots: List<IndexKeySlotContract>,
    backingName: String? = null,
): PrimaryKeyConstraint = PrimaryKeyConstraint(
    name = name,
    columns = keySlots.map { (it.target as IndexKeyTarget.Column).name },
    backingIndex = IndexContract(
        binding = IndexBinding.ByConstraintOid,
        requiredName = backingName,
        unique = true,
        primary = true,
        keySlots = keySlots,
    ),
)

private fun uniqueConstraint(
    name: String? = null,
    keySlots: List<IndexKeySlotContract>,
    includeColumns: List<IndexIncludeContract> = emptyList(),
): UniqueConstraint = UniqueConstraint(
    name = name,
    columns = keySlots.map { (it.target as IndexKeyTarget.Column).name },
    backingIndex = IndexContract(
        binding = IndexBinding.ByConstraintOid,
        unique = true,
        primary = false,
        keySlots = keySlots,
        includeColumns = includeColumns,
    ),
)

private fun fkCascade(
    columns: List<String>,
    referencedTable: String,
    referencedColumns: List<String>,
    name: String? = null,
): ForeignKeyConstraint = ForeignKeyConstraint(
    name = name,
    columns = columns,
    referencedTable = referencedTable,
    referencedColumns = referencedColumns,
    deleteAction = ForeignKeyAction.Cascade,
)

private fun builtinCheck(
    name: String?,
    definition: CheckDefinitionExpectation,
): CheckConstraint = CheckConstraint(
    name = name,
    searchPathScope = CheckDeparseScope.BUILTIN,
    definition = definition,
)

private fun targetSchemaCheck(
    name: String,
    exactDefinition: String,
): CheckConstraint = CheckConstraint(
    name = name,
    searchPathScope = CheckDeparseScope.TARGET_SCHEMA,
    definition = CheckDefinitionExpectation.ExactOneOf(setOf(exactDefinition)),
)

private fun agentsContract(): TableStructureContract = TableStructureContract(
    name = "agents",
    columns = setOf(
        nonTextCol("agent_id", "int4", notNull = true, identity = "d"),
        nonTextCol("parent_agent_id", "int4", notNull = false),
        textCol("session_type", notNull = true),
        textCol("name", notNull = false),
        textCol("tenant_id", notNull = true),
        textCol("owner_user_id", notNull = true),
        nonTextCol("created_at", "timestamptz", notNull = false),
        nonTextCol("updated_at", "timestamptz", notNull = false),
        nonTextCol("archived_at", "timestamptz", notNull = false),
        // Early v1-v17 used cache_nonce/revert_clock DEFAULT 1; V17ToV18MigrationMain
        // (0672ae0d1:103, v0.15.0:145) explicitly executes ALTER COLUMN revert_clock SET DEFAULT 0.
        nonTextCol("revert_clock", "int8", notNull = true, default = exactDefault("0")),
        nonTextCol("turn_clock", "int8", notNull = true, default = exactDefault("0")),
        // RL33 §3/§8 three-state turn_status ('parked', 'open', 'interrupted') replacing boolean turn_open.
        textCol("turn_status", notNull = true, default = exactDefault("'parked'::text")),
        textCol("cwd_environment", notNull = true),
        textCol("cwd_path", notNull = true),
        nonTextCol("provider_config", "jsonb", notNull = true),
        nonTextCol("ask_clock", "int8", notNull = true, default = exactDefault("0")),
        nonTextCol("terminal_session_clock", "int8", notNull = true, default = exactDefault("0")),
        nonTextCol("terminal_auth_floor", "int8", notNull = true, default = exactDefault("0")),
        // R5 §2.1 / U03 target columns on `agents` (#11669:457, #3788:37096:1 R5-U03-BASE29):
        // the 7 durable projection columns declare no column DEFAULT (`ColumnDefaultExpectation.None`),
        // only `activity_at` is nullable, and `cancelling_handoff_pending` is `NOT NULL DEFAULT false`.
        textCol("durable_phase", notNull = true, default = ColumnDefaultExpectation.None),
        nonTextCol("has_pending_ask", "bool", notNull = true, default = ColumnDefaultExpectation.None),
        nonTextCol("root_agent_id", "int4", notNull = true, default = ColumnDefaultExpectation.None),
        nonTextCol("head_commit_index", "int8", notNull = true, default = ColumnDefaultExpectation.None),
        nonTextCol("durable_version", "int8", notNull = true, default = ColumnDefaultExpectation.None),
        nonTextCol("child_count", "int8", notNull = true, default = ColumnDefaultExpectation.None),
        nonTextCol("activity_at", "timestamptz", notNull = false, default = ColumnDefaultExpectation.None),
        nonTextCol("cancelling_handoff_pending", "bool", notNull = true, default = exactDefault("false")),
    ),
    constraints = listOf(
        pkConstraint(keySlots = listOf(keySlot(1, "agent_id"))),
        fkCascade(listOf("parent_agent_id"), "agents", listOf("agent_id")),
        fkCascade(listOf("tenant_id"), "tenants", listOf("tenant_id")),
        fkCascade(listOf("owner_user_id", "tenant_id"), "users", listOf("user_id", "tenant_id")),
        // Unnamed CHECK in PostgresSchema.kt:175 (`CHECK (agent_id >= 0)`).
        // Independent provenance: 3966430cd:PostgresSchemaImpl.kt:11, v0.14.5:164, v0.14.14:164, 08adf926:184.
        builtinCheck(
            name = null,
            definition = exactCheck("CHECK ((agent_id >= 0))"),
        ),
        builtinCheck(
            name = "agents_session_type_check",
            definition = exactCheck(
                "CHECK (((session_type = ANY (ARRAY['Subagent'::text, 'Root.Active'::text, 'Root.Scheduled'::text, 'Root.Archived'::text])) AND ((session_type = 'Subagent'::text) = (parent_agent_id IS NOT NULL)) AND ((session_type = 'Root.Archived'::text) = (archived_at IS NOT NULL)) AND (agent_id IS DISTINCT FROM parent_agent_id)))",
            ),
        ),
        // Early v1-v17 checked >= 1; v11-to-v12.sql:52 renamed agents_cache_nonce_check -> agents_revert_clock_check;
        // V17ToV18MigrationMain (0672ae0d1:103-104, v0.15.0:145-146) recreated it with revert_clock >= 0.
        builtinCheck(
            name = "agents_revert_clock_check",
            definition = exactCheck("CHECK ((revert_clock >= 0))"),
        ),
        builtinCheck(
            name = "agents_ask_clock_check",
            definition = exactCheck("CHECK ((ask_clock >= 0))"),
        ),
        builtinCheck(
            name = "agents_terminal_session_clock_check",
            definition = exactCheck("CHECK ((terminal_session_clock >= 0))"),
        ),
        builtinCheck(
            name = "agents_terminal_auth_floor_check",
            definition = exactCheck("CHECK (((terminal_auth_floor >= 0) AND (terminal_auth_floor <= terminal_session_clock)))"),
        ),
        // Fresh DDL (PostgresSchema.kt:192) and v6-to-v7.sql:62 omit CONSTRAINT keyword;
        // PostgresSchema.kt:566 checks the PG default name explicitly.
        builtinCheck(
            name = "agents_turn_clock_check",
            definition = exactCheck("CHECK ((turn_clock >= 0))"),
        ),
        // RL33 §3/§8 hand-written CHECK expectation aligned with kodex-fresh-core-tables.sql;
        // PG17 runtime deparse confirmation has not been executed in this static unit.
        builtinCheck(
            name = "agents_turn_status_check",
            definition = exactCheck(
                "CHECK (((turn_status = ANY (ARRAY['parked'::text, 'open'::text, 'interrupted'::text])) AND ((turn_status = 'parked'::text) OR (turn_clock > 0))))",
            ),
        ),
        builtinCheck(
            name = "agents_cwd_environment_check",
            definition = exactCheck("CHECK ((cwd_environment ~ '[^[:space:]]'::text))"),
        ),
        builtinCheck(
            name = "agents_cwd_path_check",
            definition = exactCheck("CHECK ((cwd_path ~ '[^[:space:]]'::text))"),
        ),
        builtinCheck(
            name = "agents_provider_config_check",
            definition = exactCheck(
                "CHECK ((\n" +
                    "CASE (provider_config ->> 'type'::text)\n" +
                    "    WHEN 'responses'::text THEN ((jsonb_typeof((provider_config -> 'providerId'::text)) = 'string'::text) AND (btrim((provider_config ->> 'providerId'::text)) <> ''::text) AND ((provider_config ->> 'providerId'::text) ~ '[^[:space:]]'::text))\n" +
                    "    WHEN 'gemini_interactions'::text THEN ((jsonb_typeof((provider_config -> 'providerId'::text)) = 'string'::text) AND ((provider_config ->> 'providerId'::text) ~ '[^[:space:]]'::text) AND (jsonb_typeof((provider_config -> 'model'::text)) = 'string'::text) AND ((provider_config ->> 'model'::text) ~ '[^[:space:]]'::text))\n" +
                    "    WHEN 'acp'::text THEN ((jsonb_typeof((provider_config -> 'clientConfigId'::text)) = 'string'::text) AND ((provider_config ->> 'clientConfigId'::text) ~ '[^[:space:]]'::text))\n" +
                    "    ELSE false\n" +
                    "END IS TRUE))",
            ),
        ),
        // R5 §2.1 / U03 hand-written CHECK expectations aligned with kodex-fresh-core-tables.sql
        // (#11670:456); PG17 runtime deparse confirmation has not been executed in this static unit.
        builtinCheck(
            name = "agents_durable_phase_check",
            definition = exactCheck(
                "CHECK ((durable_phase = ANY (ARRAY['empty'::text, 'user_message'::text, 'assistant_commentary'::text, 'completed_success'::text, 'completed_failure'::text, 'completed_cancelled'::text, 'tool_pending'::text, 'await_pending'::text, 'tool_completed'::text, 'resuming'::text])))",
            ),
        ),
        builtinCheck(
            name = "agents_head_commit_index_check",
            definition = exactCheck("CHECK ((head_commit_index >= 0))"),
        ),
        builtinCheck(
            name = "agents_durable_version_check",
            definition = exactCheck("CHECK ((durable_version > 0))"),
        ),
        builtinCheck(
            name = "agents_child_count_check",
            definition = exactCheck("CHECK ((child_count >= 0))"),
        ),
        builtinCheck(
            name = "agents_root_agent_id_check",
            definition = exactCheck(
                "CHECK (((root_agent_id >= 0) AND (((parent_agent_id IS NULL) AND (root_agent_id = agent_id)) OR ((parent_agent_id IS NOT NULL) AND (root_agent_id <> agent_id)))))",
            ),
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_parent"),
            keySlots = listOf(keySlot(1, "parent_agent_id"), keySlot(2, "agent_id")),
            predicate = exactPredicate("(parent_agent_id IS NOT NULL)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_unarchived_updated"),
            keySlots = listOf(
                keySlot(1, "updated_at", order = descNullsLastOrder),
                keySlot(2, "agent_id", order = descNullsFirstOrder),
            ),
            predicate = exactPredicate("((parent_agent_id IS NULL) AND (archived_at IS NULL))"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_roots"),
            keySlots = listOf(keySlot(1, "agent_id")),
            // Independent provenance: 0d924d26f:PostgresSchema.kt:31,269, v0.14.5:213, v0.14.14:203, 08adf926:225.
            predicate = exactPredicate("(parent_agent_id IS NULL)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_roots_cwd"),
            keySlots = listOf(
                keySlot(1, "cwd_environment", CollationKind.Default),
                keySlot(2, "cwd_path", CollationKind.Default),
                keySlot(3, "agent_id"),
            ),
            predicate = exactPredicate("(parent_agent_id IS NULL)"),
        ),
        // v27 replaced the single-key pre-v27 definition (PostgresSchema.kt:218) with this
        // 3-slot expression + tenant_id + owner_user_id index (agent-catalog-v27.sql:101,110-112).
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_acp_client_config"),
            keySlots = listOf(
                IndexKeySlotContract(
                    ordinal = 1,
                    target = IndexKeyTarget.Expression(
                        setOf("((provider_config ->> 'clientConfigId'::text))"),
                    ),
                    order = ascOrder,
                    collation = CollationKind.Default,
                ),
                keySlot(2, "tenant_id", CollationKind.Default),
                keySlot(3, "owner_user_id", CollationKind.Default),
            ),
            predicate = IndexPredicateExpectation.ExactOneOf(
                setOf("((provider_config ->> 'type'::text) = 'acp'::text)"),
            ),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_responses_provider"),
            keySlots = listOf(
                IndexKeySlotContract(
                    ordinal = 1,
                    target = IndexKeyTarget.Expression(
                        setOf("((provider_config ->> 'providerId'::text))"),
                    ),
                    order = ascOrder,
                    collation = CollationKind.Default,
                ),
            ),
            predicate = exactPredicate(
                "(((provider_config ->> 'type'::text) = 'responses'::text) AND ((provider_config ->> 'providerId'::text) IS NOT NULL))",
            ),
        ),
        // RL33 §3/§8 partial index replacing idx_agents_turn_open; PG17 runtime deparse unverified in static unit.
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_turn_non_parked"),
            keySlots = listOf(keySlot(1, "agent_id")),
            predicate = exactPredicate("(turn_status <> 'parked'::text)"),
        ),
        // Staged R5 §2.1 partial index (same active/recovery role as idx_agents_turn_open:
        // CREATE INDEX idx_agents_cancelling_handoff ON agents(agent_id) WHERE cancelling_handoff_pending);
        // PG17 runtime observation not executed in this static unit.
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_cancelling_handoff"),
            keySlots = listOf(keySlot(1, "agent_id")),
            predicate = exactPredicate("cancelling_handoff_pending"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_tenant_owner_env"),
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default),
                keySlot(2, "owner_user_id", CollationKind.Default),
                keySlot(3, "cwd_environment", CollationKind.Default),
            ),
        ),
        // R5 M4 / §6.3 hand-written index expectations aligned with kodex-fresh-core-tables.sql
        // (#11670:456); PG17 runtime deparse confirmation has not been executed in this static unit.
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_roots_owner_updated"),
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default),
                keySlot(2, "owner_user_id", CollationKind.Default),
                keySlot(3, "updated_at", order = descNullsLastOrder),
                keySlot(4, "agent_id", order = descNullsFirstOrder),
            ),
            predicate = exactPredicate("(parent_agent_id IS NULL)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_roots_owner_unarchived_updated"),
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default),
                keySlot(2, "owner_user_id", CollationKind.Default),
                keySlot(3, "updated_at", order = descNullsLastOrder),
                keySlot(4, "agent_id", order = descNullsFirstOrder),
            ),
            predicate = exactPredicate("((parent_agent_id IS NULL) AND (archived_at IS NULL))"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_roots_owner_env_cwd_updated"),
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default),
                keySlot(2, "owner_user_id", CollationKind.Default),
                keySlot(3, "cwd_environment", CollationKind.Default),
                keySlot(4, "cwd_path", CollationKind.Default),
                keySlot(5, "updated_at", order = descNullsLastOrder),
                keySlot(6, "agent_id", order = descNullsFirstOrder),
            ),
            predicate = exactPredicate("(parent_agent_id IS NULL)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_roots_owner_env_cwd_unarchived_updated"),
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default),
                keySlot(2, "owner_user_id", CollationKind.Default),
                keySlot(3, "cwd_environment", CollationKind.Default),
                keySlot(4, "cwd_path", CollationKind.Default),
                keySlot(5, "updated_at", order = descNullsLastOrder),
                keySlot(6, "agent_id", order = descNullsFirstOrder),
            ),
            predicate = exactPredicate("((parent_agent_id IS NULL) AND (archived_at IS NULL))"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_subagent_await"),
            keySlots = listOf(
                keySlot(1, "parent_agent_id"),
                keySlot(2, "agent_id"),
            ),
            predicate = exactPredicate("((parent_agent_id IS NOT NULL) AND (durable_phase = 'await_pending'::text))"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agents_subagent_history"),
            keySlots = listOf(
                keySlot(1, "parent_agent_id"),
                keySlot(2, "activity_at", order = descNullsLastOrder),
                keySlot(3, "agent_id", order = descNullsFirstOrder),
            ),
            predicate = exactPredicate("((parent_agent_id IS NOT NULL) AND (durable_phase <> 'await_pending'::text))"),
        ),
    ),
    retiredConstraints = setOf(
        "agents_turn_barrier_check",
        "agents_catalog_frontier_check",
        "agents_turn_open_check",
    ),
    retiredIndexes = setOf(
        "idx_agents_tenant",
        "idx_agents_roots_completion",
        "idx_agents_unclosed_turn",
        "idx_agents_turn_open",
        "idx_agents_owner_unarchived_updated",
        "idx_agents_roots_owner_env_cwd",
    ),
)

private fun agentCommitsContract(): TableStructureContract = TableStructureContract(
    name = "agent_commits",
    columns = setOf(
        nonTextCol("id", "int8", notNull = true, identity = "d"),
        nonTextCol("agent_id", "int4", notNull = true),
        nonTextCol("commit_index", "int8", notNull = true),
        // Independent provenance: 9df412333:PostgresSchema.kt:50 & v6-to-v7.sql:68 (ordinal DEFAULT 0),
        // v0.14.14:213; V17ToV18MigrationMain (0672ae0d1:94, v0.15.0:136) renames ordinal -> part_index preserving DEFAULT 0.
        nonTextCol("part_index", "int4", notNull = true, default = exactDefault("0")),
        textCol("commit_type", notNull = true),
        nonTextCol("created_at", "timestamptz", notNull = true),
        nonTextCol("payload", "jsonb", notNull = true),
        textCol("source_event_id", notNull = false, collation = CollationKind.C),
    ),
    constraints = listOf(
        pkConstraint(keySlots = listOf(keySlot(1, "id"))),
        fkCascade(listOf("agent_id"), "agents", listOf("agent_id")),
        // Explicit named UNIQUE with INCLUDE (commit_type): indnkeyatts = 3, indnatts = 4.
        uniqueConstraint(
            name = "idx_agent_commits_agent_index_part",
            keySlots = listOf(
                keySlot(1, "agent_id"),
                keySlot(2, "commit_index"),
                keySlot(3, "part_index"),
            ),
            includeColumns = listOf(IndexIncludeContract(4, "commit_type")),
        ),
        // Unnamed CHECKs in agent-tables-v18.sql:4-6 (kanban L29: name = null, match by structure).
        // Confirmed identical on PG17.12 across historical (v0.15.0 ab7bbd742), fresh, and memberddl.
        builtinCheck(
            name = null,
            definition = exactCheck("CHECK ((commit_index > 0))"),
        ),
        builtinCheck(
            name = null,
            definition = exactCheck("CHECK ((part_index >= 0))"),
        ),
        builtinCheck(
            name = null,
            definition = exactCheck(
                "CHECK ((commit_type = ANY (ARRAY['IndexEvent.Steer'::text, 'IndexEvent.NoSteer'::text, 'AssistantMessage.Commentary'::text, 'AssistantMessage.Final'::text, 'CompactionPoint'::text, 'Continuation'::text, 'Completed.Success'::text, 'Completed.Failure'::text, 'Resume'::text, 'Work.CompletedTool'::text, 'Work.Event'::text, 'Work.Reasoning'::text, 'Work.Unknown'::text, 'Snapshot.LlmSettings'::text, 'Snapshot.PendingTools'::text, 'Snapshot.AskUser'::text, 'Log.ProviderRequest'::text, 'Log.Other'::text])))",
            ),
        ),
        // Named CHECKs in agent-tables-v18.sql:18-35; confirmed identical across historical, fresh, and memberddl.
        builtinCheck(
            name = "agent_commits_payload_type_check",
            definition = exactCheck(
                "CHECK ((((jsonb_typeof((payload -> 'type'::text)) = 'string'::text) AND (((payload ->> 'type'::text) = commit_type) OR starts_with((payload ->> 'type'::text), (commit_type || '.'::text)))) IS TRUE))",
            ),
        ),
        builtinCheck(
            name = "agent_commits_pending_shape_check",
            definition = exactCheck(
                "CHECK (((commit_type <> 'Snapshot.PendingTools'::text) OR ((jsonb_typeof((payload -> 'items'::text)) = 'array'::text) IS TRUE)))",
            ),
        ),
        builtinCheck(
            name = "agent_commits_ask_shape_check",
            definition = exactCheck(
                "CHECK (((commit_type <> 'Snapshot.AskUser'::text) OR ((jsonb_typeof((payload -> 'entries'::text)) = 'array'::text) IS TRUE)))",
            ),
        ),
        builtinCheck(
            name = "agent_commits_responses_provider_id_check",
            definition = exactCheck(
                "CHECK (((commit_type <> 'Snapshot.LlmSettings'::text) OR ((payload #>> '{runner,type}'::text[]) IS DISTINCT FROM 'responses'::text) OR (((jsonb_typeof((payload #> '{runner,providerConfig,providerId}'::text[])) = 'string'::text) AND ((payload #>> '{runner,providerConfig,providerId}'::text[]) ~ '[^[:space:]]'::text)) IS TRUE)))",
            ),
        ),
        // Absorbed from cloud-v29-verify.sql:36-37; calls target-schema agent_pending_items_valid(jsonb, boolean).
        targetSchemaCheck(
            name = "agent_commits_pending_public_check",
            exactDefinition = "CHECK (((commit_type <> 'Snapshot.PendingTools'::text) OR agent_pending_items_valid(payload, false)))",
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_agent_commits_agent_type_index"),
            keySlots = listOf(
                keySlot(1, "agent_id"),
                keySlot(2, "commit_type", CollationKind.Default),
                keySlot(3, "commit_index"),
                keySlot(4, "part_index"),
            ),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agent_commits_source_event"),
            unique = true,
            keySlots = listOf(
                keySlot(1, "agent_id"),
                keySlot(2, "source_event_id", CollationKind.C),
            ),
            predicate = exactPredicate("(source_event_id IS NOT NULL)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_agent_commits_one_lifecycle_decision"),
            unique = true,
            keySlots = listOf(
                keySlot(1, "agent_id"),
                keySlot(2, "commit_index"),
            ),
            // Confirmed identical on PG17.12 across historical (v0.15.0 ab7bbd742), fresh, and memberddl.
            predicate = exactPredicate(
                "(commit_type = ANY (ARRAY['Completed.Success'::text, 'Completed.Failure'::text, 'Resume'::text]))",
            ),
        ),
    ),
)

private fun agentFrozenOutcomesContract(): TableStructureContract = TableStructureContract(
    // Absorbed from cloud-v29-verify.sql:19-55 (retired from requireCoreSchema startup).
    name = "agent_frozen_outcomes",
    columns = setOf(
        nonTextCol("commit_id", "int8", notNull = true),
        nonTextCol("item_index", "int4", notNull = true),
        nonTextCol("outcome", "jsonb", notNull = true),
        nonTextCol("terminal_environments", "jsonb", notNull = true),
    ),
    constraints = listOf(
        pkConstraint(
            name = "agent_frozen_outcomes_pkey",
            keySlots = listOf(keySlot(1, "commit_id"), keySlot(2, "item_index")),
        ),
        fkCascade(
            columns = listOf("commit_id"),
            referencedTable = "agent_commits",
            referencedColumns = listOf("id"),
            name = "agent_frozen_outcomes_commit_id_fkey",
        ),
        builtinCheck(
            name = "agent_frozen_outcomes_item_index_check",
            definition = CheckDefinitionExpectation.ExactOneOf(setOf("CHECK ((item_index >= 0))")),
        ),
        // Calls target-schema function agent_frozen_outcome_valid(jsonb).
        targetSchemaCheck(
            name = "agent_frozen_outcomes_outcome_check",
            exactDefinition = "CHECK (agent_frozen_outcome_valid(outcome))",
        ),
        builtinCheck(
            name = "agent_frozen_outcomes_terminal_environments_check",
            definition = CheckDefinitionExpectation.ExactOneOf(
                setOf("CHECK ((jsonb_typeof(terminal_environments) = 'object'::text))"),
            ),
        ),
    ),
    indexes = emptyList(),
)

private fun agentCompactReceiptsContract(): TableStructureContract = TableStructureContract(
    // Added in v33 (cloud-v33.sql): narrow private receipt table for manual Compact commands.
    name = "agent_compact_receipts",
    // Only these four contypes have exact counts in requireStrictV33Schema.
    requiredConstraintCounts = mapOf("c" to 7, "p" to 1, "u" to 0, "f" to 1),
    columns = setOf(
        nonTextCol("agent_id", "int4", notNull = true),
        textCol("command_id", notNull = true),
        nonTextCol("target_revert_clock", "int8", notNull = false),
        nonTextCol("executed_revert_clock", "int8", notNull = true),
        textCol("resume_intent", notNull = true),
        textCol("outcome_kind", notNull = true),
        nonTextCol("checkpoint_index", "int8", notNull = false),
        textCol("unchanged_reason", notNull = false),
        textCol("execution_followup", notNull = true),
        nonTextCol("created_at", "timestamptz", notNull = true, default = exactDefault("now()")),
    ),
    constraints = listOf(
        pkConstraint(
            name = "agent_compact_receipts_pkey",
            backingName = "agent_compact_receipts_pkey",
            keySlots = listOf(keySlot(1, "agent_id"), keySlot(2, "command_id", CollationKind.Default)).map {
                it.copy(requiredOption = 0, opclass = OpclassExpectation(requireExactInputType = true))
            },
        ),
        fkCascade(
            columns = listOf("agent_id"),
            referencedTable = "agents",
            referencedColumns = listOf("agent_id"),
            name = "agent_compact_receipts_agent_id_fkey",
        ),
        builtinCheck(
            name = "agent_compact_receipts_command_id_check",
            definition = exactCheck("CHECK ((command_id ~ '[^[:space:]]'::text))"),
        ),
        builtinCheck(
            name = "agent_compact_receipts_target_revert_clock_check",
            definition = exactCheck("CHECK (((target_revert_clock IS NULL) OR (target_revert_clock >= 0)))"),
        ),
        builtinCheck(
            name = "agent_compact_receipts_executed_revert_clock_check",
            definition = exactCheck("CHECK ((executed_revert_clock >= 0))"),
        ),
        builtinCheck(
            name = "agent_compact_receipts_resume_intent_check",
            definition = exactCheck("CHECK ((resume_intent = ANY (ARRAY['preserve'::text, 'resume'::text, 'park'::text])))"),
        ),
        builtinCheck(
            name = "agent_compact_receipts_outcome_kind_check",
            definition = exactCheck("CHECK ((outcome_kind = ANY (ARRAY['compacted'::text, 'unchanged'::text])))"),
        ),
        builtinCheck(
            name = "agent_compact_receipts_outcome_shape_check",
            definition = exactCheck(
                "CHECK ((((outcome_kind = 'compacted'::text) AND (checkpoint_index IS NOT NULL) AND (checkpoint_index > 0) AND (unchanged_reason IS NULL)) OR ((outcome_kind = 'unchanged'::text) AND (checkpoint_index IS NULL) AND (unchanged_reason IS NOT NULL) AND (unchanged_reason ~ '[^[:space:]]'::text))))",
            ),
        ),
        builtinCheck(
            name = "agent_compact_receipts_followup_check",
            definition = exactCheck("CHECK ((execution_followup = ANY (ARRAY['continued'::text, 'parked'::text, 'blocked'::text])))"),
        ),
    ),
    indexes = emptyList(),
)

private fun agentAcpSessionCursorsContract(): TableStructureContract = TableStructureContract(
    // Added in RL33 §7/§8: private per-agent ACP external session cursor table (K).
    // Hand-written expectations aligned with kodex-fresh-core-tables.sql and rl33-up.sql;
    // PG17 runtime deparse confirmation has not been executed in this static unit.
    name = "agent_acp_session_cursors",
    requiredConstraintCounts = mapOf("c" to 6, "p" to 1, "u" to 0, "f" to 1),
    columns = setOf(
        nonTextCol("agent_id", "int4", notNull = true),
        textCol("client_config_id", notNull = true),
        textCol("cwd_environment", notNull = true),
        textCol("cwd_path", notNull = true),
        textCol("external_session_id", notNull = true),
        nonTextCol("through_commit_index", "int8", notNull = true),
        nonTextCol("through_part_index", "int4", notNull = true),
    ),
    constraints = listOf(
        pkConstraint(
            name = "agent_acp_session_cursors_pkey",
            backingName = "agent_acp_session_cursors_pkey",
            keySlots = listOf(
                keySlot(1, "agent_id").copy(
                    requiredOption = 0,
                    opclass = OpclassExpectation(requireExactInputType = true),
                ),
            ),
        ),
        fkCascade(
            columns = listOf("agent_id"),
            referencedTable = "agents",
            referencedColumns = listOf("agent_id"),
            name = "agent_acp_session_cursors_agent_id_fkey",
        ),
        builtinCheck(
            name = "agent_acp_session_cursors_agent_id_check",
            definition = exactCheck("CHECK ((agent_id >= 0))"),
        ),
        builtinCheck(
            name = "agent_acp_session_cursors_client_config_id_check",
            definition = exactCheck("CHECK ((client_config_id ~ '[^[:space:]]'::text))"),
        ),
        builtinCheck(
            name = "agent_acp_session_cursors_cwd_environment_check",
            definition = exactCheck("CHECK ((cwd_environment ~ '[^[:space:]]'::text))"),
        ),
        builtinCheck(
            name = "agent_acp_session_cursors_cwd_path_check",
            definition = exactCheck("CHECK ((cwd_path ~ '[^[:space:]]'::text))"),
        ),
        builtinCheck(
            name = "agent_acp_session_cursors_external_session_id_check",
            definition = exactCheck("CHECK ((external_session_id ~ '[^[:space:]]'::text))"),
        ),
        builtinCheck(
            name = "agent_acp_session_cursors_through_check",
            definition = exactCheck("CHECK (((through_commit_index > 0) AND (through_part_index >= 0)))"),
        ),
    ),
    indexes = emptyList(),
)

private fun acpClientConfigsContract(): TableStructureContract = TableStructureContract(
    name = "acp_client_configs",
    columns = setOf(
        textCol("config_id", notNull = true),
        textCol("name", notNull = true),
        textCol("environment_id", notNull = true),
        textCol("command", notNull = true),
        textCol("owner_kind", notNull = true),
        textCol("tenant_id", notNull = true),
        textCol("user_id", notNull = false),
        // Independent provenance (shallow boundary v0.11.0): AcpPersistence.kt:259-261,
        // 6c0c14562:acp-closed-model-fixture.sql:16-18, bd66a1a2a:PostgresSchema.kt:43-45, v0.14.5:252-254, v0.14.14:240-242.
        textCol("args_json", notNull = true, default = exactDefault("'[]'::text")),
        textCol("defaults_json", notNull = true, default = exactDefault("'{}'::text")),
        textCol("cached_config_options_json", notNull = true, default = exactDefault("'[]'::text")),
        nonTextCol("updated_at", "timestamptz", notNull = true),
    ),
    constraints = listOf(
        pkConstraint(keySlots = listOf(keySlot(1, "config_id", CollationKind.Default))),
        uniqueConstraint(
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default),
                keySlot(2, "name", CollationKind.Default),
            ),
        ),
        fkCascade(listOf("tenant_id"), "tenants", listOf("tenant_id")),
        fkCascade(listOf("user_id", "tenant_id"), "users", listOf("user_id", "tenant_id")),
        builtinCheck(
            name = "acp_client_configs_owner_check",
            definition = exactCheck(
                "CHECK (((owner_kind = ANY (ARRAY['user'::text, 'tenant'::text])) AND ((owner_kind = 'user'::text) = (user_id IS NOT NULL))))",
            ),
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_acp_client_configs_env"),
            keySlots = listOf(keySlot(1, "environment_id", CollationKind.Default)),
        ),
    ),
)

private fun scheduledJobsContract(): TableStructureContract = TableStructureContract(
    name = "scheduled_jobs",
    columns = setOf(
        textCol("kind", notNull = true, collation = CollationKind.C),
        textCol("job_key", notNull = true, collation = CollationKind.C),
        textCol("payload_json", notNull = true),
        nonTextCol("revision", "int8", notNull = true),
        nonTextCol("fire_seq", "int8", notNull = true),
        textCol("spec_type", notNull = true),
        textCol("cron", notNull = false),
        textCol("zone_id", notNull = false),
        nonTextCol("interval_us", "int8", notNull = false),
        nonTextCol("scheduled_at", "timestamptz", notNull = true),
        nonTextCol("ready_at", "timestamptz", notNull = true),
        textCol("status", notNull = true),
        nonTextCol("lease_owner", "int8", notNull = false),
        nonTextCol("lease_until", "timestamptz", notNull = false),
        nonTextCol("attempt", "int4", notNull = true),
        nonTextCol("max_attempts", "int4", notNull = true),
        textCol("last_error", notNull = false),
    ),
    constraints = listOf(
        pkConstraint(
            keySlots = listOf(
                keySlot(1, "kind", CollationKind.C),
                keySlot(2, "job_key", CollationKind.C),
            ),
        ),
        // 8 unnamed CHECKs from JobSchema.kt:19-46 (kanban L29: name = null, match by structure).
        builtinCheck(name = null, definition = exactCheck("CHECK ((revision > 0))")),
        builtinCheck(name = null, definition = exactCheck("CHECK ((fire_seq > 0))")),
        builtinCheck(name = null, definition = exactCheck("CHECK (isfinite(scheduled_at))")),
        builtinCheck(name = null, definition = exactCheck("CHECK ((isfinite(ready_at) AND (ready_at >= scheduled_at)))")),
        builtinCheck(name = null, definition = exactCheck("CHECK (((attempt >= 0) AND (attempt <= max_attempts)))")),
        builtinCheck(name = null, definition = exactCheck("CHECK ((max_attempts > 0))")),
        builtinCheck(
            name = null,
            definition = exactCheck(
                "CHECK ((((spec_type = 'one_shot'::text) AND (cron IS NULL) AND (zone_id IS NULL) AND (interval_us IS NULL)) OR ((spec_type = 'cron'::text) AND (cron IS NOT NULL) AND (zone_id IS NOT NULL) AND (interval_us IS NULL)) OR ((spec_type = 'fixed_delay'::text) AND (cron IS NULL) AND (zone_id IS NULL) AND (interval_us IS NOT NULL) AND (interval_us > 0))))",
            ),
        ),
        builtinCheck(
            name = null,
            definition = exactCheck(
                "CHECK ((((status = 'scheduled'::text) AND (lease_owner IS NULL) AND (lease_until IS NULL) AND (attempt < max_attempts)) OR ((status = 'claimed'::text) AND (lease_owner IS NOT NULL) AND (lease_owner > 0) AND (lease_until IS NOT NULL) AND isfinite(lease_until) AND (attempt > 0)) OR ((status = 'dead_letter'::text) AND (lease_owner IS NULL) AND (lease_until IS NULL) AND (attempt > 0) AND (last_error IS NOT NULL))))",
            ),
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_jobs_due"),
            keySlots = listOf(
                keySlot(1, "ready_at"),
                keySlot(2, "kind", CollationKind.C),
                keySlot(3, "job_key", CollationKind.C),
            ),
            predicate = exactPredicate("(status = 'scheduled'::text)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_jobs_expired"),
            keySlots = listOf(
                keySlot(1, "lease_until"),
                keySlot(2, "kind", CollationKind.C),
                keySlot(3, "job_key", CollationKind.C),
            ),
            predicate = exactPredicate("(status = 'claimed'::text)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_jobs_dead"),
            keySlots = listOf(
                keySlot(1, "kind", CollationKind.C),
                keySlot(2, "job_key", CollationKind.C),
            ),
            predicate = exactPredicate("(status = 'dead_letter'::text)"),
        ),
    ),
)

private fun schedulesContract(): TableStructureContract = TableStructureContract(
    name = "schedules",
    columns = setOf(
        nonTextCol("schedule_id", "int8", notNull = true, identity = "d"),
        nonTextCol("root_agent_id", "int4", notNull = true),
        textCol("description", notNull = true),
        nonTextCol("created_at", "timestamptz", notNull = true),
        textCol("message", notNull = true),
        nonTextCol("enabled", "bool", notNull = true, default = exactDefault("true")),
        textCol("trigger_kind", notNull = true),
        nonTextCol("trigger_at", "timestamptz", notNull = false),
        textCol("cron", notNull = false),
        textCol("zone_id", notNull = false),
        nonTextCol("fire_seq", "int8", notNull = true, default = exactDefault("0")),
        // R5 §2.1 / U03 monotonic schedule projection version: bigint NOT NULL without column DEFAULT.
        nonTextCol("version", "int8", notNull = true, default = ColumnDefaultExpectation.None),
    ),
    constraints = listOf(
        pkConstraint(keySlots = listOf(keySlot(1, "schedule_id"))),
        fkCascade(listOf("root_agent_id"), "agents", listOf("agent_id")),
        // Fresh DDL (PostgresSchema.kt:241) omits CONSTRAINT keyword; PostgresSchema.kt:597
        // checks the PG default name explicitly (unchanged since bd66a1a2a:81,200; real-DB naming record still unverified per matrix.md:224).
        builtinCheck(
            name = "schedules_schedule_id_check",
            definition = exactCheck("CHECK ((schedule_id >= 1))"),
        ),
        builtinCheck(
            name = "schedules_trigger_kind_check",
            definition = exactCheck("CHECK ((trigger_kind = ANY (ARRAY['one_shot'::text, 'cron'::text])))"),
        ),
        builtinCheck(
            name = "schedules_fire_seq_check",
            definition = exactCheck("CHECK ((fire_seq >= 0))"),
        ),
        builtinCheck(
            name = "schedules_trigger_shape_check",
            definition = exactCheck(
                "CHECK ((((trigger_kind = 'one_shot'::text) AND (trigger_at IS NOT NULL) AND isfinite(trigger_at) AND (cron IS NULL) AND (zone_id IS NULL)) OR ((trigger_kind = 'cron'::text) AND (trigger_at IS NULL) AND (cron IS NOT NULL) AND (zone_id IS NOT NULL))))",
            ),
        ),
        // R5 §2.1 / U03 positive schedule version constraint; PG17 runtime deparse unverified in this static unit.
        builtinCheck(
            name = "schedules_version_positive",
            definition = exactCheck("CHECK ((version >= 1))"),
        ),
    ),
    indexes = listOf(
        // Post-v16 shape (PostgresSchema.kt:259); historical v10 trigger_at index was retired.
        IndexContract(
            binding = IndexBinding.ByName("idx_schedules_root_agent_id"),
            keySlots = listOf(keySlot(1, "root_agent_id"), keySlot(2, "schedule_id")),
        ),
    ),
    retiredIndexes = setOf("idx_schedules_trigger_at"),
)

private fun pendingEventsContract(): TableStructureContract = TableStructureContract(
    name = "pending_events",
    columns = setOf(
        textCol("event_id", notNull = true, collation = CollationKind.C),
        // Confirmed identical on PG17.12 across historical (v0.15.0 ab7bbd742), fresh, and memberddl.
        nonTextCol("listeners", "_int4", notNull = true, default = exactDefault("'{}'::integer[]")),
        nonTextCol("payload", "jsonb", notNull = false),
        nonTextCol("deadline", "timestamptz", notNull = false),
        textCol("tenant_id", notNull = true),
        nonTextCol("created_at", "timestamptz", notNull = true, default = exactDefault("now()")),
        nonTextCol("updated_at", "timestamptz", notNull = true, default = exactDefault("now()")),
        // Absorbed from cloud-v29-verify.sql:12-18: nullable, no default, no identity/generated.
        textCol("terminal_environment_id", notNull = false),
    ),
    constraints = listOf(
        pkConstraint(keySlots = listOf(keySlot(1, "event_id", CollationKind.C))),
        fkCascade(listOf("tenant_id"), "tenants", listOf("tenant_id")),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_pending_events_gc"),
            keySlots = listOf(keySlot(1, "deadline")),
            predicate = exactPredicate("(payload IS NOT NULL)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_pending_events_empty_gc"),
            keySlots = listOf(keySlot(1, "event_id", CollationKind.C)),
            predicate = exactPredicate("((payload IS NULL) AND (listeners = '{}'::integer[]))"),
        ),
    ),
)

private fun pgWakeupOutboxContract(): TableStructureContract = TableStructureContract(
    name = "pg_wakeup_outbox",
    columns = setOf(
        nonTextCol("id", "int8", notNull = true, identity = "d"),
        nonTextCol("agent_id", "int4", notNull = true),
        textCol("command_id", notNull = true),
        textCol("payload_json", notNull = true),
        textCol("claim_token", notNull = false),
        nonTextCol("claim_until", "timestamptz", notNull = false),
        nonTextCol("attempts", "int4", notNull = true, default = exactDefault("0")),
        nonTextCol("next_attempt_at", "timestamptz", notNull = true, default = exactDefault("statement_timestamp()")),
        nonTextCol("not_after_ms", "int8", notNull = false),
        textCol("dead_letter_error", notNull = false),
        nonTextCol("created_at", "timestamptz", notNull = true),
    ),
    constraints = listOf(
        pkConstraint(keySlots = listOf(keySlot(1, "id"))),
        fkCascade(listOf("agent_id"), "agents", listOf("agent_id")),
        uniqueConstraint(
            keySlots = listOf(
                keySlot(1, "agent_id"),
                keySlot(2, "command_id", CollationKind.Default),
            ),
        ),
        // Unnamed in agent-tables-v18.sql:69-72 (v9-to-v10.sql:995-998 named them explicitly);
        // name = null matches both fresh and historical paths by structure (kanban L29).
        builtinCheck(name = null, definition = exactCheck("CHECK (((claim_until IS NULL) OR isfinite(claim_until)))")),
        builtinCheck(name = null, definition = exactCheck("CHECK ((attempts >= 0))")),
        builtinCheck(name = null, definition = exactCheck("CHECK (isfinite(next_attempt_at))")),
        builtinCheck(name = null, definition = exactCheck("CHECK (((not_after_ms IS NULL) OR (not_after_ms > 0)))")),
        builtinCheck(
            name = "pg_wakeup_outbox_claim_check",
            definition = exactCheck("CHECK (((claim_token IS NULL) = (claim_until IS NULL)))"),
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_pg_wakeup_outbox_live_head"),
            keySlots = listOf(keySlot(1, "agent_id"), keySlot(2, "id")),
            predicate = exactPredicate("(dead_letter_error IS NULL)"),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_pg_wakeup_outbox_dead_letter"),
            keySlots = listOf(keySlot(1, "id")),
            predicate = exactPredicate("(dead_letter_error IS NOT NULL)"),
        ),
    ),
    retiredIndexes = setOf("idx_pg_wakeup_outbox_deliver_after"),
)
