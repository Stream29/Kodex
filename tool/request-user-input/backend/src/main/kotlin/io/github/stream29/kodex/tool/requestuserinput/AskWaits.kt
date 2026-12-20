package io.github.stream29.kodex.tool.requestuserinput

import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock

public class AskWaits(private val agent: AskOperations) {
    public suspend fun create(
        target: AgentId,
        questions: RequestUserInputArgs,
        onCreated: suspend (AskUserEntry, RevertClock) -> Unit,
    ): AskUserEntry {
        val (entry, epoch) = agent.createAskUserWithRevertClock(target, questions, AskUserDeliveryMode.SynchronousCli)
        try {
            onCreated(entry, epoch)
            return observe(target, entry.askId, epoch)
        } finally {
            agent.disconnectSynchronousAsk(target, entry.askId, epoch)
        }
    }

    public suspend fun observe(target: AgentId, ask: AskId, epoch: RevertClock): AskUserEntry =
        agent.awaitAskUserAnswer(target, ask, epoch)
}
