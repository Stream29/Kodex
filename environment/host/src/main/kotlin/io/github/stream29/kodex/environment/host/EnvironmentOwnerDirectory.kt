package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.Serializable

/** Keep generation first in the JSON object: lease takeover compares its exact decimal digits. */
@Serializable
public data class EnvironmentOwner(
    public val generation: ConnectionGeneration,
    public val replicaId: String,
    public val kodexHome: String,
)

/**
 * A lease is immediately routable. Claim only an empty lease, an exact replay or a higher
 * generation; renewal and release must match the entire owner.
 */
public interface EnvironmentOwnerDirectory {
    public val changes: String
    public fun takeover(id: EnvironmentId): String
    public suspend fun current(id: EnvironmentId): EnvironmentOwner?
    public suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner>
    public suspend fun signal(channel: String)
    public suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean
    public suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean
    public suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean
    public suspend fun <T> withSubscription(channel: String, capacity: Int, block: suspend (ReceiveChannel<*>) -> T): T
}
