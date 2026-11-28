package io.github.stream29.kodex.utils.mq.rabbitmq

import io.github.stream29.kodex.utils.mq.MqBroker
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Default capacity of the bounded non-blocking outbound queue used by [MqBroker.tryPublish] and [MqBroker.replyTo]. */
public const val DefaultRabbitMqOutboundBufferCapacity: Int = 1024

/** TLS trust and hostname verification configuration for `amqps://` RabbitMQ connections. */
public data class RabbitMqTlsConfig(
    /** Optional path to a PEM-encoded CA certificate file (or bundle) trusted for server verification. */
    public val caCertPath: String? = null,
    /** Optional inline PEM-encoded CA certificate(s) trusted for server verification. */
    public val caCertPem: String? = null,
    /** Optional path to a PKCS12 or JKS truststore file. */
    public val trustStorePath: String? = null,
    /** Optional password for [trustStorePath]. Redacted from [toString]. */
    public val trustStorePassword: String? = null,
    /** Truststore format when [trustStorePath] is specified (for example `"PKCS12"` or `"JKS"`). */
    public val trustStoreType: String = "PKCS12",
    /** Whether to verify that the server TLS certificate matches the target hostname. */
    public val verifyHostname: Boolean = true,
) {
    override fun toString(): String =
        "RabbitMqTlsConfig(caCertPath=$caCertPath, hasCaCertPem=${caCertPem != null}, " +
            "trustStorePath=$trustStorePath, trustStorePassword=${if (trustStorePassword != null) "***" else "null"}, " +
            "trustStoreType=$trustStoreType, verifyHostname=$verifyHostname)"
}

/**
 * Configuration for connecting [RabbitMqBroker] to a RabbitMQ server over `amqp://` or `amqps://`.
 *
 * Provide either [uri] (for example `amqp://user:pass@host:5672/vhost` or `amqps://...`) or explicit
 * [host], [port], [virtualHost], [username], [password], and [useTls] fields. When [uri] is set, its
 * scheme, credentials, host, port, and virtual host take precedence while [tls] still configures the
 * TLS truststore and hostname verification whenever TLS is active.
 *
 * Secrets in [password] and [uri] are always redacted from [toString].
 */
public data class RabbitMqConfig(
    public val uri: String? = null,
    public val host: String = "localhost",
    public val port: Int = 5672,
    public val virtualHost: String = "/",
    public val username: String = "guest",
    public val password: String = "guest",
    public val useTls: Boolean = false,
    public val tls: RabbitMqTlsConfig? = null,
    public val outboundBufferCapacity: Int = DefaultRabbitMqOutboundBufferCapacity,
    public val networkRecoveryInterval: Duration = 500.milliseconds,
    public val connectionTimeout: Duration = 10.seconds,
    public val requestedHeartbeat: Duration = 10.seconds,
    public val durableExchanges: Boolean = true,
    public val durableQueues: Boolean = true,
) {
    init {
        require(outboundBufferCapacity > 0) {
            "outboundBufferCapacity must be positive, got $outboundBufferCapacity."
        }
        require(networkRecoveryInterval.isPositive()) {
            "networkRecoveryInterval must be positive, got $networkRecoveryInterval."
        }
        require(connectionTimeout.isPositive()) {
            "connectionTimeout must be positive, got $connectionTimeout."
        }
        require(!requestedHeartbeat.isNegative()) {
            "requestedHeartbeat must not be negative, got $requestedHeartbeat."
        }
        if (uri == null) {
            require(host.isNotBlank()) { "host must not be blank." }
            require(port in 1..65535) { "port must be in 1..65535, got $port." }
        } else {
            require(uri.startsWith("amqp://", ignoreCase = true) || uri.startsWith("amqps://", ignoreCase = true)) {
                "RabbitMQ URI must start with amqp:// or amqps://"
            }
        }
    }

    override fun toString(): String =
        "RabbitMqConfig(uri=${uri?.let { redactRabbitMqUri(it) }}, host=$host, port=$port, " +
            "virtualHost=$virtualHost, username=$username, password=***, useTls=$useTls, " +
            "tls=$tls, outboundBufferCapacity=$outboundBufferCapacity, " +
            "networkRecoveryInterval=$networkRecoveryInterval, connectionTimeout=$connectionTimeout, " +
            "requestedHeartbeat=$requestedHeartbeat, durableExchanges=$durableExchanges, " +
            "durableQueues=$durableQueues)"
}

/** A RabbitMQ-backed [MqBroker] managing an AMQP 0-9-1 connection and bounded outbound publisher. */
public interface RabbitMqBroker : MqBroker, AutoCloseable

/** Connects to RabbitMQ using [config] and returns a live [RabbitMqBroker]. */
public expect fun RabbitMqBroker(config: RabbitMqConfig): RabbitMqBroker

private fun redactRabbitMqUri(raw: String): String {
    val schemeEnd = raw.indexOf("://")
    if (schemeEnd < 0) return raw
    val authorityStart = schemeEnd + 3
    val atIdx = raw.indexOf('@', startIndex = authorityStart)
    val slashIdx = raw.indexOf('/', startIndex = authorityStart)
    if (atIdx < 0 || (slashIdx in 0..<atIdx)) return raw
    return raw.substring(0, authorityStart) + "***@" + raw.substring(atIdx + 1)
}
