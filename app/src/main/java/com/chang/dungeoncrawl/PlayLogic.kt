package com.chang.dungeoncrawl

/**
 * v4.78 玩法专项纯逻辑（无 Android 依赖，JVM 可测）：
 * 输入缓冲 / 完美闪避反击窗 / 连击衰减 / 天赋草稿流派保底。
 * 全部瞬时量不入存档、不碰生成流与难度数值（v4.76 刚加难真机未验，不叠加）。
 * 唯一数值项：反击窗首个武器直击 ×1.10（单项 ≤15% 已披露），其余零数值。
 */
object PlayLogic {

    // ---- 输入缓冲：CD 尾段提前按键不被吞，窗口外按键照常失效（防延迟误触发）----
    const val ROLL_BUFFER_S = 0.18f
    const val SKILL_BUFFER_S = 0.25f
    const val SWAP_BUFFER_S = 0.18f

    /** 缓冲计时递减（局内时间，暂停不计由调用方保证）。 */
    fun tickBuffer(bufferT: Float, dt: Float): Float =
        if (bufferT <= 0f) 0f else maxOf(0f, bufferT - dt)

    /** 是否该在这一帧执行缓冲动作：缓冲未过期且动作已就绪。 */
    fun shouldFire(bufferT: Float, ready: Boolean): Boolean = bufferT > 0f && ready

    // ---- 完美闪避反击窗：闪掉来袭后 1.5 秒内首个武器直击 +10%，只吃一次 ----
    const val COUNTER_WINDOW_S = 1.5f
    const val COUNTER_DMG_MUL = 1.10f

    /**
     * 反击乘区判定：窗口在场且为武器直击（衍生伤害 fromTalent 不吃、不消费，
     * 技能/宠物/盟友/持续伤害 src 不吃）。src=-1 为即时结算默认武器口径。
     */
    fun counterApplies(counterT: Float, fromTalent: Boolean, src: Int): Boolean =
        counterT > 0f && !fromTalent && (src == -1 || src == Game.SRC_WEAPON)

    // ---- 连击衰减：窗口耗尽不再清零断崖，≥10 连减半并给半窗续命，逐级衰减 ----
    const val COMBO_DECAY_MIN = 10
    const val COMBO_DECAY_WINDOW = 2.0f   // 衰减后窗口（COMBO_WINDOW 4.0 的一半）

    /** 窗口耗尽后的连击数：≥10 减半（向下取整），<10 清零（旧口径）。 */
    fun comboAfterExpiry(combo: Int): Int =
        if (combo >= COMBO_DECAY_MIN) combo / 2 else 0

    /** 里程碑是否已付过（位掩码按里程碑下标）：衰减后重爬同一档不重复发能量。 */
    fun milestonePaid(mask: Int, milestoneIdx: Int): Boolean =
        milestoneIdx >= 0 && mask and (1 shl milestoneIdx) != 0

    fun markMilestonePaid(mask: Int, milestoneIdx: Int): Int =
        if (milestoneIdx < 0) mask else mask or (1 shl milestoneIdx)

    // ---- 天赋草稿流派保底：已持 ≥2 天赋且三张全与已持流派无关时，
    //      末位换一张已持流派卡（不额外掷随机数，构筑不断线、仍保留两张异流派选择）----
    const val DRAFT_PITY_MIN_OWNED = 2

    fun draftNeedsPity(ownedCount: Int, pickTrees: List<Int>, ownedTrees: Set<Int>): Boolean {
        if (ownedCount < DRAFT_PITY_MIN_OWNED || ownedTrees.isEmpty() || pickTrees.isEmpty()) return false
        return pickTrees.none { it in ownedTrees }
    }
}
