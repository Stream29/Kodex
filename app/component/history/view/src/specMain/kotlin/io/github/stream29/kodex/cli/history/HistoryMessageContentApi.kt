package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import kotlin.time.Duration

public const val EmptyUserHistoryMessage: String = "[Empty user message]"
public expect fun StableUserMessage.subagentHistoryTitle(): String?
public expect fun subagentCardTitle(child: AgentId, name: String?, completed: Boolean): String

/** Load the sparse Index creation row if it is older than the current Index window. */
@Composable
public expect fun rememberSubagentHistoryNavigation(
    owner: HistoryIndexViewModel, child: AgentId, creationIndex: Int?,
    enter: (index: Int, generation: Long, revision: Long) -> Unit,
): (() -> Unit)?

/** Load the sparse Index creation row (preserving exact ordinal) if it is older than the current Index window. */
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
