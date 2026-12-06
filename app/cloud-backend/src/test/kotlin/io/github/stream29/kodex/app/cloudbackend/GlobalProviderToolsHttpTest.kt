package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.server.GlobalProviderTools
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertContains
import kotlin.test.assertEquals

val globalProviderToolsHttpTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("G75/G76 route operator and live CLI requests without an Agent target; reject daemon credentials at admission") {
        val calls = ConcurrentLinkedQueue<String>()
        val nonces = ConcurrentHashMap.newKeySet<String>()
        val provider = object : GlobalProviderTools {
            override suspend fun runGlobalWebSearch(commands: SearchCommands, model: String?): SearchResponse {
                calls += "search:${commands.searchQuery?.single()?.q}:$model"
                return SearchResponse(output = "search result")
            }

            override suspend fun generateGlobalImage(arguments: ImageGenToolArguments): GeneratedImagePayload {
                calls += "image:${arguments.prompt}"
                return GeneratedImagePayload(base64 = "AQID")
            }
        }
        val cliHost = AgentCliHostKey(AgentId(42), "current", EnvironmentId("dev"), ConnectionGeneration(1L))
        val acpHost = AcpCliHostKey(AcpSessionId(7), "bridge", EnvironmentId("dev"), ConnectionGeneration(1L))
        coroutineScope {
            val subscriptions = CloudBusinessSubscriptions(this, CloudBackendServerConfig())
            try {
                testApplication {
                    application {
                        routing {
                            installCloudBusinessRoutes(
                                authentication = { call ->
                                    when (call.request.headers[HttpHeaders.Authorization]) {
                                        "Bearer operator" -> CloudBusinessIdentity(BusinessCaller.OperatorBearer)
                                        "Bearer browser-fixture" -> CloudBusinessIdentity(BusinessCaller.OperatorCookie)
                                        "Bearer cli" -> CloudBusinessIdentity(
                                            BusinessCaller.AgentCli,
                                            BusinessCredential(BusinessCredentialKey.AgentCli("fixture-cli"), null, null) { true },
                                            host = cliHost,
                                        )
                                        "Bearer acp" -> CloudBusinessIdentity(
                                            BusinessCaller.AcpCli,
                                            BusinessCredential(BusinessCredentialKey.AcpCli("fixture-acp"), null, null) { true },
                                            acpHost = acpHost,
                                        )
                                        "Bearer env" -> CloudBusinessIdentity(BusinessCaller.EnvironmentAgent)
                                        else -> CloudBusinessIdentity(BusinessCaller.Unauthenticated)
                                    }
                                },
                                subscriptions = subscriptions,
                                commandAdmission = { header -> check(nonces.add(checkNotNull(header?.singleOrNull()))) },
                                legacy = { _, _ -> error("Global provider tools must not open an Agent RPC") },
                                observe = {},
                            ) { registerGlobalProviderTools(provider) }
                        }
                    }
                    for ((token, model) in listOf("operator" to null, "cli" to "custom", "acp" to "acp-model", "browser-fixture" to null)) {
                        withBearerBusinessHttpClient("http://localhost", token, { configure -> createClient { configure(this) } }) { http ->
                            val global = httpGlobalBusiness(http, httpOAuthAttemptBusiness(http))
                            assertEquals(SearchResponse(output = "search result"),
                                global.runGlobalWebSearch(SearchCommands(searchQuery = listOf(SearchQuery(q = "Kotlin"))), model))
                            assertEquals(GeneratedImagePayload(base64 = "AQID"),
                                global.generateGlobalImage(ImageGenToolArguments(prompt = "landscape")))
                        }
                    }
                    for (route in listOf(GlobalBusinessRoutes.runGlobalWebSearch, GlobalBusinessRoutes.generateGlobalImage)) {
                        val denied = client.post(route.pathTemplate) { header(HttpHeaders.Authorization, "Bearer env") }
                        assertEquals(HttpStatusCode.Forbidden, denied.status)
                        assertContains(denied.bodyAsText(), BusinessErrorCode.FORBIDDEN.name)
                        assertEquals(HttpStatusCode.Unauthorized, client.post(route.pathTemplate).status)
                    }
                    assertEquals(8, nonces.size)
                    assertEquals(listOf(
                        "search:Kotlin:null", "image:landscape", "search:Kotlin:custom", "image:landscape",
                        "search:Kotlin:acp-model", "image:landscape", "search:Kotlin:null", "image:landscape",
                    ), calls.toList())
                }
            } finally {
                subscriptions.stop()
            }
        }
    }
}
