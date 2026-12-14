package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import kotlin.time.Duration

public const val EmptyUserHistoryMessage: String = "[Empty user message]"
public expect fun StableUserMessage.subagentHistoryTitle(): String?
public expect fun subagentCardTitle(child: AgentId, name: String?, completed: Boolean): String

/** Main-history subagent navigation bound to one captured [AgentHistoryViewModel], decoupled from History Index. */
public class HistorySubagentNavigation(
    public val history: AgentHistoryViewModel,
    public val enterChild: (generation: Long, rowKey: HistoryRowKey, child: AgentId) -> Unit,
)

/** Selected Agent's main-history subagent navigation, independent of the History Index sidebar. */
public val LocalHistorySubagentNavigation: ProvidableCompositionLocal<HistorySubagentNavigation?> =
    compositionLocalOf { null }

/** Authorize subagent Enter directly from the main History window without reading History Index. */
@Composable
public expect fun rememberMainHistorySubagentNavigation(
    history: AgentHistoryViewModel,
    child: AgentId,
    rowKey: HistoryRowKey,
    enter: (generation: Long, rowKey: HistoryRowKey, child: AgentId) -> Unit,
): (() -> Unit)?

/** Authorize subagent Enter from the currently loaded sparse Index window without paging backward. */
@Composable
public expect fun rememberSubagentHistoryNavigation(
    owner: HistoryIndexViewModel, child: AgentId, creationIndex: Int?,
    enter: (index: Int, generation: Long, revision: Long) -> Unit,
): (() -> Unit)?

/** Authorize subagent Enter (preserving exact ordinal) from the currently loaded sparse Index window. */
@Composable
public expect fun rememberSubagentHistoryRowNavigation(
    owner: HistoryIndexViewModel, child: AgentId, creationIndex: Int?,
    enter: (index: Int, ordinal: Int, generation: Long, revision: Long) -> Unit,
): (() -> Unit)?

/**
 * Shared message composition from its real typed event, without a flattened history cache.
 * Slots own only heading/body typography and measurement; supporting text marks developer content.
 * Inline media references are bounded, not decoded or fetched as arbitrary external URLs.
 */
@Composable
public expect fun HistoryMessageContent(
    event: AgentCommit.ConversationMessage,
    heading: @Composable (String) -> Unit = { UiText(it, UiTextRole.Title, maximumLines = 1) },
    body: @Composable (String, supporting: Boolean) -> Unit = { text, supporting ->
        UiProse(text, if (supporting) UiTextRole.Supporting else UiTextRole.Body)
    },
    assistantBody: @Composable (String) -> Unit = { text -> body(text, false) },
    renderer: HistoryContentRenderer? = null,
    creationIndex: Int? = null,
    childName: String? = null,
    elapsed: Duration? = null,
): Unit
