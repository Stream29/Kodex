package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import java.security.SecureRandom
import java.sql.Connection
import java.util.Locale

private const val UserCodeAlphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
private const val PollIntervalSeconds = 5
private const val LifetimeSeconds = 300
private val DeviceCodeRandom = SecureRandom()
private val DeviceCodePattern = Regex("[A-Za-z0-9_-]{43}")

internal class CloudDeviceAuth(
    private val database: PostgresDatabase,
    private val tokens: PostgresDeviceTokenStore,
    private val maxActive: Int = 1024,
    private val maxActivePerSource: Int = 16,
) {
    class Started(val deviceCode: String, val userCode: String, val intervalSeconds: Int)

    sealed interface Poll {
        data object Pending : Poll
        data object Expired : Poll
        data object Denied : Poll
        data class SlowDown(val retryAfterSeconds: Int) : Poll
        class Claimed(val issued: IssuedDeviceToken) : Poll
    }

    suspend fun start(target: DeviceTokenTarget, source: String): Started? = database.suspendTransaction {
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
               VALUES (?, ?, ?, ?, 'PENDING', $PollIntervalSeconds,
                       statement_timestamp() + interval '$LifetimeSeconds seconds',
                       statement_timestamp() + interval '$PollIntervalSeconds seconds')
               ON CONFLICT DO NOTHING""",
        ).use { insert ->
            insert.setString(3, source)
            insert.setString(4, WireJson.encodeToString(target))
            var started: Started
            do {
                val code = CharArray(8) { UserCodeAlphabet[DeviceCodeRandom.nextInt(UserCodeAlphabet.length)] }
                started = Started(randomUrlSafeToken(32), groupUserCode(code.concatToString()), PollIntervalSeconds)
                insert.setString(1, sha256Hex(started.deviceCode))
                insert.setString(2, started.userCode)
            } while (insert.executeUpdate() == 0)
            started
        }
    }

    suspend fun pendingTarget(userCode: String): DeviceTokenTarget? = database.suspendTransaction {
        (connection.connection as Connection).prepareStatement(
            "SELECT target_json FROM cloud_device_auth WHERE user_code = ? AND status = 'PENDING' AND expires_at > now()",
        ).use {
            it.setString(1, userCode)
            it.executeQuery().use { rows -> if (rows.next()) WireJson.decodeFromString<DeviceTokenTarget>(rows.getString(1)) else null }
        }
    }

    suspend fun decide(userCode: String, approved: Boolean): Boolean = database.suspendTransaction {
        (connection.connection as Connection).prepareStatement(
            "UPDATE cloud_device_auth SET status = ? WHERE user_code = ? AND status = 'PENDING' AND expires_at > now()",
        ).use {
            it.setString(1, if (approved) "APPROVED" else "DENIED")
            it.setString(2, userCode)
            it.executeUpdate() == 1
        }
    }

    suspend fun poll(deviceCode: String): Poll {
        if (!DeviceCodePattern.matches(deviceCode)) return Poll.Expired
        val hash = sha256Hex(deviceCode)
        return database.suspendTransaction {
            val jdbc = connection.connection as Connection
            // Lock the prior cadence and decision together. Concurrent polls see the winner's new deadline or claim.
            val decision = jdbc.prepareStatement(
                """SELECT status, next_poll_at > now(), interval_seconds FROM cloud_device_auth
                   WHERE device_code_hash = ? AND status <> 'CLAIMED' AND expires_at > now() FOR UPDATE""",
            ).use {
                it.setString(1, hash)
                it.executeQuery().use { row ->
                    if (!row.next()) return@suspendTransaction Poll.Expired
                    val status = row.getString(1)
                    val early = row.getBoolean(2)
                    if (early || status == "PENDING") {
                        val interval = (row.getInt(3) + if (early) PollIntervalSeconds else 0).coerceAtMost(LifetimeSeconds)
                        jdbc.prepareStatement(
                            """UPDATE cloud_device_auth SET interval_seconds = ?, next_poll_at = now() + make_interval(secs => ?)
                               WHERE device_code_hash = ?""",
                        ).use { update ->
                            update.setInt(1, interval)
                            update.setInt(2, interval)
                            update.setString(3, hash)
                            update.executeUpdate()
                        }
                        return@suspendTransaction if (early) Poll.SlowDown(interval) else Poll.Pending
                    }
                    status
                }
            }
            if (decision == "DENIED") {
                jdbc.prepareStatement("DELETE FROM cloud_device_auth WHERE device_code_hash = ?").use {
                    it.setString(1, hash)
                    it.executeUpdate()
                }
                return@suspendTransaction Poll.Denied
            }
            val target = jdbc.prepareStatement(
                """UPDATE cloud_device_auth SET status = 'CLAIMED'
                   WHERE device_code_hash = ? AND status = 'APPROVED' AND expires_at > statement_timestamp()
                   RETURNING target_json""",
            ).use {
                it.setString(1, hash)
                it.executeQuery().use { row ->
                    if (!row.next()) return@suspendTransaction Poll.Expired
                    WireJson.decodeFromString<DeviceTokenTarget>(row.getString(1))
                }
            }
            Poll.Claimed(tokens.insertToken(this, target.label, target.role, target.environmentId))
        }
    }
}

internal fun canonicalDeviceUserCode(input: String): String? {
    if (input.length > 32) return null
    val formatted = input.trim().uppercase(Locale.ROOT)
    val code = if (formatted.length == 9 && formatted[4] == '-') {
        formatted.removeRange(4, 5)
    } else {
        formatted
    }
    if (code.length != 8 || !code.all { it in UserCodeAlphabet }) return null
    return groupUserCode(code)
}

private fun groupUserCode(code: String): String = "${code.substring(0, 4)}-${code.substring(4)}"
