package io.github.stream29.kodex.tool.requestuserinput

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val json = Json { explicitNulls = false }

val requestUserInputToolsTest by testSuite {
    test("new forms have nonblank distinct keys and lossless text fields") {
        val option = RequestUserInputQuestionOption("A", "")
        val q = RequestUserInputQuestion("id", " ", "?", options = listOf(option, option.copy(label = " A")))
        requireValidRequestUserInputArgs(
            RequestUserInputArgs(listOf(q, q.copy(id = " id"), q.copy(id = "\uFFFD", options = emptyList()))),
        )
        for (invalid in listOf(
            emptyList(), listOf(q, q), listOf(q.copy(id = " ")), listOf(q.copy(question = "\t")),
            listOf(q.copy(id = "i\u0000d")), listOf(q.copy(header = "\u0000")), listOf(q.copy(question = "?\u0000")),
            listOf(q.copy(options = listOf(option, option))),
            listOf(q.copy(options = listOf(option.copy(label = " ")))),
            listOf(q.copy(options = listOf(option.copy(label = "A\u0000")))),
            listOf(q.copy(options = listOf(option.copy(description = "\u0000")))),
        )) {
            assertFailsWith<InvalidAskUserException> { requireValidRequestUserInputArgs(RequestUserInputArgs(invalid)) }
        }
    }

    test("answers cover the distinct stored IDs and diagnostics omit submitted data") {
        val old = RequestUserInputQuestion("", "", "", isSecret = true, options = listOf(RequestUserInputQuestionOption(" ", "")))
        val form = RequestUserInputArgs(listOf(old, old, old.copy(id = "q")))
        val text = RequestUserInputAnswer(listOf("free text", "user_note:   ", "\uFFFD"))
        val valid = mapOf("q" to text, "" to text)
        requireValidRequestUserInputResponse(form, RequestUserInputResponse(valid))
        requireValidRequestUserInputResponse(RequestUserInputArgs(emptyList()), RequestUserInputResponse(emptyMap()))

        val secret = "answer-sentinel"
        fun rejected(answers: Map<String, RequestUserInputAnswer>): String {
            val failure = assertFailsWith<InvalidAskUserException> {
                requireValidRequestUserInputResponse(form, RequestUserInputResponse(answers))
            }
            return failure.message.orEmpty().also { assertFalse(secret in it) }
        }
        assertTrue("q" in rejected(valid - "q"))
        assertTrue("1 extra" in rejected(valid + ("$secret\u0000" to text)))
        rejected(valid + ("q" to RequestUserInputAnswer(emptyList())))
        for (invalid in listOf(" \t", "$secret\u0000")) {
            val diagnostic = rejected(valid + ("q" to RequestUserInputAnswer(listOf(secret, invalid, ""))))
            assertTrue("['q'].answers[1]" in diagnostic)
        }
    }

    test("arguments use the tool wire names and omit an absent timeout") {
        val arguments = RequestUserInputArgs(
            questions = listOf(
                RequestUserInputQuestion(
                    id = "build_scope",
                    header = "Scope",
                    question = "Which implementation scope should we use?",
                    options = listOf(
                        RequestUserInputQuestionOption(
                            label = "Narrow (Recommended)",
                            description = "Implement the smallest complete change.",
                        ),
                    ),
                ),
            ),
        )

        val encoded = json.parseToJsonElement(
            json.encodeToString(RequestUserInputArgs.serializer(), arguments),
        ).jsonObject

        assertEquals(arguments, json.decodeFromJsonElement(RequestUserInputArgs.serializer(), encoded))
        assertTrue("questions" in encoded)
        assertFalse("autoResolutionMs" in encoded)
        assertEquals(
            JsonPrimitive("build_scope"),
            encoded.getValue("questions").jsonArray.single().jsonObject["id"],
        )
    }

    test("response preserves the keyed answer shape") {
        assertEquals(
            """{"answers":{"scope":{"answers":["Narrow"]}}}""",
            json.encodeToString(
                RequestUserInputResponse.serializer(),
                RequestUserInputResponse(
                    answers = mapOf("scope" to RequestUserInputAnswer(listOf("Narrow"))),
                ),
            ),
        )
    }
}
