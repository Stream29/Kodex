@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ResilientRpcStateTest {
    @Test fun permanentRejectionsStopWithoutEnteringBackoffOrExpiringAuthentication() = runTest {
        for (code in listOf(BusinessErrorCode.FORBIDDEN, BusinessErrorCode.UPGRADE_REQUIRED, BusinessErrorCode.INTERNAL)) {
            var attempts = 0
            val stopped = mutableListOf<BusinessErrorCode?>()
            val stream = resilientRpcFlow<Int>("test", {
                flow {
                    attempts++
                    throw BusinessCallException(BusinessCallFailure.Reported(BusinessError(code, "request")))
                }
            }, RpcReconnectNotifications(onAuthExpired = { error("Not an authentication rejection") }),
                onInterrupted = { failure, retry -> if (!retry) stopped += failure.businessErrorCode },
            )
            backgroundScope.launch { stream.collect {} }
            advanceTimeBy(60_000)
            assertEquals(1, attempts)
            assertEquals(listOf<BusinessErrorCode?>(code), stopped)
        }
    }

    @Test fun busyBackoffResetsOnHealthyDataAndStopsOnValidatedAuthRejection() = runTest {
        val auth = MutableStateFlow<String?>(null)
        val attempts = mutableListOf<Long>()
        val received = mutableListOf<Int>()
        val errors = mutableListOf<BusinessErrorCode?>()
        var recovered = 0
        val flow = resilientRpcFlow("test", {
            flow {
                attempts += currentTime
                if (attempts.size == 3) emit(42)
                val code = if (attempts.size == 4) BusinessErrorCode.UNAUTHENTICATED else BusinessErrorCode.BUSY
                throw BusinessCallException(BusinessCallFailure.Reported(BusinessError(code, "request-${attempts.size}")))
            }
        }, RpcReconnectNotifications(
            authenticationExpired = auth,
            onAuthExpired = { auth.value = it.message },
            onFailure = { _, error -> errors += error.businessErrorCode },
            onRecovered = { recovered++ },
        ), jitter = { 1.0 })
        backgroundScope.launch { flow.collect { received += it } }
        runCurrent()
        advanceTimeBy(120_000)
        assertEquals(listOf(0L, 2_000L, 6_000L, 8_000L), attempts)
        assertEquals(listOf(42), received)
        assertEquals(List<BusinessErrorCode?>(3) { BusinessErrorCode.BUSY }, errors)
        assertEquals(1, recovered)
        assertTrue(auth.value.orEmpty().contains("401 UNAUTHENTICATED"))
    }
}
