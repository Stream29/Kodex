package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.findTurnStartCommit
import io.github.stream29.kodex.agentstorage.contract.lastStreamInvalidatingIndex
import io.github.stream29.kodex.agentstorage.contract.readHistory
import io.github.stream29.kodex.agentstorage.contract.readHistoryWindow
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.Metadata
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.Tps

/** A frozen backend read for scripted clocks. A67 and A68 use the production history projection. */
internal class RpcProjectionFixture(
    override val agentId: AgentId,
    private val head: TimelineHead,
    commits: List<IndexedAgentCommit>,
    private val state: AgentStateSnapshot = AgentStateSnapshot(AgentStateValue.Completed.Success, canResume = true, canCompact = true),
    private val tab: TabLookup.Found? = null,
    private val lastCompactionIndex: Int? = null,
    private val parentName: String? = null,
) : KodexAgentStorage {
    private val rows = commits.filter { it.index <= head.headIndex }.sortedWith(
        compareBy<IndexedAgentCommit> { it.index }.thenBy { it.ordinal },
    )

    override suspend fun currentHead() = head
    override suspend fun currentMainTrackFrontier(): Nothing = error("No writes in a projection")

    private fun matching(range: IntRange, types: Set<AgentCommitType>, clock: RevertClock?): List<IndexedAgentCommit> {
        check(clock == null || clock == head.revertClock)
        return rows.filter { it.index in range && it.commit.commitType in types }
    }

    override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?) =
        matching(range, types, expectedRevertClock).size

    override suspend fun getFirstCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ) = matching(range, types, expectedRevertClock).groupBy { it.index }.values.take(limit).flatten()

    override suspend fun getLastCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ) = matching(range, types, expectedRevertClock).groupBy { it.index }.values.toList().takeLast(limit).flatten()

    suspend fun history(query: AgentHistoryQuery): AgentHistoryResult = readHistory(query, head)

    suspend fun snapshot(query: AgentSnapshotQuery): AgentSnapshotResult {
        val at = (query as? AgentSnapshotQuery.Core)?.atHead ?: head
        head.requireHistoryBoundary(at)
        val visible = rows.takeWhile { it.index <= at.headIndex }
        val settings = visible.filter { it.commit is KodexAgentSettings }
        val current = settings.last()
        val config = current.commit as KodexAgentSettings
        val response = visible.lastOrNull { it.commit is LlmRequestMeta.Response }?.commit as? LlmRequestMeta.Response
        val core = AgentCoreView(
            state = if (query is AgentSnapshotQuery.Open && tab != null) state.copy(value = tab.state) else state,
            settings = config,
            settingsCommitIndex = current.index,
            previousSettingsCwd = (settings.lastOrNull { it.index < current.index }?.commit as? KodexAgentSettings)?.cwd,
            ask = visible.lastOrNull { it.commit is AskUserSnapshot }?.commit as? AskUserSnapshot,
            pending = (visible.lastOrNull { it.commit is UnstableSnapshot }?.commit as? UnstableSnapshot)?.events.orEmpty(),
            llmRequestMeta = visible.lastOrNull { it.commit is LlmRequestMeta }?.commit as? LlmRequestMeta,
            latestResponseTpsSample = response?.let { Tps(it.outputTokens, it.elapsedNanoseconds, it.timingScope) },
            lastStreamInvalidatingIndex = lastStreamInvalidatingIndex(at),
            lastCompactionIndex = lastCompactionIndex?.takeIf { it <= at.headIndex }
                ?: visible.lastOrNull { it.commit.commitType in AgentCommitType.CompactionCheckpointTypes }?.index,
            activeTurnStart = findTurnStartCommit(at.headIndex, at.revertClock)?.createdAt,
            updatedAt = visible.last().createdAt,
        )
        if (query is AgentSnapshotQuery.Core) return AgentSnapshotResult.Core(at, core)
        val selected = SubagentSummary(
            agentId, tab?.parentAgentId, tab?.rootAgentId ?: agentId, if (tab == null) config.name else tab.name,
            config.cwd, config.runner.providerConfig, core.state.value,
            core.updatedAt, online = true,
        )
        val parent = selected.parentAgentId?.let {
            selected.copy(agentId = it, parentAgentId = null, name = parentName, state = AgentStateValue.Empty)
        }
        val lifecycle = if (tab == null) SessionLifecycle.Active else tab.lifecycle
        return AgentSnapshotResult.Open(
            at, core, readHistoryWindow((query as AgentSnapshotQuery.Open).window, at),
            Metadata(selected, parent, lifecycle),
        )
    }
}
