// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import android.content.Context
import android.os.Handler
import android.os.Looper

/** 按扫码绑定（[EasyConnBinding]）连仪表：二维码写的是直连设备就走 Wi‑Fi 直连，写的是热点就请求系统连上它。 */
internal class EasyConnQrLink(context: Context, binding: EasyConnBinding, cb: ClusterLink.Callbacks) : ClusterLink {
    private val link: ClusterLink = if (binding.isHotspot) EasyConnApLink(context, { binding.resolve() as? EasyConnQr.Hotspot }, cb)
        else (binding.resolve() as? EasyConnQr.P2p)?.let { EasyConnP2pLink(context, it, cb) } ?: Unusable(cb)

    override fun start() = link.start()
    override fun close() = link.close()

    /** 保存的内容读不出来。 */
    private class Unusable(private val cb: ClusterLink.Callbacks) : ClusterLink {
        override fun start() { Handler(Looper.getMainLooper()).post { cb.onFailed("保存的仪表信息已失效，请重新扫码") } }
        override fun close() {}
    }
}
