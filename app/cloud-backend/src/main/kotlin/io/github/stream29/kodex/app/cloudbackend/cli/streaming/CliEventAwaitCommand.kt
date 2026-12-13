package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventWaitFrame
import io.github.stream29.kodex.app.cloudbackend.AwaitEventsCoordinator
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.decodeStrictJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.requireJsonObject
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock

internal fun CliHandlers.registerCliEventAwaitCommand(
    coordinator: AwaitEventsCoordinator,
    draining: Deferred<Unit>,
    clock: Clock = Clock.System,
) {
    suspend fun open(payload: JsonObject): CliResult.Stream {
        val request = decodeStrictJson(AwaitEventsRequest.serializer(), payload, "Invalid event await JSON.")
        val frames = coordinator.openSegment(request, draining) { remaining ->
            val next = if (remaining == null) payload else Json.encodeToJsonElement(
                AwaitEventsRequest.serializer(),
                request.copy(events = request.events.map {
                    if (it is CliAwaitEventInput.Timeout) it.copy(durationMillis = remaining.coerceAtLeast(1L)) else it
                }),
            ).jsonObject
            Json.encodeToJsonElement(CliStreamFrame.Reconnect.serializer(),
                CliStreamFrame.Reconnect(CliResumeCursor.EventAwait(next), remaining))
        }
        return CliResult.Stream(flow {
            suspend fun result(value: AwaitEventsResult) {
                emit(CliStreamFrame.Stdout(CliJson.encodeToString(AwaitEventsResult.serializer(), value) + "\n"))
                emit(CliStreamFrame.Exit(0))
            }
            try {
                frames.collect { frame ->
                    when (frame) {
                        EventWaitFrame.KeepAlive -> emit(null)
                        is EventWaitFrame.Result -> result(frame.value)
                        is EventWaitFrame.Reconnect -> {
                            val reconnect = Json.decodeFromJsonElement(CliStreamFrame.Reconnect.serializer(), frame.payload)
                            if (reconnect.remainingMs == 0L) result(AwaitEventsResult(emptyList(), timedOut = true, clock.now()))
                            else emit(reconnect)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val code = (failure as? BusinessRejected)?.code ?: BusinessErrorCode.INTERNAL
                emit(CliStreamFrame.Stderr("${code.name}\n"))
                emit(CliStreamFrame.Exit(1))
            }
        })
    }
    command(CliCommandId.EventAwait) { args -> open(requireJsonObject(args)) }
    resumeEvent = { cursor -> open(cursor.request) }
}
