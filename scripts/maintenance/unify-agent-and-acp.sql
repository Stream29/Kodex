-- One-time PostgreSQL 17 cutover, not run by backend startup.
-- Unifies ACP sessions into `agents` + `agent_commits` + pure-derived `sessions(root_agent_id PK)`,
-- migrates `schedules` to `root_agent_id`, upgrades `agent_commits` to the exact 34-type schema
-- and self-contained `KodexAgentSettings(environmentId, runner)`, and preserves `sessions.manually_renamed`.
--
-- Usage:
--   psql -X --dbname=<verified-target> -v target_schema=<backend-pg-schema> -f unify-agent-and-acp.sql
--
-- Stop all old writers (backend, schedules) before running. Runs inside a single transaction.
\set ON_ERROR_STOP on
\set VERBOSITY terse
\if :{?target_schema}
\else
DO $$ BEGIN RAISE EXCEPTION 'Pass -v target_schema=<backend-pg-schema> to psql'; END $$;
\endif

BEGIN;
SET LOCAL lock_timeout = '5s';
SELECT EXISTS (SELECT FROM pg_namespace WHERE nspname::text = :'target_schema') AS valid_target \gset
\if :valid_target
SET LOCAL search_path TO :"target_schema", pg_temp;
SELECT COALESCE(current_schema()::text = :'target_schema', FALSE) AS valid_target \gset
\endif
\if :valid_target
\else
DO $$ BEGIN RAISE EXCEPTION 'target_schema must name an existing, accessible schema'; END $$;
\endif

-- Precondition check: must be post-sessions-manually-renamed schema and not yet migrated.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_class WHERE oid = to_regclass('sessions') AND relkind = 'r')
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = to_regclass('acp_session_runtime') AND relkind = 'r')
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = to_regclass('acp_session_commits') AND relkind = 'r')
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = to_regclass('acp_sessions') AND relkind = 'v')
       OR NOT EXISTS (
           SELECT 1 FROM pg_attribute
           WHERE attrelid = to_regclass('sessions') AND attname = 'manually_renamed' AND NOT attisdropped
       )
       OR NOT EXISTS (
           SELECT 1 FROM pg_attribute
           WHERE attrelid = to_regclass('sessions') AND attname = 'kind' AND NOT attisdropped
       ) THEN
        RAISE EXCEPTION 'Unified agent/ACP migration: expected post-manually_renamed unified sessions schema';
    END IF;
END $$;

LOCK TABLE
    agents,
    agent_commits,
    sessions,
    schedules,
    acp_client_configs,
    acp_session_runtime,
    acp_session_commits,
    agent_await_deadlines
IN ACCESS EXCLUSIVE MODE;

-- Drop old commit type check so migrated 34-type commits can be written before re-applying the new CHECK.
ALTER TABLE agent_commits DROP CONSTRAINT IF EXISTS agent_commits_type_check;

-- Helper to safely parse JSON TEXT containing NUL (\u0000) or lone UTF-16 surrogates into JSONB
-- without disturbing backslash parity in surrounding JSON strings.
CREATE OR REPLACE FUNCTION pg_temp.safe_jsonb(raw TEXT) RETURNS JSONB
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    cleaned TEXT;
BEGIN
    RETURN raw::JSONB;
EXCEPTION WHEN untranslatable_character OR invalid_text_representation THEN
    cleaned := replace(raw, '\u0000', '\uFFFD');
    BEGIN
        RETURN cleaned::JSONB;
    EXCEPTION WHEN untranslatable_character OR invalid_text_representation THEN
        RETURN regexp_replace(cleaned, '\\u[dD][89aAbBcCdDeEfF][0-9a-fA-F]{2}', '\uFFFD', 'g')::JSONB;
    END;
END;
$$;

-- Step 1: Allocate new root agents for every ACP session and record mapping.
CREATE TEMP TABLE acp_to_agent_map (
    acp_session_id INTEGER PRIMARY KEY,
    old_session_id BIGINT NOT NULL UNIQUE,
    new_agent_id INTEGER NOT NULL UNIQUE,
    environment_id TEXT NOT NULL,
    client_config_id TEXT NOT NULL,
    name TEXT,
    cwd TEXT NOT NULL,
    archived BOOLEAN NOT NULL,
    manually_renamed BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ,
    external_session_id TEXT,
    last_config_json TEXT,
    last_usage_json TEXT
) ON COMMIT DROP;

DO $$
DECLARE
    rec RECORD;
    allocated_id INTEGER;
BEGIN
    FOR rec IN
        SELECT
            s.session_id AS old_session_id,
            s.acp_session_id,
            c.environment_id,
            s.client_config_id,
            s.name,
            COALESCE(s.cwd, '.') AS cwd,
            s.archived,
            s.manually_renamed,
            s.created_at,
            s.updated_at,
            r.external_session_id,
            r.last_config_json,
            r.last_usage_json
        FROM sessions s
        JOIN acp_client_configs c ON c.config_id = s.client_config_id
        LEFT JOIN acp_session_runtime r ON r.acp_session_id = s.acp_session_id
        WHERE s.kind = 'acp'
        ORDER BY s.acp_session_id ASC
    LOOP
        allocated_id := nextval(pg_get_serial_sequence('agents', 'agent_id'))::INTEGER;
        INSERT INTO agents (agent_id, root_agent_id, parent_agent_id, completed, cache_nonce)
        VALUES (allocated_id, allocated_id, NULL, FALSE, 1);

        INSERT INTO acp_to_agent_map (
            acp_session_id, old_session_id, new_agent_id, environment_id, client_config_id,
            name, cwd, archived, manually_renamed, created_at, updated_at,
            external_session_id, last_config_json, last_usage_json
        ) VALUES (
            rec.acp_session_id, rec.old_session_id, allocated_id, rec.environment_id, rec.client_config_id,
            rec.name, rec.cwd, rec.archived, rec.manually_renamed, rec.created_at, rec.updated_at,
            rec.external_session_id, rec.last_config_json, rec.last_usage_json
        );
    END LOOP;
END $$;

-- Capture built-in session rows before reshaping `sessions` (preserving `manually_renamed` and `archived`).
CREATE TEMP TABLE builtin_sessions_backup ON COMMIT DROP AS
SELECT
    session_id AS old_session_id,
    root_agent_id,
    environment_id,
    name,
    cwd,
    archived,
    created_at,
    updated_at,
    manually_renamed
FROM sessions
WHERE kind = 'built_in';

-- Step 2: Backfill schedules.root_agent_id and reshape `sessions` into pure-derived table (root_agent_id PK).
ALTER TABLE schedules ADD COLUMN root_agent_id INTEGER;

UPDATE schedules sc
SET root_agent_id = COALESCE(b.root_agent_id, m.new_agent_id)
FROM (
    SELECT old_session_id, root_agent_id FROM builtin_sessions_backup
    UNION ALL
    SELECT old_session_id, new_agent_id FROM acp_to_agent_map
) mapped
LEFT JOIN builtin_sessions_backup b ON b.old_session_id = mapped.old_session_id
LEFT JOIN acp_to_agent_map m ON m.old_session_id = mapped.old_session_id
WHERE sc.session_id = mapped.old_session_id;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM schedules WHERE root_agent_id IS NULL) THEN
        RAISE EXCEPTION 'Unified agent/ACP migration: orphan schedule rows could not be mapped to root_agent_id';
    END IF;
END $$;

ALTER TABLE schedules DROP CONSTRAINT IF EXISTS schedules_session_id_fkey;
DROP INDEX IF EXISTS idx_schedules_session_id;
ALTER TABLE schedules DROP COLUMN session_id;
ALTER TABLE schedules ALTER COLUMN root_agent_id SET NOT NULL;

DROP VIEW IF EXISTS session_catalog_view;
DROP VIEW IF EXISTS acp_sessions;
DO $$
DECLARE
    fk RECORD;
BEGIN
    FOR fk IN
        SELECT conrelid::regclass AS tbl, conname
        FROM pg_constraint
        WHERE contype = 'f' AND confrelid = to_regclass('sessions')
    LOOP
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', fk.tbl, fk.conname);
    END LOOP;
END $$;
DROP TABLE sessions;

CREATE TABLE sessions (
    root_agent_id INTEGER PRIMARY KEY,
    environment_id TEXT NOT NULL,
    runner_kind TEXT NOT NULL CHECK (runner_kind IN ('responses', 'acp')),
    client_config_id TEXT,
    name TEXT,
    cwd TEXT,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ,
    manually_renamed BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT sessions_root_agent_fk
        FOREIGN KEY (root_agent_id, root_agent_id) REFERENCES agents(agent_id, root_agent_id) ON DELETE CASCADE,
    CONSTRAINT sessions_runner_client_check CHECK (
        (runner_kind = 'responses' AND client_config_id IS NULL)
        OR (runner_kind = 'acp' AND client_config_id IS NOT NULL)
    )
);

CREATE INDEX idx_sessions_env_cwd_updated ON sessions(environment_id, cwd, updated_at DESC NULLS LAST, root_agent_id DESC);
CREATE INDEX idx_sessions_client_config ON sessions(client_config_id) WHERE client_config_id IS NOT NULL;
CREATE INDEX idx_sessions_archived_updated ON sessions(archived, updated_at DESC NULLS LAST, root_agent_id DESC);

INSERT INTO sessions (
    root_agent_id, environment_id, runner_kind, client_config_id,
    name, cwd, archived, created_at, updated_at, manually_renamed
)
SELECT
    root_agent_id, environment_id, 'responses', NULL,
    name, cwd, archived, created_at, updated_at, manually_renamed
FROM builtin_sessions_backup
UNION ALL
SELECT
    new_agent_id, environment_id, 'acp', client_config_id,
    name, cwd, archived, created_at, updated_at, manually_renamed
FROM acp_to_agent_map;

ALTER TABLE schedules
    ADD CONSTRAINT schedules_root_agent_id_fkey
    FOREIGN KEY (root_agent_id) REFERENCES sessions(root_agent_id) ON DELETE CASCADE;
CREATE INDEX idx_schedules_root_agent_id ON schedules(root_agent_id, trigger_at ASC NULLS LAST, schedule_id ASC);

-- Step 3, 4, 5: Migrate ACP sessions' commits into agent_commits with synthesized commit_index = 0.
DO $$
DECLARE
    m RECORD;
    c RECORD;
    next_idx INTEGER;
    last_was_final BOOLEAN;
    cfg_overrides JSONB;
    settings_json JSONB;
    payload JSONB;
    next_type TEXT;
    next_payload JSONB;
    ask_entries JSONB;
    usage_json JSONB;
    usage_used BIGINT;
    usage_size BIGINT;
    commit_ts TIMESTAMPTZ;
    has_following_work BOOLEAN;
    plan_steps JSONB;
BEGIN
    FOR m IN SELECT * FROM acp_to_agent_map ORDER BY acp_session_id ASC LOOP
        -- Parse configOverrides map safely from last_config_json (may be array of options or object map)
        cfg_overrides := '{}'::JSONB;
        IF m.last_config_json IS NOT NULL AND btrim(m.last_config_json) <> '' THEN
            BEGIN
                IF jsonb_typeof(pg_temp.safe_jsonb(m.last_config_json)) = 'array' THEN
                    SELECT COALESCE(jsonb_object_agg(elem->>'id', elem->>'currentValue'), '{}'::JSONB)
                    INTO cfg_overrides
                    FROM jsonb_array_elements(pg_temp.safe_jsonb(m.last_config_json)) AS elem
                    WHERE elem ? 'id' AND elem ? 'currentValue';
                ELSIF jsonb_typeof(pg_temp.safe_jsonb(m.last_config_json)) = 'object' THEN
                    cfg_overrides := pg_temp.safe_jsonb(m.last_config_json);
                END IF;
            EXCEPTION WHEN OTHERS THEN
                cfg_overrides := '{}'::JSONB;
            END;
        END IF;

        commit_ts := COALESCE(m.created_at, now());
        settings_json := jsonb_build_object(
            'environmentId', m.environment_id,
            'cwd', m.cwd,
            'name', COALESCE(m.name, ''),
            'runner', jsonb_strip_nulls(jsonb_build_object(
                'type', 'acp',
                'clientConfigId', m.client_config_id,
                'configOverrides', cfg_overrides,
                'externalSessionId', m.external_session_id
            )),
            'threadId', 'acp-migrated-' || m.acp_session_id::TEXT,
            'turnId', 'acp-migrated-turn-' || m.acp_session_id::TEXT,
            'windowNumber', 0,
            'firstWindowId', 'acp-migrated-win-' || m.acp_session_id::TEXT,
            'windowId', 'acp-migrated-win-' || m.acp_session_id::TEXT
        );

        INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
        VALUES
            (m.new_agent_id, 0, 'settings_snapshot', commit_ts, settings_json::TEXT),
            (m.new_agent_id, 0, 'llm_request_meta_initialization', commit_ts, '{"type":"llm_request_meta_initialization","total_tokens":0}');

        next_idx := 1;
        last_was_final := FALSE;

        FOR c IN
            SELECT commit_index, type, payload_json, created_at
            FROM acp_session_commits
            WHERE acp_session_id = m.acp_session_id
            ORDER BY commit_index ASC
        LOOP
            payload := pg_temp.safe_jsonb(c.payload_json);
            next_type := NULL;
            next_payload := NULL;

            IF c.type = 'user_message' THEN
                IF payload ? 'answer_ask_id' THEN
                    next_type := 'event_ask_user';
                    next_payload := jsonb_build_object(
                        'type', 'event_ask_user',
                        'ask_id', COALESCE((payload->>'answer_ask_id')::INTEGER, 1),
                        'arguments', COALESCE(payload->'arguments', jsonb_build_object('questions', '[]'::JSONB)),
                        'response', COALESCE(payload->'response', jsonb_build_object('answers', '{}'::JSONB))
                    );
                ELSE
                    next_type := 'user_message';
                    next_payload := jsonb_build_object(
                        'type', 'user_message',
                        'content', jsonb_build_array(
                            jsonb_build_object('type', 'input_text', 'text', COALESCE(payload->>'text', payload->>'content', ''))
                        )
                    );
                END IF;
                last_was_final := FALSE;

            ELSIF c.type = 'assistant_message' THEN
                -- Distinguish commentary vs final: if another work/assistant commit follows before next user/turn boundary, treat as commentary.
                SELECT EXISTS (
                    SELECT 1 FROM acp_session_commits later
                    WHERE later.acp_session_id = m.acp_session_id
                      AND later.commit_index > c.commit_index
                      AND later.commit_index < COALESCE((
                          SELECT MIN(bnd.commit_index) FROM acp_session_commits bnd
                          WHERE bnd.acp_session_id = m.acp_session_id
                            AND bnd.commit_index > c.commit_index
                            AND bnd.type IN ('user_message', 'turn_finished', 'stopped', 'error')
                      ), 2147483647)
                      AND later.type IN ('tool_call', 'reasoning', 'assistant_message', 'plan')
                ) INTO has_following_work;

                IF has_following_work THEN
                    next_type := 'assistant_message_commentary';
                    next_payload := jsonb_build_object(
                        'type', 'assistant_message',
                        'content', jsonb_build_array(
                            jsonb_build_object('type', 'output_text', 'text', COALESCE(payload->>'text', payload->>'content', ''))
                        ),
                        'phase', 'commentary'
                    );
                    last_was_final := FALSE;
                ELSE
                    next_type := 'assistant_message_final';
                    next_payload := jsonb_build_object(
                        'type', 'assistant_message',
                        'content', jsonb_build_array(
                            jsonb_build_object('type', 'output_text', 'text', COALESCE(payload->>'text', payload->>'content', ''))
                        ),
                        'phase', 'final_answer'
                    );
                    last_was_final := TRUE;
                END IF;

            ELSIF c.type = 'turn_finished' THEN
                IF last_was_final AND COALESCE(payload->>'stop_reason', payload->>'stopReason', 'end_turn') = 'end_turn' THEN
                    -- Drop redundant turn_finished(end_turn) immediately following assistant_message_final.
                    last_was_final := FALSE;
                    CONTINUE;
                END IF;
                next_type := 'turn_aborted';
                next_payload := jsonb_strip_nulls(jsonb_build_object(
                    'type', 'turn_aborted',
                    'reason', 'non_message_stop',
                    'raw_stop_reason', COALESCE(payload->>'stop_reason', payload->>'stopReason', 'stopped')
                ));
                last_was_final := FALSE;

            ELSIF c.type = 'stopped' THEN
                next_type := 'turn_aborted';
                next_payload := jsonb_strip_nulls(jsonb_build_object(
                    'type', 'turn_aborted',
                    'reason', 'cancelled',
                    'message', payload->>'reason'
                ));
                last_was_final := FALSE;

            ELSIF c.type = 'error' THEN
                next_type := 'turn_aborted';
                next_payload := jsonb_strip_nulls(jsonb_build_object(
                    'type', 'turn_aborted',
                    'reason', CASE WHEN COALESCE((payload->>'interrupted')::BOOLEAN, FALSE) THEN 'interrupted' ELSE 'failed' END,
                    'message', COALESCE(payload->>'message', 'ACP turn error')
                ));
                last_was_final := FALSE;

            ELSIF c.type = 'reasoning' THEN
                next_type := 'reasoning';
                next_payload := jsonb_build_object(
                    'type', 'reasoning',
                    'item', jsonb_build_object(
                        'type', 'reasoning',
                        'summary', '[]'::JSONB,
                        'content', jsonb_build_array(
                            jsonb_build_object('type', 'reasoning_text', 'text', COALESCE(payload->>'text', ''))
                        )
                    )
                );
                last_was_final := FALSE;

            ELSIF c.type = 'tool_call' THEN
                next_type := 'acp_tool_call';
                next_payload := jsonb_strip_nulls(jsonb_build_object(
                    'type', 'acp_tool_call',
                    'tool_call_id', COALESCE(payload->>'tool_call_id', payload->>'toolCallId', 'acp-' || c.commit_index::TEXT),
                    'title', COALESCE(payload->>'title', 'External tool'),
                    'kind', payload->>'kind',
                    'status', COALESCE(payload->>'status', 'completed'),
                    'summary', COALESCE(payload->>'summary', payload->'rawInput'->>'toolSummary', payload->'raw_input'->>'toolSummary'),
                    'raw_input', COALESCE(payload->'raw_input', payload->'rawInput'),
                    'raw_output', COALESCE(payload->'raw_output', payload->'rawOutput')
                ));
                last_was_final := FALSE;

            ELSIF c.type = 'plan' THEN
                SELECT COALESCE(jsonb_agg(
                    jsonb_build_object(
                        'step', COALESCE(entry->>'content', entry->>'step', ''),
                        'status', CASE COALESCE(entry->>'status', 'pending')
                            WHEN 'completed' THEN 'completed'
                            WHEN 'in_progress' THEN 'in_progress'
                            ELSE 'pending'
                        END
                    )
                ), '[]'::JSONB)
                INTO plan_steps
                FROM jsonb_array_elements(COALESCE(payload->'entries', payload->'plan', '[]'::JSONB)) AS entry;

                next_type := 'acp_plan_update';
                next_payload := jsonb_build_object(
                    'type', 'acp_plan_update',
                    'arguments', jsonb_build_object('plan', plan_steps)
                );
                last_was_final := FALSE;

            ELSIF c.type = 'ask_user_snapshot' THEN
                -- Step 4: Convert AcpAskLedger object {"entries":[...]} -> bare AskUserSnapshot JSON array.
                SELECT COALESCE(jsonb_agg(
                    jsonb_strip_nulls(jsonb_build_object(
                        'ask_id', COALESCE((e->>'askId')::INTEGER, (e->>'ask_id')::INTEGER, 1),
                        'questions', jsonb_build_object(
                            'questions', COALESCE((
                                SELECT jsonb_agg(jsonb_build_object(
                                    'id', COALESCE(q->>'id', 'q'),
                                    'header', COALESCE(q->>'header', ''),
                                    'question', COALESCE(q->>'question', ''),
                                    'isOther', COALESCE((q->>'isOther')::BOOLEAN, FALSE),
                                    'isSecret', COALESCE((q->>'isSecret')::BOOLEAN, FALSE),
                                    'isMultiSelect', COALESCE((q->>'isMultiSelect')::BOOLEAN, FALSE),
                                    'options', q->'options'
                                ))
                                FROM jsonb_array_elements(COALESCE(e->'questions'->'questions', '[]'::JSONB)) AS q
                            ), '[]'::JSONB)
                        ),
                        'answer', CASE WHEN e->'answer' IS NOT NULL AND jsonb_typeof(e->'answer') = 'object' THEN
                            jsonb_build_object(
                                'response', COALESCE(e->'answer'->'response', jsonb_build_object('answers', COALESCE(e->'answer'->'answers', '{}'::JSONB))),
                                'answered_at', COALESCE(e->'answer'->>'answered_at', e->'answer'->>'answeredAt', to_char(c.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))
                            )
                        ELSE NULL END,
                        'created_at', COALESCE(e->>'created_at', e->>'createdAt', to_char(c.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')),
                        'delivery_mode', CASE WHEN COALESCE(e->>'source', '') = 'kodex_ask' THEN 'synchronous_cli' ELSE 'steer_turn' END
                    ))
                ), '[]'::JSONB)
                INTO ask_entries
                FROM jsonb_array_elements(
                    CASE
                        WHEN jsonb_typeof(payload) = 'array' THEN payload
                        WHEN jsonb_typeof(payload->'entries') = 'array' THEN payload->'entries'
                        ELSE '[]'::JSONB
                    END
                ) AS e;

                next_type := 'ask_user_snapshot';
                next_payload := ask_entries;
                last_was_final := FALSE;
            END IF;

            IF next_type IS NOT NULL THEN
                INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
                VALUES (m.new_agent_id, next_idx, next_type, c.created_at, next_payload::TEXT);
                next_idx := next_idx + 1;
            END IF;
        END LOOP;

        -- Trailing last_usage_json -> llm_request_meta_usage (normalizing size <= 0 to NULL).
        IF m.last_usage_json IS NOT NULL AND btrim(m.last_usage_json) <> '' THEN
            BEGIN
                usage_json := pg_temp.safe_jsonb(m.last_usage_json);
                usage_used := GREATEST(COALESCE((usage_json->>'used')::BIGINT, 0), 0);
                usage_size := COALESCE((usage_json->>'size')::BIGINT, 0);
                INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
                VALUES (
                    m.new_agent_id,
                    next_idx,
                    'llm_request_meta_usage',
                    COALESCE(m.updated_at, commit_ts),
                    jsonb_strip_nulls(jsonb_build_object(
                        'type', 'llm_request_meta_usage',
                        'total_tokens', usage_used,
                        'context_window_tokens', CASE WHEN usage_size > 0 THEN usage_size ELSE NULL END
                    ))::TEXT
                );
            EXCEPTION WHEN OTHERS THEN
                NULL;
            END;
        END IF;
    END LOOP;
END $$;

-- Step 6: Migrate event_acp_session_stopped rows and rewrite embedded acp_session_stopped in tool_await_event & unstable_snapshot.
UPDATE agent_commits ac
SET
    type = 'agent_message',
    payload_json = jsonb_build_object(
        'type', 'agent_message',
        'content', jsonb_build_array(
            jsonb_build_object(
                'type', 'input_text',
                'text',
                'Agent #' || COALESCE(
                    (SELECT m.new_agent_id::TEXT FROM acp_to_agent_map m WHERE m.acp_session_id = (pg_temp.safe_jsonb(ac.payload_json)->>'acp_session_id')::INTEGER),
                    (pg_temp.safe_jsonb(ac.payload_json)->>'acp_session_id')
                )
                    || ' stopped turn ' || COALESCE(pg_temp.safe_jsonb(ac.payload_json)->>'turn_id', '')
                    || ': ' || COALESCE(pg_temp.safe_jsonb(ac.payload_json)->>'stop_reason', 'stopped')
                    || COALESCE(E'\n' || NULLIF(pg_temp.safe_jsonb(ac.payload_json)->>'summary', ''), '')
            )
        )
    )::TEXT
WHERE ac.type = 'event_acp_session_stopped';

DO $$
DECLARE
    rec RECORD;
    doc JSONB;
    new_events JSONB;
    new_triggered JSONB;
BEGIN
    -- Rewrite tool_await_event rows containing acp_session_stopped
    FOR rec IN
        SELECT agent_id, commit_index, payload_json
        FROM agent_commits
        WHERE type = 'tool_await_event' AND payload_json LIKE '%acp_session_stopped%'
    LOOP
        doc := pg_temp.safe_jsonb(rec.payload_json);
        SELECT COALESCE(jsonb_agg(
            CASE
                WHEN ev->>'type' = 'acp_session_stopped' THEN
                    jsonb_build_object(
                        'type', 'agent_stopped',
                        'agent_id', COALESCE((SELECT m.new_agent_id FROM acp_to_agent_map m WHERE m.acp_session_id = (ev->>'acp_session_id')::INTEGER), (ev->>'acp_session_id')::INTEGER)
                    )
                ELSE ev
            END
        ), '[]'::JSONB)
        INTO new_events
        FROM jsonb_array_elements(COALESCE(doc->'arguments'->'events', '[]'::JSONB)) AS ev;

        doc := jsonb_set(doc, '{arguments,events}', new_events, TRUE);

        IF doc->'result'->>'type' = 'output' AND jsonb_typeof(doc->'result'->'value'->'triggered') = 'array' THEN
            SELECT COALESCE(jsonb_agg(
                CASE
                    WHEN tr->>'type' = 'acp_session_stopped' THEN
                        jsonb_build_object(
                            'type', 'agent_stopped',
                            'agent_id', COALESCE((SELECT m.new_agent_id FROM acp_to_agent_map m WHERE m.acp_session_id = (tr->>'acp_session_id')::INTEGER), (tr->>'acp_session_id')::INTEGER),
                            'cache_nonce', 1
                        )
                    ELSE tr
                END
            ), '[]'::JSONB)
            INTO new_triggered
            FROM jsonb_array_elements(doc->'result'->'value'->'triggered') AS tr;
            doc := jsonb_set(doc, '{result,value,triggered}', new_triggered, TRUE);
        END IF;

        UPDATE agent_commits
        SET payload_json = doc::TEXT
        WHERE agent_id = rec.agent_id AND commit_index = rec.commit_index AND type = 'tool_await_event';
    END LOOP;
END $$;

-- Step 7: Classify & migrate ALL tool_json / tool_text / tool_custom across all agent_ids.
DO $$
DECLARE
    rec RECORD;
    doc JSONB;
    tool_name TEXT;
    tool_ns TEXT;
    target_obj JSONB;
    res_obj JSONB;
    new_type TEXT;
    new_payload JSONB;
    err_code TEXT;
    err_msg TEXT;
BEGIN
    FOR rec IN
        SELECT agent_id, commit_index, type, payload_json
        FROM agent_commits
        WHERE type IN ('tool_json', 'tool_text', 'tool_custom')
    LOOP
        doc := pg_temp.safe_jsonb(rec.payload_json);
        tool_name := COALESCE(doc->>'name', '');
        tool_ns := NULLIF(COALESCE(doc->>'namespace', ''), '');

        IF tool_name = 'set_cwd' AND tool_ns IS NULL THEN
            -- Unnamespaced set_cwd -> tool_set_cwd (StableSetCwd)
            target_obj := NULL;
            IF jsonb_typeof(doc->'arguments') = 'object' THEN
                IF jsonb_typeof(doc->'arguments'->'target') = 'object' THEN
                    target_obj := doc->'arguments'->'target';
                ELSIF (doc->'arguments'->>'environment_id') IS NOT NULL AND (doc->'arguments'->>'path') IS NOT NULL THEN
                    target_obj := jsonb_build_object(
                        'environment_id', btrim(doc->'arguments'->>'environment_id'),
                        'path', doc->'arguments'->>'path'
                    );
                END IF;
            END IF;

            IF rec.type = 'tool_json' AND jsonb_typeof(doc->'result') = 'object' THEN
                res_obj := doc->'result';
                err_code := res_obj->>'error_code';
                err_msg := res_obj->>'error';
                IF COALESCE((doc->>'success')::BOOLEAN, FALSE) THEN
                    new_payload := jsonb_strip_nulls(jsonb_build_object(
                        'type', 'set_cwd_tool_event',
                        'call_id', doc->>'call_id',
                        'item_id', doc->>'item_id',
                        'target', target_obj,
                        'result', jsonb_strip_nulls(jsonb_build_object(
                            'type', 'success',
                            'previous', COALESCE(res_obj->'previous_workspace',
                                CASE WHEN (res_obj->>'previous_environment_id') IS NOT NULL AND (res_obj->>'previous_cwd') IS NOT NULL
                                    THEN jsonb_build_object('environment_id', res_obj->>'previous_environment_id', 'path', res_obj->>'previous_cwd')
                                    ELSE NULL END),
                            'updated', COALESCE(res_obj->'workspace',
                                CASE WHEN (res_obj->>'environment_id') IS NOT NULL AND (res_obj->>'cwd') IS NOT NULL
                                    THEN jsonb_build_object('environment_id', res_obj->>'environment_id', 'path', res_obj->>'cwd')
                                    ELSE NULL END)
                        )),
                        'legacy', NOT (res_obj ? 'workspace' OR err_code IS NOT NULL)
                    ));
                ELSE
                    new_payload := jsonb_strip_nulls(jsonb_build_object(
                        'type', 'set_cwd_tool_event',
                        'call_id', doc->>'call_id',
                        'item_id', doc->>'item_id',
                        'target', target_obj,
                        'result', jsonb_strip_nulls(jsonb_build_object(
                            'type', 'failure',
                            'failure', err_code,
                            'message', COALESCE(err_msg, 'Working directory change failed.')
                        )),
                        'legacy', err_code IS NULL
                    ));
                END IF;
            ELSE
                new_payload := jsonb_strip_nulls(jsonb_build_object(
                    'type', 'set_cwd_tool_event',
                    'call_id', doc->>'call_id',
                    'item_id', doc->>'item_id',
                    'target', target_obj,
                    'result', jsonb_build_object(
                        'type', 'failure',
                        'message', COALESCE(doc->>'result', 'Working directory change failed.')
                    ),
                    'legacy', TRUE
                ));
            END IF;
            new_type := 'tool_set_cwd';

        ELSIF tool_name = 'update_plan' AND tool_ns IS NULL AND rec.type = 'tool_text' THEN
            -- Failed update_plan -> plan_update(Failure)
            new_type := 'plan_update';
            new_payload := jsonb_strip_nulls(jsonb_build_object(
                'type', 'plan_update',
                'call_id', doc->>'call_id',
                'item_id', doc->>'item_id',
                'arguments', CASE WHEN jsonb_typeof(doc->'arguments') = 'object' AND doc->'arguments' ? 'plan'
                    THEN doc->'arguments'
                    ELSE jsonb_build_object('plan', '[]'::JSONB) END,
                'result', jsonb_build_object('type', 'failure', 'message', COALESCE(doc->>'result', 'Plan update failed.'))
            ));

        ELSIF tool_name = 'apply_patch' AND tool_ns IS NULL THEN
            -- Misused apply_patch -> tool_invalid_call
            new_type := 'tool_invalid_call';
            new_payload := jsonb_strip_nulls(jsonb_build_object(
                'type', 'invalid_tool_call',
                'call_id', doc->>'call_id',
                'item_id', doc->>'item_id',
                'invocation', CASE WHEN rec.type = 'tool_custom'
                    THEN jsonb_build_object('type', 'custom', 'name', 'apply_patch', 'input', COALESCE(doc->>'input', ''))
                    ELSE jsonb_build_object('type', 'function', 'name', 'apply_patch', 'arguments', COALESCE((doc->'arguments')::TEXT, '{}'))
                END,
                'message', COALESCE(doc->>'result', doc->'result'->>'text', 'Invalid apply_patch invocation.')
            ));

        ELSE
            -- Everything else -> read-only fallback_json_tool
            new_type := 'fallback_json_tool';
            new_payload := jsonb_strip_nulls(jsonb_build_object(
                'type', 'fallback_json_tool',
                'call_id', doc->>'call_id',
                'item_id', doc->>'item_id',
                'name', tool_name,
                'namespace', tool_ns,
                'arguments', CASE WHEN rec.type = 'tool_custom'
                    THEN jsonb_build_object('input', COALESCE(doc->>'input', ''))
                    ELSE COALESCE(doc->'arguments', '{}'::JSONB)
                END,
                'result', COALESCE(doc->'result', '""'::JSONB),
                'success', doc->'success'
            ));
        END IF;

        UPDATE agent_commits
        SET type = new_type, payload_json = new_payload::TEXT
        WHERE agent_id = rec.agent_id AND commit_index = rec.commit_index AND type = rec.type;
    END LOOP;
END $$;

-- Step 8a: Rewrite built-in settings_snapshot rows to self-contained (environmentId + runner: Responses).
DO $$
DECLARE
    rec RECORD;
    doc JSONB;
    runner_obj JSONB;
    new_doc JSONB;
BEGIN
    FOR rec IN
        SELECT ac.agent_id, ac.commit_index, ac.payload_json, s.environment_id
        FROM agent_commits ac
        JOIN agents a ON a.agent_id = ac.agent_id
        JOIN sessions s ON s.root_agent_id = a.root_agent_id
        WHERE ac.type = 'settings_snapshot'
          AND NOT (pg_temp.safe_jsonb(ac.payload_json) ? 'runner')
    LOOP
        doc := pg_temp.safe_jsonb(rec.payload_json);
        runner_obj := jsonb_strip_nulls(jsonb_build_object(
            'type', 'responses',
            'providerId', doc->'providerId',
            'model', COALESCE(doc->'model', to_jsonb('gpt-5.6-sol'::TEXT)),
            'reasoning', doc->'reasoning',
            'serviceTier', doc->'serviceTier',
            'turnState', doc->'turnState',
            'previousResponseId', doc->'previousResponseId',
            'toolChoice', doc->'toolChoice',
            'parallelToolCalls', doc->'parallelToolCalls',
            'include', doc->'include',
            'text', doc->'text',
            'promptCacheKey', doc->'promptCacheKey',
            'installationId', doc->'installationId',
            'sessionId', doc->'sessionId'
        ));
        new_doc := (doc
            - 'model' - 'reasoning' - 'serviceTier' - 'turnState' - 'previousResponseId'
            - 'toolChoice' - 'parallelToolCalls' - 'include' - 'text' - 'promptCacheKey'
            - 'installationId' - 'sessionId' - 'providerId' - 'threadName')
            || jsonb_build_object(
                'environmentId', COALESCE(NULLIF(doc->>'environmentId', ''), rec.environment_id),
                'runner', runner_obj
            );
        UPDATE agent_commits
        SET payload_json = new_doc::TEXT
        WHERE agent_id = rec.agent_id AND commit_index = rec.commit_index AND type = 'settings_snapshot';
    END LOOP;
END $$;

-- Step 8b: Rewrite llm_request_meta_legacy -> llm_request_meta_usage.
UPDATE agent_commits
SET
    type = 'llm_request_meta_usage',
    payload_json = (
        (pg_temp.safe_jsonb(payload_json) - 'type') || jsonb_build_object('type', 'llm_request_meta_usage')
    )::TEXT
WHERE type = 'llm_request_meta_legacy';

-- Step 8c: Rewrite historical unstable_snapshot entries (function/custom -> set_cwd/invalid_tool_call, await_event cleanup).
DO $$
DECLARE
    rec RECORD;
    arr JSONB;
    rebuilt JSONB;
BEGIN
    FOR rec IN
        SELECT agent_id, commit_index, payload_json
        FROM agent_commits
        WHERE type = 'unstable_snapshot'
          AND (
              payload_json LIKE '%"type":"function"%'
              OR payload_json LIKE '%"type":"custom"%'
              OR payload_json LIKE '%acp_targets%'
              OR payload_json LIKE '%acp_session_stopped%'
          )
    LOOP
        arr := pg_temp.safe_jsonb(rec.payload_json);
        IF jsonb_typeof(arr) <> 'array' THEN
            CONTINUE;
        END IF;

        SELECT COALESCE(jsonb_agg(
            CASE
                WHEN elem->>'type' = 'function' AND elem->>'name' = 'set_cwd' AND NULLIF(COALESCE(elem->>'namespace', ''), '') IS NULL THEN
                    jsonb_strip_nulls(jsonb_build_object(
                        'type', 'set_cwd',
                        'call_id', elem->>'call_id',
                        'item_id', elem->>'item_id',
                        'raw_cwd', COALESCE(elem->'arguments'->>'cwd', '')
                    ))
                WHEN elem->>'type' = 'function' THEN
                    jsonb_strip_nulls(jsonb_build_object(
                        'type', 'invalid_tool_call',
                        'call_id', elem->>'call_id',
                        'item_id', elem->>'item_id',
                        'invocation', jsonb_strip_nulls(jsonb_build_object(
                            'type', 'function',
                            'name', COALESCE(elem->>'name', 'unknown'),
                            'namespace', elem->>'namespace',
                            'arguments', COALESCE((elem->'arguments')::TEXT, '{}')
                        )),
                        'message', 'Retired legacy pending function tool call.'
                    ))
                WHEN elem->>'type' = 'custom' THEN
                    jsonb_strip_nulls(jsonb_build_object(
                        'type', 'invalid_tool_call',
                        'call_id', elem->>'call_id',
                        'item_id', elem->>'item_id',
                        'invocation', jsonb_strip_nulls(jsonb_build_object(
                            'type', 'custom',
                            'name', COALESCE(elem->>'name', 'unknown'),
                            'namespace', elem->>'namespace',
                            'input', COALESCE(elem->>'input', '')
                        )),
                        'message', 'Retired legacy pending custom tool call.'
                    ))
                WHEN elem->>'type' = 'await_event' THEN
                    jsonb_set(
                        elem - 'acp_targets',
                        '{arguments,events}',
                        COALESCE((
                            SELECT jsonb_agg(
                                CASE
                                    WHEN ev->>'type' = 'acp_session_stopped' THEN
                                        jsonb_build_object(
                                            'type', 'agent_stopped',
                                            'agent_id', COALESCE((SELECT m.new_agent_id FROM acp_to_agent_map m WHERE m.acp_session_id = (ev->>'acp_session_id')::INTEGER), (ev->>'acp_session_id')::INTEGER)
                                        )
                                    ELSE ev
                                END
                            )
                            FROM jsonb_array_elements(COALESCE(elem->'arguments'->'events', '[]'::JSONB)) AS ev
                        ), '[]'::JSONB),
                        TRUE
                    )
                ELSE elem
            END
        ), '[]'::JSONB)
        INTO rebuilt
        FROM jsonb_array_elements(arr) AS elem;

        UPDATE agent_commits
        SET payload_json = rebuilt::TEXT
        WHERE agent_id = rec.agent_id AND commit_index = rec.commit_index AND type = 'unstable_snapshot';
    END LOOP;
END $$;

-- Step 9: Re-apply strict 34-type CHECK, drop retired ACP tables/sequence, recreate read-only view, update grants.
ALTER TABLE agent_commits ADD CONSTRAINT agent_commits_type_check CHECK (type IN (
    'user_message', 'assistant_message_commentary', 'assistant_message_final',
    'developer_message', 'agent_message',
    'event_ask_user', 'event_schedule', 'event_terminal_exited',
    'event_subagent_created', 'event_subagent_completed',
    'tool_command_execution', 'tool_await_event', 'tool_patch', 'tool_read_media',
    'tool_set_cwd', 'fallback_json_tool', 'acp_tool_call', 'tool_invalid_call',
    'tool_server_search', 'tool_hosted_web_search', 'tool_hosted_image_generation',
    'reasoning', 'plan_update', 'acp_plan_update',
    'compaction_replay', 'summary_compaction', 'turn_aborted',
    'llm_request_meta_usage', 'llm_request_meta_initialization',
    'llm_request_meta_compaction', 'llm_request_meta_response',
    'settings_snapshot', 'unstable_snapshot', 'ask_user_snapshot'
));

DROP TABLE acp_session_commits;
DROP TABLE acp_session_runtime;
DROP SEQUENCE IF EXISTS acp_session_id_seq;

CREATE VIEW session_catalog_view AS
SELECT root_agent_id, environment_id, runner_kind, client_config_id, name, cwd, archived, created_at, updated_at
FROM sessions OFFSET 0;

REVOKE ALL PRIVILEGES ON TABLE sessions, schedules, agent_await_deadlines FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'kodex_sql_ro') THEN
        EXECUTE format(
            'GRANT SELECT ON TABLE %I.agents, %I.agent_commits, %I.session_catalog_view, %I.acp_client_configs TO kodex_sql_ro',
            current_schema(), current_schema(), current_schema(), current_schema()
        );
    END IF;
END $$;

COMMIT;
