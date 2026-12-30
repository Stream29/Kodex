package io.github.stream29.kodex.agentturn.contract

import org.kotlincrypto.hash.sha2.SHA256

public actual fun Boolean?.toResumeIntent(): ResumeIntent = when (this) {
    null -> ResumeIntent.Preserve
    true -> ResumeIntent.Resume
    false -> ResumeIntent.Park
}

public actual fun ResumeIntent.toResumeBooleanOrNull(): Boolean? = when (this) {
    ResumeIntent.Preserve -> null
    ResumeIntent.Resume -> true
    ResumeIntent.Park -> false
}

public actual fun TurnControl.Compact.resumeIntent(): ResumeIntent = resume.toResumeIntent()

public actual fun TurnControl.ReconfigureExecution.resumeIntent(): ResumeIntent = resume.toResumeIntent()

public actual fun TurnControl.Compact.compactIdentity(): String =
    SHA256().digest(canonicalIdentity().encodeToByteArray()).toHexString()
