// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import org.junit.Assert.assertEquals
import org.junit.Test

class RetrySpecTest {
    @Test
    fun backoffFollowsDesignAndCapsAtLast() {
        val r = RetrySpec()
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 8000L), (0 until r.maxAttempts).map { r.delayFor(it) })
        assertEquals(5, r.maxAttempts)
    }
}
