package io.github.stream29.kodex.frontend.component.history.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.openai.ContentItem

public const val EmptyUserHistoryMessage: String = "[Empty user message]"
public expect fun StableUserMessage.subagentHistoryTitle(): String?

/** Pure history visibility: both text kinds must be nonblank (never trimmed); every image is visible. */
public expect fun ContentItem.isVisibleHistoryPart(): Boolean

/**
 * Pure display label, without fetching or decoding. Returns null exactly for a case-insensitive
 * `data:` prefix, even for invalid data; the receiver retains the original imageUrl.
 * Otherwise returns `Image: <reference> <detail>` with lowercase detail or `auto` if absent.
 * For imageUrl.length > 160, the reference is imageUrl.take(157) plus `...`; otherwise it is unchanged.
 */
public expect fun ContentItem.InputImage.historyReferenceLabelOrNull(): String?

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

/**
 * Shared message composition from its real typed event, without a flattened history cache.
 * Slots own only heading/body typography and measurement; supporting text marks developer content.
 * Inline media references are bounded, not decoded or fetched as arbitrary external URLs.
 */
@Composable
public expect fun HistoryMessageContent(
    event: HistoryMessageEvent,
    heading: @Composable (String) -> Unit = { UiText(it, UiTextRole.Title, maximumLines = 1) },
    body: @Composable (String, supporting: Boolean) -> Unit = { text, supporting ->
        UiProse(text, if (supporting) UiTextRole.Supporting else UiTextRole.Body)
    },
    assistantBody: @Composable (String) -> Unit = { text -> body(text, false) },
    renderer: HistoryContentRenderer? = null,
): Unit
