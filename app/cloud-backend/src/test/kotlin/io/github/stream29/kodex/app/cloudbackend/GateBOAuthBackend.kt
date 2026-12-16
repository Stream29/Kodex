package io.github.stream29.kodex.app.cloudbackend

import com.github.ajalt.clikt.core.main as cliktMain
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.backend.http.businessProtocolVersion
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.util.concurrent.CountDownLatch

/** scripts/gateb supplies its own temporary cluster, synthetic identity and sandboxed relay. */
internal object GateBOAuthBackend {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.first().toInt()
        require(port in 1024..65535 && args[1] == "serve")
        buildCloudBackendCli(LoopbackServe("http://127.0.0.1:$port")).cliktMain(args.drop(1))
    }
}

private class LoopbackServe(private val origin: String) : ServeCommand() {
    override fun serve(serverConfig: CloudBackendServerConfig) {
        require(pgHost == "127.0.0.1" && pgUser == "gateb" && pgDatabase == "postgres" && pgRoUser == "gateb_ro")
        require(serverConfig.host == pgHost && serverConfig.publicBaseUrl == "http://$pgHost:${serverConfig.port}")
        val redisUri = URI(System.getenv("KODEX_REDIS_URI"))
        require(redisUri.port in 1024..65535 && redisUri.toString() == "redis://$pgHost:${redisUri.port}")
        val config = RedisConnectionConfig(uri = redisUri.toString(), password = System.getenv("KODEX_REDIS_PASSWORD"))
        val wakeups = "${serverConfig.turnKeyPrefix.trimEnd(':')}:wakeups"
        val shutdown = CompletableDeferred<Unit>()
        val drained = CountDownLatch(1)
        System.setProperty("io.ktor.server.engine.ShutdownHook", "false")
        val hook = Thread {
            shutdown.complete(Unit)
            drained.await()
        }
        Runtime.getRuntime().addShutdownHook(hook)
        try {
            openPostgresDatabase().use { database ->
                grantReadOnlySqlRole(database, "gateb_ro", enforceReadOnlyRole = false)
                SharedRedisClient.open(config).use { redis ->
                    RedisTurnStore(
                        client = redis, keyPrefix = serverConfig.turnKeyPrefix, wakeupStreamKey = wakeups,
                        leaseTtlMs = serverConfig.turnLeaseTtlMs, claimTtlMs = serverConfig.turnClaimTtlMs,
                    ).use { turns ->
                        RedisTurnWakeups(sharedClient = redis, streamKey = wakeups).use { source ->
                            val namespace = serverConfig.commandAdmissionNamespace
                            val bridge = CloudEnvironmentRuntimeBridge(
                                dispatcher = database.ioDispatcher, sharedRedis = redis, database = database,
                            )
                            runBlocking {
                                val tokens = PostgresDeviceTokenStore(database, onRevoked = authRevocationPublisher(redis, namespace))
                                withBackendServicesWithPersistence(
                                    settingsPersistence = PostgresUnifiedSettingsPersistence(database, redis, namespace),
                                    providerRepository = PostgresProviderRepository(database),
                                    createLoginClient = { FixtureLogin(origin) },
                                    createClient = { createCloudOpenAiClient(responsesWebSocketEnabled = false) },
                                    defaultChatGptBaseUrl = "$origin/oauth",
                                    defaultChatGptAccountBaseUrl = "$origin/account",
                                    turnStore = turns,
                                    checkAdmission = { check(!shutdown.isCompleted) },
                                    createPersistence = { owner, dependencies, admission ->
                                        createPostgresBackendPersistence(owner, database, dependencies, admission, environmentBridge = bridge)
                                    },
                                ) { services ->
                                    withCloudBackendServer(
                                        protocolVersion = businessProtocolVersion(CloudBackendBuildInfo.version),
                                        config = serverConfig, database = database, tokenStore = tokens,
                                        services = services, environmentBridge = bridge, sharedRedis = redis,
                                        checkRedisReady = { redis.ping() }, turnStore = turns,
                                        turnWakeupSource = source.asTurnWakeupSource(),
                                        drainSessionsOnShutdown = services::shutdownSessions,
                                    ) { shutdown.await() }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            drained.countDown()
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
    }
}
