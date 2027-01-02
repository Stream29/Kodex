@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.visibleUpdatedAt
import io.github.stream29.kodex.app.web.renderer.ui.LocalBrowserFocusHost
import io.github.stream29.kodex.app.web.renderer.ui.isBrowserDocumentHidden
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.CatalogAge
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.catalogAge
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.*
import org.w3c.dom.events.Event
import kotlin.math.ceil
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.DurationUnit
import kotlin.time.Instant

private fun isCatalogPageVisible(): Boolean = !isBrowserDocumentHidden()

internal class CatalogClock(
    val visibleKeys: State<Set<Any>>,
    val period: State<CoroutineScope?>,
)

@Composable
internal fun rememberCatalogClock(list: LazyListState): CatalogClock {
    val host = LocalBrowserFocusHost.current
    val parent = rememberCoroutineScope()
    val period = remember(host) { mutableStateOf<CoroutineScope?>(null) }
    if (host != null) {
        DisposableEffect(host) {
            // Cancel in the event handler: a hidden page may not receive another frame.
            fun reset(visible: Boolean) {
                period.value?.cancel()
                period.value = if (visible) {
                    CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext.job))
                } else null
            }
            val refresh: (Event) -> Unit = { reset(isCatalogPageVisible()) }
            val hide: (Event) -> Unit = { reset(false) }
            document.addEventListener("visibilitychange", refresh)
            window.addEventListener("pageshow", refresh)
            window.addEventListener("pagehide", hide)
            reset(isCatalogPageVisible())
            onDispose {
                document.removeEventListener("visibilitychange", refresh)
                window.removeEventListener("pageshow", refresh)
                window.removeEventListener("pagehide", hide)
                reset(false)
            }
        }
    }
    return remember(list, period) {
        val keys = derivedStateOf(structuralEqualityPolicy<Set<Any>>()) {
            val layout = list.layoutInfo
            buildSet {
                val start = layout.viewportStartOffset
                val end = layout.viewportEndOffset
                if (end > start && layout.viewportSize.width > 0) {
                    for (item in layout.visibleItemsInfo) {
                        if (item.size > 0 && item.offset < end && item.offset + item.size > start) add(item.key)
                    }
                }
            }
        }
        CatalogClock(keys, period)
    }
}

@Composable
internal fun CatalogClock.sidebarRelativeTime(summary: AgentSummary, rowKey: String): String? {
    val timestamp = summary.visibleUpdatedAt() ?: return null
    val visible by remember(this, rowKey) { derivedStateOf { rowKey in visibleKeys.value } }
    val scope = if (visible) period.value else null
    if (scope == null) return timestamp.sidebarTime(Clock.System.now()).first
    val text = remember(rowKey, timestamp, scope) { mutableStateOf(timestamp.sidebarTime(Clock.System.now()).first) }
    DisposableEffect(text) {
        val job = scope.launch {
            while (isActive) {
                val (label, next) = timestamp.sidebarTime(Clock.System.now())
                if (label != text.value) text.value = label
                val remaining = next - Clock.System.now()
                if (remaining.isPositive()) {
                    delay(ceil(remaining.coerceAtMost(1.minutes).toDouble(DurationUnit.MILLISECONDS)).toLong())
                }
            }
        }
        onDispose { job.cancel() }
    }
    return text.value
}

private fun Instant.sidebarTime(now: Instant): Pair<String, Instant> =
    when (val age = catalogAge(this, now)) {
        CatalogAge.Now -> "Now" to (this + 1.minutes)
        is CatalogAge.Minutes -> "${age.count}m" to (this + (age.count + 1).minutes)
        is CatalogAge.Hours -> "${age.count}h" to (this + (age.count + 1).hours)
        is CatalogAge.Days -> {
            val years = age.count / 365
            if (years == 0L) "${age.count}d" to (this + (age.count + 1).days)
            else "${years}y" to (this + ((years + 1) * 365).days)
        }
    }
