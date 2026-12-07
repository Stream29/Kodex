package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpEventPage
import io.github.stream29.kodex.acp.contract.AcpEventType
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpRecord
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSourceConfig
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitResult
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.time.Instant

internal val testTime = Instant.fromEpochMilliseconds(0)
internal val testSessionId = AcpSessionId(1)
internal val testProvider = AcpProvider.Agy
internal val testEnvironment = AcpEnvironmentSummary("desktop", testProvider, online = true)
internal val testRunning = AcpSessionStateValue.Running("turn", AcpRunningPhase.Started)

internal fun acpSession(id: Int = 1): AcpSessionSummary = AcpSessionSummary(
    sessionId = AcpSessionId(id), provider = testProvider, environmentName = testEnvironment.environmentName,
    cwd = "/workspace", title = "Session $id", online = true, state = AcpSessionStateValue.Idle,
    configOptions = listOf("model", "mode", "thought_level").map { key ->
        AcpConfigOption(key, key, currentValue = "default",
            options = listOf(AcpConfigChoice("default", "Default"), AcpConfigChoice("other", "Other")))
    },
    createdAt = testTime, updatedAt = testTime,
)

internal fun acpRecord(seq: Int, type: AcpEventType, payload: String): AcpRecord =
    AcpRecord(seq, type, testTime, payload)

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
    val catalogNonce = MutableStateFlow(1L)
    var catalogStream: () -> Flow<Long> = { catalogNonce }
    var catalogGate: CompletableDeferred<Unit>? = null
    var textStream: (String) -> Flow<String> = { emptyFlow() }
    override fun streamCatalogNonce(): Flow<Long> = catalogStream()
    override fun followText(textKey: String): Flow<String> = textStream(textKey)

    val sessions = linkedMapOf(testSessionId to acpSession())
    val environments = mutableListOf(testEnvironment)
    val configs = mutableMapOf(testProvider to AcpSourceConfig(testProvider, mapOf("model" to "default"), testTime))
    val clients = linkedMapOf<String, AcpClientConfig>()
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
    var stream: (Int?) -> Flow<AcpSessionStreamEvent> = { events }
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
    val subscriptions = mutableListOf<Pair<AcpSessionId, Int?>>()
    val keepAlives = mutableListOf<AcpSessionId>()
    val submitted = mutableListOf<Submission>()
    var handoff: AcpSubmitReceipt? = null
    val stopped = mutableListOf<AcpSessionId>()
    val configChanges = mutableListOf<Triple<AcpSessionId, String, String>>()
    val renames = mutableListOf<Pair<AcpSessionId, String>>()
    val archives = mutableListOf<Pair<AcpSessionId, Boolean>>()
    val deleted = mutableListOf<AcpSessionId>()

    override suspend fun listEnvironments(): List<AcpEnvironmentSummary> = environments.toList()
    override suspend fun listConfigs(): List<AcpSourceConfig> = configs.values.toList()

    override suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>): AcpSourceConfig {
        return AcpSourceConfig(provider, defaults, testTime).also { configs[provider] = it }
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
        return AcpClientConfig(
            id = id ?: "client-${clients.size + 1}", name = name, environmentId = environmentId,
            environmentName = saved?.environmentName ?: testEnvironment.environmentName,
            command = command, args = args, defaults = defaults, online = saved?.online ?: true, updatedAt = testTime,
            cachedConfigOptions = saved?.takeIf {
                it.environmentId == environmentId && it.command == command && it.args == args
            }?.cachedConfigOptions.orEmpty(),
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
        environmentName: String?,
        provider: AcpProvider,
        cwd: String,
        configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
    ): AcpSessionSummary = spawnSession(environmentName, provider, cwd, configOverrides, initialParts, clientConfigId = null)

    override suspend fun spawnSession(
        environmentName: String?,
        provider: AcpProvider,
        cwd: String,
        configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
        clientConfigId: String?,
    ): AcpSessionSummary {
        spawns += Spawn(environmentName, provider, cwd, configOverrides, initialParts, clientConfigId)
        spawnFailure?.let { throw it }
        spawnGate?.await()
        val name = clientConfigId?.let { clients.getValue(it).environmentName } ?: checkNotNull(environmentName)
        return acpSession(sessions.size + 1).copy(environmentName = name, cwd = cwd, clientConfigId = clientConfigId)
            .also { sessions[it.sessionId] = it }
    }

    override suspend fun getSession(sessionId: AcpSessionId): AcpSessionSummary {
        sessionReads += sessionId
        return sessions.getValue(sessionId)
    }

    override suspend fun readEvents(
        sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView,
    ): AcpEventPage {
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

    override fun streamSession(sessionId: AcpSessionId, afterSeq: Int?): Flow<AcpSessionStreamEvent> {
        subscriptions += sessionId to afterSeq
        return stream(afterSeq)
    }

    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>): AcpSubmitResult {
        val current = sessions.getValue(sessionId)
        val queued = current.state is AcpSessionStateValue.Running || current.state == AcpSessionStateValue.Attaching ||
            current.pendingAsk != null
        submitted += Submission(sessionId, parts, queued)
        submitFailure?.let { throw it }
        submitGate?.await()
        if (queued) {
            val latest = sessions.getValue(sessionId)
            val inputs = latest.pendingInputs + QueuedAcpPrompt("message", parts, 0)
            val updated = latest.copy(pendingInputs = inputs, pendingInputCount = inputs.size)
            sessions[sessionId] = updated
            events.emit(AcpSessionStreamEvent.Snapshot(updated))
        }
        val result = if (queued) current.state else testRunning
        return AcpSubmitResult(sessionId, "message", queued, result)
    }

    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>, commandId: String): AcpSubmitReceipt {
        val current = sessions.getValue(sessionId)
        if (current.state is AcpSessionStateValue.Running && current.pendingAsk == null) {
            submitFailure?.let { throw it }
            submitGate?.await()
            submitted += Submission(sessionId, parts, false)
            return AcpSubmitReceipt(sessionId, commandId, AcpSubmitDisposition.StopAndSubmit, AcpSubmitStatus.WaitingOld)
                .also { handoff = it }
        }
        val legacy = submitPrompt(sessionId, parts)
        return if (legacy.queued) AcpSubmitReceipt(sessionId, commandId, AcpSubmitDisposition.Queued, AcpSubmitStatus.Queued)
        else AcpSubmitReceipt(sessionId, commandId, AcpSubmitDisposition.Direct, AcpSubmitStatus.Started, "turn")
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
        val environmentName: String?, val provider: AcpProvider, val cwd: String,
        val overrides: Map<String, String>, val prompt: List<AcpPromptPart>?,
        val clientConfigId: String? = null,
    )
    data class Read(
        val sessionId: AcpSessionId, val afterSeq: Int?, val beforeSeq: Int?, val limit: Int, val view: AcpReadView,
    )
    data class Submission(
        val sessionId: AcpSessionId, val parts: List<AcpPromptPart>, val queued: Boolean,
    )
    data class Query(
        val from: Int,
        val to: Int,
        val types: Set<AcpCommitType>,
        val direction: AcpCommitDirection,
        val limit: Int,
    )
}
