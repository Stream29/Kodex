package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.tool.intentname.isValidIntentName
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A historical leaf. Its presence in a prefix never implies a new timeline event. */
@Serializable
public sealed interface CompactionRetainedItem

/** Only a public intent label, never a call, result or delivery receipt. */
@Serializable
@SerialName("ToolIntentTitle")
public data class ToolIntentTitle(public val title: String) : CompactionRetainedItem {
    init { require(title.isValidIntentName()) }
}
