package io.github.stream29.kodex.agentturn.contract

public typealias ResumeIntent = io.github.stream29.kodex.agentstorage.contract.ResumeIntent

public expect fun Boolean?.toResumeIntent(): ResumeIntent

public expect fun ResumeIntent.toResumeBooleanOrNull(): Boolean?

public expect fun TurnControl.Compact.resumeIntent(): ResumeIntent

public expect fun TurnControl.ReconfigureExecution.resumeIntent(): ResumeIntent

/**
 * Returns the 64-character lowercase SHA-256 hex digest of UTF-8 encoded
 * [TurnControl.Compact.canonicalIdentity], matching [TurnControl.ReconfigureExecution.switchIdentity].
 */
public expect fun TurnControl.Compact.compactIdentity(): String
