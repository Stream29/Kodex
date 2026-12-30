package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One bounded SSE snapshot frame for G136 user notification hook listing. */
@Serializable
public sealed interface HookListFrame {
    @Serializable
    @SerialName("rows")
    public data class Rows(
        public val items: List<UserNotificationHook>,
    ) : HookListFrame {
        init {
            require(items.isNotEmpty()) { "Hook list rows frame must not be empty." }
        }
    }

    @Serializable
    @SerialName("part")
    public data class Part(
        public val text: String,
        public val last: Boolean,
    ) : HookListFrame {
        init {
            require(text.isNotEmpty()) { "Hook list part frame text must not be empty." }
        }
    }

    @Serializable
    @SerialName("end")
    public data class End(
        public val count: Int,
    ) : HookListFrame {
        init {
            require(count >= 0) { "Hook list end frame count must not be negative." }
        }
    }
}
