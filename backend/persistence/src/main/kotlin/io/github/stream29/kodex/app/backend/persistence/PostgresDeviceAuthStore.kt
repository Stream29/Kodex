package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.DeviceAuthPoll
import io.github.stream29.kodex.auth.DeviceAuthRequest
import io.github.stream29.kodex.auth.DeviceAuthStarted
import io.github.stream29.kodex.auth.DeviceAuthStore
import io.github.stream29.kodex.auth.DeviceLifetimeSeconds
import io.github.stream29.kodex.auth.DevicePollIntervalSeconds
import io.github.stream29.kodex.auth.approvedOwner
import io.github.stream29.kodex.auth.nextDevicePollInterval
import io.github.stream29.kodex.auth.sha256Hex
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import java.sql.Connection
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption

private class ClaimExpired : Exception()
private data class DeviceApproval(val request: DeviceAuthRequest, val userId: UserId, val scope: ResourceScope)

private fun decodeRequest(json: String): DeviceAuthRequest {
    val value = WireJson.parseToJsonElement(json).jsonObject
    // Pending v21 requests contain the target itself, without registration metadata.
    return if ("target" in value) WireJson.decodeFromJsonElement(DeviceAuthRequest.serializer(), value)
    else DeviceAuthRequest(WireJson.decodeFromJsonElement(DeviceTokenTarget.serializer(), value))
}

public class PostgresDeviceAuthStore(
    private val database: PostgresDatabase,
    private val maxActive: Int = 1024,
    private val maxActivePerSource: Int = 16,
) : DeviceAuthStore {
    override suspend fun start(request: DeviceAuthRequest, source: String, generate: () -> DeviceAuthStarted): DeviceAuthStarted? = database.suspendTransaction {
        // Serialize only admission in this schema, so count + insert respect both limits across replicas.
        exec("SELECT pg_advisory_xact_lock('cloud_device_auth'::regclass::int, 0)")
        exec("DELETE FROM cloud_device_auth WHERE expires_at <= statement_timestamp() OR status = 'CLAIMED'")
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement("SELECT count(*), count(*) FILTER (WHERE source = ?) FROM cloud_device_auth").use {
            it.setString(1, source)
            it.executeQuery().use { rows ->
                check(rows.next())
                if (rows.getInt(1) >= maxActive || rows.getInt(2) >= maxActivePerSource) return@suspendTransaction null
            }
        }
        jdbc.prepareStatement(
            """INSERT INTO cloud_device_auth
                 (device_code_hash, user_code, source, target_json, status, interval_seconds, expires_at, next_poll_at)
               VALUES (?, ?, ?, ?, 'PENDING', $DevicePollIntervalSeconds,
                       statement_timestamp() + interval '$DeviceLifetimeSeconds seconds',
                       statement_timestamp() + interval '$DevicePollIntervalSeconds seconds')
               ON CONFLICT DO NOTHING""",
        ).use { insert ->
            insert.setString(3, source)
            insert.setString(4, WireJson.encodeToString(request))
            var started: DeviceAuthStarted
            do {
                started = generate()
                insert.setString(1, sha256Hex(started.deviceCode))
                insert.setString(2, started.userCode)
            } while (insert.executeUpdate() == 0)
            started
        }
    }

    override suspend fun pendingTarget(userCode: String): DeviceTokenTarget? = database.suspendTransaction {
        (connection.connection as Connection).prepareStatement(
            "SELECT target_json FROM cloud_device_auth WHERE user_code = ? AND status = 'PENDING' AND expires_at > now()",
        ).use {
            it.setString(1, userCode)
            it.executeQuery().use { rows -> if (rows.next()) decodeRequest(rows.getString(1)).target else null }
        }
    }

    override suspend fun decide(
        caller: UserContext, userCode: String, approved: Boolean, scope: ResourceScope?,
    ): Boolean = database.suspendTransaction {
        val current = lockCaller(caller)
        val jdbc = connection.connection as Connection
        val target = jdbc.prepareStatement(
            "SELECT target_json FROM cloud_device_auth WHERE user_code = ? AND status = 'PENDING' FOR UPDATE",
        ).use { stmt ->
            stmt.setString(1, userCode)
            stmt.executeQuery().use { rows ->
                if (!rows.next()) return@suspendTransaction false
                decodeRequest(rows.getString(1)).target
            }
        }
        if (approved && target.approvedOwner(current, scope) == null) return@suspendTransaction false
        jdbc.prepareStatement(
            """UPDATE cloud_device_auth SET status = ?, approved_user_id = ?, target_owner_kind = ?
               WHERE user_code = ? AND status = 'PENDING' AND expires_at > statement_timestamp()""",
        ).use {
            it.setString(1, if (approved) "APPROVED" else "DENIED")
            it.setString(2, if (approved) current.userId.value else null)
            it.setString(3, if (approved) (scope ?: ResourceScope.User).name.lowercase() else null)
            it.setString(4, userCode)
            it.executeUpdate() == 1
        }
    }

    override suspend fun poll(
        hash: String, claim: (AuthTransaction, DeviceAuthRequest, ResourceScope) -> IssuedDeviceToken?,
    ): DeviceAuthPoll = try {
        database.suspendTransaction {
            val jdbc = connection.connection as Connection
            // Lock the prior cadence and decision together. Concurrent polls see the winner's new deadline or claim.
            val decision = jdbc.prepareStatement(
                """SELECT status, next_poll_at > now(), interval_seconds, target_json, approved_user_id, target_owner_kind
                   FROM cloud_device_auth
                   WHERE device_code_hash = ? AND status <> 'CLAIMED' AND expires_at > now() FOR UPDATE""",
            ).use {
                it.setString(1, hash)
                it.executeQuery().use { row ->
                    if (!row.next()) return@suspendTransaction DeviceAuthPoll.Expired
                    val status = row.getString(1)
                    val early = row.getBoolean(2)
                    if (early || status == "PENDING") {
                        val interval = nextDevicePollInterval(row.getInt(3), early)
                        jdbc.prepareStatement(
                            """UPDATE cloud_device_auth SET interval_seconds = ?, next_poll_at = now() + make_interval(secs => ?)
                               WHERE device_code_hash = ?""",
                        ).use { update ->
                            update.setInt(1, interval)
                            update.setInt(2, interval)
                            update.setString(3, hash)
                            update.executeUpdate()
                        }
                        return@suspendTransaction if (early) DeviceAuthPoll.SlowDown(interval) else DeviceAuthPoll.Pending
                    }
                    val userId = row.getString(5)
                    val scope = when (row.getString(6)) {
                        "user" -> ResourceScope.User
                        "tenant" -> ResourceScope.Tenant
                        else -> null
                    }
                    if (status == "APPROVED" && userId != null && scope != null) {
                        DeviceApproval(decodeRequest(row.getString(4)), UserId(userId), scope)
                    } else null
                }
            }
            val issued = decision?.let { approval ->
                val user = activeUser(approval.userId, lock = ForUpdateOption.ForUpdate) ?: return@let null
                if (approval.request.target.approvedOwner(user, approval.scope) == null) return@let null
                claim(PostgresAuthTransaction(this, user), approval.request, approval.scope)
            }
            if (issued == null) {
                jdbc.prepareStatement("DELETE FROM cloud_device_auth WHERE device_code_hash = ?").use {
                    it.setString(1, hash)
                    it.executeUpdate()
                }
                return@suspendTransaction DeviceAuthPoll.Denied
            }
            // User or environment locks can outlast the approval. Roll back the token on late expiry.
            jdbc.prepareStatement(
                """UPDATE cloud_device_auth SET status = 'CLAIMED'
                   WHERE device_code_hash = ? AND status = 'APPROVED' AND expires_at > statement_timestamp()""",
            ).use {
                it.setString(1, hash)
                if (it.executeUpdate() != 1) throw ClaimExpired()
            }
            DeviceAuthPoll.Claimed(issued)
        }
    } catch (_: ClaimExpired) {
        DeviceAuthPoll.Expired
    }
}
