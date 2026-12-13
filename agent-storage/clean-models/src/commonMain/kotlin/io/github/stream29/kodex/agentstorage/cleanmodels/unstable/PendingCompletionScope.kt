package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

public actual fun PendingRecord.completionScopeKey(): String = when (this) {
    is PendingSpawnTerminalAwait -> "await_terminal:${terminalId.value}"
    is PendingSpawnTerminal -> "pending_spawn:$callId"
    is PendingToolCall -> "tool:$callId"
    is PendingAcpToolCall -> "acp:$toolCallId"
    is PendingServerToolSearch -> call.id?.value?.let { "search:id:$it" } ?: "search:json:${call.arguments}"
}
