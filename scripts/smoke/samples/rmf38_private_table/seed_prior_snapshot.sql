-- U3 synthetic prior-state SQL snapshot aligned 100% with real PG33 DDL
-- (`kodex-fresh-core-tables.sql` & `kodex-fresh-cloud-tables.sql`):
-- - Uses `users` (NOT `cloud_users`), `cloud_providers`, `cloud_environments`, `agents`, `agent_commits`.
-- - Satisfies every PG33 CHECK constraint (`Root.Active`, `catalog_frontier='completed_success'`,
--   `provider_config` `responses`/`codex`, `IndexEvent.Steer`, `AssistantMessage.Final`, `Completed.Success`).
-- Placeholders substituted strictly by `migration_smoke.py` before running via `psql -X -qAt -v ON_ERROR_STOP=1`.

DO $$
DECLARE
    v_t1_tenant text;
    v_t1_user text;
    v_t2_tenant text;
    v_t2_user text;
    v_prov1 text := 'prov-prior-t1-__RUN_ID_SHORT__';
    v_prov2 text := 'prov-prior-t2-__RUN_ID_SHORT__';
    v_env1 text := 'env-prior-t1-__RUN_ID_SHORT__';
    v_env2 text := 'env-prior-t2-__RUN_ID_SHORT__';
    v_agent1 int;
    v_agent2 int;
BEGIN
    SELECT tenant_id, user_id INTO v_t1_tenant, v_t1_user
      FROM users
     WHERE username = '__TENANT1_USER__'
     LIMIT 1;
    SELECT tenant_id, user_id INTO v_t2_tenant, v_t2_user
      FROM users
     WHERE username = '__TENANT2_USER__'
     LIMIT 1;

    IF v_t1_tenant IS NULL OR v_t2_tenant IS NULL THEN
        RAISE EXCEPTION 'seed_prior_snapshot: expected both synthetic tenant owners in users table';
    END IF;

    INSERT INTO cloud_providers (
        id, label, protocol, capabilities_json, compaction_strategy_json,
        base_url, api_key, health, created_at, updated_at,
        owner_kind, tenant_id, user_id
    ) VALUES
        (
            v_prov1, 'prior-stub-t1-__RUN_ID_SHORT__', 'codex_api', '["llm"]', '{"type":"local_summary"}',
            '__STUB_BASE_URL__', '__STUB_API_KEY__', 'active', now(), now(),
            'user', v_t1_tenant, v_t1_user
        ),
        (
            v_prov2, 'prior-stub-t2-__RUN_ID_SHORT__', 'codex_api', '["llm"]', '{"type":"local_summary"}',
            '__STUB_BASE_URL__', '__STUB_API_KEY__', 'active', now(), now(),
            'user', v_t2_tenant, v_t2_user
        );

    INSERT INTO cloud_environments (
        environment_id, display_name, os_platform, hostname,
        auto_detected_shells_json, created_at, next_connection_generation,
        owner_kind, tenant_id, user_id
    ) VALUES
        (
            v_env1, 'prior-old-env-t1-__RUN_ID_SHORT__', 'linux', 'prior-smoke-host',
            '[]', now(), 1, 'user', v_t1_tenant, v_t1_user
        ),
        (
            v_env2, 'prior-old-env-t2-__RUN_ID_SHORT__', 'linux', 'prior-smoke-host',
            '[]', now(), 1, 'user', v_t2_tenant, v_t2_user
        );

    INSERT INTO agents (
        parent_agent_id, session_type, name, tenant_id, owner_user_id,
        created_at, updated_at, archived_at,
        revert_clock, ask_clock, terminal_session_clock, terminal_auth_floor,
        turn_clock, turn_open, cwd_environment, cwd_path,
        provider_config, catalog_frontier
    ) VALUES (
        NULL, 'Root.Active', 'prior-snapshot-t1-__T1_CONTRAST__', v_t1_tenant, v_t1_user,
        now(), now(), NULL,
        0, 0, 0, 0,
        1, FALSE, v_env1, '/prior/old/cwd/t1',
        jsonb_build_object(
            'type', 'responses',
            'family', 'codex',
            'providerId', v_prov1,
            'model', 'smoke-model-a',
            'effort', 'medium'
        ),
        'completed_success'
    ) RETURNING agent_id INTO v_agent1;

    INSERT INTO agent_commits (agent_id, commit_index, part_index, commit_type, created_at, payload)
    VALUES
        (
            v_agent1, 1, 0, 'Snapshot.LlmSettings', now(),
            jsonb_build_object(
                'type', 'Snapshot.LlmSettings',
                'cwd', jsonb_build_object('environmentId', v_env1, 'path', '/prior/old/cwd/t1'),
                'runner', jsonb_build_object(
                    'type', 'responses',
                    'providerConfig', jsonb_build_object(
                        'providerId', v_prov1,
                        'model', 'smoke-model-a',
                        'reasoningEffort', 'medium'
                    )
                )
            )
        ),
        (
            v_agent1, 2, 0, 'IndexEvent.Steer', now(),
            jsonb_build_object(
                'type', 'IndexEvent.Steer.UserMessage',
                'content', jsonb_build_array(jsonb_build_object('type', 'input_text', 'text', 'prior user prompt __PRIOR_MARKER__'))
            )
        ),
        (
            v_agent1, 3, 0, 'AssistantMessage.Final', now(),
            jsonb_build_object(
                'type', 'AssistantMessage.Final',
                'content', jsonb_build_array(jsonb_build_object('type', 'output_text', 'text', 'prior assistant reply __PRIOR_MARKER__'))
            )
        ),
        (
            v_agent1, 4, 0, 'Completed.Success', now(),
            jsonb_build_object('type', 'Completed.Success')
        );

    INSERT INTO agents (
        parent_agent_id, session_type, name, tenant_id, owner_user_id,
        created_at, updated_at, archived_at,
        revert_clock, ask_clock, terminal_session_clock, terminal_auth_floor,
        turn_clock, turn_open, cwd_environment, cwd_path,
        provider_config, catalog_frontier
    ) VALUES (
        NULL, 'Root.Active', 'prior-snapshot-t2-__T2_CONTRAST__', v_t2_tenant, v_t2_user,
        now(), now(), NULL,
        0, 0, 0, 0,
        1, FALSE, v_env2, '/prior/old/cwd/t2',
        jsonb_build_object(
            'type', 'responses',
            'family', 'codex',
            'providerId', v_prov2,
            'model', 'smoke-model-a',
            'effort', 'medium'
        ),
        'completed_success'
    ) RETURNING agent_id INTO v_agent2;

    INSERT INTO agent_commits (agent_id, commit_index, part_index, commit_type, created_at, payload)
    VALUES
        (
            v_agent2, 1, 0, 'Snapshot.LlmSettings', now(),
            jsonb_build_object(
                'type', 'Snapshot.LlmSettings',
                'cwd', jsonb_build_object('environmentId', v_env2, 'path', '/prior/old/cwd/t2'),
                'runner', jsonb_build_object(
                    'type', 'responses',
                    'providerConfig', jsonb_build_object(
                        'providerId', v_prov2,
                        'model', 'smoke-model-a',
                        'reasoningEffort', 'medium'
                    )
                )
            )
        ),
        (
            v_agent2, 2, 0, 'IndexEvent.Steer', now(),
            jsonb_build_object(
                'type', 'IndexEvent.Steer.UserMessage',
                'content', jsonb_build_array(jsonb_build_object('type', 'input_text', 'text', 'tenant2 contrast row __T2_CONTRAST__'))
            )
        ),
        (
            v_agent2, 3, 0, 'Completed.Success', now(),
            jsonb_build_object('type', 'Completed.Success')
        );
END $$;

SELECT 'seed_prior_snapshot_ok';
