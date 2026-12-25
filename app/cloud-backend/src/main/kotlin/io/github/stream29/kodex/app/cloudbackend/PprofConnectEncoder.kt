package io.github.stream29.kodex.app.cloudbackend

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

internal enum class JfrProfileType(val label: String, val sample: String, val unit: String) {
    Exec("exec", "samples", "count"),
    Alloc("alloc", "space", "bytes"),
}

internal const val JFR_BUCKET_SECONDS = 60L

/** One Connect unary PushRequest. Only RawSample.raw_profile is gzip compressed. */
internal fun encodeJfrPush(
    resourceLabels: Map<String, String>,
    startSeconds: Long,
    type: JfrProfileType,
    stacks: Map<List<String>, Long>,
    maxBytes: Int,
): ByteArray {
    val profile = Wire(maxBytes)
    val strings = linkedMapOf("" to 0L)
    fun index(value: String): Long = strings.getOrPut(value) { strings.size.toLong() }
    fun valueType(field: Int, name: String, unit: String) = profile.message(field) {
        number(1, index(name))
        number(2, index(unit))
    }
    valueType(1, type.sample, type.unit)
    valueType(11, "events", "count")
    profile.number(12, 1)
    profile.number(9, Math.multiplyExact(startSeconds, 1_000_000_000L))
    profile.number(10, JFR_BUCKET_SECONDS * 1_000_000_000L)

    // One anonymous mapping; a symbol has the same nonzero location and function ID.
    profile.message(3) {
        number(1, 1)
        number(7, 1) // has_functions
    }
    val ids = linkedMapOf<String, Long>()
    for ((stack, value) in stacks) {
        profile.message(2) {
            message(1) { // packed location_id, JFR already returns the leaf first
                for (name in stack) varint(ids.getOrPut(name) { ids.size + 1L })
            }
            message(2) { varint(value) } // packed value
        }
    }
    for ((name, id) in ids) {
        profile.message(4) {
            number(1, id)
            number(2, 1)
            message(4) { number(1, id) } // line.function_id
        }
        profile.message(5) {
            number(1, id)
            number(2, index(name))
            number(3, index(name))
        }
    }
    for (text in strings.keys) profile.bytes(6, text.encodeToByteArray())

    val compressed = Wire(maxBytes)
    GZIPOutputStream(compressed).use { profile.writeTo(it) }
    val request = Wire(maxBytes)
    request.message(1) {
        fun label(name: String, value: String) = message(1) {
            bytes(1, name.encodeToByteArray())
            bytes(2, value.encodeToByteArray())
        }
        label("__name__", "jfr_${type.label}")
        for ((key, value) in resourceLabels) label(key, value)
        message(2) { bytes(1, compressed.toByteArray()) }
    }
    return request.toByteArray()
}

internal class JfrEncodingLimit : Exception()

/** Only the varint and length-delimited wire types used by Profile and PushRequest. */
private class Wire(private val limit: Int) : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (count >= limit) throw JfrEncodingLimit()
        super.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len > limit - count) throw JfrEncodingLimit()
        super.write(b, off, len)
    }

    fun varint(value: Long) {
        var remaining = value
        while (remaining and 127L != remaining) {
            write(remaining.toInt() or 128)
            remaining = remaining ushr 7
        }
        write(remaining.toInt())
    }

    fun number(field: Int, value: Long) {
        varint(field.toLong() shl 3)
        varint(value)
    }

    fun bytes(field: Int, value: ByteArray) {
        varint((field.toLong() shl 3) or 2L)
        varint(value.size.toLong())
        write(value, 0, value.size)
    }

    fun message(field: Int, block: Wire.() -> Unit) {
        val nested = Wire(limit).apply(block)
        varint((field.toLong() shl 3) or 2L)
        varint(nested.size().toLong())
        nested.writeTo(this)
    }
}
