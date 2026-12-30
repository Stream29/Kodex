package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
public actual fun KodexAgentSettings.withFreshHistoryIdentity(): KodexAgentSettings {
    val windowId = Uuid.generateV7().toString()
    return copy(
        threadId = Uuid.generateV7().toString(),
        turnId = Uuid.generateV7().toString(),
        windowNumber = 0,
        firstWindowId = windowId,
        previousWindowId = null,
        windowId = windowId,
        pausedThrough = null,
    )
}

public actual suspend fun MutableKodexAgentStorage.initialize(initialSettings: KodexAgentSettings): RevertClock {
    val head = currentHead()
    require(head.headIndex == 0L) { "AgentStorage is already initialized." }
    val initialTimestamp = Clock.System.now()
    commitInitial(
        head.revertClock,
        listOf(initialSettings.withFreshHistoryIdentity()),
        initialTimestamp,
    )
    return head.revertClock
}
