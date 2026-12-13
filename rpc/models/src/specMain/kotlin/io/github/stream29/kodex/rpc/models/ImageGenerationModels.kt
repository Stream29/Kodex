package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Hard encoded media payload budget (10 MiB), independent of the 16 MiB WebSocket frame limit. */
public const val MaxMediaPayloadBytes: Int = 10 * 1024 * 1024

/** Minimum animated GIF frame count supported by the Images API. */
public const val MinImageGifFrameCount: Int = 2

/** Maximum animated GIF frame count supported by the Images API. */
public const val MaxImageGifFrameCount: Int = 16

/** Minimum animated GIF per-frame duration in milliseconds supported by the Images API. */
public const val MinImageGifFrameDurationMs: Int = 20

/** Maximum animated GIF per-frame duration in milliseconds supported by the Images API. */
public const val MaxImageGifFrameDurationMs: Int = 2000

/**
 * Optional animated GIF controls for `kodex image`.
 *
 * @property frameCount Nullable because frame count is optional (2..16); `null` uses the API default (9).
 * @property frameDurationMs Nullable because per-frame duration is optional (20..2000 ms); `null` uses the API default (200 ms).
 */
@Serializable
public data class ImageGifOptions(
    @SerialName("frame_count")
    public val frameCount: Int? = null,
    @SerialName("frame_duration_ms")
    public val frameDurationMs: Int? = null,
)

/**
 * Client-supplied reference image payload read on the calling CLI's local host for image editing.
 */
@Serializable
public data class ReferencedImageInput(
    public val base64: String,
    @SerialName("mime_type")
    public val mimeType: String,
    @SerialName("file_name")
    public val fileName: String? = null,
)

/**
 * @property referencedImages Client-supplied reference images encoded by the calling CLI.
 * @property referencedImagePaths Retained only for rejection/compatibility; backend never reads host paths.
 * @property numLastImagesToInclude Retained for wire compatibility; a non-null value is unsupported.
 * @property gif Nullable because animated GIF output is optional; `null` requests default PNG output.
 */
@Serializable
public data class ImageGenToolArguments(
    public val prompt: String,
    @SerialName("referenced_images")
    public val referencedImages: List<ReferencedImageInput> = emptyList(),
    @SerialName("referenced_image_paths")
    public val referencedImagePaths: List<String>? = null,
    @SerialName("num_last_images_to_include")
    public val numLastImagesToInclude: Long? = null,
    public val gif: ImageGifOptions? = null,
)

/**
 * Generated image payload (PNG or GIF) returned by `AgentRuntimeRpc.generateImage` without backend disk writes.
 */
@Serializable
public data class GeneratedImagePayload(
    public val base64: String,
    @SerialName("mime_type")
    public val mimeType: String = "image/png",
)

/**
 * Saved image file artifact (PNG or GIF) emitted by `kodex image` after the calling CLI persists the image locally.
 *
 * Callers inspect the generated image in model context via `read_media(path)`.
 */
@Serializable
public data class GeneratedImageArtifact(
    public val path: String,
    @SerialName("mime_type")
    public val mimeType: String = "image/png",
)
