package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.CloudPasskeyRecord
import io.github.stream29.kodex.auth.PasskeyChallenge
import io.github.stream29.kodex.auth.PasskeyInfo
import io.github.stream29.kodex.auth.PasskeyStore
import io.github.stream29.kodex.auth.PasskeyUserIdentity
import io.github.stream29.kodex.identity.UserId
import java.sql.Connection
import kotlin.time.Clock
import kotlinx.serialization.SerializationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

public class PostgresPasskeyStore(private val database: PostgresDatabase, private val clock: Clock = Clock.System) : PasskeyStore {
    override fun get(id: String): CloudPasskeyRecord? = database.transaction {
        AuthPasskeys.selectAll().where { AuthPasskeys.credentialId eq id }
            .singleOrNull()?.let {
                CloudPasskeyRecord(
                    UserId(it[AuthPasskeys.userId]), it[AuthPasskeys.userHandle],
                    PasskeyInfo(
                        id, it[AuthPasskeys.label], it[AuthPasskeys.createdAt], it[AuthPasskeys.lastUsedAt],
                    ),
                    it[AuthPasskeys.publicKeyCose], it[AuthPasskeys.signCount],
                    WireJson.decodeFromString<List<String>>(it[AuthPasskeys.transportsJson]), it[AuthPasskeys.aaguid],
                )
            }
    }

    override fun list(userId: UserId): List<PasskeyInfo> = database.transaction {
        with(AuthPasskeys) {
            select(credentialId, label, createdAt, lastUsedAt)
                .where { AuthPasskeys.userId eq userId.value }
                .orderBy(createdAt to SortOrder.DESC)
                .map { PasskeyInfo(it[credentialId], it[label], it[createdAt], it[lastUsedAt]) }
        }
    }

    override fun delete(userId: UserId, id: String): Boolean = database.transaction {
        AuthPasskeys.deleteWhere { (credentialId eq id) and (AuthPasskeys.userId eq userId.value) } == 1
    }

    override fun userIdentity(transaction: AuthTransaction): PasskeyUserIdentity? = with(transaction.jdbc) {
        (connection.connection as Connection).prepareStatement(
            "SELECT username, display_name FROM users WHERE user_id = ? AND tenant_id = ? AND deleting_at IS NULL",
        ).use {
            it.setString(1, transaction.user.userId.value)
            it.setString(2, transaction.user.tenantId.value)
            it.executeQuery().use { row ->
                if (!row.next()) return@with null
                PasskeyUserIdentity(row.getString(1), row.getString(2))
            }
        }
    }

    override fun insert(
        transaction: AuthTransaction,
        id: String,
        label: String,
        cose: ByteArray,
        count: Long,
        transports: List<String>,
        aaguid: String?,
        userHandle: ByteArray,
    ): PasskeyInfo? = with(transaction.jdbc) {
        val now = clock.now()
        val inserted = AuthPasskeys.insertIgnore {
            it[userId] = transaction.user.userId.value
            it[AuthPasskeys.userHandle] = userHandle
            it[credentialId] = id
            it[AuthPasskeys.label] = label
            it[publicKeyCose] = cose
            it[signCount] = count
            it[transportsJson] = WireJson.encodeToString(transports)
            it[AuthPasskeys.aaguid] = aaguid
            it[createdAt] = now
        }.insertedCount
        if (inserted == 1) PasskeyInfo(id, label, now, null) else null
    }

    /** CAS covers concurrent assertions, deletion and same-ID re-registration. Zero is valid for synced passkeys. */
    override fun advanceCounter(transaction: AuthTransaction, previous: CloudPasskeyRecord, next: Long): Boolean = with(transaction.jdbc) {
        if ((previous.count != 0L || next != 0L) && next <= previous.count) return@with false
        AuthPasskeys.update({
            (AuthPasskeys.credentialId eq previous.info.id) and (AuthPasskeys.userId eq transaction.user.userId.value) and
                (AuthPasskeys.userHandle eq previous.userHandle) and (AuthPasskeys.signCount eq previous.count) and
                (AuthPasskeys.createdAt eq previous.info.createdAt)
        }) {
            it[signCount] = next
            it[lastUsedAt] = clock.now()
        } == 1
    }

    private fun purpose(owner: UserId?): String = if (owner == null) "LOGIN" else "REGISTER"

    override fun issueChallenge(
        tx: AuthTransaction?, id: String, challenge: PasskeyChallenge, ttlSeconds: Long, capacity: Int,
    ): String? {
        require(tx?.user?.userId == challenge.registration?.userId)
        fun JdbcTransaction.issue(): String? {
            exec("SELECT pg_advisory_xact_lock('cloud_passkey_challenges'::regclass::int, 0)")
            exec("DELETE FROM cloud_passkey_challenges WHERE expires_at <= statement_timestamp()")
            return (connection.connection as Connection).prepareStatement(
                """INSERT INTO cloud_passkey_challenges (challenge, purpose, payload_json, expires_at, user_id)
                   SELECT ?, ?, ?, statement_timestamp() + interval '${ttlSeconds} seconds', ?
                   WHERE (SELECT count(*) FROM cloud_passkey_challenges) < ?""",
            ).use {
                it.setString(1, id)
                it.setString(2, purpose(challenge.registration?.userId))
                it.setString(3, WireJson.encodeToString(challenge))
                it.setString(4, challenge.registration?.userId?.value)
                it.setInt(5, capacity)
                if (it.executeUpdate() == 1) id else null
            }
        }
        return if (tx == null) database.transaction { issue() } else tx.jdbc.issue()
    }

    override fun consumeChallenge(tx: AuthTransaction, id: String, owner: UserId?): PasskeyChallenge? = with(tx.jdbc) {
        (connection.connection as Connection).prepareStatement(
            """DELETE FROM cloud_passkey_challenges
               WHERE challenge = ? AND purpose = ? AND user_id IS NOT DISTINCT FROM ?
                 AND expires_at > statement_timestamp() RETURNING payload_json""",
        ).use {
            it.setString(1, id)
            it.setString(2, purpose(owner))
            it.setString(3, owner?.value)
            it.executeQuery().use { row ->
                if (!row.next()) return@with null
                try {
                    WireJson.decodeFromString<PasskeyChallenge>(row.getString(1))
                } catch (_: SerializationException) {
                    null // A registration challenge created before migration is not a current authorization.
                }
            }
        }
    }
}
