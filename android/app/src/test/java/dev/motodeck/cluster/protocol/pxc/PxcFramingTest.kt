// SPDX-License-Identifier: AGPL-3.0-only
// 用例改写自 CarWithin（xmz28，AGPL-3.0）TailingProtocolTest.java。
package dev.motodeck.cluster.protocol.pxc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

class PxcFramingTest {
    private fun fragmented(bytes: ByteArray, step: Int): InputStream = object : ByteArrayInputStream(bytes) {
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(step, len))
    }

    @Test
    fun auxiliaryFramesSurviveFragmentation() {
        val stream = ByteArrayOutputStream()
        stream.write(PxcFraming.auxiliary(16, 7, ByteArray(204)))
        stream.write(PxcFraming.auxiliary(112, 8, null))
        stream.write(PxcFraming.auxiliary(64, 9, null))
        val input = fragmented(stream.toByteArray(), 3)
        val a = PxcFraming.readAuxiliary(input)
        assertEquals(16, a.command); assertEquals(7, a.token); assertEquals(204, a.payload.size)
        assertEquals(112, PxcFraming.readAuxiliary(input).command)
        assertEquals(64, PxcFraming.readAuxiliary(input).command)
        assertEquals(-1, input.read())
    }

    @Test
    fun capturedHeartbeatIsExact() {
        val captured = byteArrayOf(0, 0, 0, 112, 16, 0, 0, 0, 16, 0, 0, 112, 0, 0, 0, 0)
        assertArrayEquals(captured, PxcFraming.message(0x70000000))
        assertEquals(0x70000000, PxcFraming.read(fragmented(captured, 1)).command)
    }

    @Test
    fun coalescedControlFramesStaySeparateAndKeepInstrumentTag() {
        val out = ByteArrayOutputStream()
        out.write(PxcFraming.message(0x10000))
        out.write(PxcFraming.message(0x10010, 5, "{}"))
        val input = ByteArrayInputStream(out.toByteArray())
        assertEquals(0x10000, PxcFraming.read(input, true).command)
        val second = PxcFraming.read(input, true)
        assertEquals(5, second.id); assertArrayEquals(byteArrayOf(123, 125), second.payload)
    }

    @Test(expected = IOException::class)
    fun instrumentTagRejectedWhenNotAllowed() { PxcFraming.read(ByteArrayInputStream(PxcFraming.message(1, 3))) }

    @Test(expected = IOException::class)
    fun corruptLengthFailsBeforeAllocating() {
        val p = PxcFraming.message(1); p[7] = 127; PxcFraming.read(ByteArrayInputStream(p))
    }

    @Test(expected = EOFException::class)
    fun partialHeaderFails() { PxcFraming.read(ByteArrayInputStream(ByteArray(10))) }
}
