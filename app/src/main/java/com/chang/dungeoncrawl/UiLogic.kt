package com.chang.dungeoncrawl

/**
 * v4.77 UI 专项纯逻辑（无 Android 依赖，JVM 可测）：
 * HUD 降噪 / 装备对比箭头 / 商店置灰 / 危险视觉化 / 飘字降噪 / 浮条避让。
 * 只决定「怎么显示」，不碰任何玩法数值、存档与随机生成。
 */
object UiLogic {

    /** 低血危险线：与 HUD 血条 alert 同口径（旧红晕 25% 与血条 30% 两档漂移，本版统一）。 */
    const val DANGER_HP_FRAC = 0.30f

    /** 同屏飘字绘制上限（国际版建议 20）：超出只画 big + 最新小字，旧小字让位。 */
    const val MAX_FLOATERS_DRAWN = 20

    /** 日志浮条在场时目标条下移量（dp）：日志槽高约 44dp + 间隔，防两条叠字。 */
    const val OBJECTIVE_LOG_SHIFT_DP = 50f

    fun isDanger(hp: Int, maxHp: Int): Boolean =
        maxHp > 0 && hp > 0 && hp.toFloat() / maxHp < DANGER_HP_FRAC

    /**
     * 低血红晕 alpha：血越低越重（30%→0、0%→封顶），脉冲只调制 ±25%；
     * reduceFlash 时恒定取中值不闪。返回值恒在 0..130，不遮信息。
     */
    fun dangerVignetteAlpha(hpFrac: Float, pulse01: Float, reduceFlash: Boolean): Int {
        if (hpFrac >= DANGER_HP_FRAC || hpFrac <= 0f) return 0
        val depth = (1f - hpFrac / DANGER_HP_FRAC).coerceIn(0f, 1f)
        val base = 40f + 70f * depth
        val pulse = if (reduceFlash) 0.5f else pulse01.coerceIn(0f, 1f)
        return (base * (0.75f + 0.5f * pulse)).toInt().coerceIn(0, 130)
    }

    /** 对比箭头：新件关键数值 vs 当前件。delta>0 更强 / <0 更弱 / =0 持平（不只靠颜色）。 */
    fun compareMark(delta: Int): String = when {
        delta > 0 -> "▲+$delta"
        delta < 0 -> "▼$delta"
        else -> "＝持平"
    }

    /** 空槽对比：直接穿上即净增，标「▲新」而非伪造差值。 */
    fun compareMarkOrNew(delta: Int, slotEmpty: Boolean): String =
        if (slotEmpty) "▲新" else compareMark(delta)

    /** 商店买不起置灰（不隐藏）：全货位同一判定。 */
    fun shopDimmed(gold: Int, price: Int): Boolean = gold < price

    /**
     * HUD 武器短标签（降噪）：名称 + 结算伤害 + 开刃；耐久数字常态不显示
     * （完整耐久在背包/暂停看），仅钝化时保留警告字样。旧标签带耐久
     * 在 150dp 限宽下截断成「耐120/1…」（v4.76 云机截图实证）。
     */
    fun weaponHudLabel(name: String, shownDmg: Int, forgeLevel: Int, bluntTier: Int): String =
        "$name ~$shownDmg" +
            (if (forgeLevel > 0) " · 开刃+$forgeLevel" else "") +
            when (bluntTier) {
                1 -> " ⚠轻钝"; 2 -> " ⚠重钝"; 3 -> " ⚠破损"; else -> ""
            }

    /** HUD 副武器短标签：同降噪口径（去耐久数字，钝化才警告）。 */
    fun subWeaponHudLabel(name: String, enhanceLv: Int, bluntTier: Int): String =
        "⇄ $name" +
            (if (enhanceLv > 0) " +$enhanceLv" else "") +
            when (bluntTier) {
                1 -> " ⚠轻钝"; 2 -> " ⚠重钝"; 3 -> " ⚠破损"; else -> ""
            }

    /**
     * 飘字绘制选择：总数 ≤ 上限全画；超出时 big 全保留（暴击/升级/警告），
     * 小字只留最新若干补满上限。返回要画的下标集合（升序）。
     * big 本身超上限时只留最新 big（极端情况封顶不变）。
     */
    fun floaterDrawIndices(bigFlags: List<Boolean>, cap: Int = MAX_FLOATERS_DRAWN): List<Int> {
        if (bigFlags.size <= cap) return bigFlags.indices.toList()
        val bigIdx = bigFlags.indices.filter { bigFlags[it] }
        if (bigIdx.size >= cap) return bigIdx.takeLast(cap)
        val smallBudget = cap - bigIdx.size
        val smallIdx = bigFlags.indices.filter { !bigFlags[it] }.takeLast(smallBudget)
        return (bigIdx + smallIdx).sorted()
    }

    /** 目标条纵向避让：日志浮条在场时按其实测高度下移（审查 P1：硬编码 50dp
     *  随字号缩放漂移），测不到高度时回退固定槽高。两者永不叠字。 */
    fun objectiveTopShiftDp(logToastVisible: Boolean, logHeightDp: Float = 0f): Float =
        if (!logToastVisible) 0f
        else if (logHeightDp > 0f) logHeightDp + 6f else OBJECTIVE_LOG_SHIFT_DP
}
