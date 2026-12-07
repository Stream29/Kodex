package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel

/** A sidebar body and its overlays, which must be mounted above the whole application surface. */
public interface MosaicSchedulesCatalogRenderer {
    @Composable
    public fun Content(columns: Int)

    @Composable
    public fun Overlays()
}

/** Borrows the catalog; only terminal layout and transient interaction state belong to this renderer. */
@Composable
public expect fun BoxScope.rememberMosaicSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
): MosaicSchedulesCatalogRenderer
