package io.github.stream29.kodex.rpc.contract.http

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val acpCliBusinessAuthorizationTest by testSuite {
    test("ACP CLI admission is separate from Operator and built-in Agent CLI admission") {
        val caller = BusinessCaller.AcpCli
        val expectedAllowed = setOf("G29", "G30", "G35", "G36", "G51", "G52", "G75", "G76", "G79") +
            ((63..68) + (70..71)).map { "G$it" } +
            (1..16).filter { it != 3 }.map { "P${it.toString().padStart(2, '0')}" }
        val decisions = BusinessRoutes.all.associate { it.id to it.authorizationFor(caller) }
        assertEquals(expectedAllowed, decisions.filterValues { it == BusinessAuthorization.Allowed }.keys)
        assertEquals(
            setOf("G50", "G74", "G77", "G78", "P24", "P26", "P27", "P28"),
            decisions.filterValues { it == BusinessAuthorization.CheckBoundAcpSession }.keys,
        )
        assertTrue(BusinessRoutes.all.filter { it.policy == BusinessPolicy.OperatorOnly }.all {
            it.authorizationFor(caller) == BusinessAuthorization.Forbidden
        })
    }
}
