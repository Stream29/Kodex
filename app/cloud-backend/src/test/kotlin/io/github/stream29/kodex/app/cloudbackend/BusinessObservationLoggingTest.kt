package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import org.slf4j.LoggerFactory
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val businessObservationLoggingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("End logs retain the concise format for fast Ok and gate transport diagnostics") {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val logger = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
        val capture = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(capture)
        try {
            logBusinessObservation(
                BusinessObservationEvent(
                    operation = "A10",
                    route = "/api/providers/catalogs",
                    requestId = "request-id",
                    stage = BusinessStage.End,
                    outcome = BusinessOutcome.Ok,
                    elapsedMs = 12,
                    status = 200,
                    code = null,
                    proto = "h2",
                    enc = "identity",
                    responseBytes = 2,
                    writeToMs = 0,
                    respondMs = 12,
                    writeFailure = "none",
                ),
            )
            val fast = capture.list.removeLast().formattedMessage
            assertTrue(fast.endsWith("stage=End outcome=Ok elapsedMs=12 status=200 code=null"))
            assertFalse(" proto=" in fast)

            for ((outcome, respondMs) in listOf(BusinessOutcome.Ok to 1_000L, BusinessOutcome.Error to null)) {
                logBusinessObservation(
                    BusinessObservationEvent(
                        operation = "A10",
                        route = "/api/providers/catalogs",
                        requestId = "request-id",
                        stage = BusinessStage.End,
                        outcome = outcome,
                        elapsedMs = respondMs ?: 12,
                        status = if (outcome == BusinessOutcome.Ok) 200 else 500,
                        code = if (outcome == BusinessOutcome.Ok) null else BusinessErrorCode.INTERNAL,
                        proto = "h2",
                        enc = "gzip",
                        responseBytes = 524_288,
                        writeToMs = 9,
                        respondMs = respondMs,
                        writeFailure = if (outcome == BusinessOutcome.Ok) "none" else "EofException",
                    ),
                )
                val diagnostic = capture.list.removeLast().formattedMessage
                assertTrue(" proto=h2" in diagnostic)
                assertTrue(" enc=gzip" in diagnostic)
                assertTrue(" responseBytes=524288" in diagnostic)
                assertTrue(" writeToMs=9" in diagnostic)
                val failure = if (outcome == BusinessOutcome.Ok) "none" else "EofException"
                assertTrue(diagnostic.endsWith(" respondMs=${respondMs ?: 0} writeFailure=$failure"))
                assertFalse("secret" in diagnostic || "token" in diagnostic || "body" in diagnostic)
            }
        } finally {
            logger.detachAppender(capture)
            capture.stop()
        }
    }
}
