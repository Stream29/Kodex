package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Hard encoded media payload budget (10 MiB), independent of the 16 MiB WebSocket frame limit. */
public const val MaxMediaPayloadBytes: Int = 10 * 1024 * 1024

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
)

/**
 * Generated PNG image payload returned by `AgentRuntimeRpc.generateImage` without backend disk writes.
 */
@Serializable
public data class GeneratedImagePayload(
    public val base64: String,
    @SerialName("mime_type")
    public val mimeType: String = "image/png",
)

/**
 * Saved PNG file artifact emitted by `kodex image` after the calling CLI persists the image locally.
 *
 * Callers inspect the generated image in model context via `read_media(path)`.
 */
@Serializable
public data class GeneratedImageArtifact(
    public val path: String,
    @SerialName("mime_type")
    public val mimeType: String = "image/png",
)
