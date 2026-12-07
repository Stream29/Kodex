package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The first admission decision stays fixed; only [status] and its details can advance. */
@Serializable
public data class AcpSubmitReceipt(
    public val sessionId: AcpSessionId,
    public val commandId: String,
    public val disposition: AcpSubmitDisposition,
    public val status: AcpSubmitStatus,
    public val turnId: String? = null,
    public val reason: AcpSubmitReason? = null,
)

@Serializable
public enum class AcpSubmitDisposition {
    @SerialName("direct") Direct,
    @SerialName("queued") Queued,
    @SerialName("stop_and_submit") StopAndSubmit,
    @SerialName("rejected") Rejected,
}

@Serializable
public enum class AcpSubmitStatus {
    @SerialName("queued") Queued,
    @SerialName("waiting_old") WaitingOld,
    @SerialName("starting") Starting,
    @SerialName("started") Started,
    @SerialName("not_sent") NotSent,
    @SerialName("delivery_unknown") DeliveryUnknown,
    @SerialName("rejected") Rejected,
}

@Serializable
public enum class AcpSubmitReason {
    @SerialName("conflict") Conflict,
    @SerialName("command_id_reused") CommandIdReused,
    @SerialName("explicit_stop") ExplicitStop,
    @SerialName("ask_pending") AskPending,
    @SerialName("timeout") Timeout,
    @SerialName("disconnected") Disconnected,
    @SerialName("offline") Offline,
    @SerialName("attach_failed") AttachFailed,
    @SerialName("send_failed") SendFailed,
}

/** An opaque path segment shared by submission and read-only receipt lookup. */
public fun isAcpSubmitCommandId(value: String): Boolean =
    value.length in 1..128 && value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' } &&
        value != "." && value != ".."
