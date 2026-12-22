package io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract

/** Maximum cumulative UTF-8 byte budget for project-scoped `AGENTS.md` / `AGENTS.override.md` instructions. */
public const val ProjectInstructionMaxBytes: Int = 32 * 1024

/**
 * Immutable UTF-8 byte budget tracker shared between daemon context scanning and backend prefix resolution.
 *
 * Once [truncated] becomes `true`, [remainingBytes] is guaranteed to be `0` so later documents cannot
 * backfill behind the first code point that exceeded the budget.
 */
public data class ProjectInstructionBudget(
    public val remainingBytes: Int = ProjectInstructionMaxBytes,
    public val truncated: Boolean = false,
) {
    init {
        require(remainingBytes in 0..ProjectInstructionMaxBytes) {
            "remainingBytes must be in 0..$ProjectInstructionMaxBytes, was $remainingBytes"
        }
        require(!truncated || remainingBytes == 0) {
            "truncated budget must have 0 remainingBytes, was $remainingBytes"
        }
    }
}

/** Result of applying one project instruction document to a [ProjectInstructionBudget]. */
public data class ProjectInstructionBudgetStep(
    public val acceptedContent: String?,
    public val nextBudget: ProjectInstructionBudget,
    public val dropped: Boolean,
)

/**
 * Consumes [content] against this budget without pre-trimming non-blank text.
 *
 * Blank documents are ignored without deducting bytes or marking truncation. When [content] exceeds
 * [ProjectInstructionBudget.remainingBytes], returns at most the longest complete UTF-8 code-point
 * prefix that fits (or `null` if that prefix is empty or blank) and terminates the budget with
 * `remainingBytes = 0`, `truncated = true`, and `dropped = true`.
 */
public expect fun ProjectInstructionBudget.consumeProjectInstruction(content: String): ProjectInstructionBudgetStep
