package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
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
internal fun ComposeStreamingReasoningHeading(title: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .testTag("history-streaming-reasoning-heading"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(20.dp * LocalDensity.current.fontScale),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                Modifier
                    .padding(start = 5.dp)
                    .size(6.dp)
                    .background(colors.outline, CircleShape),
            )
        }
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
internal fun ComposeStreamingMessageHeading(label: String, isCommentary: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .testTag(if (isCommentary) "history-streaming-commentary-heading" else "history-streaming-assistant-heading"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isCommentary) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurfaceVariant,
            ) {
                Text(
                    label,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        } else {
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = colors.onSurface,
            )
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
        AssistantMarkdownText(text)
    }
}
