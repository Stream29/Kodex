package io.github.stream29.kodex.rpc.server

/** A rejection from the actual runtime admission boundary, not from an HTTP preflight. */
public class AgentTurnBusy(message: String) : IllegalStateException(message)
public class AgentHistoryBoundaryInvalid(message: String) : IllegalArgumentException(message)
public class AgentWorkingDirectoryInvalid(message: String) : IllegalArgumentException(message)
public class AgentStdinSessionMissing : IllegalArgumentException("Shell session is no longer registered.")
public class AgentAskDisabled(message: String) : IllegalStateException(message)
public class AgentProviderUnavailable(message: String) : IllegalStateException(message)
public class AgentProviderFailed(message: String) : IllegalStateException(message)
public class AgentImageInputUnsupported(message: String) : IllegalArgumentException(message)

/** At least one pending call was completed and committed before a later completion failed. */
public class AgentPendingClearPartiallyCommitted(cause: Exception) : IllegalStateException(cause.message, cause)
