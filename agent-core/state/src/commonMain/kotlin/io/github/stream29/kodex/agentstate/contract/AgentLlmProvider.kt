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

private suspend fun KodexAgentStorage.findMatchingPendingAcpNativeAskIds(
    expectedRevertClock: RevertClock,
    externalSessionId: String?,
    unansweredAskIds: Set<AskId>?,
    answeredAskIds: Set<AskId>?,
    stopAtFirst: Boolean,
): Set<AskId> {
    if (unansweredAskIds != null && unansweredAskIds.isEmpty() &&
        answeredAskIds != null && answeredAskIds.isEmpty()
    ) {
        return emptySet()
    }
    val entries = (getLastCommitsIn(1L..Long.MAX_VALUE, setOf(CommitType.SnapshotAskUser), 1, expectedRevertClock)
        .lastOrNull()?.commit as? AskUserSnapshot)?.entries ?: return emptySet()
    val owner = agentId
    val pending = LinkedHashSet<AskId>()
    var expectedKeys: MutableMap<AskId, Pair<String, String>>? = null
    for (ask in entries) {
        val source = ask.source as? AskUserSource.AcpNative ?: continue
        if (ask.deliveryMode != AskUserDeliveryMode.SteerTurn) continue
        if (externalSessionId != null && source.externalSessionId != externalSessionId) continue
        val answer = ask.answer
        if (answer == null) {
            if (unansweredAskIds == null || ask.askId in unansweredAskIds) {
                pending.add(ask.askId)
                if (stopAtFirst) return pending
            }
            continue
        }
        if (owner == null || answer.resolvedRevertClock != expectedRevertClock) continue
        if (answeredAskIds != null && ask.askId !in answeredAskIds) continue
        val bareKey = DynamicEventId.Resolved(owner, expectedRevertClock, ask.askId).encode()
        val map = expectedKeys ?: LinkedHashMap<AskId, Pair<String, String>>().also { expectedKeys = it }
        map[ask.askId] = bareKey to dynamicEventDeliveryCommandId(bareKey, owner)
    }
    val pairs = expectedKeys ?: return pending
    val candidates = HashSet<String>(pairs.size * 2).apply {
        for ((bareKey, deliveryKey) in pairs.values) {
            add(bareKey)
            add(deliveryKey)
        }
    }
    val committed = findCommittedSourceEventIds(candidates, expectedRevertClock)
    for ((askId, keys) in pairs) {
        val (bareKey, deliveryKey) = keys
        if (deliveryKey !in committed && bareKey !in committed) {
            pending.add(askId)
            if (stopAtFirst) return pending
        }
    }
    return pending
}

public actual suspend fun KodexAgentStorage.findPendingAcpNativeAskIds(
    expectedRevertClock: RevertClock,
    externalSessionId: String?,
    askIds: Set<AskId>?,
): Set<AskId> = findMatchingPendingAcpNativeAskIds(
    expectedRevertClock = expectedRevertClock,
    externalSessionId = externalSessionId,
    unansweredAskIds = askIds,
    answeredAskIds = askIds,
    stopAtFirst = false,
)

public actual suspend fun KodexAgentStorage.hasPendingAcpNativeAskOrDelivery(
    expectedRevertClock: RevertClock,
    externalSessionId: String,
    waitingForAskIds: Set<AskId>?,
): Boolean = findMatchingPendingAcpNativeAskIds(
    expectedRevertClock = expectedRevertClock,
    externalSessionId = externalSessionId,
    unansweredAskIds = waitingForAskIds,
    answeredAskIds = null,
    stopAtFirst = true,
).isNotEmpty()

public actual suspend fun KodexAgentStorage.hasPendingAcpNativeAsk(
    expectedRevertClock: RevertClock,
    externalSessionId: String?,
    askIds: Set<AskId>?,
): Boolean = findMatchingPendingAcpNativeAskIds(
    expectedRevertClock = expectedRevertClock,
    externalSessionId = externalSessionId,
    unansweredAskIds = askIds,
    answeredAskIds = askIds,
    stopAtFirst = true,
).isNotEmpty()
