package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val eventWaitSegmentTest by testSuite {
    test("a completed wait emits its result without constructing a reconnect payload") {
        val frames = eventWaitSegment(timeoutAt = null, shutdown = null, reconnectPayload = { error("Not reconnecting") }) {
            "resolved"
        }.toList()
        assertEquals(listOf(EventWaitFrame.Result("resolved")), frames)
    }

    test("heartbeat and shutdown use a route-defined reconnect payload and cancel the local wait") {
        runTest {
            val shutdown = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val now = Instant.parse("2026-12-11T00:00:00Z")
            val frames = mutableListOf<EventWaitFrame<Nothing>>()
            val collecting = async {
                eventWaitSegment(
                    timeoutAt = now + 10.seconds,
                    shutdown = shutdown,
                    clock = object : Clock {
                        override fun now(): Instant = now
                    },
                    heartbeat = 1.seconds,
                    reconnectPayload = { remaining ->
                        buildJsonObject {
                            put("askId", "ask-14")
                            put("remainingMs", remaining?.let(::JsonPrimitive) ?: JsonNull)
                        }
                    },
                ) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }.collect {
                    frames += it
                    if (it == EventWaitFrame.KeepAlive) shutdown.complete(Unit)
                }
            }
            collecting.await()
            cancelled.await()
            assertEquals(2, frames.size)
            assertEquals(": keepalive\n\n", assertIs<EventWaitFrame.KeepAlive>(frames.first()).toSse())
            assertEquals(
                "event: reconnect\ndata: {\"askId\":\"ask-14\",\"remainingMs\":10000}\n\n",
                assertIs<EventWaitFrame.Reconnect>(frames.last()).toSse(),
            )
        }
    }
}
