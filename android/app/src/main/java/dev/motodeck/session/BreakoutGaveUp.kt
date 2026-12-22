// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

/**
 * 破局两次都没解开的应用：本次会话在同样的形状下不再对它脉冲，免得每次切过来都闪一下。
 *
 * 连同当时的宽高比一起记：显示区域左右收得多、剩下的接近方形时（高德约 1.28∶1），应用自己就用竖屏布局，怎么破局都没用；
 * 拖宽以后又能横屏，要重新试，否则画面会一直停在竖条（2026-12-22 实测）。
 */
internal class BreakoutGaveUp {
    /** 包名 → 失败过的最宽的宽高比。 */
    private val widest = HashMap<String, Double>()

    @Synchronized
    fun add(pkg: String, width: Int, height: Int) {
        widest[pkg] = maxOf(widest[pkg] ?: 0.0, width.toDouble() / height)
    }

    /** 比失败过的形状宽出 1% 以上才再试，避开取整的误差。 */
    @Synchronized
    fun contains(pkg: String, width: Int, height: Int): Boolean =
        widest[pkg]?.let { width.toDouble() / height <= it * 1.01 } ?: false
}
