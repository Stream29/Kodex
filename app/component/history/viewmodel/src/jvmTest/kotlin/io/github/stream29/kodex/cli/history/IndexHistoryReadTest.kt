@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val indexHistoryReadTest by testSuite {
    test("multi-page projection matches structural reads in both directions across sealed groups") {
        val storage = historyStorage()
        for (index in 1..2_100) {
            if (index % 3 == 0) {
                val position = index / 3
                if (position == 1 || position % 7 == 0) storage.commit(historyUser("$position"))
                else storage.commit(historyWork(index))
            } else {
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.fromEpochSeconds(0))
            }
        }
        val expected = storage.readBackward(2_101, size = 1)
        assertEquals(expected, storage.readBackward(2_101, HistoryPaging.PageSize))
        assertEquals(expected, storage.readForward(HistoryPaging.PageSize))
    }
}

private suspend fun KodexAgentStorage.readBackward(from: Long, size: Int): List<UnitRow> {
    val items = mutableListOf<UnitRow>()
    var before = from
    while (true) {
        val page = olderWindow(before, size)
        items += page.items
        val next = page.older.cursorOrNull ?: return items
        assertTrue(next < before)
        before = next
    }
}

private suspend fun KodexAgentStorage.readForward(size: Int): List<UnitRow> {
    val items = mutableListOf<UnitRow>()
    var after = 0L
    while (true) {
        val page = newerWindow(after, size)
        items.addAll(0, page.items)
        val next = page.newer.cursorOrNull ?: return items
        assertTrue(next > after)
        after = next
    }
}

private fun historyStorage(): HistoryTestStorage =
    HistoryTestStorage(
        KodexAgentSettings(
            cwd = AgentCwd("env-test", "."),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
        ),
    )

private fun historyUser(text: String): StableUserMessage =
    StableUserMessage(listOf(ContentItem.InputText(text)))

private fun historyWork(index: Int): StableFallbackJsonTool =
    StableFallbackJsonTool(
        callId = "call-$index",
        name = "tool-$index",
        arguments = JsonObject(emptyMap()),
        result = JsonPrimitive("done"),
        success = true,
    )
