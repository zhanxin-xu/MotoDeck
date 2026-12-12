// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone

class EasyRideRepliesTest {
    private fun request(width: Int, height: Int, encoder: Int) =
        ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putShort(width.toShort()).putShort(height.toShort()).putInt(30).putInt(encoder).array()

    private fun encoderOf(reply: ByteArray) = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).getInt(0)

    @Test
    fun sizesRoundToTheNearestMultipleOf16AndShrinkToFit() {
        assertEquals(640 to 352, EasyRideReplies.round16(640, 352))
        assertEquals(640 to 352, EasyRideReplies.round16(648, 360))   // 余 8 舍去
        assertEquals(656 to 368, EasyRideReplies.round16(649, 361))   // 余 9 进位
        assertEquals(1296 to 720, EasyRideReplies.round16(1290, 725))
        val (w, h) = EasyRideReplies.round16(2560, 1440)
        assertTrue(w.toLong() * h <= 1920L * 1080L && w % 16 == 0 && h % 16 == 0)
        assertEquals(16.0 / 9, w.toDouble() / h, 0.05)
    }

    @Test
    fun encoderFollowsTheRequestUnlessFixed() {
        val official = EasyRideOptions()
        assertEquals(1, encoderOf(EasyRideReplies.mediaConfig(request(640, 352, 0), official)))
        assertEquals(2, encoderOf(EasyRideReplies.mediaConfig(request(640, 352, 2), official)))
        assertEquals(4, encoderOf(EasyRideReplies.mediaConfig(request(640, 352, 4), official)))
        assertEquals(0, encoderOf(EasyRideReplies.mediaConfig(request(640, 352, 3), official)))
        assertEquals(3, encoderOf(EasyRideReplies.mediaConfig(request(640, 352, 2), EasyRideOptions.KOVE)))
        assertEquals(8, EasyRideReplies.mediaConfig(request(640, 352, 2), official).size)
    }

    @Test
    fun timeCarriesDateTimeOnlyWhenTheInstrumentAsks() {
        val utc = TimeZone.getTimeZone("UTC")
        assertFalse(EasyRideReplies.time(JSONObject(), 0, utc).has("dateTime"))
        assertEquals("01.01.1970 00:00:00:000",
            EasyRideReplies.time(JSONObject().put("supportSyncCorrectTime", true), 0, utc).getString("dateTime"))
        assertEquals("01:01:1970 00:00:00:000",
            EasyRideReplies.time(JSONObject().put("supportSyncCorrectTime", true).put("channel", "21313"), 0, utc).getString("dateTime"))
    }

    @Test
    fun configExtendEchoesSupportFunction() {
        val (reply, movie) = EasyRideReplies.configExtend("{\"supportFunction\":3,\"viewAreaConfig\":{}}".toByteArray())
        val json = JSONObject(String(reply))
        assertEquals(3, json.getInt("supportFunction")); assertEquals(0, json.getJSONObject("viewAreaConfig").getInt("state"))
        assertTrue(movie)
        assertFalse(EasyRideReplies.configExtend("{}".toByteArray()).second)
    }
}
