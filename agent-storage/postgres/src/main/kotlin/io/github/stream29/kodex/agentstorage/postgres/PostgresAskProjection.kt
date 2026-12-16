package io.github.stream29.kodex.agentstorage.postgres

/** SQL fragments use trusted aliases/expressions, never request input. */
public fun pendingAskSql(agent: String, through: String = "2147483647"): String = """
    EXISTS (
        SELECT 1 FROM (
            SELECT c.payload_json FROM agent_commits c
            WHERE c.agent_id = $agent AND c.type = 'ask_user_snapshot' AND c.commit_index <= ($through)
            ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
        ) latest
        CROSS JOIN LATERAL jsonb_array_elements(latest.payload_json::jsonb) AS ask(entry)
        WHERE NULLIF(ask.entry->'answer', 'null'::jsonb) IS NULL
          AND NULLIF(ask.entry->'cancelled', 'null'::jsonb) IS NULL
    )
""".trimIndent()
