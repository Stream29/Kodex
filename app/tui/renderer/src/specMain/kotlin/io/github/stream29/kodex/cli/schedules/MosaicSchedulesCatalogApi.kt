package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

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

/** Mount [MosaicSchedulesCatalogRenderer.Overlays] at the root popup host. */
@Composable
public expect fun BoxScope.rememberMosaicSchedulesSidebar(
    viewModel: SchedulesCatalogViewModel,
    environments: List<EnvironmentDescriptor>,
    onCollapse: (() -> Unit)?,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((String, String) -> Unit)? = null,
    deleteEnabled: (AgentId) -> Boolean = { true },
    onOpenInteractiveOverlay: () -> Unit = {},
): MosaicSchedulesCatalogRenderer
