package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.agentschedule.contract.ScheduleRejection
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.environment.host.EnvironmentRejected
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.provider.catalog.ProviderRejection
import io.github.stream29.kodex.shell.ShellRejected
import io.github.stream29.kodex.terminal.TerminalRejected

public fun Throwable.normalizeRejection(): Throwable = if (this is Exception) normalizeRejection() else this

/** Resolve the requested write scope before lookup; never infer ownership from a client-supplied ID. */
public fun UserContext.requireWriteOwner(scope: ResourceScope?): ResourceOwner = when (scope) {
    null, ResourceScope.User -> ResourceOwner.User(userId, tenantId)
    ResourceScope.Tenant -> ResourceOwner.Tenant(tenantId).takeIf { it.canWriteBy(this) }
        ?: rejectBusiness(BusinessErrorCode.FORBIDDEN_SCOPE)
}

// Legacy IllegalArgumentException markers require the entry point's disclosure policy.
public fun Exception.normalizeRejection(): Exception {
    val translated = when (this) {
        is AuthRejected -> toBusinessRejected()
        is EnvironmentRejected -> toBusinessRejected()
        is ProviderRejection -> if (globalMarker) return this else toBusinessRejected()
        is ShellRejected -> toBusinessRejected()
        is TerminalRejected -> toBusinessRejected()
        is AgentOperationRejected -> toBusinessRejected()
        is ScheduleRejection -> toBusinessRejected()
        else -> return this
    }
    if (translated.cause !== this) suppressedExceptions.forEach(translated::addSuppressed)
    return translated
}
