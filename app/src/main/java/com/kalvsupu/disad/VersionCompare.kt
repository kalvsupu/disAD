package com.kalvsupu.disad

import java.math.BigInteger

/**
 * 版本号比较（纯逻辑，不依赖 Android，便于单元测试）。
 *
 * 规则：SemVer 2.0 的精简实现
 *  · 主/次/修订等数字段逐段按数值比较（2.7.10 > 2.7.9）；
 *  · 正式版 > 同号的预发布版（2.7.2 > 2.7.2-rc.1 > 2.7.2-beta.2）；
 *  · 预发布标识逐个比较：纯数字按数值比；数字 < 字母；字母按字典序；
 *  · 支持 v/V 前缀、+build 后缀，以及不带连字符的写法（2.7.2beta1 / 2.7.2rc1）；
 *  · 解析失败返回 null —— 调用方不得把解析失败当成「旧版本」或「新版本」去提示/通知。
 */
internal object VersionCompare {

    private data class Version(
        val core: List<BigInteger>,
        val pre: List<String>?
    )

    private val VERSION_RE = Regex(
        "^(\\d+(?:\\.\\d+)*)(?:[-. _]?([0-9A-Za-z][0-9A-Za-z.-]*))?$"
    )

    private fun parse(raw: String?): Version? {
        if (raw == null) return null
        var value = raw.trim()
        if (value.isEmpty()) return null
        // 去掉 +build 元数据
        val plus = value.indexOf('+')
        if (plus >= 0) value = value.substring(0, plus)
        // 去掉前导 v / V（只去一层；"vv1.0" 视为非法）
        if (value.startsWith("v") || value.startsWith("V")) value = value.substring(1)
        if (value.isEmpty()) return null
        val m = VERSION_RE.matchEntire(value) ?: return null
        val core = m.groupValues[1].split('.').map { it.toBigIntegerOrNull() ?: return null }
        val preRaw = m.groups[2]?.value
        if (preRaw.isNullOrEmpty()) return Version(core, null)
        val pre = splitPreIdentifiers(preRaw)
        if (pre.isEmpty()) return Version(core, null)
        return Version(core, pre)
    }

    /**
     * 把预发布串拆成标识符列表：
     * "beta.1" → [beta, 1]；"rc1" → [rc, 1]；"beta-2" → [beta, 2]。
     * 拆开字母/数字交界处，让 beta10 > beta2 这类按数值比较符合直觉。
     */
    private fun splitPreIdentifiers(raw: String): List<String> {
        val out = ArrayList<String>()
        for (part in raw.split('.', '-', '_', ' ')) {
            if (part.isEmpty()) continue
            var i = 0
            while (i < part.length) {
                var j = i + 1
                if (part[i].isDigit()) {
                    while (j < part.length && part[j].isDigit()) j++
                } else {
                    while (j < part.length && !part[j].isDigit()) j++
                }
                out.add(part.substring(i, j))
                i = j
            }
        }
        return out
    }

    /**
     * 比较两个版本号。
     * @return 正数 = a 更新；0 = 相同；负数 = a 更旧；null = 任一无法解析（不能下结论）
     */
    fun compare(a: String?, b: String?): Int? {
        val va = parse(a) ?: return null
        val vb = parse(b) ?: return null
        val n = maxOf(va.core.size, vb.core.size)
        for (i in 0 until n) {
            val x = va.core.getOrElse(i) { BigInteger.ZERO }
            val y = vb.core.getOrElse(i) { BigInteger.ZERO }
            val c = x.compareTo(y)
            if (c != 0) return c
        }
        // 核心数字段相同：有预发布标识的更低（正式版更高）
        if (va.pre == null && vb.pre == null) return 0
        if (va.pre == null) return 1
        if (vb.pre == null) return -1
        val pn = maxOf(va.pre.size, vb.pre.size)
        for (i in 0 until pn) {
            if (i >= va.pre.size) return -1
            if (i >= vb.pre.size) return 1
            val x = va.pre[i]
            val y = vb.pre[i]
            if (x == y) continue
            val xn = x.toBigIntegerOrNull()
            val yn = y.toBigIntegerOrNull()
            val c = when {
                xn != null && yn != null -> xn.compareTo(yn)
                xn != null -> -1   // 数字标识 < 字母标识
                yn != null -> 1
                else -> x.compareTo(y, ignoreCase = true)
            }
            if (c != 0) return c
        }
        return 0
    }

    /** remote 是否比 local 新；任一无法解析一律返回 false（不提示更新） */
    fun isNewer(remote: String?, local: String?): Boolean = (compare(remote, local) ?: 0) > 0
}
