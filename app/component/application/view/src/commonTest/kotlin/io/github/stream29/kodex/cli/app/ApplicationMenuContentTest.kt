package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.openai.ContentItem
import kotlin.test.*
import kotlin.time.Duration

val applicationMenuContentTest by testSuite {
    test("only ready entirely textual user messages round trip without trimming") {
        fun ready(content: List<ContentItem>) = MessageHistoryItemState.Ready(StableUserMessage(content), Duration.ZERO)
        assertEquals("  第一行\n\n第二行  ", ready(listOf(ContentItem.InputText("  第一行\n"), ContentItem.OutputText("\n第二行  "))).revertAndEditText())
        assertEquals("", ready(emptyList()).revertAndEditText())
        assertNull(ready(listOf(ContentItem.InputText("text"), ContentItem.InputImage("https://example.invalid/image"))).revertAndEditText())
        assertNull(MessageHistoryItemState.Ready(StableAssistantMessage(listOf(ContentItem.OutputText("text"))), Duration.ZERO).revertAndEditText())
        assertNull(
            MessageHistoryItemState.Failed(
                io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("History unavailable")),
            ).revertAndEditText(),
        )
        assertNull(null.revertAndEditText())
    }
}
