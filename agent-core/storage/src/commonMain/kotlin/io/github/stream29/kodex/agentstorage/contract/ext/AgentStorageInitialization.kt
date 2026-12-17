package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
public actual suspend fun MutableKodexAgentStorage.initialize(initialSettings: KodexAgentSettings): RevertClock {
    val head = currentHead()
    require(head.headIndex < 0) { "AgentStorage is already initialized." }
    val threadId = Uuid.generateV7().toString()
    val windowId = Uuid.generateV7().toString()
    val turnId = Uuid.generateV7().toString()
    val initialTimestamp = Clock.System.now()
    commitInitial(
        head.revertClock,
        listOf(
            initialSettings.copy(
                threadId = threadId,
                turnId = turnId,
                windowNumber = 0,
                firstWindowId = windowId,
                previousWindowId = null,
                windowId = windowId,
            ),
            LlmRequestMeta.Initialization(0L),
        ),
        initialTimestamp,
    )
    return head.revertClock
}
