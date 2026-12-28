package io.github.stream29.kodex.eventbus.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.spawnterminal.terminalExitedEventId
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef

public actual fun DynamicEventId.encode(): String = when (this) {
    is DynamicEventId.Exited -> terminalExitedEventId(ref)
    is DynamicEventId.Resolved -> "agent:${agent.value}:ask:${revertClock.value}:${ask.value}:resolved"
    is DynamicEventId.Completed -> "agent:${agent.value}:completed"
    is DynamicEventId.Stopped -> "agent:${agent.value}:stopped:${turn.value}"
}

public actual fun dynamicEventDeliveryCommandId(eventKey: String, recipient: AgentId): String =
    "event:$eventKey:$recipient"

public actual fun parseDynamicEventId(text: String): DynamicEventId =
    parseDynamicEventIdOrNull(text) ?: throw IllegalArgumentException("Invalid dynamic event id: '$text'")

public actual fun parseDynamicEventIdOrNull(text: String): DynamicEventId? {
    if (text.isEmpty()) return null
    val parts = text.split(':')
    return when (parts.firstOrNull()) {
        "terminal", "script" -> {
            if (parts.size !in 3..4 || parts.last() != "exited") return null
            val prefixLength = parts[0].length + 1
            val rawRef = text.substring(prefixLength, text.length - ":exited".length)
            if (!ScriptRunRef.isValid(rawRef)) return null
            DynamicEventId.Exited(ScriptRunRef(rawRef))
        }
        "agent" -> when (parts.size) {
            3 -> if (parts[2] == "completed") {
                parseNatInt(parts[1])?.let { DynamicEventId.Completed(AgentId(it)) }
            } else null
            6 -> {
                if (parts[2] != "ask" || parts[5] != "resolved") return null
                val agent = parseNatInt(parts[1]) ?: return null
                val revertClock = parseNatLong(parts[3]) ?: return null
                val ask = parseNatLong(parts[4]) ?: return null
                DynamicEventId.Resolved(AgentId(agent), RevertClock(revertClock), AskId(ask))
            }
            4 -> when (parts[2]) {
                "stopped" -> {
                    val agent = parseNatInt(parts[1]) ?: return null
                    val turn = parsePosLong(parts[3]) ?: return null
                    DynamicEventId.Stopped(AgentId(agent), TurnClock(turn))
                }
                else -> null
            }
            else -> null
        }
        else -> null
    }
}

private fun parseNatInt(segment: String): Int? {
    if (!isCanonicalNat(segment)) return null
    val parsed = segment.toIntOrNull() ?: return null
    return parsed.takeIf { it >= 0 }
}

private fun parseNatLong(segment: String): Long? {
    if (!isCanonicalNat(segment)) return null
    val parsed = segment.toLongOrNull() ?: return null
    return parsed.takeIf { it >= 0L }
}

private fun parsePosLong(segment: String): Long? {
    if (!isCanonicalPos(segment)) return null
    val parsed = segment.toLongOrNull() ?: return null
    return parsed.takeIf { it > 0L }
}

private fun isCanonicalNat(segment: String): Boolean {
    if (segment.isEmpty()) return false
    if (segment == "0") return true
    return isCanonicalPos(segment)
}

private fun isCanonicalPos(segment: String): Boolean {
    if (segment.isEmpty()) return false
    val first = segment[0]
    if (first !in '1'..'9') return false
    for (i in 1 until segment.length) {
        if (segment[i] !in '0'..'9') return false
    }
    return true
}
