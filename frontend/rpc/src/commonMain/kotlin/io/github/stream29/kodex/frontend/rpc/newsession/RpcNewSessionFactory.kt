package io.github.stream29.kodex.frontend.rpc.newsession

import io.github.stream29.kodex.frontend.component.application.viewmodel.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.frontend.component.application.viewmodel.newsession.NewSessionAcpClientsPort

import io.github.stream29.kodex.frontend.component.session.contract.AgentTabRegistry
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.RpcSessionDraft
import io.github.stream29.kodex.cli.rpc.RpcSessionViews
import kotlinx.coroutines.CoroutineScope

internal fun DefaultNewSessionViewModelFactory(
    views: RpcSessionViews,
    sessions: AgentTabRegistry,
    global: RpcGlobalSettings,
    scope: CoroutineScope,
    acpClients: NewSessionAcpClientsPort?,
): DefaultNewSessionViewModelFactory = DefaultNewSessionViewModelFactory(
    createDraft = { arguments, owner ->
        RpcSessionDraft(
            arguments.initialWorkingDirectory,
            views,
            global,
            owner,
            arguments.initialEnvironmentId,
        )
    },
    sessions = sessions,
    scope = scope,
    acpClients = acpClients,
)
