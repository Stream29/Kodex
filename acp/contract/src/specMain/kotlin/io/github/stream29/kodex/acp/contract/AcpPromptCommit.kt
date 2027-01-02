package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.kotlincrypto.hash.sha2.SHA256

public const val AcpMethodPrompt: String = "session/prompt"
public const val AcpMethodSetConfigOption: String = "session/set_config_option"

public val AcpCompactPromptParts: JsonArray
    get() = buildJsonArray {
        add(buildJsonObject { put("type", "text"); put("text", "/compact") })
    }

public fun acpPromptWriteParams(externalSessionId: String, promptParts: JsonArray): JsonObject =
    buildJsonObject { put("sessionId", externalSessionId); put("prompt", promptParts) }

public fun acpConfigWriteParams(externalSessionId: String, configId: String, value: String): JsonObject =
    buildJsonObject { put("sessionId", externalSessionId); put("configId", configId); put("value", value) }

/** Bind the exact method and ordered parameters, before the transport assigns its JSON-RPC id. */
public fun acpWriteContentSha256(method: String, params: JsonObject): String {
    val content = buildJsonObject { put("method", method); put("params", params) }
    val bytes = AcpContractJson.encodeToString(JsonObject.serializer(), content).encodeToByteArray()
    return SHA256().digest(bytes).toHexString()
}

public fun acpCompactWriteStepSha256(externalSessionId: String): String =
    acpWriteContentSha256(AcpMethodPrompt, acpPromptWriteParams(externalSessionId, AcpCompactPromptParts))

public fun acpConfigWriteStepSha256(externalSessionId: String, configId: String, value: String): String =
    acpWriteContentSha256(AcpMethodSetConfigOption, acpConfigWriteParams(externalSessionId, configId, value))

/** Bound before preparation; the purpose cannot change after the process is selected. */
@Serializable
public data class AcpCallPin(
    public val revertClock: Long,
    public val turnClock: Long,
    /** Only an authorized native manual compaction has an original command. */
    public val compactCommandId: String?,
) {
    init {
        require(revertClock >= 0 && turnClock > 0)
        require(compactCommandId == null || compactCommandId.isNotBlank())
    }
}

/** One ordered mutation in one call. There is no durable dispatch cursor or replay authorization. */
@Serializable
public enum class AcpWriteKind { Configure, Prompt, Compact }

@Serializable
public data class AcpWriteStep(
    public val index: Long,
    public val kind: AcpWriteKind,
    /** Digest of the frozen write, including the actual daemon prefix for a prompt. */
    public val contentSha256: String,
) {
    init {
        require(index >= 0L)
        require(contentSha256.length == 64 && contentSha256.all { it in '0'..'9' || it in 'a'..'f' })
    }

    public fun matchesPurpose(pin: AcpCallPin): Boolean = when (kind) {
        AcpWriteKind.Configure -> true
        AcpWriteKind.Prompt -> pin.compactCommandId == null
        AcpWriteKind.Compact -> pin.compactCommandId != null
    }
}
