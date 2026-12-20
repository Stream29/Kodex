package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.sqrt

internal val LocalMermaidCache = staticCompositionLocalOf<MermaidCache?> { null }
internal val LocalEnlargeMermaid = compositionLocalOf<((String, FocusRequester) -> Unit)?> { null }

@Composable
internal fun rememberMermaidCache(): MermaidCache {
    val scope = rememberCoroutineScope()
    val cache = remember(scope) { MermaidCache(scope) }
    DisposableEffect(cache) {
        onDispose {
            cache.close()
            MermaidSandbox.close()
        }
    }
    return cache
}

internal data class MermaidKey(val source: String, val dark: Boolean, val dpr: Float)

internal fun isMermaidSourceError(code: String?): Boolean =
    code == "SYNTAX" || code == "INPUT_LIMIT"

internal fun isMermaidRetryableError(code: String?): Boolean =
    code != null && !isMermaidSourceError(code) && code != "RASTER_LIMIT"

/** Screen-local, on the Compose dispatcher. Only the sandbox owns the browser's render queue. */
internal class MermaidCache(
    private val scope: CoroutineScope,
    private val budget: Long = 32L * 1024 * 1024,
    private val render: suspend (String, Boolean, Float) -> MermaidPng = MermaidSandbox::renderPng,
) {
    private data class SizeKey(val source: String, val dark: Boolean, val simplified: Boolean)
    private val sizes = linkedMapOf<SizeKey, Size>()
    private val entries = linkedMapOf<MermaidKey, Entry>()
    private var active: Job? = null
    private var closed = false
    var decodedBytes = 0L
        private set

    internal class Entry(val key: MermaidKey) {
        var png by mutableStateOf<MermaidPng?>(null)
        var error by mutableStateOf<String?>(null)
        var readers = 0
        var visible = 0
        var deferred = false
        var job: Job? = null
        val bytes get() = png?.bitmap?.let { it.width.toLong() * it.height * 4 } ?: 0L
    }

    fun naturalSize(key: MermaidKey): Size? =
        sizes[SizeKey(key.source, key.dark, false)] ?: sizes[SizeKey(key.source, key.dark, true)]

    // Source rejections survive recycling and theme/DPR changes in the same bounded cache.
    fun sourceError(source: String): String? =
        entries.values.firstOrNull { it.key.source == source && isMermaidSourceError(it.error) }?.error

    inner class Subscription internal constructor(val entry: Entry, private var visible: Boolean) {
        fun retry() {
            if (!isMermaidRetryableError(entry.error)) return
            entry.error = null
            schedule()
        }

        fun setVisible(value: Boolean) {
            if (visible == value) return
            visible = value
            entry.visible += if (value) 1 else -1
            if (value) entry.deferred = false
            schedule()
        }

        fun release() {
            if (visible) entry.visible--
            val retainFailure = isMermaidSourceError(entry.error) || entry.error == "RASTER_LIMIT"
            if (--entry.readers == 0 && entry.png == null && !retainFailure) {
                entries.remove(entry.key)
                entry.job?.cancel()
            }
            schedule()
        }
    }

    fun subscribe(key: MermaidKey, visible: Boolean): Subscription {
        check(!closed)
        val entry = entries.remove(key) ?: Entry(key).also { it.error = sourceError(key.source) }
        entries[key] = entry
        entry.readers++
        if (visible) {
            entry.visible++
            entry.deferred = false
        }
        schedule()
        return Subscription(entry, visible)
    }

    private fun trim() {
        while (decodedBytes > budget || entries.size > 256) {
            val victim = entries.values.firstOrNull { it.readers == 0 }
                ?: entries.values.firstOrNull { decodedBytes > budget && it.visible == 0 && it.png != null }
                ?: break // All remaining images are in use. Never close a bitmap under a painter.
            decodedBytes -= victim.bytes
            victim.png = null
            victim.deferred = true
            if (victim.readers == 0) entries.remove(victim.key)
        }
    }

    private fun schedule() {
        if (closed) return
        trim()
        if (active != null) return
        fun pending(it: Entry) = it.png == null && it.error == null && it.readers > 0
        val entry = entries.values.firstOrNull { pending(it) && it.visible > 0 }
            ?: entries.values.firstOrNull { pending(it) && !it.deferred && decodedBytes < budget }
            ?: return
        val key = entry.key
        // Reclaim cold pixels before reducing the next raster's density. Unknown natural
        // dimensions are still bounded by the sandbox's per-image limits.
        val occupied = entries.values.sumOf { if (it.readers > 0 && (entry.visible == 0 || it.visible > 0)) it.bytes else 0L }
        val free = (budget - occupied).coerceAtLeast(0)
        val size = naturalSize(key)
        val pixels = if (size == null) 4_194_304f / (key.dpr * key.dpr) else size.width * size.height
        val density = minOf(key.dpr, sqrt(free.toFloat() / (4f * pixels)).coerceAtLeast(0.55f))
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = render(key.source, key.dark, density)
                if (entries[key] !== entry) return@launch
                val sizeKey = SizeKey(key.source, key.dark, result.simplified)
                sizes.remove(sizeKey)
                sizes[sizeKey] = Size(result.width, result.height)
                if (sizes.size > 256) sizes.remove(sizes.keys.first())
                entry.png = result
                decodedBytes += entry.bytes
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (entries[key] !== entry) return@launch
                val code = (error as? MermaidRenderException)?.code ?: "RENDER"
                entry.error = code
                if (isMermaidSourceError(code)) {
                    // Other variants can already be queued behind this render.
                    for (variant in entries.values) {
                        if (variant.key.source == key.source && variant.png == null) variant.error = code
                    }
                }
            }
        }
        active = job
        entry.job = job
        job.invokeOnCompletion {
            entry.job = null
            active = null
            if (it !is CancellationException || entries[key] !== entry) schedule()
        }
        job.start()
    }

    fun close() {
        closed = true
        active?.cancel()
        entries.values.forEach { it.png = null }
        entries.clear()
        sizes.clear()
        decodedBytes = 0
    }
}
