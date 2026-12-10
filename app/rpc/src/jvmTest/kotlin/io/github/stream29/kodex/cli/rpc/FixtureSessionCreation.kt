package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import kotlinx.io.files.Path

/** Routes older single-inventory frontend fixtures to their registered fake daemon. */
internal suspend fun GlobalRpc.spawnFixtureSession(cwd: String): AgentId =
    (spawnSession(SessionSpawnRequest(cwd = AgentCwd("test-daemon", cwd))) as SessionSpawnResult.Created).rootAgentId

internal fun fixtureSpawnRequest(cwd: Path): SessionSpawnRequest =
    SessionSpawnRequest(cwd = AgentCwd("test-daemon", cwd.toString()))
