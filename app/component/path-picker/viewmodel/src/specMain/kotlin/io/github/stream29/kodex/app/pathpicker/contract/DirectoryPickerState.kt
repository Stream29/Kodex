package io.github.stream29.kodex.app.pathpicker.contract

import io.github.stream29.kodex.rpc.models.EnvironmentEntry

/**
 * Atomic state for one independently owned directory-picker workflow.
 *
 * The renderer must always show [currentDirectory] and [filterQuery]. It must
 * render [loadState] as loading, ready content, or a failure affordance;
 * [visibleChildren] is the only child list that should be presented.
 */
public data class DirectoryPickerState(
    /** Current case-insensitive child-directory filter. */
    public val filterQuery: String = "",
    /** Current request lifecycle and its observable result. */
    public val loadState: DirectoryPickerLoadState,
    /** Bounded recently confirmed canonical directories for this picker's environment (newest first). */
    public val recentDirectories: List<String> = emptyList(),
)

/**
 * The directory request currently owned by a picker workflow.
 *
 * [Loading] renders a progress state and does not expose parent navigation.
 * [Ready] renders [Ready.children] after filtering and exposes confirmation.
 * [Failed] prefers [Failed.details] over [Failed.failure] while retaining the requested path and
 * allows retry or dismissal. Confirmation is available in every state because
 * it independently validates the target; it does not require a loaded list.
 * An empty ready list must distinguish no child directories from no filter
 * matches. Navigation to a child and to an available parent is delegated to
 * the ViewModel; focus, scroll position, layout and keyboard bindings belong
 * to the renderer.
 */
public sealed interface DirectoryPickerLoadState {
    public val requestId: Long
    public val requestedDirectory: String

    /**
     * A newly requested target whose children are not yet available.
     * @throws IllegalArgumentException if the request id is not positive.
     */
    public data class Loading(
        override val requestId: Long,
        override val requestedDirectory: String,
    ) : DirectoryPickerLoadState {
        init {
            require(requestId > 0) { "A directory-picker request id must be positive." }
        }
    }

    /**
     * A completed, resolved directory and its ordered direct children.
     * @throws IllegalArgumentException if the request id is not positive.
     */
    public data class Ready(
        override val requestId: Long,
        override val requestedDirectory: String,
        public val directory: String,
        /**
         * The ViewModel publishes a shallow snapshot of direct children in device order.
         * Navigate with each entry's path as supplied, without parsing it.
         */
        public val children: List<EnvironmentEntry>,
        public val parentDirectory: String?,
    ) : DirectoryPickerLoadState {
        init {
            require(requestId > 0) { "A directory-picker request id must be positive." }
        }
    }

    /**
     * A failed request whose target is retained for retry or confirmation.
     * @throws IllegalArgumentException if the request id is not positive.
     */
    public data class Failed(
        override val requestId: Long,
        override val requestedDirectory: String,
        /** Typed failure that the renderer must make recoverable or dismissible. */
        public val failure: DirectoryPickerFailure,
        public val parentDirectory: String? = null,
        /** Nonblank diagnostic to display instead of the classification fallback, when supplied. */
        public val details: String? = null,
    ) : DirectoryPickerLoadState {
        init {
            require(requestId > 0) { "A directory-picker request id must be positive." }
        }
    }
}

/** Typed reason why a requested directory could not be validated or listed. */
public sealed interface DirectoryPickerFailure {
    /** A path beginning with `~` was requested, but no user home was available. */
    public data object HomeDirectoryUnavailable : DirectoryPickerFailure

    /** Coarse validation failure; the directory may exist but be unreadable. */
    public data class NotDirectory(
        public val directory: String,
    ) : DirectoryPickerFailure

    /**
     * A filesystem operation failed for a reason without a portable typed representation.
     * @throws IllegalArgumentException if the detail is blank.
     */
    public data class FileSystem(
        public val detail: String,
    ) : DirectoryPickerFailure {
        init {
            require(detail.isNotBlank()) { "A filesystem failure detail must not be blank." }
        }
    }
}

/** Directory displayed as the current navigation target. */
public val DirectoryPickerState.currentDirectory: String
    get() = when (val loadState = loadState) {
        is DirectoryPickerLoadState.Loading -> loadState.requestedDirectory
        is DirectoryPickerLoadState.Ready -> loadState.directory
        is DirectoryPickerLoadState.Failed -> loadState.requestedDirectory
    }

/** Filter and display name. Only an empty name falls back to the full path; whitespace is preserved. */
public inline val EnvironmentEntry.pickerName: String
    get() = name.ifEmpty { path }

/**
 * Ready children whose [pickerName] contains the query ignoring case, in device order.
 * An empty query returns the original list. Loading and failed states expose no children.
 */
public inline val DirectoryPickerState.visibleChildren: List<EnvironmentEntry>
    get() {
        val children = (loadState as? DirectoryPickerLoadState.Ready)?.children ?: return emptyList()
        if (filterQuery.isEmpty()) return children
        return children.filter { it.pickerName.contains(filterQuery, ignoreCase = true) }
    }

/** Whether the current non-loading target has a navigable parent. */
public val DirectoryPickerState.canNavigateUp: Boolean
    get() = parentDirectory != null

/** Parent supplied by the directory capability; loading never exposes navigation. */
public val DirectoryPickerState.parentDirectory: String?
    get() = when (val load = loadState) {
        is DirectoryPickerLoadState.Loading -> null
        is DirectoryPickerLoadState.Ready -> load.parentDirectory
        is DirectoryPickerLoadState.Failed -> load.parentDirectory
    }
