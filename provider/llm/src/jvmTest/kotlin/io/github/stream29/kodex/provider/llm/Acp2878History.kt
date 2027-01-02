package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.Patch

/** Synthetic PG33 shape. No native Responses receipt and no real tool execution. */
internal suspend fun InMemoryKodexAgentStorage.appendAcp2878History() {
    appendTestCommits(
        CompactionPoint(
            retainedItems = emptyList(),
            artifact = null,
            active = listOf(testUserMessage("legacy")),
            windowState = CompactionWindowState(v = 1),
        ),
    )
    val payload = "old ".repeat(256)
    repeat(512) { i ->
        appendTestCommits(testUserMessage("task-$i"))
        appendTestCommits(
            StableSpawnTerminal(
                "spawn-$i",
                arguments = SpawnTerminalArguments(cmd = "pwd", name = "inspect", timeout = 1),
                result = StableSpawnTerminalResult.Failure("stopped"),
            ),
            StableAcpToolCall("acp-$i", "inspect", "read", summary = payload),
            StablePatch(
                "patch-$i",
                diff = Patch("*** Begin Patch\n*** Add File: a\n+x\n*** End Patch", listOf(AddFileHunk("a", "x\n"))),
                result = StablePatchToolExecutionResult.Failure("not applied"),
            ),
        )
        appendTestCommits(
            testAssistantMessage("answer-$i"),
            LlmRequestMeta.Response(
                elapsedNanoseconds = 1L,
                outputTokens = 1L,
                timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn,
            ),
            Completed.Success,
        )
    }
    val archive = CommitType.LogOther.decodePayloadJson(
        """{"type":"Log.Other.SwitchEvidence","evidence":{"v":1}}""",
    )
    appendTestCommits(archive, testUserMessage("continue"))
}
