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

package com.github.zly2006.zhihu.viewmodel.comment

import androidx.lifecycle.viewModelScope
import com.github.zly2006.zhihu.data.CommentSortOrder
import com.github.zly2006.zhihu.data.SegmentInfoMeta
import com.github.zly2006.zhihu.data.SegmentInfoParagraph
import com.github.zly2006.zhihu.data.ZhihuJson
import com.github.zly2006.zhihu.navigation.Article
import com.github.zly2006.zhihu.navigation.ArticleType
import com.github.zly2006.zhihu.navigation.SegmentCommentHolder
import com.github.zly2006.zhihu.util.SegmentHighlightSpan
import com.github.zly2006.zhihu.viewmodel.ArticleViewModel
import com.github.zly2006.zhihu.viewmodel.PaginationEnvironment
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.jsonPrimitive

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RootCommentViewModelTest {
    @Test
    fun sentenceTotalReusesWholeResourceCountsPerClientWithoutWalkingPages() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val target = Article(type = ArticleType.Article, id = 123)
        val span = SegmentHighlightSpan("有评论的句子", SegmentInfoMeta(listOf("A"), commentCount = 18), contentId = "123", contentType = "article")
        val normal = RootCommentViewModel(target, commentSegments = { mapOf("A" to span) })
        val otherPanel = RootCommentViewModel(target)
        val sentences = RootCommentViewModel(target, sentenceOnly = true)
        val gate = CompletableDeferred<Unit>()
        val path = "/api/v4/comment_v5/articles/123"
        val requests = mutableListOf<Url>()
        var rootCounts = """{"total_counts":81}"""
        val client = commentClient(dispatcher) { request ->
            requests += request.url
            val params = request.url.parameters
            val body = when (request.url.encodedPath) {
                "$path/root_comment" -> {
                    assertNull(params["limit"])
                    assertEquals(normal.include, params["include"])
                    """{"counts":$rootCounts,"data":[],"paging":{"is_end":true}}"""
                }
                "$path/segment_comment" -> {
                    assertEquals("score", params["order_by"])
                    assertEquals("", params["offset"])
                    assertNull(params["segment_id"])
                    when (params["limit"]) {
                        "1" -> {
                            gate.await()
                            """{"counts":{"total_counts":24},"paging":{"is_end":false,"totals":90,"next":"unused"}}"""
                        }
                        "20" -> """{"counts":{"total_counts":9},"data":[${pagingComment("one", "A")}],"paging":{"is_end":true,"totals":1}}"""
                        else -> error("错误页长 ${request.url}")
                    }
                }
                else -> error("不应发起请求 ${request.url}")
            }
            respond(body, headers = jsonHeaders)
        }
        val noCountsRequests = mutableListOf<Url>()
        val outsideLists = listOf("https://www.zhihu.com/api/v4/comment_v5/comment/123", "https://example.invalid$path/root_comment")
        val noCountsClient = commentClient(dispatcher, outsideLists) { request ->
            noCountsRequests += request.url
            respond("""{"data":[],"paging":{"is_end":true,"totals":70}}""", headers = jsonHeaders)
        }
        var current = client
        val environment = commentEnvironment { current }
        try {
            normal.loadMore(environment)
            advanceUntilIdle()
            assertTrue(normal.hasKnownSentenceComments)
            assertNull(normal.sentenceCommentCount)
            assertEquals(18, normal.sentenceCommentLowerBound)
            assertEquals(81, normal.totalCommentCount)
            assertEquals(listOf("$path/root_comment", "$path/segment_comment"), requests.map(Url::encodedPath))
            assertEquals("1", requests.last().parameters["limit"], "正文片段不能取代普通首屏的整篇计数补读")
            otherPanel.loadMore(environment)
            advanceUntilIdle()
            assertEquals(3, requests.size, "第二个面板仅读自己的根页，共享在途补读")
            rootCounts = """{"segment_comment_counts":0}"""
            normal.refresh(environment)
            advanceUntilIdle()
            assertNull(normal.sentenceCommentCount, "正文已有句评，冲突的根 0 不能取消在途整篇补读")
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(24, normal.sentenceCommentCount, "只读整篇计数，不跟随补读页的 next")
            assertEquals(24, otherPanel.sentenceCommentCount)

            sentences.loadMore(environment)
            advanceUntilIdle()
            assertEquals(24, normal.sentenceCommentCount, "整篇列表的 9 低于下界，不能覆盖可靠总数")
            normal.refresh(environment)
            advanceUntilIdle()
            assertEquals(24, sentences.sentenceCommentCount, "已知句评非空时，根 0 不能盖过整篇计数")
            rootCounts = "{}"
            normal.changeSortOrder(CommentSortOrder.TIME, environment)
            advanceUntilIdle()
            assertEquals(24, normal.sentenceCommentCount, "同账号排序页漏字段不应丢弃已确认的整篇计数")
            assertEquals(listOf("score", "1", "score", "score", "20", "score", "ts"), requests.map { it.parameters["limit"] ?: it.parameters["order_by"] })

            current = noCountsClient
            normal.commentSegments = { emptyMap() }
            normal.loadMore(environment)
            advanceUntilIdle()
            assertNull(normal.sentenceCommentCount, "新客户端没有官方计数，不能沿用旧账号总数或 paging.totals")
            assertEquals(0, normal.sentenceCommentLowerBound, "上个客户端已读句评与段计数不能泄漏")
            assertEquals(listOf("$path/root_comment", "$path/segment_comment"), noCountsRequests.map(Url::encodedPath))
            assertEquals("1", noCountsRequests.last().parameters["limit"])

            outsideLists.forEach { assertNotNull(environment.fetchJson(it, include = "")) }
            assertEquals(outsideLists, noCountsRequests.drop(2).map(Url::toString))
        } finally {
            gate.complete(Unit)
            listOf(normal, otherPanel, sentences).forEach { it.viewModelScope.cancel() }
            client.close()
            noCountsClient.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun inFlightSentencePageProvidesTheTotalWithoutAnotherRequest() = checkConcurrentWholePage(probeFirst = false)

    @Test
    fun successfulWholePageWithoutCountIsNotReadAgain() = checkConcurrentWholePage(probeFirst = false, wholeCount = null)

    @Test
    fun earlierProbeCannotOverwriteANewerWholePageCount() = checkConcurrentWholePage(probeFirst = true)

    private fun checkConcurrentWholePage(probeFirst: Boolean, wholeCount: Int? = 5) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val target = Article(type = ArticleType.Answer, id = 123)
        val normal = RootCommentViewModel(target)
        val sentences = RootCommentViewModel(target, sentenceOnly = true)
        val gate = CompletableDeferred<Unit>()
        val requests = mutableListOf<Url>()
        val root = "/api/v4/comment_v5/answers/123/root_comment"
        val whole = "/api/v4/comment_v5/answers/123/segment_comment"
        val client = commentClient(dispatcher) { request ->
            val url = request.url
            requests += url
            assertTrue(url.encodedPath == root || url.encodedPath == whole)
            if (url.parameters["cursor"] != null) {
                return@commentClient respond("""{"data":[],"paging":{"is_end":true}}""", headers = jsonHeaders)
            }
            assertEquals("score", url.parameters["order_by"])
            if (url.encodedPath == whole && url.parameters["limit"] == "1") {
                gate.await()
                return@commentClient respond("""{"counts":{"total_counts":8}}""", headers = jsonHeaders)
            }
            val counts = if (url.encodedPath == whole) {
                assertEquals("20", url.parameters["limit"])
                assertEquals("", url.parameters["offset"])
                if (!probeFirst) gate.await()
                wholeCount?.let { """{"total_counts":$it}""" } ?: "{}"
            } else {
                "{}"
            }
            val next = "https://www.zhihu.com${url.encodedPath}?cursor=page%2B2"
            respond("""{"counts":$counts,"data":[],"paging":{"is_end":false,"next":"$next"}}""", headers = jsonHeaders)
        }
        val environment = commentEnvironment { client }
        try {
            val (first, second) = if (probeFirst) normal to sentences else sentences to normal
            first.loadMore(environment)
            advanceUntilIdle()
            second.loadMore(environment)
            advanceUntilIdle()
            assertEquals(if (probeFirst) wholeCount else null, normal.sentenceCommentCount)
            val firstReads = if (probeFirst) listOf(root, whole, whole) else listOf(whole, root)
            assertEquals(firstReads, requests.map(Url::encodedPath))
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(wholeCount, normal.sentenceCommentCount)
            assertEquals(wholeCount, sentences.sentenceCommentCount)
            normal.loadMore(environment)
            advanceUntilIdle()
            sentences.loadMore(environment)
            advanceUntilIdle()
            assertTrue(normal.isEnd && sentences.isEnd)
            assertEquals(firstReads + listOf(root, whole), requests.map(Url::encodedPath))
            assertEquals(listOf("page+2", "page+2"), requests.takeLast(2).map { it.parameters["cursor"] })
        } finally {
            gate.complete(Unit)
            normal.viewModelScope.cancel()
            sentences.viewModelScope.cancel()
            client.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rootZeroOnlyConflictsAfterAnExistingSegmentProvesThereAreComments() =
        checkConflictingRoot(ArticleType.Answer, reportedCount = 0, probeStatus = HttpStatusCode.OK)

    @Test
    fun failedProbeDoesNotReplaceTheSegmentMinimumOrRetry() =
        checkConflictingRoot(ArticleType.Article, reportedCount = 1, probeStatus = HttpStatusCode.ServiceUnavailable)

    private fun checkConflictingRoot(type: ArticleType, reportedCount: Int, probeStatus: HttpStatusCode) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val target = Article(type = type, id = 2086504644730151431L)
        val normal = RootCommentViewModel(target)
        val segment = RootCommentViewModel(SegmentCommentHolder(target.id.toString(), type.toString(), "A", "引文", "p", 0, 2))
        val sentenceList = RootCommentViewModel(target, sentenceOnly = true)
        val path = "/api/v4/comment_v5/${type}s/${target.id}"
        val segmentPath = "$path/segment/root_comment"
        val next = "https://www.zhihu.com$segmentPath?cursor=segment%2B2"
        val requests = mutableListOf<Url>()
        val client = commentClient(dispatcher) { request ->
            requests += request.url
            val params = request.url.parameters
            val body = when (request.url.encodedPath) {
                "$path/root_comment" -> {
                    assertEquals("score", params["order_by"])
                    assertNull(params["limit"])
                    """{"counts":{"total_counts":263,"segment_comment_counts":$reportedCount},"data":[],"paging":{"is_end":true}}"""
                }
                segmentPath -> if (params["cursor"] == null) {
                    assertEquals("A", params["segment_id"])
                    assertEquals("20", params["limit"])
                    assertEquals("", params["offset"])
                    assertEquals("score", params["order_by"])
                    """{"counts":{"total_counts":2},"data":[${pagingComment("one", "A")}],"paging":{"is_end":false,"next":"$next"}}"""
                } else {
                    assertEquals("segment+2", params["cursor"])
                    """{"data":[${pagingComment("two", "A")}],"paging":{"is_end":true}}"""
                }
                "$path/segment_comment" -> {
                    assertEquals("score", params["order_by"])
                    assertEquals("", params["offset"])
                    assertNull(params["segment_id"])
                    if (params["limit"] == "1") {
                        val count = if (probeStatus == HttpStatusCode.OK) null else 37
                        return@commentClient respond("""{"counts":{"total_counts":$count},"paging":{"is_end":true,"totals":19}}""", probeStatus, jsonHeaders)
                    }
                    assertEquals("20", params["limit"])
                    """{"data":null,"segment_infos":null,"paging":{"is_end":true}}"""
                }
                else -> error("不应发起请求 ${request.url}")
            }
            respond(body, headers = jsonHeaders)
        }
        val environment = commentEnvironment { client }
        try {
            normal.loadMore(environment)
            advanceUntilIdle()
            assertEquals(263, normal.totalCommentCount)
            assertEquals(reportedCount, normal.sentenceCommentCount)
            assertEquals(listOf("$path/root_comment"), requests.map(Url::encodedPath), "无反证的明确计数不发补读")
            segment.loadMore(environment)
            advanceUntilIdle()
            assertTrue(normal.hasKnownSentenceComments)
            assertNull(normal.sentenceCommentCount, "矛盾的根计数、单段数和 paging.totals 都不能当作整篇总数")
            assertEquals(2, normal.sentenceCommentLowerBound)
            assertEquals("1", requests.last().parameters["limit"])
            segment.loadMore(environment)
            advanceUntilIdle()
            assertEquals(listOf("one", "two"), segment.allData.map { it.id })
            sentenceList.loadMore(environment)
            advanceUntilIdle()
            normal.refresh(environment)
            advanceUntilIdle()
            assertNull(normal.sentenceCommentCount)
            assertEquals(2, normal.sentenceCommentLowerBound)
            assertEquals(
                listOf("$path/root_comment", segmentPath, "$path/segment_comment", segmentPath, "$path/segment_comment", "$path/root_comment"),
                requests.map(Url::encodedPath),
            )
            assertEquals(listOf("1", "20"), requests.filter { it.encodedPath == "$path/segment_comment" }.map { it.parameters["limit"] })
        } finally {
            listOf(normal, segment, sentenceList).forEach { it.viewModelScope.cancel() }
            client.close()
            Dispatchers.resetMain()
        }
    }

    /** 合成分页边界，不作为服务端非空句评样本验收。 */
    @Test
    fun knownSegmentsKeepOpaqueNextAndRestartAfterFailureWithoutChangingSort() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val target = Article(type = ArticleType.Answer, id = 123)
        val paragraphs = ZhihuJson.decodeJson<List<SegmentInfoParagraph>>(
            ZhihuJson.json.parseToJsonElement(
                """[
                  {"pid":"a","text":"没有评论","marks":[{"start_index":0,"end_index":5,"seg_info":{"seg_ids":["A"],"comment_count":1}}]},
                  {"pid":"b","text":"前被评论的句子后","marks":[{"start_index":1,"end_index":7,"seg_info":{"seg_ids":["B"],"comment_count":18}}]},
                  {"pid":"c","text":"末段","marks":[{"start_index":0,"end_index":2,"seg_info":{"seg_ids":["C"],"comment_count":1}}]}
                ]""",
            ),
        )
        val article = ArticleViewModel(target, null)
        article.seedFromCached(
            ArticleViewModel.CachedAnswerContent(
                article = target,
                title = "测试",
                authorName = "",
                authorBio = "",
                authorAvatarUrl = "",
                content = "<p data-pid=\"b\">前被评论的句子后</p>",
                voteUpCount = 0,
                commentCount = 0,
                segmentInfos = paragraphs,
            ),
        )
        val normal = RootCommentViewModel(target, commentSegments = { article.commentSegments })
        assertNull(normal.sentenceCommentCount)
        assertTrue(normal.hasKnownSentenceComments, "正文已知片段不能因普通 API 缺少句评计数而失去入口")
        for (mismatch in listOf(target.copy(id = 456), target.copy(type = ArticleType.Article))) {
            assertFalse(RootCommentViewModel(mismatch, commentSegments = { article.commentSegments }).hasKnownSentenceComments)
        }
        val noComments = article.commentSegments.mapValues { (_, span) -> span.copy(meta = span.meta.copy(commentCount = 0)) }
        assertFalse(RootCommentViewModel(target, commentSegments = { noComments }).hasKnownSentenceComments)
        val requests = mutableListOf<Url>()
        val path = "/api/v4/comment_v5/answers/123"
        val opaqueNext = "https://www.zhihu.com$path/segment/root_comment?cursor=opaque%2Bnext"
        val b1 = pagingComment("b1", "wire-resource", children = 16, preview = pagingComment("b1-preview", "C"))
        var failNext = false
        val client = commentClient(dispatcher) { request ->
            requests += request.url
            if (request.url.parameters["cursor"] == null) {
                assertEquals("20", request.url.parameters["limit"])
                assertEquals("", request.url.parameters["offset"])
                assertEquals("score", request.url.parameters["order_by"])
            }
            if (request.url.parameters["cursor"] != null && failNext) {
                failNext = false
                return@commentClient respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
            }
            val body = when {
                request.url.encodedPath == "$path/segment_comment" -> """{"data":null,"segment_infos":null,"paging":{"is_end":true,"next":""}}"""
                request.url.encodedPath != "$path/segment/root_comment" -> error("不应发起请求 ${request.url}")
                request.url.parameters["segment_id"] == "A" -> """{"data":[],"paging":{"is_end":true}}"""
                request.url.parameters["segment_id"] == "B" -> """{"data":[$b1],"counts":{"total_counts":18},"paging":{"is_end":false,"next":"$opaqueNext"}}"""
                request.url.parameters["cursor"] != null -> """{"data":[$b1,${pagingComment("b2", "B")}],"paging":{"is_end":true}}"""
                request.url.parameters["segment_id"] == "C" -> """{"data":[${pagingComment("c1", "C")}],"paging":{"is_end":true,"next":""}}"""
                else -> error("不应发起请求 ${request.url}")
            }
            respond(body, headers = jsonHeaders)
        }
        val environment = commentEnvironment { client }
        val model = RootCommentViewModel(target, sentenceOnly = true, commentSegments = { article.commentSegments })
        try {
            model.loadMore(environment)
            advanceUntilIdle()
            assertEquals(listOf(null, "A", "B"), requests.map { it.parameters["segment_id"] })
            assertEquals(listOf("b1"), model.allData.map { it.id })
            assertNull(model.sentenceCommentCount, "单段 B 的 total_counts 不能当成整篇句评数")
            assertEquals(18, model.sentenceCommentLowerBound, "取单段最大值，不把 A、B、C 的已知数累加")
            assertFalse(model.isEnd, "单段终页不能截断剩余片段")
            assertEquals(16, model.allData.single().childCommentCount)
            assertEquals("被评论的句子", article.commentSegments.getValue("B").displayText)
            val parent = model.allData.single()
            val thread = assertNotNull(model.createCommentItem(parent, target).clickTarget)
            assertEquals("b1", thread.commentId)
            val childTarget = assertIs<SegmentCommentHolder>(thread.article)
            assertEquals("B", childTarget.segmentId)
            assertEquals("b", childTarget.paragraphId)
            val preview = assertNotNull(model.createCommentItem(parent.childComments.single(), childTarget).clickTarget)
            assertEquals("b1-preview", preview.commentId)
            assertEquals(childTarget, preview.article)
            assertEquals(target, normal.createCommentItem(parent, target).clickTarget?.article, "普通列表没有这次单段请求的来源")
            model.commentSegments = { article.commentSegments - "B" }
            assertEquals(target, model.createCommentItem(parent.childComments.single(), childTarget).clickTarget?.article, "B 缺少位置不能改投预览 DTO 的 C")
            model.commentSegments = { article.commentSegments }
            assertEquals("被评论的句子", childTarget.segmentContent)
            assertEquals(1, childTarget.startOffset)
            val replyBody = childTarget.buildSubmitCommentBody("回复", "b1")
            assertEquals(ZhihuJson.json.parseToJsonElement("""{"segment_id":"B"}"""), replyBody.getValue("segment"))
            assertEquals("b1", replyBody.getValue("reply_comment_id").jsonPrimitive.content)

            failNext = true
            model.loadMore(environment)
            advanceUntilIdle()
            assertNotNull(model.errorMessage)
            assertEquals(listOf("b1"), model.allData.map { it.id })
            model.retry(environment)
            advanceUntilIdle()
            assertNull(model.errorMessage)
            assertEquals(listOf("b1", "b2"), model.allData.map { it.id })
            assertEquals("opaque+next", requests.last().parameters["cursor"])
            assertFalse(model.isEnd)
            model.loadMore(environment)
            advanceUntilIdle()
            assertEquals(listOf("b1", "b2", "c1"), model.allData.map { it.id })
            assertTrue(model.isEnd)
            val endedRequests = requests.size
            model.loadMore(environment)
            advanceUntilIdle()
            assertEquals(endedRequests, requests.size)
            model.refresh(environment)
            advanceUntilIdle()
            assertEquals(listOf("b1"), model.allData.map { it.id }, "刷新保留的旧数据不能阻止本轮回退")
            assertFalse(model.isEnd)
            val refreshedRequests = requests.size
            model.changeSortOrder(CommentSortOrder.TIME, environment)
            advanceUntilIdle()
            assertFalse(model.supportsSorting)
            assertEquals(CommentSortOrder.SCORE, model.sortOrder)
            assertEquals(refreshedRequests, requests.size)
            assertEquals("score", requests.last().parameters["order_by"])
            assertEquals("A", requests[requests.lastIndex - 1].parameters["segment_id"])
            assertEquals(paragraphs, article.toCachedContent().segmentInfos)
        } finally {
            model.viewModelScope.cancel()
            article.viewModelScope.cancel()
            client.close()
            Dispatchers.resetMain()
        }
    }

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun commentClient(dispatcher: CoroutineDispatcher, outsideLists: List<String> = emptyList(), handler: MockRequestHandler) = HttpClient(MockEngine) {
        engine {
            this.dispatcher = dispatcher
            addHandler { request ->
                assertEquals(HttpMethod.Get, request.method)
                val queryKeys = request.url.parameters.names().map { it.lowercase() }
                assertTrue(queryKeys.intersect(setOf("x-app-version", "x-app-za", "os")).isEmpty(), "移动元数据只能出现在 HTTP 请求头：${request.url}")
                if (request.url.toString() in outsideLists) {
                    assertNull(request.headers.getAll("x-app-version"))
                    assertNull(request.headers.getAll("x-app-za"))
                } else {
                    assertEquals("www.zhihu.com", request.url.host)
                    assertEquals(listOf("11.12.0"), request.headers.getAll("x-app-version"))
                    val za = assertNotNull(request.headers.getAll("x-app-za")?.singleOrNull(), "x-app-za 必须是单值")
                    assertEquals(listOf("Android"), parseQueryString(za).getAll("OS"))
                    assertNotNull(request.headers["x-zse-96"])
                    assertEquals("synthetic-xsrf", request.headers["x-xsrftoken"])
                }
                handler(request)
            }
        }
        install(ContentNegotiation) { json(ZhihuJson.json) }
    }

    private fun commentEnvironment(client: () -> HttpClient) = object : PaginationEnvironment {
        override fun httpClient() = client()

        override fun authenticatedCookies() = mapOf("_xsrf" to "synthetic-xsrf")

        override suspend fun handleFetchFailure(tag: String?, error: Exception) = Unit
    }

    private fun pagingComment(id: String, segmentId: String, children: Int = 0, resourceType: String = "segment", preview: String = ""): String = """{
      "id":"$id","type":"comment","resource_type":"$resourceType","resource_id":"$segmentId",
      "url":"https://www.zhihu.com/comment/$id","content":"<p>测试评论</p>","created_time":1,
      "is_delete":false,"collapsed":false,"reviewing":false,"child_comment_count":$children,"child_comments":[$preview],
      "author":{"id":"author","url_token":"author","name":"测试作者","avatar_url":"","avatar_url_template":"",
      "is_org":false,"type":"people","url":"","user_type":"people","headline":"","gender":0,"is_advertiser":false}
    }"""
}
