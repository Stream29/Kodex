package io.github.stream29.kodex.agentcontext.promptdsl

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val promptXmlTest by testSuite {
    test("escapes text and attribute values") {
        assertEquals(
            "<environment id=\"&quot;&lt;&gt;&amp;&apos;\">a &lt; b &amp; c &gt; d</environment>",
            promptXml {
                tag("environment", attributes = mapOf("id" to "\"<>&'")) {
                    text("a < b & c > d")
                }
            },
        )
    }
}
