package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Durable dispatch-evidence state for side-effecting [PendingPatch] records.
 *
 * A missing JSON field on historical records decodes as [LegacyUnknown], which is never assumed
 * unsent and never authorizes automatic redispatch.
 */
@Serializable
public sealed interface PatchDispatchState {
    /** Historical record without dispatch evidence; external effect cannot be ruled out. */
    @Serializable
    @SerialName("legacy_unknown")
    public data object LegacyUnknown : PatchDispatchState

    /** Durably confirmed not yet sent (or rolled back by the sole owning attempt on `offlineBeforeDispatch`). */
    @Serializable
    @SerialName("not_dispatched")
    public data object NotDispatched : PatchDispatchState

    /** Unique CAS committed before attempting dispatch; [originalAttemptId] identifies the sole owning attempt. */
    @Serializable
    @SerialName("may_have_run")
    public data class MayHaveRun(
        @SerialName("original_attempt_id")
        public val originalAttemptId: String,
    ) : PatchDispatchState {
        init {
            require(originalAttemptId.isNotBlank() && '\u0000' !in originalAttemptId) {
                "originalAttemptId must not be blank or contain NUL."
            }
        }
    }
}

/** Parsed `apply_patch` call waiting for execution. */
@Serializable
@SerialName("apply_patch")
public data class PendingPatch(
    @SerialName("call_id")
    override val callId: String,
    @SerialName("item_id")
    override val itemId: ResponseItemId? = null,
    public val diff: Patch,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("dispatch_state")
    public val dispatchState: PatchDispatchState = PatchDispatchState.LegacyUnknown,
) : PendingToolCall {
    override val toolName: String = "apply_patch"
    override val toolNamespace: String? = null
}
