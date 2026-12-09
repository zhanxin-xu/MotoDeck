// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.daemon

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 守护进程日志：标准输出已被重定向到 /data/local/tmp/motodeck/motodeckd.log（debug 版为 motodeck-debug/motodeckd-debug.log）。 */
internal object Dlog {
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun i(msg: String) {
        println("${fmt.format(Date())} $msg")
        System.out.flush()
    }

    fun e(msg: String, t: Throwable) {
        i("$msg: $t")
        t.printStackTrace(System.out)
        System.out.flush()
    }
}
