package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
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
