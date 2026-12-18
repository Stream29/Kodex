package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach

internal class RpcSchedulesCatalog(
    private val global: GlobalBusiness,
    private val notifications: RpcReconnectNotifications,
) : SchedulesCatalogPort {
    override fun getSchedulesFlow(onLoadError: (Throwable) -> Unit) = flow {
        var loaded = false
        emitAll(resilientRpcFlow(
            "Schedules",
            getFlow = { global.getSchedulesFlow().onEach { loaded = true } },
            notifications = notifications,
            route = GlobalBusinessRoutes.getSchedulesFlow,
            onInterrupted = { failure, willRetry -> if (!loaded || !willRetry) onLoadError(failure) },
            onSustained = onLoadError,
            onStopped = onLoadError,
        ).buffer(0))
    }

    override suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ) {
        global.updateSchedule(scheduleId, trigger, description, message, enabled)
    }

    override suspend fun deleteSchedule(scheduleId: Long) {
        global.deleteSchedule(scheduleId)
    }
}
