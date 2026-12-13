package io.github.stream29.kodex.app.sessiontabbar.contract

import androidx.compose.runtime.Composable

/**
 * Exact stable identity of one tab admission. Labels are not identities:
 * renaming, ordering and selected-index changes must not redirect callbacks.
 *
 * @throws IllegalArgumentException if [value] is blank.
 */
public data class SessionTabIdentity(public val value: String) {
    init {
        require(value.isNotBlank()) { "A Session tab identity must not be blank." }
    }
}

/**
 * Immutable tab presentation supplied by Application. The component does not
 * retain a registry, query a selected tab, or derive this value from another
 * mutable source. The list order is the render order and is preserved exactly.
 *
 * @throws IllegalArgumentException if [label] is blank.
 */
public data class SessionTabPresentation(
    public val identity: SessionTabIdentity,
    public val label: String,
    public val running: Boolean = false,
) {
    init {
        require(label.isNotBlank()) { "A Session tab label must not be blank." }
    }
}

/**
 * Atomic immutable snapshot consumed by the renderer. A null [selected] means
 * no open tab is selected (for example when New Session is active). When present it must identify
 * one item in [tabs]. Duplicate identities are rejected so exact callbacks
 * cannot be ambiguous.
 *
 * @throws IllegalArgumentException if identities repeat or a non-null selected
 * identity is not present.
 */
public data class SessionTabBarState(
    public val tabs: List<SessionTabPresentation>,
    public val selected: SessionTabIdentity?,
) {
    init {
        require(tabs.map(SessionTabPresentation::identity).distinct().size == tabs.size) {
            "Session tab identities must be unique."
        }
        require(selected == null || tabs.any { it.identity == selected }) {
            "The selected Session tab must be present in the snapshot."
        }
    }
}

/**
 * Exact host callbacks. Application remains the owner of the mutable registry,
 * selected index, tab closure and root popup lifecycle. These
 * methods receive only the identity captured from the immutable snapshot; a
 * host adapter must verify that identity is still admitted before acting.
 */
public interface SessionTabBarCallbacks {
    /** Selects the captured tab identity; stale identities must be ignored. */
    public fun select(identity: SessionTabIdentity): Unit

    /** Closes the captured tab identity; stale identities must be ignored. */
    public fun close(identity: SessionTabIdentity): Unit = Unit

    /** Renderer control placed before the tabs, such as the singleton New Session action. */
    public val leadingAction: (@Composable () -> Unit)? get() = null
}
