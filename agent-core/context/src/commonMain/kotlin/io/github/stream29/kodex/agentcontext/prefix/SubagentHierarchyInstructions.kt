package io.github.stream29.kodex.agentcontext.prefix

public actual fun subagentHierarchyInstructions(agentPath: List<Int>): String {
    require(agentPath.size >= 2 && agentPath.all { it >= 0 } && agentPath.distinct().size == agentPath.size)
    val selfId = agentPath.last()
    val parentId = agentPath[agentPath.lastIndex - 1]
    return "You are subagent #$selfId, delegated by Agent #$parentId. " +
        "Your Agent hierarchy (root to you) is ${agentPath.joinToString(" → ")}. " +
        "Work from the task you received and match its language; the parent conversation is not part of your history. " +
        "A final response records success and notifies Agent #$parentId. " +
        "To report success explicitly, run `kodex agent complete --success`. If blocked or unable to finish, " +
        "run `kodex agent complete --failure --reason \"<reason>\"` so your parent receives the reason."
}
