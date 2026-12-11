package io.github.stream29.kodex.agentstate.tool

import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.plan.PlanTools
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools

private val StaticToolSpecs: List<ToolSpec> = listOf(
    UnifiedExecTools.spawnTerminalSpec,
    ApplyPatchTools.spec,
    ReadMediaTools.spec,
    PlanTools.spec,
    AwaitEventTools.spec,
)

/**
 * Built-in direct tools for Responses. The provider composes these with tools configured for
 * the request; this list is independent of both durable AgentState and the active turn.
 */
public fun visibleToolSpecs(): List<ToolSpec> = StaticToolSpecs
