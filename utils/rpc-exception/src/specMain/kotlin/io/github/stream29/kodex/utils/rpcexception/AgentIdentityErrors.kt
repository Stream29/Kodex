package io.github.stream29.kodex.utils.rpcexception

/** The exact AgentId has no persisted target. */
public class AgentNotFound(cause: Throwable? = null) : Exception("Agent not found.", cause)

/** The exact AgentId needs a live owner, or the captured owner has retired. */
public class AgentNotActive : Exception("Agent is not active.")

/** Completion was stored, but submitting the parent notification failed. */
public class SubagentCompletionNoticeFailed : Exception("Could not notify the parent of subagent completion.")

/** Deletion was rejected without stopping the Session's running children. */
public class SessionHasRunningSubagents : Exception("Session has running subagents.")

/** Archiving was rejected because the Session still has active schedules. */
public class SessionHasSchedules : Exception("Session has active schedules.")
