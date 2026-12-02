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

package com.github.zly2006.zhihu.navigation

import com.github.zly2006.zhihu.viewmodel.FeedDisplaySettings
import com.github.zly2006.zhihu.viewmodel.ZhihuApiEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class QuestionAnswerNavigatorTest {
    @Test
    fun readingQueueLimitDoesNotRequireMoreAnswersThanTheQuestionContains() = runBlocking {
        for (isEnd in listOf(true, false, null)) {
            for (queueLimit in listOf(1, 2, 3, 5)) {
                val pages = mutableListOf(
                    pageUrl(0) to page(listOf(1, 2, 2), pageUrl(1)),
                    pageUrl(1) to page(listOf(2), pageUrl(2)),
                    pageUrl(2) to page(listOf(3), pageUrl(3), isEnd),
                )
                if (isEnd != true) pages += pageUrl(3) to page(emptyList(), pageUrl(4), isEnd)
                val environment = Pages(pages)
                val navigator = navigator(environment)
                val expected = listOf(2L, 3L).take(queueLimit - 1)
                val expectedRequests = when (queueLimit) {
                    1 -> 0
                    2 -> 1
                    3 -> 3
                    else -> pages.size
                }

                // 菜单把当前回答放在首位，只向导航器请求 queueLimit - 1 个后续回答。
                assertEquals(expected, navigator.remainingAnswersSnapshot(1, queueLimit - 1).map { it.id })
                assertEquals(expectedRequests, environment.requests.size)
                assertEquals(expected, navigator.remainingAnswersSnapshot(1, queueLimit - 1).map { it.id })
                assertEquals(expectedRequests, environment.requests.size, "快照不消费来源队列")
                assertEquals(listOf(2L, 3L), navigator.remainingAnswersSnapshot(1, 5).map { it.id })
                assertEquals(2L, navigator.loadNext()?.id)
                assertEquals(3L, navigator.loadNext()?.id)
                assertNull(navigator.loadNext())
                assertEquals(pages.map { it.first }, environment.requests)
            }
        }
    }

    @Test
    fun emptyPagesAndQuestionPageExhaustionDoNotRestartPagination() = runBlocking {
        for (isEnd in listOf(false, null)) {
            val environment = Pages(listOf(pageUrl(0) to page(emptyList(), pageUrl(1), isEnd)))
            val navigator = navigator(environment)
            assertEquals(emptyList(), navigator.remainingAnswersSnapshot(1, 0))
            assertEquals(0, environment.requests.size)
            assertEquals(emptyList(), navigator.remainingAnswersSnapshot(1, 5))
            assertNull(navigator.loadNext())
            assertEquals(listOf(pageUrl(0)), environment.requests)
        }
        for (initialAnswers in listOf(emptyList(), listOf(2L, 3L))) {
            val environment = Pages(emptyList())
            val navigator = navigator(environment, initialAnswers, initialNextUrl = "")
            assertEquals(initialAnswers, navigator.remainingAnswersSnapshot(1, 5).map { it.id })
            initialAnswers.forEach { assertEquals(it, navigator.loadNext()?.id) }
            assertNull(navigator.loadNext())
            assertEquals(0, environment.requests.size, "问题页明确耗尽的 next 不是首次请求")
        }
    }

    @Test
    fun failedOrCancelledPageCanBeRetriedWithoutLosingQueuedAnswers() = runBlocking {
        for (failure in listOf(IOException("合成请求失败"), CancellationException("合成取消"))) {
            val environment = Pages(
                listOf(
                    pageUrl(0) to page(listOf(2), pageUrl(1)),
                    pageUrl(1) to page(listOf(3), pageUrl(2), isEnd = true),
                ),
                failure = failure,
            )
            val navigator = navigator(environment)
            assertSame(failure, assertFailsWith<Exception> { navigator.remainingAnswersSnapshot(1, 5) })
            assertEquals(listOf(2L, 3L), navigator.remainingAnswersSnapshot(1, 5).map { it.id })
            assertEquals(2L, navigator.loadNext()?.id)
            assertEquals(3L, navigator.loadNext()?.id)
            assertNull(navigator.loadNext())
            assertEquals(listOf(pageUrl(0), pageUrl(1), pageUrl(1)), environment.requests)
        }
    }

    private fun navigator(
        environment: ZhihuApiEnvironment,
        initialAnswers: List<Long> = emptyList(),
        initialNextUrl: String? = null,
    ) = QuestionAnswerNavigator(
        questionId = 42,
        initialNextAnswers = initialAnswers.map { Article(id = it, type = ArticleType.Answer) },
        initialNextUrl = initialNextUrl,
        environment = environment,
        displaySettings = { FeedDisplaySettings() },
        readOpenedAnswerIds = { emptySet() },
    )

    private class Pages(
        private val pages: List<Pair<String, JsonObject>>,
        private var failure: Exception? = null,
    ) : ZhihuApiEnvironment {
        val requests = mutableListOf<String>()
        private var pageIndex = 0

        override suspend fun fetchJson(url: String, include: String): JsonObject {
            requests += url
            // 请求预算直接失败，旧实现的递增空页不能令测试无限等待。
            val (expectedUrl, response) = pages.getOrNull(pageIndex)
                ?: throw AssertionError("来源耗尽后仍请求 $url")
            assertEquals(expectedUrl, url)
            assertEquals("", include)
            if (pageIndex == 1) {
                failure?.let {
                    failure = null
                    throw it
                }
            }
            pageIndex++
            return response
        }

        override suspend fun handleFetchFailure(tag: String?, error: Exception) = throw error
    }

    private fun pageUrl(index: Int): String =
        zhihuQuestionFeedsUrl(42L, limit = 6) + if (index == 0) "" else "&offset=$index"

    /** 合成问题 feeds，不是线上响应；保留 snake_case 以经过生产 decoder。 */
    private fun page(ids: List<Long>, next: String, isEnd: Boolean? = false): JsonObject {
        val data = ids.joinToString(",") { id ->
            """
            {
              "type":"question_feed_card","cursor":"$id","target_type":"answer",
              "target":{
                "type":"answer","id":$id,"url":"https://www.zhihu.com/answer/$id",
                "voteup_count":100,
                "question":{"type":"question","id":42,"title":"合成问题","url":"https://www.zhihu.com/question/42"}
              }
            }
            """.trimIndent()
        }
        val terminal = isEnd?.let { ",\"is_end\":$it" }.orEmpty()
        return Json.parseToJsonElement("""{"data":[$data],"paging":{"next":"$next"$terminal}}""").jsonObject
    }
}
