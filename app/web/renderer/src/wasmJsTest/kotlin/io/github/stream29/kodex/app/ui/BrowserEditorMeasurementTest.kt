@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.browser.BrowserInputFontFamily
import kotlinx.browser.document
import org.w3c.dom.HTMLTextAreaElement
import kotlin.js.JsAny
import kotlin.js.js
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val browserEditorMeasurementTest by testSuite {
    test("native mirror measures hard and soft lines without changing selection") {
        val input = document.createElement("textarea") as HTMLTextAreaElement
        input.style.cssText = "box-sizing:border-box;width:120px;height:24px;resize:none;" +
            "font:16px/24px monospace;padding:0;border:0;overflow:auto"
        document.body!!.appendChild(input)
        try {
            for ((text, height) in listOf("" to 24.0, "x" to 24.0, "x\n" to 48.0,
                "1\n2\n3\n4\n5\n6" to 144.0, "1\n2\n3\n4\n5\n6\n7" to 168.0)) {
                input.value = text
                input.setSelectionRange(0, text.length)
                assertEquals(height, measureEditorHeight(input))
                assertEquals(0, input.selectionStart)
                assertEquals(text.length, input.selectionEnd)
                assertEquals(text, input.value)
            }
            input.value = "a".repeat(80)
            val narrow = measureEditorHeight(input)
            assertTrue(narrow > 24.0)
            input.style.width = "1000px"
            assertEquals(24.0, measureEditorHeight(input))
        } finally {
            input.remove()
        }
    }

    test("browserEditorFontEvents handles nullable document.fonts and mirror remeasures font swaps cleanly") {
        assertNotNull(browserEditorFontEvents())
        val saved = hideDocumentFontsForMeasurementTest()
        try {
            assertNull(browserEditorFontEvents())
        } finally {
            restoreDocumentFontsForMeasurementTest(saved)
        }
        assertNotNull(browserEditorFontEvents())

        val input = document.createElement("textarea") as HTMLTextAreaElement
        input.style.cssText = "box-sizing:border-box;width:160px;height:24px;resize:none;" +
            "font-size:16px;line-height:24px;font-weight:400;padding:0;border:0;overflow:auto"
        input.style.fontFamily = BrowserInputFontFamily
        document.body!!.appendChild(input)
        try {
            val sample = "i".repeat(28)
            input.value = sample
            input.setSelectionRange(3, 9)
            syncOverlayElement(input, singleLine = false, adaptive = true, maximumLines = 4)
            val beforeSwap = measureAdaptiveEditorHeight(input, 4)

            input.style.fontFamily = "monospace"
            val afterSwap = measureAdaptiveEditorHeight(input, 4)
            assertTrue(afterSwap > beforeSwap, "Expected wider monospace metrics to wrap taller ($beforeSwap -> $afterSwap).")
            assertEquals(sample, input.value)
            assertEquals(3, input.selectionStart)
            assertEquals(9, input.selectionEnd)
            assertEquals("16px", input.style.fontSize)
            assertEquals("24px", input.style.lineHeight)
            assertEquals("400", input.style.fontWeight)
        } finally {
            input.remove()
        }
    }
}

private fun hideDocumentFontsForMeasurementTest(): JsAny = js("""(() => {
    const hadOwn = Object.prototype.hasOwnProperty.call(document, "fonts");
    const descriptor = hadOwn ? Object.getOwnPropertyDescriptor(document, "fonts") : null;
    Object.defineProperty(document, "fonts", { value: null, configurable: true, writable: true });
    return { hadOwn, descriptor };
})()""")

private fun restoreDocumentFontsForMeasurementTest(saved: JsAny): Unit = js("""{
    if (saved.hadOwn && saved.descriptor) {
        Object.defineProperty(document, "fonts", saved.descriptor);
    } else {
        delete document.fonts;
    }
}""")
