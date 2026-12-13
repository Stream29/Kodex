package io.github.stream29.kodex.utils.logging

import io.github.oshai.kotlinlogging.KLogger

/**
 * Returns this logger with process-global context attached to every
 * event.
 */
public expect fun KLogger.global(): KLogger

/**
 * Returns a Tool-scoped logger, inheriting any context already
 * attached to this logger.
 */
public expect fun KLogger.tool(toolName: String, callId: String): KLogger
