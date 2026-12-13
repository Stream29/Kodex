package io.github.stream29.kodex.openai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * OpenAI image generation request.
 *
 * @property background Nullable because the API may choose the default;
 * `null` means omit this field.
 * @property n Nullable because image count is optional; `null` means omit this field.
 * @property quality Nullable because quality is optional; `null` means omit this field.
 * @property size Nullable because size is optional; `null` means omit this field.
 * @property outputFormat Nullable because the API defaults to PNG; `null` means omit this field.
 * @property frameCount Nullable because GIF frame count is optional (2..16); `null` means omit this field.
 * @property frameDurationMs Nullable because GIF frame duration is optional (20..2000 ms); `null` means omit this field.
 */
@Serializable
public data class ImageGenerationRequest(
    public val prompt: String,
    public val model: OpenAiModelId,
    public val background: ImageBackground? = null,
    public val n: Long? = null,
    public val quality: ImageQuality? = null,
    public val size: String? = null,
    @SerialName("output_format")
    public val outputFormat: ImageOutputFormat? = null,
    @SerialName("frame_count")
    public val frameCount: Int? = null,
    @SerialName("frame_duration_ms")
    public val frameDurationMs: Int? = null,
)

/**
 * OpenAI image edit request.
 *
 * @property background Nullable because the API may choose the default;
 * `null` means omit this field.
 * @property n Nullable because image count is optional; `null` means omit this field.
 * @property quality Nullable because quality is optional; `null` means omit this field.
 * @property size Nullable because size is optional; `null` means omit this field.
 * @property outputFormat Nullable because the API defaults to PNG; `null` means omit this field.
 * @property frameCount Nullable because GIF frame count is optional (2..16); `null` means omit this field.
 * @property frameDurationMs Nullable because GIF frame duration is optional (20..2000 ms); `null` means omit this field.
 */
@Serializable
public data class ImageEditRequest(
    public val images: List<ImageUrl>,
    public val prompt: String,
    public val model: OpenAiModelId,
    public val background: ImageBackground? = null,
    public val n: Long? = null,
    public val quality: ImageQuality? = null,
    public val size: String? = null,
    @SerialName("output_format")
    public val outputFormat: ImageOutputFormat? = null,
    @SerialName("frame_count")
    public val frameCount: Int? = null,
    @SerialName("frame_duration_ms")
    public val frameDurationMs: Int? = null,
)

@Serializable
public enum class ImageOutputFormat {
    @SerialName("gif")
    Gif,
}

@Serializable
public data class ImageUrl(
    @SerialName("image_url")
    public val imageUrl: String,
)

@Serializable
public enum class ImageBackground {
    @SerialName("transparent")
    Transparent,

    @SerialName("opaque")
    Opaque,

    @SerialName("auto")
    Auto,
}

@Serializable
public enum class ImageQuality {
    @SerialName("low")
    Low,

    @SerialName("medium")
    Medium,

    @SerialName("high")
    High,

    @SerialName("auto")
    Auto,
}

/**
 * OpenAI image response.
 *
 * Server-reported fields such as `quality` are intentionally omitted so future
 * server-only values do not break decoding.
 *
 * @property background Nullable because some API responses omit resolved
 * background; `null` means no value was returned.
 * @property size Nullable because some API responses omit resolved size;
 * `null` means no value was returned.
 */
@Serializable
public data class ImageResponse(
    public val created: Long,
    public val data: List<ImageData>,
    public val background: ImageBackground? = null,
    public val size: String? = null,
)

@Serializable
public data class ImageData(
    @SerialName("b64_json")
    public val b64Json: String,
)
