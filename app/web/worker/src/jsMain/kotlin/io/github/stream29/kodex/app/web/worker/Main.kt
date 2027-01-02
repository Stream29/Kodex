package io.github.stream29.kodex.app.web.worker

import io.github.stream29.kodex.frontend.webshell.encodeUriComponentUtf8
import io.github.stream29.kodex.frontend.webshell.shellCacheNames

public actual fun main() {
    val rawScope = SwSelf.registration?.scope?.takeIf { it.isNotEmpty() } ?: SwSelf.location.href
    val scopeUrl = SwUrl("./", rawScope)
    val scopeHref = scopeUrl.href
    val scopePath = scopeUrl.pathname
    val cacheNames = shellCacheNames(scopePath)
    val store = SwShellStore(
        scopeUrl = scopeUrl,
        scopeHref = scopeHref,
        scopePath = scopePath,
        encodedScopeKey = encodeUriComponentUtf8(scopePath),
        objectsCacheName = cacheNames.objects,
        metaCacheName = cacheNames.meta,
    )
    val runtime = SwRuntime(store)

    SwSelf.addEventListener("install") { _ ->
        // Keep default lifecycle; never call skipWaiting() or download large bundles on install.
    }
    SwSelf.addEventListener("activate") { event ->
        runtime.onActivate(event)
    }
    SwSelf.addEventListener("fetch") { event ->
        runtime.onFetch(event)
    }
    SwSelf.addEventListener("push") { event ->
        runtime.onPush(event)
    }
    SwSelf.addEventListener("notificationclick") { event ->
        runtime.onNotificationClick(event)
    }
    SwSelf.addEventListener("message") { event ->
        runtime.onMessage(event)
    }
}
