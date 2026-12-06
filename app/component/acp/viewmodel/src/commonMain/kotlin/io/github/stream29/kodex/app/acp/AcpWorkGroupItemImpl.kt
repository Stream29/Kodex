package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpCommitDirection.Asc
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType.Companion.WorkTypes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration

internal class AcpWorkGroupItemImpl(
    private val scope: CoroutineScope,
    private val reader: AcpCommitReader,
    first: AcpCommitRecord,
    last: AcpCommitRecord,
    override val itemCount: Int,
) : AcpWorkGroupItem {
    override val commitIndex = first.commitIndex
    override val createdAt = first.createdAt
    override val lastCommitIndex = last.commitIndex
    private val elapsed = (last.createdAt - first.createdAt).coerceAtLeast(Duration.ZERO)
    private val expansion = MutableStateFlow<AcpWorkGroupState>(AcpWorkGroupState.Collapsed(elapsed))
    private var active = true
    override val state = expansion.asStateFlow()

    override fun toggleExpanded() {
        if (!active || !scope.isActive) return
        when (expansion.value) {
            is AcpWorkGroupState.Collapsed, is AcpWorkGroupState.Failed -> expand()
            is AcpWorkGroupState.Expanding, is AcpWorkGroupState.Expanded -> collapse()
        }
    }

    private fun expand() {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            reportAcpFailure({ expansion.value = AcpWorkGroupState.Failed(elapsed, it) }) {
                val children = buildList {
                    var from = commitIndex
                    while (true) {
                        val page = reader.query(from, lastCommitIndex, WorkTypes, Asc, AcpPageSize)
                        addAll(page.map(AcpCommitRecord::projectWork))
                        val last = page.lastOrNull()?.commitIndex ?: break
                        if (last >= lastCommitIndex) break
                        from = last + 1
                    }
                }
                ensureActive()
                check(children.size == itemCount) { "ACP work group changed while loading" }
                expansion.value = AcpWorkGroupState.Expanded(elapsed, children.asReversed())
            }
        }
        expansion.value = AcpWorkGroupState.Expanding(elapsed, job)
        job.start()
    }

    private fun collapse() {
        val current = expansion.value
        if (current is AcpWorkGroupState.Expanding) current.job.cancel()
        if (current is AcpWorkGroupState.Expanded) current.children.forEach(AcpHistoryItem::release)
        expansion.value = AcpWorkGroupState.Collapsed(elapsed)
    }

    fun release() {
        active = false
        collapse()
    }
}

internal fun AcpHistoryItem.release() {
    when (this) {
        is AcpWorkGroupItemImpl -> release()
        is AcpReasoningItemImpl -> release()
        else -> Unit
    }
}
