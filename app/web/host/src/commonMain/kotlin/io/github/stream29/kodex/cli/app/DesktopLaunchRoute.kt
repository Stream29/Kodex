package io.github.stream29.kodex.cli.app

import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingHandler
import io.ktor.server.routing.get

internal const val DesktopRelayLaunchRoute = "/launch"
internal const val DesktopConnectLaunchRoute = "$DesktopConnectPath/launch"
internal const val LinuxChromeLaunchRoute = "/kodex-launch"

// The configured relay and Connect & Sign In are mutually exclusive initial launches.
// Give either one the same Chrome app-mode path without adding a ticket exchange.
internal fun Route.getDesktopLaunch(path: String, body: RoutingHandler) {
    get(path, body)
    if (chromeAppSupported) get(LinuxChromeLaunchRoute, body)
}
