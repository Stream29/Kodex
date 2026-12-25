package io.github.stream29.kodex.utils.images

import io.github.stream29.kodex.utils.imageinspection.ImageInfo

public expect fun ImageInfo.planPromptImage(mode: PromptImageMode): PromptImagePlan

/**
 * Plans prompt-image output constrained to [maxDimension], preserving source bytes when
 * dimensions fit and the format supports byte-for-byte preservation, and converting GIF to PNG.
 *
 * @throws IllegalArgumentException if [maxDimension] is not positive.
 */
public expect fun ImageInfo.planPromptImage(maxDimension: Int): PromptImagePlan

/**
 * Uses [transformer] only if the header-derived plan requires it; otherwise copies source bytes.
 * The transformer is borrowed, never closed. Result metadata is checked against the plan,
 * not independently decoded from the returned bytes. No input byte-count limit is enforced.
 * Other transformer failures propagate unchanged.
 */
public expect suspend fun ByteArray.toPromptImage(
    mode: PromptImageMode,
    transformer: PromptImageTransformer,
): EncodedImage
