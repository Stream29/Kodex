package io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog

import kotlin.time.Instant

/** Whole elapsed units for a visible catalog timestamp, independent of display wording. */
public sealed interface CatalogAge {
    public data object Now : CatalogAge
    public class Minutes internal constructor(public val count: Long) : CatalogAge
    public class Hours internal constructor(public val count: Long) : CatalogAge
    public class Days internal constructor(public val count: Long) : CatalogAge
}

/**
 * Classifies [now] minus [updatedAt] without reading a clock or rounding either instant.
 * Future timestamps and ages below one minute yield [CatalogAge.Now]. Otherwise returns
 * 1–59 whole minutes, 1–23 whole hours, or all complete 24-hour days, without a year cutoff.
 */
public expect fun catalogAge(updatedAt: Instant, now: Instant): CatalogAge
