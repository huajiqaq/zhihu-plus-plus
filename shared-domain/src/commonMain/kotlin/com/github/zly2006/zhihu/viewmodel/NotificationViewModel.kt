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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.github.zly2006.zhihu.account.ZhihuRequestProfile
import com.github.zly2006.zhihu.data.DataHolder
import com.github.zly2006.zhihu.data.MOBILE_NOTIFICATION_MESSAGE_URL
import com.github.zly2006.zhihu.data.MobileNotificationAuthor
import com.github.zly2006.zhihu.data.MobileNotificationColumnHead
import com.github.zly2006.zhihu.data.MobileNotificationHeadEntry
import com.github.zly2006.zhihu.data.MobileNotificationMessageOverview
import com.github.zly2006.zhihu.data.MobileNotificationTimelineItem
import com.github.zly2006.zhihu.data.ZhihuJson
import com.github.zly2006.zhihu.data.ZhihuPaging
import com.github.zly2006.zhihu.data.ZhihuPrivateMessage
import com.github.zly2006.zhihu.data.ZhihuPrivateMessageDeleteResponse
import com.github.zly2006.zhihu.data.ZhihuPrivateMessagePage
import com.github.zly2006.zhihu.data.ZhihuPrivateMessageWithdrawResponse
import com.github.zly2006.zhihu.i18n.DomainStrings
import com.github.zly2006.zhihu.i18n.NotificationsStrings
import com.github.zly2006.zhihu.navigation.CommentHolder
import com.github.zly2006.zhihu.navigation.Notification
import com.github.zly2006.zhihu.navigation.WriteAnswerChooser
import com.github.zly2006.zhihu.navigation.resolveContent
import com.github.zly2006.zhihu.notification.NotificationSettingsStore
import com.github.zly2006.zhihu.notification.matchNotificationType
import com.github.zly2006.zhihu.util.AppLog
import com.github.zly2006.zhihu.util.DisplayFailure
import com.github.zly2006.zhihu.util.ZhihuMessageBodyEncryptor
import com.github.zly2006.zhihu.util.raiseForStatus
import com.github.zly2006.zhihu.util.signZhihuMobileRequest
import com.github.zly2006.zhihu.viewmodel.comment.RootCommentViewModel.Companion.submitCommentUrl
import com.github.zly2006.zhihu.viewmodel.comment.buildSubmitCommentBody
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.formUrlEncode
import io.ktor.http.isSuccess
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.time.Clock

enum class MobileNotificationCategory(
    val entryName: String,
    private val matchTitle: String,
    private val alternateTitle: String = matchTitle,
) {
    Comment("comment", "评论转发@", "评论与转发"),
    Like("like", "赞同喜欢", "赞同与感谢"),
    Favorite("favlist_me", "收藏了我"),
    Follow("follow", "关注订阅", "关注"),
    ;

    val detailTitle: String
        get() = when (this) {
            Comment -> DomainStrings.notificationComments
            Like -> DomainStrings.notificationLikes
            Favorite -> DomainStrings.notificationSaves
            Follow -> DomainStrings.notificationFollows
        }

    val readAllUrl: String
        get() = "$MOBILE_NOTIFICATION_TIMELINE_URL/$entryName/actions/readall"

    companion object {
        fun fromHead(item: MobileNotificationHeadEntry): MobileNotificationCategory? {
            val entry = item.content
                ?.targetLink
                ?.takeIf(String::isNotBlank)
                ?.let(::resolveContent) as? Notification.Entry
            if (entry != null) return entries.find { it.entryName == entry.entryName }
            entries.find { it.entryName == item.id }?.let { return it }
            val title = item.content?.title?.takeIf(String::isNotBlank) ?: item.detailTitle
            return entries.find { it.matchTitle == title || it.alternateTitle == title }
        }
    }
}

abstract class NotificationPaginationViewModel<T : Any>(
    dataType: KType,
) : PaginationViewModel<T>(dataType) {
    private var accountClient: HttpClient? = null
    private var requestingFirstPage by mutableStateOf(false)

    /** 列表提交后还可能等待已读回执或会话资料；同一任务不能中途变成追加指示。 */
    val isLoadingFirstPage: Boolean get() = isLoading && requestingFirstPage

    protected fun useAccount(environment: MobileHomeFeedEnvironment): HttpClient {
        val client = environment.mobileHomeFeedHttpClient()
        if (accountClient !== client) {
            val changed = accountClient != null
            accountClient = client
            if (changed) {
                resetForRefresh()
                allData.clear()
                debugData.clear()
                onAccountChanged()
            }
        }
        return client
    }

    protected open fun onAccountChanged() = Unit

    protected fun isCurrentAccount(environment: MobileHomeFeedEnvironment, client: HttpClient): Boolean =
        accountClient === client && runCatching { environment.mobileHomeFeedHttpClient() }.getOrNull() === client

    protected suspend fun requestForAccount(
        environment: MobileHomeFeedEnvironment,
        client: HttpClient,
        url: String,
        method: HttpMethod = HttpMethod.Get,
        block: suspend HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse {
        val owner = environment.accountClient
        check(isCurrentAccount(environment, client)) { "账号已切换" }
        if (owner != null) {
            check(owner.httpClient(ZhihuRequestProfile.Mobile) === client) { "账号已切换" }
            return owner.request(url, method, ZhihuRequestProfile.Mobile, block = block)
        }
        return client.request(url) {
            this.method = method
            block()
        }
    }

    protected suspend fun readAllForAccount(
        environment: MobileHomeFeedEnvironment,
        client: HttpClient,
        entryName: String,
        url: String,
    ): HttpResponse {
        val owner = environment.accountClient
        check(isCurrentAccount(environment, client)) { "账号已切换" }
        if (owner != null) check(owner.httpClient(ZhihuRequestProfile.Mobile) === client) { "账号已切换" }
        val confirm = owner?.beginNotificationReadAll(entryName)
        val response = requestForAccount(environment, client, url, HttpMethod.Post)
        currentCoroutineContext().ensureActive()
        if (response.status.isSuccess() && isCurrentAccount(environment, client)) confirm?.invoke()
        return response
    }

    override fun loadMore(environment: PaginationEnvironment) {
        useAccount(environment)
        if (!isLoading) requestingFirstPage = lastPaging == null
        super.loadMore(environment)
    }

    override fun refresh(environment: PaginationEnvironment) {
        useAccount(environment)
        super.refresh(environment)
    }

    /** 空页也有游标；恢复页面不能因列表为空重新启动正在进行的首屏。 */
    fun loadFor(environment: PaginationEnvironment, refreshOnResume: Boolean = false) {
        useAccount(environment)
        if (!isLoadingFirstPage && (refreshOnResume || (lastPaging == null && errorText == null))) {
            refresh(environment)
        }
    }

    fun loadNextPage(environment: PaginationEnvironment) {
        useAccount(environment)
        if (hasNextPage && errorText == null) loadMore(environment)
    }
}

class NotificationViewModel :
    NotificationPaginationViewModel<MobileNotificationTimelineItem>(
        dataType = typeOf<MobileNotificationTimelineItem>(),
    ) {
    override val initialUrl = "$MOBILE_NOTIFICATION_MESSAGE_URL?limit=20"
    override val include = ""

    val categoryUnreadCounts = SnapshotStateMap<MobileNotificationCategory, Int>()

    var invitation: MobileNotificationColumnHead? by mutableStateOf(null)
        private set

    var deletingConversationId: String? by mutableStateOf(null)
        private set

    var mutationError: String? by mutableStateOf(null)
        private set

    private var conversationMutationGeneration = 0
    private val deletedConversationGenerations = mutableMapOf<String, Int>()

    /** 只用于四个分类的批量已读，不包含会话、邀请或首页总角标。 */
    val unreadCount: Int get() = categoryUnreadCounts.values.sum()

    init {
        MobileNotificationCategory.entries.forEach {
            categoryUnreadCounts[it] = 0
        }
    }

    override fun onAccountChanged() {
        categoryUnreadCounts.keys.forEach { categoryUnreadCounts[it] = 0 }
        invitation = null
        deletingConversationId = null
        mutationError = null
        conversationMutationGeneration = 0
        deletedConversationGenerations.clear()
    }

    suspend fun deleteConversation(notification: MobileNotificationTimelineItem, environment: MobileHomeFeedEnvironment): Boolean {
        val client = useAccount(environment)
        if (deletingConversationId != null || !notification.canDeleteConversation || !isCurrentAccount(environment, client) || allData.none { it === notification }) return false
        deletingConversationId = notification.id
        mutationError = null
        return try {
            val url = "https://api.zhihu.com/notifications/v3/object/${notification.id.encodeURLPathPart()}"
            val cookies = environment.authenticatedCookies()
            val body = requestForAccount(environment, client, url, HttpMethod.Delete) {
                signZhihuMobileRequest(url, cookies)
                headers["X-Zse-93"] = "101_1_1.0"
            }.raiseForStatus().also { check(it.status.isSuccess()) }.bodyAsText()
            if (body.isNotBlank()) {
                val result = ZhihuJson.json.parseToJsonElement(body) as? JsonObject ?: error("Invalid delete response")
                check(result["error"] == null || result["error"] == JsonNull)
            }
            currentCoroutineContext().ensureActive()
            if (!isCurrentAccount(environment, client)) return false
            conversationMutationGeneration++
            deletedConversationGenerations[notification.stableId] = conversationMutationGeneration
            allData.removeAll { it.stableId == notification.stableId }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrentAccount(environment, client)) mutationError = NotificationsStrings.privateDeleteConversationFailed
            false
        } finally {
            if (isCurrentAccount(environment, client)) deletingConversationId = null
        }
    }

    override suspend fun fetchFeeds(environment: PaginationEnvironment) {
        val client = useAccount(environment)
        val generation = pagingGeneration
        val mutationGeneration = conversationMutationGeneration
        try {
            val url = lastPaging?.next ?: initialUrl
            val json = requestForAccount(environment, client, url.replace("http://", "https://")).raiseForStatus().body<JsonObject>()
            currentCoroutineContext().ensureActive()
            if (generation != pagingGeneration || !isCurrentAccount(environment, client)) return
            val page = ZhihuJson.decodeJson<MobileNotificationMessageOverview>(json)
            val rawData = json["data"]?.jsonArray ?: JsonArray(emptyList())

            if (lastPaging == null) {
                invitation = page.columnHead.firstOrNull { it.id == INVITATION_ENTRY_NAME }
                    ?: page.columnHead.firstOrNull { column ->
                        column.id.isBlank() &&
                            when (val route = column.targetLink.takeIf(String::isNotBlank)?.let(::resolveContent)) {
                                is Notification.Entry -> route.entryName == INVITATION_ENTRY_NAME
                                is WriteAnswerChooser -> route.defaultSelectedPage == 1 || column.title == "邀请回答"
                                else -> column.targetLink.isBlank() && column.title == "邀请回答"
                            }
                    }
                val heads = page.head.associateBy { MobileNotificationCategory.fromHead(it) }
                MobileNotificationCategory.entries.forEach { category ->
                    categoryUnreadCounts[category] = heads[category]?.unreadCount ?: 0
                }
            }

            val ids = if (isRefreshPending) mutableSetOf() else allData.mapTo(mutableSetOf()) { it.stableId }
            val existing = allData.associateBy { it.stableId }
            // 只屏蔽删除前发出的旧页；新的请求仍可带回同一个人的新会话。
            val pageData = page.data
                .filter {
                    it.type != "empty" && (deletedConversationGenerations[it.stableId] ?: 0) <= mutationGeneration && ids.add(it.stableId)
                }.map { item -> existing[item.stableId]?.takeIf { it == item } ?: item }
            commitPage(
                environment,
                if (isRefreshPending) pageData + allData.filterNot { it.stableId in ids } else pageData,
                rawData,
                page.paging ?: ZhihuPaging(isEnd = true, next = ""),
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (generation == pagingGeneration && isCurrentAccount(environment, client)) {
                errorHandle(e)
                environment.handleFetchFailure(this::class.simpleName, e)
            }
        }
    }

    suspend fun markAllAsRead(environment: MobileHomeFeedEnvironment): Boolean {
        val client = useAccount(environment)
        var succeeded = true
        for (category in MobileNotificationCategory.entries) {
            if (!isCurrentAccount(environment, client)) return false
            if ((categoryUnreadCounts[category] ?: 0) <= 0) continue
            try {
                val response = readAllForAccount(environment, client, category.entryName, category.readAllUrl)
                currentCoroutineContext().ensureActive()
                if (!isCurrentAccount(environment, client)) return false
                if (!response.status.isSuccess()) {
                    AppLog.e("NotificationViewModel", "Failed to mark ${category.entryName} notifications as read: ${response.status}")
                    succeeded = false
                } else {
                    categoryUnreadCounts[category] = 0
                    allData.indices.forEach { i ->
                        val item = allData[i]
                        if (item.isUnread && (item.listDestination as? Notification.Entry)?.entryName == category.entryName) {
                            allData[i] = item.asRead()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!isCurrentAccount(environment, client)) return false
                AppLog.e("NotificationViewModel", "Failed to mark ${category.entryName} notifications as read", e)
                succeeded = false
            }
        }
        return succeeded
    }
}

class NotificationTimelineViewModel(
    val entryName: String,
) : NotificationPaginationViewModel<MobileNotificationTimelineItem>(
        dataType = typeOf<MobileNotificationTimelineItem>(),
    ) {
    override val initialUrl = buildString {
        append("$MOBILE_NOTIFICATION_TIMELINE_URL/$entryName?")
        if (entryName == INVITATION_ENTRY_NAME) {
            append("invite_with_time_slice=1&")
        }
        append("limit=20")
    }
    override val include = ""
    private var markedAsRead = false
    private val pendingCommentActions = mutableStateMapOf<String, Boolean>()

    override fun onAccountChanged() {
        markedAsRead = false
        pendingCommentActions.clear()
    }

    fun isCommentActionPending(commentId: String): Boolean = commentId in pendingCommentActions

    private suspend fun performCommentAction(
        environment: NotificationEnvironment,
        item: MobileNotificationTimelineItem,
        onFailure: (Exception) -> Unit = {},
        action: suspend (HttpClient, CommentHolder) -> Boolean,
    ): Boolean {
        val target = item.commentActionTarget ?: return false
        val client = environment.mobileHomeFeedHttpClient()
        if (entryName != MobileNotificationCategory.Comment.entryName ||
            !isCurrentAccount(environment, client) ||
            isCommentActionPending(target.commentId) ||
            allData.none { it.stableId == item.stableId && it.commentActionTarget == target }
        ) {
            return false
        }
        pendingCommentActions[target.commentId] = true
        return try {
            action(client, target) && isCurrentAccount(environment, client)
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            if (isCurrentAccount(environment, client)) onFailure(error)
            false
        } finally {
            if (isCurrentAccount(environment, client)) pendingCommentActions.remove(target.commentId)
        }
    }

    suspend fun replyToComment(environment: NotificationEnvironment, item: MobileNotificationTimelineItem, text: String, onFailure: (String) -> Unit): Boolean {
        if (text.isBlank()) return false
        return performCommentAction(environment, item, onFailure = { onFailure(sendFailureText(it)()) }) { _, target ->
            val response = environment.post(target.article.submitCommentUrl) {
                contentType(ContentType.Application.Json)
                setBody(target.article.buildSubmitCommentBody(text, target.commentId))
            }
            response.confirmedSend(DataHolder.Comment.serializer())
            true
        }
    }

    suspend fun toggleCommentLike(environment: NotificationEnvironment, item: MobileNotificationTimelineItem): Boolean {
        val wasLiked = item.extraAction?.data?.voting ?: return false
        return performCommentAction(environment, item) { client, target ->
            if (allData.none { it.stableId == item.stableId && it.extraAction?.data?.voting == wasLiked }) return@performCommentAction false
            val response = requestForAccount(environment, client, "https://api.zhihu.com/reaction/comments/${target.commentId}/like", if (wasLiked) HttpMethod.Delete else HttpMethod.Post)
            currentCoroutineContext().ensureActive()
            if (!response.status.isSuccess() || !isCurrentAccount(environment, client)) return@performCommentAction false
            allData.indices.forEach { i ->
                val row = allData[i]
                val extra = row.extraAction
                val data = extra?.data
                if (row.commentActionTarget == target && extra != null && data != null) {
                    allData[i] = row.copy(extraAction = extra.copy(data = data.copy(voting = !wasLiked)))
                }
            }
            true
        }
    }

    val readAllUrl: String
        get() = "$MOBILE_NOTIFICATION_TIMELINE_URL/$entryName/actions/readall"

    override suspend fun fetchFeeds(environment: PaginationEnvironment) {
        val client = useAccount(environment)
        val generation = pagingGeneration
        try {
            val notificationEnvironment = environment as? NotificationEnvironment
                ?: error("NotificationSettingsStore is required for notification pagination")
            val url = lastPaging?.next ?: initialUrl
            val json = requestForAccount(environment, client, url.replace("http://", "https://")).raiseForStatus().body<JsonObject>()
            currentCoroutineContext().ensureActive()
            if (generation != pagingGeneration || !isCurrentAccount(environment, client)) return
            val rawData = json["data"]?.jsonArray ?: JsonArray(emptyList())
            val data = rawData.mapNotNull {
                try {
                    ZhihuJson.decodeJson<MobileNotificationTimelineItem>(it)
                } catch (e: Exception) {
                    if (shouldLogDecodeFailures) {
                        environment.logDecodeFailure(this::class.simpleName, it, e)
                    }
                    null
                }
            }

            val paging = json["paging"]
                ?.let { ZhihuJson.decodeJson<ZhihuPaging>(it) }
                ?: ZhihuPaging(isEnd = true, next = "")
            if (lastPaging == null) markedAsRead = false
            val existingIds = if (isRefreshPending) mutableSetOf() else allData.mapTo(mutableSetOf()) { it.stableId }
            val newItems = data.filter { existingIds.add(it.stableId) }
            commitPage(environment, if (markedAsRead) newItems.map { it.asRead() } else newItems, rawData, paging)

            if (!markedAsRead && notificationEnvironment.notificationSettingsStore.getAutoMarkAsReadEnabled()) {
                try {
                    val response = readAllForAccount(environment, client, entryName, readAllUrl)
                    currentCoroutineContext().ensureActive()
                    if (generation != pagingGeneration || !isCurrentAccount(environment, client)) return
                    markedAsRead = response.status.isSuccess()
                    if (markedAsRead) {
                        allData.indices.forEach { i -> if (allData[i].isUnread) allData[i] = allData[i].asRead() }
                    } else {
                        AppLog.e("NotificationTimelineViewModel", "Failed to mark $entryName notifications as read: ${response.status}")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (generation == pagingGeneration && isCurrentAccount(environment, client)) {
                        AppLog.e("NotificationTimelineViewModel", "Failed to mark $entryName notifications as read", e)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (generation == pagingGeneration && isCurrentAccount(environment, client)) {
                errorHandle(e)
                environment.handleFetchFailure(this::class.simpleName, e)
            }
        }
    }
}

/** 动作文案在副标题；不拿私信正文匹配通知偏好，也不移除用户主动打开的邀请列表。 */
fun NotificationSettingsStore.shouldShowNotification(notification: MobileNotificationTimelineItem): Boolean {
    val content = notification.content ?: return true
    if (notification.type == "message" || notification.listDestination is Notification.Message) return true
    val type = listOf(content.subTitle, content.title, content.text).firstNotNullOfOrNull { matchNotificationType(it.trim()) }
    return type == null || getDisplayInAppEnabled(type)
}

class PrivateMessageViewModel(
    private val peerId: String,
) : NotificationPaginationViewModel<ZhihuPrivateMessage>(
        dataType = typeOf<ZhihuPrivateMessage>(),
    ) {
    override val initialUrl = "$MOBILE_PRIVATE_MESSAGE_URL?limit=20&sender_id=$peerId"
    override val include = ""

    var peer: MobileNotificationAuthor? by mutableStateOf(null)
        private set

    var isSending by mutableStateOf(false)
        private set

    var isMutating by mutableStateOf(false)
        private set

    var mutationError: String? by mutableStateOf(null)
        private set

    // 已确认的单条写入覆盖同一账号 VM 的所有读取路径，迟到的旧页不能恢复旧正文。
    private val deletedMessageIds = mutableSetOf<String>()
    private val withdrawnMessages = mutableMapOf<String, String>()

    private var isRefreshingLatest = false
    private var refreshGeneration = 0
    private var refreshingFirstPage = false
    private var retainedHistoryPaging: ZhihuPaging? = null

    // 发送确认只证明这一条消息存在，不能作为消息列表已连续同步的边界。
    private val pendingSentIds = mutableSetOf<String>()

    override fun onAccountChanged() {
        peer = null
        isSending = false
        isMutating = false
        mutationError = null
        deletedMessageIds.clear()
        withdrawnMessages.clear()
        isRefreshingLatest = false
        refreshGeneration++
        refreshingFirstPage = false
        retainedHistoryPaging = null
        pendingSentIds.clear()
    }

    override fun refresh(environment: PaginationEnvironment) {
        useAccount(environment)
        refreshGeneration += 1
        isRefreshingLatest = false
        if (!isRefreshPending) retainedHistoryPaging = lastPaging
        refreshingFirstPage = true
        super.refresh(environment)
    }

    private fun applyMessageMutation(message: ZhihuPrivateMessage): ZhihuPrivateMessage? {
        if (message.id in deletedMessageIds) return null
        val withdrawnContent = withdrawnMessages[message.id] ?: return message
        return message.copy(isCanceled = true, content = withdrawnContent, plugin = null)
    }

    private suspend fun performMessageMutation(
        message: ZhihuPrivateMessage,
        environment: MobileHomeFeedEnvironment,
        failureMessage: String,
        action: suspend (HttpClient) -> Unit,
    ): Boolean {
        val client = useAccount(environment)
        // 确认框属于它打开时的行；切号后同 ID 的新行不能接收旧确认。
        if (isMutating || !message.canDelete || !isCurrentAccount(environment, client) || allData.none { it === message }) return false
        isMutating = true
        mutationError = null
        return try {
            action(client)
            currentCoroutineContext().ensureActive()
            isCurrentAccount(environment, client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrentAccount(environment, client)) {
                mutationError = if (e is DisplayFailure) e.displayMessage() else failureMessage
            }
            false
        } finally {
            if (isCurrentAccount(environment, client)) isMutating = false
        }
    }

    suspend fun deleteMessage(message: ZhihuPrivateMessage, environment: MobileHomeFeedEnvironment): Boolean =
        performMessageMutation(message, environment, NotificationsStrings.privateDeleteFailed) { client ->
            val url = "$MOBILE_PRIVATE_MESSAGE_URL/${message.id.encodeURLPathPart()}"
            val cookies = environment.authenticatedCookies()
            val response = requestForAccount(environment, client, url, HttpMethod.Delete) {
                signZhihuMobileRequest(url, cookies)
                headers["X-Zse-93"] = "101_1_1.0"
            }.raiseForStatus().also { check(it.status.isSuccess()) }.body<JsonObject>()
            val result = ZhihuJson.decodeJson<ZhihuPrivateMessageDeleteResponse>(response)
            currentCoroutineContext().ensureActive()
            if (!isCurrentAccount(environment, client)) return@performMessageMutation
            check(result.isDeleted && (response["error"] == null || response["error"] == JsonNull))
            deletedMessageIds += message.id
            withdrawnMessages.remove(message.id)
            allData.removeAll { it.id == message.id }
        }

    suspend fun withdrawMessage(message: ZhihuPrivateMessage, environment: MobileHomeFeedEnvironment): Boolean =
        performMessageMutation(message, environment, NotificationsStrings.privateWithdrawFailed) { client ->
            val selfId = environment.accountClient
                ?.load()
                ?.profile
                ?.id
                .orEmpty()
            if (!message.canWithdraw(selfId, Clock.System.now().epochSeconds)) {
                throw DisplayFailure { NotificationsStrings.privateWithdrawUnavailable }
            }
            val url = "$MOBILE_PRIVATE_MESSAGE_URL/actions/cancel"
            val form = Parameters.build { append("message_id", message.id) }.formUrlEncode()
            val cookies = environment.authenticatedCookies()
            val response = requestForAccount(environment, client, url, HttpMethod.Post) {
                contentType(ContentType.Application.FormUrlEncoded)
                signZhihuMobileRequest(url, cookies, body = form)
                headers["X-Zse-93"] = "101_1_1.0"
                setBody(form)
            }.raiseForStatus().also { check(it.status.isSuccess()) }.body<JsonObject>()
            val result = ZhihuJson.decodeJson<ZhihuPrivateMessageWithdrawResponse>(response)
            currentCoroutineContext().ensureActive()
            if (!isCurrentAccount(environment, client)) return@performMessageMutation
            check(result.success == true && (response["error"] == null || response["error"] == JsonNull))
            withdrawnMessages[message.id] = result.content ?: NotificationsStrings.privateWithdrawn
            allData.indices.forEach { index ->
                val current = allData[index]
                if (current.id == message.id) allData[index] = checkNotNull(applyMessageMutation(current))
            }
        }

    suspend fun sendMessage(
        content: String,
        environment: MobileHomeFeedEnvironment,
    ): Boolean {
        val client = useAccount(environment)
        val cookies = environment.authenticatedCookies()
        if (content.isBlank() || isSending || !isCurrentAccount(environment, client)) return false

        isSending = true
        errorText = null
        return try {
            val encryptedBody = run {
                val form = Parameters
                    .build {
                        append("receiver_id", peerId)
                        append("content", content)
                        append("content_type", "0")
                        append("source_type", "message_list")
                    }.formUrlEncode()
                ZhihuMessageBodyEncryptor.encrypt(form)
            }
            val response = requestForAccount(environment, client, MOBILE_PRIVATE_MESSAGE_URL, HttpMethod.Post) {
                contentType(ContentType.Application.FormUrlEncoded)
                header("X-Zse-93", "101_1_1.0")
                signZhihuMobileRequest(
                    url = MOBILE_PRIVATE_MESSAGE_URL,
                    cookies = cookies,
                    body = encryptedBody,
                )
                setBody(encryptedBody)
            }
            currentCoroutineContext().ensureActive()
            if (!isCurrentAccount(environment, client)) return false
            val message = response.confirmedSend(ZhihuPrivateMessage.serializer())
            currentCoroutineContext().ensureActive()
            if (!isCurrentAccount(environment, client)) return false
            val visibleMessage = applyMessageMutation(message)
            if (visibleMessage != null && allData.none { it.stableId == message.stableId }) {
                allData.add(0, visibleMessage)
                pendingSentIds.add(message.stableId)
            }
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (!isCurrentAccount(environment, client)) return false
            errorText = sendFailureText(e)
            false
        } finally {
            if (isCurrentAccount(environment, client)) isSending = false
        }
    }

    /** 轮询保留历史分页，失败不打断当前会话。 */
    suspend fun refreshLatest(environment: MobileHomeFeedEnvironment) {
        val client = useAccount(environment)
        if (isLoading || isSending || isRefreshingLatest) return

        isRefreshingLatest = true
        val generation = refreshGeneration
        try {
            val knownIds = (allData.mapTo(mutableSetOf()) { it.stableId } + deletedMessageIds) - pendingSentIds
            val incoming = mutableListOf<ZhihuPrivateMessage>()
            val visitedUrls = mutableSetOf<String>()
            var pageUrl = initialUrl
            var firstPagePaging: ZhihuPaging? = null

            while (true) {
                val json = requestForAccount(environment, client, pageUrl.replace("http://", "https://"))
                    .body<JsonObject>()
                currentCoroutineContext().ensureActive()
                if (generation != refreshGeneration || !isCurrentAccount(environment, client)) return
                val page = ZhihuJson.decodeJson<ZhihuPrivateMessagePage>(json)
                if (firstPagePaging == null) firstPagePaging = page.paging
                incoming += page.data

                val overlapsKnownMessage = page.data.any { it.stableId in knownIds }
                val nextUrl = page.paging.next
                if (knownIds.isEmpty() || overlapsKnownMessage || page.paging.isEnd) {
                    break
                }
                if (nextUrl.isBlank() || !visitedUrls.add(nextUrl)) return
                pageUrl = nextUrl
            }

            var olderMessageId: String? = null
            incoming
                .mapNotNull(::applyMessageMutation)
                .distinctBy(ZhihuPrivateMessage::stableId)
                .asReversed()
                .forEach { message ->
                    val existingIndex = allData.indexOfFirst { it.stableId == message.stableId }
                    val anchorIndex = olderMessageId?.let { id -> allData.indexOfFirst { it.stableId == id } }
                    if (existingIndex >= 0 && (anchorIndex == null || existingIndex == anchorIndex - 1)) {
                        if (allData[existingIndex] != message) allData[existingIndex] = message
                    } else {
                        val existing = if (existingIndex >= 0) allData.removeAt(existingIndex) else null
                        // 同秒消息也按服务端顺序插到更旧的消息前，保留未出现在本轮响应中的发送消息。
                        val insertionIndex = olderMessageId?.let { id -> allData.indexOfFirst { it.stableId == id } }
                            ?: allData.indexOfFirst { it.createdTime < message.createdTime }.takeIf { it >= 0 }
                            ?: allData.size
                        allData.add(insertionIndex, existing?.takeIf { it == message } ?: message)
                    }
                    olderMessageId = message.stableId
                }
            pendingSentIds.removeAll(incoming.map { it.stableId }.toSet())

            if (knownIds.isEmpty()) {
                lastPaging = firstPagePaging
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (generation == refreshGeneration && isCurrentAccount(environment, client)) {
                AppLog.e("PrivateMessageViewModel", "Failed to refresh latest private messages", e)
            }
        } finally {
            if (generation == refreshGeneration && isCurrentAccount(environment, client)) isRefreshingLatest = false
        }
    }

    override suspend fun fetchFeeds(environment: PaginationEnvironment) {
        val client = useAccount(environment)
        val generation = pagingGeneration
        val synchronizedIds = if (refreshingFirstPage) {
            (allData.mapTo(mutableSetOf()) { it.stableId } + deletedMessageIds) - pendingSentIds
        } else {
            emptySet()
        }
        try {
            coroutineScope {
                val peerRequest = if (peer == null) {
                    async {
                        // 辅助资料失败交回 await 处理，不能取消同级的消息请求。
                        try {
                            Result.success(requestForAccount(environment, client, "$MOBILE_PRIVATE_MESSAGE_USER_URL/$peerId").body<JsonObject>())
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            Result.failure(error)
                        }
                    }
                } else {
                    null
                }
                val pageRequest = async {
                    requestForAccount(environment, client, (lastPaging?.next ?: initialUrl).replace("http://", "https://"))
                        .body<JsonObject>()
                }

                val json = pageRequest.await()
                currentCoroutineContext().ensureActive()
                if (generation != pagingGeneration || !isCurrentAccount(environment, client)) return@coroutineScope
                val page = ZhihuJson.decodeJson<ZhihuPrivateMessagePage>(json)
                val rawData = json["data"]?.jsonArray ?: JsonArray(emptyList())
                if (refreshingFirstPage) {
                    val refreshData = page.data.toMutableList()
                    val refreshRawData = rawData.toMutableList()
                    val visitedUrls = mutableSetOf(initialUrl)
                    var refreshPage = page
                    /** 补齐到旧连续边界后，刷新首页才可作为轮询的同步边界。 */
                    while ((synchronizedIds.isNotEmpty() || retainedHistoryPaging != null) &&
                        !refreshPage.paging.isEnd &&
                        refreshPage.data.none { it.stableId in synchronizedIds }
                    ) {
                        val nextUrl = refreshPage.paging.next
                        if (nextUrl.isBlank() || !visitedUrls.add(nextUrl)) throw DisplayFailure { DomainStrings.messageMissingPage }
                        val nextJson = requestForAccount(environment, client, nextUrl.replace("http://", "https://")).body<JsonObject>()
                        currentCoroutineContext().ensureActive()
                        if (generation != pagingGeneration || !isCurrentAccount(environment, client)) return@coroutineScope
                        refreshPage = ZhihuJson.decodeJson<ZhihuPrivateMessagePage>(nextJson)
                        refreshData.addAll(refreshPage.data)
                        refreshRawData.addAll(nextJson["data"]?.jsonArray ?: JsonArray(emptyList()))
                    }
                    val existing = allData.associateBy { it.stableId }
                    val pageData = refreshData.mapNotNull(::applyMessageMutation).distinctBy { it.stableId }.map { message ->
                        existing[message.stableId]?.takeIf { it == message } ?: message
                    }
                    val refreshedIds = pageData.mapTo(mutableSetOf()) { it.stableId }
                    val retainedTail = allData.filter { it.stableId !in refreshedIds }
                    val pendingMessages = retainedTail.filter { it.stableId in pendingSentIds }
                    allData.clear()
                    allData.addAll(pendingMessages)
                    allData.addAll(pageData)
                    allData.addAll(retainedTail.filter { it.stableId !in pendingSentIds })
                    debugData.clear()
                    debugData.addAll(refreshRawData)
                    isRefreshPending = false
                    lastPaging = retainedHistoryPaging ?: refreshPage.paging
                    retainedHistoryPaging = null
                    refreshingFirstPage = false
                    pendingSentIds.removeAll(refreshData.map { it.stableId }.toSet())
                } else {
                    val existingIds = allData.mapTo(mutableSetOf()) { it.stableId }
                    commitPage(environment, page.data.mapNotNull(::applyMessageMutation).filter { existingIds.add(it.stableId) }, rawData, page.paging)
                    pendingSentIds.removeAll(page.data.map { it.stableId }.toSet())
                }

                peerRequest?.let { request ->
                    runCatching {
                        val response = request.await().getOrThrow()
                        currentCoroutineContext().ensureActive()
                        if (generation == pagingGeneration && isCurrentAccount(environment, client)) {
                            peer = ZhihuJson.decodeJson<MobileNotificationAuthor>(response)
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        if (generation == pagingGeneration && isCurrentAccount(environment, client)) {
                            AppLog.e("PrivateMessageViewModel", "Failed to load private-message peer", error)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (generation == pagingGeneration && isCurrentAccount(environment, client)) {
                errorHandle(e)
                environment.handleFetchFailure(this::class.simpleName, e)
            }
        }
    }
}

private const val INVITATION_ENTRY_NAME = "invite"
private const val MOBILE_NOTIFICATION_TIMELINE_URL = "https://api.zhihu.com/notifications/v3/timeline/entry"
private const val MOBILE_PRIVATE_MESSAGE_URL = "https://api.zhihu.com/messages"
private const val MOBILE_PRIVATE_MESSAGE_USER_URL = "https://api.zhihu.com/messages/user"
