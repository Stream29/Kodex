package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EnvironmentEditTest {
    @Test
    fun textFormatRoundTripsOriginalUtf8() {
        for ((raw, editable, lineEnding) in listOf(
            Triple("", "", LineEnding.LF),
            Triple("\uFEFF", "", LineEnding.LF),
            Triple("中文\n☕", "中文\n☕", LineEnding.LF),
            Triple("\uFEFF# 原稿\r\n下一行\r\n", "# 原稿\n下一行\n", LineEnding.CRLF),
            Triple("one\r\ntwo", "one\ntwo", LineEnding.CRLF),
        )) {
            val format = assertNotNull(TextFormat.detect(raw))
            assertEquals(lineEnding, format.lineEnding)
            assertEquals(raw.startsWith('\uFEFF'), format.hasUtf8Bom)
            assertEquals(editable, format.editableText(raw))
            assertContentEquals(raw.encodeToByteArray(), format.rawText(editable).encodeToByteArray())
        }
        for (raw in listOf("a\r\nb\n", "a\nb\r\n", "a\r", "\u0000")) assertNull(TextFormat.detect(raw))
    }
}
