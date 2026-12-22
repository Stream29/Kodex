package io.github.stream29.kodex.utils.images

/**
 * Detects the image MIME type from common file signatures.
 *
 * @return The detected MIME type, or `null` when this byte array does not match one of
 * the prompt-image formats this module recognizes.
 */
public expect fun ByteArray.detectImageMimeType(): ImageMimeType?

/**
 * Detects raw media MIME type from magic-byte signatures, covering prompt images
 * (`image/png`, `image/jpeg`, `image/gif`) as well as non-prompt media (`image/webp`,
 * `application/pdf`, `image/bmp`).
 *
 * Returns `null` when no known magic-byte signature matches; callers may apply their own
 * extension fallback if desired.
 */
public expect fun ByteArray.detectRawMediaMimeType(): String?

/**
 * Returns true when Codex can safely pass source bytes through byte-for-byte.
 */
public expect val ImageMimeType.canPreserveSourceBytes: Boolean

/**
 * Detects image format and dimensions from common image container headers.
 * This inspects headers only; it does not certify that a codec can decode the whole image.
 *
 * @return The detected image info, or `null` when this byte array does not
 * match a supported prompt-image container signature.
 * @throws InvalidImageException if a recognized header is truncated, lacks required
 * size fields, or declares dimensions outside the positive Int range.
 */
public expect fun ByteArray.detectImageInfo(): ImageInfo?

/**
 * Detects image format and dimensions or fails when the bytes are unsupported.
 *
 * @throws UnsupportedImageFormatException if no supported container signature matches.
 * @throws InvalidImageException if a recognized container has invalid dimension headers.
 */
public expect fun ByteArray.requireImageInfo(): ImageInfo

/**
 * Detects image dimensions from a RIFF/WEBP container header (`VP8X`, `VP8L`, or `VP8 `).
 * This inspects container and chunk headers only; it does not certify that a codec can decode
 * the full pixel data.
 *
 * @return The detected WebP dimensions, or `null` when this byte array does not match the
 * RIFF/WEBP signature.
 * @throws InvalidImageException if a RIFF/WEBP container is truncated, has invalid chunk bounds,
 * uses an unsupported or non-keyframe bitstream header, or declares non-positive dimensions.
 */
public expect fun ByteArray.detectWebpDimensions(): ImageDimensions?
