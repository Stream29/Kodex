package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val DefaultLocalEnvironmentIdFlow: StateFlow<String> =
    MutableStateFlow(BuiltInLocalEnvironmentIdValue).asStateFlow()

private val DefaultNullEnvironmentDescriptorFlow: StateFlow<EnvironmentDescriptor?> =
    MutableStateFlow<EnvironmentDescriptor?>(null).asStateFlow()

public actual fun defaultAgentEnvironmentIdState(): StateFlow<String> = DefaultLocalEnvironmentIdFlow

public actual fun defaultAgentEnvironmentDescriptorState(): StateFlow<EnvironmentDescriptor?> =
    DefaultNullEnvironmentDescriptorFlow
