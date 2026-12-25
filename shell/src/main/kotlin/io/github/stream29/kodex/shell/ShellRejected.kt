package io.github.stream29.kodex.shell

public enum class ShellRejectionReason { InvalidRequest, NotRegistered, EnvironmentMissingOrRevoked, CatalogDecodeFailed }

public class ShellRejected(
    public val reason: ShellRejectionReason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
