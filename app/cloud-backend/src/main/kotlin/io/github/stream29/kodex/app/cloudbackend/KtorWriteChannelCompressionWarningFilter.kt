package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.filter.Filter
import ch.qos.logback.core.spi.FilterReply

internal class KtorWriteChannelCompressionWarningFilter : Filter<ILoggingEvent>() {
    override fun decide(event: ILoggingEvent): FilterReply =
        if (event.level == Level.WARN &&
            event.loggerName == "io.ktor.server.plugins.compression.Compression" &&
            event.formattedMessage.startsWith("Compressing a WriteChannelContent response for ")
        ) {
            FilterReply.DENY
        } else {
            FilterReply.NEUTRAL
        }
}
