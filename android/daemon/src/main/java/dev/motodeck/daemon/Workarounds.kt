// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// Portions adapted from scrcpy (Apache-2.0):
//   Copyright (C) 2018 Genymobile
//   Copyright (C) 2018-2026 Romain Vimont
// The ActivityThread / system Context / FakeContext setup follows scrcpy server's
// Workarounds and FakeContext. See THIRD_PARTY_NOTICES.md.
package dev.motodeck.daemon

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo

/** 让 app_process 进程拥有一个可用的 Context（身份为 com.android.shell），以便使用 DisplayManager 等框架类。 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal object Workarounds {
    const val SHELL_PKG = "com.android.shell"

    private val atClass: Class<*> = Class.forName("android.app.ActivityThread")
    private lateinit var activityThread: Any

    fun apply() {
        val ctor = atClass.getDeclaredConstructor().apply { isAccessible = true }
        activityThread = ctor.newInstance()
        setField(atClass, null, "sCurrentActivityThread", activityThread)
        atClass.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(activityThread, true)

        runCatching {
            val cc = Class.forName("android.app.ConfigurationController")
            val ati = Class.forName("android.app.ActivityThreadInternal")
            val c = cc.getDeclaredConstructor(ati).apply { isAccessible = true }
            setField(atClass, activityThread, "mConfigurationController", c.newInstance(activityThread))
        }.onFailure { Dlog.i("fillConfigurationController: $it") }

        runCatching {
            val abd = Class.forName("android.app.ActivityThread\$AppBindData")
            val data = abd.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            setField(abd, data, "appInfo", ApplicationInfo().apply { packageName = SHELL_PKG })
            setField(atClass, activityThread, "mBoundApplication", data)
        }.onFailure { Dlog.i("fillAppInfo: $it") }

        runCatching {
            val app = Instrumentation.newApplication(Application::class.java, FakeContext(systemContext()))
            setField(atClass, activityThread, "mInitialApplication", app)
        }.onFailure { Dlog.i("fillAppContext: $it") }
    }

    fun systemContext(): Context =
        atClass.getDeclaredMethod("getSystemContext").invoke(activityThread) as Context

    private fun setField(c: Class<*>, o: Any?, name: String, v: Any?) {
        c.getDeclaredField(name).apply { isAccessible = true }.set(o, v)
    }
}

internal class FakeContext(base: Context) : ContextWrapper(base) {
    override fun getPackageName(): String = Workarounds.SHELL_PKG
    override fun getOpPackageName(): String = Workarounds.SHELL_PKG
    override fun getAttributionSource(): AttributionSource =
        AttributionSource.Builder(2000).setPackageName(Workarounds.SHELL_PKG).build()
    override fun getDeviceId(): Int = 0
    override fun getApplicationContext(): Context = this
}
