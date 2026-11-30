package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

/** Shared constant state flow carrying `"local"` for default or uninitialized Agent handles. */
public expect fun defaultAgentEnvironmentIdState(): StateFlow<String>

/** Shared constant state flow carrying `null` when no live [EnvironmentDescriptor] is bound. */
public expect fun defaultAgentEnvironmentDescriptorState(): StateFlow<EnvironmentDescriptor?>
