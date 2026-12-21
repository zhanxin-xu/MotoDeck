// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.daemon

import dev.motodeck.protocol.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDeviceHostTest {
    private val ours = "02:00:00:4d:44:02"

    @Test
    fun onlyAndroid17AndAboveUseVirtualDevice() {
        assertEquals(37, VirtualDeviceHost.MIN_SDK) // Android 17 = API 37（CINNAMON_BUN）
        assertFalse(VirtualDeviceHost.isEnabled(34)) // 14
        assertFalse(VirtualDeviceHost.isEnabled(35)) // 15
        assertFalse(VirtualDeviceHost.isEnabled(36)) // 16
        assertTrue(VirtualDeviceHost.isEnabled(37)) // 17
        assertTrue(VirtualDeviceHost.isEnabled(38))
    }

    @Test
    fun virtualDeviceFlagsDropOnlyOwnDisplayGroup() {
        val flags = VirtualDeviceHost.virtualDeviceFlags(DaemonService.DISPLAY_FLAGS)
        assertEquals(0, flags and (1 shl 11)) // OWN_DISPLAY_GROUP
        assertEquals(DaemonService.DISPLAY_FLAGS and (1 shl 11).inv(), flags)
        assertEquals(1 shl 10, flags and (1 shl 10)) // TRUSTED 留着，才进得了设备显示组
        assertEquals(1 shl 12, flags and (1 shl 12)) // ALWAYS_UNLOCKED
        assertEquals(0, flags and (1 shl 7)) // 不加 ROTATES_WITH_CONTENT
    }

    @Test
    fun releaseAndDebugUseDifferentAddresses() {
        assertEquals("02:00:00:4d:44:01", VirtualDeviceHost.addressFor(Protocol.APP_PACKAGE))
        assertEquals("02:00:00:4d:44:02", VirtualDeviceHost.addressFor(Protocol.DEBUG_PACKAGE))
        assertNotEquals(VirtualDeviceHost.addressFor(Protocol.APP_PACKAGE), VirtualDeviceHost.addressFor(Protocol.DEBUG_PACKAGE))
    }

    @Test
    fun commandsAreArgumentArrays() {
        assertArrayEquals(arrayOf("cmd", "companiondevice", "list", "0"), VirtualDeviceHost.listArgs(0))
        assertArrayEquals(
            arrayOf("cmd", "companiondevice", "associate", "0", "com.android.shell", ours, "android.app.role.COMPANION_DEVICE_APP_STREAMING"),
            VirtualDeviceHost.associateArgs(0, ours),
        )
        assertArrayEquals(
            arrayOf(
                "cmd", "companiondevice", "associate", "0", "com.android.shell",
                "--mac-address", ours, "--profile", "android.app.role.COMPANION_DEVICE_APP_STREAMING",
            ),
            VirtualDeviceHost.associateOptionArgs(0, ours),
        )
        assertArrayEquals(
            arrayOf("cmd", "companiondevice", "disassociate", "0", "com.android.shell", ours),
            VirtualDeviceHost.disassociateArgs(0, ours),
        )
    }

    @Test
    fun parseAndroid14List() {
        val list = """
            com.example.watch aa:bb:cc:dd:ee:ff 1
            com.android.shell 02:00:00:4d:44:01 2
            com.android.shell 02:00:00:4d:44:02 5
        """.trimIndent()
        assertEquals(5, VirtualDeviceHost.parseAssociationId(list, "com.android.shell", ours))
        assertEquals(2, VirtualDeviceHost.parseAssociationId(list, "com.android.shell", "02:00:00:4D:44:01"))
    }

    @Test
    fun parseAospMainList() {
        val list = """
            Max ID: 7
            Association ID | Package Name | Mac Address
            3 | com.android.shell | 02:00:00:4e:4c:01
            7 | com.android.shell | 02:00:00:4d:44:02
        """.trimIndent()
        assertEquals(7, VirtualDeviceHost.parseAssociationId(list, "com.android.shell", ours))
        assertNull(VirtualDeviceHost.parseAssociationId(list, "com.android.shell", "02:00:00:4d:44:01"))
    }

    @Test
    fun parseHyperOsList() {
        val list = """
            Max ID: 1
            Association{mId=1, mUserId=0, mPackageName='com.android.shell', mDeviceMacAddress=02:00:00:4d:44:02, mDisplayName='android.app.role.COMPANION_DEVICE_APP_STREAMING', mDeviceProfile='android.app.role.COMPANION_DEVICE_APP_STREAMING', mSelfManaged=false, mRevoked=false}
            Association{mId=4, mUserId=0, mPackageName='com.example.other', mDeviceMacAddress=02:00:00:4d:44:01, mSelfManaged=false}
        """.trimIndent()
        assertEquals(1, VirtualDeviceHost.parseAssociationId(list, "com.android.shell", ours))
        // 地址相同但包名不是 shell：不是我们的
        assertNull(VirtualDeviceHost.parseAssociationId(list, "com.android.shell", "02:00:00:4d:44:01"))
    }

    @Test
    fun parseEmptyOrErrorOutput() {
        assertNull(VirtualDeviceHost.parseAssociationId("", "com.android.shell", ours))
        assertNull(VirtualDeviceHost.parseAssociationId("Max ID: 0", "com.android.shell", ours))
        assertNull(VirtualDeviceHost.parseAssociationId("Exception occurred while executing 'list':", "com.android.shell", ours))
    }
}
