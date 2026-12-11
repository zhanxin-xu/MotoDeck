// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import org.junit.Assert.assertEquals
import org.junit.Test

class ProxyTextTest {
    @Test fun 没有组字时原样同步() {
        assertEquals("加油站", ProxyText.committed("加油站", null, null))
    }

    @Test fun 末尾拼音组字中不同步() {
        assertEquals("加油", ProxyText.committed("加油zhan", 2, 6))
    }

    @Test fun 中间组字只去掉组字部分() {
        assertEquals("加站", ProxyText.committed("加you站", 1, 4))
    }

    @Test fun 越界的组字区间不崩() {
        assertEquals("ab", ProxyText.committed("abc", 2, 9))
        assertEquals("abc", ProxyText.committed("abc", 5, 1))
    }
}
