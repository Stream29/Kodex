@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.terminal.TerminalService

internal fun CloudBusinessRoutes.registerEnvironmentTerminalDomains(
    terminals: TerminalService,
) {
    stream(G.listEnvironmentTerminalsFlow) { _, body ->
        val agentId = body.agentId
        if (agentId != null && !canSeeAgent(agentId)) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        terminals.observeList(body.environmentName, agentId)
    }
    stream(G.followEnvironmentTerminalOutput) { p, _ -> terminals.follow(p.ref, p.offset) }
    unary(G.killEnvironmentTerminal) { p, _ -> daemon { terminals.kill(identity.host, p.ref) } }
}
