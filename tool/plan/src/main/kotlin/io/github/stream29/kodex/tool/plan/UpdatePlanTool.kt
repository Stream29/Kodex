package io.github.stream29.kodex.tool.plan

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool

/**
 * Returns the plan as the tool's completion. The runtime's CompleteToolCall transition
 * records it and removes the matching pending call atomically.
 */
public fun updatePlanTool(): Tool =
    typedTool(
        spec = PlanTools.spec,
        select = { it as? PendingPlanUpdate },
    ) { pending ->
        StablePlanUpdate(
            callId = pending.callId,
            itemId = pending.itemId,
            arguments = pending.arguments,
        )
    }
