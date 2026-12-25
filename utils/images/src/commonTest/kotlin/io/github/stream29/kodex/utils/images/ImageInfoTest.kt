package io.github.stream29.kodex.utils.images

import io.github.stream29.kodex.utils.imageinspection.ImageDimensions
import io.github.stream29.kodex.utils.imageinspection.ImageInfo
import io.github.stream29.kodex.utils.imageinspection.ImageMimeType
import io.github.stream29.kodex.utils.imageinspection.InvalidImageException
import io.github.stream29.kodex.utils.imageinspection.UnsupportedImageFormatException
import io.github.stream29.kodex.utils.imageinspection.detectImageInfo
import io.github.stream29.kodex.utils.imageinspection.detectImageMimeType
import io.github.stream29.kodex.utils.imageinspection.detectRawMediaMimeType
import io.github.stream29.kodex.utils.imageinspection.detectWebpDimensions
import io.github.stream29.kodex.utils.imageinspection.requireImageInfo

import de.infix.testBalloon.framework.core.testSuite

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull



val imageInfoTest by testSuite {
    test("detect image info reads supported container dimensions") {
        assertEquals(
            ImageInfo(ImageMimeType.Png, ImageDimensions(64, 32)),
            pngBytes(64, 32).detectImageInfo(),
        )
        assertEquals(
            ImageInfo(ImageMimeType.Gif, ImageDimensions(64, 32)),
            gifBytes(64, 32).detectImageInfo(),
        )
        assertEquals(
            ImageInfo(ImageMimeType.Jpeg, ImageDimensions(64, 32)),
            jpegBytes(64, 32).detectImageInfo(),
        )
    }

    test("detect image info returns null for unsupported bytes") {
        assertNull("not an image".encodeToByteArray().detectImageInfo())
        assertNull(riffWebpBytes().detectImageInfo())
        assertFailsWith<UnsupportedImageFormatException> {
            "not an image".encodeToByteArray().requireImageInfo()
        }
    }

    test("detect image info rejects malformed supported containers") {
        assertFailsWith<InvalidImageException> {
            byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
                .detectImageInfo()
        }
        assertFailsWith<InvalidImageException> {
            byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xda.toByte())
                .detectImageInfo()
        }
    }

    test("detect webp dimensions reads VP8X, VP8L, and VP8 headers without exposing WebP to prompt images") {
        val vp8x = webpVp8xBytes(3840, 2160)
        val vp8l = webpVp8lBytes(640, 480)
        val vp8 = webpVp8Bytes(1280, 720)

        assertEquals(ImageDimensions(3840, 2160), vp8x.detectWebpDimensions())
        assertEquals(ImageDimensions(640, 480), vp8l.detectWebpDimensions())
        assertEquals(ImageDimensions(1280, 720), vp8.detectWebpDimensions())

        for (sample in listOf(vp8x, vp8l, vp8)) {
            assertEquals("image/webp", sample.detectRawMediaMimeType())
            assertNull(sample.detectImageMimeType())
            assertNull(sample.detectImageInfo())
            assertFailsWith<UnsupportedImageFormatException> { sample.requireImageInfo() }
        }
    }

    test("detect webp dimensions returns null for non-WebP bytes") {
        assertNull("not an image".encodeToByteArray().detectWebpDimensions())
        assertNull(pngBytes(64, 32).detectWebpDimensions())
        assertNull(jpegBytes(64, 32).detectWebpDimensions())
        assertNull(gifBytes(64, 32).detectWebpDimensions())
    }

    test("detect webp dimensions rejects truncated or malformed WebP containers") {
        assertFailsWith<InvalidImageException> { riffWebpBytes().detectWebpDimensions() }
        assertFailsWith<InvalidImageException> {
            webpVp8xBytes(64, 32).copyOf(24).detectWebpDimensions()
        }
        assertFailsWith<InvalidImageException> {
            webpChunkBytes("VP8X", ByteArray(9)).detectWebpDimensions()
        }
        assertFailsWith<InvalidImageException> {
            webpChunkBytes("VP8L", byteArrayOf(0x2f, 0x00, 0x00, 0x00, 0x00), includePadding = false)
                .detectWebpDimensions()
        }
        assertFailsWith<InvalidImageException> {
            webpChunkBytes("VP8L", byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00)).detectWebpDimensions()
        }
        assertFailsWith<InvalidImageException> {
            webpVp8Bytes(64, 32, frameTagByte0 = 0x01).detectWebpDimensions()
        }
        assertFailsWith<InvalidImageException> {
            webpVp8Bytes(64, 32, startCode = byteArrayOf(0x00, 0x00, 0x00)).detectWebpDimensions()
        }
        assertFailsWith<InvalidImageException> {
            webpVp8Bytes(0, 32).detectWebpDimensions()
        }
        assertFailsWith<InvalidImageException> {
            webpVp8Bytes(64, 0).detectWebpDimensions()
        }
        assertFailsWith<InvalidImageException> {
            webpChunkBytes("JUNK", ByteArray(10)).detectWebpDimensions()
        }
    }
}
