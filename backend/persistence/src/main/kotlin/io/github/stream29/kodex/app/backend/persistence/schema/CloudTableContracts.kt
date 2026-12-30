package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Hand-written structural expectations for the 14 settings, notification, cloud business, and auth
 * tables covered by `54-matrix-structure/matrix.md` §5.5 (schema v32).
 *
 * Scope and boundaries:
 * - Covers columns, PK/UNIQUE/FK/CHECK constraints, standalone indexes (including sort order and
 *   empty `INCLUDE` lists), and table-level historical naming / retirement boundaries.
 * - Excludes standalone sequence lists, RLS policies, ACL/privilege rules, triggers, functions,
 *   views, and comparator logic.
 * - Values are authored manually from existing verification criteria and DDL references; any
 *   PG17.12 deparse values converged in this revision were verified identical across
 *   `54-pg-observe/facts_single_public.json` (`public`) and `facts_custom_schema.json`
 *   (`kodex_custom`) under `search_path = pg_catalog, pg_temp` (and CHECKs under target scope
 *   as well), matching shared `\ir` DDL resources with no schema-dependent hashes pinned.
 *   Historical offline upgrade databases (`v12–v31`) remain unsampled.
 *
 * Historical naming and retirement notes:
 * - `cloud_providers.uq_cloud_providers_label` is listed in `retiredConstraints` (dropped in v22).
 * - `cloud_providers.generation` was dropped in v23 and is absent from `cloud_providers.columns`.
 * - `user_web_push_subscriptions` was renamed from `cloud_web_push_subscriptions` in v22
 *   (`cloud-v22-columns.sql:7`); unnamed PK/UNIQUE/FK/CHECK constraints retain historical
 *   `cloud_web_push_subscriptions_*` names, so they use `name = null` and `ByConstraintOid`, while
 *   `chk_push_material` and `idx_push_endpoint` remain explicitly named. The old relation name
 *   `cloud_web_push_subscriptions` belongs in `SchemaContract.retiredRelations`, not here.
 * - `cloud_environments.default_shell_override` (dropped in v17) and `cloud_environment_shells`
 *   legacy columns `kind` / `spec_json` (replaced in v17) are absent from current columns.
 * - `cloud_mcp_servers.http_epoch` has no CHECK constraint in DDL (`cloud-v24-mcp.sql:1`);
 *   `v23-to-v24.sql:84` only ran a one-time data check (`0 <= http_epoch <= generation`), so no
 *   CHECK constraint is fabricated here.
 * - `cloud_admin_user` and `cloud_settings` are retired relations owned by
 *   `SchemaContract.retiredRelations` and are excluded from this list.
 */
internal val cloudTableContracts: List<TableStructureContract> = listOf(
    tenantSharedSettingsContract(),
    userSharedSettingsContract(),
    userNotificationHooksContract(),
    cloudMcpServersContract(),
    cloudEnvironmentsContract(),
    cloudEnvironmentShellsContract(),
    cloudDeviceTokensContract(),
    cloudBrowserSessionsContract(),
    userWebPushSubscriptionsContract(),
    cloudWebAuthnCredentialsContract(),
    cloudProvidersContract(),
    cloudOAuthAttemptsContract(),
    cloudDeviceAuthContract(),
    cloudPasskeyChallengesContract(),
)

private val AscendingNullsLast: IndexKeyOrder = IndexKeyOrder(descending = false, nullsFirst = false)

private fun exactDefault(expression: String): ColumnDefaultExpectation =
    ColumnDefaultExpectation.ExactOneOf(setOf(expression))

private fun textColumn(
    name: String,
    notNull: Boolean,
    default: ColumnDefaultExpectation = ColumnDefaultExpectation.None,
): ColumnContract = ColumnContract(
    name = name,
    type = "text",
    notNull = notNull,
    default = default,
    collation = CollationKind.Default,
)

private fun nonCollatableColumn(
    name: String,
    type: String,
    notNull: Boolean,
    default: ColumnDefaultExpectation = ColumnDefaultExpectation.None,
): ColumnContract = ColumnContract(
    name = name,
    type = type,
    notNull = notNull,
    default = default,
    collation = CollationKind.None,
)

private fun keySlot(
    ordinal: Int,
    column: String,
    collation: CollationKind = CollationKind.Default,
    opclassName: String? = null,
): IndexKeySlotContract = IndexKeySlotContract(
    ordinal = ordinal,
    target = IndexKeyTarget.Column(column),
    order = AscendingNullsLast,
    collation = collation,
    opclass = OpclassExpectation(expectedName = opclassName),
)

private fun unnamedPrimaryKey(vararg columns: Pair<String, CollationKind>): PrimaryKeyConstraint =
    PrimaryKeyConstraint(
        name = null,
        columns = columns.map { it.first },
        backingIndex = IndexContract(
            binding = IndexBinding.ByConstraintOid,
            unique = true,
            primary = true,
            keySlots = columns.mapIndexed { idx, (name, coll) -> keySlot(idx + 1, name, coll) },
            includeColumns = emptyList(),
        ),
    )

private fun unnamedUnique(vararg columns: Pair<String, CollationKind>): UniqueConstraint =
    UniqueConstraint(
        name = null,
        columns = columns.map { it.first },
        backingIndex = IndexContract(
            binding = IndexBinding.ByConstraintOid,
            unique = true,
            primary = false,
            keySlots = columns.mapIndexed { idx, (name, coll) -> keySlot(idx + 1, name, coll) },
            includeColumns = emptyList(),
        ),
    )

private fun cascadeFk(
    columns: List<String>,
    referencedTable: String,
    referencedColumns: List<String>,
): ForeignKeyConstraint = ForeignKeyConstraint(
    name = null,
    columns = columns,
    referencedTable = referencedTable,
    referencedColumns = referencedColumns,
    deleteAction = ForeignKeyAction.Cascade,
)

private fun tenantFk(): ForeignKeyConstraint =
    cascadeFk(listOf("tenant_id"), "tenants", listOf("tenant_id"))

private fun userTenantFk(): ForeignKeyConstraint =
    cascadeFk(listOf("user_id", "tenant_id"), "users", listOf("user_id", "tenant_id"))

private fun userFk(column: String = "user_id"): ForeignKeyConstraint =
    cascadeFk(listOf(column), "users", listOf("user_id"))

private fun exactCheck(
    name: String?,
    definition: String,
): CheckConstraint = CheckConstraint(
    name = name,
    searchPathScope = CheckDeparseScope.BUILTIN,
    definition = CheckDefinitionExpectation.ExactOneOf(setOf(definition)),
)

// 1. tenant_shared_settings (v22)
private fun tenantSharedSettingsContract(): TableStructureContract = TableStructureContract(
    name = "tenant_shared_settings",
    columns = setOf(
        textColumn("tenant_id", notNull = true),
        nonCollatableColumn(
            "settings_json",
            "jsonb",
            notNull = true,
            default = exactDefault("'{}'::jsonb"),
        ),
        nonCollatableColumn(
            "context_dirs_json",
            "jsonb",
            notNull = true,
            default = exactDefault("'[]'::jsonb"),
        ),
        nonCollatableColumn(
            "revision",
            "int8",
            notNull = true,
            default = exactDefault("1"),
        ),
        nonCollatableColumn("updated_at", "timestamptz", notNull = true),
    ),
    constraints = listOf(
        unnamedPrimaryKey("tenant_id" to CollationKind.Default),
        tenantFk(),
        exactCheck(name = null, definition = "CHECK ((revision >= 1))"),
    ),
    indexes = emptyList(),
)

// 2. user_shared_settings (v22)
private fun userSharedSettingsContract(): TableStructureContract = TableStructureContract(
    name = "user_shared_settings",
    columns = setOf(
        textColumn("user_id", notNull = true),
        nonCollatableColumn(
            "settings_json",
            "jsonb",
            notNull = true,
            default = exactDefault("'{}'::jsonb"),
        ),
        nonCollatableColumn(
            "rejected_tenant_context_dirs_json",
            "jsonb",
            notNull = true,
            default = exactDefault("'[]'::jsonb"),
        ),
        nonCollatableColumn(
            "custom_context_dirs_json",
            "jsonb",
            notNull = true,
            default = exactDefault("'[]'::jsonb"),
        ),
        nonCollatableColumn(
            "revision",
            "int8",
            notNull = true,
            default = exactDefault("1"),
        ),
        nonCollatableColumn("updated_at", "timestamptz", notNull = true),
    ),
    constraints = listOf(
        unnamedPrimaryKey("user_id" to CollationKind.Default),
        userFk(),
        exactCheck(name = null, definition = "CHECK ((revision >= 1))"),
    ),
    indexes = emptyList(),
)

// 3. user_notification_hooks (v22)
private fun userNotificationHooksContract(): TableStructureContract = TableStructureContract(
    name = "user_notification_hooks",
    columns = setOf(
        textColumn("hook_id", notNull = true),
        textColumn("user_id", notNull = true),
        textColumn("kind", notNull = true),
        textColumn("name", notNull = true),
        textColumn("environment_id", notNull = true),
        textColumn("command", notNull = true),
        nonCollatableColumn(
            "enabled",
            "bool",
            notNull = true,
            default = exactDefault("true"),
        ),
        nonCollatableColumn("created_at", "timestamptz", notNull = true),
        nonCollatableColumn("updated_at", "timestamptz", notNull = true),
        textColumn(
            "binding_generation",
            notNull = true,
            default = exactDefault("(gen_random_uuid())::text"),
        ),
    ),
    constraints = listOf(
        unnamedPrimaryKey("hook_id" to CollationKind.Default),
        unnamedUnique(
            "user_id" to CollationKind.Default,
            "kind" to CollationKind.Default,
            "name" to CollationKind.Default,
        ),
        userFk(),
        exactCheck(
            name = "user_notification_hooks_kind_check",
            definition = "CHECK ((kind = ANY (ARRAY['notification'::text, 'tui_local_error'::text])))",
        ),
    ),
    indexes = emptyList(),
)

// 4. cloud_mcp_servers (v22 / v24)
// Note: `http_epoch` has no CHECK constraint in `cloud-v24-mcp.sql`; do not invent one.
private fun cloudMcpServersContract(): TableStructureContract = TableStructureContract(
    name = "cloud_mcp_servers",
    columns = setOf(
        textColumn("server_id", notNull = true),
        textColumn("owner_kind", notNull = true),
        textColumn("tenant_id", notNull = true),
        textColumn("user_id", notNull = false),
        textColumn("name", notNull = true),
        nonCollatableColumn("config_json", "jsonb", notNull = true),
        nonCollatableColumn("oauth_state_json", "jsonb", notNull = false),
        nonCollatableColumn(
            "generation",
            "int8",
            notNull = true,
            default = exactDefault("0"),
        ),
        nonCollatableColumn("created_at", "timestamptz", notNull = true),
        nonCollatableColumn("updated_at", "timestamptz", notNull = true),
        nonCollatableColumn(
            "http_epoch",
            "int8",
            notNull = true,
            // Proven allowlist from v23-to-v24.sql:82 and v24-to-v25.sql:199.
            default = ColumnDefaultExpectation.ExactOneOf(setOf("0", "0::bigint", "'0'::bigint")),
        ),
    ),
    constraints = listOf(
        unnamedPrimaryKey("server_id" to CollationKind.Default),
        unnamedUnique(
            "tenant_id" to CollationKind.Default,
            "name" to CollationKind.Default,
        ),
        tenantFk(),
        userTenantFk(),
        exactCheck(
            name = "cloud_mcp_servers_owner_kind_check",
            definition = "CHECK ((owner_kind = ANY (ARRAY['user'::text, 'tenant'::text])))",
        ),
        exactCheck(
            name = "cloud_mcp_servers_owner_check",
            definition = "CHECK (((owner_kind = 'user'::text) = (user_id IS NOT NULL)))",
        ),
    ),
    indexes = emptyList(),
)

// 5. cloud_environments (v11 / v17 / v22 / v25)
// `default_shell_override` was dropped in v17 (`v16-to-v17.sql:25`).
private fun cloudEnvironmentsContract(): TableStructureContract = TableStructureContract(
    name = "cloud_environments",
    columns = setOf(
        textColumn("owner_kind", notNull = true),
        textColumn("tenant_id", notNull = true),
        textColumn("user_id", notNull = false),
        textColumn("environment_id", notNull = true),
        textColumn("display_name", notNull = true),
        textColumn("custom_display_name", notNull = false),
        textColumn("os_platform", notNull = true),
        textColumn("hostname", notNull = true),
        textColumn(
            "auto_detected_shells_json",
            notNull = true,
            default = exactDefault("'[]'::text"),
        ),
        textColumn("host_default_shell", notNull = false),
        nonCollatableColumn("revoked_at", "timestamptz", notNull = false),
        nonCollatableColumn("last_heartbeat_at", "timestamptz", notNull = false),
        nonCollatableColumn("created_at", "timestamptz", notNull = true),
        nonCollatableColumn(
            "next_connection_generation",
            "int8",
            notNull = true,
            default = exactDefault("0"),
        ),
    ),
    constraints = listOf(
        unnamedPrimaryKey("environment_id" to CollationKind.Default),
        tenantFk(),
        userTenantFk(),
        exactCheck(name = null, definition = "CHECK ((next_connection_generation >= 0))"),
        exactCheck(
            name = "cloud_environments_owner_check",
            definition = "CHECK (((owner_kind = ANY (ARRAY['user'::text, 'tenant'::text])) " +
                "AND ((owner_kind = 'user'::text) = (user_id IS NOT NULL))))",
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("uq_cloud_environments_active_name"),
            unique = true,
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default),
                IndexKeySlotContract(
                    ordinal = 2,
                    target = IndexKeyTarget.Expression(
                        setOf("COALESCE(NULLIF(btrim(custom_display_name), ''::text), display_name)"),
                    ),
                    order = AscendingNullsLast,
                    collation = CollationKind.Default,
                ),
            ),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("(revoked_at IS NULL)")),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_cloud_environments_tenant_user"),
            unique = false,
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default),
                keySlot(2, "user_id", CollationKind.Default),
            ),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.None,
        ),
    ),
)

// 6. cloud_environment_shells (v11 / v17)
// Legacy columns `kind` and `spec_json` were replaced in v17 (`v16-to-v17.sql:27-31`).
private fun cloudEnvironmentShellsContract(): TableStructureContract = TableStructureContract(
    name = "cloud_environment_shells",
    columns = setOf(
        textColumn("environment_id", notNull = true),
        textColumn("name", notNull = true),
        textColumn("base_shell", notNull = true),
        textColumn("script", notNull = true),
        textColumn(
            "description",
            notNull = true,
            default = exactDefault("''::text"),
        ),
        nonCollatableColumn("created_at", "timestamptz", notNull = true),
        nonCollatableColumn("updated_at", "timestamptz", notNull = true),
        textColumn(
            "binding_generation",
            notNull = true,
            default = exactDefault("(gen_random_uuid())::text"),
        ),
    ),
    constraints = listOf(
        unnamedPrimaryKey(
            "environment_id" to CollationKind.Default,
            "name" to CollationKind.Default,
        ),
        cascadeFk(listOf("environment_id"), "cloud_environments", listOf("environment_id")),
        exactCheck(
            name = "cloud_environment_shells_base_shell_check",
            definition = "CHECK ((btrim(base_shell) <> ''::text))",
        ),
        exactCheck(
            name = "cloud_environment_shells_script_check",
            definition = "CHECK ((btrim(script) <> ''::text))",
        ),
    ),
    indexes = emptyList(),
)

// 7. cloud_device_tokens (v11 / v22 / v25)
private fun cloudDeviceTokensContract(): TableStructureContract = TableStructureContract(
    name = "cloud_device_tokens",
    columns = setOf(
        textColumn("user_id", notNull = false),
        textColumn("token_id", notNull = true),
        textColumn("label", notNull = true),
        textColumn("token_hash", notNull = true),
        textColumn(
            "role",
            notNull = true,
            default = exactDefault("'FrontendClient'::text"),
        ),
        textColumn("bound_environment_id", notNull = false),
        nonCollatableColumn("created_at", "timestamptz", notNull = true),
        nonCollatableColumn("expires_at", "timestamptz", notNull = false),
        nonCollatableColumn("revoked_at", "timestamptz", notNull = false),
        nonCollatableColumn("last_used_at", "timestamptz", notNull = false),
    ),
    constraints = listOf(
        unnamedPrimaryKey("token_id" to CollationKind.Default),
        unnamedUnique("token_hash" to CollationKind.Default),
        userFk(),
        cascadeFk(listOf("bound_environment_id"), "cloud_environments", listOf("environment_id")),
        exactCheck(
            name = "cloud_device_tokens_owner_check",
            definition = "CHECK ((((role = 'FrontendClient'::text) AND (user_id IS NOT NULL) " +
                "AND (bound_environment_id IS NULL)) OR ((role = 'EnvironmentAgent'::text) " +
                "AND (user_id IS NULL) AND (bound_environment_id IS NOT NULL))))",
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_cloud_device_tokens_bound_env"),
            unique = false,
            keySlots = listOf(keySlot(1, "bound_environment_id", CollationKind.Default)),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.None,
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_cloud_device_tokens_user"),
            unique = false,
            keySlots = listOf(keySlot(1, "user_id", CollationKind.Default)),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("(user_id IS NOT NULL)")),
        ),
    ),
)

// 8. cloud_browser_sessions (v11 / v22 / v25)
private fun cloudBrowserSessionsContract(): TableStructureContract = TableStructureContract(
    name = "cloud_browser_sessions",
    columns = setOf(
        textColumn("user_id", notNull = true),
        textColumn("session_id_hash", notNull = true),
        textColumn("token_id", notNull = false),
        textColumn(
            "auth_method",
            notNull = true,
            default = exactDefault("'device_token'::text"),
        ),
        nonCollatableColumn("created_at", "timestamptz", notNull = true),
        nonCollatableColumn("expires_at", "timestamptz", notNull = true),
        nonCollatableColumn("revoked_at", "timestamptz", notNull = false),
        nonCollatableColumn("last_seen_at", "timestamptz", notNull = false),
    ),
    constraints = listOf(
        unnamedPrimaryKey("session_id_hash" to CollationKind.Default),
        userFk(),
        cascadeFk(listOf("token_id"), "cloud_device_tokens", listOf("token_id")),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_cloud_browser_sessions_token_id"),
            unique = false,
            keySlots = listOf(keySlot(1, "token_id", CollationKind.Default)),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.None,
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_cloud_browser_sessions_expires_at"),
            unique = false,
            keySlots = listOf(keySlot(1, "expires_at", CollationKind.None)),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.None,
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_cloud_browser_sessions_user"),
            unique = false,
            keySlots = listOf(keySlot(1, "user_id", CollationKind.Default)),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.None,
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_cloud_browser_sessions_revoked"),
            unique = false,
            keySlots = listOf(keySlot(1, "revoked_at", CollationKind.None)),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("(revoked_at IS NOT NULL)")),
        ),
    ),
)

// 9. user_web_push_subscriptions (v21 created as cloud_web_push_subscriptions -> v22 renamed)
// Historical unnamed constraints/backing indexes keep `cloud_web_push_subscriptions_*` names, so
// they must match by structure (`name = null` + `IndexBinding.ByConstraintOid`). Only
// `chk_push_material` and `idx_push_endpoint` match by explicit name + structure.
private fun userWebPushSubscriptionsContract(): TableStructureContract = TableStructureContract(
    name = "user_web_push_subscriptions",
    columns = setOf(
        textColumn("user_id", notNull = true),
        textColumn(
            "binding_id",
            notNull = true,
            default = exactDefault("(gen_random_uuid())::text"),
        ),
        textColumn("session_id_hash", notNull = true),
        textColumn("scope_url", notNull = true),
        textColumn("endpoint", notNull = false),
        textColumn("p256dh", notNull = false),
        textColumn("auth_secret", notNull = false),
        nonCollatableColumn(
            "enabled",
            "bool",
            notNull = true,
            default = exactDefault("false"),
        ),
        nonCollatableColumn(
            "version",
            "int8",
            notNull = true,
            default = exactDefault("0"),
        ),
        nonCollatableColumn(
            "created_at",
            "timestamptz",
            notNull = true,
            default = exactDefault("now()"),
        ),
        nonCollatableColumn(
            "updated_at",
            "timestamptz",
            notNull = true,
            default = exactDefault("now()"),
        ),
    ),
    constraints = listOf(
        unnamedPrimaryKey("binding_id" to CollationKind.Default),
        unnamedUnique(
            "session_id_hash" to CollationKind.Default,
            "scope_url" to CollationKind.Default,
        ),
        userFk(),
        cascadeFk(listOf("session_id_hash"), "cloud_browser_sessions", listOf("session_id_hash")),
        exactCheck(name = null, definition = "CHECK ((version >= 0))"),
        exactCheck(
            name = "chk_push_material",
            definition = "CHECK (((enabled = (endpoint IS NOT NULL)) AND (enabled = (p256dh IS NOT NULL)) " +
                "AND (enabled = (auth_secret IS NOT NULL))))",
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_push_endpoint"),
            unique = true,
            keySlots = listOf(keySlot(1, "endpoint", CollationKind.Default)),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("enabled")),
        ),
    ),
)

// 10. cloud_webauthn_credentials (v11 / v22)
private fun cloudWebAuthnCredentialsContract(): TableStructureContract = TableStructureContract(
    name = "cloud_webauthn_credentials",
    columns = setOf(
        textColumn("user_id", notNull = true),
        nonCollatableColumn("user_handle", "bytea", notNull = true),
        textColumn("credential_id", notNull = true),
        textColumn("label", notNull = true),
        nonCollatableColumn("public_key_cose", "bytea", notNull = true),
        nonCollatableColumn("sign_count", "int8", notNull = true),
        textColumn("transports_json", notNull = true),
        textColumn("aaguid", notNull = false),
        nonCollatableColumn("created_at", "timestamptz", notNull = true),
        nonCollatableColumn("last_used_at", "timestamptz", notNull = false),
    ),
    constraints = listOf(
        unnamedPrimaryKey("credential_id" to CollationKind.Default),
        userFk(),
    ),
    indexes = emptyList(),
)

// 11. cloud_providers (v11 / v13 / v22 / v23 / v25)
// `generation` column was dropped in v23; `uq_cloud_providers_label` was dropped in v22.
private fun cloudProvidersContract(): TableStructureContract = TableStructureContract(
    name = "cloud_providers",
    columns = setOf(
        textColumn("owner_kind", notNull = true),
        textColumn("tenant_id", notNull = false),
        textColumn("user_id", notNull = false),
        textColumn("id", notNull = true),
        textColumn("label", notNull = true),
        textColumn("protocol", notNull = true),
        textColumn("capabilities_json", notNull = true),
        textColumn("compaction_strategy_json", notNull = true),
        textColumn("base_url", notNull = false),
        textColumn("api_key", notNull = false),
        textColumn("image_model", notNull = false),
        textColumn(
            "extra_models_json",
            notNull = true,
            default = exactDefault("'[]'::text"),
        ),
        textColumn(
            "model_overrides_json",
            notNull = true,
            default = exactDefault("'[]'::text"),
        ),
        nonCollatableColumn("gemini_store", "bool", notNull = false),
        textColumn("account_id", notNull = false),
        textColumn("email", notNull = false),
        textColumn("subscription_plan", notNull = false),
        textColumn("access_token", notNull = false),
        textColumn("refresh_token", notNull = false),
        textColumn("id_token", notNull = false),
        nonCollatableColumn("expires_at", "timestamptz", notNull = false),
        nonCollatableColumn("last_refresh_at", "timestamptz", notNull = false),
        textColumn(
            "health",
            notNull = true,
            default = exactDefault("'active'::text"),
        ),
        textColumn("last_error", notNull = false),
        nonCollatableColumn("created_at", "timestamptz", notNull = true),
        nonCollatableColumn("updated_at", "timestamptz", notNull = true),
        textColumn(
            "binding_generation",
            notNull = true,
            default = exactDefault("(gen_random_uuid())::text"),
        ),
    ),
    constraints = listOf(
        unnamedPrimaryKey("id" to CollationKind.Default),
        tenantFk(),
        userTenantFk(),
        exactCheck(
            name = "cloud_providers_owner_check",
            definition = "CHECK ((((owner_kind = 'platform'::text) AND (tenant_id IS NULL) AND (user_id IS NULL)) " +
                "OR ((owner_kind = 'tenant'::text) AND (tenant_id IS NOT NULL) AND (user_id IS NULL)) " +
                "OR ((owner_kind = 'user'::text) AND (tenant_id IS NOT NULL) AND (user_id IS NOT NULL))))",
        ),
        exactCheck(
            name = "chk_cloud_providers_protocol",
            definition = "CHECK ((protocol = ANY (ARRAY['chatgpt_oauth'::text, 'codex_api'::text, " +
                "'deepseek_responses'::text, 'gemini_interactions'::text])))",
        ),
        exactCheck(
            name = "chk_cloud_providers_gemini_store",
            definition = "CHECK ((((protocol = 'gemini_interactions'::text) = (gemini_store IS NOT NULL)) " +
                "AND ((protocol <> 'gemini_interactions'::text) " +
                "OR (base_url = 'https://generativelanguage.googleapis.com/v1beta'::text))))",
        ),
        exactCheck(
            name = "chk_cloud_providers_health",
            definition = "CHECK ((health = ANY (ARRAY['active'::text, 'refresh_failed'::text])))",
        ),
        exactCheck(
            name = "chk_cloud_providers_credentials",
            definition = "CHECK ((((protocol = 'chatgpt_oauth'::text) AND (base_url IS NULL) AND (api_key IS NULL) " +
                "AND (access_token IS NOT NULL) AND (refresh_token IS NOT NULL) AND (last_refresh_at IS NOT NULL)) " +
                "OR ((protocol = ANY (ARRAY['codex_api'::text, 'deepseek_responses'::text, 'gemini_interactions'::text])) " +
                "AND (base_url IS NOT NULL) AND (api_key IS NOT NULL) AND (access_token IS NULL) " +
                "AND (refresh_token IS NULL) AND (id_token IS NULL) AND (expires_at IS NULL) " +
                "AND (last_refresh_at IS NULL) AND (account_id IS NULL) AND (email IS NULL) " +
                "AND (subscription_plan IS NULL))))",
        ),
        exactCheck(
            name = "chk_cloud_providers_binding_generation",
            definition = "CHECK (((binding_generation <> ''::text) AND (binding_generation !~ '[[:space:]]'::text)))",
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("uq_cloud_providers_tenant_label"),
            unique = true,
            keySlots = listOf(
                keySlot(1, "tenant_id", CollationKind.Default, opclassName = "text_ops"),
                keySlot(2, "label", CollationKind.Default, opclassName = "text_ops"),
            ),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("(tenant_id IS NOT NULL)")),
        ),
        IndexContract(
            binding = IndexBinding.ByName("uq_cloud_providers_platform_label"),
            unique = true,
            keySlots = listOf(
                keySlot(1, "label", CollationKind.Default, opclassName = "text_ops"),
            ),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("(owner_kind = 'platform'::text)")),
        ),
        IndexContract(
            binding = IndexBinding.ByName("idx_cloud_providers_user"),
            unique = false,
            keySlots = listOf(keySlot(1, "user_id", CollationKind.Default)),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.ExactOneOf(setOf("(user_id IS NOT NULL)")),
        ),
    ),
    retiredConstraints = setOf("uq_cloud_providers_label"),
)

// 12. cloud_oauth_attempts (v11 / v22)
private fun cloudOAuthAttemptsContract(): TableStructureContract = TableStructureContract(
    name = "cloud_oauth_attempts",
    columns = setOf(
        textColumn("owner_kind", notNull = true),
        textColumn("tenant_id", notNull = true),
        textColumn("user_id", notNull = false),
        textColumn("attempt_id", notNull = true),
        textColumn("state", notNull = false),
        textColumn("target_json", notNull = true),
        textColumn("context_json", notNull = true),
        textColumn("status", notNull = true),
        textColumn("result_json", notNull = false),
        nonCollatableColumn("next_poll_at", "timestamptz", notNull = false),
        nonCollatableColumn("expires_at", "timestamptz", notNull = true),
        nonCollatableColumn("updated_at", "timestamptz", notNull = true),
    ),
    constraints = listOf(
        unnamedPrimaryKey("attempt_id" to CollationKind.Default),
        unnamedUnique("state" to CollationKind.Default),
        tenantFk(),
        userTenantFk(),
        exactCheck(
            name = "cloud_oauth_attempts_owner_check",
            definition = "CHECK (((owner_kind = ANY (ARRAY['user'::text, 'tenant'::text])) " +
                "AND ((owner_kind = 'user'::text) = (user_id IS NOT NULL))))",
        ),
    ),
    indexes = emptyList(),
)

// 13. cloud_device_auth (v11 / v22)
private fun cloudDeviceAuthContract(): TableStructureContract = TableStructureContract(
    name = "cloud_device_auth",
    columns = setOf(
        textColumn("approved_user_id", notNull = false),
        textColumn("target_owner_kind", notNull = false),
        textColumn("device_code_hash", notNull = true),
        textColumn("user_code", notNull = true),
        textColumn("source", notNull = true),
        textColumn("target_json", notNull = true),
        textColumn("status", notNull = true),
        nonCollatableColumn(
            "interval_seconds",
            "int4",
            notNull = true,
            default = exactDefault("5"),
        ),
        nonCollatableColumn("expires_at", "timestamptz", notNull = true),
        nonCollatableColumn("next_poll_at", "timestamptz", notNull = false),
    ),
    constraints = listOf(
        unnamedPrimaryKey("device_code_hash" to CollationKind.Default),
        unnamedUnique("user_code" to CollationKind.Default),
        userFk(column = "approved_user_id"),
        exactCheck(
            name = "cloud_device_auth_target_check",
            definition = "CHECK (((target_owner_kind IS NULL) OR " +
                "(target_owner_kind = ANY (ARRAY['user'::text, 'tenant'::text]))))",
        ),
    ),
    indexes = emptyList(),
)

// 14. cloud_passkey_challenges (v11 / v22)
private fun cloudPasskeyChallengesContract(): TableStructureContract = TableStructureContract(
    name = "cloud_passkey_challenges",
    columns = setOf(
        textColumn("user_id", notNull = false),
        textColumn("challenge", notNull = true),
        textColumn("purpose", notNull = true),
        textColumn("payload_json", notNull = true),
        nonCollatableColumn("expires_at", "timestamptz", notNull = true),
    ),
    constraints = listOf(
        unnamedPrimaryKey("challenge" to CollationKind.Default),
        userFk(),
    ),
    indexes = emptyList(),
)
