package io.github.stream29.kodex.app.pathpicker.contract

import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult

/**
 * External capabilities required by a directory-picker ViewModel.
 *
 * The component owns request sequencing, filtering, confirmation, and state
 * publication. The dependency owns path resolution and directory observation;
 * a concrete implementation must not be required by the component spec.
 */
public interface DirectoryPickerDependencies {
    public val browser: DirectoryPickerBrowser
}

/**
 * Platform-independent directory capability consumed by the picker state
 * machine.
 *
 * Bind the selected daemon and initial launch base when creating the browser.
 * The daemon resolves relative paths and `~`; the browser returns its typed
 * business results without parsing paths or retaining picker state. Calls can overlap.
 */
public interface DirectoryPickerBrowser {
    /**
     * Validates and resolves one requested directory without listing children.
     * Transport failures and cancellation propagate; domain failures are returned.
     */
    public suspend fun validate(directory: String): DirectoryValidationResult

    /**
     * Returns the daemon's complete ordered listing, including its parent and display names.
     * Transport failures and cancellation propagate; domain failures are returned.
     */
    public suspend fun load(directory: String): EnvironmentEntriesResult
}
