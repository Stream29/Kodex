package io.github.stream29.kodex.openai

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

public object ResponseItemSerializer : KSerializer<ResponseItem> {
    private val knownDelegate = ResponseItem.Known.serializer()
    private val knownTypes = knownDelegate.sealedSubtypeSerialNames() - toolSearchInternalTypes

    override val descriptor: SerialDescriptor = knownDelegate.descriptor

    override fun serialize(encoder: Encoder, value: ResponseItem) {
        if (encoder !is JsonEncoder) {
            require(value is ResponseItem.Known) {
                "ResponseItem.Other can only be encoded as JSON."
            }
            knownDelegate.serialize(encoder, value)
            return
        }

        val element = when (value) {
            is ResponseItem.ClientToolSearchCall -> encoder.json.encodeToolSearchItem(
                value = value,
                serializer = ResponseItem.ClientToolSearchCall.serializer(),
                type = toolSearchCallType,
                execution = clientToolSearchExecution,
            )

            is ResponseItem.ServerToolSearchCall -> encoder.json.encodeToolSearchItem(
                value = value,
                serializer = ResponseItem.ServerToolSearchCall.serializer(),
                type = toolSearchCallType,
                execution = serverToolSearchExecution,
                callId = JsonNull,
            )

            is ResponseItem.ClientToolSearchOutput -> encoder.json.encodeToolSearchItem(
                value = value,
                serializer = ResponseItem.ClientToolSearchOutput.serializer(),
                type = toolSearchOutputType,
                execution = clientToolSearchExecution,
            )

            is ResponseItem.ServerToolSearchOutput -> encoder.json.encodeToolSearchItem(
                value = value,
                serializer = ResponseItem.ServerToolSearchOutput.serializer(),
                type = toolSearchOutputType,
                execution = serverToolSearchExecution,
                callId = JsonNull,
            )

            is ResponseItem.Known -> encoder.json.encodeToJsonElement(knownDelegate, value)

            ResponseItem.Other -> {
                JsonObject(mapOf("type" to JsonPrimitive("other")))
            }
        }
        encoder.encodeJsonElement(element)
    }

    override fun deserialize(decoder: Decoder): ResponseItem {
        if (decoder !is JsonDecoder) return knownDelegate.deserialize(decoder)
        val element = decoder.decodeJsonElement()
        if (element is JsonObject) {
            when (element.wireTypeOrNull()) {
                toolSearchCallType -> return element.decodeToolSearchCall(decoder.json)
                toolSearchOutputType -> return element.decodeToolSearchOutput(decoder.json)
            }
        }
        val knownElement = element.knownTaggedObjectOrNull(knownTypes) ?: return ResponseItem.Other
        return decoder.json.decodeFromJsonElement(knownDelegate, knownElement)
    }
}

public object ResponsesWsRequestSerializer : KSerializer<ResponsesWsRequest> {
    private val requestDelegate = ResponsesApiRequest.serializer()

    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun serialize(encoder: Encoder, value: ResponsesWsRequest) {
        require(encoder is JsonEncoder) {
            "ResponsesWsRequest can only be encoded as JSON."
        }
        val element = when (value) {
            is ResponsesWsRequest.ResponseCreate -> {
                val fields = encoder.json.encodeToJsonElement(requestDelegate, value.request) as JsonObject
                JsonObject(
                    buildMap(fields.size + 1) {
                        put("type", JsonPrimitive(responsesWsCreateType))
                        for ((key, fieldValue) in fields) {
                            if (key == "type") continue
                            if (key == "previous_response_id" && value.request.previousResponseId == null) continue
                            put(key, fieldValue)
                        }
                    },
                )
            }
        }
        encoder.encodeJsonElement(element)
    }

    override fun deserialize(decoder: Decoder): ResponsesWsRequest {
        require(decoder is JsonDecoder) {
            "ResponsesWsRequest can only be decoded from JSON."
        }
        val element = decoder.decodeJsonElement()
        val obj = element as? JsonObject
            ?: throw SerializationException("Expected JSON object for ResponsesWsRequest.")
        val type = obj.wireTypeOrNull()
        if (type != responsesWsCreateType) {
            throw SerializationException("Unsupported ResponsesWsRequest type: ${type ?: "<missing>"}.")
        }
        if ("response" in obj && "model" !in obj) {
            throw SerializationException(
                "ResponsesWsRequest.ResponseCreate must use flat top-level fields without a nested response wrapper.",
            )
        }
        val request = decoder.json.decodeFromJsonElement(requestDelegate, obj.withoutKeys("type"))
        return ResponsesWsRequest.ResponseCreate(request)
    }
}

public object ResponsesStreamEventSerializer : KSerializer<ResponsesStreamEvent> {
    private val knownDelegate = ResponsesStreamEvent.Known.serializer()
    private val knownTypes = knownDelegate.sealedSubtypeSerialNames()

    override val descriptor: SerialDescriptor = knownDelegate.descriptor

    override fun serialize(encoder: Encoder, value: ResponsesStreamEvent) {
        if (encoder !is JsonEncoder) {
            require(value is ResponsesStreamEvent.Known) {
                "ResponsesStreamEvent.${value::class.simpleName} can only be encoded as JSON."
            }
            knownDelegate.serialize(encoder, value)
            return
        }

        val element = when (value) {
            is ResponsesStreamEvent.Known -> encoder.json.encodeToJsonElement(knownDelegate, value)
            is ResponsesStreamEvent.Error -> JsonObject(
                buildMap {
                    put("type", JsonPrimitive(streamErrorEventType))
                    value.status?.let { put("status", JsonPrimitive(it)) }
                    value.responseId?.let { put("response_id", JsonPrimitive(it)) }
                    put("error", encoder.json.encodeToJsonElement(ResponseError.serializer(), value.error))
                    value.headers?.let { put("headers", it) }
                },
            )
            is ResponsesStreamEvent.Other -> value.payload
        }
        encoder.encodeJsonElement(element)
    }

    override fun deserialize(decoder: Decoder): ResponsesStreamEvent {
        if (decoder !is JsonDecoder) return knownDelegate.deserialize(decoder)
        val element = decoder.decodeJsonElement()
        if (element is JsonObject) {
            val type = element.wireTypeOrNull()
            if (type != null && type in knownTypes) {
                return decoder.json.decodeFromJsonElement(knownDelegate, element)
            }
            element.decodeStreamErrorOrNull(type)?.let { return it }
        }
        val knownElement = element.knownTaggedObjectOrNull(knownTypes) ?: return ResponsesStreamEvent.Other(element)
        return decoder.json.decodeFromJsonElement(knownDelegate, knownElement)
    }
}

public object WebSearchActionSerializer : KSerializer<WebSearchAction> {
    private val knownDelegate = WebSearchAction.Known.serializer()
    private val knownTypes = knownDelegate.sealedSubtypeSerialNames()

    override val descriptor: SerialDescriptor = knownDelegate.descriptor

    override fun serialize(encoder: Encoder, value: WebSearchAction) {
        if (encoder !is JsonEncoder) {
            require(value is WebSearchAction.Known) {
                "WebSearchAction.Other can only be encoded as JSON."
            }
            knownDelegate.serialize(encoder, value)
            return
        }

        val element = when (value) {
            is WebSearchAction.Known -> encoder.json.encodeToJsonElement(knownDelegate, value)

            WebSearchAction.Other -> {
                JsonObject(mapOf("type" to JsonPrimitive("other")))
            }
        }
        encoder.encodeJsonElement(element)
    }

    override fun deserialize(decoder: Decoder): WebSearchAction {
        if (decoder !is JsonDecoder) return knownDelegate.deserialize(decoder)
        val element = decoder.decodeJsonElement()
        val knownElement = element.knownTaggedObjectOrNull(knownTypes) ?: return WebSearchAction.Other
        return decoder.json.decodeFromJsonElement(knownDelegate, knownElement)
    }
}

public object ToolChoiceSerializer : KSerializer<ToolChoice> {
    override val descriptor: SerialDescriptor = JsonPrimitive.serializer().descriptor

    override fun serialize(encoder: Encoder, value: ToolChoice) {
        encoder.encodeString(value.wireName)
    }

    override fun deserialize(decoder: Decoder): ToolChoice =
        when (val value = decoder.decodeString()) {
            ToolChoice.Auto.wireName -> ToolChoice.Auto
            ToolChoice.None.wireName -> ToolChoice.None
            ToolChoice.Required.wireName -> ToolChoice.Required
            else -> error("Unknown tool choice: $value")
        }
}

public object ReasoningEffortSerializer : KSerializer<ReasoningEffort> {
    override val descriptor: SerialDescriptor = JsonPrimitive.serializer().descriptor

    override fun serialize(encoder: Encoder, value: ReasoningEffort) {
        encoder.encodeString(value.wireName)
    }

    override fun deserialize(decoder: Decoder): ReasoningEffort =
        when (val wireName = decoder.decodeString()) {
            ReasoningEffort.None.wireName -> ReasoningEffort.None
            ReasoningEffort.Minimal.wireName -> ReasoningEffort.Minimal
            ReasoningEffort.Low.wireName -> ReasoningEffort.Low
            ReasoningEffort.Medium.wireName -> ReasoningEffort.Medium
            ReasoningEffort.High.wireName -> ReasoningEffort.High
            ReasoningEffort.XHigh.wireName -> ReasoningEffort.XHigh
            ReasoningEffort.Max.wireName -> ReasoningEffort.Max
            ReasoningEffort.Auto.wireName -> ReasoningEffort.Auto
            LegacyUltraReasoningEffortWireName -> ReasoningEffort.Max
            UpstreamPersistentReasoningEffortWireName -> ReasoningEffort.Auto
            else -> ReasoningEffort.Custom(wireName)
        }
}

private const val LegacyUltraReasoningEffortWireName: String = "ultra"
private const val UpstreamPersistentReasoningEffortWireName: String = "persistent"

public object FunctionCallOutputPayloadSerializer : KSerializer<FunctionCallOutputPayload> {
    private val contentItemsSerializer = ListSerializer(FunctionCallOutputContentItem.serializer())

    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun serialize(encoder: Encoder, value: FunctionCallOutputPayload) {
        require(encoder is JsonEncoder) {
            "FunctionCallOutputPayload can only be encoded as JSON."
        }
        val element = when (val body = value.body) {
            is FunctionCallOutputBody.Text -> JsonPrimitive(body.text)
            is FunctionCallOutputBody.ContentItems -> {
                encoder.json.encodeToJsonElement(contentItemsSerializer, body.items)
            }
        }
        encoder.encodeJsonElement(element)
    }

    override fun deserialize(decoder: Decoder): FunctionCallOutputPayload {
        require(decoder is JsonDecoder) {
            "FunctionCallOutputPayload can only be decoded as JSON."
        }
        val body = when (val element = decoder.decodeJsonElement()) {
            is JsonArray -> FunctionCallOutputBody.ContentItems(
                decoder.json.decodeFromJsonElement(contentItemsSerializer, element),
            )

            else -> FunctionCallOutputBody.Text(element.jsonPrimitive.content)
        }
        return FunctionCallOutputPayload(body)
    }
}

private fun JsonElement.wireTypeOrNull(): String? =
    (this as? JsonObject)?.stringFieldOrNull("type")

private fun JsonObject.decodeStreamErrorOrNull(type: String?): ResponsesStreamEvent.Error? {
    val nestedError = this["error"] as? JsonObject
    val isTopLevelErrorType = type == streamErrorEventType ||
        (type != null && (type in topLevelStreamErrorTypes || ('.' !in type && type.endsWith("_error") && hasTopLevelErrorDetail())))
    if (!isTopLevelErrorType && nestedError == null) {
        return null
    }
    val nestedType = nestedError?.stringFieldOrNull("type")
    val nestedCode = nestedError?.stringFieldOrNull("code")
    val nestedMessage = nestedError?.stringFieldOrNull("message")
    val nestedParam = nestedError?.stringFieldOrNull("param")
    val topType = type?.takeUnless { it == streamErrorEventType }
    val topCode = stringFieldOrNull("code")
    val topMessage = stringFieldOrNull("message")
        ?: (this["error"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    val topParam = stringFieldOrNull("param")
    val error = ResponseError(
        message = nestedMessage ?: topMessage,
        code = nestedCode ?: topCode,
        type = nestedType ?: topType,
        param = nestedParam ?: topParam,
    )
    val status = intFieldOrNull("status") ?: nestedError?.intFieldOrNull("status")
    val responseId = stringFieldOrNull("response_id") ?: nestedError?.stringFieldOrNull("response_id")
    val topHeaders = this["headers"] as? JsonObject
    val nestedHeaders = nestedError?.get("headers") as? JsonObject
    val headers = when {
        topHeaders != null && nestedHeaders != null -> JsonObject(topHeaders + nestedHeaders)
        nestedHeaders != null -> nestedHeaders
        else -> topHeaders
    }
    return ResponsesStreamEvent.Error(
        error = error,
        status = status,
        responseId = responseId,
        headers = headers,
    )
}

private fun JsonObject.hasTopLevelErrorDetail(): Boolean =
    stringFieldOrNull("message") != null ||
        stringFieldOrNull("code") != null ||
        stringFieldOrNull("param") != null

private fun JsonObject.stringFieldOrNull(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.intFieldOrNull(name: String): Int? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

private fun JsonObject.decodeToolSearchCall(json: Json): ResponseItem =
    when (this["execution"]?.jsonPrimitive?.contentOrNull) {
        clientToolSearchExecution -> {
            if (this["call_id"]?.jsonPrimitive?.contentOrNull == null) {
                ResponseItem.Other
            } else {
                json.decodeFromJsonElement(
                    ResponseItem.ClientToolSearchCall.serializer(),
                    withoutKeys("type", "execution"),
                )
            }
        }

        serverToolSearchExecution -> {
            if (this["call_id"]?.jsonPrimitive?.contentOrNull != null) {
                ResponseItem.Other
            } else {
                json.decodeFromJsonElement(
                    ResponseItem.ServerToolSearchCall.serializer(),
                    withoutKeys("type", "execution", "call_id"),
                )
            }
        }

        else -> ResponseItem.Other
    }

private fun JsonObject.decodeToolSearchOutput(json: Json): ResponseItem =
    when (this["execution"]?.jsonPrimitive?.contentOrNull) {
        clientToolSearchExecution -> {
            if (this["call_id"]?.jsonPrimitive?.contentOrNull == null) {
                ResponseItem.Other
            } else {
                json.decodeFromJsonElement(
                    ResponseItem.ClientToolSearchOutput.serializer(),
                    withoutKeys("type", "execution"),
                )
            }
        }

        serverToolSearchExecution -> {
            if (this["call_id"]?.jsonPrimitive?.contentOrNull != null) {
                ResponseItem.Other
            } else {
                json.decodeFromJsonElement(
                    ResponseItem.ServerToolSearchOutput.serializer(),
                    withoutKeys("type", "execution", "call_id"),
                )
            }
        }

        else -> ResponseItem.Other
    }

private fun JsonObject.withoutKeys(vararg names: String): JsonObject =
    JsonObject(filterKeys { key -> key !in names })

private fun <T> Json.encodeToolSearchItem(
    value: T,
    serializer: KSerializer<T>,
    type: String,
    execution: String,
    callId: JsonElement? = null,
): JsonObject {
    val fields = encodeToJsonElement(serializer, value) as JsonObject
    return JsonObject(
        buildMap {
            put("type", JsonPrimitive(type))
            putAll(fields)
            if (callId != null) {
                put("call_id", callId)
            }
            put("execution", JsonPrimitive(execution))
        },
    )
}

private const val responsesWsCreateType: String = "response.create"
private const val streamErrorEventType: String = "error"
private val topLevelStreamErrorTypes: Set<String> = setOf(
    "invalid_request_error",
    "server_error",
    "rate_limit_error",
    "rate_limit_exceeded",
    "authentication_error",
    "permission_error",
    "not_found_error",
    "insufficient_quota",
    "usage_limit_reached",
    "api_error",
    "overloaded_error",
    "content_policy_violation",
)
private const val toolSearchCallType: String = "tool_search_call"
private const val toolSearchOutputType: String = "tool_search_output"
private const val clientToolSearchExecution: String = "client"
private const val serverToolSearchExecution: String = "server"

private val toolSearchInternalTypes: Set<String> = setOf(
    "client_tool_search_call",
    "server_tool_search_call",
    "client_tool_search_output",
    "server_tool_search_output",
)

private fun KSerializer<*>.sealedSubtypeSerialNames(): Set<String> =
    descriptor
        .getElementDescriptor(1)
        .elementNames
        .toSet()

private fun JsonElement.knownTaggedObjectOrNull(knownTypes: Set<String>): JsonElement? =
    when {
        this !is JsonObject -> this
        wireTypeOrNull() == null -> this
        isKnownTaggedObject(knownTypes) -> this
        else -> null
    }

private fun JsonElement.isKnownTaggedObject(knownTypes: Set<String>): Boolean {
    if (this !is JsonObject) return false
    val type = wireTypeOrNull() ?: return false
    return type in knownTypes
}
