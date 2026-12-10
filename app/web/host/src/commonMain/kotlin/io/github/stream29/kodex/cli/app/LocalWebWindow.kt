package io.github.stream29.kodex.cli.app

import dev.kauri.framework.WebViewWindow
import dev.kauri.framework.WindowPlacement
import dev.kauri.framework.WindowSize
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.externalurl.openExternalUrl
import io.github.stream29.kodex.utils.localstorage.openClientLocalStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull

internal expect val defaultLocalAppEngine: LocalAppEngine
internal expect val chromeAppSupported: Boolean
internal expect suspend fun withChromeApp(stopRequested: () -> Boolean, block: suspend (suspend (String) -> Int) -> Int): Int

public actual fun resolveLocalAppEngine(requested: LocalAppEngine): LocalAppEngine {
    val resolved = if (requested == LocalAppEngine.Default) defaultLocalAppEngine else requested
    require(resolved != LocalAppEngine.Chrome || chromeAppSupported) {
        "The Chrome application engine is supported only on Linux."
    }
    return resolved
}

public actual suspend fun runLocalWebFrontend(
    url: String,
    window: Boolean,
    stopRequested: () -> Boolean,
    engine: LocalAppEngine,
): Int = withLocalWebFrontend(window, stopRequested, engine) { open -> open(url) }

public actual suspend fun withLocalWebFrontend(
    window: Boolean,
    stopRequested: () -> Boolean,
    engine: LocalAppEngine,
    block: suspend (open: suspend (String) -> Int) -> Int,
): Int = if (window && resolveLocalAppEngine(engine) == LocalAppEngine.Chrome) {
    withChromeApp(stopRequested, block)
} else {
    block { url -> openSystemFrontend(url, window, stopRequested) }
}

@OptIn(FlowPreview::class)
private suspend fun openSystemFrontend(url: String, window: Boolean, stopRequested: () -> Boolean): Int = coroutineScope {
    if (!window) {
        when (val opened = openExternalUrl(url)) {
            OpenExternalUrlResult.Started ->
                println("Kodex Web frontend is serving until Ctrl+C. Closing the browser does not stop this host or backend.")
            is OpenExternalUrlResult.Failed -> error(opened.message)
        }
        while (!stopRequested()) delay(100)
        130
    } else {
        val store = openClientLocalStore()
        try {
            val repository = DesktopWindowStateRepository(store)
            val initialPlacement = withContext(Dispatchers.Default) { repository.load() }
            val placement = MutableStateFlow<WindowPlacement?>(null)
            val frontend = WebViewWindow(
                url,
                "Kodex",
                initialPlacement = initialPlacement,
                minSize = WindowSize(640, 480),
                onPlacementChange = { placement.value = it },
            )
            val signals = launch(Dispatchers.Default) {
                while (!stopRequested()) delay(50)
                frontend.requestClose()
            }
            var savedPlacement: WindowPlacement? = null
            suspend fun persist(latest: WindowPlacement) {
                if (latest != savedPlacement && repository.save(latest)) savedPlacement = latest
            }
            val writer = launch(Dispatchers.Default) {
                placement.filterNotNull().debounce(250).collect { latest ->
                    // Finish any in-flight write and update savedPlacement before shutdown can flush.
                    withContext(NonCancellable) { persist(latest) }
                }
            }
            try {
                frontend.run()
            } finally {
                withContext(NonCancellable + Dispatchers.Default) {
                    signals.cancelAndJoin()
                    writer.cancelAndJoin()
                    placement.value?.let { persist(it) }
                }
            }
            if (stopRequested()) 130 else 0
        } finally {
            withContext(NonCancellable + Dispatchers.Default) { store.close() }
        }
    }
}
