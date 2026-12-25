package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.shell.ShellRejected
import io.github.stream29.kodex.shell.ShellRejectionReason

public fun ShellRejected.toBusinessRejected(): BusinessRejected {
    val code = when (reason) {
        ShellRejectionReason.InvalidRequest -> BusinessErrorCode.INVALID_REQUEST
        ShellRejectionReason.NotRegistered -> BusinessErrorCode.SHELL_NOT_REGISTERED
        ShellRejectionReason.EnvironmentMissingOrRevoked -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY
        ShellRejectionReason.CatalogDecodeFailed -> BusinessErrorCode.INTERNAL
    }
    return BusinessRejected(code, BusinessEffect.NotApplied, message = message, cause = cause)
}
