package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.acp.contract.AcpOptionsRevision
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJsonElement
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.PromptCacheKeyChange
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.BusinessScope
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.contract.http.decodeValue
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class FrontendHttpModelGoldenTest {
    @Test
    fun anonymousAndAuthenticatedIdentityAreDisjoint() {
        val codec = AuthSession.serializer()
        val public = """{"authenticated":false,"business_protocol":"v","passkey_available":true}"""
        assertJsonEquals(public, BusinessJson.encode(codec, AuthSession(false, "v", passkeyAvailable = true)))
        val userId = "00000000-0000-0000-0000-000000000001"
        val tenantId = "00000000-0000-0000-0000-000000000002"
        val private = """{"authenticated":true,"business_protocol":"v","passkey_available":false,"backend_instance_id":"b",
            "user_id":"$userId","username":"alice","display_name":"Alice","tenant_id":"$tenantId","tenant_name":"Tenant","role":"member"}"""
        val session = AuthSession(true, "v", backendInstanceId = "b", userId = UserId(userId), username = "alice",
            displayName = "Alice", tenantId = TenantId(tenantId), tenantName = "Tenant", role = TenantRole.Member)
        assertEquals(session, BusinessJson.decode(codec, private))
        assertJsonEquals(private, BusinessJson.encode(codec, session))
        val adminWire = private.replace(""""role":"member"""", """"role":"admin"""")
        val adminSession = session.copy(role = TenantRole.Admin)
        assertEquals(adminSession, BusinessJson.decode(codec, adminWire))
        assertJsonEquals(adminWire, BusinessJson.encode(codec, adminSession))
        val transferUserId = "00000000-0000-0000-0000-000000000003"
        val emailSession = session.copy(email = "alice@example.invalid")
        val emailWire = private.replace(""""username":"alice",""", """"username":"alice","email":"alice@example.invalid",""")
        assertEquals(emailSession, BusinessJson.decode(codec, emailWire))
        assertJsonEquals(emailWire, BusinessJson.encode(codec, emailSession))
        assertFalse("alice@example.invalid" in emailSession.toString())

        val acceptanceCodec = InvitationAcceptance.serializer()
        val rejected = InvitationAcceptance()
        val rejectedWire = """{"session":null,"status":"Rejected"}"""
        assertJsonEquals(rejectedWire, BusinessJson.encode(acceptanceCodec, rejected))
        assertEquals(rejected, BusinessJson.decode(acceptanceCodec, rejectedWire))
        assertTrue(""""status":"Rejected"""" in Json.encodeToString(acceptanceCodec, rejected))
        val accepted = InvitationAcceptance(emailSession)
        val acceptedWire = """{"session":$emailWire,"status":"Accepted"}"""
        assertJsonEquals(acceptedWire, BusinessJson.encode(acceptanceCodec, accepted))
        assertEquals(accepted, BusinessJson.decode(acceptanceCodec, acceptedWire))
        assertFalse("alice@example.invalid" in accepted.toString())
        val anonymous = AuthSession(false, "v", passkeyAvailable = true)
        assertFailsWith<IllegalArgumentException> { InvitationAcceptance(anonymous) }
        assertFailsWith<IllegalArgumentException> { InvitationAcceptance(null, "Accepted") }
        assertFailsWith<IllegalArgumentException> { InvitationAcceptance(emailSession, "Rejected") }
        for (badAcceptance in listOf(
            """{"session":null,"status":"Accepted"}""",
            """{"session":null,"status":"Other"}""",
            """{"session":$public,"status":"Rejected"}""",
            """{"session":$public,"status":"Accepted"}""",
            """{"session":$emailWire,"status":"Rejected"}""",
            """{"session":$emailWire,"status":"Other"}""",
        )) {
            assertFailsWith<SerializationException>(badAcceptance) {
                BusinessJson.decode(acceptanceCodec, badAcceptance)
            }
        }
        val transfer = TransferTenantOwnershipRequest(UserId(transferUserId))
        val transferWire = """{"targetUserId":"$transferUserId"}"""
        assertEquals(transfer, BusinessJson.decode(TransferTenantOwnershipRequest.serializer(), transferWire))
        assertJsonEquals(transferWire, BusinessJson.encode(TransferTenantOwnershipRequest.serializer(), transfer))
        assertFailsWith<SerializationException> { BusinessJson.decode(codec, private.replace("true", "false")) }
        assertFailsWith<SerializationException> { BusinessJson.decode(codec, public.replace("false", "true")) }
        for (field in listOf(
            """"token_label":"lbl"""",
            """"backend_instance_id":"b"""",
            """"user_id":"$userId"""",
            """"username":"alice"""",
            """"email":"alice@example.invalid"""",
            """"display_name":"Alice"""",
            """"tenant_id":"$tenantId"""",
            """"tenant_name":"Tenant"""",
            """"role":"member"""",
        )) {
            assertFailsWith<SerializationException>(field) {
                BusinessJson.decode(codec, public.dropLast(1) + ",$field}")
            }
        }
        for (invalidAuth in listOf(
            private.replace(""""username":"alice"""", """"username":"$userId""""),
            private.replace(""""username":"alice"""", """"username":"Alice""""),
            emailWire.replace(""""email":"alice@example.invalid"""", """"email":"not-an-email""""),
            private.replace(""""display_name":"Alice"""", """"display_name":"  """"),
            private.replace(""""display_name":"Alice"""", """"display_name":"A\u0000B""""),
        )) {
            assertFailsWith<SerializationException>(invalidAuth) {
                BusinessJson.decode(codec, invalidAuth)
            }
        }
        val passwordLogin = PasswordLoginRequest("alice", "sample")
        assertJsonEquals("""{"login":"alice","password":"sample"}""",
            BusinessJson.encode(PasswordLoginRequest.serializer(), passwordLogin))
        assertFalse("sample" in passwordLogin.toString())
        val cliLogin = CliPasswordLoginRequest("alice@example.invalid", "sample", "frontend", "Laptop", scope = ResourceScope.User)
        val cliLoginWire = """{"login":"alice@example.invalid","password":"sample","role":"frontend","label":"Laptop","environment_id":null,"scope":"user"}"""
        assertJsonEquals(cliLoginWire, BusinessJson.encode(CliPasswordLoginRequest.serializer(), cliLogin))
        val decodedCliLogin = BusinessJson.decode(CliPasswordLoginRequest.serializer(), cliLoginWire)
        assertEquals("alice@example.invalid", decodedCliLogin.login)
        assertEquals("sample", decodedCliLogin.password)
        assertEquals("frontend", decodedCliLogin.role)
        assertEquals("Laptop", decodedCliLogin.label)
        assertEquals(null, decodedCliLogin.environmentId)
        assertEquals(ResourceScope.User, decodedCliLogin.scope)
        assertFalse("sample" in cliLogin.toString())
        assertFailsWith<SerializationException> {
            BusinessJson.decode(CliPasswordLoginRequest.serializer(), cliLoginWire.replace(""""login":""", """"user_id":"""))
        }

        val timestamp = Instant.parse("2026-12-27T00:00:00Z")
        val memberInfo = TenantMemberInfo(UserId(userId), "alice", "Alice", TenantRole.Member, timestamp)
        val memberWire = """{"userId":"$userId","username":"alice","displayName":"Alice","role":"member","createdAt":"2026-12-27T00:00:00Z"}"""
        assertJsonEquals(memberWire, BusinessJson.encode(TenantMemberInfo.serializer(), memberInfo))
        assertEquals(memberInfo, BusinessJson.decode(TenantMemberInfo.serializer(), memberWire))
        assertFailsWith<SerializationException> {
            BusinessJson.decode(TenantMemberInfo.serializer(), memberWire.dropLast(1) + ""","email":"alice@example.invalid"}""")
        }

        val pendingInvite = TenantInvitationInfo("inv-1", TenantId(tenantId), TenantRole.Admin, UserId(userId), timestamp, null, null, timestamp)
        val pendingInviteWire = """{"inviteId":"inv-1","tenantId":"$tenantId","role":"admin","invitedBy":"$userId","expiresAt":"2026-12-27T00:00:00Z","acceptedAt":null,"acceptedUserId":null,"createdAt":"2026-12-27T00:00:00Z"}"""
        assertJsonEquals(pendingInviteWire, BusinessJson.encode(TenantInvitationInfo.serializer(), pendingInvite))
        assertEquals(pendingInvite, BusinessJson.decode(TenantInvitationInfo.serializer(), pendingInviteWire))
        val deletedRefsInvite = pendingInvite.copy(invitedBy = null, acceptedAt = timestamp, acceptedUserId = null)
        val deletedRefsWire = """{"inviteId":"inv-1","tenantId":"$tenantId","role":"admin","invitedBy":null,"expiresAt":"2026-12-27T00:00:00Z","acceptedAt":"2026-12-27T00:00:00Z","acceptedUserId":null,"createdAt":"2026-12-27T00:00:00Z"}"""
        assertJsonEquals(deletedRefsWire, BusinessJson.encode(TenantInvitationInfo.serializer(), deletedRefsInvite))
        assertEquals(deletedRefsInvite, BusinessJson.decode(TenantInvitationInfo.serializer(), deletedRefsWire))

        val preview = TenantInvitationPreview("Tenant", TenantRole.Admin, timestamp)
        val previewWire = """{"tenantName":"Tenant","role":"admin","expiresAt":"2026-12-27T00:00:00Z","emailVerificationEnabled":false}"""
        assertJsonEquals(previewWire, BusinessJson.encode(TenantInvitationPreview.serializer(), preview))
        assertEquals(preview, BusinessJson.decode(TenantInvitationPreview.serializer(), previewWire))
        val previewEnabled = preview.copy(emailVerificationEnabled = true)
        assertJsonEquals(
            previewWire.replace(""""emailVerificationEnabled":false""", """"emailVerificationEnabled":true"""),
            BusinessJson.encode(TenantInvitationPreview.serializer(), previewEnabled),
        )
        for (leaked in listOf("tenantId", "inviteId", "invitedBy", "acceptedUserId")) {
            assertFailsWith<SerializationException>(leaked) {
                BusinessJson.decode(TenantInvitationPreview.serializer(), previewWire.dropLast(1) + ",\"$leaked\":\"$tenantId\"}")
            }
        }

        val lookup = LookupTenantInvitationRequest("invite-secret")
        assertJsonEquals("""{"token":"invite-secret"}""", BusinessJson.encode(LookupTenantInvitationRequest.serializer(), lookup))
        assertFalse("invite-secret" in lookup.toString())

        val inviteCode = InviteEmailCodeRequest("invite-secret", "alice@example.invalid")
        val inviteCodeWire = """{"token":"invite-secret","email":"alice@example.invalid"}"""
        assertJsonEquals(inviteCodeWire, BusinessJson.encode(InviteEmailCodeRequest.serializer(), inviteCode))
        val decodedInviteCode = BusinessJson.decode(InviteEmailCodeRequest.serializer(), inviteCodeWire)
        assertEquals("invite-secret", decodedInviteCode.token)
        assertEquals("alice@example.invalid", decodedInviteCode.email)
        assertFalse("invite-secret" in inviteCode.toString())
        assertFalse("alice@example.invalid" in inviteCode.toString())

        val accept = AcceptTenantInvitationRequest("invite-secret", "alice", null, "Alice", "pw-secret")
        val acceptWire = """{"token":"invite-secret","username":"alice","email":null,"displayName":"Alice","password":"pw-secret","emailCode":null}"""
        assertJsonEquals(acceptWire, BusinessJson.encode(AcceptTenantInvitationRequest.serializer(), accept))
        val decodedAccept = BusinessJson.decode(AcceptTenantInvitationRequest.serializer(), acceptWire)
        assertEquals("invite-secret", decodedAccept.token)
        assertEquals("alice", decodedAccept.username)
        assertEquals(null, decodedAccept.email)
        assertEquals("Alice", decodedAccept.displayName)
        assertEquals("pw-secret", decodedAccept.password)
        assertEquals(null, decodedAccept.emailCode)
        assertFalse("invite-secret" in accept.toString())
        assertFalse("pw-secret" in accept.toString())
        val acceptWithEmailWire = acceptWire
            .replace(""""email":null""", """"email":"alice@example.invalid"""")
            .replace(""""emailCode":null""", """"emailCode":"01234567"""")
        val decodedAcceptWithEmail = BusinessJson.decode(AcceptTenantInvitationRequest.serializer(), acceptWithEmailWire)
        assertEquals("alice@example.invalid", decodedAcceptWithEmail.email)
        assertEquals("01234567", decodedAcceptWithEmail.emailCode)
        assertJsonEquals(acceptWithEmailWire, BusinessJson.encode(AcceptTenantInvitationRequest.serializer(), decodedAcceptWithEmail))
        for (secret in listOf("invite-secret", "alice@example.invalid", "pw-secret", "01234567")) {
            assertFalse(secret in decodedAcceptWithEmail.toString(), secret)
        }
        for (badAccept in listOf(
            acceptWire.replace(""""email":null""", """"email":"alice@example.invalid""""),
            acceptWire.replace(""""email":null""", """"email":"alice@example.invalid"""").replace(""""emailCode":null""", """"emailCode":"   """"),
            acceptWire.replace(""""emailCode":null""", """"emailCode":"01234567""""),
            acceptWire.replace(""""email":null""", """"email":"   """").replace(""""emailCode":null""", """"emailCode":"01234567""""),
            acceptWire.dropLast(1) + ""","role":"owner"}""",
            acceptWire.dropLast(1) + ""","userId":"$userId"}""",
        )) {
            assertFailsWith<SerializationException>(badAccept) {
                BusinessJson.decode(AcceptTenantInvitationRequest.serializer(), badAccept)
            }
        }

        val accountCode = AccountEmailCodeRequest("alice@example.invalid", "pw-secret")
        val accountCodeWire = """{"email":"alice@example.invalid","password":"pw-secret"}"""
        assertJsonEquals(accountCodeWire, BusinessJson.encode(AccountEmailCodeRequest.serializer(), accountCode))
        val decodedAccountCode = BusinessJson.decode(AccountEmailCodeRequest.serializer(), accountCodeWire)
        assertEquals("alice@example.invalid", decodedAccountCode.email)
        assertEquals("pw-secret", decodedAccountCode.password)
        assertFalse("alice@example.invalid" in accountCode.toString())
        assertFalse("pw-secret" in accountCode.toString())

        val confirmEmail = ConfirmEmailRequest("alice@example.invalid", "pw-secret", "01234567")
        val confirmEmailWire = """{"email":"alice@example.invalid","password":"pw-secret","code":"01234567"}"""
        assertJsonEquals(confirmEmailWire, BusinessJson.encode(ConfirmEmailRequest.serializer(), confirmEmail))
        val decodedConfirm = BusinessJson.decode(ConfirmEmailRequest.serializer(), confirmEmailWire)
        assertEquals("alice@example.invalid", decodedConfirm.email)
        assertEquals("pw-secret", decodedConfirm.password)
        assertEquals("01234567", decodedConfirm.code)
        for (secret in listOf("alice@example.invalid", "pw-secret", "01234567")) {
            assertFalse(secret in confirmEmail.toString(), secret)
        }

        val emailStatus = AccountEmailStatus("alice@example.invalid", timestamp, true)
        val emailStatusWire = """{"email":"alice@example.invalid","verifiedAt":"2026-12-27T00:00:00Z","enabled":true}"""
        assertJsonEquals(emailStatusWire, BusinessJson.encode(AccountEmailStatus.serializer(), emailStatus))
        assertEquals(emailStatus, BusinessJson.decode(AccountEmailStatus.serializer(), emailStatusWire))
        assertFalse("alice@example.invalid" in emailStatus.toString())
        assertFailsWith<SerializationException> {
            BusinessJson.decode(AccountEmailStatus.serializer(), emailStatusWire.replace(""""email":"alice@example.invalid"""", """"email":null"""))
        }

        val codeResultCodec = EmailCodeResult.serializer()
        val codeRejected = EmailCodeResult()
        val codeRejectedWire = """{"delivery":null,"cooldownSeconds":null,"expiresAt":null,"status":"Rejected"}"""
        val encodedCodeRejected = BusinessJson.encode(codeResultCodec, codeRejected)
        assertJsonEquals(codeRejectedWire, encodedCodeRejected)
        assertFalse("cooldownRemainingMillis" in Json.parseToJsonElement(encodedCodeRejected).jsonObject)
        assertEquals(codeRejected, BusinessJson.decode(codeResultCodec, codeRejectedWire))
        val codeRejectedNullWire =
            """{"delivery":null,"cooldownSeconds":null,"expiresAt":null,"status":"Rejected","cooldownRemainingMillis":null}"""
        val decodedCodeRejectedNull = BusinessJson.decode(codeResultCodec, codeRejectedNullWire)
        assertEquals(codeRejected, decodedCodeRejectedNull)
        assertJsonEquals(codeRejectedWire, BusinessJson.encode(codeResultCodec, decodedCodeRejectedNull))
        val codeRejectedDefaultJson = Json.encodeToString(codeResultCodec, codeRejected)
        assertTrue(""""status":"Rejected"""" in codeRejectedDefaultJson)
        assertFalse("cooldownRemainingMillis" in Json.parseToJsonElement(codeRejectedDefaultJson).jsonObject)
        for (delivery in EmailDelivery.entries) {
            for (remainingMillis in listOf(0, 50_000, 60_000)) {
                val codeIssued = EmailCodeResult(
                    delivery = delivery,
                    cooldownSeconds = 60,
                    expiresAt = timestamp,
                    cooldownRemainingMillis = remainingMillis,
                )
                val codeIssuedWire =
                    """{"delivery":"${delivery.name}","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"${delivery.name}","cooldownRemainingMillis":$remainingMillis}"""
                val encodedIssued = BusinessJson.encode(codeResultCodec, codeIssued)
                assertJsonEquals(codeIssuedWire, encodedIssued)
                assertEquals(codeIssued, BusinessJson.decode(codeResultCodec, codeIssuedWire))
                assertFalse(
                    Json.parseToJsonElement(encodedIssued).jsonObject
                        .getValue("cooldownRemainingMillis").jsonPrimitive.isString,
                )
            }
        }
        val codeIssuedLargeWindow = EmailCodeResult(
            delivery = EmailDelivery.Submitted,
            cooldownSeconds = 3_000_000,
            expiresAt = timestamp,
            cooldownRemainingMillis = 1_000,
        )
        val codeIssuedLargeWindowWire =
            """{"delivery":"Submitted","cooldownSeconds":3000000,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":1000}"""
        assertJsonEquals(codeIssuedLargeWindowWire, BusinessJson.encode(codeResultCodec, codeIssuedLargeWindow))
        assertEquals(codeIssuedLargeWindow, BusinessJson.decode(codeResultCodec, codeIssuedLargeWindowWire))
        for (badCodeResult in listOf(
            """{"delivery":null,"cooldownSeconds":60,"expiresAt":null,"status":"Rejected"}""",
            """{"delivery":null,"cooldownSeconds":null,"expiresAt":"2026-12-27T00:00:00Z","status":"Rejected"}""",
            """{"delivery":null,"cooldownSeconds":null,"expiresAt":null,"status":"Submitted"}""",
            """{"delivery":null,"cooldownSeconds":null,"expiresAt":null,"status":"Rejected","cooldownRemainingMillis":0}""",
            """{"delivery":"Submitted","cooldownSeconds":0,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":0}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Rejected","cooldownRemainingMillis":0}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted"}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":null}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":-1}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":60001}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":2147483648}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":"50000"}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":50000.5}""",
            """{"delivery":"Submitted","cooldownSeconds":60,"expiresAt":"2026-12-27T00:00:00Z","status":"Submitted","cooldownRemainingMillis":50000.0}""",
        )) {
            assertFailsWith<SerializationException>(badCodeResult) {
                BusinessJson.decode(codeResultCodec, badCodeResult)
            }
        }
        assertJsonEquals("\"Verified\"", BusinessJson.encode(EmailConfirmation.serializer(), EmailConfirmation.Verified))
        assertJsonEquals("\"Rejected\"", BusinessJson.encode(EmailConfirmation.serializer(), EmailConfirmation.Rejected))
    }

    @Test
    fun resourceScopeTransferUsesClosedResourceRefCoproduct() {
        val codec = BusinessRequests.TransferResourceScope.serializer()
        val cases = listOf(
            ResourceRef.Provider("p-1") to """{"type":"provider","providerId":"p-1"}""",
            ResourceRef.Environment(EnvironmentId("env-1")) to """{"type":"environment","environmentId":"env-1"}""",
            ResourceRef.McpServer("mcp-1") to """{"type":"mcp_server","serverName":"mcp-1"}""",
            ResourceRef.McpServer("x") to """{"type":"mcp_server","serverName":"x"}""",
            ResourceRef.McpServerById("x") to """{"type":"mcp_server_by_id","serverId":"x"}""",
            ResourceRef.AcpClient("acp-1") to """{"type":"acp_client","clientId":"acp-1"}""",
        )
        for ((ref, refJson) in cases) {
            for ((scope, scopeJson) in listOf(ResourceScope.User to "user", ResourceScope.Tenant to "tenant")) {
                val request = BusinessRequests.TransferResourceScope(ref, scope)
                val wire = """{"resource":$refJson,"targetScope":"$scopeJson"}"""
                assertJsonEquals(wire, BusinessJson.encode(codec, request))
                assertEquals(request, BusinessJson.decode(codec, wire))
            }
        }
        val selectedCodec = ResourceRef.Selected.serializer()
        for ((ref, refJson) in cases.mapNotNull { (ref, json) -> (ref as? ResourceRef.Selected)?.to(json) }) {
            assertJsonEquals(refJson, BusinessJson.encode(selectedCodec, ref))
            assertEquals(ref, BusinessJson.decode(selectedCodec, refJson))
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(selectedCodec, """{"type":"mcp_server","serverName":"x"}""")
        }
        for (invalidResource in listOf(
            """{"type":"unknown","id":"x"}""",
            """{"type":"mcp_server"}""",
            """{"type":"mcp_server","serverName":null}""",
            """{"type":"mcp_server","serverId":"x"}""",
            """{"type":"mcp_server","serverName":"x","serverId":"x"}""",
            """{"type":"mcp_server_by_id"}""",
            """{"type":"mcp_server_by_id","serverId":null}""",
            """{"type":"mcp_server_by_id","serverName":"x"}""",
            """{"type":"mcp_server_by_id","serverId":"x","serverName":"x"}""",
        )) {
            assertFailsWith<SerializationException>(invalidResource) {
                BusinessJson.decode(codec, """{"resource":$invalidResource,"targetScope":"tenant"}""")
            }
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(codec, """{"resource":{"type":"provider","providerId":"p-1"},"targetScope":"platform"}""")
        }
        val userId = "00000000-0000-0000-0000-000000000001"
        val tenantId = "00000000-0000-0000-0000-000000000002"
        val ownerCodec = ResourceOwner.serializer()
        val tenantOwner = ResourceOwner.Tenant(TenantId(tenantId))
        assertEquals(tenantOwner, BusinessJson.decode(ownerCodec, """{"type":"tenant","tenantId":"$tenantId"}"""))
        assertJsonEquals("""{"type":"tenant","tenantId":"$tenantId"}""", BusinessJson.encode(ownerCodec, tenantOwner))
        val userOwner = ResourceOwner.User(UserId(userId), TenantId(tenantId))
        assertEquals(userOwner, BusinessJson.decode(ownerCodec, """{"type":"user","userId":"$userId","tenantId":"$tenantId"}"""))
        assertJsonEquals("""{"type":"user","userId":"$userId","tenantId":"$tenantId"}""", BusinessJson.encode(ownerCodec, userOwner))
    }

    @Test
    fun hookKindsAreNotEventFilters() {
        val codec = SaveUserNotificationHookRequest.serializer()
        for ((kind, tag) in listOf(UserNotificationHookKind.Notification to "notification", UserNotificationHookKind.TuiLocalError to "tui_local_error")) {
            val wire = """{"kind":"$tag","name":"h","environmentId":"e","command":"run","enabled":true,"hookId":null}"""
            val request = SaveUserNotificationHookRequest(kind, "h", "e", "run", true)
            assertJsonEquals(wire, BusinessJson.encode(codec, request))
            assertEquals(request, BusinessJson.decode(codec, wire))
            assertFailsWith<SerializationException> { BusinessJson.decode(codec, wire.dropLast(1) + ",\"types\":[] }") }
        }
    }

    @Test
    fun mcpDraftHasAnExplicitEditTargetAndWriteOnlySecretOperations() {
        val codec = SaveMcpServerRequest.serializer()
        val draftWire = """{"type":"streamable_http","serverName":"next","description":"","enabled":true,
            "configuration":{"url":"https://example.invalid","oauth":null,
                "headers":{"A":{"type":"keep"},"B":{"type":"replace","value":"sample"}}}}"""
        for (generation in listOf(0L, 9_007_199_254_740_993L, -1L)) {
            val wire = """{"expected":{"target":{"serverName":"old","serverId":"s"},"generation":"$generation"},"scope":"tenant","draft":$draftWire}"""
            val request = BusinessJson.decode(codec, wire)
            assertEquals(ResourceScope.Tenant, request.scope)
            assertEquals(McpServerExpectation(McpServerTarget("old", "s"), generation), request.expected)
            val draft = assertIs<McpServerDraft.StreamableHttp>(request.draft)
            assertEquals(McpSecretDraft.Keep, draft.configuration.headers["A"])
            assertEquals(McpSecretDraft.Replace("sample"), draft.configuration.headers["B"])
            assertJsonEquals(wire, BusinessJson.encode(codec, request))
        }
        val createDraft = BusinessJson.decode(codec, """{"draft":$draftWire}""")
        assertEquals(null, createDraft.expected)
        assertEquals(null, createDraft.scope)
        val explicitNullCreate = BusinessJson.decode(codec, """{"expected":null,"scope":null,"draft":$draftWire}""")
        assertEquals(null, explicitNullCreate.expected)
        assertEquals(null, explicitNullCreate.scope)
        assertJsonEquals("""{"expected":null,"scope":null,"draft":$draftWire}""", BusinessJson.encode(codec, createDraft))
        for (invalidExpected in listOf(
            """{"serverName":"old","serverId":"s"}""",
            """{"target":{"serverName":"old","serverId":"s"},"generation":0}""",
            """{"target":{"serverName":"old","serverId":"s"}}""",
            """{"target":{"serverName":"old","serverId":"s"},"generation":null}""",
            """{"generation":"0"}""",
            """{"target":null,"generation":"0"}""",
            """{"target":{"serverName":"old"},"generation":"0"}""",
            """{"target":{"serverId":"s"},"generation":"0"}""",
            """{"target":{"serverName":"old","serverId":null},"generation":"0"}""",
            """{"target":{"serverName":null,"serverId":"s"},"generation":"0"}""",
        )) {
            assertFailsWith<SerializationException>(invalidExpected) {
                BusinessJson.decode(codec, """{"expected":$invalidExpected,"scope":"tenant","draft":$draftWire}""")
            }
        }
    }

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun mcpManagedServerStateEditGenerationOmitsNullAndUsesDecimalStrings() {
        val codec = McpManagedServerState.serializer()
        val strictJson = Json {
            encodeDefaults = true
            explicitNulls = true
            ignoreUnknownKeys = false
        }
        val state = McpManagedServerState(
            serverName = "example",
            transport = McpTransportKind.StreamableHttp,
            enabled = true,
            authentication = McpAuthenticationState.NotConfigured,
            connection = null,
            toolCount = 0,
        )
        val strictWire = strictJson.encodeToString(codec, state)
        assertFalse("editGeneration" in Json.parseToJsonElement(strictWire).jsonObject)
        assertEquals(state, strictJson.decodeFromString(codec, strictWire))
        val businessNullWire = BusinessJson.encode(codec, state)
        assertFalse("editGeneration" in Json.parseToJsonElement(businessNullWire).jsonObject)
        assertEquals(state, BusinessJson.decode(codec, businessNullWire))
        for (generation in listOf(0L, 9_007_199_254_740_993L, -1L)) {
            val versioned = state.copy(editGeneration = generation)
            val wire = BusinessJson.encode(codec, versioned)
            val node = Json.parseToJsonElement(wire).jsonObject.getValue("editGeneration").jsonPrimitive
            assertTrue(node.isString)
            assertEquals(generation.toString(), node.content)
            assertEquals(versioned, BusinessJson.decode(codec, wire))
        }
        val bareNumberWire = JsonObject(
            Json.parseToJsonElement(businessNullWire).jsonObject + ("editGeneration" to JsonPrimitive(0)),
        ).toString()
        assertFailsWith<SerializationException> { BusinessJson.decode(codec, bareNumberWire) }
    }

    @Test
    fun mcpCommandsRequireBothPartsOfTheSelectedTarget() {
        val command = BusinessRequests.McpServerCommand.serializer()
        val toggle = BusinessRequests.SetMcpServerEnabled.serializer()
        for (id in listOf("a", "b")) {
            val target = McpServerTarget("same", id)
            val wire = """{"serverName":"same","serverId":"$id"}"""
            val scoped = """{"target":$wire,"scope":"tenant"}"""
            val enabled = """{"target":$wire,"enabled":true,"scope":"tenant"}"""
            val request = BusinessRequests.McpServerCommand(target, ResourceScope.Tenant)
            val update = BusinessRequests.SetMcpServerEnabled(target, true, ResourceScope.Tenant)
            assertEquals(request, BusinessJson.decode(command, scoped))
            assertJsonEquals(scoped, BusinessJson.encode(command, request))
            assertEquals(update, BusinessJson.decode(toggle, enabled))
            assertJsonEquals(enabled, BusinessJson.encode(toggle, update))
            assertEquals(request.copy(scope = null), BusinessJson.decode(command, """{"target":$wire}"""))
            assertEquals(update.copy(scope = null), BusinessJson.decode(toggle, """{"target":$wire,"enabled":true}"""))
        }
        for (invalid in listOf(
            "",
            """"serverName":"same",""",
            """"target":null,""",
            """"target":{"serverName":"same"},""",
            """"target":{"serverId":"a"},""",
            """"target":{"serverName":"same","serverId":null},""",
            """"target":{"serverName":null,"serverId":"a"},""",
        )) {
            assertFailsWith<SerializationException> { BusinessJson.decode(command, """{${invalid}"scope":"user"}""") }
            assertFailsWith<SerializationException> { BusinessJson.decode(toggle, """{${invalid}"enabled":false,"scope":"user"}""") }
        }
    }

    @Test
    fun terminalSpawnNotifiesByDefaultAndAllowsOptOut() {
        val serializer = EnvironmentTerminalSpawnRequest.serializer()
        val default = EnvironmentTerminalSpawnRequest(command = "echo done")
        assertEquals(true, default.notifyOnExit)
        assertEquals(default, BusinessJson.decode(serializer, """{"command":"echo done"}"""))
        val prefix = """{"environmentName":null,"command":"echo done","name":null,"cwd":"~","shell":null,"timeoutSeconds":"10","maxOutputTokens":null,"tty":true,"login":true,"ttlSeconds":null,"notify_on_exit":"""
        for (notifyOnExit in listOf(true, false)) {
            val request = default.copy(notifyOnExit = notifyOnExit)
            val wire = "$prefix$notifyOnExit}"
            assertJsonEquals(wire, BusinessJson.encode(serializer, request))
            assertEquals(request, BusinessJson.decode(serializer, wire))
        }
    }

    @Test
    fun readOnlyWorkspaceRemainsAnAgentCwd() {
        val serializer = AgentCwd.serializer()
        val cwd = AgentCwd("env-remote", "/repo")
        val wire = """{"environmentId":"env-remote","path":"/repo"}"""
        assertJsonEquals(wire, BusinessJson.encode(serializer, cwd))
        assertEquals(cwd, BusinessJson.decode(serializer, wire))
    }

    @Test
    fun executionReconfigurationAcceptsFullTargetsAndRejectsLegacyPatches() {
        val serializer = TurnControlRequests.SwitchLlm.serializer()
        val revertClock = RevertClock(7)
        for ((intent, intentWire) in listOf(
            ExecutionConfigurationIntent.Workspace(AgentCwd("env-remote", "/repo")) to
                """{"type":"workspace","cwd":{"path":"/repo","environmentId":"env-remote"}}""",
            ExecutionConfigurationIntent.Target(
                config = LlmConfig.Codex("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.High, ServiceTier.Fast),
            ) to
                """{"type":"target","cwd":null,"config":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"high","tier":"priority"}}""",
            ExecutionConfigurationIntent.Target(
                cwd = AgentCwd("env-remote", "/repo"),
                config = LlmConfig.Codex("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.Medium, tier = null),
            ) to
                """{"type":"target","cwd":{"path":"/repo","environmentId":"env-remote"},"config":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"medium","tier":null}}""",
            ExecutionConfigurationIntent.Target(
                config = LlmConfig.DeepSeek("p-ds", OpenAiModelId("deepseek-chat"), ReasoningEffort.Max),
            ) to
                """{"type":"target","cwd":null,"config":{"type":"deepseek","providerId":"p-ds","model":"deepseek-chat","effort":"max"}}""",
            ExecutionConfigurationIntent.Target(
                config = LlmConfig.Gemini("p-gem", OpenAiModelId("gemini-2.5-pro"), thinkingLevel = null),
            ) to
                """{"type":"target","cwd":null,"config":{"type":"gemini_interactions","providerId":"p-gem","model":"gemini-2.5-pro","thinkingLevel":null}}""",
            ExecutionConfigurationIntent.Target(
                config = LlmConfig.Gemini("p-gem", OpenAiModelId("gemini-2.5-pro"), thinkingLevel = ReasoningEffort.Low),
            ) to
                """{"type":"target","cwd":null,"config":{"type":"gemini_interactions","providerId":"p-gem","model":"gemini-2.5-pro","thinkingLevel":"low"}}""",
            ExecutionConfigurationIntent.Target(
                config = LlmConfig.Acp("acp-1", mapOf("mode" to "plan")),
            ) to
                """{"type":"target","cwd":null,"config":{"type":"acp","clientConfigId":"acp-1","overrides":{"mode":"plan"}}}""",
            ExecutionConfigurationIntent.ResponsesPreferences(
                include = setOf(ResponseInclude.ReasoningEncryptedContent),
                promptCacheKey = PromptCacheKeyChange.Clear,
            ) to
                """{"type":"responses_preferences","reasoningSummary":null,"reasoningContext":null,"toolChoice":null,"parallelToolCalls":null,"include":["reasoning.encrypted_content"],"text":null,"promptCacheKey":{"type":"clear"}}""",
            ExecutionConfigurationIntent.ResponsesPreferences(parallelToolCalls = false) to
                """{"type":"responses_preferences","reasoningSummary":null,"reasoningContext":null,"toolChoice":null,"parallelToolCalls":false,"include":null,"text":null,"promptCacheKey":null}""",
            ExecutionConfigurationIntent.ResponsesPreferences(parallelToolCalls = true) to
                """{"type":"responses_preferences","reasoningSummary":null,"reasoningContext":null,"toolChoice":null,"parallelToolCalls":true,"include":null,"text":null,"promptCacheKey":null}""",
        )) {
            val request = TurnControlRequests.SwitchLlm("configure", revertClock, intent, resume = false)
            val wire = """{"commandId":"configure","targetRevertClock":"7","intent":$intentWire,"resume":false}"""
            assertJsonEquals(wire, BusinessJson.encode(serializer, request))
            assertEquals(request, BusinessJson.decode(serializer, wire))
        }
        for (invalidIntent in listOf(
            """{"type":"acp_options","overrides":{"mode":"plan","model":null}}""",
            """{"type":"auto_compaction_token_limit","limit":"120000"}""",
            """{"type":"auto_compaction_token_limit","limit":120000}""",
            """{"type":"auto_compaction_token_limit","limit":null}""",
            """{"type":"patch_responses","providerId":"p-codex","model":"gpt-5"}""",
            """{"type":"patch_gemini","model":"gemini-2.5-pro"}""",
            """{"type":"target","cwd":null,"config":{"type":"responses","providerId":"p-codex","model":"gpt-5","effort":"high"}}""",
            """{"type":"target","cwd":null,"config":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"high","tier":"default"}}""",
            """{"type":"target","cwd":null,"config":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"ultra"}}""",
            """{"type":"target","cwd":null,"config":{"type":"deepseek","providerId":"p-ds","model":"deepseek-chat","effort":"max","tier":null}}""",
            """{"type":"target","cwd":null,"config":{"type":"acp","clientConfigId":"acp-1","overrides":{"mode":null}}}""",
            """{"type":"target","cwd":null,"config":{"type":"current","value":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"high"}}}""",
        )) {
            val wire = """{"commandId":"configure","targetRevertClock":"7","intent":$invalidIntent,"resume":false}"""
            assertFailsWith<SerializationException>(invalidIntent) {
                BusinessJson.decode(serializer, wire)
            }
        }
    }

    @Test
    fun sessionSpawnRequestRoundTripsFullConfigsAndRejectsLegacyInputs() {
        val serializer = SessionSpawnRequest.serializer()
        val cases = listOf(
            SessionSpawnRequest() to """{"cwd":null,"providerConfig":null,"source":null,"name":null}""",
            SessionSpawnRequest(
                cwd = AgentCwd("env-1", "/repo"),
                providerConfig = LlmConfig.Codex("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.Medium, tier = null),
                name = "Session",
            ) to
                """{"cwd":{"environmentId":"env-1","path":"/repo"},"providerConfig":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"medium","tier":null},"source":null,"name":"Session"}""",
            SessionSpawnRequest(
                providerConfig = LlmConfig.Codex("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.High, ServiceTier.Fast),
            ) to
                """{"cwd":null,"providerConfig":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"high","tier":"priority"},"source":null,"name":null}""",
            SessionSpawnRequest(
                providerConfig = LlmConfig.DeepSeek("p-ds", OpenAiModelId("deepseek-chat"), ReasoningEffort.High),
            ) to
                """{"cwd":null,"providerConfig":{"type":"deepseek","providerId":"p-ds","model":"deepseek-chat","effort":"high"},"source":null,"name":null}""",
            SessionSpawnRequest(
                providerConfig = LlmConfig.Gemini("p-gem", OpenAiModelId("gemini-2.5-pro"), thinkingLevel = null),
            ) to
                """{"cwd":null,"providerConfig":{"type":"gemini_interactions","providerId":"p-gem","model":"gemini-2.5-pro","thinkingLevel":null},"source":null,"name":null}""",
            SessionSpawnRequest(
                providerConfig = LlmConfig.Acp("acp-1", mapOf("mode" to "plan")),
            ) to
                """{"cwd":null,"providerConfig":{"type":"acp","clientConfigId":"acp-1","overrides":{"mode":"plan"}},"source":null,"name":null}""",
        )
        for ((request, wire) in cases) {
            assertJsonEquals(wire, BusinessJson.encode(serializer, request))
            assertEquals(request, BusinessJson.decode(serializer, wire))
        }
        for (invalidConfig in listOf(
            """{"type":"responses","providerId":"p-codex","model":"gpt-5"}""",
            """{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"high","tier":"default"}""",
            """{"type":"deepseek","providerId":"p-ds","model":"deepseek-chat","effort":"high","tier":"priority"}""",
            """{"type":"current","value":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"high"}}""",
            """{"type":"legacy","value":{"providerId":"p-codex","model":"gpt-5"}}""",
            """{"type":"acp","clientConfigId":"acp-1"}""",
        )) {
            assertFailsWith<SerializationException>(invalidConfig) {
                BusinessJson.decode(
                    serializer,
                    """{"cwd":null,"providerConfig":$invalidConfig,"source":null,"name":null}""",
                )
            }
        }
    }

    @Test
    fun agentStopRoundTripsThroughAwaitEvents() {
        val serializer = AwaitTriggeredEvent.serializer()
        val stopped = AwaitTriggeredEvent.AgentStopped(12, AwaitAgentPhase.AssistantMessage, 9_007_199_254_740_993L)
        val wire = """{"type":"agent_stopped","agent_id":12,"state":"assistant_message","cache_nonce":"9007199254740993"}"""
        assertJsonEquals(wire, BusinessJson.encode(serializer, stopped))
        assertEquals(stopped, BusinessJson.decode(serializer, wire))
    }

    @Test
    fun currentStateHasNoLiveExecution() {
        val ser = AgentStateValue.serializer()
        for ((kind, state) in listOf(
            "empty" to AgentStateValue.Empty,
            "user_message" to AgentStateValue.UserMessage,
            "assistant_message" to AgentStateValue.AssistantMessage,
            "completed_success" to AgentStateValue.Completed.Success,
            "tool_completed" to AgentStateValue.ToolCompleted,
            "resuming" to AgentStateValue.Resuming,
        )) {
            val golden = """{"type":"$kind"}"""
            assertJsonEquals(golden, BusinessJson.encode(ser, state))
            assertEquals(state, BusinessJson.decode(ser, golden))
        }
        for ((canResume, canCompact) in listOf(false to false, false to true, true to true)) {
            val state = AgentStateSnapshot(AgentStateValue.Completed.Failure("failure", false),
                canResume = canResume, canCompact = canCompact)
            val snapshot = AgentStateSnapshot.serializer()
            assertEquals(state, BusinessJson.decode(snapshot, BusinessJson.encode(snapshot, state)))
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(ser, """{"type":"error"}""")
        }
        assertJsonEquals(
            """{"type":"request_message","nonce":42}""",
            Json.encodeToString(AgentStateValue.serializer(), AgentStateValue.RequestResponse.Message(42)),
        )
    }

    @Test
    fun oauthExactStateAndOnlyStartHasChallenge() {
        val start = OAuthAttemptStarted(
            AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
            OAuthChallenge.BrowserRedirect("https://example.invalid/?state=x"),
        )
        val startJson = """{"ref":"AAAAAAAAAAAAAAAAAAAAAA","challenge":{"type":"browser_redirect","url":"https://example.invalid/?state=x"}}"""
        assertJsonEquals(startJson, BusinessJson.encode(OAuthAttemptStarted.serializer(), start))
        assertEquals(start, BusinessJson.decode(OAuthAttemptStarted.serializer(), startJson))
        val deviceStart = OAuthAttemptStarted(
            AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
            OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "ABCD-1234"),
        )
        val deviceStartJson = """{"ref":"AAAAAAAAAAAAAAAAAAAAAA","challenge":{"type":"device_code","verificationUrl":"https://auth.openai.com/codex/device","userCode":"ABCD-1234"}}"""
        assertJsonEquals(deviceStartJson, BusinessJson.encode(OAuthAttemptStarted.serializer(), deviceStart))
        assertEquals(deviceStart, BusinessJson.decode(OAuthAttemptStarted.serializer(), deviceStartJson))
        val ser = OAuthAttemptState.serializer()
        val done = OAuthAttemptState.Failed(OAuthAttemptFailureReason.PersistenceFailed)
        val wire = """{"type":"failed","reason":"persistence_failed"}"""
        assertJsonEquals(wire, BusinessJson.encode(ser, done))
        assertEquals(done, BusinessJson.decode(ser, wire))
        assertIs<OAuthAttemptState.Terminal>(BusinessJson.decode(ser, """{"type":"outcome_unknown"}"""))
        assertEquals(OAuthAttemptState.WaitingForCallback, BusinessJson.decode(ser, """{"type":"waiting_for_callback"}"""))
    }

    @Test
    fun sessionReceiptsAndSubagentsSnapshotWireShapes() {
        val created = SessionSpawnResult.Created(AgentId(7), "", RevertClock(9_007_199_254_740_993L))
        val createdWire = """{"rootAgentId":7,"invocationId":"","initialRevertClock":"9007199254740993"}"""
        assertJsonEquals(createdWire, BusinessJson.encode(SessionSpawnResult.Created.serializer(), created))
        assertEquals(created, BusinessJson.decode(SessionSpawnResult.Created.serializer(), createdWire))

        val archivedAtText = "2026-12-13T09:30:00Z"
        val archivedAt = Instant.parse(archivedAtText)
        val archivedReceipt = SessionArchiveReceipt(AgentId(7), SessionLifecycle.Archived(archivedAt), changed = true)
        val archivedWire = """{"rootAgentId":7,"lifecycle":{"type":"archived","at":"$archivedAtText"},"changed":true}"""
        assertJsonEquals(archivedWire, BusinessJson.encode(SessionArchiveReceipt.serializer(), archivedReceipt))
        assertEquals(archivedReceipt, BusinessJson.decode(SessionArchiveReceipt.serializer(), archivedWire))

        val activeReceipt = SessionArchiveReceipt(AgentId(7), SessionLifecycle.Active, changed = true)
        val activeWire = """{"rootAgentId":7,"lifecycle":{"type":"active"},"changed":true}"""
        assertJsonEquals(activeWire, BusinessJson.encode(SessionArchiveReceipt.serializer(), activeReceipt))
        assertEquals(activeReceipt, BusinessJson.decode(SessionArchiveReceipt.serializer(), activeWire))

        val query = SubagentsQuery()
        val queryWire = """{"includeCompleted":false,"completedLimit":20}"""
        assertJsonEquals(queryWire, BusinessJson.encode(SubagentsQuery.serializer(), query))
        assertEquals(query, BusinessJson.decode(SubagentsQuery.serializer(), queryWire))

        val completedQuery = SubagentsQuery(includeCompleted = true, completedLimit = 0)
        val completedQueryWire = """{"includeCompleted":true,"completedLimit":0}"""
        assertJsonEquals(completedQueryWire, BusinessJson.encode(SubagentsQuery.serializer(), completedQuery))
        assertEquals(completedQuery, BusinessJson.decode(SubagentsQuery.serializer(), completedQueryWire))
        assertFailsWith<SerializationException> {
            BusinessJson.decode(SubagentsQuery.serializer(), """{"includeArchived":false}""")
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(SubagentsQuery.serializer(), """{"includeCompleted":false,"idleLimit":10}""")
        }

        val summary = SubagentSummary(
            agentId = AgentId(11),
            parentAgentId = AgentId(7),
            rootAgentId = AgentId(7),
            name = "Worker",
            cwd = AgentCwd("env-1", "/repo"),
            providerConfig = Recorded.Current(LlmConfig.Acp("acp-1", emptyMap())),
            state = AgentStateValue.Completed.Failure("failed", false),
            updatedAt = archivedAt,
            online = true,
            createdAt = archivedAt,
            hasPendingAsk = false,
        )

        val summarySer = SubagentSummary.serializer()
        val summaryWire = BusinessJson.encode(summarySer, summary)
        assertEquals(summary, BusinessJson.decode(summarySer, summaryWire))
        val summaryNode = Json.parseToJsonElement(summaryWire).jsonObject
        assertJsonEquals(
            """{"type":"current","value":{"type":"acp","clientConfigId":"acp-1","overrides":{}}}""",
            summaryNode.getValue("providerConfig").toString(),
        )
        for (recorded in listOf<Recorded<LlmConfig, FixedLegacyResponses>>(
            Recorded.Current(LlmConfig.Codex("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.High, ServiceTier.Fast)),
            Recorded.Current(LlmConfig.DeepSeek("p-ds", OpenAiModelId("deepseek-chat"), ReasoningEffort.Low)),
            Recorded.Current(LlmConfig.Gemini("p-gem", OpenAiModelId("gemini-2.5-pro"), thinkingLevel = null)),
            Recorded.Legacy(FixedLegacyResponses("old-p", OpenAiModelId("old-m"), ReasoningEffort.Medium, tier = null)),
        )) {
            val variant = summary.copy(providerConfig = recorded)
            assertEquals(variant, BusinessJson.decode(summarySer, BusinessJson.encode(summarySer, variant)))
        }
        for (invalidProviderConfig in listOf(
            """{"type":"responses","providerId":"old-p","model":"old-m"}""",
            """{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"high"}""",
            """{"type":"current","value":{"type":"codex","providerId":"p-codex","model":"gpt-5","effort":"high","tier":"default"}}""",
        )) {
            assertFailsWith<SerializationException>(invalidProviderConfig) {
                BusinessJson.decode(
                    summarySer,
                    JsonObject(summaryNode + ("providerConfig" to Json.parseToJsonElement(invalidProviderConfig))).toString(),
                )
            }
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                summarySer,
                JsonObject(summaryNode + ("status" to JsonPrimitive("Error"))).toString(),
            )
        }

        val rootSnapshot = SubagentsSnapshot(
            children = listOf(summary),
            hiddenCompletedCount = 3,
            selectedCwd = AgentCwd("env-1", "/repo"),
        )
        val snapSer = SubagentsSnapshot.serializer()
        assertEquals(rootSnapshot, BusinessJson.decode(snapSer, BusinessJson.encode(snapSer, rootSnapshot)))

        val emptySnapshot = SubagentsSnapshot(children = emptyList())
        val emptyWire = """{"children":[],"hiddenCompletedCount":0,"selectedCwd":null}"""
        assertJsonEquals(emptyWire, BusinessJson.encode(snapSer, emptySnapshot))
        assertEquals(emptySnapshot, BusinessJson.decode(snapSer, emptyWire))

        val snapshotNode = Json.parseToJsonElement(BusinessJson.encode(snapSer, rootSnapshot)).jsonObject
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                snapSer,
                JsonObject(snapshotNode + ("hiddenIdleCount" to JsonPrimitive(0))).toString(),
            )
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                snapSer,
                JsonObject(snapshotNode + ("selectedSessionLifecycle" to JsonNull)).toString(),
            )
        }
    }

    @Test
    fun agentCoreViewUsesStatePendingAsSingleSourceAndPreservesRunningCapabilities() {
        val waiting = PendingAwait(
            "wait-1",
            arguments = AwaitEventArguments("event", 5),
            timeoutAt = Instant.parse("2026-12-13T09:30:00Z"),
        )
        val core = AgentCoreView(
            state = AgentStateSnapshot(
                value = AgentStateValue.Running(AgentStateValue.AwaitPending(listOf(waiting))),
                pending = listOf(waiting),
                canResume = true,
                canCompact = true,
            ),
            settings = KodexAgentSettings(
                cwd = AgentCwd("env-1", "/repo"),
                runner = AgentRunnerSettings.Acp(Recorded.Current(LlmConfig.Acp("acp-1", emptyMap()))),
            ),
            settingsCommitIndex = 1L,
            previousSettingsCwd = null,
            pendingAsk = null,
            llmRequestMeta = null,
            latestResponseTpsSample = null,
            lastStreamInvalidatingIndex = null,
            lastCompactionIndex = null,
            activeTurnStart = null,
            updatedAt = null,
        )
        val serializer = AgentCoreView.serializer()
        val wire = BusinessJson.encode(serializer, core)
        val root = Json.parseToJsonElement(wire).jsonObject
        assertFalse("pending" in root, "AgentCoreView must not duplicate top-level pending: $wire")
        assertFalse("ask" in root, "AgentCoreView must not carry legacy ask field: $wire")
        assertTrue("pendingAsk" in root, "AgentCoreView must explicitly emit pendingAsk: $wire")
        assertTrue("pending" in root.getValue("state").jsonObject)
        val settingsNode = root.getValue("settings").jsonObject
        assertFalse("autoCompactionTokenLimit" in settingsNode)
        assertEquals(core, BusinessJson.decode(serializer, wire))
        for (legacyLimit in listOf(JsonPrimitive(50_000), JsonNull)) {
            val legacySettings = JsonObject(settingsNode + ("autoCompactionTokenLimit" to legacyLimit))
            assertEquals(core, BusinessJson.decode(serializer, JsonObject(root + ("settings" to legacySettings)).toString()))
        }
        val codexCore = core.copy(
            settings = core.settings.copy(
                runner = AgentRunnerSettings.Responses(
                    Recorded.Current(LlmConfig.Codex("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.High, tier = null)),
                ),
            ),
        )
        val codexWire = BusinessJson.encode(serializer, codexCore)
        val codexRoot = Json.parseToJsonElement(codexWire).jsonObject
        val codexSettings = codexRoot.getValue("settings").jsonObject
        val codexRunner = codexSettings.getValue("runner").jsonObject
        val codexProvider = codexRunner.getValue("providerConfig").jsonObject
        assertEquals(JsonPrimitive("codex"), codexProvider["family"])
        assertFalse("autoCompactionTokenLimit" in codexSettings)
        assertFalse("parallelToolCalls" in codexRunner)
        assertEquals(JsonPrimitive(true), codexRunner["allowParallelToolCalls"])
        assertEquals(codexCore, BusinessJson.decode(serializer, codexWire))
        for (allowParallel in listOf(true, false)) {
            val configuredCore = codexCore.copy(
                settings = codexCore.settings.copy(
                    runner = (codexCore.settings.runner as AgentRunnerSettings.Responses).copy(
                        parallelToolCalls = allowParallel,
                    ),
                ),
            )
            val snapshot: AgentSnapshotResult = AgentSnapshotResult.Core(
                head = TimelineHead(RevertClock(0L), 1L),
                core = configuredCore,
            )
            val snapWire = AgentBusinessRoutes.snapshot.encodeValue(snapshot)
            val snapRoot = Json.parseToJsonElement(snapWire).jsonObject
            val snapCore = snapRoot.getValue("core").jsonObject
            val snapSettings = snapCore.getValue("settings").jsonObject
            val snapRunner = snapSettings.getValue("runner").jsonObject
            assertFalse("parallelToolCalls" in snapRunner)
            assertEquals(JsonPrimitive(allowParallel), snapRunner["allowParallelToolCalls"])
            val decodedSnap = AgentBusinessRoutes.snapshot.decodeValue(snapWire.encodeToByteArray())
            assertEquals(snapshot, decodedSnap)
            assertEquals(
                allowParallel,
                assertIs<AgentRunnerSettings.Responses>(decodedSnap.core.settings.runner).parallelToolCalls,
            )

            for (legacyRunner in listOf(
                JsonObject((snapRunner - "allowParallelToolCalls") + ("parallelToolCalls" to JsonPrimitive(allowParallel))),
                JsonObject(snapRunner + ("parallelToolCalls" to JsonPrimitive(!allowParallel))),
            )) {
                val badSettings = JsonObject(snapSettings + ("runner" to legacyRunner))
                val badCore = JsonObject(snapCore + ("settings" to badSettings))
                val badSnap = JsonObject(snapRoot + ("core" to badCore)).toString()
                assertFailsWith<SerializationException> {
                    AgentBusinessRoutes.snapshot.decodeValue(badSnap.encodeToByteArray())
                }
                assertFailsWith<SerializationException> {
                    BusinessJson.decode(serializer, badCore.toString())
                }
            }
        }
        for (invalidProvider in listOf(
            """{"family":"unknown","providerId":"p-codex","model":"gpt-5","effort":"high"}""",
            """{"family":"codex","providerId":"p-codex","model":"gpt-5","effort":"high","tier":"default"}""",
            """{"family":"deepseek","providerId":"p-ds","model":"deepseek-chat","effort":"high","tier":"priority"}""",
        )) {
            val badRunner = JsonObject(codexRunner + ("providerConfig" to Json.parseToJsonElement(invalidProvider)))
            val badSettings = JsonObject(codexSettings + ("runner" to badRunner))
            assertFailsWith<SerializationException>(invalidProvider) {
                BusinessJson.decode(serializer, JsonObject(codexRoot + ("settings" to badSettings)).toString())
            }
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, JsonObject(root + ("pending" to JsonArray(emptyList()))).toString())
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, JsonObject(root - "pendingAsk").toString())
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, JsonObject((root - "pendingAsk") + ("ask" to JsonNull)).toString())
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, JsonObject(root + ("ask" to JsonNull)).toString())
        }

        val largeAskId = AskId(9_007_199_254_740_993L)
        val pendingEntry = AskUserEntry(
            askId = largeAskId,
            questions = RequestUserInputArgs(
                listOf(RequestUserInputQuestion("q1", "Header", "Question?")),
            ),
            createdAt = Instant.parse("2026-12-13T09:31:00Z"),
        )
        val pendingCore = core.copy(pendingAsk = pendingEntry)
        val pendingWire = BusinessJson.encode(serializer, pendingCore)
        val askIdWire = Json.parseToJsonElement(pendingWire).jsonObject
            .getValue("pendingAsk").jsonObject.getValue("ask_id").jsonPrimitive
        assertTrue(askIdWire.isString)
        assertEquals("9007199254740993", askIdWire.content)
        assertEquals(pendingCore, BusinessJson.decode(serializer, pendingWire))

        val answeredEntry = pendingEntry.copy(
            answer = AskUserAnswer(
                response = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes")))),
                answeredAt = Instant.parse("2026-12-13T09:32:00Z"),
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            core.copy(pendingAsk = answeredEntry)
        }
        val answeredEntryWire = BusinessJson.encode(AskUserEntry.serializer(), answeredEntry)
        val answeredCoreWire = JsonObject(root + ("pendingAsk" to Json.parseToJsonElement(answeredEntryWire))).toString()
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, answeredCoreWire)
        }

        val parkedCore = core.copy(
            state = AgentStateSnapshot(
                value = AgentStateValue.AwaitPending(listOf(waiting)),
                pending = listOf(waiting),
            ),
            pendingSnapshotIndex = 9_007_199_254_740_993L,
        )
        val parkedWire = BusinessJson.encode(serializer, parkedCore)
        val parkedIndexWire = Json.parseToJsonElement(parkedWire).jsonObject
            .getValue("pendingSnapshotIndex").jsonPrimitive
        assertTrue(parkedIndexWire.isString)
        assertEquals("9007199254740993", parkedIndexWire.content)
        assertEquals(parkedCore, BusinessJson.decode(serializer, parkedWire))

        val withoutPendingIndex = JsonObject(root - "pendingSnapshotIndex").toString()
        assertEquals(core, BusinessJson.decode(serializer, withoutPendingIndex))
    }

    @Test
    fun agentReadCommitsReencodesSettingsPayloadWithAllowParallelToolCalls() {
        val createdAt = Instant.parse("2027-01-02T00:00:00Z")
        val storedSamples = listOf(
            Triple(
                1L,
                """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env-1","path":"/repo"},"runner":{"type":"responses","providerConfig":{"providerId":"p-legacy","model":"gpt-5"},"parallelToolCalls":false}}""",
                true,
            ),
            Triple(
                2L,
                """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env-1","path":"/repo"},"runner":{"type":"responses","providerConfig":{"family":"codex","providerId":"p-codex","model":"gpt-5","effort":"medium"},"parallelToolCalls":true}}""",
                true,
            ),
            Triple(
                3L,
                """{"type":"Snapshot.LlmSettings","cwd":{"environmentId":"env-1","path":"/repo"},"runner":{"type":"responses","providerConfig":{"family":"codex","providerId":"p-codex","model":"gpt-5","effort":"medium"},"allowParallelToolCalls":false}}""",
                false,
            ),
        )
        val page = AgentCommitsPage(
            head = TimelineHead(RevertClock(0L), 3L),
            from = 1L,
            to = 3L,
            groups = storedSamples.map { (commitIndex, rawJson, _) ->
                val commit = CommitType.SnapshotLlmSettings.decodePayloadJson(rawJson)
                AgentCommitGroup(
                    commitIndex = commitIndex,
                    createdAt = createdAt,
                    commits = listOf(
                        AgentCommitPart(
                            partIndex = 0,
                            commitType = commit.commitType,
                            payload = commit.encodePayloadJsonElement(),
                        ),
                    ),
                )
            },
            hasMore = false,
        )
        val wire = AgentBusinessRoutes.readCommits.encodeValue(page)
        val decoded = AgentBusinessRoutes.readCommits.decodeValue(wire.encodeToByteArray())
        assertEquals(page, decoded)
        val wireGroups = Json.parseToJsonElement(wire).jsonObject.getValue("groups").jsonArray
        assertEquals(storedSamples.size, wireGroups.size)
        storedSamples.forEachIndexed { idx, (_, _, expectedAllow) ->
            val wireRunner = wireGroups[idx].jsonObject.getValue("commits").jsonArray.single().jsonObject
                .getValue("payload").jsonObject.getValue("runner").jsonObject
            assertFalse("parallelToolCalls" in wireRunner)
            assertEquals(JsonPrimitive(expectedAllow), wireRunner["allowParallelToolCalls"])

            val decodedRunner = decoded.groups[idx].commits.single().payload.jsonObject.getValue("runner").jsonObject
            assertFalse("parallelToolCalls" in decodedRunner)
            assertEquals(JsonPrimitive(expectedAllow), decodedRunner["allowParallelToolCalls"])
        }
    }

    @Test
    fun agentControlStopRequestEnforcesMutualExclusionAndRoundTrips() {
        val serializer = AgentControlStopRequest.serializer()
        val legacyIdle = AgentControlStopRequest()
        val legacyWire = """{"expectedLeaseId":null,"revertClock":null,"pendingSnapshotIndex":null}"""
        assertJsonEquals(legacyWire, BusinessJson.encode(serializer, legacyIdle))
        assertEquals(legacyIdle, BusinessJson.decode(serializer, legacyWire))
        assertEquals(legacyIdle, BusinessJson.decode(serializer, "{}"))
        assertEquals(legacyIdle, BusinessJson.decode(serializer, """{"expectedLeaseId":null}"""))

        val live = AgentControlStopRequest(expectedLeaseId = TurnLeaseId("lease-1"))
        val liveWire = """{"expectedLeaseId":"lease-1","revertClock":null,"pendingSnapshotIndex":null}"""
        assertJsonEquals(liveWire, BusinessJson.encode(serializer, live))
        assertEquals(live, BusinessJson.decode(serializer, liveWire))
        assertEquals(live, BusinessJson.decode(serializer, """{"expectedLeaseId":"lease-1"}"""))

        val parked = AgentControlStopRequest(
            revertClock = RevertClock(7L),
            pendingSnapshotIndex = 9_007_199_254_740_993L,
        )
        val parkedWire = """{"expectedLeaseId":null,"revertClock":"7","pendingSnapshotIndex":"9007199254740993"}"""
        assertJsonEquals(parkedWire, BusinessJson.encode(serializer, parked))
        assertEquals(parked, BusinessJson.decode(serializer, parkedWire))
        assertEquals(
            parked,
            BusinessJson.decode(serializer, """{"revertClock":"7","pendingSnapshotIndex":"9007199254740993"}"""),
        )

        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(revertClock = RevertClock(1L), pendingSnapshotIndex = null)
        }
        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(revertClock = null, pendingSnapshotIndex = 4L)
        }
        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(
                expectedLeaseId = TurnLeaseId("lease-1"),
                revertClock = RevertClock(1L),
                pendingSnapshotIndex = 4L,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(revertClock = RevertClock(1L), pendingSnapshotIndex = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(revertClock = RevertClock(1L), pendingSnapshotIndex = -3L)
        }

        for (invalidWire in listOf(
            """{"revertClock":"1"}""",
            """{"pendingSnapshotIndex":"4"}""",
            """{"expectedLeaseId":"lease-1","revertClock":"1","pendingSnapshotIndex":"4"}""",
            """{"revertClock":"1","pendingSnapshotIndex":"0"}""",
            """{"revertClock":"1","pendingSnapshotIndex":"-3"}""",
        )) {
            assertFailsWith<SerializationException>(invalidWire) {
                BusinessJson.decode(serializer, invalidWire)
            }
        }

        val route = StatelessAgentRoutes.stop
        val wireTags = mapOf(
            StopResult.Requested to "Requested",
            StopResult.AlreadyRequested to "AlreadyRequested",
            StopResult.NoActiveLease to "NoActiveLease",
            StopResult.LeaseChanged to "LeaseChanged",
            StopResult.SettledParked to "SettledParked",
            StopResult.TargetChanged to "TargetChanged",
            StopResult.NoActiveWork to "NoActiveWork",
        )
        assertEquals(StopResult.entries.toSet(), wireTags.keys)
        for ((value, wire) in wireTags) {
            val expected = "\"$wire\""
            assertJsonEquals(expected, route.encodeValue(value))
            assertEquals(value, route.decodeValue(expected.encodeToByteArray()))
        }
    }

    @Test
    fun r5ObservationRoutesAndFramesEnforceContract() {
        assertEquals(listOf("A52", "A72", "A53"), StatelessAgentRoutes.subscriptions.map { it.id })
        assertEquals("/agents/{agentId}/controls/changes", StatelessAgentRoutes.controlsSnapshot.relativePath)
        assertEquals(BusinessScope.LiveAgent, StatelessAgentRoutes.controlsSnapshot.scope)
        assertEquals("/agents/{agentId}/state/changes", StatelessAgentRoutes.agentState.relativePath)
        assertEquals(BusinessScope.AgentState, StatelessAgentRoutes.agentState.scope)

        assertEquals("G168", GlobalBusinessRoutes.workspaceStateChanges.id)
        assertEquals("/session-catalog/state/changes", GlobalBusinessRoutes.workspaceStateChanges.relativePath)
        assertEquals(BusinessScope.PersonalCatalog, GlobalBusinessRoutes.workspaceStateChanges.scope)
        assertEquals(BusinessHttpMethod.POST, GlobalBusinessRoutes.workspaceStateChanges.method)
        assertTrue(GlobalBusinessRoutes.workspaceStateChanges in GlobalBusinessRoutes.all)
        assertTrue(GlobalBusinessRoutes.all.none { it.id == "G87" || it.id == "G146" })

        val largeRev = 9_007_199_254_740_993L
        for ((rev, revWire) in listOf(
            AcpOptionsRevision.Available("bridge-1", largeRev) to
                """{"type":"available","bridgeId":"bridge-1","configRev":"9007199254740993"}""",
            AcpOptionsRevision.Unbound to """{"type":"unbound"}""",
            AcpOptionsRevision.Unavailable to """{"type":"unavailable"}""",
        )) {
            val frame = AgentDetailFrame(
                controls = emptyList(),
                queueVersion = largeRev,
                internalActiveOrReserved = true,
                retainedOrClaimed = false,
                acpOptionsRevision = rev,
            )
            val wire = """{"controls":[],"queueVersion":"9007199254740993","internalActiveOrReserved":true,"retainedOrClaimed":false,"acpOptionsRevision":$revWire}"""
            assertJsonEquals(wire, StatelessAgentRoutes.controlsSnapshot.encodeValue(frame))
            assertEquals(frame, StatelessAgentRoutes.controlsSnapshot.decodeValue(wire.encodeToByteArray()))
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                AgentDetailFrame.serializer(),
                """{"controls":[],"queueVersion":"1","internalActiveOrReserved":false,"retainedOrClaimed":false}""",
            )
        }

        val tenantId = TenantId("00000000-0000-0000-0000-000000000002")
        val userId = UserId("00000000-0000-0000-0000-000000000001")
        val identity = AgentIdentity(tenantId, userId, AgentId(7), AgentId(7), parentAgentId = null)
        val deletedFrame: AgentStateFrame = AgentStateFrame.Deleted(identity)
        val deletedWire = """{"type":"deleted","target":{"tenantId":"${tenantId.value}","ownerUserId":"${userId.value}","agentId":7,"rootAgentId":7,"parentAgentId":null}}"""
        assertJsonEquals(deletedWire, StatelessAgentRoutes.agentState.encodeValue(deletedFrame))
        assertEquals(deletedFrame, StatelessAgentRoutes.agentState.decodeValue(deletedWire.encodeToByteArray()))
        val childrenFrame: AgentStateFrame = AgentStateFrame.ChildrenChanged(AgentId(7))
        val childrenWire = """{"type":"children_changed","parentAgentId":7}"""
        assertJsonEquals(childrenWire, StatelessAgentRoutes.agentState.encodeValue(childrenFrame))
        assertEquals(childrenFrame, StatelessAgentRoutes.agentState.decodeValue(childrenWire.encodeToByteArray()))

        val reqSer = WorkspaceSubscribeRequest.serializer()
        val freshReq = WorkspaceSubscribeRequest()
        assertJsonEquals("""{"cursor":null}""", BusinessJson.encode(reqSer, freshReq))
        assertEquals(freshReq, BusinessJson.decode(reqSer, """{"cursor":null}"""))
        val resumeReq = WorkspaceSubscribeRequest(ObservationCursor("stream-1", largeRev))
        val resumeReqWire = """{"cursor":{"streamId":"stream-1","offset":"9007199254740993"}}"""
        assertJsonEquals(resumeReqWire, BusinessJson.encode(reqSer, resumeReq))
        assertEquals(resumeReq, BusinessJson.decode(reqSer, resumeReqWire))
        assertFailsWith<SerializationException> {
            BusinessJson.decode(reqSer, """{"cursor":null,"owner":{"tenantId":"${tenantId.value}","ownerUserId":"${userId.value}"}}""")
        }

        val resyncFrame: WorkspaceFrame = WorkspaceFrame.Resync(ProjectionOwner(tenantId, userId), ProjectionResyncReason.ReplayUnavailable)
        val resyncWire = """{"type":"resync","owner":{"tenantId":"${tenantId.value}","ownerUserId":"${userId.value}"},"reason":"replay_unavailable"}"""
        assertJsonEquals(resyncWire, GlobalBusinessRoutes.workspaceStateChanges.encodeValue(resyncFrame))
        assertEquals(resyncFrame, GlobalBusinessRoutes.workspaceStateChanges.decodeValue(resyncWire.encodeToByteArray()))
    }

    private fun assertJsonEquals(expected: String, actual: String) {
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(actual))
    }
}
