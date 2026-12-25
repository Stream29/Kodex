package io.github.stream29.kodex.utils.images

import io.github.stream29.kodex.utils.imageinspection.ImageDimensions
import io.github.stream29.kodex.utils.imageinspection.ImageInfo
import io.github.stream29.kodex.utils.imageinspection.ImageMimeType
import io.github.stream29.kodex.utils.imageinspection.requireImageInfo

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val promptImageProcessingTest by testSuite {
    test("plan prompt image preserves supported source bytes when no resize is needed") {
        val source = ImageInfo(ImageMimeType.Png, ImageDimensions(64, 32))
        val plan = source.planPromptImage(PromptImageMode.ResizeToFit)

        assertEquals(ImageDimensions(64, 32), plan.outputDimensions)
        assertEquals(ImageMimeType.Png, plan.outputMimeType)
        assertTrue(plan.preservesSourceBytes)
        assertFalse(plan.requiresTransformation)
    }

    test("plan prompt image requests resize for large images") {
        val source = ImageInfo(ImageMimeType.Png, ImageDimensions(4096, 2048))
        val plan = source.planPromptImage(PromptImageMode.ResizeToFit)

        assertEquals(ImageDimensions(2048, 1024), plan.outputDimensions)
        assertEquals(ImageMimeType.Png, plan.outputMimeType)
        assertFalse(plan.preservesSourceBytes)
        assertTrue(plan.requiresTransformation)
    }

    test("plan prompt image preserves supported output format when resize is needed") {
        val source = ImageInfo(ImageMimeType.Jpeg, ImageDimensions(4096, 2048))
        val plan = source.planPromptImage(PromptImageMode.ResizeToFit)

        assertEquals(ImageDimensions(2048, 1024), plan.outputDimensions)
        assertEquals(ImageMimeType.Jpeg, plan.outputMimeType)
        assertTrue(plan.requiresTransformation)
    }

    test("plan prompt image converts gif to png") {
        val source = ImageInfo(ImageMimeType.Gif, ImageDimensions(64, 32))
        val plan = source.planPromptImage(PromptImageMode.ResizeToFit)

        assertEquals(ImageDimensions(64, 32), plan.outputDimensions)
        assertEquals(ImageMimeType.Png, plan.outputMimeType)
        assertTrue(plan.requiresTransformation)
    }

    test("plan prompt image with explicit maxDimension preserves format and converts gif") {
        val smallPng = ImageInfo(ImageMimeType.Png, ImageDimensions(800, 600)).planPromptImage(1024)
        assertEquals(ImageDimensions(800, 600), smallPng.outputDimensions)
        assertEquals(ImageMimeType.Png, smallPng.outputMimeType)
        assertTrue(smallPng.preservesSourceBytes)
        assertFalse(smallPng.requiresTransformation)

        val largeJpeg = ImageInfo(ImageMimeType.Jpeg, ImageDimensions(3000, 1500)).planPromptImage(1000)
        assertEquals(ImageDimensions(1000, 500), largeJpeg.outputDimensions)
        assertEquals(ImageMimeType.Jpeg, largeJpeg.outputMimeType)
        assertFalse(largeJpeg.preservesSourceBytes)
        assertTrue(largeJpeg.requiresTransformation)

        val smallGif = ImageInfo(ImageMimeType.Gif, ImageDimensions(320, 240)).planPromptImage(1024)
        assertEquals(ImageDimensions(320, 240), smallGif.outputDimensions)
        assertEquals(ImageMimeType.Png, smallGif.outputMimeType)
        assertFalse(smallGif.preservesSourceBytes)
        assertTrue(smallGif.requiresTransformation)

        val largeGif = ImageInfo(ImageMimeType.Gif, ImageDimensions(1024, 512)).planPromptImage(512)
        assertEquals(ImageDimensions(512, 256), largeGif.outputDimensions)
        assertEquals(ImageMimeType.Png, largeGif.outputMimeType)
        assertFalse(largeGif.preservesSourceBytes)
        assertTrue(largeGif.requiresTransformation)

        assertFailsWith<IllegalArgumentException> {
            ImageInfo(ImageMimeType.Png, ImageDimensions(64, 32)).planPromptImage(0)
        }
        assertFailsWith<IllegalArgumentException> {
            ImageInfo(ImageMimeType.Png, ImageDimensions(64, 32)).planPromptImage(-16)
        }
    }

    test("encoded images and transform requests copy input and getter arrays") {
        val input = pngBytes(64, 32)
        val expected = input.copyOf()
        val plan = input.requireImageInfo().planPromptImage(PromptImageMode.ResizeToFit)
        val image = EncodedImage(input, ImageMimeType.Png, ImageDimensions(64, 32))
        val request = PromptImageTransformRequest(input, plan)
        input.fill(0)
        image.bytes.fill(1)
        request.sourceBytes.fill(2)
        assertContentEquals(expected, image.bytes)
        assertContentEquals(expected, request.sourceBytes)
        assertTrue(image.toDataUrl().startsWith("data:image/png;base64,"))
    }
}
