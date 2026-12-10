@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.kauri.framework

import kotlinx.cinterop.*
import platform.AppKit.*
import platform.AppKit.NSApplicationActivationPolicy.NSApplicationActivationPolicyRegular
import platform.Foundation.*
import platform.WebKit.*
import platform.WebKit.WKNavigationActionPolicy.WKNavigationActionPolicyAllow
import platform.WebKit.WKNavigationActionPolicy.WKNavigationActionPolicyCancel
import platform.darwin.NSObject
import kotlin.math.roundToInt

internal actual fun isWindowThread(): Boolean = NSThread.isMainThread

private fun screens(): List<NSScreen> = NSScreen.screens.filterIsInstance<NSScreen>()

private fun CValue<NSRect>.workArea(primaryHeight: Double): DisplayWorkArea? = useContents {
    val width = size.width.roundToInt()
    val height = size.height.roundToInt()
    if (width <= 0 || height <= 0) null else DisplayWorkArea(
        WindowPosition(origin.x.roundToInt(), flipMacWindowY(primaryHeight, origin.y, size.height).roundToInt()),
        WindowSize(width, height),
    )
}

private class WindowDelegate(
    private val input: WebViewWindow,
    private val application: NSApplication,
    private val tracker: WindowGeometryTracker,
) : NSObject(), WKNavigationDelegateProtocol, WKUIDelegateProtocol, NSWindowDelegateProtocol {
    var finished = false
    var failure: Throwable? = null
    var running = false
    var loaded = false
    var nativeWindow: NSWindow? = null
    private var fullscreenTransitioning = false

    private fun readState(native: NSWindow) {
        tracker.observeState(WindowGeometryState(
            maximized = native.isZoomed(),
            minimized = native.isMiniaturized(),
            fullscreen = native.styleMask and NSWindowStyleMaskFullScreen != 0uL,
            fullscreenTransitioning = fullscreenTransitioning,
        ))
    }

    private fun observeFrame() {
        val native = nativeWindow ?: return
        readState(native)
        if (!tracker.canRecordNormalBounds) return
        val primaryHeight = screens().firstOrNull()?.frame?.useContents { size.height }
        native.frame.useContents {
            val width = size.width.roundToInt()
            val height = size.height.roundToInt()
            if (width > 0 && height > 0) tracker.observeNormalBounds(
                WindowSize(width, height),
                primaryHeight?.let {
                    WindowPosition(origin.x.roundToInt(), flipMacWindowY(it, origin.y, size.height).roundToInt())
                },
            )
        }
    }

    fun mapped() {
        tracker.mapped()
        nativeWindow?.let(::readState)
    }

    fun tick() {
        nativeWindow?.let(::readState)
        tracker.tick()
        if (input.closing) finish()
    }

    fun finish(error: Throwable? = null) {
        if (error != null && failure == null) failure = error
        if (finished) return
        finished = true
        nativeWindow?.close()
        if (running) {
            application.stop(null)
            NSEvent.otherEventWithType(
                NSEventTypeApplicationDefined, NSMakePoint(0.0, 0.0), 0u, 0.0,
                0, null, 0, 0, 0,
            )?.let { application.postEvent(it, true) }
        }
    }

    override fun windowWillClose(notification: NSNotification) {
        closeGeometry()
        nativeWindow = null
        finish()
    }

    fun closeGeometry() {
        nativeWindow?.let(::readState)
        tracker.close()
    }

    override fun windowDidMove(notification: NSNotification) = observeFrame()
    override fun windowDidResize(notification: NSNotification) = observeFrame()
    override fun windowDidEndLiveResize(notification: NSNotification) = observeFrame()
    override fun windowDidMiniaturize(notification: NSNotification) {
        nativeWindow?.let(::readState)
    }
    override fun windowDidDeminiaturize(notification: NSNotification) = observeFrame()

    override fun windowWillEnterFullScreen(notification: NSNotification) = beginFullscreenTransition()
    override fun windowWillExitFullScreen(notification: NSNotification) = beginFullscreenTransition()
    override fun windowDidEnterFullScreen(notification: NSNotification) = endFullscreenTransition()
    override fun windowDidExitFullScreen(notification: NSNotification) = endFullscreenTransition()
    override fun windowDidFailToEnterFullScreen(window: NSWindow) = endFullscreenTransition()
    override fun windowDidFailToExitFullScreen(window: NSWindow) = endFullscreenTransition()

    private fun beginFullscreenTransition() {
        fullscreenTransitioning = true
        nativeWindow?.let(::readState)
    }

    private fun endFullscreenTransition() {
        fullscreenTransitioning = false
        observeFrame()
    }

    override fun webView(
        webView: WKWebView,
        decidePolicyForNavigationAction: WKNavigationAction,
        decisionHandler: (WKNavigationActionPolicy) -> Unit,
    ) {
        val allowed = allowsDocument(decidePolicyForNavigationAction.request.URL?.absoluteString, input.origin)
        if (!allowed) blockedDocument(false)
        decisionHandler(if (allowed) WKNavigationActionPolicyAllow else WKNavigationActionPolicyCancel)
    }

    override fun webView(
        webView: WKWebView,
        createWebViewWithConfiguration: WKWebViewConfiguration,
        forNavigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures,
    ): WKWebView? {
        blockedDocument(true)
        return null
    }

    override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) {
        loaded = allowsDocument(webView.URL?.absoluteString, input.origin)
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
        if (!loaded && withError.code != NSURLErrorCancelled && !input.closing) {
            finish(IllegalStateException("Initial WebView navigation failed (${withError.code})"))
        }
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) {
        if (!loaded && withError.code != NSURLErrorCancelled && !input.closing) {
            finish(IllegalStateException("Initial WebView navigation failed (${withError.code})"))
        }
    }

    override fun webViewWebContentProcessDidTerminate(webView: WKWebView) {
        finish(IllegalStateException("WebView content process terminated"))
    }
}

internal actual fun runPlatformWindow(window: WebViewWindow) {
    val application = NSApplication.sharedApplication
    application.setActivationPolicy(NSApplicationActivationPolicyRegular)
    val screens = screens()
    val primaryHeight = screens.firstOrNull()?.frame?.useContents { size.height } ?: 0.0
    val workAreas = screens.mapNotNull { it.visibleFrame.workArea(primaryHeight) }
    val placement = resolveWindowPlacement(window.initialPlacement, workAreas, window.minSize)
    val delegate = WindowDelegate(window, application, window.geometryTracker(placement))
    var nativeWindow: NSWindow? = null
    var webView: WKWebView? = null
    var timer: NSTimer? = null
    try {
        val configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore()
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = true
        val width = placement.normalSize.width.toDouble()
        val height = placement.normalSize.height.toDouble()
        val native = NSWindow(
            contentRect = NSMakeRect(0.0, 0.0, width, height),
            styleMask = NSWindowStyleMaskTitled or NSWindowStyleMaskClosable or
                NSWindowStyleMaskMiniaturizable or NSWindowStyleMaskResizable,
            backing = NSBackingStoreBuffered,
            defer = false,
        )
        nativeWindow = native
        native.releasedWhenClosed = false
        native.title = window.title
        native.delegate = delegate
        delegate.nativeWindow = native
        window.minimumFor(placement)?.let { native.minSize = NSMakeSize(it.width.toDouble(), it.height.toDouble()) }
        val position = placement.normalPosition
        native.setFrame(NSMakeRect(
            position?.x?.toDouble() ?: 0.0,
            position?.let { flipMacWindowY(primaryHeight, it.y.toDouble(), height) } ?: 0.0,
            width, height,
        ), display = false)
        if (position == null) native.center()
        val content = checkNotNull(native.contentView)
        val view = WKWebView(content.bounds, configuration)
        webView = view
        view.autoresizingMask = NSViewWidthSizable or NSViewHeightSizable
        view.navigationDelegate = delegate
        view.UIDelegate = delegate
        content.addSubview(view)
        timer = NSTimer.timerWithTimeInterval(0.03, true) { delegate.tick() }
        NSRunLoop.mainRunLoop.addTimer(timer, NSRunLoopCommonModes)
        val address = checkNotNull(NSURL.URLWithString(window.url)) { "Invalid initial WebView address" }
        view.loadRequest(NSURLRequest.requestWithURL(address))
        if (!window.closing && !delegate.finished) {
            native.makeKeyAndOrderFront(null)
            if (placement.mode == WindowDisplayMode.Maximized) native.zoom(null)
            if (!delegate.finished) {
                delegate.mapped()
                application.activateIgnoringOtherApps(true)
                delegate.running = true
                application.run()
            }
        }
        delegate.failure?.let { throw it }
    } finally {
        delegate.running = false
        timer?.invalidate()
        delegate.closeGeometry()
        webView?.stopLoading()
        webView?.navigationDelegate = null
        webView?.UIDelegate = null
        nativeWindow?.contentView = null
        nativeWindow?.delegate = null
        nativeWindow?.close()
        delegate.nativeWindow = null
    }
}
