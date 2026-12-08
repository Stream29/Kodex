package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpCommitDirection.Asc
import io.github.stream29.kodex.acp.contract.AcpCommitDirection.Desc
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AcpHistoryIndexViewModelImpl(
    parent: CoroutineScope,
    private val reader: AcpCommitReader,
    private val navigate: (Int) -> Unit,
) : AcpViewModelOwner(parent), AcpHistoryIndexViewModel {
    private val model = MutableStateFlow(AcpHistoryIndexWindow())
    private val load = MutableStateFlow<AcpHistoryLoadState>(AcpHistoryLoadState.Initializing)
    private var observed: Int? = null
    private var scanned: Int? = null
    private var olderThan = -1
    private var job: Job? = null
    private var olderRequested = false
    override val window = model.asStateFlow()
    override val loadState = load.asStateFlow()

    fun updateLatest(cursor: Int) {
        if (!active || cursor <= (observed ?: Int.MIN_VALUE)) return
        observed = cursor
        pump()
    }

    override fun onRowVisible(commitIndex: Int) {
        if (!active || job != null || olderThan < 0) return
        val position = model.value.entries.binarySearchBy(commitIndex, selector = AcpHistoryIndexEntry::commitIndex)
        if (position !in 0 until AcpPageSize / 2) return
        olderRequested = true
        pump()
    }

    override fun checkOut(commitIndex: Int) {
        if (active && model.value.entries.binarySearchBy(commitIndex, selector = AcpHistoryIndexEntry::commitIndex) >= 0) {
            navigate(commitIndex)
        }
    }

    private fun pump() {
        val latest = observed ?: return
        val previous = scanned
        if (!active || job != null || previous == latest && !olderRequested) return
        val readOlder = previous == null || olderRequested
        olderRequested = false
        load.value = when {
            previous == null -> AcpHistoryLoadState.Initializing
            readOlder -> AcpHistoryLoadState.LoadingOlder
            else -> AcpHistoryLoadState.LoadingNewer
        }
        val next = scope.launch(start = CoroutineStart.LAZY) {
            var success = false
            try {
                reportAcpFailure({ load.value = AcpHistoryLoadState.Failed(it) }) {
                    if (readOlder) loadOlder(if (previous == null) latest else olderThan, latest)
                    else loadNewer(checkNotNull(previous) + 1, latest)
                    if (previous == null || !readOlder) scanned = latest
                    load.value = AcpHistoryLoadState.Ready
                    success = true
                }
            } finally {
                job = null
                if (success || latest < (observed ?: latest)) pump()
            }
        }
        job = next
        next.start()
    }

    private suspend fun CoroutineScope.loadOlder(to: Int, latest: Int) {
        val context = reader.projection(this@AcpHistoryIndexViewModelImpl.scope, latest)
        var upper = to
        val rows = mutableListOf<AcpHistoryIndexEntry>()
        while (upper >= 0 && rows.size < AcpPageSize) {
            val records = reader.query(0, upper, acpIndexSidebarTypes, Desc, AcpPageSize - rows.size)
            if (records.isEmpty()) {
                upper = -1
                break
            }
            for (record in records.asReversed()) projectEntry(record, context)?.let(rows::add)
            upper = records.first().commitIndex - 1
        }
        ensureActive()
        olderThan = upper
        model.value = AcpHistoryIndexWindow(rows.asReversed() + model.value.entries)
    }

    private suspend fun CoroutineScope.loadNewer(from: Int, latest: Int) {
        val context = reader.projection(this@AcpHistoryIndexViewModelImpl.scope, latest)
        var lower = from
        val rows = mutableListOf<AcpHistoryIndexEntry>()
        while (lower <= latest) {
            val records = reader.query(lower, latest, acpIndexSidebarTypes, Asc, AcpPageSize)
            if (records.isEmpty()) break
            for (record in records) projectEntry(record, context)?.let(rows::add)
            val end = records.last().commitIndex
            if (end >= latest || records.size < AcpPageSize) break
            lower = end + 1
        }
        ensureActive()
        model.value = AcpHistoryIndexWindow(model.value.entries + rows)
    }

    private suspend fun projectEntry(record: AcpCommitRecord, context: AcpHistoryProjection): AcpHistoryIndexEntry? {
        val item = if (record.type == AcpCommitType.AskUserSnapshot) {
            val entry = context.precedingAnswer(record) ?: return null
            AcpHistoryItem.AskUser(record.commitIndex, record.createdAt, entry)
        } else record.projectIndexItem()
        val (summary, detail) = when (item) {
            is AcpHistoryItem.User -> buildList {
                if (item.text.isNotBlank()) add(item.text)
                repeat(item.imageCount) { add("[image]") }
            }.joinToString("\n").let { it to it }
            is AcpHistoryItem.Assistant -> item.text to item.text
            is AcpHistoryItem.Plan -> item.entries
                .let { steps ->
                    val lead = steps.lastOrNull { it.status != "pending" } ?: steps.firstOrNull()
                    lead?.content.orEmpty() to steps.joinToString("\n") { it.checklistLabel }
                }
            is AcpHistoryItem.AskUser -> acpAnsweredQuestions(item.entry).let { form ->
                val questions = form.joinToString(" ") { it.question }
                questions to form.joinToString("\n\n") { question ->
                    buildString {
                        if (question.header.isNotBlank()) appendLine(question.header)
                        append(question.question)
                        for (answer in question.answers) {
                            append("\n")
                            if (answer.isOther) append("Other: ")
                            append(answer.label)
                            answer.description?.takeIf { it.isNotBlank() }?.let { append(" — ").append(it) }
                        }
                    }
                }
            }
            is AcpHistoryItem.Error -> item.message to item.message
            is AcpHistoryItem.Stopped -> "Stopped" to "Stopped: ${item.reason}"
            else -> error("Not an ACP index row")
        }
        val compact = summary.split(Regex("\\s+")).filter(String::isNotEmpty).joinToString(" ")
        return AcpHistoryIndexEntry(
            record.commitIndex, record.type, compact.ifEmpty { "[empty]" },
            detail.trim().ifEmpty { "[empty]" }, record.createdAt,
        )
    }
}
