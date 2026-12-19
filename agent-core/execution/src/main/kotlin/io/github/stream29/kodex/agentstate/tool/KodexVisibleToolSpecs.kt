package io.github.stream29.kodex.agentstate.tool

import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalTools

private val StaticToolSpecs: List<ToolSpec> = listOf(
    SpawnTerminalTools.spec,
    ApplyPatchTools.spec,
    ReadMediaTools.spec,
    AwaitEventTools.spec,
)

/**
 * Responses and Gemini have dedicated terminal and await paths. Advertise file tools
 * only when their handlers are installed.
 */
public fun visibleToolSpecs(handlers: List<ToolSpec> = StaticToolSpecs): List<ToolSpec> =
    StaticToolSpecs.filter { it == SpawnTerminalTools.spec || it == AwaitEventTools.spec || it in handlers }
