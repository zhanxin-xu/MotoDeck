// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck

import dev.motodeck.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 正式版和 debug 版同时安装时，守护进程的进程名、目录、pid 文件必须互不相同。 */
class ProtocolPackagesTest {
    private val release = Protocol.APP_PACKAGE
    private val debug = Protocol.DEBUG_PACKAGE

    @Test
    fun releaseKeepsOriginalNames() {
        assertEquals("motodeckd", Protocol.niceName(release))
        assertEquals("/data/local/tmp/motodeck", Protocol.dir(release))
        assertEquals("/data/local/tmp/motodeck/motodeckd.pid", Protocol.pidFile(release))
        assertEquals("/data/local/tmp/motodeck/motodeckd.log", Protocol.log(release))
    }

    @Test
    fun debugIsSeparate() {
        assertEquals("dev.motodeck.debug", debug)
        assertEquals("motodeckd-debug", Protocol.niceName(debug))
        assertNotEquals(Protocol.dir(release), Protocol.dir(debug))
        assertNotEquals(Protocol.pidFile(release), Protocol.pidFile(debug))
    }

    @Test
    fun launchCommandTargetsOwnPackage() {
        val cmd = Protocol.launchCommand(10186, debug)
        assertTrue(cmd.contains("pm path dev.motodeck.debug "))
        assertTrue(cmd.contains("--nice-name=motodeckd-debug "))
        assertTrue(cmd.contains(" 10186 dev.motodeck.debug "))
        assertTrue(cmd.contains("pidof motodeckd-debug)"))
    }

    @Test
    fun rejectsOtherPackages() {
        assertFalse(Protocol.isAppPackage("com.example.evil"))
        assertFalse(Protocol.isAppPackage("dev.motodeck.other"))
        assertThrows(IllegalArgumentException::class.java) { Protocol.launchCommand(10186, "com.example.evil") }
    }

    @Test
    fun daemonOnlyReadsDebugSwitches() {
        assertTrue(Protocol.isReadableGlobalSetting("adb_enabled"))
        assertTrue(Protocol.isReadableGlobalSetting("development_settings_enabled"))
        assertTrue(Protocol.isReadableGlobalSetting("adb_wifi_enabled"))
        assertFalse(Protocol.isReadableGlobalSetting("android_id"))
        assertFalse(Protocol.isReadableGlobalSetting("adb_enabled; reboot"))
        assertFalse(Protocol.isReadableGlobalSetting(null))
    }
}
