package io.github.stream29.kodex.agentsession.inmemory

/** Fixture metadata for ACP sessions, which are not stored by the built-in session repository. */
public data class InMemoryAcpScheduleSession(
    public val title: String,
    public val cwd: String,
    public val environmentId: String,
)
