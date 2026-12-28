package io.github.stream29.kodex.app.runtimeconfiguration

/** Renderer presentation only; keys preserve provider/model/effort/tier or ACP option identity. */
public sealed interface RuntimeMenuEntry {
    public val key: Any
    public val label: String
    public val selected: Boolean
    public val enabled: Boolean
    public val supportingText: String?

    /** Children are evaluated only for an opened level, avoiding a catalog-wide Cartesian product. */
    public data class Branch(
        override val key: Any,
        override val label: String,
        override val selected: Boolean,
        public val initialChildKey: Any,
        override val enabled: Boolean = true,
        public val children: () -> List<RuntimeMenuEntry>,
        override val supportingText: String? = null,
    ) : RuntimeMenuEntry {
        public constructor(key: Any, label: String, selected: Boolean, initialChildKey: Any, items: () -> List<RuntimeMenuEntry>) :
            this(key, label, selected, initialChildKey, true, items)
    }

    /** Only a leaf admits a command; branch navigation and dismissal never write. */
    public data class Command(
        override val key: Any,
        override val label: String,
        override val selected: Boolean,
        override val enabled: Boolean = true,
        public val onSelect: () -> Unit,
        override val supportingText: String? = null,
    ) : RuntimeMenuEntry {
        public constructor(key: Any, label: String, selected: Boolean, action: () -> Unit) :
            this(key, label, selected, true, action)
    }
}

/**
 * Projects a lazy [RuntimeMenuOption] tree into renderer entries.
 * Only [RuntimeMenuSelection.Configure] leaves expand into apply/resume choices when
 * [canApplyAndResume] is true; settings, drafts, and actions like probe retry emit a single command.
 */
public expect fun RuntimeMenuOption.toEntry(
    canApplyAndResume: Boolean,
    onSelect: (RuntimeMenuSelection, Boolean) -> Unit,
): RuntimeMenuEntry
