package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class CliAuthListOutput(
    @SerialName("active_credential_id")
    val activeCredentialId: String? = null,
    val credentials: List<CloudOpenAiCredentialSummary>,
)

@Serializable
internal data class CliAuthUseOutput(
    @SerialName("active_credential_id")
    val activeCredentialId: String? = null,
)

@Serializable
internal data class CliAuthDeleteOutput(
    @SerialName("credential_id")
    val credentialId: String,
    val deleted: Boolean,
)

@Serializable
internal data class CliAuthLoginOutput(
    val status: String,
    @SerialName("relogin_credential_id")
    val reloginCredentialId: String? = null,
)

internal suspend fun executeAuthList(rpc: GlobalBusiness, writeStdout: (String) -> Unit): Int {
    val activeId = rpc.getSettings().activeCredentialId
    val credentials = rpc.listOpenAiCredentials()
    writeStdout(
        CliToolJson.encodeToString(
            CliAuthListOutput.serializer(),
            CliAuthListOutput(activeCredentialId = activeId, credentials = credentials),
        ),
    )
    return 0
}

internal suspend fun awaitOAuthAttempt(
    rpc: GlobalBusiness,
    target: OAuthTarget,
    subjectLabel: String,
    unconfirmedHint: String,
    writeStderr: (String) -> Unit,
    onCommitted: (OAuthChallenge) -> Int,
): Int {
    val started = rpc.startOAuthAttempt(target)
    when (val challenge = started.challenge) {
        is OAuthChallenge.DeviceCode -> {
            writeStderr("Open ${challenge.verificationUrl} in your browser and enter code: ${challenge.userCode}")
        }
        is OAuthChallenge.BrowserRedirect -> {
            writeStderr("Open ${challenge.url} in your browser to complete sign-in.")
        }
    }

    var terminal: OAuthAttemptState.Terminal? = null
    try {
        terminal = rpc.observeOAuthAttempt(started.ref)
            .firstOrNull { it is OAuthAttemptState.Terminal } as? OAuthAttemptState.Terminal
        if (terminal == null) {
            terminal = rpc.getOAuthAttempt(started.ref) as? OAuthAttemptState.Terminal
        }
    } catch (cancelled: CancellationException) {
        if (terminal == null) {
            withContext(NonCancellable) {
                runCatching { rpc.releasePendingOAuthAttempt(started.ref) }
            }
        }
        throw cancelled
    }

    return when (val resolved = terminal) {
        OAuthAttemptState.Committed -> onCommitted(started.challenge)
        OAuthAttemptState.Cancelled -> {
            writeStderr("$subjectLabel was cancelled.")
            1
        }
        OAuthAttemptState.Expired -> {
            writeStderr("$subjectLabel expired before completion.")
            1
        }
        is OAuthAttemptState.Failed -> {
            writeStderr("$subjectLabel failed (${resolved.reason}).")
            1
        }
        OAuthAttemptState.OutcomeUnknown, null -> {
            writeStderr("$subjectLabel outcome could not be confirmed; $unconfirmedHint.")
            1
        }
    }
}

internal suspend fun executeAuthLogin(
    command: AuthLoginCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val target = command.reloginCredentialId?.let { OpenAiOAuthTarget.Relogin(it.trim()) }
        ?: OpenAiOAuthTarget.CreateNew(label = command.label?.trim())
    return awaitOAuthAttempt(
        rpc = rpc,
        target = OAuthTarget.OpenAi(target),
        subjectLabel = "OpenAI sign-in",
        unconfirmedHint = "check 'kodex auth list'",
        writeStderr = writeStderr,
    ) {
        writeStdout(
            CliToolJson.encodeToString(
                CliAuthLoginOutput.serializer(),
                CliAuthLoginOutput(
                    status = "committed",
                    reloginCredentialId = (target as? OpenAiOAuthTarget.Relogin)?.credentialId,
                ),
            ),
        )
        0
    }
}

internal suspend fun executeAuthUse(
    command: AuthUseCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val raw = command.target.trim()
    val nextCredentialId = if (raw.equals("none", ignoreCase = true)) null else raw
    if (nextCredentialId != null) {
        val exists = rpc.listOpenAiCredentials().any { it.id == nextCredentialId }
        if (!exists) {
            writeStderr("OpenAI credential '$nextCredentialId' was not found.")
            return 1
        }
    }
    var updated = false
    for (attempt in 1..4) {
        val current = rpc.getSettings()
        if (current.activeCredentialId == nextCredentialId) {
            updated = true
            break
        }
        if (rpc.compareAndSetSettings(current, current.copy(activeCredentialId = nextCredentialId))) {
            updated = true
            break
        }
    }
    if (!updated) {
        writeStderr("Failed to update active OpenAI credential due to concurrent settings changes.")
        return 1
    }
    writeStdout(
        CliToolJson.encodeToString(
            CliAuthUseOutput.serializer(),
            CliAuthUseOutput(activeCredentialId = nextCredentialId),
        ),
    )
    return 0
}

internal suspend fun executeAuthRename(
    command: AuthRenameCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
): Int {
    val updated = rpc.renameOpenAiCredential(command.credentialId.trim(), command.label.trim())
    writeStdout(CliToolJson.encodeToString(CloudOpenAiCredentialSummary.serializer(), updated))
    return 0
}

internal suspend fun executeAuthDelete(
    command: AuthDeleteCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
): Int {
    val id = command.credentialId.trim()
    rpc.removeAuthentication(id)
    writeStdout(
        CliToolJson.encodeToString(
            CliAuthDeleteOutput.serializer(),
            CliAuthDeleteOutput(credentialId = id, deleted = true),
        ),
    )
    return 0
}
