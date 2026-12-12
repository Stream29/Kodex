package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import kotlinx.coroutines.flow.Flow

public expect fun httpStatelessAgentBusiness(client: BusinessHttpClient): StatelessAgentBusiness

public expect fun httpStatelessSessionBusiness(client: BusinessHttpClient): StatelessSessionBusiness

/**
 * Emits only the ordered deltas of [start]'s flow, resuming gaps and disconnects at the next
 * unapplied offset. A clean end completes the flow once it has applied the initial replay range
 * advertised by that attempt's snapshot. The collector owns the flow's identity and must cancel
 * on replacement.
 * Retirement, lost retention, and exhausted recovery propagate for Head/TurnState reconciliation.
 */
public expect fun StatelessAgentBusiness.followStreamingContent(
    agentId: AgentId, start: StreamingCursor,
): Flow<StreamingContentFrame.Delta>
