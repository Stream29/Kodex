package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity

@Composable
public actual fun FrontendToastOverlay(toasts: List<FrontendToast>, dismiss: (Long) -> Unit, modifier: Modifier) {
    if (toasts.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.widthIn(max = 380.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (toast in toasts) key(toast.id) {
            val accent = when (toast.severity) {
                FrontendToastSeverity.Info -> colors.primary
                FrontendToastSeverity.Warning -> colors.tertiary
                FrontendToastSeverity.Error -> colors.error
            }
            Surface(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = colors.surfaceContainerHigh,
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, accent),
            ) {
                Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(toast.message, Modifier.weight(1f, fill = false).padding(vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { dismiss(toast.id) }) { Text("Dismiss") }
                }
            }
        }
    }
}
