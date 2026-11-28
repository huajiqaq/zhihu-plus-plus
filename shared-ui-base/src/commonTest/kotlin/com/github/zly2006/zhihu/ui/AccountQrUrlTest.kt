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
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.github.zly2006.zhihu.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountQrUrlTest {
    @Test
    fun decodedUrlsMustStayOnOfficialConfirmationOriginAndPath() {
        assertTrue(isOfficialAccountQrUrl("https://www.zhihu.com/account/scan/login/synthetic-token"))
        assertTrue(isOfficialAccountQrUrl("https://www.zhihu.com/account/scan/login/Valid_token-123/"))
        listOf(
            "https://www.zhihu.com/account/scan/login/token?next=x",
            "https://www.zhihu.com/account/scan/login/token#fragment",
            "https://www.zhihu.com/account/scan/login/token?",
            "https://www.zhihu.com/account/scan/login/token#",
            "https://www.zhihu.com/account/scan/login/token/extra",
            "https://www.zhihu.com/account/scan/login/token//",
            "https://www.zhihu.com/account/scan/login/token%2fextra",
            "https://www.zhihu.com/account/scan/login/" + "a".repeat(257),
            "https://www.zhihu.com/account/scan/login/token\u007f",
            "https://www.zhihu.com/account/scan/login/token\u0085",
            "https://@www.zhihu.com/account/scan/login/token",
            "https://www.zhihu.com/account/scan/login/",
            "http://www.zhihu.com/account/scan/login/token",
            "https://www.zhihu.com.evil.invalid/account/scan/login/token",
            "https://evil.invalid/?target=https://www.zhihu.com/account/scan/login/token",
            "https://user:secret@www.zhihu.com/account/scan/login/token",
            "https://www.zhihu.com:444/account/scan/login/token",
            "https://www.zhihu.com/account/scan/login/token\n",
            "x".repeat(8193),
        ).forEach { assertFalse(isOfficialAccountQrUrl(it), it.take(120)) }
    }
}
