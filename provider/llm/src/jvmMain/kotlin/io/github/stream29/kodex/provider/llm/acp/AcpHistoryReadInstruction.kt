package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock

internal fun renderAcpHistoryReadInstruction(
    agentId: AgentId,
    upperBoundIndex: Long,
    expectedRevertClock: RevertClock,
): String {
    require(upperBoundIndex >= 0) { "History upper bound must be non-negative: $upperBoundIndex" }
    return """
        SQL v3 uses 18 commit_type families and JSONB payloads. This is a new ACP session for an existing Kodex agent. Before continuing, read its persisted
        timeline through commit_index <= $upperBoundIndex (generation ${expectedRevertClock.value}) to recover prior decisions, completed work, and unresolved tasks:

        ```sh
        kodex agent sql --query "SELECT c.commit_index, c.part_index, c.commit_type, c.payload->>'type' AS leaf,
               octet_length(c.payload::text) AS payload_bytes, left(c.payload::text, 240) AS preview
        FROM agent_commits c JOIN agents a USING (agent_id)
        WHERE c.agent_id = ${agentId.value} AND a.revert_clock = ${expectedRevertClock.value}
          AND c.commit_index <= $upperBoundIndex
          AND (c.commit_index, c.part_index) > (0, -1)
          AND c.commit_type IN ('IndexEvent.Steer', 'IndexEvent.NoSteer', 'AssistantMessage.Commentary',
              'AssistantMessage.Final', 'CompactionPoint', 'Work.CompletedTool', 'Work.Event', 'Work.Unknown')
        ORDER BY c.commit_index, c.part_index LIMIT 30;"
        ```

        To read the next page, replace `(0, -1)` with the last returned `(commit_index, part_index)`
        and check `truncated` before treating a short page as the end. If a page is empty, recheck
        `agents.revert_clock = ${expectedRevertClock.value}` and stop if the generation changed.
        For full details (such as a patch diff or long output), query `agent_commits` with the same
        `agent_id`, `a.revert_clock = ${expectedRevertClock.value}`, `c.commit_index <= $upperBoundIndex`,
        and the exact `(c.commit_index, c.part_index)`: read `payload::text` directly for small values,
        or slice large values starting at offset 1 with `substr(payload::text, offset, len)` to avoid
        `VALUE_TOO_LARGE` and `maxResultBytes`. Use `kodex agent sql --schema` for the schema.
        Continue from the recorded state in the conversation's language without rerunning completed work.
    """.trimIndent()
}
