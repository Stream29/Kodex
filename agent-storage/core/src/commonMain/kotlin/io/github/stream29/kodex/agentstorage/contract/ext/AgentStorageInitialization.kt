package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Publishes the required snapshot-zero state into an empty AgentStorage. */
@OptIn(ExperimentalUuidApi::class)
public actual suspend fun MutableKodexAgentStorage.initialize(initialSettings: KodexAgentSettings) {
    val frontier = currentFrontier()
    require(frontier.latestIndex < 0) { "AgentStorage is already initialized." }
    val threadId = Uuid.generateV7().toString()
    val windowId = Uuid.generateV7().toString()
    val turnId = Uuid.generateV7().toString()
    val initialTimestamp = Clock.System.now()
    val committedIndex = commitIfAt(
        frontier,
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
    check(committedIndex == 0) { "Initialized storage must start at index 0, got $committedIndex." }
}
