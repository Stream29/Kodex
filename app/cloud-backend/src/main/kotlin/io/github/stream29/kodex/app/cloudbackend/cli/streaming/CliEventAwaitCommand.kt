package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventWaitFrame
import io.github.stream29.kodex.app.cloudbackend.AwaitEventsCoordinator
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCommandRegistry
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOption
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.decodeStrictJson
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlin.time.Clock

internal fun CliCommandRegistry.registerCliEventAwaitCommand(
    coordinator: AwaitEventsCoordinator,
    draining: Deferred<Unit>,
    clock: Clock = Clock.System,
) {
    group("event", summary = "Wait for events across terminals, Agents, and user questions.")
    streaming(
        "event", "await",
        summary = "Wait until any listed event is satisfied or the optional timeout expires.",
        options = listOf(
            CliOption("--json", "JSON", "Inline JSON object with a nonempty events array."),
            CliOption("--stdin", description = "Read the same JSON object from standard input."),
        ),
        epilog = """
            Event fields:
              terminal_exited: terminal_id (opaque base64url string)
              agent_stopped: agent_id, optional expected_cache_nonce
              ask_user_answered: agent_id, ask_id
              timeout: duration_ms (positive integer)
            Use JSON integers for numeric fields.
            List each terminal_id, each agent_id for agent_stopped, and each (agent_id, ask_id) pair at most once.
            Specify at most one timeout.
            Omit timeout to wait indefinitely.
        """.trimIndent(),
    ) { args ->
        args.operands(0)
        val rawPayload = args.textInput("--json", required = true)!!
        val request = decodeStrictJson(AwaitEventsRequest.serializer(), rawPayload, "Invalid event await JSON.")
        val frames = coordinator.openSegment(request, draining) { remaining ->
            val next = if (remaining == null) rawPayload else Json.encodeToString(
                AwaitEventsRequest.serializer(),
                request.copy(events = request.events.map {
                    if (it is CliAwaitEventInput.Timeout) it.copy(durationMillis = remaining.coerceAtLeast(1L)) else it
                }),
            )
            Json.encodeToJsonElement(CliStreamFrame.Reconnect.serializer(),
                CliStreamFrame.Reconnect(listOf("event", "await", "--json", next), remaining))
        }
        CliResult.Stream(flow {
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
}
