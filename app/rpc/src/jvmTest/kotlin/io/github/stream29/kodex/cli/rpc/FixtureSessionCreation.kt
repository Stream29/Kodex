package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import kotlinx.io.files.Path

/** Routes older single-inventory frontend fixtures to their registered fake daemon. */
internal suspend fun GlobalRpc.createSession(cwd: String): AgentId =
    createSession(cwd, "test-daemon")

internal fun fixtureSpawnRequest(cwd: Path): SessionSpawnRequest =
    SessionSpawnRequest(launchDirectory = "", workingDirectory = cwd.toString(), environmentId = "test-daemon")
