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

package com.github.zly2006.zhihu.data

import com.github.zly2006.zhihu.navigation.Account
import com.github.zly2006.zhihu.navigation.Article
import com.github.zly2006.zhihu.navigation.ArticleType
import com.github.zly2006.zhihu.navigation.NavDestination
import com.github.zly2006.zhihu.navigation.Question
import com.github.zly2006.zhihu.navigation.Topic
import com.github.zly2006.zhihu.platform.MapSettingsStore
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class LocalHistoryStorageTest {
    @Test
    fun legacyArrayDeletionAndTwoWritersKeepLatestContent() = runTest {
        val directory = Files.createTempDirectory("local-history-contract-")
        try {
            val file = directory.resolve("history.json")
            val first = Article("旧标题", ArticleType.Answer, 1)
            val second = Article("文章", ArticleType.Article, 2)
            Files.writeString(file, Json.encodeToString(arrayOf<NavDestination>(first, second)))
            val settings = MapSettingsStore()
            val writer = LocalHistoryStorage(Path(file.toString()), settings)
            val otherPage = LocalHistoryStorage(Path(file.toString()), settings)
            assertContentEquals(arrayOf<NavDestination>(second, first), writer.read())
            assertContentEquals(arrayOf<NavDestination>(second, first), otherPage.read())
            writer.remove(setOf(first))
            otherPage.add(Question(3, "新问题"))
            assertContentEquals(arrayOf<NavDestination>(Question(3, "新问题"), second), writer.read())
            writer.add(first.copy(title = "新标题", readingQueueSourceId = "do-not-persist"))
            assertEquals("新标题", (otherPage.read().first() as Article).title)
            assertEquals(null, (otherPage.read().first() as Article).readingQueueSourceId)
            assertFalse(Files.readString(file).contains("do-not-persist"))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun toolRoutesAreDroppedAndContentStaysReadable() = runTest {
        val directory = Files.createTempDirectory("local-history-upgrade-")
        try {
            val file = directory.resolve("history.json")
            val prefix = "com.github.zly2006.zhihu.navigation."
            val question = """{"type":"${prefix}Question","questionId":770001,"title":"旧问题"}"""
            val topic = """{"type":"${prefix}Topic","id":"topic-1","name":"旧话题","section":"newest"}"""
            val toolRoutes = listOf(
                """{"type":"${prefix}History"}""",
                """{"type":"${prefix}Account.DeveloperSettings"}""",
                """{"type":"${prefix}Account.ReadingSettings"}""",
                """{"type":"${prefix}Home"}""",
                """{"type":"${prefix}FuturePage","payload":{"items":[1,null,"原值"]}}""",
                """{"type":42}""",
            )
            val old = (listOf(question, topic) + toolRoutes).joinToString(prefix = "[", postfix = "]")
            Files.writeString(file, old)
            val storage = LocalHistoryStorage(Path(file.toString()), MapSettingsStore())
            assertContentEquals(arrayOf<NavDestination>(Topic("topic-1", "旧话题", "newest"), Question(770001, "旧问题")), storage.read())
            assertEquals(old, Files.readString(file))

            storage.add(Account.AppearanceSettings())
            storage.add(Account.ReadingSettings())
            assertEquals(old, Files.readString(file))

            storage.add(Topic("topic-1", "改名话题", "newest"))
            storage.add(Question(770002, "新问题"))
            val records = Json.parseToJsonElement(Files.readString(file)).jsonArray
            assertEquals(3, records.size)
            assertContentEquals(
                arrayOf<NavDestination>(Question(770002, "新问题"), Topic("topic-1", "改名话题", "newest"), Question(770001, "旧问题")),
                storage.read(),
            )
            storage.clearAndSave()
            assertEquals("[]", Files.readString(file))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun corruptHistoryIsNotOverwrittenByReadOrMutation() = runTest {
        val directory = Files.createTempDirectory("local-history-corrupt-")
        try {
            val file = directory.resolve("history.json")
            val storage = LocalHistoryStorage(Path(file.toString()), MapSettingsStore())
            val destination = Question(3, "新问题")
            val invalidFiles = listOf(
                "[{broken history",
                "null",
                """{"type":"com.github.zly2006.zhihu.navigation.Question"}""",
            )
            for (corrupt in invalidFiles) {
                Files.writeString(file, corrupt)
                assertFailsWith<SerializationException> { storage.read() }
                assertEquals(corrupt, Files.readString(file))
                assertFailsWith<SerializationException> { storage.add(destination) }
                assertEquals(corrupt, Files.readString(file))
                assertFailsWith<SerializationException> { storage.remove(setOf(destination)) }
                assertEquals(corrupt, Files.readString(file))
                assertFailsWith<SerializationException> { storage.clearAndSave() }
                assertEquals(corrupt, Files.readString(file))
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
