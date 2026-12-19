package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AdminAuthStatus
import io.github.stream29.kodex.auth.AdminPasswordRecord
import io.github.stream29.kodex.auth.AdminUserStore
import io.github.stream29.kodex.auth.AuthTransaction
import kotlin.time.Clock
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

internal class PostgresAuthTransaction(val transaction: JdbcTransaction) : AuthTransaction
internal val AuthTransaction.jdbc: JdbcTransaction get() = (this as PostgresAuthTransaction).transaction

public class PostgresAdminUserStore(
    private val database: PostgresDatabase,
    private val onRevoked: () -> Unit = {},
) : AdminUserStore {
    override fun status(): AdminAuthStatus = database.transaction {
        val username = CloudAdminUserTable.select(CloudAdminUserTable.username)
            .where { CloudAdminUserTable.id eq 1 }.singleOrNull()?.get(CloudAdminUserTable.username)
        AdminAuthStatus(username, username != null && !CloudWebAuthnCredentialsTable.selectAll().limit(1).empty())
    }

    override fun initialize(username: String, passwordHash: String): Boolean = database.transaction {
        val now = Clock.System.now()
        CloudAdminUserTable.insertIgnore {
            it[id] = 1
            it[CloudAdminUserTable.username] = username
            it[CloudAdminUserTable.passwordHash] = passwordHash
            it[passwordUpdatedAt] = now
            it[createdAt] = now
        }.insertedCount == 1
    }

    override fun read(): AdminPasswordRecord? = database.transaction { readAdmin() }

    override fun <T> issueIfUnchanged(previous: AdminPasswordRecord, issue: AuthTransaction.() -> T): T? =
        database.transaction {
            if (readAdmin(lock = true) != previous) null else issue.invoke(PostgresAuthTransaction(this))
        }

    override fun resetPassword(passwordHash: String, expected: AdminPasswordRecord?): Boolean = database.transaction {
        val admin = readAdmin(lock = true) ?: return@transaction false
        if (expected != null && admin != expected) return@transaction false
        CloudAdminUserTable.update({ CloudAdminUserTable.id eq 1 }) {
            it[CloudAdminUserTable.passwordHash] = passwordHash
            it[passwordUpdatedAt] = Clock.System.now()
        }
        CloudBrowserSessionsTable.deleteAll()
        true
    }.also { if (it) onRevoked() }

    override fun revokeBrowserSessions() {
        database.transaction { CloudBrowserSessionsTable.deleteAll() }
        onRevoked()
    }

    private fun readAdmin(lock: Boolean = false): AdminPasswordRecord? {
        val query = CloudAdminUserTable.selectAll().where { CloudAdminUserTable.id eq 1 }
        return (if (lock) query.forUpdate() else query).singleOrNull()?.let {
            AdminPasswordRecord(it[CloudAdminUserTable.username], it[CloudAdminUserTable.passwordHash])
        }
    }
}
