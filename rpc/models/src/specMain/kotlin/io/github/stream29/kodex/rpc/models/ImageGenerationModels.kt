package io.github.stream29.kodex.rpc.models

/** Hard encoded media payload budget (10 MiB), independent of the 16 MiB WebSocket frame limit. */
public const val MaxMediaPayloadBytes: Int = 10 * 1024 * 1024

/** Maximum reference images accepted by `kodex image` and the Images edit API. */
public const val MaxImageReferenceImages: Int = 5

/** Minimum animated GIF frame count supported by the Images API. */
public const val MinImageGifFrameCount: Int = 2

/** Maximum animated GIF frame count supported by the Images API. */
public const val MaxImageGifFrameCount: Int = 16

/** Minimum animated GIF per-frame duration in milliseconds supported by the Images API. */
public const val MinImageGifFrameDurationMs: Int = 20

/** Maximum animated GIF per-frame duration in milliseconds supported by the Images API. */
public const val MaxImageGifFrameDurationMs: Int = 2000

/**
 * In-process backend model for optional animated GIF controls in `kodex image`.
 *
 * @property frameCount Nullable because frame count is optional (2..16); `null` uses the API default (9).
 * @property frameDurationMs Nullable because per-frame duration is optional (20..2000 ms); `null` uses the API default (200 ms).
 */
public data class ImageGifOptions(
    public val frameCount: Int? = null,
    public val frameDurationMs: Int? = null,
) {
    init {
        frameCount?.let { count ->
            require(count in MinImageGifFrameCount..MaxImageGifFrameCount) {
                "frameCount must be between $MinImageGifFrameCount and $MaxImageGifFrameCount (got $count)"
            }
        }
        frameDurationMs?.let { durationMs ->
            require(durationMs in MinImageGifFrameDurationMs..MaxImageGifFrameDurationMs) {
                "frameDurationMs must be between $MinImageGifFrameDurationMs and $MaxImageGifFrameDurationMs (got $durationMs)"
            }
        }
    }
}

/**
 * In-process backend model for a prepared reference image payload passed to image editing.
 */
public data class ReferencedImageInput(
    public val base64: String,
    public val mimeType: String,
)

/**
 * In-process backend arguments for `kodex image` generation or editing.
 *
 * @property referencedImages Prepared reference images encoded in memory; empty selects generation, non-empty selects editing.
 * @property gif Nullable because animated GIF output is optional; `null` requests default PNG output.
 */
public data class ImageGenToolArguments(
    public val prompt: String,
    public val referencedImages: List<ReferencedImageInput> = emptyList(),
    public val gif: ImageGifOptions? = null,
)

/**
 * In-process generated image payload (PNG or GIF) returned by the provider client without backend disk writes.
 */
public data class GeneratedImagePayload(
    public val base64: String,
    public val mimeType: String = "image/png",
)
