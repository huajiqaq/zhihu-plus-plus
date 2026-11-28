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

@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.github.zly2006.zhihu.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.zly2006.zhihu.account.LocalZhihuAccountStore
import com.github.zly2006.zhihu.account.ZhihuAccountClient
import com.github.zly2006.zhihu.account.createWebAccountStore
import com.github.zly2006.zhihu.account.rememberAccountQrConfirmationOpener
import com.github.zly2006.zhihu.account.rememberZhihuAccountStore
import com.github.zly2006.zhihu.account.revokeWebAppSession
import com.github.zly2006.zhihu.nlp.stopWebOfflineNlp
import com.github.zly2006.zhihu.notification.WebSystemNotificationOwner
import com.github.zly2006.zhihu.viewmodel.filter.closeWebContentFilterDatabase
import com.github.zly2006.zhihu.viewmodel.local.closeWebLocalContentDatabase
import com.github.zly2006.zhihu.i18n.AppStrings
import com.github.zly2006.zhihu.i18n.WidgetsStrings
import com.github.zly2006.zhihu.navigation.MainTabs
import com.github.zly2006.zhihu.navigation.rememberAppNavHost
import com.github.zly2006.zhihu.notification.WebSystemNotificationHost
import com.github.zly2006.zhihu.platform.applySavedAppLanguage
import com.github.zly2006.zhihu.platform.rememberExternalUrlOpener
import com.github.zly2006.zhihu.platform.rememberUserMessageSink
import com.github.zly2006.zhihu.reading.ReadingPlayerHost
import com.github.zly2006.zhihu.theme.ZhihuTheme
import com.github.zly2006.zhihu.ui.components.AppDialog
import com.github.zly2006.zhihu.ui.components.AppStartupSplash
import com.github.zly2006.zhihu.ui.components.ContinuousUsageReminderHost
import com.github.zly2006.zhihu.ui.components.LocalPageTurnDispatcher
import com.github.zly2006.zhihu.ui.components.PageTurnDispatcher
import com.github.zly2006.zhihu.ui.components.PageTurnFab
import com.github.zly2006.zhihu.ui.components.WebUserMessageHost
import com.github.zly2006.zhihu.viewmodel.ArticleViewModel
import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.events.Event
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

@Composable
fun WebZhihuMain(stopResources: suspend () -> Unit) {
    remember { applySavedAppLanguage() }
    val store = remember { createWebAccountStore() }
    val notifications = remember { WebSystemNotificationOwner() }
    val modelOwner = remember { object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() } }
    // Not rememberCoroutineScope: deleting Settings or the entire UI must not cancel the root shutdown.
    val shutdownScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main) }
    val unmounted = remember { CompletableDeferred<Unit>() }
    var running by remember { mutableStateOf(true) }
    DisposableEffect(store) {
        var clientJob: Job? = null
        var revokeOwnerId: String? = null
        var accountStopped = false
        attachWebDeletionHost { done ->
            shutdownScope.launch {
                var success = true
                suspend fun attempt(action: suspend () -> Unit) {
                    try { action() } catch (_: Exception) { success = false }
                }
                attempt {
                    if (!accountStopped) {
                        if (clientJob == null) clientJob = store.client.httpClient().coroutineContext.job
                        if (revokeOwnerId == null) revokeOwnerId = store.session.profile?.id.orEmpty()
                        store.close()
                        clientJob.join()
                        accountStopped = true
                    }
                }
                attempt { revokeWebAppSession(revokeOwnerId.orEmpty()) }
                attempt { notifications.stopForDeletion() }
                attempt { stopWebOfflineNlp() }
                running = false
                unmounted.await()
                attempt { modelOwner.viewModelStore.clear() }
                attempt { stopResources() }
                attempt { closeWebContentFilterDatabase() }
                attempt { closeWebLocalContentDatabase() }
                done(success)
            }
        }
        onDispose(store::close)
    }
    if (!running) return
    CompositionLocalProvider(LocalZhihuAccountStore provides store, LocalViewModelStoreOwner provides modelOwner) {
        DisposableEffect(Unit) { onDispose { unmounted.complete(Unit) } }
        AppStartupSplash {
            ZhihuTheme {
                WebUserMessageHost(
                    blockedLinkPrompt = { host, retry, dismiss ->
                        AppDialog(
                            onDismissRequest = dismiss,
                            title = WidgetsStrings.externalWebPage,
                            summary = WidgetsStrings.webPopupBlocked(host),
                            confirmText = WidgetsStrings.openInNewTab,
                            onConfirm = retry,
                            dismissText = WidgetsStrings.cancel,
                        )
                    },
                ) {
                    WebContinuousUsageReminder()
                    val client = store.client
                    key(client) {
                        val pageTurnDispatcher = remember { PageTurnDispatcher() }
                        val openQrConfirmation = rememberAccountQrConfirmationOpener()
                        CompositionLocalProvider(
                            LocalPageTurnDispatcher provides pageTurnDispatcher,
                            LocalAccountQrConfirmationOpener provides openQrConfirmation,
                        ) {
                            Box(Modifier.fillMaxSize()) {
                                ReadingPlayerHost {
                                    WebMainContent(client, notifications)
                                }
                                PageTurnFab(dispatcher = pageTurnDispatcher)
                            }
                        }
                    }
                }
            }
        }
    }
}

@JsFun("(stop) => globalThis.zhihuAppDeletion.attachHost(() => new Promise((resolve, reject) => stop(ok => ok ? resolve() : reject(new Error('Root shutdown incomplete')))))")
private external fun attachWebDeletionHost(stop: ((Boolean) -> Unit) -> Unit)

@JsFun("() => document.visibilityState === 'visible'")
private external fun webPageIsVisible(): Boolean

@Composable
private fun WebContinuousUsageReminder() {
    var visible by remember { mutableStateOf(webPageIsVisible()) }
    DisposableEffect(Unit) {
        val onVisible: (Event) -> Unit = { visible = webPageIsVisible() }
        val onHidden: (Event) -> Unit = { visible = false }
        document.addEventListener("visibilitychange", onVisible)
        document.addEventListener("freeze", onHidden)
        document.addEventListener("resume", onVisible)
        window.addEventListener("pagehide", onHidden)
        window.addEventListener("pageshow", onVisible)
        onDispose {
            document.removeEventListener("visibilitychange", onVisible)
            document.removeEventListener("freeze", onHidden)
            document.removeEventListener("resume", onVisible)
            window.removeEventListener("pagehide", onHidden)
            window.removeEventListener("pageshow", onVisible)
        }
    }
    ContinuousUsageReminderHost(active = visible)
}

@Composable
private fun WebMainContent(client: ZhihuAccountClient, notifications: WebSystemNotificationOwner) {
    val main = rememberAppNavHost(MainTabs)
    val tabsState = rememberZhihuMainTabsState()
    val messages = rememberUserMessageSink()
    val openUrl = rememberExternalUrlOpener()
    val openVideo = rememberVideoPlaybackOpener()
    val coordinator = remember(main, tabsState, messages, openVideo) {
        ZhihuMainNavigationCoordinator(
            mainHost = { main },
            tabs = { tabsState },
            showMessage = messages::showShortMessage,
            openVideo = openVideo,
        )
    }
    WebSystemNotificationHost(rememberZhihuAccountStore(), notifications, { coordinator.navigate(it) }) {
        WebBrowserNavigation(main, tabsState, onUnsupported = { messages.showShortMessage(AppStrings.unsupportedLink) }) {
            ZhihuMain(
                navHost = main,
                tabsState = tabsState,
                navigate = { coordinator.navigate(it) },
                navigateContent = { destination, target -> coordinator.navigate(destination, target) },
                openWebPage = openUrl::invoke,
                enableLandscapeListDetail = true,
                articleContent = { article ->
                    val model: ArticleViewModel = viewModel { ArticleViewModel(article, client.httpClient(), messages) }
                    ArticleScreen(article, model)
                },
            )
        }
    }
}
