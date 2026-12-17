package io.github.stream29.kodex.rpc.server

/** The backend lifetime no longer admits work. The gate alone cannot describe a caller's earlier effects. */
public class BackendStopping private constructor(
    public val operationNotStarted: Boolean,
    cause: BackendStopping?,
) : IllegalStateException("Backend is stopping.", cause) {
    public constructor() : this(false, null)

    internal fun beforeOperation(): BackendStopping = BackendStopping(true, this)
}
