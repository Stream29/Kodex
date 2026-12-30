package io.github.stream29.kodex.openai.client

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.github.stream29.kodex.openai.ExtraModelMetadata
import io.github.stream29.kodex.openai.MaxEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.Request

private val OfficialReferenceVendors: Set<String> = setOf("openai", "google", "deepseek")

private val KnownReferenceEffortsByWireName: Map<String, ReasoningEffort.Known> = listOf(
    ReasoningEffort.None,
    ReasoningEffort.Minimal,
    ReasoningEffort.Low,
    ReasoningEffort.Medium,
    ReasoningEffort.High,
    ReasoningEffort.XHigh,
    ReasoningEffort.Max,
    ReasoningEffort.Auto,
).associateBy { it.wireName }

/** Anonymous transport only. No provider client, cookies, conditional requests or shared result cache. */
public class ModelsDevCatalogClient : AutoCloseable {
    private val http = CatalogHttp()
    private val request = Request.Builder().url("https://models.dev/api.json").build()

    /**
     * Resolves online reference facts by exact full model slug across the official peer partitions
     * (`openai`, `google`, `deepseek`), falling back to all remaining vendors only for slugs absent
     * from every official partition.
     *
     * A missing key in the returned map is an authoritative miss; a `null` value indicates a row-level
     * failure (duplicate slug in the same vendor, malformed row, or invalid fallback group for a
     * non-official slug) so the caller should preserve previously adopted fields. Non-null empty
     * metadata represents an authoritative hit with no usable agreed fields.
     *
     * @throws java.io.IOException if the transport or stream fails.
     * @throws IllegalStateException if the top-level document or any official partition is invalid.
     */
    public suspend fun fetch(
        wanted: Set<OpenAiModelId>,
    ): Map<OpenAiModelId, ExtraModelMetadata?> {
        val body = CatalogBody(currentCoroutineContext())
        return http.read(request) { response ->
            check(response.code == 200)
            body.reader(response).use { readModelsDev(it, wanted) }
        }
    }

    override fun close(): Unit = http.close()
}

internal fun readModelsDev(
    json: JsonReader,
    wanted: Set<OpenAiModelId>,
): Map<OpenAiModelId, ExtraModelMetadata?> {
    val ids = wanted.associateBy { it.value }
    val seenVendors = hashSetOf<String>()
    val officialSeen = hashSetOf<String>()
    val officialBuckets = hashMapOf<OpenAiModelId, SlugBucket>()
    val fallbackBuckets = hashMapOf<OpenAiModelId, SlugBucket>()
    var fallbackFailed = false

    json.beginObject()
    while (json.hasNext()) {
        val vendor = json.nextName()
        if (vendor in OfficialReferenceVendors) {
            check(seenVendors.add(vendor)) { "Duplicate official reference vendor: $vendor" }
            officialSeen.add(vendor)
            readOfficialVendor(json, vendor, ids, officialBuckets)
        } else {
            val isNewVendor = seenVendors.add(vendor)
            if (!isNewVendor || fallbackFailed) {
                fallbackFailed = true
                json.skipValue()
            } else if (!readFallbackVendor(json, vendor, ids, fallbackBuckets)) {
                fallbackFailed = true
            }
        }
    }
    json.endObject()
    check(json.peek() == JsonToken.END_DOCUMENT)
    check(officialSeen == OfficialReferenceVendors) {
        "Missing official reference vendor partitions: ${OfficialReferenceVendors - officialSeen}"
    }

    val result = linkedMapOf<OpenAiModelId, ExtraModelMetadata?>()
    for (id in wanted) {
        val official = officialBuckets[id]
        if (official != null) {
            result[id] = official.resolve()
        } else if (fallbackFailed) {
            result[id] = null
        } else {
            val fallback = fallbackBuckets[id]
            if (fallback != null) {
                result[id] = fallback.resolve()
            }
        }
    }
    return result
}

private fun readOfficialVendor(
    json: JsonReader,
    vendor: String,
    ids: Map<String, OpenAiModelId>,
    buckets: MutableMap<OpenAiModelId, SlugBucket>,
) {
    check(json.peek() == JsonToken.BEGIN_OBJECT) { "Official vendor is not an object: $vendor" }
    val seenFields = hashSetOf<String>()
    var modelsSeen = false
    json.beginObject()
    while (json.hasNext()) {
        val field = json.nextName()
        check(seenFields.add(field)) { "Duplicate field in official vendor $vendor: $field" }
        if (field == "models") {
            modelsSeen = true
            check(json.peek() == JsonToken.BEGIN_OBJECT) { "Official vendor models is not an object: $vendor" }
            readModelsObject(json, vendor, ids, buckets)
        } else {
            json.skipValue()
        }
    }
    json.endObject()
    check(modelsSeen) { "Missing models object in official vendor: $vendor" }
}

private fun readFallbackVendor(
    json: JsonReader,
    vendor: String,
    ids: Map<String, OpenAiModelId>,
    buckets: MutableMap<OpenAiModelId, SlugBucket>,
): Boolean {
    if (json.peek() != JsonToken.BEGIN_OBJECT) {
        json.skipValue()
        return false
    }
    val seenFields = hashSetOf<String>()
    val staged = hashMapOf<OpenAiModelId, SlugBucket>()
    var valid = true
    var modelsSeen = false
    json.beginObject()
    while (json.hasNext()) {
        val field = json.nextName()
        if (!seenFields.add(field)) valid = false
        if (field == "models") {
            if (modelsSeen || json.peek() != JsonToken.BEGIN_OBJECT) {
                valid = false
                json.skipValue()
            } else {
                modelsSeen = true
                readModelsObject(json, vendor, ids, staged)
            }
        } else {
            json.skipValue()
        }
    }
    json.endObject()
    if (!valid || !modelsSeen) return false
    for ((id, vendorBucket) in staged) {
        buckets.getOrPut(id, ::SlugBucket).mergeFrom(vendorBucket)
    }
    return true
}

private fun readModelsObject(
    json: JsonReader,
    vendor: String,
    ids: Map<String, OpenAiModelId>,
    buckets: MutableMap<OpenAiModelId, SlugBucket>,
) {
    val seenSlugs = hashSetOf<OpenAiModelId>()
    json.beginObject()
    while (json.hasNext()) {
        val id = ids[json.nextName()]
        if (id == null) {
            json.skipValue()
        } else if (!seenSlugs.add(id)) {
            buckets.getOrPut(id, ::SlugBucket).markFailed()
            json.skipValue()
        } else {
            val row = ReferenceRow(json).read()
            val bucket = buckets.getOrPut(id, ::SlugBucket)
            if (row == null) bucket.markFailed() else bucket.add(vendor, row)
        }
    }
    json.endObject()
}

private data class ParsedReferenceRow(
    val contextWindow: Long?,
    val maxOutputTokens: Long?,
    val efforts: List<String>?,
)

private class VendorReferenceRow(
    val vendor: String,
    val row: ParsedReferenceRow,
)

private class SlugBucket {
    private var failed = false
    private val entries = mutableListOf<VendorReferenceRow>()

    fun markFailed() {
        failed = true
    }

    fun add(vendor: String, row: ParsedReferenceRow) {
        if (!failed) entries += VendorReferenceRow(vendor, row)
    }

    fun mergeFrom(other: SlugBucket) {
        if (other.failed) {
            failed = true
        } else if (!failed) {
            entries += other.entries
        }
    }

    fun resolve(): ExtraModelMetadata? {
        if (failed) return null
        val contextWindow = mergeEqualField { it.row.contextWindow }
        val maxOutputTokens = mergeEqualField { it.row.maxOutputTokens }
        val efforts = mergeEfforts()
        return ExtraModelMetadata(
            contextWindow = contextWindow,
            maxOutputTokens = maxOutputTokens,
            supportedReasoningLevels = efforts.orEmpty().map(::rawReferenceEffort),
        )
    }

    private fun <T : Any> mergeEqualField(selector: (VendorReferenceRow) -> T?): T? {
        var agreed: T? = null
        for (entry in entries) {
            val value = selector(entry) ?: continue
            if (agreed == null) {
                agreed = value
            } else if (agreed != value) {
                return null
            }
        }
        return agreed
    }

    private fun mergeEfforts(): List<String>? {
        var bestVendor: String? = null
        var bestOrder: List<String>? = null
        var agreedSet: Set<String>? = null
        for (entry in entries) {
            val list = entry.row.efforts ?: continue
            val currentSet = list.toSet()
            if (agreedSet == null) {
                agreedSet = currentSet
                bestVendor = entry.vendor
                bestOrder = list
            } else if (agreedSet != currentSet) {
                return null
            } else if (entry.vendor < bestVendor!!) {
                bestVendor = entry.vendor
                bestOrder = list
            }
        }
        return bestOrder
    }
}

private fun rawReferenceEffort(wireName: String): ReasoningEffort =
    KnownReferenceEffortsByWireName[wireName] ?: ReasoningEffort.Custom(wireName)

/** Schema errors consume their value and invalidate just this slug. Syntax/IO errors escape to the owner. */
private class ReferenceRow(private val json: JsonReader) {
    private var valid = true
    private var input: Long? = null
    private var context: Long? = null
    private var output: Long? = null
    private var efforts: List<String>? = null

    fun read(): ParsedReferenceRow? {
        fields { name ->
            when (name) {
                "limit" -> fields { key ->
                    when (key) {
                        "input" -> input = positive(window = true)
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
        return if (valid) ParsedReferenceRow(input ?: context, output, efforts) else null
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
        var hasValues = false
        var validValues = true
        val levels = linkedSetOf<String>()
        fields { name ->
            when {
                name == "type" -> if (expect(JsonToken.STRING)) type = json.nextString()
                name != "values" || (type != null && type != "effort") -> json.skipValue()
                json.peek() != JsonToken.BEGIN_ARRAY -> {
                    hasValues = true
                    validValues = false
                    json.skipValue()
                }
                else -> {
                    // The type may follow values. Ignore the shape of values for other option types.
                    hasValues = true
                    json.beginArray()
                    while (json.hasNext()) {
                        if (json.peek() == JsonToken.STRING) {
                            val raw = json.nextString()
                            if (raw.isBlank()) {
                                validValues = false
                            } else {
                                levels.add(raw)
                            }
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
            if (efforts != null || !hasValues || !validValues) valid = false
            efforts = levels.toList()
        }
    }
}
