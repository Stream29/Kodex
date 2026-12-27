package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.web.renderer.ui.warning
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToast
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity

@Composable
public actual fun FrontendToastOverlay(toasts: List<FrontendToast>, dismiss: (Long) -> Unit, modifier: Modifier) {
    if (toasts.isEmpty()) return
    BoxWithConstraints(modifier, contentAlignment = Alignment.TopEnd) {
        val space = WorkspaceToolSpace(constraints.maxWidth, LocalDensity.current)
        val horizontal = space.capacity == 0
        ToastList(toasts, dismiss, Modifier.padding(
            top = 52.dp + if (horizontal) ToolRowHeight else 0.dp,
            end = 12.dp + if (horizontal) 0.dp else ToolRailWidth,
            start = 12.dp, bottom = 12.dp,
        ).heightIn(max = maxHeight / 2))
    }
}

@Composable
private fun ToastList(toasts: List<FrontendToast>, dismiss: (Long) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.widthIn(max = 380.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (toast in toasts) key(toast.id) {
            val accent = when (toast.severity) {
                FrontendToastSeverity.Info -> colors.primary
                FrontendToastSeverity.Warning -> colors.warning
                FrontendToastSeverity.Error -> colors.error
            }
            Surface(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.75f)),
                shadowElevation = 6.dp,
            ) {
                Row(
                    Modifier.height(IntrinsicSize.Min),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(3.dp).fillMaxHeight().background(accent))
                    Row(
                        Modifier.padding(start = 12.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            toast.message,
                            Modifier.weight(1f, fill = false).padding(vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        CompactTextButton(
                            onClick = { dismiss(toast.id) },
                            colors = ButtonDefaults.textButtonColors(contentColor = colors.primary),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text("Dismiss", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}
