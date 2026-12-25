package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireLoginAllowed
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import kotlinx.coroutines.withContext

internal fun CloudAuthFacade.installCloudPasswordRoutes() {
    endpoint(AuthRoutes.loginPassword) { input ->
        val password = input.password.toCharArray()
        var sessionId: String? = null
        try {
            withContext(database.ioDispatcher) {
                auth.loginPassword(ip, input.userId.value, password, config.sessionTtlSeconds) { sessionId = it }
            }.requireLoginAllowed()
        } finally {
            password.fill('\u0000')
        }
        finishLogin(checkNotNull(sessionId))
    }
    endpoint(AuthRoutes.loginCliPassword) { input ->
        val target = DeviceTokenTarget.parse(input.role, input.label, input.environmentId)
            ?: rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
        if (target.role == TokenRole.FrontendClient && input.scope == ResourceScope.Tenant) {
            rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
        }
        val password = input.password.toCharArray()
        var issued: IssuedDeviceToken? = null
        try {
            withContext(database.ioDispatcher) {
                auth.loginDevice(ip, input.userId.value, password, target, input.scope) { issued = it }
            }.requireLoginAllowed()
        } finally {
            password.fill('\u0000')
        }
        checkNotNull(issued)
    }
}
