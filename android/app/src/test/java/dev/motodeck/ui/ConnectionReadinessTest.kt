// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionReadinessTest {
    @Test fun addingFromGarageRequiresCurrentDaemon() {
        assertEquals(ConnectionReadiness.NEEDS_START, connectionReadiness(current = false, launching = false))
        assertEquals(ConnectionReadiness.READY, connectionReadiness(current = true, launching = false))
    }

    @Test fun waitForStartupToFinishEvenAfterDaemonHandshake() {
        assertEquals(ConnectionReadiness.STARTING, connectionReadiness(current = false, launching = true))
        assertEquals(ConnectionReadiness.STARTING, connectionReadiness(current = true, launching = true))
    }
}
