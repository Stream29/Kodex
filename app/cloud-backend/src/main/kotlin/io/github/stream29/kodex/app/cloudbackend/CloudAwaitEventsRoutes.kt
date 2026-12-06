package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes

internal fun CloudBusinessRoutes.registerAwaitEventDomain(coordinator: AwaitEventsCoordinator) {
    stream(GlobalBusinessRoutes.awaitEvents) { _, request -> coordinator.open(request) }
}
