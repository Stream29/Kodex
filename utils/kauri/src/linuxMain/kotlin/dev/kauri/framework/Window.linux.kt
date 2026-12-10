@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package dev.kauri.framework

import dev.kauri.gtk.*
import kotlinx.cinterop.*
import platform.posix.*
import kotlin.native.CpuArchitecture
import kotlin.native.Platform
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds

internal actual fun isWindowThread(): Boolean =
    syscall(if (Platform.cpuArchitecture == CpuArchitecture.X64) 186L else 178L).toInt() == getpid()

private const val GDK_WINDOW_STATE_WITHDRAWN = 0x01u
private const val GDK_WINDOW_STATE_ICONIFIED = 0x02u
private const val GDK_WINDOW_STATE_MAXIMIZED = 0x04u
private const val GDK_WINDOW_STATE_FULLSCREEN = 0x10u
// GDK_WINDOW_STATE_TILED and the four directional tiled flags (not the interleaved resizable flags).
private const val GDK_WINDOW_STATE_TILED_MASK = 0xAB00u

private fun gtkWorkAreas(display: CPointer<GdkDisplay>?): List<DisplayWorkArea> = memScoped {
    if (display == null) return@memScoped emptyList()
    val areas = mutableListOf<DisplayWorkArea>()
    val rect = alloc<GdkRectangle>()
    repeat(Gtk.gdk_display_get_n_monitors(display)) { index ->
        val monitor = Gtk.gdk_display_get_monitor(display, index) ?: return@repeat
        Gtk.gdk_monitor_get_workarea(monitor, rect.ptr)
        if (rect.width > 0 && rect.height > 0) {
            val area = DisplayWorkArea(WindowPosition(rect.x, rect.y), WindowSize(rect.width, rect.height))
            if (Gtk.gdk_monitor_is_primary(monitor) != 0) areas.add(0, area) else areas.add(area)
        }
    }
    areas
}

private class GtkWindow(val input: WebViewWindow) {
    private val display = Gtk.gdk_display_get_default()
    private val supportsGlobalPosition = when (display?.let { Gtk.g_type_name_from_instance(it)?.toKString() }) {
        "GdkX11Display" -> true
        "GdkWaylandDisplay" -> false
        else -> false
    }
    val placement = resolveWindowPlacement(
        if (supportsGlobalPosition) input.initialPlacement else input.initialPlacement.copy(normalPosition = null),
        gtkWorkAreas(display), input.minSize,
    )
    private val tracker = input.geometryTracker(placement)
    private var waitingForMaximize: TimeSource.Monotonic.ValueTimeMark? = null
    private var sampleBounds = false

    var widget: CPointer<GtkWidget>? = null
    var view: CPointer<WebKitWebView>? = null
    var destroyed = false
    var loaded = false
    var failure: Throwable? = null
    val signals = mutableListOf<Pair<COpaquePointer, ULong>>()

    fun restore(widget: CPointer<GtkWidget>) {
        val size = placement.normalSize
        Gtk.gtk_window_set_default_size(widget.reinterpret(), size.width, size.height)
        input.minimumFor(placement)?.let { Gtk.gtk_widget_set_size_request(widget, it.width, it.height) }
        placement.normalPosition?.let { Gtk.gtk_window_move(widget.reinterpret(), it.x, it.y) }
        if (placement.mode == WindowDisplayMode.Maximized) Gtk.gtk_window_maximize(widget.reinterpret())
    }

    fun mapped() {
        if (placement.mode == WindowDisplayMode.Maximized) waitingForMaximize = TimeSource.Monotonic.markNow()
        tracker.mapped()
    }

    private fun refreshState(): Boolean {
        val native = widget?.let { Gtk.gtk_widget_get_window(it) } ?: return false
        val flags = Gtk.gdk_window_get_state(native)
        val maximized = flags and GDK_WINDOW_STATE_MAXIMIZED != 0u
        val mapped = flags and GDK_WINDOW_STATE_WITHDRAWN == 0u
        // Mapping and maximizing are separate compositor operations. Ignore the initial normal
        // configure until the maximize arrives, but allow a compositor that declines it.
        waitingForMaximize?.let {
            if (maximized || it.elapsedNow() >= 1.seconds) waitingForMaximize = null
        }
        tracker.observeState(WindowGeometryState(
            maximized = maximized,
            minimized = flags and GDK_WINDOW_STATE_ICONIFIED != 0u,
            fullscreen = flags and GDK_WINDOW_STATE_FULLSCREEN != 0u,
            fullscreenTransitioning = !mapped || waitingForMaximize != null,
            tiled = !maximized && flags and GDK_WINDOW_STATE_TILED_MASK != 0u,
        ))
        return tracker.canRecordNormalBounds
    }

    fun geometryEvent(configure: Boolean) {
        if (!refreshState()) sampleBounds = false
        else if (configure) sampleBounds = true
    }

    private fun updateBounds() {
        if (refreshState() && sampleBounds) {
            val native = widget?.reinterpret<dev.kauri.gtk.GtkWindow>() ?: return
            memScoped {
                val width = alloc<IntVar>()
                val height = alloc<IntVar>()
                Gtk.gtk_window_get_size(native, width.ptr, height.ptr)
                if (width.value > 0 && height.value > 0) {
                    val position = if (!supportsGlobalPosition) null else {
                        val x = alloc<IntVar>()
                        val y = alloc<IntVar>()
                        Gtk.gtk_window_get_position(native, x.ptr, y.ptr)
                        WindowPosition(x.value, y.value)
                    }
                    tracker.observeNormalBounds(WindowSize(width.value, height.value), position)
                }
            }
        }
        sampleBounds = false
    }

    fun tickGeometry() {
        updateBounds()
        tracker.tick()
    }

    fun closeGeometry() {
        if (!destroyed) updateBounds()
        tracker.close()
    }

    fun failed(error: Throwable) { if (failure == null) failure = error }

    fun connect(
        instance: COpaquePointer, name: String, callback: CPointer<CFunction<() -> Unit>>,
        data: COpaquePointer, after: Boolean = false,
    ) {
        val id = memScoped { Gtk.g_signal_connect_data(instance, name.cstr.ptr, callback, data, null, if (after) 1 else 0) }
        check(id != 0uL) { "Cannot register native window signal" }
        signals.add(instance to id)
    }
}

private fun state(data: COpaquePointer?) = checkNotNull(data).asStableRef<GtkWindow>().get()

private fun onDestroy(widget: CPointer<GtkWidget>?, data: COpaquePointer?) {
    val state = state(data)
    state.destroyed = true
    state.closeGeometry()
    if (Gtk.gtk_main_level() > 0u) Gtk.gtk_main_quit()
}

private fun onTick(data: COpaquePointer?): Int {
    val state = state(data)
    try {
        if (state.destroyed) return 1
        if (state.input.closing || state.failure != null) {
            state.closeGeometry()
            state.widget?.let { Gtk.gtk_widget_destroy(it) }
        } else state.tickGeometry()
    } catch (error: Throwable) {
        state.failed(error)
        if (Gtk.gtk_main_level() > 0u) Gtk.gtk_main_quit()
    }
    return 1
}

private fun onConfigure(widget: CPointer<GtkWidget>?, event: CPointer<GdkEvent>?, data: COpaquePointer?): Int {
    val state = state(data)
    runCatching { state.geometryEvent(configure = true) }.onFailure(state::failed)
    return 0
}

private fun onWindowState(widget: CPointer<GtkWidget>?, event: CPointer<GdkEvent>?, data: COpaquePointer?): Int {
    val state = state(data)
    runCatching { state.geometryEvent(configure = false) }.onFailure(state::failed)
    return 0
}

private fun onDelete(widget: CPointer<GtkWidget>?, event: CPointer<GdkEvent>?, data: COpaquePointer?): Int {
    val state = state(data)
    runCatching { state.closeGeometry() }.onFailure(state::failed)
    return 0
}

private fun onEditingKey(widget: CPointer<GtkWidget>?, event: CPointer<GdkEvent>?, data: COpaquePointer?): Int {
    val state = state(data)
    if (event == null || state.destroyed || state.input.closing) return 0
    return try {
        val view = state.view ?: return 0
        if (Gtk.gtk_widget_has_focus(view.reinterpret()) == 0) return 0
        memScoped {
            val key = alloc<UIntVar>()
            val modifiers = alloc<UIntVar>()
            if (Gtk.gdk_event_get_keyval(event, key.ptr) == 0 || Gtk.gdk_event_get_state(event, modifiers.ptr) == 0) return 0
            val command = gtkEditingShortcut(key.value, modifiers.value) ?: return 0
            val editor = Gtk.webkit_web_view_get_editor_state(view) ?: return 0
            val available = when (command) {
                GtkEditingCommand.Undo -> Gtk.webkit_editor_state_is_undo_available(editor)
                GtkEditingCommand.Redo -> Gtk.webkit_editor_state_is_redo_available(editor)
            }
            if (available == 0) return 0
            Gtk.webkit_web_view_execute_editing_command(view, command.name.cstr.ptr)
            1
        }
    } catch (error: Throwable) {
        state.failed(error)
        0
    }
}

private fun onPolicy(
    view: CPointer<WebKitWebView>?, decision: CPointer<WebKitPolicyDecision>?, kind: Int, data: COpaquePointer?,
): Int {
    val state = state(data)
    return try {
        val popup = kind == WEBKIT_NEW_WINDOW
        val foreign = kind == WEBKIT_NAVIGATION && !allowsDocument(
            Gtk.webkit_uri_request_get_uri(Gtk.webkit_navigation_policy_decision_get_request(decision?.reinterpret()))?.toKString(),
            state.input.origin,
        )
        if (popup || foreign) {
            blockedDocument(popup)
            Gtk.webkit_policy_decision_ignore(decision)
            1
        } else 0
    } catch (error: Throwable) {
        state.failed(error)
        Gtk.webkit_policy_decision_ignore(decision)
        1
    }
}

private fun onLoadChanged(view: CPointer<WebKitWebView>?, event: Int, data: COpaquePointer?) {
    val state = state(data)
    if (event == WEBKIT_LOAD_FINISHED &&
        allowsDocument(Gtk.webkit_web_view_get_uri(view)?.toKString(), state.input.origin)) state.loaded = true
}

private fun onLoadFailed(
    view: CPointer<WebKitWebView>?, event: Int, uri: CPointer<ByteVar>?, error: CPointer<GError>?, data: COpaquePointer?,
): Int {
    val state = state(data)
    val cancelled = error != null &&
        ((error.pointed.domain == Gtk.webkit_network_error_quark() && error.pointed.code == WEBKIT_CANCELLED) ||
            (error.pointed.domain == Gtk.webkit_policy_error_quark() && error.pointed.code == WEBKIT_POLICY_INTERRUPTED))
    if (!state.loaded && !state.input.closing && !cancelled) {
        state.failed(IllegalStateException("Initial WebView navigation failed"))
    }
    return 1
}

private const val WEBKIT_NAVIGATION = 0
private const val WEBKIT_NEW_WINDOW = 1
private const val WEBKIT_LOAD_FINISHED = 3
private const val WEBKIT_CANCELLED = 302
private const val WEBKIT_POLICY_INTERRUPTED = 102

internal fun needsGtkLanguageFallback(language: String?): Boolean =
    language?.substringBefore('.')?.substringBefore('@') in setOf("C", "POSIX")

private fun onProcessTerminated(view: CPointer<WebKitWebView>?, reason: Int, data: COpaquePointer?) {
    state(data).failed(IllegalStateException("WebView content process terminated"))
}

private fun onCreate(
    view: CPointer<WebKitWebView>?, action: CPointer<WebKitNavigationAction>?, data: COpaquePointer?,
): CPointer<GtkWidget>? {
    blockedDocument(true)
    return null
}

internal actual fun runPlatformWindow(window: WebViewWindow) {
    check(Gtk.gtk_init_check(null, null) != 0) { "Cannot initialize GTK display" }
    val state = GtkWindow(window)
    val reference = StableRef.create(state)
    var context: CPointer<WebKitWebContext>? = null
    var timer = 0u
    try {
        val widget = checkNotNull(Gtk.gtk_window_new(0))
        state.widget = widget
        Gtk.g_object_ref_sink(widget)
        memScoped { Gtk.gtk_window_set_title(widget.reinterpret(), window.title.cstr.ptr) }
        state.restore(widget)
        context = checkNotNull(Gtk.webkit_web_context_new_ephemeral())
        if (needsGtkLanguageFallback(Gtk.g_get_language_names()?.pointed?.value?.toKString())) {
            memScoped {
                val languages = allocArray<CPointerVar<ByteVar>>(2)
                languages[0] = "en".cstr.ptr
                languages[1] = null
                Gtk.webkit_web_context_set_preferred_languages(context, languages)
            }
        }
        val child = checkNotNull(Gtk.webkit_web_view_new_with_context(context))
        val view = child.reinterpret<WebKitWebView>()
        state.view = view
        Gtk.g_object_ref_sink(view)
        Gtk.gtk_container_add(widget.reinterpret(), child)
        Gtk.webkit_settings_set_javascript_can_open_windows_automatically(Gtk.webkit_web_view_get_settings(view), 1)
        val data = reference.asCPointer()
        state.connect(widget, "destroy", staticCFunction(::onDestroy).reinterpret(), data)
        state.connect(widget, "configure-event", staticCFunction(::onConfigure).reinterpret(), data)
        state.connect(widget, "window-state-event", staticCFunction(::onWindowState).reinterpret(), data)
        state.connect(widget, "delete-event", staticCFunction(::onDelete).reinterpret(), data)
        state.connect(view, "decide-policy", staticCFunction(::onPolicy).reinterpret(), data)
        state.connect(view, "create", staticCFunction(::onCreate).reinterpret(), data)
        state.connect(view, "load-changed", staticCFunction(::onLoadChanged).reinterpret(), data)
        state.connect(view, "load-failed", staticCFunction(::onLoadFailed).reinterpret(), data)
        state.connect(view, "web-process-terminated", staticCFunction(::onProcessTerminated).reinterpret(), data)
        // Let WebKit and its input method handle the event first; only fill an unhandled editing shortcut.
        state.connect(widget, "key-press-event", staticCFunction(::onEditingKey).reinterpret(), data, after = true)
        timer = Gtk.g_timeout_add_full(0, 30u, staticCFunction(::onTick), data, null)
        check(timer != 0u) { "Cannot schedule native close polling" }
        if (!window.closing) {
            Gtk.gtk_widget_show_all(widget)
            if (!state.destroyed) {
                state.mapped()
                memScoped { Gtk.webkit_web_view_load_uri(view, window.url.cstr.ptr) }
                Gtk.gtk_main()
            }
        }
        state.failure?.let { throw it }
    } finally {
        if (timer != 0u) Gtk.g_source_remove(timer)
        state.closeGeometry()
        state.signals.asReversed().forEach { (instance, signal) ->
            if (Gtk.g_signal_handler_is_connected(instance, signal) != 0) {
                Gtk.g_signal_handler_disconnect(instance, signal)
            }
        }
        if (!state.destroyed) state.widget?.let { Gtk.gtk_widget_destroy(it) }
        state.view?.let { Gtk.g_object_unref(it) }
        state.widget?.let { Gtk.g_object_unref(it) }
        context?.let { Gtk.g_object_unref(it) }
        reference.dispose()
    }
}
