package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val postgresTlsTest by testSuite {
    test("sslmode=verify-full succeeds with trusted CA and rejects wrong CA and untrusted system truststore") {
        val env = readPgTestEnv()
        val tlsPort = assertNotNull(env.tlsPort, "KODEX_TEST_PG_TLS_PORT must be set for TLS verification.")
        val caPath = assertNotNull(env.tlsCaPath, "KODEX_TEST_PG_TLS_CA must be set for TLS verification.")
        val wrongCaPath = assertNotNull(env.tlsWrongCaPath, "KODEX_TEST_PG_TLS_WRONG_CA must be set for TLS verification.")

        val validConfig = PostgresConfig(
            host = "localhost",
            port = tlsPort,
            database = env.database,
            sslMode = PostgresSslMode.VerifyFull,
            sslRootCert = caPath,
            channelBinding = PostgresChannelBinding.Prefer,
            appPool = PostgresPoolConfig(poolName = "tls-valid", maximumPoolSize = 2, minimumIdle = 0),
        )
        PostgresDatabase.open(validConfig, env.appCredentials).use { db ->
            val sslActive = db.transaction {
                exec("SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()") { rs ->
                    check(rs.next())
                    rs.getBoolean(1)
                } ?: false
            }
            assertTrue(sslActive, "Expected active TLS session under sslmode=verify-full.")
        }

        val wrongCaConfig = validConfig.copy(
            sslRootCert = wrongCaPath,
            appPool = PostgresPoolConfig(poolName = "tls-wrong-ca", maximumPoolSize = 1, minimumIdle = 0, connectionTimeoutMillis = 2000),
        )
        val wrongCaFailure = assertFailsWith<PostgresFailure> {
            PostgresDatabase.open(wrongCaConfig, env.appCredentials)
        }
        assertEquals(PostgresErrorKind.ConnectionException, wrongCaFailure.kind)
        assertFalse(env.appCredentials.password in (wrongCaFailure.message ?: ""))

        // System JVM truststore (sslRootCert = null -> sslrootcert=system) must reject the self-signed server certificate.
        val systemTrustConfig = validConfig.copy(
            sslRootCert = null,
            appPool = PostgresPoolConfig(poolName = "tls-system", maximumPoolSize = 1, minimumIdle = 0, connectionTimeoutMillis = 2000),
        )
        val untrustedFailure = assertFailsWith<PostgresFailure> {
            PostgresDatabase.open(systemTrustConfig, env.appCredentials)
        }
        assertEquals(PostgresErrorKind.ConnectionException, untrustedFailure.kind)
        assertFalse(env.appCredentials.password in (untrustedFailure.message ?: ""))
    }
}
