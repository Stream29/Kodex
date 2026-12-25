package io.github.stream29.kodex.app.cloudbackend

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.context.Context
import jdk.jfr.consumer.RecordedEvent
import jdk.jfr.consumer.RecordedFrame
import java.util.TreeMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicReference

internal enum class JfrDrop(reason: String) {
    Late("late"), Overflow("overflow"), QueueFull("queue_full"), Truncated("truncated"),
    NoStack("no_stack"), DataLoss("data_loss"), DisallowedFrame("disallowed_frame"),
    EncodeLimit("encode_limit"), Shutdown("shutdown");

    val attributes: Attributes = Attributes.of(AttributeKey.stringKey("reason"), reason)
}

internal enum class PushStatus { Confirmed, Rejected, Unknown, Unsent }

internal class JfrSamples {
    val stacks = HashMap<List<String>, Long>()
    var count = 0L
    var total = 0L
    var status = PushStatus.Unsent
}

internal class JfrBucket(val start: Long) {
    val end = start + JFR_BUCKET_SECONDS
    val profiles = JfrProfileType.entries.associateWith { JfrSamples() }
    val symbols = HashMap<String, String>()
    val count get() = profiles.values.sumOf { it.count }
}

private class Settlement(bucket: JfrBucket) {
    val end = bucket.end
    val samples = bucket.profiles.mapValues { it.value.count }
    val weight = bucket.profiles.getValue(JfrProfileType.Alloc).total
    val statuses = bucket.profiles.mapValues { it.value.status }
}

internal class JfrMetrics(meter: Meter, queue: ArrayBlockingQueue<JfrBucket>) {
    private val latest = AtomicReference<Settlement?>()
    private val dropped = meter.counterBuilder("kodex.profiling.dropped").setUnit("{item}").build()

    init {
        for (reason in JfrDrop.entries) dropped.add(0, reason.attributes, Context.root())
    }

    private fun Meter.gauge(name: String, unit: String) =
        gaugeBuilder(name).ofLongs().setUnit(unit).buildObserver()

    private val end = meter.gauge("kodex.profiling.last_bucket_end", "s")
    private val samples = meter.gauge("kodex.profiling.bucket_samples", "{sample}")
    private val weight = meter.gauge("kodex.profiling.bucket_weight", "By")
    private val status = meter.gauge("kodex.profiling.push_status", "{status}")
    private val depth = meter.gauge("kodex.profiling.queue_depth", "{bucket}")
    val callback = meter.batchCallback({
        depth.record(queue.size.toLong())
        val bucket = latest.get() ?: return@batchCallback
        end.record(bucket.end)
        for (type in JfrProfileType.entries) {
            val attrs = Attributes.builder().put("profile_type", type.label).build()
            samples.record(bucket.samples.getValue(type), attrs)
            if (type == JfrProfileType.Alloc) weight.record(bucket.weight, attrs)
            for (state in PushStatus.entries) {
                val value = if (state == bucket.statuses.getValue(type)) 1L else 0L
                status.record(value, attrs.toBuilder().put("status", state.name.lowercase()).build())
            }
        }
    }, depth, end, samples, weight, status)

    fun drop(reason: JfrDrop, count: Long = 1) = dropped.add(count, reason.attributes, Context.root())

    fun settle(bucket: JfrBucket) {
        // A full queue can settle a newer bucket before the in-flight request completes.
        val snapshot = Settlement(bucket)
        latest.updateAndGet { old -> if (old == null || old.end < snapshot.end) snapshot else old }
    }
}

/** Only the stream mutates open buckets. A successful offer transfers ownership to the writer. */
internal class JfrBuckets(
    private val limits: JfrLimits,
    private val queue: ArrayBlockingQueue<JfrBucket>,
    private val metrics: JfrMetrics,
) {
    private val active = TreeMap<Long, JfrBucket>()
    private var watermark = Long.MIN_VALUE
    @Volatile var stopped = false
        private set

    @Synchronized
    fun accept(event: RecordedEvent, type: JfrProfileType) {
        if (stopped) return metrics.drop(JfrDrop.Shutdown)
        val second = event.startTime.epochSecond
        val start = Math.floorDiv(second, JFR_BUCKET_SECONDS) * JFR_BUCKET_SECONDS
        advance()
        if (start + JFR_BUCKET_SECONDS <= watermark) return metrics.drop(JfrDrop.Late)
        val value = if (type == JfrProfileType.Exec) 1L else event.getLong("weight")
        if (value <= 0L) return
        val trace = event.stackTrace ?: return metrics.drop(JfrDrop.NoStack)
        val frames = trace.frames
        if (frames.isEmpty()) return metrics.drop(JfrDrop.NoStack)
        if (trace.isTruncated || frames.size > limits.depth) metrics.drop(JfrDrop.Truncated)
        val bucket = active.getOrPut(start) {
            if (active.size >= limits.activeBuckets) return metrics.drop(JfrDrop.Overflow)
            JfrBucket(start)
        }
        val samples = bucket.profiles.getValue(type)
        if (value > Long.MAX_VALUE - samples.total) return metrics.drop(JfrDrop.Overflow)
        val depth = minOf(frames.size, limits.depth)
        val stack = ArrayList<String>(depth)
        var disallowed = 0L
        for (i in 0 until depth) {
            val name = frames[i].staticName(bucket.symbols)
            if (name == null) {
                disallowed++
                stack.add("<redacted>")
            } else {
                stack.add(bucket.symbols.getOrPut(name) {
                    if (bucket.symbols.size >= MAX_SYMBOLS) return metrics.drop(JfrDrop.Overflow)
                    name
                })
            }
        }
        if (disallowed > 0) metrics.drop(JfrDrop.DisallowedFrame, disallowed)
        val previous = samples.stacks[stack]
        if (previous == null && bucket.profiles.values.sumOf { it.stacks.size } >= limits.stacks) {
            return metrics.drop(JfrDrop.Overflow)
        }
        samples.stacks[stack] = (previous ?: 0L) + value
        samples.total += value
        samples.count++
    }

    @Synchronized
    fun advance() {
        // Keep sealed minutes closed even if the wall clock moves backwards.
        watermark = maxOf(watermark, System.currentTimeMillis() / 1000 - limits.graceSeconds)
        while (active.isNotEmpty()) {
            val bucket = active.firstEntry().value
            if (bucket.end > watermark) break
            active.pollFirstEntry()
            bucket.symbols.clear()
            if (!queue.offer(bucket)) {
                metrics.drop(JfrDrop.QueueFull, bucket.count)
                metrics.settle(bucket)
            }
        }
    }

    @Synchronized
    fun stop() {
        if (stopped) return
        advance()
        for (bucket in active.values) metrics.drop(JfrDrop.Shutdown, bucket.count)
        active.clear()
        stopped = true
    }
}

private const val MAX_SYMBOLS = 8192
private val allowedPackages = listOf(
    "io.github.stream29.kodex.", "io.ktor.", "kotlinx.", "kotlin.", "java.", "javax.", "jdk.", "sun.",
    "org.jetbrains.exposed.", "org.postgresql.", "io.lettuce.", "io.netty.", "org.eclipse.jetty.",
    "io.opentelemetry.", "ch.qos.logback.", "org.slf4j.",
)
private val staticClass = Regex("""[A-Za-z_][A-Za-z_0-9]*(?:\.[A-Za-z_][A-Za-z_0-9]*)+""")
private val staticMethod = Regex("""[A-Za-z_][A-Za-z_0-9]*|<init>|<clinit>""")

private fun RecordedFrame.staticName(symbols: Map<String, String>): String? {
    if (!isJavaFrame) return null
    val method = method ?: return null
    if (method.isHidden) return null
    val owner = method.type.name
    val name = method.name
    // Reject generated/hidden classes, lambda suffixes, descriptors and paths, rather than
    // trying to extract a plausible-looking suffix from an arbitrary JVM identifier.
    if (owner.length + name.length > 255) return null
    val symbol = "$owner.$name"
    symbols[symbol]?.let { return it }
    if (allowedPackages.none { owner.startsWith(it) }) return null
    if (!staticClass.matches(owner) || !staticMethod.matches(name)) return null
    return symbol
}
