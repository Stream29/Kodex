package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription

internal class RpcSchedulesCatalog(
    private val global: GlobalBusiness,
    private val changes: SharedFlow<Long>,
) : SchedulesCatalogPort {
    override fun getSchedulesFlow(onLoadError: (Throwable) -> Unit) = changes
        .onSubscription { if (changes.replayCache.isEmpty()) emit(0L) }
        .conflate()
        .mapNotNull {
            try {
                global.listAllSchedules()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onLoadError(failure)
                null
            }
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
