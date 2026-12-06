package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

public enum class AcpStreamStatus { Loading, Connecting, Live, Reconnecting }

public data class AcpComposerDraft(
    public val text: String = "",
    public val images: List<AcpPromptPart.Image> = emptyList(),
    public val revision: Long = 0,
)

public data class AcpSessionTabState(
    public val session: AcpSessionSummary? = null,
    public val timeline: List<AcpTimelineItem> = emptyList(),
    public val draft: AcpComposerDraft = AcpComposerDraft(),
    public val streamStatus: AcpStreamStatus = AcpStreamStatus.Loading,
    public val streamError: String? = null,
    public val actionError: String? = null,
    public val submitting: Boolean = false,
    public val stopping: Boolean = false,
    public val configuring: Boolean = false,
    public val liveMessageText: String = "",
    public val liveThoughtText: String = "",
)

/**
 * Owns one session ID, a bounded window of persisted records, and the local composer draft.
 * Opening only reads. Stream reconnection resumes after the last consumed record and never
 * replays writes. Closing releases local work without stopping the remote session.
 */
public interface AcpSessionTabViewModel : AutoCloseable {
    public val sessionId: AcpSessionId
    public val state: StateFlow<AcpSessionTabState>
    public fun setDraftText(text: String)
    public fun setDraftImages(images: List<AcpPromptPart.Image>)

    /**
     * Submits the exact draft once. Pass the observed [expectedQuestion] when answering, or null
     * for a normal prompt. The same endpoint handles both; ACP runtime routes the answer directly
     * instead of queueing it. An obsolete question or composer revision is not sent.
     */
    public fun submitPrompt(
        expectedRevision: Long,
        expectedQuestion: AcpSessionStateValue.AwaitingAnswer? = null,
    )
    public fun stopSession()
    /** Selects an advertised value by schema ID (including Model, Mode, and Thought Level). */
    public fun setSessionConfig(configId: String, value: String)
    public fun renameSession(title: String)
    public fun setArchived(archived: Boolean)

    /** Applies fields from a successful metadata write without replacing live runtime state. */
    public fun applySessionMetadata(updatedAt: Instant, title: String? = null, archived: Boolean? = null)
}

/** Call intents on the serial frontend scope, which also owns observation and commands. */
public expect fun createAcpSessionTabViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    sessionId: AcpSessionId,
): AcpSessionTabViewModel
