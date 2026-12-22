package io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract

public actual fun ProjectInstructionBudget.consumeProjectInstruction(content: String): ProjectInstructionBudgetStep {
    if (content.isBlank()) {
        return ProjectInstructionBudgetStep(
            acceptedContent = null,
            nextBudget = this,
            dropped = false,
        )
    }
    if (remainingBytes == 0) {
        return ProjectInstructionBudgetStep(
            acceptedContent = null,
            nextBudget = ProjectInstructionBudget(remainingBytes = 0, truncated = true),
            dropped = true,
        )
    }
    val rawBytes = content.encodeToByteArray()
    if (rawBytes.size <= remainingBytes) {
        return ProjectInstructionBudgetStep(
            acceptedContent = content,
            nextBudget = ProjectInstructionBudget(
                remainingBytes = remainingBytes - rawBytes.size,
                truncated = false,
            ),
            dropped = false,
        )
    }
    var end = remainingBytes
    while (end in 1 until rawBytes.size && (rawBytes[end].toInt() and 0b1100_0000) == 0b1000_0000) {
        end -= 1
    }
    val prefix = if (end == 0) "" else rawBytes.decodeToString(endIndex = end)
    return ProjectInstructionBudgetStep(
        acceptedContent = prefix.takeIf { it.isNotBlank() },
        nextBudget = ProjectInstructionBudget(remainingBytes = 0, truncated = true),
        dropped = true,
    )
}
