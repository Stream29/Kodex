@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.terminal.ScriptRunService

internal fun CloudBusinessRoutes.registerEnvironmentTerminalDomains(
    terminals: ScriptRunService,
) {
    stream(G.listEnvironmentTerminalsFlow) { _, body ->
        terminals.observeList(body.environmentName, body.agentId)
    }
    stream(G.followEnvironmentTerminalOutput) { p, _ -> terminals.follow(p.ref, p.offset) }
    unary(G.killEnvironmentTerminal) { p, _ -> daemon { terminals.kill(identity.host, p.ref) } }
}
