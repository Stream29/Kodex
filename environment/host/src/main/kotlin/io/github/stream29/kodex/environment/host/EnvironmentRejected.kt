package io.github.stream29.kodex.environment.host

public sealed class EnvironmentRejected(message: String, cause: Throwable? = null) : Exception(message, cause) {
    public class InvalidId(cause: Throwable) : EnvironmentRejected("Invalid environment ID.", cause)
    public class Offline : EnvironmentRejected("Environment is offline.")
    public class Value(
        public val result: RemoteExecutionResult.Failure,
        public val sideEffecting: Boolean,
    ) : EnvironmentRejected(result.agentFacingMessage)

    public class ConditionalWrite(public val result: RemoteExecutionResult.Failure) :
        EnvironmentRejected(result.agentFacingMessage)
}
