package io.github.stream29.kodex.utils.rpcexception

import kotlinx.serialization.Serializable

/** The exact AgentId has no persisted target. */
@Serializable
public class AgentNotFound : RemoteException()

/** The exact AgentId needs a live owner, or the captured owner has retired. */
@Serializable
public class AgentNotActive : RemoteException()

/** A completed child does not accept new explicit submit or resume operations. */
@Serializable
public class AgentCompleted : RemoteException()

/** Completion was stored, but submitting the parent notification failed. */
@Serializable
public class SubagentCompletionNoticeFailed : RemoteException()

/** Deletion was rejected without stopping the Session's running children. */
@Serializable
public class SessionHasRunningSubagents : RemoteException()

/** Archiving was rejected because the Session still has active schedules. */
@Serializable
public class SessionHasSchedules : RemoteException()
