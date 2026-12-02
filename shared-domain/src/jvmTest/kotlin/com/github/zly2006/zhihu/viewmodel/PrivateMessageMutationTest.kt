/*
 * Zhihu++ - Free & Ad-Free Zhihu client for all platforms.
 * Copyright (C) 2024-2026, zly2006 <i@zly2006.me>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation (version 3 only).
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.github.zly2006.zhihu.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.zly2006.zhihu.account.ZhihuAccountProfileSnapshot
import com.github.zly2006.zhihu.account.ZhihuAccountSession
import com.github.zly2006.zhihu.account.ZhihuAccountStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock

@OptIn(ExperimentalCoroutinesApi::class)
class PrivateMessageMutationTest {
    @Test
    fun peerFailureDoesNotCancelDelayedMessagesOrSwallowCancellation() = withFixture {
        for (failure in listOf(IllegalStateException("peer unavailable"), CancellationException("peer cancelled"))) {
            peerReadFailure = failure
            val peerGate = Gate().also { peerReadGate = it }
            val messageGate = Gate().also { messageReadGate = it }
            val model = messages()
            model.loadFor(environment)
            val loading = model.viewModelScope.coroutineContext.job.children
                .single()
            scope.advanceUntilIdle()
            assertTrue(peerGate.started.isCompleted)
            assertTrue(messageGate.started.isCompleted)
            peerGate.release.complete(Unit)
            scope.advanceUntilIdle()
            assertTrue(model.isLoading)
            assertTrue(model.allData.isEmpty())
            messageGate.release.complete(Unit)
            scope.advanceUntilIdle()
            assertEquals("message-1", model.allData.single().id)
            assertNull(model.peer)
            assertNull(model.errorMessage)
            assertFalse(model.isLoading)
            assertTrue(loading.isCompleted)
            assertEquals(failure is CancellationException, loading.isCancelled)
        }

        peerReadFailure = null
        messageData = "invalid-json"
        val failedPage = messages()
        failedPage.loadFor(environment)
        scope.advanceUntilIdle()
        assertTrue(failedPage.allData.isEmpty())
        assertNotNull(failedPage.errorMessage)
        assertFalse(failedPage.isLoading)
    }

    @Test
    fun supportedMessagesRequireConfirmedBusinessResultsAndPlainWithdrawForm() = withFixture {
        val model = messages()
        model.loadFor(environment)
        scope.advanceUntilIdle()
        val message = model.allData.single()
        assertTrue(message.copy(createdTime = now - 120).canWithdraw("self", now))
        assertFalse(message.copy(createdTime = now - 121).canWithdraw("self", now))
        assertTrue(message.copy(createdTime = now * 1_000).canWithdraw("self", now))
        assertFalse(message.canWithdraw("other", now))
        assertFalse(message.copy(id = "").canDelete)
        assertFalse(message.copy(type = "risk_tip").canDelete)
        assertFalse(message.copy(contentType = 3).canDelete)
        assertFalse(message.copy(isCanceled = true).canDelete)

        mutationBody = """{"success":true}"""
        assertFalse(model.deleteMessage(message, environment))
        assertSame(message, model.allData.single())
        assertNotNull(model.mutationError)
        val deletion = writes.single()
        assertEquals(HttpMethod.Delete, deletion.method)
        assertEquals("/messages/message-1", deletion.url.encodedPath)
        assertEquals("", deletion.bodyText())

        mutationBody = """{"success":false,"content":"rejected"}"""
        assertFalse(model.withdrawMessage(message, environment))
        assertSame(message, model.allData.single())
        mutationBody = """{"success":true,"error":{"message":"rejected"}}"""
        assertFalse(model.withdrawMessage(message, environment))
        assertSame(message, model.allData.single())
        mutationBody = """{"success":true,"content":null}"""
        assertTrue(model.withdrawMessage(message, environment))
        val withdrawn = model.allData.single()
        assertTrue(withdrawn.isCanceled)
        assertNull(model.mutationError)
        assertFalse(model.isMutating)
        val withdrawal = writes.last()
        assertEquals(HttpMethod.Post, withdrawal.method)
        assertEquals("/messages/actions/cancel", withdrawal.url.encodedPath)
        assertEquals("message_id=message-1", withdrawal.bodyText())
        assertTrue(
            withdrawal.body.contentType
                .toString()
                .startsWith("application/x-www-form-urlencoded"),
        )
        writes.forEach {
            assertEquals("api.zhihu.com", it.url.host)
            assertEquals("101_1_1.0", it.headers["X-Zse-93"])
            assertNotNull(it.headers["X-Zse-96"])
            assertTrue(it.headers[HttpHeaders.Cookie].orEmpty().contains("z_c0=synthetic-self"))
        }
    }

    @Test
    fun latePollingAndRefreshCannotRestoreDeletedOrWithdrawnMessages() = withFixture {
        val model = messages()
        model.loadFor(environment)
        scope.advanceUntilIdle()
        val message = model.allData.single()
        val gate = Gate()
        messageReadGate = gate
        val polling = scope.async { model.refreshLatest(environment) }
        gate.started.await()
        mutationBody = """{"is_deleted":true}"""
        assertTrue(model.deleteMessage(message, environment))
        gate.release.complete(Unit)
        polling.await()
        assertTrue(model.allData.isEmpty())
        model.refresh(environment)
        scope.advanceUntilIdle()
        assertTrue(model.allData.isEmpty())

        messageData = messageJson("message-2")
        model.refresh(environment)
        scope.advanceUntilIdle()
        val second = model.allData.single()
        val refreshGate = Gate()
        messageReadGate = refreshGate
        model.refresh(environment)
        refreshGate.started.await()
        mutationBody = """{"success":true,"content":"withdrawn confirmation"}"""
        assertTrue(model.withdrawMessage(second, environment))
        refreshGate.release.complete(Unit)
        scope.advanceUntilIdle()
        assertTrue(model.allData.single().isCanceled)
        assertEquals("withdrawn confirmation", model.allData.single().content)
        model.refreshLatest(environment)
        assertEquals("withdrawn confirmation", model.allData.single().content)
    }

    @Test
    fun cancelledOrOldAccountMutationsKeepCurrentRowsAndRejectOldConfirmations() = withFixture {
        val model = messages()
        model.loadFor(environment)
        scope.advanceUntilIdle()
        val oldMessage = model.allData.single()
        mutationBody = """{"is_deleted":true}"""
        val cancelledGate = Gate()
        mutationGate = cancelledGate
        val cancelled = scope.async { model.deleteMessage(oldMessage, environment) }
        cancelledGate.started.await()
        assertTrue(model.isMutating)
        assertFalse(model.deleteMessage(oldMessage, environment))
        cancelled.cancelAndJoin()
        cancelledGate.release.complete(Unit)
        assertSame(oldMessage, model.allData.single())
        assertFalse(model.isMutating)
        assertNull(model.mutationError)

        val oldRequestGate = Gate()
        mutationGate = oldRequestGate
        val oldRequest = scope.async { model.deleteMessage(oldMessage, environment) }
        oldRequestGate.started.await()
        store.save(session("other"))
        model.loadFor(environment)
        scope.advanceUntilIdle()
        oldRequestGate.release.complete(Unit)
        oldRequest.join()
        val currentMessage = model.allData.single()
        assertEquals(oldMessage.id, currentMessage.id)
        assertFalse(currentMessage === oldMessage)
        assertFalse(model.deleteMessage(oldMessage, environment))
        assertFalse(model.withdrawMessage(currentMessage, environment))
        assertSame(currentMessage, model.allData.single())
        assertFalse(model.isMutating)
        assertEquals(2, writes.size)
        assertTrue(writes.all { it.headers[HttpHeaders.Cookie].orEmpty().contains("z_c0=synthetic-self") })
    }

    @Test
    fun conversationDeletesObjectIdButOnlyFiltersReadsStartedBeforeDeletion() = withFixture {
        val model = NotificationViewModel().also { models += it }
        model.loadFor(environment)
        scope.advanceUntilIdle()
        val conversation = model.allData.single()
        assertTrue(conversation.canDeleteConversation)
        mutationBody = """{"error":{"message":"rejected"}}"""
        assertFalse(model.deleteConversation(conversation, environment))
        assertSame(conversation, model.allData.single())
        val gate = Gate()
        notificationReadGate = gate
        model.refresh(environment)
        gate.started.await()
        mutationBody = ""
        mutationStatus = HttpStatusCode.NoContent
        assertTrue(model.deleteConversation(conversation, environment))
        assertNull(model.deletingConversationId)
        gate.release.complete(Unit)
        scope.advanceUntilIdle()
        assertTrue(model.allData.isEmpty())
        notificationData = conversationJson("new message")
        model.refresh(environment)
        scope.advanceUntilIdle()
        assertEquals(
            "new message",
            model.allData
                .single()
                .content
                ?.text,
        )
        assertFalse(model.deleteConversation(conversation, environment))
        writes.forEach {
            assertEquals(HttpMethod.Delete, it.method)
            assertEquals("/notifications/v3/object/object-1", it.url.encodedPath)
            assertEquals("", it.bodyText())
            assertTrue(it.url.parameters.isEmpty())
        }
    }

    private fun withFixture(test: suspend Fixture.() -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val fixture = Fixture(this)
        try {
            fixture.test()
        } finally {
            fixture.models.forEach { it.viewModelScope.cancel() }
            fixture.store.close()
            Dispatchers.resetMain()
        }
    }

    private class Gate {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun await() {
            started.complete(Unit)
            release.await()
        }
    }

    private class Fixture(
        val scope: TestScope,
    ) {
        val now = Clock.System.now().epochSeconds
        val models = mutableListOf<ViewModel>()
        val writes = mutableListOf<HttpRequestData>()
        var messageData = messageJson("message-1")
        var notificationData = conversationJson("old message")
        var mutationBody = "{}"
        var mutationStatus = HttpStatusCode.OK
        var peerReadFailure: Exception? = null
        var peerReadGate: Gate? = null
        var messageReadGate: Gate? = null
        var notificationReadGate: Gate? = null
        var mutationGate: Gate? = null
        private val engine = MockEngine.create {
            dispatcher = StandardTestDispatcher(scope.testScheduler)
            addHandler { request ->
                val headers = headersOf(HttpHeaders.ContentType, "application/json")
                if (request.method != HttpMethod.Get) {
                    writes += request
                    val response = mutationBody
                    val status = mutationStatus
                    val gate = mutationGate.also { mutationGate = null }
                    gate?.await()
                    respond(response, status, headers)
                } else {
                    when (request.url.encodedPath) {
                        "/messages/user/peer" -> {
                            val gate = peerReadGate.also { peerReadGate = null }
                            gate?.await()
                            peerReadFailure?.let { throw it }
                            respond("""{"id":"peer","name":"Peer"}""", headers = headers)
                        }
                        "/messages" -> {
                            val data = messageData
                            val gate = messageReadGate.also { messageReadGate = null }
                            gate?.await()
                            respond(page(data), headers = headers)
                        }
                        "/notifications/v3/message/v3" -> {
                            val data = notificationData
                            val gate = notificationReadGate.also { notificationReadGate = null }
                            gate?.await()
                            respond(page(data), headers = headers)
                        }
                        else -> error("Unexpected fixture request: ${request.url.encodedPath}")
                    }
                }
            }
        }
        val store = ZhihuAccountStore(null, engine).apply { save(session("self")) }
        val environment = object : PaginationEnvironment {
            override val accountClient get() = store.client

            override suspend fun handleFetchFailure(tag: String?, error: Exception) = Unit
        }

        fun messages() = PrivateMessageViewModel("peer").also { models += it }

        fun messageJson(id: String) = """{"id":"$id","type":"message","content_type":0,"content":"original","created_time":$now,"sender":{"id":"self"},"receiver":{"id":"peer"},"is_canceled":false}"""
    }

    private companion object {
        fun session(id: String) = ZhihuAccountSession(
            login = true,
            username = id,
            profile = ZhihuAccountProfileSnapshot(id = id, name = id),
            cookies = mutableMapOf("z_c0" to "synthetic-$id", "d_c0" to "synthetic-device"),
        )

        fun page(data: String) = """{"data":[$data],"paging":{"is_end":true,"next":""}}"""

        fun conversationJson(text: String) = """{"id":"object-1","unique_id":"unique-1","type":"message","content":{"text":"$text","target_link":"https://www.zhihu.com/inbox/peer"}}"""

        fun HttpRequestData.bodyText(): String = when (val content = body) {
            is OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
            is OutgoingContent.NoContent -> ""
            else -> error("Unexpected request body")
        }
    }
}
