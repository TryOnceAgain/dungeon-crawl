package com.chang.dungeoncrawl

import kotlin.math.pow

/**
 * v4.51 音响优化纯逻辑（评审团清单轮 4/5 共识 A-H，MiniMax 思考耗尽空回复）：
 * 响度层级目标、优先级分级、变调范围、金币阶梯、BGM 配平/duck 参数。
 * 全部纯函数 JVM 可测；音频随机只在 Sfx 侧，绝不碰游戏 RNG（生成确定性零影响）。
 * 听感真机未验（云机听不了声音，验证靠 RMS/峰值/频谱实测数据）。
 */
object AudioLogic {

    // ---- A 响度层级（gen_audio.py RMS_TARGET_DB 同口径，烘焙进 ogg）----
    // 旧版全峰值归一 RMS 极差 8.6dB；现事件层 -10~-11 / 战斗层 -11~-12.5 /
    // 武器层 -13.5 / 环境 UI 层 -14~-15，相邻层级差 >=0.5dB 可闻。
    val RMS_TARGET_DB: Map<String, Double> = mapOf(
        "boss" to -10.0, "explosion" to -10.0, "victory" to -10.5,
        "levelup" to -10.5, "die" to -10.5, "combo" to -11.0, "hurt" to -11.0,
        "hitheavy" to -11.5, "crit" to -12.0, "chest" to -12.0,
        "door" to -12.5, "skill" to -12.5, "potion" to -13.0, "hit" to -13.5,
        "coin" to -14.0, "shoot" to -14.5, "swing" to -14.5,
        "roll" to -15.0, "click" to -15.0
    )
    const val WEAPON_RMS_DB = -13.5

    fun rmsTargetDb(name: String): Double =
        RMS_TARGET_DB[name] ?: if (name.startsWith("wpn_")) WEAPON_RMS_DB else -13.5

    // ---- D 优先级三档（SoundPool priority，满流时低档先被挤）----
    // 3=保命/大事件（受击/Boss/胜利/升级/爆炸），2=战斗反馈，1=环境/UI/高频小音
    fun priorityOf(name: String): Int = when (name) {
        "hurt", "boss", "victory", "levelup", "explosion" -> 3
        "crit", "hitheavy", "die", "combo", "skill", "chest", "door" -> 2
        else -> 1
    }
    const val MAX_STREAMS = 12   // 8→12（散射+连击刷屏不挤保命音）

    // ---- B 重复音变调（抗疲劳）：高频重复音 rate 0.95-1.05 随机 ----
    // jingle 类（升级/胜利/Boss/连击/宝箱）不变调保旋律识别；click 不变调保 UI 一致感
    private val PITCH_VAR = setOf("hit", "hitheavy", "crit", "coin", "swing",
        "roll", "shoot", "hurt", "potion")
    fun pitchVaries(name: String): Boolean =
        name in PITCH_VAR || name.startsWith("wpn_")
    const val PITCH_MIN = 0.95f
    const val PITCH_MAX = 1.05f
    /** u∈[0,1) → rate（纯函数，随机源在 Sfx 侧）。 */
    fun pitchRate(u: Float): Float =
        PITCH_MIN + (PITCH_MAX - PITCH_MIN) * u.coerceIn(0f, 0.999f)

    // ---- C 金币连拾音高阶梯：1.2s 窗口内每枚 +1 半音，封顶 +6 半音 ----
    const val COIN_LADDER_WINDOW_MS = 1200L
    const val COIN_LADDER_MAX = 6
    /** step=窗口内第几枚（0 起）→ rate=2^(min(step,6)/12)。 */
    fun coinRate(step: Int): Float =
        2.0.pow(step.coerceIn(0, COIN_LADDER_MAX) / 12.0).toFloat()

    // ---- G BGM 逐轨配平：八轨实测 RMS 归一到 -17.5dB（运行时增益 trim）----
    // 实测（ffmpeg volumedetect）：石砌-17.6 熔火-18.3 寒冰-17.5 虚空-16.9 深渊-18.9
    // v4.76 场景三轨：菜单-18.5 精英-19.8 Boss-20.4（Boss trim 夹 +2.5dB 后约 -17.9）
    val BGM_MEASURED_RMS_DB = doubleArrayOf(-17.6, -18.3, -17.5, -16.9, -18.9, -18.5, -19.8, -20.4)
    // v4.76 场景轨号（下标与 Sfx.BGM_BY_THEME 一致）：0-4 五主题 / 5 菜单营地 / 6 精英房 / 7 Boss 战
    const val BGM_MENU = 5
    const val BGM_ELITE = 6
    const val BGM_BOSS = 7
    /** v4.76 场景选轨纯函数：同房存活 Boss > 同房存活精英 > 当前层主题轨。
     *  同轨重复返回同号，Sfx.setMusicTheme 内部无操作不重起；ducking/交叉淡化不变。 */
    fun bgmTrackFor(theme: Int, bossHere: Boolean, eliteHere: Boolean): Int = when {
        bossHere -> BGM_BOSS
        eliteHere -> BGM_ELITE
        else -> theme.coerceIn(0, 4)
    }
    const val BGM_TARGET_RMS_DB = -17.5
    /** 主题号 → 线性增益 trim（夹 ±2.5dB 防峰值越界，BGM 峰值 -5.6dB 有余量）。 */
    fun bgmTrim(theme: Int): Float {
        if (theme !in BGM_MEASURED_RMS_DB.indices) return 1f
        val db = (BGM_TARGET_RMS_DB - BGM_MEASURED_RMS_DB[theme]).coerceIn(-2.5, 2.5)
        return 10.0.pow(db / 20.0).toFloat()
    }

    // ---- E BGM ducking + 主题交叉淡化 ----
    const val DUCK_GAIN = 0.40f          // 压到 40%（约 -8dB）
    const val DUCK_ATTACK_MS = 80L
    const val DUCK_HOLD_MS = 600L
    const val DUCK_RELEASE_MS = 300L
    const val DUCK_HURT_COOLDOWN_MS = 2000L  // 受击触发冷却防泵
    const val CROSSFADE_MS = 400L
    /** duck 触发事件（大事件让 BGM 让位；受击另带冷却）。 */
    fun duckTrigger(name: String): Boolean =
        name == "boss" || name == "victory" || name == "levelup" ||
            name == "explosion" || name == "hurt"
    /** 等功率交叉淡化：t∈[0,1] → (旧轨增益, 新轨增益)，功率和恒定防塌陷。 */
    fun crossfadeGains(t: Float): Pair<Float, Float> {
        val x = t.coerceIn(0f, 1f)
        val ang = x * (Math.PI / 2)
        return kotlin.math.cos(ang).toFloat() to kotlin.math.sin(ang).toFloat()
    }
    /** duck 包络：elapsedMs → 增益倍率（attack 线性下压/hold/release 线性恢复）。 */
    fun duckEnvelope(elapsedMs: Long): Float = when {
        elapsedMs < 0 -> 1f
        elapsedMs < DUCK_ATTACK_MS ->
            1f - (1f - DUCK_GAIN) * (elapsedMs.toFloat() / DUCK_ATTACK_MS)
        elapsedMs < DUCK_ATTACK_MS + DUCK_HOLD_MS -> DUCK_GAIN
        elapsedMs < DUCK_ATTACK_MS + DUCK_HOLD_MS + DUCK_RELEASE_MS -> {
            val t = (elapsedMs - DUCK_ATTACK_MS - DUCK_HOLD_MS).toFloat() / DUCK_RELEASE_MS
            DUCK_GAIN + (1f - DUCK_GAIN) * t
        }
        else -> 1f
    }
}
