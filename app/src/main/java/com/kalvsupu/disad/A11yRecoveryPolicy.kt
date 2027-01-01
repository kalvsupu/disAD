package com.kalvsupu.disad

/**
 * 无障碍自动恢复的决策状态机（纯逻辑，不依赖 Android，便于单元测试）。
 *
 * 把三件事分开看、分开记：
 *  · listed  = 本服务是否在系统「已启用的无障碍服务」列表里（Settings.Secure）
 *  · global  = 系统无障碍总开关（Settings.Secure）
 *  · running = 无障碍服务当前是否真的连着（SkipAdAccessibilityService.running）
 *
 * 运行期间触发自动写回必须同时满足：
 *  1) 本进程内已经建立过基线；
 *  2) 本进程内曾经观察到「listed=true 且 global=true」（武装 armed）；
 *  3) 本次 listed 从 true → false（运行期间被系统移出列表）；
 *  4) global 仍为 true —— 运行期间总开关从 true→false 视为用户主动关闭，
 *     直接解除武装，不写回；
 *  5) 用户开启了自动写回，且 Shizuku 已安装/运行/授权（shizukuReady）。
 *
 * 应用彻底退出后重新启动（新进程）→ 策略实例是新的，第一次建立基线：
 *  - 启动时「自动写回」开关已开，且本服务未启用（不在列表）或总开关关闭，Shizuku 已就绪
 *    → 立即自动写回一次（把服务补进列表并把总开关置 1，例如系统关掉后用户重新打开 App）；
 *  - Shizuku 暂未就绪（binder 还没起来/还没授权）→ 记下「启动待恢复」，
 *    等 Shizuku 就绪后的下一次检查再写回；
 *  - 启动时本服务已启用且总开关开 → 武装，之后运行期间被移除才自动写回。
 */
internal class A11yRecoveryPolicy {

    data class Snap(val listed: Boolean, val global: Boolean, val running: Boolean)

    data class Decision(
        val baseline: Boolean,
        val trigger: Boolean,
        val reason: String?,
        /** 需要写入日志的说明；没有值得记录的变化时为 null */
        val log: String?
    )

    private var hasBaseline = false
    private var prevListed = false
    private var prevGlobal = false
    private var prevRunning = false

    /** 启动时检测到本服务未启用、但 Shizuku 尚未就绪：等就绪后再写回一次 */
    private var startupRecoveryPending = false

    /** 是否已武装：本进程内见过本服务处于启用状态（listed && global） */
    var armed = false
        private set

    fun step(s: Snap, where: String, autoEnabled: Boolean, shizukuReady: Boolean): Decision {
        val notes = ArrayList<String>(4)
        if (!hasBaseline) {
            hasBaseline = true
            prevListed = s.listed
            prevGlobal = s.global
            prevRunning = s.running
            armed = s.listed && s.global
            var startupTrigger = false
            var startupReason: String? = null
            val needRestore = !s.listed || !s.global
            if (needRestore) {
                if (!autoEnabled) {
                    notes.add("启动时无障碍未完全启用（已列出=${s.listed} 总开关=${s.global}），自动写回开关未开 → 不写回；")
                } else if (shizukuReady) {
                    startupTrigger = true
                    startupReason = when {
                        !s.listed && !s.global -> "应用重启后检测到无障碍已关闭（$where）"
                        !s.listed -> "应用重启后检测到无障碍服务未启用（$where）"
                        else -> "应用重启后检测到无障碍总开关已关闭（$where）"
                    }
                    notes.add("启动时无障碍未完全启用（已列出=${s.listed} 总开关=${s.global}）：自动写回开关已开、Shizuku 已就绪 → 触发自动写回；")
                } else {
                    startupRecoveryPending = true
                    notes.add("启动时无障碍未完全启用（已列出=${s.listed} 总开关=${s.global}）：自动写回开关已开，但 Shizuku 尚未就绪 → 等待就绪后写回；")
                }
            }
            notes.add(
                "建立基线（$where）：已列出=${s.listed} 总开关=${s.global} 服务运行=${s.running} " +
                    "自动写回开关=$autoEnabled Shizuku就绪=$shizukuReady → " +
                    when {
                        startupTrigger -> "已触发启动写回"
                        armed -> "已武装（之后运行期间被系统移除时才自动写回）"
                        startupRecoveryPending -> "等待 Shizuku 就绪后写回"
                        else -> "未武装（启动时未启用且不满足写回条件）"
                    }
            )
            return Decision(
                baseline = true,
                trigger = startupTrigger,
                reason = startupReason,
                log = notes.joinToString("")
            )
        }

        // Shizuku 就绪后的启动恢复：启动基线时未触发、一直等到现在
        if (startupRecoveryPending) {
            if (s.listed && s.global) {
                startupRecoveryPending = false
                notes.add("启动待恢复期间本服务已被启用（$where）→ 取消待恢复；")
            } else if (!autoEnabled) {
                startupRecoveryPending = false
                notes.add(
                    "启动待恢复期间自动写回开关已关闭（$where）→ 取消待恢复；"
                )
            } else if (shizukuReady) {
                startupRecoveryPending = false
                prevListed = s.listed
                prevGlobal = s.global
                prevRunning = s.running
                notes.add("Shizuku 已就绪（$where）：启动时无障碍未完全启用且自动写回已开 → 触发自动写回；")
                return Decision(
                    baseline = false,
                    trigger = true,
                    reason = when {
                        !s.listed && !s.global -> "应用重启后检测到无障碍已关闭（$where）"
                        !s.listed -> "应用重启后检测到无障碍服务未启用（$where）"
                        else -> "应用重启后检测到无障碍总开关已关闭（$where）"
                    },
                    log = notes.joinToString("")
                )
            }
        }

        val wasListed = prevListed
        val wasGlobal = prevGlobal
        val wasRunning = prevRunning

        // 总开关由开→关：解除武装（用户主动关闭无障碍总开关，或系统关闭了总开关，都不应被我们擅自打开）
        if (wasGlobal && !s.global) {
            if (armed) {
                notes.add("总开关 开→关（$where）：视为用户主动关闭，解除自动恢复武装，不写回；")
            }
            armed = false
        }
        // 观察到本服务已启用（列表 + 总开关都开）→ 武装
        if (s.listed && s.global) {
            if (!armed) notes.add("观察到本服务处于已启用状态（$where），武装自动恢复；")
            armed = true
        }

        var trigger = false
        var reason: String? = null
        if (wasListed && !s.listed) {
            when {
                !s.global ->
                    notes.add("本服务从已启用列表消失（$where），但总开关同时/已经关闭 → 不写回；")
                !armed ->
                    notes.add("本服务从已启用列表消失（$where），但此前未武装 → 不写回；")
                !autoEnabled ->
                    notes.add("本服务从已启用列表消失（$where），但「Shizuku 自动写回」开关未开 → 不写回；")
                !shizukuReady ->
                    notes.add("本服务从已启用列表消失（$where），但 Shizuku 未安装/服务未运行/未授权 → 无法写回；")
                else -> {
                    trigger = true
                    reason = "运行期间系统把 disAD 的无障碍服务移出已启用列表（$where）"
                    notes.add(
                        "本服务被移出已启用列表（$where）：已武装、总开关仍开、自动写回已开且 Shizuku 就绪 → 触发自动写回；"
                    )
                }
            }
        } else if (wasListed && s.listed && wasRunning && !s.running) {
            // 设置列表仍在但服务没连上：不是「设置被改」，写回设置解决不了，不能混淆成列表丢失
            notes.add("服务运行状态 running true→false，但系统设置里本服务仍已启用（$where）：不是列表丢失 → 不写回；")
        }

        // 启动时未武装、后来被系统恢复成启用？上面 listed&&global 已武装，这里不重复
        prevListed = s.listed
        prevGlobal = s.global
        prevRunning = s.running
        return Decision(
            baseline = false,
            trigger = trigger,
            reason = reason,
            log = notes.joinToString("").ifEmpty { null }
        )
    }
}
