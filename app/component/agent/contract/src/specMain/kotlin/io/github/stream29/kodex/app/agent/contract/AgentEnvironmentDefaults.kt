package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

/** Shared empty state for Agent handles whose daemon binding has not loaded yet. */
public expect fun defaultAgentEnvironmentIdState(): StateFlow<String>

/** Shared constant state flow carrying `null` when no live [EnvironmentDescriptor] is bound. */
public expect fun defaultAgentEnvironmentDescriptorState(): StateFlow<EnvironmentDescriptor?>
