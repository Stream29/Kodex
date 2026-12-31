package io.github.stream29.kodex.agentcontext.prefix.contract

/** Approved fixed `<tool_cli_instructions>` template shared by prefix renderers and context inspection. */
public expect val KodexCliInstructions: String

/** Approved fixed `<built_in_session_runtime_instructions>` template shared by built-in rendering and inspection. */
public expect val BuiltInInstructions: String

/** Approved fixed `<acp_session_runtime_instructions>` template shared by ACP rendering and inspection. */
public expect val AcpInstructions: String
