package io.github.stream29.kodex.agentcontext.prefix.render

/** Runtime-independent Kodex CLI guidance for built-in Agents and managed ACP sessions. */
public expect fun renderSharedKodexCliInstructions(): String

/** Static persistent-execution guidance shared by built-in Agents and managed ACP sessions. */
public expect fun renderSharedPersistentInstructions(): String
