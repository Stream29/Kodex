package io.github.stream29.kodex.rpc.contract.http

/** Information for explicit HTTP business route registration. */
public object BusinessRoutes {
    public val all: List<BusinessHttpRoute<*, *, *>> =
        GlobalBusinessRoutes.all + AgentBusinessRoutes.all
}
