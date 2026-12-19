package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.CloudPasskeyRecord
import io.github.stream29.kodex.auth.PasskeyChallenge
import io.github.stream29.kodex.auth.PasskeyInfo
import io.github.stream29.kodex.auth.PasskeyStore
import java.sql.Connection
import kotlin.time.Clock
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

public class PostgresPasskeyStore(private val database: PostgresDatabase, private val clock: Clock = Clock.System) : PasskeyStore {
    override fun get(id: String): CloudPasskeyRecord? = database.transaction {
        CloudWebAuthnCredentialsTable.selectAll().where { CloudWebAuthnCredentialsTable.credentialId eq id }
            .singleOrNull()?.let {
                CloudPasskeyRecord(
                    PasskeyInfo(
                        id, it[CloudWebAuthnCredentialsTable.label], it[CloudWebAuthnCredentialsTable.createdAt],
                        it[CloudWebAuthnCredentialsTable.lastUsedAt],
                    ),
                    it[CloudWebAuthnCredentialsTable.publicKeyCose], it[CloudWebAuthnCredentialsTable.signCount],
                    WireJson.decodeFromString<List<String>>(it[CloudWebAuthnCredentialsTable.transportsJson]),
                    it[CloudWebAuthnCredentialsTable.aaguid],
                )
            }
    }

    override fun credentialIds(): List<String> = database.transaction {
        with(CloudWebAuthnCredentialsTable) { select(credentialId).map { it[credentialId] } }
    }

    override fun list(): List<PasskeyInfo> = database.transaction {
        with(CloudWebAuthnCredentialsTable) {
            select(credentialId, label, createdAt, lastUsedAt)
                .orderBy(createdAt to SortOrder.DESC)
                .map { PasskeyInfo(it[credentialId], it[label], it[createdAt], it[lastUsedAt]) }
        }
    }

    override fun delete(id: String): Boolean = database.transaction {
        CloudWebAuthnCredentialsTable.deleteWhere { credentialId eq id } == 1
    }

    override fun insert(
        transaction: AuthTransaction,
        id: String,
        label: String,
        cose: ByteArray,
        count: Long,
        transports: List<String>,
        aaguid: String?,
    ): PasskeyInfo? = with(transaction.jdbc) {
        val now = clock.now()
        val inserted = CloudWebAuthnCredentialsTable.insertIgnore {
            it[credentialId] = id
            it[CloudWebAuthnCredentialsTable.label] = label
            it[publicKeyCose] = cose
            it[signCount] = count
            it[transportsJson] = WireJson.encodeToString(transports)
            it[CloudWebAuthnCredentialsTable.aaguid] = aaguid
            it[createdAt] = now
        }.insertedCount
        if (inserted == 1) PasskeyInfo(id, label, now, null) else null
    }

    /** CAS covers concurrent assertions, deletion and same-ID re-registration. Zero is valid for synced passkeys. */
    override fun advanceCounter(transaction: AuthTransaction, previous: CloudPasskeyRecord, next: Long): Boolean = with(transaction.jdbc) {
        if ((previous.count != 0L || next != 0L) && next <= previous.count) return@with false
        CloudWebAuthnCredentialsTable.update({
            (CloudWebAuthnCredentialsTable.credentialId eq previous.info.id) and
                (CloudWebAuthnCredentialsTable.signCount eq previous.count) and
                (CloudWebAuthnCredentialsTable.createdAt eq previous.info.createdAt)
        }) {
            it[signCount] = next
            it[lastUsedAt] = clock.now()
        } == 1
    }

    private fun purpose(owner: String?): String = if (owner == null) "LOGIN" else "REGISTER"

    override fun issueChallenge(
        tx: AuthTransaction, id: String, challenge: PasskeyChallenge, ttlSeconds: Long, capacity: Int,
    ): String? = with(tx.jdbc) {
        exec("DELETE FROM cloud_passkey_challenges WHERE expires_at <= statement_timestamp()")
        (connection.connection as Connection).prepareStatement(
            """INSERT INTO cloud_passkey_challenges (challenge, purpose, payload_json, expires_at)
               SELECT ?, ?, ?, statement_timestamp() + interval '${ttlSeconds} seconds'
               WHERE (SELECT count(*) FROM cloud_passkey_challenges) < ?""",
        ).use {
            it.setString(1, id)
            it.setString(2, purpose(challenge.registration?.owner))
            it.setString(3, WireJson.encodeToString(challenge))
            it.setInt(4, capacity)
            if (it.executeUpdate() == 1) id else null
        }
    }

    override fun consumeChallenge(tx: AuthTransaction, id: String, owner: String?): PasskeyChallenge? = with(tx.jdbc) {
        (connection.connection as Connection).prepareStatement(
            """DELETE FROM cloud_passkey_challenges
               WHERE challenge = ? AND purpose = ? AND expires_at > statement_timestamp() RETURNING payload_json""",
        ).use {
            it.setString(1, id)
            it.setString(2, purpose(owner))
            it.executeQuery().use { row ->
                if (!row.next()) return@with null
                WireJson.decodeFromString<PasskeyChallenge>(row.getString(1))
            }
        }
    }
}
