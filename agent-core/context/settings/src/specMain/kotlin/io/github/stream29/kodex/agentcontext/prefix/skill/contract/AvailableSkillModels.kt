package io.github.stream29.kodex.agentcontext.prefix.skill.contract

import kotlinx.io.files.Path

/** Scope controls catalog precedence without changing skill identity. */
public enum class SkillScope {
    Repo,
    User,
}

/**
 * Discovery authority for one skill.
 *
 * @property authorityId Host-defined filesystem authority identity.
 * @property scope Catalog precedence scope.
 * @property root Root under which the skill was discovered.
 */
public data class SkillSource(
    public val authorityId: String,
    public val scope: SkillScope,
    public val root: Path,
)

/**
 * Metadata for one skill exposed in the available-skills catalog.
 *
 * Path plus [source] is the stable identity. Names are intentionally not
 * unique because independent roots may provide same-named skills.
 *
 * @property name Canonical skill name.
 * @property description Human-readable skill description.
 * @property path Logical path to the skill's `SKILL.md` file, never prefixed with an environment name.
 * @property source Discovery scope and filesystem authority.
 * @property environmentId Stable source environment ID, or `null` when omitted by legacy or unattributed callers.
 * @property environmentName Source environment display label resolved for display, or `null` when omitted or unavailable.
 * @property customRootIndex Post-merge 0-based global index into the ordered custom roots list (not a device-reported request-local index); `null` for built-in user roots, repository skills, and legacy unattributed skills.
 * @throws IllegalArgumentException if [customRootIndex] is negative or attached to a non-[SkillScope.User] skill.
 */
public data class AvailableSkill(
    public val name: String,
    public val description: String,
    public val path: Path,
    public val source: SkillSource,
    public val environmentId: String? = null,
    public val environmentName: String? = null,
    public val customRootIndex: Int? = null,
) {
    init {
        require(customRootIndex == null || customRootIndex >= 0) {
            "AvailableSkill.customRootIndex must be non-negative when present."
        }
        require(customRootIndex == null || source.scope == SkillScope.User) {
            "Only user-scoped skills may carry customRootIndex."
        }
    }
}
