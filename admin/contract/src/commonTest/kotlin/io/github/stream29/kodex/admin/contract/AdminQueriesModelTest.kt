package io.github.stream29.kodex.admin.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val adminQueriesModelTest by testSuite {
    val zeroUuid = "00000000-0000-0000-0000-000000000000"
    val validUuidA = "00000000-0000-4000-8000-000000000001"
    val validUuidB = "01234567-89ab-cdef-0123-456789abcdef"
    val maxUuid = "ffffffff-ffff-ffff-ffff-ffffffffffff"
    val invalidUuids = listOf(
        "00000000-0000-4000-8000-00000000000A",
        " $validUuidA",
        "$validUuidA ",
        "$validUuidA\n",
        "\u00a0$validUuidA",
        "00000000000040008000000000000001",
        "00000000-0000-4000-8000-00000000000",
        "00000000-0000-4000-8000-0000000000001",
        "00000000-0000-4000-8000-00000000000g",
        "id-1",
    )
    val pureWhitespaceValues = listOf(" ", "   ", "\t", "\n", "\r\n", "\u00a0", "\u3000")
    val nulValues = listOf("\u0000", "a\u0000b", "\u0000x", "x\u0000", " \u0000 ")
    val invalidBooleans = listOf("TRUE", "True", "FALSE", "False", "1", "0", "yes", "no", " true", "true ", "false\n")
    val unknownNoiseParams: Map<String, List<String>> = mapOf(
        "unknown" to listOf("x", "y"),
        "blankExtra" to listOf("   "),
        "nulExtra" to listOf("\u0000"),
        "LIMIT" to listOf("invalid"),
        "Offset" to listOf("-1"),
        "TenantId" to listOf("not-a-uuid"),
    )

    // 2026-12-28T00:00:00Z = 1_798_416_000 epoch seconds.
    val baseInstant = Instant.fromEpochSeconds(1_798_416_000L)
    val baseInstantPlusOneNano = Instant.fromEpochSeconds(1_798_416_000L, 1)
    val baseInstantPlusOneSec = Instant.fromEpochSeconds(1_798_416_001L)
    val baseInstantPlusHour = Instant.fromEpochSeconds(1_798_419_600L)

    fun <T> expectSuccess(result: AdminQueryParseResult<T>, context: String = ""): T = when (result) {
        is AdminQueryParseResult.Success -> result.value
        is AdminQueryParseResult.Failure ->
            throw AssertionError("Expected Success ($context), got Failure(parameter=${result.parameter}, message=${result.message})")
    }

    fun <T> expectFailure(result: AdminQueryParseResult<T>, expectedParameter: String, context: String = "") {
        when (result) {
            is AdminQueryParseResult.Success ->
                throw AssertionError("Expected Failure($expectedParameter) ($context), got Success(${result.value})")
            is AdminQueryParseResult.Failure ->
                assertEquals(expectedParameter, result.parameter, context)
        }
    }

    fun List<Pair<String, String>>.toUniqueQueryMap(context: String): Map<String, List<String>> {
        val keys = map { it.first }
        assertEquals(keys.toSet().size, keys.size, "Duplicate encoded query key ($context): $keys")
        return groupBy({ it.first }, { it.second })
    }

    fun <E : Enum<E>> assertEnumWireModel(
        label: String,
        entries: List<E>,
        expectedWire: Map<E, String>,
        wireOf: (E) -> String,
        parse: (String) -> E?,
        extraInvalid: List<String> = emptyList(),
    ) {
        assertEquals(entries.toSet(), expectedWire.keys, "$label keys must cover all enum entries")
        assertEquals(expectedWire.size, expectedWire.values.toSet().size, "$label wire names must be unique")
        for (entry in entries) {
            val expected = expectedWire.getValue(entry)
            assertEquals(expected, wireOf(entry), "$label wireName for $entry")
            assertEquals(entry, parse(expected), "$label canonical parse for $entry")
            assertEquals(entry, parse(expected.lowercase()), "$label lowercase parse for $entry")
            assertEquals(entry, parse(expected.uppercase()), "$label uppercase parse for $entry")
            val mixed = expected.mapIndexed { index, ch ->
                if (index % 2 == 0) ch.uppercaseChar() else ch.lowercaseChar()
            }.joinToString("")
            assertEquals(entry, parse(mixed), "$label mixed-case parse for $entry")
            for (bad in listOf(" $expected", "$expected ", "$expected\n", "\u00a0$expected", "$expected\u0000", "\u0000$expected")) {
                assertNull(parse(bad), "$label must reject padded/NUL '$bad'")
            }
        }
        for (bad in listOf("", " ", "\t", "\u0000", "__unknown__") + extraInvalid) {
            assertNull(parse(bad), "$label must reject '$bad'")
        }
    }

    fun <T> assertCommonParamRejections(
        parser: (Map<String, List<String>>) -> AdminQueryParseResult<T>,
        validParams: Map<String, List<String>>,
        label: String,
    ) {
        for ((key, validValues) in validParams) {
            val validValue = validValues.single()
            for (ws in pureWhitespaceValues) {
                expectFailure(parser(mapOf(key to listOf(ws))), key, "$label $key pure whitespace")
            }
            for (nul in nulValues) {
                expectFailure(parser(mapOf(key to listOf(nul))), key, "$label $key NUL")
            }
            for (dup in listOf(
                listOf(validValue, validValue),
                listOf("", ""),
                listOf("", validValue),
                listOf(validValue, ""),
                listOf(" ", " "),
            )) {
                expectFailure(parser(mapOf(key to dup)), key, "$label $key duplicate $dup")
            }
        }
    }

    fun <T> assertAbsentAndEmptyEquivalent(
        parser: (Map<String, List<String>>) -> AdminQueryParseResult<T>,
        knownKeys: Set<String>,
        expectedDefault: T,
        label: String,
    ) {
        assertEquals(expectedDefault, expectSuccess(parser(emptyMap()), "$label absent"), "$label absent")
        assertEquals(
            expectedDefault,
            expectSuccess(parser(unknownNoiseParams), "$label unknown ignored"),
            "$label unknown ignored",
        )
        assertEquals(
            expectedDefault,
            expectSuccess(parser(knownKeys.associateWith { emptyList<String>() }), "$label empty lists"),
            "$label empty lists",
        )
        assertEquals(
            expectedDefault,
            expectSuccess(parser(knownKeys.associateWith { listOf("") }), "$label explicit empty"),
            "$label explicit empty",
        )
        assertEquals(
            expectedDefault,
            expectSuccess(parser(knownKeys.associateWith { listOf("") } + unknownNoiseParams), "$label empty + unknown"),
            "$label empty + unknown",
        )
    }

    fun specLastOffset(total: Long, limit: Int): Long {
        require(total >= 0L && limit > 0)
        return if (total == 0L) 0L else ((total - 1L) / limit.toLong()) * limit.toLong()
    }

    fun specProjectPage(total: Long, limit: Int, offset: Int, itemCount: Int): AdminPageProjection? {
        if (total < 0L || limit <= 0 || offset < 0 || itemCount < 0) return null
        if (itemCount > limit) return null
        if (total == 0L && itemCount > 0) return null
        val o = offset.toLong()
        val c = itemCount.toLong()
        val l = limit.toLong()
        if (o < total && itemCount == 0) return null
        if (itemCount > 0 && o + c > total) return null
        if (total == 0L) return AdminPageProjection.Empty(offset = offset)
        if (o >= total) {
            return AdminPageProjection.OutOfRange(
                total = total,
                limit = limit,
                offset = offset,
                lastOffset = specLastOffset(total, limit),
            )
        }
        val prev = if (offset > 0) maxOf(o - l, 0L).toInt() else null
        val nextLong = o + l
        val next = if (nextLong < total && nextLong <= Int.MAX_VALUE.toLong()) nextLong.toInt() else null
        return AdminPageProjection.Items(
            total = total,
            limit = limit,
            offset = offset,
            rangeStart = o + 1L,
            rangeEnd = o + c,
            previousOffset = prev,
            nextOffset = next,
        )
    }

    fun specStrictValid(requested: AdminPageRequest, page: AdminPage<*>): Boolean {
        if (specProjectPage(page.total, page.limit, page.offset, page.items.size) == null) return false
        if (page.limit != requested.limit || page.offset != requested.offset) return false
        val expectedCount = minOf(requested.limit.toLong(), maxOf(page.total - requested.offset.toLong(), 0L))
        return page.items.size.toLong() == expectedCount
    }

    test("enum wire names form bijections with strict case-insensitive parsing") {
        assertEnumWireModel(
            label = "TenantRole",
            entries = TenantRole.entries,
            expectedWire = mapOf(
                TenantRole.Owner to "owner",
                TenantRole.Admin to "admin",
                TenantRole.Member to "member",
            ),
            wireOf = TenantRole::wireName,
            parse = ::parseTenantRoleOrNull,
            extraInvalid = listOf("superadmin", "owner_role"),
        )
        assertEnumWireModel(
            label = "AdminUserStatus",
            entries = AdminUserStatus.entries,
            expectedWire = mapOf(
                AdminUserStatus.Active to "active",
                AdminUserStatus.Deleting to "deleting",
            ),
            wireOf = AdminUserStatus::wireName,
            parse = ::parseAdminUserStatusOrNull,
            extraInvalid = listOf("deleted", "disabled"),
        )
        assertEnumWireModel(
            label = "TokenRole",
            entries = TokenRole.entries,
            expectedWire = mapOf(
                TokenRole.FrontendClient to "FrontendClient",
                TokenRole.EnvironmentAgent to "EnvironmentAgent",
                TokenRole.AgentCli to "AgentCli",
            ),
            wireOf = TokenRole::wireName,
            parse = ::parseTokenRoleOrNull,
            extraInvalid = listOf("frontend_client", "environment_agent", "agent_cli"),
        )
        assertEnumWireModel(
            label = "AdminAuditTargetType",
            entries = AdminAuditTargetType.entries,
            expectedWire = mapOf(
                AdminAuditTargetType.Tenant to "tenant",
                AdminAuditTargetType.User to "user",
                AdminAuditTargetType.Invitation to "invitation",
                AdminAuditTargetType.Environment to "environment",
                AdminAuditTargetType.DeviceToken to "device_token",
                AdminAuditTargetType.BrowserSession to "browser_session",
                AdminAuditTargetType.Policy to "policy",
                AdminAuditTargetType.AdminSession to "admin_session",
            ),
            wireOf = AdminAuditTargetType::wireName,
            parse = ::parseAdminAuditTargetTypeOrNull,
            extraInvalid = listOf("device-token", "browser-session", "admin-session"),
        )
        assertEnumWireModel(
            label = "AdminAuditOutcome",
            entries = AdminAuditOutcome.entries,
            expectedWire = mapOf(
                AdminAuditOutcome.Succeeded to "succeeded",
                AdminAuditOutcome.Accepted to "accepted",
                AdminAuditOutcome.Rejected to "rejected",
                AdminAuditOutcome.Failed to "failed",
            ),
            wireOf = AdminAuditOutcome::wireName,
            parse = ::parseAdminAuditOutcomeOrNull,
            extraInvalid = listOf("success", "error", "ok"),
        )
    }

    test("instant parser enforces ISO-8601 offsets without trimming or NUL") {
        assertEquals(Instant.fromEpochSeconds(0), parseAdminInstantOrNull("1970-01-01T00:00:00Z"))
        assertEquals(baseInstant, parseAdminInstantOrNull("2026-12-28T00:00:00Z"))
        assertEquals(baseInstant, parseAdminInstantOrNull("2026-12-28T08:00:00+08:00"))
        assertEquals(baseInstant, parseAdminInstantOrNull("2026-12-27T19:00:00-05:00"))
        assertEquals(
            Instant.fromEpochSeconds(1_798_416_000L, 123_456_789),
            parseAdminInstantOrNull("2026-12-28T00:00:00.123456789Z"),
        )
        assertEquals(baseInstantPlusOneNano, parseAdminInstantOrNull("2026-12-28T00:00:00.000000001Z"))

        for (bad in listOf(
            "",
            " ",
            "\t\n",
            "\u0000",
            "2026-12-28T00:00:00Z\u0000",
            "\u00002026-12-28T00:00:00Z",
            " 2026-12-28T00:00:00Z",
            "2026-12-28T00:00:00Z ",
            "2026-12-28T00:00:00Z\n",
            "\u00a02026-12-28T00:00:00Z",
            "2026-12-28",
            "2026-12-28T00:00:00",
            "2026-13-01T00:00:00Z",
            "2026-02-30T00:00:00Z",
            "not-an-instant",
        )) {
            assertNull(parseAdminInstantOrNull(bad), "instant must reject '$bad'")
        }
    }

    test("page request domain and parser enforce defaults, ASCII digits, duplicates, and Int bounds") {
        assertEquals(AdminPageRequest(limit = 50, offset = 0), AdminPageRequest())
        for ((limit, offset) in listOf(1 to 0, 50 to 0, 200 to 0, 1 to Int.MAX_VALUE, 200 to Int.MAX_VALUE)) {
            val req = AdminPageRequest(limit = limit, offset = offset)
            assertEquals(limit, req.limit)
            assertEquals(offset, req.offset)
        }
        for (badLimit in listOf(Int.MIN_VALUE, -1, 0, 201, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException>("limit=$badLimit") {
                AdminPageRequest(limit = badLimit, offset = 0)
            }
        }
        for (badOffset in listOf(Int.MIN_VALUE, -1)) {
            assertFailsWith<IllegalArgumentException>("offset=$badOffset") {
                AdminPageRequest(limit = 50, offset = badOffset)
            }
        }

        assertAbsentAndEmptyEquivalent(
            parser = ::parseAdminPageRequest,
            knownKeys = setOf("limit", "offset"),
            expectedDefault = AdminPageRequest(limit = 50, offset = 0),
            label = "page",
        )
        assertEquals(
            AdminPageRequest(limit = 50, offset = 10),
            expectSuccess(parseAdminPageRequest(mapOf("limit" to listOf(""), "offset" to listOf("10")))),
        )
        assertEquals(
            AdminPageRequest(limit = 25, offset = 0),
            expectSuccess(parseAdminPageRequest(mapOf("limit" to listOf("25"), "offset" to listOf("")))),
        )
        assertEquals(
            AdminPageRequest(limit = 1, offset = 0),
            expectSuccess(parseAdminPageRequest(mapOf("limit" to listOf("001"), "offset" to listOf("000")))),
        )
        assertEquals(
            AdminPageRequest(limit = 200, offset = Int.MAX_VALUE),
            expectSuccess(parseAdminPageRequest(mapOf("limit" to listOf("200"), "offset" to listOf(Int.MAX_VALUE.toString())))),
        )
        assertEquals(
            AdminPageRequest(limit = 50, offset = 201),
            expectSuccess(parseAdminPageRequest(mapOf("offset" to listOf("201")))),
        )

        assertCommonParamRejections(
            parser = ::parseAdminPageRequest,
            validParams = mapOf("limit" to listOf("10"), "offset" to listOf("0")),
            label = "page",
        )
        for (badLimit in listOf("0", "201", "-1", "+1", "1.0", " 1", "1 ", "1a", "2147483648", "99999999999999999999", "\u0661", "\uff11")) {
            expectFailure(parseAdminPageRequest(mapOf("limit" to listOf(badLimit))), "limit", "limit=$badLimit")
        }
        for (badOffset in listOf("-1", "+0", "+1", "0.0", " 0", "0 ", "0a", "2147483648", "99999999999999999999", "\u0660", "\uff10")) {
            expectFailure(parseAdminPageRequest(mapOf("offset" to listOf(badOffset))), "offset", "offset=$badOffset")
        }
        // Duplicate known keys are rejected before invalid sibling values.
        expectFailure(
            parseAdminPageRequest(mapOf("limit" to listOf("10", "20"), "offset" to listOf("bad"))),
            "limit",
            "duplicate limit takes precedence",
        )
        expectFailure(
            parseAdminPageRequest(mapOf("limit" to listOf("10"), "offset" to listOf("0", "1"))),
            "offset",
            "duplicate offset",
        )
    }

    test("tenant query model enforces defaults, whitespace/NUL/duplicate rejections, and canonical round-trip") {
        val defaultQuery = AdminPageQuery(AdminTenantFilter(query = null, includeDeleting = true), AdminPageRequest(50, 0))
        assertAbsentAndEmptyEquivalent(
            parser = ::parseAdminTenantQuery,
            knownKeys = setOf("q", "includeDeleting", "limit", "offset"),
            expectedDefault = defaultQuery,
            label = "tenants",
        )
        assertCommonParamRejections(
            parser = ::parseAdminTenantQuery,
            validParams = mapOf(
                "q" to listOf("k"),
                "includeDeleting" to listOf("false"),
                "limit" to listOf("10"),
                "offset" to listOf("20"),
            ),
            label = "tenants",
        )
        for (badBool in invalidBooleans) {
            expectFailure(parseAdminTenantQuery(mapOf("includeDeleting" to listOf(badBool))), "includeDeleting", badBool)
        }
        val parsed = expectSuccess(
            parseAdminTenantQuery(
                mapOf(
                    "q" to listOf("  a b  "),
                    "includeDeleting" to listOf("false"),
                    "limit" to listOf("10"),
                    "offset" to listOf("20"),
                ) + unknownNoiseParams,
            ),
        )
        assertEquals(
            AdminPageQuery(AdminTenantFilter(query = "a b", includeDeleting = false), AdminPageRequest(10, 20)),
            parsed,
        )
        val encoded = encodeAdminTenantQuery(
            AdminPageQuery(AdminTenantFilter(query = "  a b  ", includeDeleting = false), AdminPageRequest(10, 20)),
        ).toUniqueQueryMap("tenants")
        assertEquals(
            mapOf("q" to listOf("a b"), "includeDeleting" to listOf("false"), "limit" to listOf("10"), "offset" to listOf("20")),
            encoded,
        )
        assertEquals(parsed, expectSuccess(parseAdminTenantQuery(encoded)))

        for (blank in listOf(null, "", "   ", "\t")) {
            val blankEncoded = encodeAdminTenantQuery(
                AdminPageQuery(AdminTenantFilter(query = blank, includeDeleting = true), AdminPageRequest(50, 0)),
            ).toUniqueQueryMap("tenants blank")
            assertEquals(
                mapOf("includeDeleting" to listOf("true"), "limit" to listOf("50"), "offset" to listOf("0")),
                blankEncoded,
            )
            assertEquals(defaultQuery, expectSuccess(parseAdminTenantQuery(blankEncoded)))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAdminTenantQuery(AdminPageQuery(AdminTenantFilter(query = "a\u0000b")))
        }
    }

    test("user query model enforces UUID/enum/text boundaries and canonical round-trip") {
        val defaultQuery = AdminPageQuery(
            AdminUserFilter(tenantId = null, role = null, status = null, query = null),
            AdminPageRequest(50, 0),
        )
        assertAbsentAndEmptyEquivalent(
            parser = ::parseAdminUserQuery,
            knownKeys = setOf("tenantId", "role", "status", "q", "limit", "offset"),
            expectedDefault = defaultQuery,
            label = "users",
        )
        assertCommonParamRejections(
            parser = ::parseAdminUserQuery,
            validParams = mapOf(
                "tenantId" to listOf(validUuidA),
                "role" to listOf("owner"),
                "status" to listOf("active"),
                "q" to listOf("k"),
                "limit" to listOf("20"),
                "offset" to listOf("40"),
            ),
            label = "users",
        )
        for (uuid in listOf(zeroUuid, validUuidA, validUuidB, maxUuid)) {
            assertEquals(
                TenantId(uuid),
                expectSuccess(parseAdminUserQuery(mapOf("tenantId" to listOf(uuid)))).filter.tenantId,
            )
        }
        for (badUuid in invalidUuids) {
            expectFailure(parseAdminUserQuery(mapOf("tenantId" to listOf(badUuid))), "tenantId", badUuid)
        }
        for (badEnum in listOf("unknown", " owner", "owner ")) {
            expectFailure(parseAdminUserQuery(mapOf("role" to listOf(badEnum))), "role", badEnum)
        }
        for (badStatus in listOf("deleted", " active", "active ")) {
            expectFailure(parseAdminUserQuery(mapOf("status" to listOf(badStatus))), "status", badStatus)
        }
        for (role in TenantRole.entries) for (status in AdminUserStatus.entries) {
            val query = AdminPageQuery(
                AdminUserFilter(tenantId = TenantId(validUuidB), role = role, status = status, query = "  x y  "),
                AdminPageRequest(20, 40),
            )
            val encoded = encodeAdminUserQuery(query).toUniqueQueryMap("users $role/$status")
            assertEquals(
                mapOf(
                    "tenantId" to listOf(validUuidB),
                    "role" to listOf(role.wireName()),
                    "status" to listOf(status.wireName()),
                    "q" to listOf("x y"),
                    "limit" to listOf("20"),
                    "offset" to listOf("40"),
                ),
                encoded,
            )
            val expectedCanonical = query.copy(filter = query.filter.copy(query = "x y"))
            assertEquals(expectedCanonical, expectSuccess(parseAdminUserQuery(encoded)))
        }
        assertEquals(
            AdminUserFilter(role = TenantRole.Admin, status = AdminUserStatus.Deleting),
            expectSuccess(parseAdminUserQuery(mapOf("role" to listOf("ADMIN"), "status" to listOf("DeLeTiNg")))).filter,
        )
        val blankEncoded = encodeAdminUserQuery(AdminPageQuery(AdminUserFilter(query = "   "))).toUniqueQueryMap("users blank")
        assertEquals(mapOf("limit" to listOf("50"), "offset" to listOf("0")), blankEncoded)
        assertEquals(defaultQuery, expectSuccess(parseAdminUserQuery(blankEncoded)))
        assertFailsWith<IllegalArgumentException> {
            encodeAdminUserQuery(AdminPageQuery(AdminUserFilter(query = "\u0000")))
        }
    }

    test("environment query model enforces UUID/boolean boundaries and includeRevoked=true default") {
        val defaultQuery = AdminPageQuery(
            AdminEnvironmentFilter(tenantId = null, userId = null, includeRevoked = true),
            AdminPageRequest(50, 0),
        )
        assertAbsentAndEmptyEquivalent(
            parser = ::parseAdminEnvironmentQuery,
            knownKeys = setOf("tenantId", "userId", "includeRevoked", "limit", "offset"),
            expectedDefault = defaultQuery,
            label = "environments",
        )
        assertCommonParamRejections(
            parser = ::parseAdminEnvironmentQuery,
            validParams = mapOf(
                "tenantId" to listOf(validUuidA),
                "userId" to listOf(validUuidB),
                "includeRevoked" to listOf("false"),
                "limit" to listOf("15"),
                "offset" to listOf("30"),
            ),
            label = "environments",
        )
        for (badUuid in invalidUuids) {
            expectFailure(parseAdminEnvironmentQuery(mapOf("tenantId" to listOf(badUuid))), "tenantId", badUuid)
            expectFailure(parseAdminEnvironmentQuery(mapOf("userId" to listOf(badUuid))), "userId", badUuid)
        }
        for (badBool in invalidBooleans) {
            expectFailure(parseAdminEnvironmentQuery(mapOf("includeRevoked" to listOf(badBool))), "includeRevoked", badBool)
        }
        for (includeRevoked in listOf(true, false)) {
            val query = AdminPageQuery(
                AdminEnvironmentFilter(tenantId = TenantId(validUuidA), userId = UserId(validUuidB), includeRevoked = includeRevoked),
                AdminPageRequest(15, 30),
            )
            val encoded = encodeAdminEnvironmentQuery(query).toUniqueQueryMap("environments")
            assertEquals(
                mapOf(
                    "tenantId" to listOf(validUuidA),
                    "userId" to listOf(validUuidB),
                    "includeRevoked" to listOf(includeRevoked.toString()),
                    "limit" to listOf("15"),
                    "offset" to listOf("30"),
                ),
                encoded,
            )
            assertEquals(query, expectSuccess(parseAdminEnvironmentQuery(encoded)))
        }
        assertEquals(
            mapOf("includeRevoked" to listOf("true"), "limit" to listOf("50"), "offset" to listOf("0")),
            encodeAdminEnvironmentQuery(defaultQuery).toUniqueQueryMap("environments default"),
        )
    }

    test("device token query model enforces environmentId length/trim/NUL, UUID, enum, and includeRevoked=true default") {
        val defaultQuery = AdminPageQuery(
            AdminDeviceTokenFilter(
                tenantId = null,
                userId = null,
                environmentId = null,
                role = null,
                includeRevoked = true,
            ),
            AdminPageRequest(50, 0),
        )
        assertAbsentAndEmptyEquivalent(
            parser = ::parseAdminDeviceTokenQuery,
            knownKeys = setOf("tenantId", "userId", "environmentId", "role", "includeRevoked", "limit", "offset"),
            expectedDefault = defaultQuery,
            label = "device-tokens",
        )
        assertCommonParamRejections(
            parser = ::parseAdminDeviceTokenQuery,
            validParams = mapOf(
                "tenantId" to listOf(validUuidA),
                "userId" to listOf(validUuidB),
                "environmentId" to listOf("env-1"),
                "role" to listOf("FrontendClient"),
                "includeRevoked" to listOf("false"),
                "limit" to listOf("12"),
                "offset" to listOf("24"),
            ),
            label = "device-tokens",
        )
        for (badUuid in invalidUuids) {
            expectFailure(parseAdminDeviceTokenQuery(mapOf("tenantId" to listOf(badUuid))), "tenantId", badUuid)
            expectFailure(parseAdminDeviceTokenQuery(mapOf("userId" to listOf(badUuid))), "userId", badUuid)
        }
        for (badEnv in listOf(" env-1", "env-1 ", "env-1\n", "\u00a0env-1", "a".repeat(129))) {
            expectFailure(parseAdminDeviceTokenQuery(mapOf("environmentId" to listOf(badEnv))), "environmentId", badEnv)
        }
        val maxEnv = "e".repeat(128)
        assertEquals(
            EnvironmentId("x"),
            expectSuccess(parseAdminDeviceTokenQuery(mapOf("environmentId" to listOf("x")))).filter.environmentId,
        )
        assertEquals(
            EnvironmentId(maxEnv),
            expectSuccess(parseAdminDeviceTokenQuery(mapOf("environmentId" to listOf(maxEnv)))).filter.environmentId,
        )
        for (badRole in listOf("unknown", "frontend_client", " FrontendClient", "FrontendClient ")) {
            expectFailure(parseAdminDeviceTokenQuery(mapOf("role" to listOf(badRole))), "role", badRole)
        }
        for (badBool in invalidBooleans) {
            expectFailure(parseAdminDeviceTokenQuery(mapOf("includeRevoked" to listOf(badBool))), "includeRevoked", badBool)
        }
        for (role in TokenRole.entries) {
            val query = AdminPageQuery(
                AdminDeviceTokenFilter(
                    tenantId = TenantId(validUuidA),
                    userId = UserId(validUuidB),
                    environmentId = EnvironmentId(maxEnv),
                    role = role,
                    includeRevoked = false,
                ),
                AdminPageRequest(12, 24),
            )
            val encoded = encodeAdminDeviceTokenQuery(query).toUniqueQueryMap("device-tokens $role")
            assertEquals(
                mapOf(
                    "tenantId" to listOf(validUuidA),
                    "userId" to listOf(validUuidB),
                    "environmentId" to listOf(maxEnv),
                    "role" to listOf(role.wireName()),
                    "includeRevoked" to listOf("false"),
                    "limit" to listOf("12"),
                    "offset" to listOf("24"),
                ),
                encoded,
            )
            assertEquals(query, expectSuccess(parseAdminDeviceTokenQuery(encoded)))
        }
        assertEquals(
            TokenRole.EnvironmentAgent,
            expectSuccess(parseAdminDeviceTokenQuery(mapOf("role" to listOf("environmentagent")))).filter.role,
        )
        assertFailsWith<IllegalArgumentException> {
            encodeAdminDeviceTokenQuery(AdminPageQuery(AdminDeviceTokenFilter(environmentId = EnvironmentId(" env-1"))))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAdminDeviceTokenQuery(AdminPageQuery(AdminDeviceTokenFilter(environmentId = EnvironmentId("env-1\u0000"))))
        }
    }

    test("browser session query model enforces UUID/boolean boundaries and includeRevoked=false default") {
        val defaultQuery = AdminPageQuery(
            AdminBrowserSessionFilter(tenantId = null, userId = null, includeRevoked = false),
            AdminPageRequest(50, 0),
        )
        assertFalse(defaultQuery.filter.includeRevoked)
        assertAbsentAndEmptyEquivalent(
            parser = ::parseAdminBrowserSessionQuery,
            knownKeys = setOf("tenantId", "userId", "includeRevoked", "limit", "offset"),
            expectedDefault = defaultQuery,
            label = "browser-sessions",
        )
        assertCommonParamRejections(
            parser = ::parseAdminBrowserSessionQuery,
            validParams = mapOf(
                "tenantId" to listOf(validUuidA),
                "userId" to listOf(validUuidB),
                "includeRevoked" to listOf("true"),
                "limit" to listOf("5"),
                "offset" to listOf("10"),
            ),
            label = "browser-sessions",
        )
        for (badUuid in invalidUuids) {
            expectFailure(parseAdminBrowserSessionQuery(mapOf("tenantId" to listOf(badUuid))), "tenantId", badUuid)
            expectFailure(parseAdminBrowserSessionQuery(mapOf("userId" to listOf(badUuid))), "userId", badUuid)
        }
        for (badBool in invalidBooleans) {
            expectFailure(parseAdminBrowserSessionQuery(mapOf("includeRevoked" to listOf(badBool))), "includeRevoked", badBool)
        }
        for (includeRevoked in listOf(false, true)) {
            val query = AdminPageQuery(
                AdminBrowserSessionFilter(tenantId = TenantId(zeroUuid), userId = UserId(maxUuid), includeRevoked = includeRevoked),
                AdminPageRequest(5, 10),
            )
            val encoded = encodeAdminBrowserSessionQuery(query).toUniqueQueryMap("browser-sessions")
            assertEquals(
                mapOf(
                    "tenantId" to listOf(zeroUuid),
                    "userId" to listOf(maxUuid),
                    "includeRevoked" to listOf(includeRevoked.toString()),
                    "limit" to listOf("5"),
                    "offset" to listOf("10"),
                ),
                encoded,
            )
            assertEquals(query, expectSuccess(parseAdminBrowserSessionQuery(encoded)))
        }
        assertEquals(
            mapOf("includeRevoked" to listOf("false"), "limit" to listOf("50"), "offset" to listOf("0")),
            encodeAdminBrowserSessionQuery(defaultQuery).toUniqueQueryMap("browser-sessions default"),
        )
    }

    test("audit log query model enforces time range order, offsets, enums, text trimming, and round-trip") {
        val defaultQuery = AdminPageQuery(
            AdminAuditLogFilter(from = null, to = null, action = null, targetType = null, targetId = null, outcome = null),
            AdminPageRequest(50, 0),
        )
        assertAbsentAndEmptyEquivalent(
            parser = ::parseAdminAuditLogQuery,
            knownKeys = setOf("from", "to", "action", "targetType", "targetId", "outcome", "limit", "offset"),
            expectedDefault = defaultQuery,
            label = "audit-logs",
        )
        assertCommonParamRejections(
            parser = ::parseAdminAuditLogQuery,
            validParams = mapOf(
                "from" to listOf("2026-12-28T00:00:00Z"),
                "to" to listOf("2026-12-28T01:00:00Z"),
                "action" to listOf("act-a"),
                "targetType" to listOf("tenant"),
                "targetId" to listOf("id-1"),
                "outcome" to listOf("succeeded"),
                "limit" to listOf("30"),
                "offset" to listOf("60"),
            ),
            label = "audit-logs",
        )
        for (badTime in listOf("2026-12-28", "2026-12-28T00:00:00", " 2026-12-28T00:00:00Z", "2026-12-28T00:00:00Z ")) {
            expectFailure(parseAdminAuditLogQuery(mapOf("from" to listOf(badTime))), "from", "from=$badTime")
            expectFailure(parseAdminAuditLogQuery(mapOf("to" to listOf(badTime))), "to", "to=$badTime")
        }
        // Equality across equivalent offset encodings and one-sided bounds are accepted.
        assertEquals(
            AdminAuditLogFilter(from = baseInstant, to = baseInstant),
            expectSuccess(
                parseAdminAuditLogQuery(mapOf("from" to listOf("2026-12-28T08:00:00+08:00"), "to" to listOf("2026-12-28T00:00:00Z"))),
            ).filter,
        )
        assertEquals(
            AdminAuditLogFilter(from = baseInstant, to = null),
            expectSuccess(
                parseAdminAuditLogQuery(mapOf("from" to listOf("2026-12-28T00:00:00Z"), "to" to listOf(""))),
            ).filter,
        )
        assertEquals(
            AdminAuditLogFilter(from = null, to = baseInstant),
            expectSuccess(
                parseAdminAuditLogQuery(mapOf("from" to listOf(""), "to" to listOf("2026-12-28T00:00:00Z"))),
            ).filter,
        )
        // Reversed intervals fail with parameter="from".
        for ((fromRaw, toRaw) in listOf(
            "2026-12-28T00:00:01Z" to "2026-12-28T00:00:00Z",
            "2026-12-28T00:00:00.000000001Z" to "2026-12-28T00:00:00Z",
            "2026-12-28T08:00:01+08:00" to "2026-12-28T00:00:00Z",
        )) {
            expectFailure(
                parseAdminAuditLogQuery(mapOf("from" to listOf(fromRaw), "to" to listOf(toRaw))),
                "from",
                "$fromRaw > $toRaw",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAdminAuditLogQuery(AdminPageQuery(AdminAuditLogFilter(from = baseInstantPlusOneSec, to = baseInstant)))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAdminAuditLogQuery(AdminPageQuery(AdminAuditLogFilter(from = baseInstantPlusOneNano, to = baseInstant)))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAdminAuditLogQuery(AdminPageQuery(AdminAuditLogFilter(action = "a\u0000b")))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeAdminAuditLogQuery(AdminPageQuery(AdminAuditLogFilter(targetId = "t\u00001")))
        }
        for (badTarget in listOf("device-token", " tenant", "tenant ")) {
            expectFailure(parseAdminAuditLogQuery(mapOf("targetType" to listOf(badTarget))), "targetType", badTarget)
        }
        for (badOutcome in listOf("ok", " failed", "failed ")) {
            expectFailure(parseAdminAuditLogQuery(mapOf("outcome" to listOf(badOutcome))), "outcome", badOutcome)
        }

        val equalEncoded = encodeAdminAuditLogQuery(
            AdminPageQuery(AdminAuditLogFilter(from = baseInstant, to = baseInstant)),
        ).toUniqueQueryMap("audit equal range")
        assertEquals(
            mapOf(
                "from" to listOf("2026-12-28T00:00:00Z"),
                "to" to listOf("2026-12-28T00:00:00Z"),
                "limit" to listOf("50"),
                "offset" to listOf("0"),
            ),
            equalEncoded,
        )
        val blankEncoded = encodeAdminAuditLogQuery(
            AdminPageQuery(AdminAuditLogFilter(action = "  ", targetId = "")),
        ).toUniqueQueryMap("audit blank text")
        assertEquals(mapOf("limit" to listOf("50"), "offset" to listOf("0")), blankEncoded)
        assertEquals(defaultQuery, expectSuccess(parseAdminAuditLogQuery(blankEncoded)))

        val fullQuery = AdminPageQuery(
            AdminAuditLogFilter(
                from = baseInstant,
                to = baseInstantPlusHour,
                action = "  act-a  ",
                targetType = AdminAuditTargetType.BrowserSession,
                targetId = "  id-1  ",
                outcome = AdminAuditOutcome.Accepted,
            ),
            AdminPageRequest(30, 60),
        )
        val fullEncoded = encodeAdminAuditLogQuery(fullQuery).toUniqueQueryMap("audit full")
        assertEquals(
            mapOf(
                "from" to listOf("2026-12-28T00:00:00Z"),
                "to" to listOf("2026-12-28T01:00:00Z"),
                "action" to listOf("act-a"),
                "targetType" to listOf("browser_session"),
                "targetId" to listOf("id-1"),
                "outcome" to listOf("accepted"),
                "limit" to listOf("30"),
                "offset" to listOf("60"),
            ),
            fullEncoded,
        )
        assertEquals(
            fullQuery.copy(filter = fullQuery.filter.copy(action = "act-a", targetId = "id-1")),
            expectSuccess(parseAdminAuditLogQuery(fullEncoded)),
        )
    }

    test("pagination projection and weak/strict validators match independent model exhaustively") {
        val totals = listOf(-1L, 0L, 1L, 2L, 3L, 4L, 5L, 7L, 10L)
        val limits = listOf(-1, 0, 1, 2, 3, 5)
        val offsets = listOf(-1, 0, 1, 2, 3, 4, 5, 6, 7, 10, 12)
        val itemCounts = listOf(-1, 0, 1, 2, 3, 4, 5, 6)

        for (total in totals) for (limit in limits) for (offset in offsets) for (itemCount in itemCounts) {
            val expected = specProjectPage(total, limit, offset, itemCount)
            val actual = projectAdminPage(total, limit, offset, itemCount)
            assertEquals(expected, actual, "total=$total limit=$limit offset=$offset itemCount=$itemCount")
            if (itemCount >= 0) {
                val page = AdminPage(List(itemCount) { it }, total, limit, offset)
                assertEquals(
                    expected != null,
                    isValidAdminPageWeak(page),
                    "weak total=$total limit=$limit offset=$offset itemCount=$itemCount",
                )
            }
        }

        // Strict validation distinguishes echoed window mismatch and underfilled in-range slices.
        for (reqLimit in listOf(1, 2, 3, 5)) for (reqOffset in listOf(0, 1, 2, 5, 10)) {
            val requested = AdminPageRequest(reqLimit, reqOffset)
            for (total in listOf(0L, 1L, 4L, 5L, 10L)) for (respLimit in listOf(1, 2, 3, 5))
                for (respOffset in listOf(0, 1, 2, 5, 10)) for (itemCount in 0..5) {
                    val page = AdminPage(List(itemCount) { it }, total, respLimit, respOffset)
                    assertEquals(
                        specStrictValid(requested, page),
                        isValidAdminPageStrict(requested, page),
                        "strict req=($reqLimit,$reqOffset) page=($total,$respLimit,$respOffset,$itemCount)",
                    )
                }
        }

        // Explicit weak-vs-strict boundary: weak allows limit > 200 and underfilled in-range pages; strict rejects both.
        val overMaxLimitPage = AdminPage(List(201) { it }, total = 201L, limit = 201, offset = 0)
        assertTrue(isValidAdminPageWeak(overMaxLimitPage))
        assertFalse(isValidAdminPageStrict(AdminPageRequest(200, 0), overMaxLimitPage))

        val underfilledPage = AdminPage(List(1) { it }, total = 10L, limit = 5, offset = 0)
        assertTrue(isValidAdminPageWeak(underfilledPage))
        assertFalse(isValidAdminPageStrict(AdminPageRequest(5, 0), underfilledPage))

        val emptyAtZero = projectAdminPage(total = 0L, limit = 50, offset = 0, itemCount = 0) as AdminPageProjection.Empty
        assertFalse(emptyAtZero.canReturnFirst)
        val emptyPastZero = projectAdminPage(total = 0L, limit = 50, offset = 5, itemCount = 0) as AdminPageProjection.Empty
        assertTrue(emptyPastZero.canReturnFirst)

        // Clamping previousOffset when offset is positive and smaller than limit.
        assertEquals(
            AdminPageProjection.Items(
                total = 100L,
                limit = 50,
                offset = 10,
                rangeStart = 11L,
                rangeEnd = 60L,
                previousOffset = 0,
                nextOffset = 60,
            ),
            projectAdminPage(total = 100L, limit = 50, offset = 10, itemCount = 50),
        )
    }

    test("last-page offset, Int/Long upper bounds, and last-page reachability remain overflow-free") {
        for (total in listOf(-1L, Long.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException> { lastAdminPageOffset(total, 50) }
        }
        for (limit in listOf(0, -1, Int.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException> { lastAdminPageOffset(10L, limit) }
        }
        assertEquals(0L, lastAdminPageOffset(0L, 1))
        assertEquals(0L, lastAdminPageOffset(0L, Int.MAX_VALUE))

        val boundaryCases = listOf(
            Int.MAX_VALUE.toLong() to 50 to 2_147_483_600L,
            Int.MAX_VALUE.toLong() to 200 to 2_147_483_600L,
            (Int.MAX_VALUE.toLong() + 1L) to 200 to 2_147_483_600L,
            2_147_483_800L to 200 to 2_147_483_600L,
            2_147_483_801L to 200 to 2_147_483_800L,
            Long.MAX_VALUE to 1 to (Long.MAX_VALUE - 1L),
            Long.MAX_VALUE to 50 to 9_223_372_036_854_775_800L,
            Long.MAX_VALUE to 200 to 9_223_372_036_854_775_800L,
            Long.MAX_VALUE to Int.MAX_VALUE to 9_223_372_036_854_775_806L,
        )
        for ((pair, expectedLast) in boundaryCases) {
            val (total, limit) = pair
            val last = lastAdminPageOffset(total, limit)
            assertEquals(expectedLast, last, "total=$total limit=$limit")
            assertEquals(0L, last % limit.toLong(), "alignment total=$total limit=$limit")
            assertTrue(last < total && (total - last) in 1L..limit.toLong(), "bracket total=$total limit=$limit")
        }

        // Reachable last page at the Int.MAX_VALUE offset boundary.
        val reachableTotal = 2_147_483_800L
        val reachableLast = lastAdminPageOffset(reachableTotal, 200)
        assertTrue(reachableLast <= Int.MAX_VALUE.toLong())
        val reachableProjection = projectAdminPage(
            total = reachableTotal,
            limit = 200,
            offset = reachableLast.toInt(),
            itemCount = (reachableTotal - reachableLast).toInt(),
        )
        assertEquals(
            AdminPageProjection.Items(
                total = reachableTotal,
                limit = 200,
                offset = 2_147_483_600,
                rangeStart = 2_147_483_601L,
                rangeEnd = 2_147_483_800L,
                previousOffset = 2_147_483_400,
                nextOffset = null,
            ),
            reachableProjection,
        )
        assertTrue(
            isValidAdminPageStrict(
                AdminPageRequest(200, reachableLast.toInt()),
                AdminPage(List(200) { it }, reachableTotal, 200, reachableLast.toInt()),
            ),
        )

        // Unreachable last page past Int.MAX_VALUE: nextOffset stops at null instead of overflowing.
        val unreachableTotal = 2_147_483_801L
        val unreachableLast = lastAdminPageOffset(unreachableTotal, 200)
        assertTrue(unreachableLast > Int.MAX_VALUE.toLong())
        assertEquals(
            AdminPageProjection.Items(
                total = unreachableTotal,
                limit = 200,
                offset = 2_147_483_600,
                rangeStart = 2_147_483_601L,
                rangeEnd = 2_147_483_800L,
                previousOffset = 2_147_483_400,
                nextOffset = null,
            ),
            projectAdminPage(total = unreachableTotal, limit = 200, offset = 2_147_483_600, itemCount = 200),
        )

        // offset = Int.MAX_VALUE with total exceeding Int.MAX_VALUE keeps Long display bounds and null nextOffset.
        assertEquals(
            AdminPageProjection.Items(
                total = Int.MAX_VALUE.toLong() + 1L,
                limit = 200,
                offset = Int.MAX_VALUE,
                rangeStart = Int.MAX_VALUE.toLong() + 1L,
                rangeEnd = Int.MAX_VALUE.toLong() + 1L,
                previousOffset = Int.MAX_VALUE - 200,
                nextOffset = null,
            ),
            projectAdminPage(
                total = Int.MAX_VALUE.toLong() + 1L,
                limit = 200,
                offset = Int.MAX_VALUE,
                itemCount = 1,
            ),
        )
        assertEquals(
            AdminPageProjection.Items(
                total = Long.MAX_VALUE,
                limit = 200,
                offset = Int.MAX_VALUE,
                rangeStart = 2_147_483_648L,
                rangeEnd = 2_147_483_847L,
                previousOffset = Int.MAX_VALUE - 200,
                nextOffset = null,
            ),
            projectAdminPage(
                total = Long.MAX_VALUE,
                limit = 200,
                offset = Int.MAX_VALUE,
                itemCount = 200,
            ),
        )
        assertTrue(
            isValidAdminPageStrict(
                AdminPageRequest(200, Int.MAX_VALUE),
                AdminPage(List(200) { it }, Long.MAX_VALUE, 200, Int.MAX_VALUE),
            ),
        )
        assertEquals(
            AdminPageProjection.OutOfRange(
                total = Int.MAX_VALUE.toLong(),
                limit = 50,
                offset = Int.MAX_VALUE,
                lastOffset = 2_147_483_600L,
            ),
            projectAdminPage(total = Int.MAX_VALUE.toLong(), limit = 50, offset = Int.MAX_VALUE, itemCount = 0),
        )
        assertEquals(
            AdminPageProjection.Empty(offset = Int.MAX_VALUE),
            projectAdminPage(total = 0L, limit = 50, offset = Int.MAX_VALUE, itemCount = 0),
        )
    }
}
