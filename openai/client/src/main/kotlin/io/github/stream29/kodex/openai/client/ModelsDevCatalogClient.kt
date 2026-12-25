package io.github.stream29.kodex.openai.client

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.github.stream29.kodex.openai.ExtraModelMetadata
import io.github.stream29.kodex.openai.MaxEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.catalogReferenceEffort
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.Request

/** Anonymous transport only. No provider client, cookies, conditional requests or shared result cache. */
public class ModelsDevCatalogClient : AutoCloseable {
    private val http = CatalogHttp()
    private val request = Request.Builder().url("https://models.dev/api.json").build()

    /**
     * A missing key is an authoritative miss; a null value is a malformed individual row.
     * @throws java.io.IOException if the transport or stream fails.
     * @throws IllegalStateException if the response is incomplete or the target partition is invalid.
     */
    public suspend fun fetch(
        protocol: OpenAiResponsesProtocol?,
        wanted: Set<OpenAiModelId>,
    ): Map<OpenAiModelId, ExtraModelMetadata?> {
        val body = CatalogBody(currentCoroutineContext())
        return http.read(request) { response ->
            check(response.code == 200)
            body.reader(response).use { readModelsDev(it, protocol, wanted) }
        }
    }

    override fun close(): Unit = http.close()
}

internal fun readModelsDev(
    json: JsonReader,
    protocol: OpenAiResponsesProtocol?,
    wanted: Set<OpenAiModelId>,
): Map<OpenAiModelId, ExtraModelMetadata?> {
    val partition = when (protocol) {
        OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> "openai"
        OpenAiResponsesProtocol.DeepSeekResponses -> "deepseek"
        null -> "google"
        OpenAiResponsesProtocol.Unknown -> error("Unknown catalog protocol")
    }
    val ids = wanted.associateBy { it.value }
    val result = mutableMapOf<OpenAiModelId, ExtraModelMetadata?>()
    fun readField(key: String, consume: () -> Unit) {
        var seen = false
        json.beginObject()
        while (json.hasNext()) {
            if (json.nextName() == key) {
                check(!seen)
                seen = true
                consume()
            } else json.skipValue()
        }
        json.endObject()
        check(seen)
    }
    readField(partition) {
        readField("models") {
            json.beginObject()
            while (json.hasNext()) {
                val id = ids[json.nextName()]
                if (id == null || id in result) {
                    if (id != null) result[id] = null
                    json.skipValue()
                } else {
                    result[id] = ReferenceRow(json, protocol).read()
                }
            }
            json.endObject()
        }
    }
    check(json.peek() == JsonToken.END_DOCUMENT)
    return result
}

/** Schema errors consume their value and invalidate just this slug. Syntax/IO errors escape to the owner. */
private class ReferenceRow(private val json: JsonReader, private val protocol: OpenAiResponsesProtocol?) {
    private var valid = true
    private val openAi = protocol == OpenAiResponsesProtocol.ChatGptOAuth || protocol == OpenAiResponsesProtocol.CodexApi
    private var input: Long? = null
    private var context: Long? = null
    private var output: Long? = null
    private var efforts: List<ReasoningEffort.Known>? = null

    fun read(): ExtraModelMetadata? {
        fields { name ->
            when (name) {
                "limit" -> fields { key ->
                    when (key) {
                        "input" -> if (openAi) input = positive(window = true) else json.skipValue()
                        "context" -> context = positive(window = true)
                        "output" -> output = positive(window = false)
                        else -> json.skipValue()
                    }
                }
                "reasoning_options" -> if (expect(JsonToken.BEGIN_ARRAY)) {
                    json.beginArray()
                    while (json.hasNext()) option()
                    json.endArray()
                }
                else -> json.skipValue()
            }
        }
        return if (valid) ExtraModelMetadata(input ?: context, output, efforts.orEmpty()) else null
    }

    private fun fields(consume: (String) -> Unit) {
        if (!expect(JsonToken.BEGIN_OBJECT)) return
        val seen = hashSetOf<String>()
        json.beginObject()
        while (json.hasNext()) {
            val key = json.nextName()
            if (!seen.add(key)) valid = false
            consume(key)
        }
        json.endObject()
    }

    private fun expect(token: JsonToken): Boolean {
        if (json.peek() == token) return true
        valid = false
        json.skipValue()
        return false
    }

    private fun positive(window: Boolean): Long? {
        if (!expect(JsonToken.NUMBER)) return null
        val value = json.nextString().toLongOrNull()
        if (value == null || value <= 0L || (window && value > Long.MAX_VALUE / MaxEffectiveContextWindowPercent)) {
            valid = false
        }
        return value
    }

    private fun option() {
        var type: String? = null
        var validValues = true
        val levels = linkedSetOf<ReasoningEffort.Known>()
        fields { name ->
            when {
                name == "type" -> if (expect(JsonToken.STRING)) type = json.nextString()
                name != "values" || (type != null && type != "effort") -> json.skipValue()
                json.peek() != JsonToken.BEGIN_ARRAY -> {
                    validValues = false
                    json.skipValue()
                }
                else -> {
                    // The type may follow values. Ignore the shape of values for other option types.
                    json.beginArray()
                    while (json.hasNext()) {
                        if (json.peek() == JsonToken.STRING) {
                            catalogReferenceEffort(protocol, json.nextString())?.let(levels::add)
                        } else {
                            validValues = false
                            json.skipValue()
                        }
                    }
                    json.endArray()
                }
            }
        }
        if (type == "effort") {
            if (efforts != null || !validValues) valid = false
            efforts = levels.toList()
        }
    }
}
