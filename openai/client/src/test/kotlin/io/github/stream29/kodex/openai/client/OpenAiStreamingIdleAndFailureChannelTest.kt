@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

val openAiStreamingIdleAndFailureChannelTest by testSuite {
    test("200s progress intervals outlive all total timeouts, and a silent terminal tail is retired") {
        runTest {
            val events = flow {
                repeat(6) {
                    delay(200_000)
                    emit(ObservedResponseEvent(ResponsesStreamEvent.InProgress(Response("r"))))
                }
                emit(ObservedResponseEvent(ResponsesStreamEvent.Completed(Response("r"))))
                awaitCancellation()
            }.withSseIdleTimeout(DefaultSseIdleTimeoutMillis, clock = testScheduler.timeSource).toList()
            assertEquals(1_200_000L, testScheduler.currentTime)
            assertEquals(7, events.size)
            assertIs<ResponsesStreamEvent.Completed>(events.last().event)
        }
    }

    test("control frames do not renew silence and downstream work consumes none of it") {
        runTest {
            val stream = flow {
                delay(200_000)
                emit(ObservedResponseEvent(ResponsesStreamEvent.Created(Response("r"))))
                delay(100_000)
                emit(ObservedResponseEvent(ResponsesStreamEvent.Metadata()))
                delay(100_000)
                emit(ObservedResponseEvent(ResponsesStreamEvent.Other(JsonPrimitive("keep-alive"))))
                awaitCancellation()
            }
            assertFailsWith<OpenAiSseIdleTimeoutException> {
                stream.withSseIdleTimeout(DefaultSseIdleTimeoutMillis, clock = testScheduler.timeSource).collect {
                    if (it.event is ResponsesStreamEvent.Other) delay(300_000)
                }
            }
            assertEquals(740_000L, testScheduler.currentTime)
        }
    }
}
