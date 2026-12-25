package io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog

import kotlin.time.Instant

public actual fun catalogAge(updatedAt: Instant, now: Instant): CatalogAge {
    val age = now - updatedAt
    return when {
        age.inWholeMinutes < 1 -> CatalogAge.Now
        age.inWholeHours < 1 -> CatalogAge.Minutes(age.inWholeMinutes)
        age.inWholeDays < 1 -> CatalogAge.Hours(age.inWholeHours)
        else -> CatalogAge.Days(age.inWholeDays)
    }
}
