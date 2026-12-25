package io.github.stream29.kodex.app.tui.renderer.components

/** Keep diagnostic text readable without passing terminal control characters to Mosaic. */
internal fun String.terminalDiagnosticText(): String = buildString {
    for (char in this@terminalDiagnosticText) {
        when (char) {
            '\n' -> append(char)
            in '\u0000'..'\u001f', in '\u007f'..'\u009f' ->
                append("\\u").append(char.code.toString(16).padStart(4, '0'))
            else -> append(char)
        }
    }
}
