package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpReadPage
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.acp.contract.isAcpSubmitCommandId
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlin.time.Instant

internal val testTime = Instant.fromEpochMilliseconds(0)
internal val testSessionId = AcpSessionId(1)
internal val testEnvironment = AcpEnvironmentSummary("desktop", online = true)
internal val testClient = testClientConfig("cfg-desktop", "Desktop ACP")
internal val testRunning = AcpSessionStateValue.Running("turn", AcpRunningPhase.Started)

internal fun acpSession(id: Int = 1): AcpSessionSummary = AcpSessionSummary(
    sessionId = AcpSessionId(id), clientConfigId = testClient.id, clientName = testClient.name,
    environmentName = testEnvironment.environmentName,
    cwd = "/workspace", title = "Session $id", online = true, state = AcpSessionStateValue.Idle,
    configOptions = listOf("model", "mode", "thought_level").map { key ->
        AcpConfigOption(key, key, currentValue = "default",
            options = listOf(AcpConfigChoice("default", "Default"), AcpConfigChoice("other", "Other")))
    },
    createdAt = testTime, updatedAt = testTime,
)

internal fun acpCommit(
    index: Int,
    type: AcpCommitType,
    payload: String = """{"text":"message $index"}""",
    millis: Long = index * 1000L,
): AcpCommitRecord = AcpCommitRecord(index, type, Instant.fromEpochMilliseconds(millis), payload)

internal fun testClientConfig(
    id: String,
    name: String,
    environmentName: String = "desktop",
    online: Boolean = true,
): AcpClientConfig = AcpClientConfig(
    id = id,
    name = name,
    environmentId = "$environmentName-id",
    environmentName = environmentName,
    command = "agy",
    args = listOf("acp"),
    online = online,
    updatedAt = testTime,
)

internal class FakeAcpBusiness : AcpBusiness {
    override suspend fun createAcpAskUser(sessionId: AcpSessionId, args: AcpAskUserArgs, waitForAnswer: Boolean): Nothing =
        error("Unexpected ACP ask creation")

    override suspend fun awaitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int): Nothing =
        error("Unexpected ACP ask wait")
    val catalogNonce = MutableStateFlow(1L)
    var catalogStream: () -> Flow<Long> = { catalogNonce }
    var catalogGate: CompletableDeferred<Unit>? = null
    var textStream: (String) -> Flow<String> = { emptyFlow() }
    override fun streamCatalogNonce(): Flow<Long> = catalogStream()
    override fun followText(textKey: String): Flow<String> = textStream(textKey)

    val sessions = linkedMapOf(testSessionId to acpSession())
    val environments = mutableListOf(testEnvironment)
    val clients = linkedMapOf<String, AcpClientConfig>()
    var environmentLists = 0
    var clientLists = 0
    val clientSaves = mutableListOf<String?>()
    val deletedClients = mutableListOf<String>()
    val probes = mutableListOf<Pair<String, String?>>()
    var probeOptions: suspend (String, String?) -> List<AcpConfigOption> = { _, _ -> acpSession().configOptions }
    val commits = mutableListOf<AcpCommitRecord>()
    val queries = mutableListOf<Query>()
    val counts = mutableListOf<Triple<Int, Int, Set<AcpCommitType>>>()
    var onQuery: suspend (Query) -> Unit = {}
    val events = MutableSharedFlow<AcpSessionStreamEvent>(extraBufferCapacity = 16)
    var stream: (AcpSessionId) -> Flow<AcpSessionStreamEvent> = { id ->
        flow {
            emit(AcpSessionStreamEvent.Snapshot(sessions.getValue(id)))
            emitAll(events)
        }
    }
    var spawnGate: CompletableDeferred<Unit>? = null
    var saveGate: CompletableDeferred<Unit>? = null
    var saveFailure: Exception? = null
    var submitGate: CompletableDeferred<Unit>? = null
    var spawnFailure: Exception? = null
    var submitFailure: Exception? = null
    var answerFailure: Exception? = null
    var answerGate: CompletableDeferred<Unit>? = null
    val answers = mutableListOf<Pair<Int, AcpAskUserAnswer>>()
    var keepAliveFailure: Exception? = null
    val catalogFilters = mutableListOf<Boolean>()
    val spawns = mutableListOf<Spawn>()
    val reads = mutableListOf<Read>()
    val sessionReads = mutableListOf<AcpSessionId>()
    val subscriptions = mutableListOf<AcpSessionId>()
    val keepAlives = mutableListOf<AcpSessionId>()
    val submitted = mutableListOf<Submission>()
    var handoff: AcpSubmitReceipt? = null
    val stopped = mutableListOf<AcpSessionId>()
    val configChanges = mutableListOf<Triple<AcpSessionId, String, String>>()
    val renames = mutableListOf<Pair<AcpSessionId, String>>()
    val archives = mutableListOf<Pair<AcpSessionId, Boolean>>()
    val deleted = mutableListOf<AcpSessionId>()

    override suspend fun listEnvironments(): List<AcpEnvironmentSummary> {
        environmentLists++
        return environments.toList()
    }

    override suspend fun listClientConfigs(): List<AcpClientConfig> {
        clientLists++
        return clients.values.toList()
    }

    override suspend fun upsertClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ): AcpClientConfig {
        clientSaves += id
        saveGate?.await()
        saveFailure?.let { throw it }
        val saved = id?.let(clients::getValue)
        check(saved == null || saved.environmentId == environmentId && saved.command == command && saved.args == args)
        return AcpClientConfig(
            id = id ?: "client-${clients.size + 1}", name = name, environmentId = environmentId,
            environmentName = saved?.environmentName ?: testEnvironment.environmentName,
            command = command, args = args, defaults = defaults, online = saved?.online ?: true, updatedAt = testTime,
            cachedConfigOptions = saved?.cachedConfigOptions.orEmpty(),
        ).also { clients[it.id] = it }
    }

    override suspend fun deleteClientConfig(id: String): Boolean {
        deletedClients += id
        return clients.remove(id) != null
    }

    override suspend fun probeClientConfigOptions(id: String, cwd: String?): AcpClientConfig {
        probes += id to cwd
        val options = probeOptions(id, cwd)
        return clients.getValue(id).copy(cachedConfigOptions = options).also { clients[id] = it }
    }

    override suspend fun listSessions(environmentName: String?, includeArchived: Boolean): List<AcpSessionSummary> {
        catalogFilters += includeArchived
        catalogGate?.await()
        return sessions.values.filter { (includeArchived || !it.archived) &&
            (environmentName == null || environmentName == it.environmentName) }
    }

    override suspend fun spawnSession(
        clientConfigId: String,
        cwd: String,
        configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
    ): AcpSessionSummary {
        spawns += Spawn(clientConfigId, cwd, configOverrides, initialParts)
        val client = clients.getValue(clientConfigId)
        check(client.online)
        spawnFailure?.let { throw it }
        spawnGate?.await()
        return acpSession(sessions.size + 1)
            .copy(clientConfigId = client.id, clientName = client.name, environmentName = client.environmentName, cwd = cwd)
            .also { sessions[it.sessionId] = it }
    }

    override suspend fun getSession(sessionId: AcpSessionId): AcpSessionSummary {
        sessionReads += sessionId
        return sessions.getValue(sessionId)
    }

    override suspend fun readEvents(
        sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView,
    ): AcpReadPage {
        reads += Read(sessionId, afterSeq, beforeSeq, limit, view)
        error("ACP frontend history must query typed commits, not CLI events")
    }

    override suspend fun countCommitsIn(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
    ): Int {
        counts += Triple(fromInclusive, toInclusive, types)
        return commits.count { it.commitIndex in fromInclusive..toInclusive && it.type in types }
    }

    override suspend fun queryCommits(
        sessionId: AcpSessionId,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AcpCommitType>,
        direction: AcpCommitDirection,
        limit: Int,
    ): AcpCommitPage {
        require(fromInclusive in 0..toInclusive && limit > 0)
        val query = Query(fromInclusive, toInclusive, types, direction, limit)
        queries += query
        onQuery(query)
        val sorted = commits.filter { it.commitIndex in fromInclusive..toInclusive && it.type in types }
            .sortedBy(AcpCommitRecord::commitIndex)
        return AcpCommitPage(if (direction == AcpCommitDirection.Asc) sorted.take(limit) else sorted.takeLast(limit))
    }

    override suspend fun submitAcpAskUserAnswer(
        sessionId: AcpSessionId, askId: Int, answers: AcpAskUserAnswer,
    ): AcpAskUserEntry {
        val ask = checkNotNull(sessions.getValue(sessionId).pendingAsk)
        check(ask.askId == askId)
        this.answers += askId to answers
        answerFailure?.let { throw it }
        answerGate?.await()
        return ask.copy(answer = answers)
    }

    override fun streamSession(sessionId: AcpSessionId): Flow<AcpSessionStreamEvent> {
        subscriptions += sessionId
        return stream(sessionId)
    }

    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>, commandId: String): AcpSubmitReceipt {
        require(isAcpSubmitCommandId(commandId))
        val current = sessions.getValue(sessionId)
        val receipt = when {
            current.pendingAsk != null || current.state == AcpSessionStateValue.AwaitingAnswer ||
                current.state == AcpSessionStateValue.Attaching ->
                AcpSubmitReceipt(sessionId, commandId, AcpSubmitDisposition.Queued, AcpSubmitStatus.Queued)
            current.state is AcpSessionStateValue.Running ->
                AcpSubmitReceipt(sessionId, commandId, AcpSubmitDisposition.StopAndSubmit, AcpSubmitStatus.WaitingOld)
            else ->
                AcpSubmitReceipt(sessionId, commandId, AcpSubmitDisposition.Direct, AcpSubmitStatus.Started, "turn")
        }
        submitFailure?.let { throw it }
        submitGate?.await()
        submitted += Submission(parts, receipt)
        when (receipt.disposition) {
            AcpSubmitDisposition.Queued -> {
                val latest = sessions.getValue(sessionId)
                val inputs = latest.pendingInputs + QueuedAcpPrompt(commandId, parts, 0)
                val updated = latest.copy(pendingInputs = inputs, pendingInputCount = inputs.size)
                sessions[sessionId] = updated
                events.emit(AcpSessionStreamEvent.StateChanged(
                    updated.state, updated.online, updated.latestSeq, updated.pendingInputCount,
                    pendingInputs = updated.pendingInputs, pendingAsk = updated.pendingAsk,
                ))
            }
            AcpSubmitDisposition.StopAndSubmit -> handoff = receipt
            AcpSubmitDisposition.Direct, AcpSubmitDisposition.Rejected -> Unit
        }
        return receipt
    }

    override suspend fun getLatestHandoff(sessionId: AcpSessionId) = handoff?.takeIf { it.sessionId == sessionId }

    override suspend fun getSubmitReceipt(sessionId: AcpSessionId, commandId: String) =
        getLatestHandoff(sessionId)?.takeIf { it.commandId == commandId }

    override suspend fun stopSession(sessionId: AcpSessionId) {
        stopped += sessionId
    }

    override suspend fun keepSessionAlive(sessionId: AcpSessionId) {
        keepAlives += sessionId
        keepAliveFailure?.let { throw it }
    }

    override suspend fun setSessionConfig(sessionId: AcpSessionId, configId: String, value: String): AcpSessionSummary {
        configChanges += Triple(sessionId, configId, value)
        val summary = sessions.getValue(sessionId)
        return summary.copy(configOptions = summary.configOptions.map {
            if (it.id == configId) it.copy(currentValue = value) else it
        }).also { sessions[sessionId] = it }
    }

    override suspend fun renameSession(sessionId: AcpSessionId, title: String): AcpSessionSummary {
        renames += sessionId to title
        return sessions.getValue(sessionId).copy(title = title).also { sessions[sessionId] = it }
    }

    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): AcpSessionSummary {
        archives += sessionId to archived
        return sessions.getValue(sessionId).copy(archived = archived).also { sessions[sessionId] = it }
    }

    override suspend fun deleteSession(sessionId: AcpSessionId): Boolean {
        deleted += sessionId
        return sessions.remove(sessionId) != null
    }

    override suspend fun queryAcpSql(sql: String): AgentSqlQueryResult = error("Not a frontend operation")
    override suspend fun getAcpSqlSchema(): AgentSqlSchemaResult = error("Not a frontend operation")

    data class Spawn(
        val clientConfigId: String, val cwd: String,
        val overrides: Map<String, String>, val prompt: List<AcpPromptPart>?,
    )
    data class Read(
        val sessionId: AcpSessionId, val afterSeq: Int?, val beforeSeq: Int?, val limit: Int, val view: AcpReadView,
    )
    data class Submission(
        val parts: List<AcpPromptPart>, val receipt: AcpSubmitReceipt,
    )
    data class Query(
        val from: Int,
        val to: Int,
        val types: Set<AcpCommitType>,
        val direction: AcpCommitDirection,
        val limit: Int,
    )
}
