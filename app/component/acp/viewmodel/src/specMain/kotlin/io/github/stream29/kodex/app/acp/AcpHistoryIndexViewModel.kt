package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpCommitType
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/** Sparse oldest-first index; only user, assistant, plan, ask, and error commits are included. */
public data class AcpHistoryIndexWindow(public val entries: List<AcpHistoryIndexEntry> = emptyList())

public data class AcpHistoryIndexEntry(
    public val commitIndex: Int,
    public val type: AcpCommitType,
    public val summary: String,
    public val detail: String,
    public val createdAt: Instant,
)

public interface AcpHistoryIndexViewModel {
    public val window: StateFlow<AcpHistoryIndexWindow>
    public val loadState: StateFlow<AcpHistoryLoadState>
    public fun onRowVisible(commitIndex: Int)
    public fun checkOut(commitIndex: Int)
}
