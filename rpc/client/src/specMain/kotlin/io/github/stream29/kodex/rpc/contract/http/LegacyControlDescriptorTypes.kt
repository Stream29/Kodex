package io.github.stream29.kodex.agentturn.contract

import kotlinx.serialization.json.JsonObject

// Only the frozen pre-T20 declarations refer to these names. No settlement is polled.
public typealias ControlQueueSnapshot = ControlsSnapshot
public typealias ControlResult = JsonObject
