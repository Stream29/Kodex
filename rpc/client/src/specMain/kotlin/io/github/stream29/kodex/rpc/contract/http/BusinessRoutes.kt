package io.github.stream29.kodex.rpc.contract.http

/** Information for explicit route registration and trusted desktop relay allowlists. */
public object BusinessRoutes {
    public val all: List<BusinessHttpRoute<*, *, *>> =
        GlobalBusinessRoutes.all + AgentBusinessRoutes.all + AcpBusinessRoutes.all
}
