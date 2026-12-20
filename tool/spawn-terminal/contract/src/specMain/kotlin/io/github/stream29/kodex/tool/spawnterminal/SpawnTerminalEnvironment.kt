package io.github.stream29.kodex.tool.spawnterminal

/** Environment variable injected into `spawn_terminal` subprocesses carrying the owning Agent ID. */
public const val KodexAgentIdEnvironmentVariable: String = "KODEX_AGENT_ID"

/** Identifies the live runtime that launched a shell; not a backend login credential. */
public const val KodexInvocationIdEnvironmentVariable: String = "KODEX_INVOCATION_ID"
