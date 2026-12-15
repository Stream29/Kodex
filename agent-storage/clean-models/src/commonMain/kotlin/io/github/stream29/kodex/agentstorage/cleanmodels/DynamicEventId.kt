package io.github.stream29.kodex.agentstorage.cleanmodels

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

public actual fun DynamicEventId.encode(): String = when (this) {
    is DynamicEventId.Exited -> "terminal:${ref.value}:exited"
    is DynamicEventId.Resolved -> "agent:${agent.value}:ask:${epoch.value}:${ask.value}:resolved"
    is DynamicEventId.Completed -> "agent:${agent.value}:completed:$completionEpoch"
    is DynamicEventId.Stopped -> "agent:${agent.value}:stopped:${turn.value}"
    is DynamicEventId.Fired -> "schedule:$scheduleId:fired:$fireSeq"
    is DynamicEventId.Timeout -> "await:${awaitId.value}:timeout"
}

public actual fun parseDynamicEventId(text: String): DynamicEventId =
    parseDynamicEventIdOrNull(text) ?: throw IllegalArgumentException("Invalid dynamic event id: '$text'")

public actual fun parseDynamicEventIdOrNull(text: String): DynamicEventId? {
    if (text.isEmpty()) return null
    val parts = text.split(':')
    return when (parts.firstOrNull()) {
        "terminal" -> {
            if (parts.size != 3 || parts[2] != "exited") return null
            val rawRef = parts[1]
            if (!EnvironmentTerminalRef.isValid(rawRef)) return null
            DynamicEventId.Exited(EnvironmentTerminalRef(rawRef))
        }
        "agent" -> when (parts.size) {
            6 -> {
                if (parts[2] != "ask" || parts[5] != "resolved") return null
                val agent = parseNatInt(parts[1]) ?: return null
                val epoch = parseNatLong(parts[3]) ?: return null
                val ask = parseNatInt(parts[4]) ?: return null
                DynamicEventId.Resolved(AgentId(agent), RevertClock(epoch), AskId(ask))
            }
            4 -> when (parts[2]) {
                "completed" -> {
                    val agent = parseNatInt(parts[1]) ?: return null
                    val epoch = parseNatLong(parts[3]) ?: return null
                    DynamicEventId.Completed(AgentId(agent), epoch)
                }
                "stopped" -> {
                    val agent = parseNatInt(parts[1]) ?: return null
                    val turn = parsePosLong(parts[3]) ?: return null
                    DynamicEventId.Stopped(AgentId(agent), TurnClock(turn))
                }
                else -> null
            }
            else -> null
        }
        "schedule" -> {
            if (parts.size != 4 || parts[2] != "fired") return null
            val scheduleId = parsePosLong(parts[1]) ?: return null
            val fireSeq = parsePosLong(parts[3]) ?: return null
            DynamicEventId.Fired(scheduleId, fireSeq)
        }
        "await" -> {
            if (parts.size != 3 || parts[2] != "timeout") return null
            val awaitId = parsePosLong(parts[1]) ?: return null
            DynamicEventId.Timeout(AwaitId(awaitId))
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
