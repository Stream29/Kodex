package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState

internal fun terminalTitleText(agentCount: Int, runningCount: Int): String {
    require(agentCount >= 0) { "Agent count cannot be negative." }
    require(runningCount in 0..agentCount) {
        "Running count must belong to the counted Agents."
    }
    return "$agentCount ${if (agentCount == 1) "agent" else "agents"} ($runningCount running)"
}

internal fun terminalTitleControlSequence(title: String): String =
    "\u001B]0;$title\u0007"

internal fun writeTerminalTitle(
    title: String,
    write: (String) -> Unit = { sequence -> print(sequence) },
) {
    write(terminalTitleControlSequence(title))
}

/** Clears the terminal title when the CLI host exits. */
public actual fun resetTerminalTitle(): Unit {
    writeTerminalTitle("")
}

@Composable
internal fun TerminalTitleEffect(
    tabs: List<AgentTabViewModel>,
    write: (String) -> Unit = { sequence -> print(sequence) },
) {
    val title = terminalTitleText(tabs.size, tabs.count { readSummary(it.agentId)?.displayRunning == true })
    val currentWrite = rememberUpdatedState(write)
    val onIssued = LocalOnTerminalTitleIssued.current
    DisposableEffect(title) {
        writeTerminalTitle(title, currentWrite.value)
        onIssued?.invoke()
        onDispose {}
    }
}
