package io.github.stream29.kodex.scheduler.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val cronExpressionSyntaxTest by testSuite {
    test("recognizes five fields, names, lists, ranges and steps without consulting a clock or zone") {
        for (valid in listOf(
            "  15,30,45 8-18/2 * JAN,MAR-DEC MON-FRI  ",
            "*/15\t2/3 1-31/2 * 0,7",
            "0 0 31 FEB *", // Valid syntax; date search owns feasibility.
            "0 0 */2 * Mon",
            "0 0 29 2 *",
        )) {
            assertEquals(valid, CronExpression(valid).value)
        }
    }

    test("rejects malformed fields and numbers at parse time") {
        for (invalid in listOf(
            "",
            "* * * *",
            "0 * * * * *",
            "60 * * * *",
            "* 24 * * *",
            "* * 0 * *",
            "* * 32 * *",
            "* * * 13 *",
            "* * * * 8",
            "* * * * FRI-MON",
            "*/0 * * * *",
            "*/bad * * * *",
            "1//2 * * * *",
            "1, * * * *",
            "10-5 * * * *",
            "1/2147483648 * * * *",
        )) {
            assertFailsWith<IllegalArgumentException>(invalid) { CronExpression(invalid) }
        }
    }
}
