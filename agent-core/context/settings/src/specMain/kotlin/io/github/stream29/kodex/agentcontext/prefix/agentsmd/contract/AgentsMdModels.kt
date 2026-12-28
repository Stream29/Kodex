package io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract

import kotlinx.io.files.Path

/**
 * One raw source contributing to AGENTS.md instructions.
 *
 * @property source Exact discovered logical source file, never prefixed with an environment name.
 * @property text Model-visible instruction text from this source.
 * @property environmentId Stable source environment ID, or `null` when omitted by legacy or unattributed callers.
 * @property environmentName Source environment display label resolved for display, or `null` when omitted or unavailable.
 * @property customRootIndex Post-merge 0-based global index into the ordered custom roots list (not a device-reported request-local index); `null` for built-in user roots, project files, and legacy unattributed instructions.
 * @throws IllegalArgumentException if [customRootIndex] is negative.
 */
public data class AgentsMdInstruction(
    public val source: Path,
    public val text: String,
    public val environmentId: String? = null,
    public val environmentName: String? = null,
    public val customRootIndex: Int? = null,
) {
    init {
        require(customRootIndex == null || customRootIndex >= 0) {
            "AgentsMdInstruction.customRootIndex must be non-negative when present."
        }
    }
}
