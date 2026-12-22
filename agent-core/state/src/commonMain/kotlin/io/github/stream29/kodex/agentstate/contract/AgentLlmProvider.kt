package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.dynamicEventDeliveryCommandId
import io.github.stream29.kodex.eventbus.contract.encode

public actual suspend fun KodexAgentStorage.hasPendingAcpNativeAsk(
    expectedRevertClock: RevertClock,
    externalSessionId: String?,
    askIds: Set<AskId>?,
): Boolean {
    if (askIds != null && askIds.isEmpty()) return false
    val entries = (getLastCommitsIn(1L..Long.MAX_VALUE, setOf(CommitType.SnapshotAskUser), 1, expectedRevertClock)
        .lastOrNull()?.commit as? AskUserSnapshot)?.entries ?: return false
    val owner = agentId
    var expectedKeys: MutableMap<String, String>? = null
    for (ask in entries) {
        val source = ask.source as? AskUserSource.AcpNative ?: continue
        if (ask.deliveryMode != AskUserDeliveryMode.SteerTurn) continue
        if (externalSessionId != null && externalSessionId != source.externalSessionId) continue
        if (askIds != null && ask.askId !in askIds) continue
        val answer = ask.answer ?: return true
        if (owner == null || answer.resolvedEpoch != expectedRevertClock) continue
        val bareKey = DynamicEventId.Resolved(owner, expectedRevertClock, ask.askId).encode()
        val map = expectedKeys ?: LinkedHashMap<String, String>().also { expectedKeys = it }
        map[bareKey] = dynamicEventDeliveryCommandId(bareKey, owner)
    }
    val pairs = expectedKeys ?: return false
    val candidates = HashSet<String>(pairs.size * 2).apply {
        addAll(pairs.keys)
        addAll(pairs.values)
    }
    val committed = findCommittedSourceEventIds(candidates, expectedRevertClock)
    return pairs.any { (bareKey, deliveryKey) -> deliveryKey !in committed && bareKey !in committed }
}
