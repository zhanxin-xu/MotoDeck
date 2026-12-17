// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * 实车反馈 issue 模板里的「车型」「版本」两个下拉，由这里按选车型列表和 docs/releases 生成。
 * 加车型或发版后跑一次 `UPDATE_ISSUE_TEMPLATE=1 ./gradlew :app:testDebugUnitTest --tests '*IssueTemplateTest'` 即可更新模板；
 * 不更新时这个测试失败，发版 CI 也会因此失败。
 */
class IssueTemplateTest {
    // 单元测试的工作目录是 android/app
    private val repo = File("../..").canonicalFile
    private val template = File(repo, ".github/ISSUE_TEMPLATE/vehicle-report.yml")

    @Test
    fun vehicleReportDropdownsMatchCatalogAndReleases() {
        val text = template.readText()
        val expected = text
            .replaceBlock("车型", vehicleOptions())
            .replaceBlock("版本", versionOptions())
        if (expected != text && System.getenv("UPDATE_ISSUE_TEMPLATE") == "1") template.writeText(expected)
        else assertEquals(
            "实车反馈模板的下拉选项和车型列表或发布说明不一致；用 UPDATE_ISSUE_TEMPLATE=1 重跑这个测试来更新 ${template.path}",
            expected, text,
        )
    }

    /** 和 App 选车型页同序：通用仪表在前，品牌内的通用入口在前。 */
    private fun vehicleOptions() = VehicleCatalog.byBrand.values.flatten().map { e ->
        val name = "${e.brand} · ${e.profile.model}"
        if (e.referenceModels == null) name else "$name：${e.referenceModels}"
    } + listOf("列表里没有（在测试过程里写明仪表平时用的 App）", "没用 MotoDeck（在测试过程里写明程序和版本）")

    /** 新版本在上。 */
    private fun versionOptions() = File(repo, "docs/releases").listFiles().orEmpty()
        .map { it.name }.filter { it.startsWith("v") && it.endsWith(".md") }
        .map { it.removePrefix("v").removeSuffix(".md") }
        .sortedWith(compareByDescending<String, List<Int>>(VersionOrder) { v -> Regex("\\d+").findAll(v).map { it.value.toInt() }.toList() })
        .plus(listOf("其他版本或自己编译（在测试过程里写明）", "没用 MotoDeck"))

    private object VersionOrder : Comparator<List<Int>> {
        override fun compare(a: List<Int>, b: List<Int>): Int {
            for (i in 0 until maxOf(a.size, b.size)) {
                val c = (a.getOrElse(i) { -1 }).compareTo(b.getOrElse(i) { -1 })
                if (c != 0) return c
            }
            return 0
        }
    }

    private fun String.replaceBlock(name: String, options: List<String>): String {
        val begin = "# 自动生成开始：$name"
        val end = "# 自动生成结束：$name"
        val start = indexOf(begin).also { check(it >= 0) { "模板里缺少「$begin」" } }
        val indent = substring(lastIndexOf('\n', start) + 1, start)
        val stop = indexOf(end, start).also { check(it >= 0) { "模板里缺少「$end」" } }
        val body = options.joinToString("") { "$indent- ${it.yamlQuoted()}\n" }
        return substring(0, start) + begin + "\n" + body + indent + substring(stop)
    }

    private fun String.yamlQuoted() = "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
