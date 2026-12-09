package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.cli.history.HistoryDisclosureState

@Composable
internal fun ComposeReasoningHeading(
    expanded: Boolean,
    toggleExpanded: () -> Unit,
    heading: @Composable () -> Unit,
) {
    LocalHistoryFrameState.current?.kind = HistoryFrameKind.Reasoning
    val disclosure = if (expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed
    CompactTextButton(
        toggleExpanded,
        Modifier.fillMaxWidth().semantics { stateDescription = disclosure.name },
    ) {
        HistoryDisclosureIndicator(disclosure, MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.weight(1f).padding(start = 4.dp)) {
            CompositionLocalProvider(LocalInsideGroupHeading provides true, LocalInsideReasoningHeading provides true) {
                heading()
            }
        }
    }
}

@Composable
internal fun HistoryReasoningDetail(text: String) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxWidth()
            .historyVerticalGuideLine(
                color = colors.outlineVariant.copy(alpha = HistoryGuideLineAlpha),
                xOffset = 13.5.dp,
                topInset = 2.dp,
                bottomInset = 2.dp,
            )
            .padding(start = 24.dp, end = 8.dp, top = 2.dp, bottom = 4.dp)
            .testTag("history-reasoning-guide"),
    ) {
        SelectionContainer {
            Text(
                text = text,
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
    }
}
