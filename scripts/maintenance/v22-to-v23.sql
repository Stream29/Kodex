-- Offline only, as owner. Run with psql -X -1 -v target_schema=...; see v22-to-v23.md.
\set ON_ERROR_STOP on
SET LOCAL lock_timeout = '10s';
SET LOCAL search_path = pg_catalog, :"target_schema", pg_temp;
-- LOCK requires a transaction block: a missing -1 must fail before any mutation.
LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".cloud_providers IN ACCESS EXCLUSIVE MODE;
SELECT pg_catalog.set_config('kodex_v23.target_schema', :'target_schema', true) AS target \gset

DO $upgrade$
DECLARE
    target text := current_setting('kodex_v23.target_schema');
    prior integer;
    changed integer;
    missing text;
    actual jsonb;
    expected constant jsonb := '{
        "owner_kind":"text!", "tenant_id":"text", "user_id":"text",
        "id":"text!", "label":"text!", "protocol":"text!", "capabilities_json":"text!",
        "compaction_strategy_json":"text!", "base_url":"text", "api_key":"text", "gemini_store":"bool",
        "image_model":"text", "extra_models_json":"text!", "model_overrides_json":"text!",
        "account_id":"text", "email":"text", "subscription_plan":"text", "access_token":"text",
        "refresh_token":"text", "id_token":"text", "expires_at":"timestamptz", "last_refresh_at":"timestamptz",
        "health":"text!", "last_error":"text", "created_at":"timestamptz!", "updated_at":"timestamptz!"
    }';
BEGIN
    IF target LIKE 'pg\_%' OR target = 'information_schema' OR (
        SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = target AND pg_has_role(n.nspowner, 'USAGE')
          AND c.oid IN ('schema_version'::regclass, 'cloud_providers'::regclass)
          AND c.relowner = current_user::regrole AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity AND NOT EXISTS (
              SELECT FROM pg_inherits WHERE inhrelid = c.oid OR inhparent = c.oid
          )
    ) <> 2 THEN RAISE EXCEPTION 'Expected owned v22/v23 tables in the specified schema'; END IF;

    SELECT jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
     WHERE a.attrelid = 'schema_version'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF actual IS DISTINCT FROM '{"singleton":"bool!","version":"int4!"}'::jsonb OR
       (SELECT count(*) FROM schema_version) <> 1 OR
       NOT EXISTS (
           SELECT FROM pg_catalog.pg_constraint k
           WHERE k.conrelid = 'schema_version'::regclass AND k.convalidated AND k.contype = 'p'
             AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (singleton)'
       ) OR
       NOT EXISTS (
           SELECT FROM pg_catalog.pg_constraint k
           WHERE k.conrelid = 'schema_version'::regclass AND k.convalidated AND k.contype = 'c'
             AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (singleton)'
       ) THEN
        RAISE EXCEPTION 'Invalid schema_version shape, constraints or row count';
    END IF;
    SELECT version INTO STRICT prior FROM schema_version WHERE singleton IS TRUE;
    IF prior NOT IN (22, 23) THEN RAISE EXCEPTION 'Expected schema v22 or v23'; END IF;

    SELECT jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
     WHERE a.attrelid = 'cloud_providers'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF EXISTS (
        SELECT FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
        WHERE a.attrelid IN ('schema_version'::regclass, 'cloud_providers'::regclass)
          AND a.attnum > 0 AND NOT a.attisdropped AND (t.typnamespace <> 'pg_catalog'::regnamespace
              OR a.attgenerated <> '' OR a.attidentity <> '' OR a.attinhcount <> 0)
    ) THEN RAISE EXCEPTION 'Unexpected column type or generation mode'; END IF;

    -- Both versions must pass strict Provider and schema_version checks before either path can succeed.
    -- The target is on search_path, so pg_get_constraintdef renders its visible FK targets unqualified.
    SELECT r.definition INTO missing
    FROM (VALUES
        ('PRIMARY KEY (id)', 0::oid),
        ('FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE',
            to_regclass(format('%I.tenants', target))::oid),
        ('FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE',
            to_regclass(format('%I.users', target))::oid)
    ) AS r(definition, referenced_table)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = 'cloud_providers'::regclass AND k.convalidated AND k.contype IN ('p', 'f')
          AND k.confrelid = r.referenced_table AND pg_catalog.pg_get_constraintdef(k.oid) = r.definition
    ) LIMIT 1;
    IF FOUND THEN RAISE EXCEPTION 'Missing or invalid cloud_providers constraint: %', missing; END IF;
    IF EXISTS (
        SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'cloud_providers'::regclass AND conname = 'uq_cloud_providers_label'
    ) THEN RAISE EXCEPTION 'Retired uq_cloud_providers_label constraint still exists'; END IF;

    -- Match canonical PG17 CHECK definitions, partial unique index shape/predicate, and trigger binding.
    SELECT r.name INTO missing
    FROM (VALUES
        ('cloud_providers_owner_check',
            'CHECK ((((owner_kind = ''platform''::text) AND (tenant_id IS NULL) AND (user_id IS NULL)) OR ((owner_kind = ''tenant''::text) AND (tenant_id IS NOT NULL) AND (user_id IS NULL)) OR ((owner_kind = ''user''::text) AND (tenant_id IS NOT NULL) AND (user_id IS NOT NULL))))'),
        ('chk_cloud_providers_protocol',
            'CHECK ((protocol = ANY (ARRAY[''chatgpt_oauth''::text, ''codex_api''::text, ''deepseek_responses''::text, ''gemini_interactions''::text])))'),
        ('chk_cloud_providers_gemini_store',
            'CHECK ((((protocol = ''gemini_interactions''::text) = (gemini_store IS NOT NULL)) AND ((protocol <> ''gemini_interactions''::text) OR (base_url = ''https://generativelanguage.googleapis.com/v1beta''::text))))'),
        ('chk_cloud_providers_health',
            'CHECK ((health = ANY (ARRAY[''active''::text, ''refresh_failed''::text])))'),
        ('chk_cloud_providers_credentials',
            'CHECK ((((protocol = ''chatgpt_oauth''::text) AND (base_url IS NULL) AND (api_key IS NULL) AND (access_token IS NOT NULL) AND (refresh_token IS NOT NULL) AND (last_refresh_at IS NOT NULL)) OR ((protocol = ANY (ARRAY[''codex_api''::text, ''deepseek_responses''::text, ''gemini_interactions''::text])) AND (base_url IS NOT NULL) AND (api_key IS NOT NULL) AND (access_token IS NULL) AND (refresh_token IS NULL) AND (id_token IS NULL) AND (expires_at IS NULL) AND (last_refresh_at IS NULL) AND (account_id IS NULL) AND (email IS NULL) AND (subscription_plan IS NULL))))')
    ) AS r(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = 'cloud_providers'::regclass AND k.convalidated AND k.contype = 'c'
          AND k.conname = r.name AND pg_catalog.pg_get_constraintdef(k.oid) = r.definition
    ) LIMIT 1;
    IF FOUND THEN RAISE EXCEPTION 'Missing or invalid cloud_providers CHECK constraint: %', missing; END IF;

    SELECT r.name INTO missing
    FROM (VALUES
        ('uq_cloud_providers_tenant_label', ARRAY['tenant_id', 'label']::text[], ARRAY[0, 0]::int2[], '(tenant_id IS NOT NULL)'),
        ('uq_cloud_providers_platform_label', ARRAY['label']::text[], ARRAY[0]::int2[], '(owner_kind = ''platform''::text)')
    ) AS r(name, cols, opts, pred)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        JOIN pg_catalog.pg_am am ON am.oid = i.relam
        WHERE x.indrelid = 'cloud_providers'::regclass AND i.relname = r.name
          AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
          AND NOT x.indnullsnotdistinct
          AND am.amname = 'btree' AND x.indexprs IS NULL
          AND x.indnkeyatts = pg_catalog.cardinality(r.cols)
          AND x.indnatts = pg_catalog.cardinality(r.cols)
          AND (
              SELECT pg_catalog.array_agg(o.opt ORDER BY o.ord)
              FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS o(opt, ord)
          ) = r.opts
          AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = r.pred
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
              FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = u.attnum AND NOT a.attisdropped
          ) = r.cols
          AND NOT EXISTS (
              SELECT FROM pg_catalog.unnest(x.indclass::oid[]) AS u(opc)
              LEFT JOIN pg_catalog.pg_opclass op ON op.oid = u.opc
              LEFT JOIN pg_catalog.pg_namespace opn ON opn.oid = op.opcnamespace
              WHERE opn.nspname IS DISTINCT FROM 'pg_catalog' OR op.opcname IS DISTINCT FROM 'text_ops'
          )
          AND NOT EXISTS (
              SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
              LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = k.ord
              LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
              WHERE a.attcollation IS DISTINCT FROM c.coll
          )
    ) LIMIT 1;
    IF FOUND THEN RAISE EXCEPTION 'Missing or invalid cloud_providers unique index: %', missing; END IF;

    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
        WHERE t.tgrelid = 'cloud_providers'::regclass AND t.tgname = 'cloud_providers_require_label'
          AND NOT t.tgisinternal AND t.tgconstraint = 0
          AND t.tgenabled IN ('O', 'A') AND t.tgtype = 23 AND t.tgqual IS NULL
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY a.attname::text)
              FROM pg_catalog.unnest(t.tgattr::int2[]) AS u(attnum)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = t.tgrelid AND a.attnum = u.attnum AND NOT a.attisdropped
          ) = ARRAY['label', 'owner_kind', 'tenant_id']::text[]
          AND p.pronamespace = (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = target)
          AND p.proname = 'require_provider_label'
          AND p.prorettype = 'pg_catalog.trigger'::pg_catalog.regtype
          AND p.pronargs = 0 AND NOT p.proisstrict AND p.provolatile = 'v'
          AND EXISTS (
              SELECT FROM pg_catalog.unnest(coalesce(p.proconfig, ARRAY[]::text[])) AS cfg
              WHERE cfg LIKE 'search_path=%'
          )
    ) THEN RAISE EXCEPTION 'Missing, disabled or invalid cloud_providers_require_label trigger'; END IF;

    IF prior = 23 THEN
        IF actual IS DISTINCT FROM expected THEN RAISE EXCEPTION 'Invalid v23 provider shape'; END IF;
        RETURN;
    END IF;

    IF actual IS DISTINCT FROM (expected || '{"generation":"int8!"}'::jsonb) OR NOT EXISTS (
        SELECT FROM pg_attribute a JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE a.attrelid = 'cloud_providers'::regclass AND a.attname = 'generation' AND NOT a.attisdropped
          AND pg_get_expr(d.adbin, d.adrelid) IN ('0', '0::bigint', '''0''::bigint')
          -- RESTRICT alone would still remove automatically dependent indexes and constraints.
          AND NOT EXISTS (
              SELECT FROM pg_depend dep WHERE dep.refclassid = 'pg_class'::regclass
                AND dep.refobjid = a.attrelid AND dep.refobjsubid = a.attnum
                AND NOT (dep.classid = 'pg_attrdef'::regclass AND dep.objid = d.oid)
          )
    ) THEN RAISE EXCEPTION 'Invalid v22 provider shape, default or dependencies'; END IF;

    ALTER TABLE cloud_providers DROP COLUMN generation RESTRICT;
    SELECT jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
     WHERE a.attrelid = 'cloud_providers'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF actual IS DISTINCT FROM expected THEN RAISE EXCEPTION 'Invalid upgraded provider shape'; END IF;
    UPDATE schema_version SET version = 23 WHERE singleton IS TRUE AND version = 22;
    GET DIAGNOSTICS changed = ROW_COUNT;
    IF changed <> 1 OR (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton IS TRUE AND version = 23
    ) THEN RAISE EXCEPTION 'Failed to advance schema_version to v23'; END IF;
END;
$upgrade$;
