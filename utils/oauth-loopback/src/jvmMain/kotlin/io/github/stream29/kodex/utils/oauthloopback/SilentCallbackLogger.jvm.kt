package io.github.stream29.kodex.utils.oauthloopback

import io.ktor.util.logging.Logger
import org.slf4j.helpers.NOPLogger

internal actual val SilentCallbackLogger: Logger = NOPLogger.NOP_LOGGER
