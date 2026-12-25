package io.github.stream29.kodex.utils.imageinspection

/** @throws IllegalArgumentException if width or height is not positive. */
public data class ImageDimensions(
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width >= 1) { "width must be positive" }
        require(height >= 1) { "height must be positive" }
    }
}

public data class ImageInfo(
    public val mimeType: ImageMimeType,
    public val dimensions: ImageDimensions,
)

/**
 * Image bytes matched a supported container signature but could not be parsed.
 */
public class InvalidImageException(
    public val reason: String,
) : IllegalArgumentException("Invalid image: $reason")
