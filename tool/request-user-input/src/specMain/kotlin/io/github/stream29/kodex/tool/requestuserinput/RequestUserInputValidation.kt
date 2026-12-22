package io.github.stream29.kodex.tool.requestuserinput

/** A new form or first answer failed admission. Diagnostics never include submitted answer values. */
public class InvalidAskUserException(message: String) : IllegalArgumentException(message)

/**
 * Checks a new form, not a historical snapshot. Question IDs are unique within the form and
 * option labels within each question, compared verbatim. Absent or empty options allow free text.
 *
 * @throws InvalidAskUserException for an empty form, blank ID, question or label, duplicate ID
 * or label, or NUL in any form string. Headers and descriptions may be blank.
 */
public expect fun requireValidRequestUserInputArgs(args: RequestUserInputArgs): Unit

/**
 * Matches [response] against the distinct IDs in [questions] without revalidating a historical
 * form. Values may be free text regardless of the declared options or selection mode.
 *
 * Each question accepts either an explicit skip (`skipped == true` with empty `answers` and
 * `userNote == null`) or a non-empty `answers` list and/or non-null `userNote`. Every supplied
 * answer entry and note must be non-blank and free of NUL (`\u0000`).
 *
 * @throws InvalidAskUserException if the keys differ, a skipped answer includes entries or a note
 * (even empty string), an unskipped answer has neither entries nor a note, or any supplied entry
 * or note is blank or contains NUL.
 */
public expect fun requireValidRequestUserInputResponse(
    questions: RequestUserInputArgs,
    response: RequestUserInputResponse,
): Unit
