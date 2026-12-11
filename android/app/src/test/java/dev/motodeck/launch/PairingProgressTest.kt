// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch

import dev.motodeck.launch.PairingProgress.Failure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLProtocolException

class PairingProgressTest {
    @Test fun 配对码只留数字且必须6位() {
        assertEquals("123456", PairingProgress.normalizeCode("123456"))
        assertEquals("123456", PairingProgress.normalizeCode(" 123 456 "))
        assertEquals("123456", PairingProgress.normalizeCode("１２３４５６"))
        assertNull(PairingProgress.normalizeCode("12345"))
        assertNull(PairingProgress.normalizeCode("1234567"))
        assertNull(PairingProgress.normalizeCode(""))
        assertNull(PairingProgress.normalizeCode(null))
    }

    @Test fun 连不上端口说明弹窗已关() {
        assertEquals(Failure.DIALOG_CLOSED, PairingProgress.classify(ConnectException("Connection refused")))
        assertEquals(Failure.DIALOG_CLOSED, PairingProgress.classify(SocketTimeoutException()))
        assertEquals(Failure.DIALOG_CLOSED, PairingProgress.classify(IOException("x", ConnectException())))
    }

    @Test fun 报文交换失败是配对码不对() {
        // libadb PairingConnectionCtx 在 SPAKE2 校验不过时抛这条
        assertEquals(Failure.WRONG_CODE, PairingProgress.classify(IOException("Exchanging message wasn't successful.")))
        assertEquals(Failure.WRONG_CODE, PairingProgress.classify(SSLProtocolException("handshake")))
        assertEquals(Failure.WRONG_CODE, PairingProgress.classify(null))
    }

    @Test fun 其他异常给通用提示() {
        assertEquals(Failure.OTHER, PairingProgress.classify(IllegalStateException("boom")))
        Failure.entries.forEach { assert(PairingProgress.failureMessage(it).isNotBlank()) }
    }
}
