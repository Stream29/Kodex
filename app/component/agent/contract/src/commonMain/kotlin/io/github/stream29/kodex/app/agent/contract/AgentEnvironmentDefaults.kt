package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val UnboundEnvironmentIdFlow: StateFlow<String> = MutableStateFlow("").asStateFlow()

private val DefaultNullEnvironmentDescriptorFlow: StateFlow<EnvironmentDescriptor?> =
    MutableStateFlow<EnvironmentDescriptor?>(null).asStateFlow()

public actual fun defaultAgentEnvironmentIdState(): StateFlow<String> = UnboundEnvironmentIdFlow

public actual fun defaultAgentEnvironmentDescriptorState(): StateFlow<EnvironmentDescriptor?> =
    DefaultNullEnvironmentDescriptorFlow
