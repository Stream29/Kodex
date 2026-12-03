package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

@Serializable
internal data class PasskeyInfo(
    @SerialName("credential_id") val id: String,
    val label: String,
    @SerialName("created_at") val createdAt: Instant,
    @SerialName("last_used_at") val lastUsedAt: Instant?,
)

internal class CloudPasskeyRecord(
    val info: PasskeyInfo,
    val publicKeyCose: ByteArray,
    val count: Long,
    val transports: List<String>,
    val aaguid: String?,
)

internal class CloudPasskeyStore(private val database: PostgresDatabase, private val clock: Clock = Clock.System) {
    fun get(id: String): CloudPasskeyRecord? = database.transaction {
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

    fun list(): List<PasskeyInfo> = database.transaction {
        with(CloudWebAuthnCredentialsTable) {
            select(credentialId, label, createdAt, lastUsedAt)
                .orderBy(createdAt to SortOrder.DESC)
                .map { PasskeyInfo(it[credentialId], it[label], it[createdAt], it[lastUsedAt]) }
        }
    }

    fun delete(id: String): Boolean = database.transaction {
        CloudWebAuthnCredentialsTable.deleteWhere { credentialId eq id } == 1
    }

    fun insert(
        transaction: JdbcTransaction,
        id: String,
        label: String,
        cose: ByteArray,
        count: Long,
        transports: List<String>,
        aaguid: String?,
    ): PasskeyInfo? = with(transaction) {
        // Called with the single admin row locked; limits registration and creation-option size.
        if (CloudWebAuthnCredentialsTable.selectAll().limit(MaxPasskeys).count() >= MaxPasskeys) return@with null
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
    fun advanceCounter(transaction: JdbcTransaction, previous: CloudPasskeyRecord, next: Long): Boolean = with(transaction) {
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
}

internal const val MaxPasskeys = 32
