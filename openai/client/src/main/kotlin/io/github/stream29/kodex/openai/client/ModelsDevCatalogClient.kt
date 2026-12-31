package io.github.stream29.kodex.openai.client

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.github.stream29.kodex.openai.ExtraModelMetadata
import io.github.stream29.kodex.openai.MaxEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.Request
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration

internal const val ModelsDevMaxBytes = 24 * 1024 * 1024

private val OfficialReferenceVendors: Set<String> = setOf("openai", "google", "deepseek")

private const val OfficialDuplicateFailureIndex = 0
private const val OfficialInvalidFailureIndex = 1
private const val OfficialBothFailureIndex = 2
private const val FallbackDuplicateFailureIndex = 3
private const val FallbackInvalidFailureIndex = 4
private const val FallbackBothFailureIndex = 5
private const val FallbackGroupFailureIndex = 6
private const val RowFailureBucketCount = 7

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

/** Callback outcome observed on one traced `models.dev` reference fetch. */
public enum class ModelsDevCallbackKind(public val wireValue: String) {
    Response("response"),
    Failure("failure"),
}

/**
 * Frozen timing and read-progress snapshot taken once together with [elapsedMs] for one
 * `models.dev` reference fetch. Late callbacks never mutate a returned snapshot.
 */
public data class ModelsDevReadSnapshot(
    public val elapsedMs: Long,
    public val enqueueAtMs: Long?,
    public val dispatchAtMs: Long?,
    public val callbackAtMs: Long?,
    public val callback: ModelsDevCallbackKind?,
    public val parseStartMs: Long?,
    public val parseEndMs: Long?,
    public val readMs: Long,
    public val reading: Boolean,
    public val resumeAtMs: Long?,
    public val rowFailureCounts: String? = null,
)

/**
 * Single-fetch local progress probe anchored to the round's [startedMark].
 *
 * Short synchronization guards only timestamp and accumulator updates; the lock never spans
 * I/O, parsing, response closing, continuation resumption, store locking, or logging.
 */
public class ModelsDevReadTrace(private val startedMark: ComparableTimeMark) {
    private val lock = Any()
    private var enqueueAt: Duration? = null
    private var dispatchAt: Duration? = null
    private var callbackAt: Duration? = null
    private var callback: ModelsDevCallbackKind? = null
    private var parseStart: Duration? = null
    private var parseEnd: Duration? = null
    private var accumulatedRead: Duration = Duration.ZERO
    private var activeReadStart: Duration? = null
    private var resumeAt: Duration? = null
    private var non200: Boolean = false
    private var rowFailureCounts: String? = null

    internal fun markEnqueue() {
        synchronized(lock) {
            if (enqueueAt == null) enqueueAt = startedMark.elapsedNow()
        }
    }

    internal fun markDispatch() {
        synchronized(lock) {
            if (dispatchAt == null) dispatchAt = startedMark.elapsedNow()
        }
    }

    internal fun markCallback(kind: ModelsDevCallbackKind) {
        synchronized(lock) {
            if (callbackAt == null) {
                callbackAt = startedMark.elapsedNow()
                callback = kind
            }
        }
    }

    internal fun markResume() {
        synchronized(lock) {
            if (resumeAt == null) resumeAt = startedMark.elapsedNow()
        }
    }

    internal fun markParseStart() {
        synchronized(lock) {
            if (parseStart == null) parseStart = startedMark.elapsedNow()
        }
    }

    internal fun markParseEnd(rowFailureCounts: String? = null) {
        synchronized(lock) {
            if (parseEnd == null) {
                parseEnd = startedMark.elapsedNow()
                this.rowFailureCounts = rowFailureCounts
            }
        }
    }

    internal fun markReadStart() {
        synchronized(lock) {
            activeReadStart = startedMark.elapsedNow()
        }
    }

    internal fun markReadEnd() {
        synchronized(lock) {
            val start = activeReadStart ?: return
            activeReadStart = null
            val delta = startedMark.elapsedNow() - start
            if (delta > Duration.ZERO) accumulatedRead += delta
        }
    }

    internal fun markNon200() {
        synchronized(lock) {
            non200 = true
        }
    }

    internal fun isNon200(): Boolean = synchronized(lock) { non200 }

    /**
     * Samples [startedMark] once inside the probe lock to freeze both the round's `elapsedMs`
     * and an immutable snapshot of all reached points, capping an entered-but-unfinished parse
     * and any in-progress stream read at the sample instant.
     */
    public fun snapshot(): ModelsDevReadSnapshot = synchronized(lock) {
        val sampled = startedMark.elapsedNow()
        val reading = activeReadStart != null
        val inProgressRead = activeReadStart?.let { start ->
            (sampled - start).coerceAtLeast(Duration.ZERO)
        } ?: Duration.ZERO
        val effectiveParseEnd = when {
            parseEnd != null -> parseEnd
            parseStart != null -> sampled
            else -> null
        }
        ModelsDevReadSnapshot(
            elapsedMs = sampled.inWholeMilliseconds,
            enqueueAtMs = enqueueAt?.inWholeMilliseconds,
            dispatchAtMs = dispatchAt?.inWholeMilliseconds,
            callbackAtMs = callbackAt?.inWholeMilliseconds,
            callback = callback,
            parseStartMs = parseStart?.inWholeMilliseconds,
            parseEndMs = effectiveParseEnd?.inWholeMilliseconds,
            readMs = (accumulatedRead + inProgressRead).inWholeMilliseconds,
            reading = reading,
            resumeAtMs = resumeAt?.inWholeMilliseconds,
            rowFailureCounts = rowFailureCounts,
        )
    }
}

/**
 * Classifies a non-cancellation reference fetch exception into MR31 R2's closed ASCII group set
 * (`non200`, `partial_response`, `byte_limit`, `coding`, `malformed`, `eof`, `state`, `io`, `other`).
 */
public fun classifyModelsDevException(
    cause: Throwable,
    trace: ModelsDevReadTrace? = null,
): String = if (trace?.isNon200() == true) {
    "non200"
} else {
    classifyCatalogReferenceException(cause)
}

/** Anonymous transport only. No provider client, cookies, conditional requests or shared result cache. */
public class ModelsDevCatalogClient : AutoCloseable {
    private val http = CatalogHttp(enableReferenceTrace = true)
    private val request = Request.Builder().url("https://models.dev/experimental/v2.0/api.json").build()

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
    ): Map<OpenAiModelId, ExtraModelMetadata?> = fetch(wanted, trace = null)

    /** Traced overload attaching a local-only [trace] probe to this request copy without modifying URL or headers. */
    public suspend fun fetch(
        wanted: Set<OpenAiModelId>,
        trace: ModelsDevReadTrace?,
    ): Map<OpenAiModelId, ExtraModelMetadata?> {
        val body = CatalogBody(currentCoroutineContext(), maxBytes = ModelsDevMaxBytes, trace = trace)
        val taggedRequest = if (trace != null) {
            request.newBuilder().tag(ModelsDevReadTrace::class.java, trace).build()
        } else {
            request
        }
        return http.read(taggedRequest) { response ->
            if (response.code != 200) trace?.markNon200()
            check(response.code == 200)
            body.reader(response).use { reader ->
                if (trace != null) {
                    val rowFailureCounts = IntArray(RowFailureBucketCount)
                    var rowFailureSummary: String? = null
                    trace.markParseStart()
                    try {
                        readModelsDev(reader, wanted, rowFailureCounts).also {
                            rowFailureSummary = formatRowFailureCounts(rowFailureCounts)
                        }
                    } finally {
                        trace.markParseEnd(rowFailureSummary)
                    }
                } else {
                    readModelsDev(reader, wanted)
                }
            }
        }
    }

    override fun close(): Unit = http.close()
}

internal fun readModelsDev(
    json: JsonReader,
    wanted: Set<OpenAiModelId>,
): Map<OpenAiModelId, ExtraModelMetadata?> = readModelsDev(json, wanted, rowFailureCounts = null)

private fun readModelsDev(
    json: JsonReader,
    wanted: Set<OpenAiModelId>,
    rowFailureCounts: IntArray?,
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
            result[id] = settleSelectedBucket(official, officialGroup = true, rowFailureCounts = rowFailureCounts)
        } else if (fallbackFailed) {
            result[id] = null
            if (rowFailureCounts != null) rowFailureCounts[FallbackGroupFailureIndex]++
        } else {
            val fallback = fallbackBuckets[id]
            if (fallback != null) {
                result[id] = settleSelectedBucket(fallback, officialGroup = false, rowFailureCounts = rowFailureCounts)
            }
        }
    }
    return result
}

private fun settleSelectedBucket(
    bucket: SlugBucket,
    officialGroup: Boolean,
    rowFailureCounts: IntArray?,
): ExtraModelMetadata? {
    val resolved = bucket.resolve()
    if (resolved == null && rowFailureCounts != null) {
        val index = when {
            officialGroup && bucket.duplicate && bucket.invalid -> OfficialBothFailureIndex
            officialGroup && bucket.invalid -> OfficialInvalidFailureIndex
            officialGroup -> OfficialDuplicateFailureIndex
            bucket.duplicate && bucket.invalid -> FallbackBothFailureIndex
            bucket.invalid -> FallbackInvalidFailureIndex
            else -> FallbackDuplicateFailureIndex
        }
        rowFailureCounts[index]++
    }
    return resolved
}

private fun formatRowFailureCounts(counts: IntArray): String? {
    var any = false
    for (count in counts) {
        if (count != 0) {
            any = true
            break
        }
    }
    if (!any) return null
    return buildString {
        for (index in counts.indices) {
            if (index > 0) append('/')
            append(counts[index])
        }
    }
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
            buckets.getOrPut(id, ::SlugBucket).markDuplicate()
            json.skipValue()
        } else {
            val row = ReferenceRow(json).read()
            val bucket = buckets.getOrPut(id, ::SlugBucket)
            if (row == null) bucket.markInvalid() else bucket.add(vendor, row)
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
    var duplicate = false
        private set
    var invalid = false
        private set
    private val failed: Boolean
        get() = duplicate || invalid
    private val entries = mutableListOf<VendorReferenceRow>()

    fun markDuplicate() {
        duplicate = true
    }

    fun markInvalid() {
        invalid = true
    }

    fun add(vendor: String, row: ParsedReferenceRow) {
        if (!failed) entries += VendorReferenceRow(vendor, row)
    }

    fun mergeFrom(other: SlugBucket) {
        if (other.duplicate) duplicate = true
        if (other.invalid) invalid = true
        if (!failed) {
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
                "capabilities" -> fields { capability ->
                    if (capability == "reasoning") reasoning() else json.skipValue()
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

    private fun reasoning() {
        var supported: Boolean? = null
        fields { name ->
            when (name) {
                "supported" -> if (expect(JsonToken.BOOLEAN)) supported = json.nextBoolean()
                "effort" -> if (expect(JsonToken.BEGIN_ARRAY)) {
                    val levels = linkedSetOf<String>()
                    json.beginArray()
                    while (json.hasNext()) {
                        if (!expect(JsonToken.STRING)) continue
                        val raw = json.nextString()
                        if (raw.isBlank()) valid = false else levels.add(raw)
                    }
                    json.endArray()
                    efforts = levels.toList()
                }
                else -> json.skipValue()
            }
        }
        if (supported == null || (supported == false && efforts != null)) valid = false
    }
}
