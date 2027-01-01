/*
 * FamilyGuard 多信号风险评估引擎（纯 JVM，无 Android 依赖，可直接单测）
 *
 * 设计来源：
 *  - Anti-Theft-Android-App（MIT, Copyright (c) 2025 Ramtin）离线风险状态机与评分思路
 *  - mobile-device-security（MIT, Copyright (c) 2026 小螃蟹）「黄金一小时」处置优先级
 * 仅借鉴评分与状态转移逻辑，未复制其源码；紧急号码拨号与语音认证明确不移植。
 *
 * 红线：断网本身绝不直接触发锁机，只作为低权重信号参与评分。
 */
package com.neubofy.veto.family.core

/** 参与评分的信号种类。权重固定且可单测，避免运行时被随意调参。 */
enum class RiskSignal(val weight: Int) {
    SIM_REMOVED(45),          // 拔卡：强信号，但仍需与历史插卡记录配合
    SIM_SWAPPED(50),          // 换卡：最强离线信号
    NEW_NETWORK(15),          // 陌生 Wi-Fi：中等信号
    OFFLINE_LONG(10),         // 长时间断网：低权重，绝不单独锁机
    POWER_MENU_ATTEMPT(25),   // 锁机态尝试关机
    UNLOCK_FAIL_STREAK(35),   // 连续解锁失败
    MOTION_AT_NIGHT(10)       // 夜间异常移动
}

enum class RiskLevel { SAFE, SUSPICIOUS, HIGH, CRITICAL }

data class RiskInput(
    val signals: Set<RiskSignal> = emptySet(),
    val everHadSim: Boolean = false,
    val isLocked: Boolean = false,
    val guardActive: Boolean = false
)

data class RiskAssessment(
    val score: Int,
    val level: RiskLevel,
    /** 是否建议本机自动进入锁机（对应 Anti-Theft MVP 的离线自动升级）。 */
    val shouldAutoLock: Boolean,
    /** 是否建议立即取证（拍照/定位/录音摘要）。 */
    val shouldCapture: Boolean,
    val reasons: List<String>
)

object RiskEngine {
    /** 自动锁机阈值：必须达到 CRITICAL 且不含任何「仅断网」构成。 */
    const val AUTO_LOCK_THRESHOLD = 80
    const val HIGH_THRESHOLD = 55
    const val SUSPICIOUS_THRESHOLD = 20

    fun assess(input: RiskInput): RiskAssessment {
        var score = 0
        val reasons = ArrayList<String>()

        for (s in input.signals) {
            // 防误锁：从未插过卡时 SIM_REMOVED 不计分（空卡槽 ABSENT）
            if (s == RiskSignal.SIM_REMOVED && !input.everHadSim) continue
            score += s.weight
            reasons.add(labelOf(s))
        }

        // 已锁机/警戒态下同分信号威胁更高，但不再叠加到无限大
        if (input.isLocked) {
            score += 10
            reasons.add("设备已处于锁机态")
        } else if (input.guardActive) {
            score += 5
            reasons.add("设备处于警戒态")
        }

        // 红线：断网单独出现绝不自动锁机
        val onlyOffline = input.signals.isNotEmpty() &&
            input.signals.all { it == RiskSignal.OFFLINE_LONG || it == RiskSignal.MOTION_AT_NIGHT }

        val level = when {
            score >= AUTO_LOCK_THRESHOLD -> RiskLevel.CRITICAL
            score >= HIGH_THRESHOLD -> RiskLevel.HIGH
            score >= SUSPICIOUS_THRESHOLD -> RiskLevel.SUSPICIOUS
            else -> RiskLevel.SAFE
        }

        return RiskAssessment(
            score = score,
            level = level,
            shouldAutoLock = level == RiskLevel.CRITICAL && !onlyOffline,
            shouldCapture = level != RiskLevel.SAFE,
            reasons = reasons
        )
    }

    fun labelOf(s: RiskSignal): String = when (s) {
        RiskSignal.SIM_REMOVED -> "SIM 卡被拔出"
        RiskSignal.SIM_SWAPPED -> "检测到更换 SIM 卡"
        RiskSignal.NEW_NETWORK -> "接入陌生 Wi-Fi"
        RiskSignal.OFFLINE_LONG -> "长时间离线"
        RiskSignal.POWER_MENU_ATTEMPT -> "锁机态尝试关机"
        RiskSignal.UNLOCK_FAIL_STREAK -> "连续解锁失败"
        RiskSignal.MOTION_AT_NIGHT -> "夜间异常移动"
    }
}
