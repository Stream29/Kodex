package io.github.stream29.kodex.utils.zlib

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.InflaterInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

val blockCodecJvmInteropTest by testSuite {
    test("JVM gzip output uses standard 10-byte header and interoperates with JDK GZIPInputStream and GZIPOutputStream") {
        val sample = ("terminal output line 世界 1234567890\n").repeat(200).encodeToByteArray()
        val encoded = compressBlock(sample, ZlibFormat.Gzip)
        val expectedPrefix = byteArrayOf(
            0x1F, 0x8B.toByte(), 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF.toByte(),
        )
        assertContentEquals(expectedPrefix, encoded.copyOf(10))

        val jdkDecoded = GZIPInputStream(ByteArrayInputStream(encoded)).use { it.readBytes() }
        assertContentEquals(sample, jdkDecoded)

        val jdkEncoded = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(sample) }
        }.toByteArray()
        assertContentEquals(sample, decompressBlock(jdkEncoded, ZlibFormat.Gzip, maxOutputBytes = sample.size))

        val zlibEncoded = compressBlock(sample, ZlibFormat.Zlib)
        val jdkZlibDecoded = InflaterInputStream(ByteArrayInputStream(zlibEncoded)).use { it.readBytes() }
        assertContentEquals(sample, jdkZlibDecoded)
        assertEquals(sample.size, decompressBlock(zlibEncoded, ZlibFormat.Zlib, maxOutputBytes = sample.size).size)
    }
}
