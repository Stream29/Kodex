@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.openai.modelcatalog

import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelServiceTier
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue



private fun authenticated(id: String, token: String = id): ProviderCatalogConfig = ProviderCatalogConfig(
    "test", ProviderTarget("https://example.invalid", token, id, protocol = OpenAiResponsesProtocol.ChatGptOAuth),
    enrichWithBuiltIn = false,
)

private fun remoteModel(ultrafast: Boolean = false, slug: String = "gpt-6.1-sol"): ModelInfo =
    ModelInfo(
        slug = OpenAiModelId(slug),
        displayName = slug,
        serviceTiers = if (ultrafast) {
            listOf(ModelServiceTier("ultrafast", "Ultrafast", "Remote capability"))
        } else {
            emptyList()
        },
    )

val authenticatedModelCatalogTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("login and account switches refresh tiers without reopening the catalog") {
        runTest {
            val auth = MutableStateFlow(authenticated("lite"))
            var calls = 0
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    calls++
                    val account = auth.value.target.chatGptAccountId
                    OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf(remoteModel(ultrafast = account == "max"))))
                }
            }
            val catalog = backgroundScope.ownedProviderModelCatalog(client, auth)
            try {
                runCurrent()
                assertEquals(listOf(ServiceTier.Default), catalog.models.value.single().availableServiceTiers())
                auth.value = authenticated("max")
                runCurrent()
                assertEquals(
                    listOf(ServiceTier.Default, ServiceTier.Ultrafast),
                    catalog.models.value.single().availableServiceTiers(),
                )
                auth.value = authenticated("lite")
                runCurrent()
                assertEquals(listOf(ServiceTier.Default), catalog.models.value.single().availableServiceTiers())
                assertEquals(3, calls)
            } finally {
                catalog.close()
            }
        }
    }

    test("mapLatest cancels the previous account request and publishes the new catalog") {
        runTest {
            val auth = MutableStateFlow(authenticated("old"))
            val cancelled = CompletableDeferred<Unit>()
            val fresh = listOf(remoteModel(ultrafast = true))
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    if (auth.value.target.chatGptAccountId == "old") {
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                    OpenAiModelCatalogFetchResult.Success(ModelsResponse(fresh))
                }
            }
            val catalog = backgroundScope.ownedProviderModelCatalog(client, auth)
            try {
                runCurrent()
                auth.value = authenticated("new")
                runCurrent()
                assertTrue(cancelled.isCompleted)
                assertEquals(fresh, catalog.models.value)
            } finally {
                catalog.close()
            }
        }
    }

    test("an obsolete request that returns after cancellation cannot publish its result") {
        runTest {
            val auth = MutableStateFlow(authenticated("old"))
            val releaseOld = CompletableDeferred<Unit>()
            val cancellationSeen = CompletableDeferred<Unit>()
            val old = listOf(remoteModel(slug = "obsolete-account"))
            val fresh = listOf(remoteModel(ultrafast = true))
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    if (auth.value.target.chatGptAccountId == "old") {
                        try {
                            awaitCancellation()
                        } catch (_: CancellationException) {
                            cancellationSeen.complete(Unit)
                            withContext(NonCancellable) { releaseOld.await() }
                        }
                        OpenAiModelCatalogFetchResult.Success(ModelsResponse(old))
                    } else {
                        OpenAiModelCatalogFetchResult.Success(ModelsResponse(fresh))
                    }
                }
            }
            val catalog = backgroundScope.ownedProviderModelCatalog(client, auth)
            val observed = mutableListOf<List<ModelInfo>>()
            backgroundScope.launch { catalog.models.collect { observed += it } }
            try {
                runCurrent()
                auth.value = authenticated("new")
                runCurrent()
                assertTrue(cancellationSeen.isCompleted)
                releaseOld.complete(Unit)
                runCurrent()
                assertEquals(fresh, catalog.models.value)
                assertFalse(old in observed)
            } finally {
                releaseOld.complete(Unit)
                catalog.close()
            }
        }
    }

    test("failure retains only the same account snapshot and does not end auth observation") {
        runTest {
            val auth = MutableStateFlow(authenticated("first"))
            val first = listOf(remoteModel(slug = "first-account"))
            val second = listOf(remoteModel(ultrafast = true))
            val nextFailure = CompletableDeferred<Unit>()
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    val credentials = auth.value.target
                    when (credentials.bearerToken) {
                        "first" -> OpenAiModelCatalogFetchResult.Success(ModelsResponse(first))
                        "same-account-refresh" -> OpenAiModelCatalogFetchResult.HttpFailure(403)
                        "new-account-failure" -> {
                            nextFailure.await()
                            OpenAiModelCatalogFetchResult.HttpFailure(403)
                        }
                        else -> OpenAiModelCatalogFetchResult.Success(ModelsResponse(second))
                    }
                }
            }
            val catalog = backgroundScope.ownedProviderModelCatalog(client, auth)
            try {
                runCurrent()
                assertEquals(first, catalog.models.value)
                auth.value = authenticated("first", "same-account-refresh")
                runCurrent()
                assertEquals(first, catalog.models.value)
                auth.value = authenticated("second", "new-account-failure")
                runCurrent()
                assertEquals(BuiltInModelCatalog, catalog.models.value)
                nextFailure.complete(Unit)
                runCurrent()
                assertEquals(BuiltInModelCatalog, catalog.models.value)
                auth.value = authenticated("second", "recovered")
                runCurrent()
                assertEquals(second, catalog.models.value)
            } finally {
                nextFailure.complete(Unit)
                catalog.close()
            }
        }
    }

    test("closing the catalog cancels its active request and stops authentication observation") {
        runTest {
            val auth = MutableStateFlow(authenticated("first"))
            val cancelled = CompletableDeferred<Unit>()
            var calls = 0
            val client = mockOpenAiClient {
                fetchModelCatalog {
                    calls++
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            }
            val catalog = backgroundScope.ownedProviderModelCatalog(client, auth)
            try {
                runCurrent()
                catalog.close()
                runCurrent()
                assertTrue(cancelled.isCompleted)
                auth.value = authenticated("second")
                runCurrent()
                assertEquals(1, calls)
            } finally {
                catalog.close()
            }
        }
    }
}
