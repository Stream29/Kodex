package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Instant

internal fun mosaicHistoryStorage(rows: List<String>): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage.importCommits(null, rows.mapIndexed { index, text ->
        IndexedAgentCommit(index + 1, StableUserMessage(listOf(ContentItem.InputText(text))), Instant.fromEpochSeconds(0))
    })

internal suspend fun InMemoryKodexAgentStorage.mosaicHistorySource(): AgentHistorySource =
    AgentHistorySource(this, latestIndexFlow, head = MutableStateFlow(currentHead()))
