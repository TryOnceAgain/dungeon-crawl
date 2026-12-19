package com.chang.dungeoncrawl

import android.content.Context

/**
 * v1.10.0 按键设置：操作键静止透明度 / 整体大小 / 两簇位置偏移。
 * 存 SharedPreferences("dungeon")，与音效开关同仓；**不入游戏存档**（存档格式与版本无关）。
 * 位置只存「相对默认布局的偏移量（dp）」，默认布局仍由 ControlsView 按屏幕尺寸算出——
 * 换分辨率时默认锚点随屏幕走、偏移按 dp 等值还原，不会错位出屏（绘制时还有钳制兜底）。
 */
object ControlSettings {

    const val OPACITY_DEFAULT = 0.25f   // 用户嫌旧版静止底盘 ≈46% 挡图，默认直接压到 25%
    const val OPACITY_MIN = 0.10f
    const val OPACITY_MAX = 1.00f
    const val SCALE_DEFAULT = 1.00f     // 100% = v1.8.1 缩小后的尺寸
    const val SCALE_MIN = 0.80f
    const val SCALE_MAX = 1.30f

    // v3.8：界面（HUD 顶栏）透明度——与按键透明度同仓同区，作用于顶栏整体 alpha 基准
    const val HUD_OPACITY_DEFAULT = 1.00f
    const val HUD_OPACITY_MIN = 0.50f
    const val HUD_OPACITY_MAX = 1.00f
    private const val KEY_HUD_OPACITY = "hud_opacity"

    private const val KEY_OPACITY = "ctl_opacity"
    private const val KEY_SCALE = "ctl_scale"
    private const val KEY_JOY_DX = "ctl_joy_dx"
    private const val KEY_JOY_DY = "ctl_joy_dy"
    private const val KEY_BTN_DX = "ctl_btn_dx"
    private const val KEY_BTN_DY = "ctl_btn_dy"

    // v3.20：减震（震幅 ×0.35）与色盲友好配色（稀有度备用色板开关）——同仓 prefs，不入存档
    private const val KEY_REDUCE_SHAKE = "ctl_reduce_shake"
    // v4.7：打击感（顿帧 + 受伤震屏分级）总开关，默认开；关 = 无顿帧、受伤震屏回固定值
    private const val KEY_HIT_FEEL = "ctl_hit_feel"
    private const val KEY_CB_PALETTE = "ctl_cb_palette"
    // v4.12：性能档位（0 自动 / 1 流畅 / 2 均衡 / 3 省电，见 Perf；手动档覆盖帧率监测）
    private const val KEY_PERF_MODE = "ctl_perf_mode"
    // v4.20：界面过渡动效开关（面板淡入上滑/draft 错峰/评级揭晓），默认开；
    // 省电档自动减动效的联动判定在 Perf.uiAnimEnabled
    private const val KEY_UI_ANIM = "ctl_ui_anim"
    // v4.30：新手引导开关（默认开）+ 完成位 mask（GuideLogic，prefs 记忆不入存档）
    private const val KEY_GUIDE_ON = "ctl_guide_on"
    private const val KEY_GUIDE_MASK = "ctl_guide_mask"
    // v4.42：摇杆死区档位（0 灵敏8%/1 标准14%默认/2 稳重20%，InputLogic）+ 触控自检透视开关
    private const val KEY_JOY_DZ_TIER = "ctl_joy_dz_tier"
    private const val KEY_INPUT_DIAG = "ctl_input_diag"
    // v4.43：局内目标提示开关（默认开）+ 首次系统提示完成位（ObjectiveLogic，prefs 不入存档）
    private const val KEY_OBJECTIVE_ON = "ctl_objective_on"
    private const val KEY_TIP_MASK = "ctl_tip_mask"
    // v4.47 无障碍：字号档/震动档/减少闪烁（A11yLogic，prefs 不入存档）
    private const val KEY_FONT_TIER = "ctl_font_tier"
    private const val KEY_HAPTIC_TIER = "ctl_haptic_tier"
    private const val KEY_REDUCE_FLASH = "ctl_reduce_flash"
    // v4.73：皮肤脚下光环开关（默认开，纯渲染；关=不画光环，染色本体不受影响）
    private const val KEY_SKIN_AURA = "ctl_skin_aura"

    var reduceShake = false
        private set
    var hitFeel = true
        private set
    var cbPalette = false
        private set
    var perfMode = 0
        private set
    var uiAnim = true
        private set
    var guideOn = true
        private set
    var guideMask = 0
        private set
    var joyDzTier = InputLogic.DZ_DEFAULT_TIER
        private set
    var inputDiag = false
    var objectiveOn = true
    var tipMask = 0
        private set
    var fontTier = A11yLogic.FONT_DEFAULT_TIER
        private set
    var hapticTier = A11yLogic.HAPTIC_DEFAULT_TIER
        private set
    var reduceFlash = false
        private set
    var skinAura = true
        private set

    var opacity = OPACITY_DEFAULT
        private set
    var scale = SCALE_DEFAULT
        private set
    /** v3.8：HUD 顶栏透明度基准（0.5–1.0）；闲置淡出在此之上再乘 0.55（血条本体下限 0.85 另算） */
    var hudOpacity = HUD_OPACITY_DEFAULT
        private set
    /** 摇杆簇偏移（dp，相对默认左下锚点） */
    var joyDxDp = 0f
        private set
    var joyDyDp = 0f
        private set
    /** 右侧按键簇偏移（dp，相对默认右下锚点） */
    var btnDxDp = 0f
        private set
    var btnDyDp = 0f
        private set

    private var loaded = false

    fun ensureLoaded(ctx: Context) {
        if (loaded) return
        try {
            val p = ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
            opacity = p.getFloat(KEY_OPACITY, OPACITY_DEFAULT).coerceIn(OPACITY_MIN, OPACITY_MAX)
            scale = p.getFloat(KEY_SCALE, SCALE_DEFAULT).coerceIn(SCALE_MIN, SCALE_MAX)
            hudOpacity = p.getFloat(KEY_HUD_OPACITY, HUD_OPACITY_DEFAULT)
                .coerceIn(HUD_OPACITY_MIN, HUD_OPACITY_MAX)
            joyDxDp = p.getFloat(KEY_JOY_DX, 0f)
            joyDyDp = p.getFloat(KEY_JOY_DY, 0f)
            btnDxDp = p.getFloat(KEY_BTN_DX, 0f)
            btnDyDp = p.getFloat(KEY_BTN_DY, 0f)
            reduceShake = p.getBoolean(KEY_REDUCE_SHAKE, false)
            hitFeel = p.getBoolean(KEY_HIT_FEEL, true)
            cbPalette = p.getBoolean(KEY_CB_PALETTE, false)
            perfMode = p.getInt(KEY_PERF_MODE, 0).coerceIn(0, 3)
            uiAnim = p.getBoolean(KEY_UI_ANIM, true)
            guideOn = p.getBoolean(KEY_GUIDE_ON, true)
            guideMask = p.getInt(KEY_GUIDE_MASK, 0) and GuideLogic.MASK_ALL
            joyDzTier = p.getInt(KEY_JOY_DZ_TIER, InputLogic.DZ_DEFAULT_TIER).coerceIn(0, 2)
            inputDiag = p.getBoolean(KEY_INPUT_DIAG, false)
            objectiveOn = p.getBoolean(KEY_OBJECTIVE_ON, true)
            tipMask = p.getInt(KEY_TIP_MASK, 0) and ObjectiveLogic.TIP_MASK_ALL
            fontTier = p.getInt(KEY_FONT_TIER, A11yLogic.FONT_DEFAULT_TIER).coerceIn(0, 2)
            hapticTier = p.getInt(KEY_HAPTIC_TIER, A11yLogic.HAPTIC_DEFAULT_TIER).coerceIn(0, 2)
            reduceFlash = p.getBoolean(KEY_REDUCE_FLASH, false)
            skinAura = p.getBoolean(KEY_SKIN_AURA, true)
        } catch (e: Exception) { /* 读失败就用默认值，设置系统不许带崩游戏 */ }
        loaded = true
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)

    fun setOpacity(ctx: Context, v: Float) {
        opacity = v.coerceIn(OPACITY_MIN, OPACITY_MAX)
        try { prefs(ctx).edit().putFloat(KEY_OPACITY, opacity).apply() } catch (e: Exception) { }
    }

    fun setScale(ctx: Context, v: Float) {
        scale = v.coerceIn(SCALE_MIN, SCALE_MAX)
        try { prefs(ctx).edit().putFloat(KEY_SCALE, scale).apply() } catch (e: Exception) { }
    }

    /** v3.8：界面透明度（HUD 顶栏 alpha 基准）。 */
    fun setHudOpacity(ctx: Context, v: Float) {
        hudOpacity = v.coerceIn(HUD_OPACITY_MIN, HUD_OPACITY_MAX)
        try { prefs(ctx).edit().putFloat(KEY_HUD_OPACITY, hudOpacity).apply() } catch (e: Exception) { }
    }

    /** v4.73：皮肤光环开关（GameView 现读，切换即时生效）。 */
    fun setSkinAura(ctx: Context, on: Boolean) {
        skinAura = on
        try { prefs(ctx).edit().putBoolean(KEY_SKIN_AURA, on).apply() } catch (e: Exception) { }
    }

    /** v3.20：减震开关（GameView 震幅乘 0.35）。 */
    fun setReduceShake(ctx: Context, on: Boolean) {
        reduceShake = on
        try { prefs(ctx).edit().putBoolean(KEY_REDUCE_SHAKE, on).apply() } catch (e: Exception) { }
    }

    /** v4.7：打击感开关（MainActivity 切换时同步 game.feelFxOn）。 */
    fun setHitFeel(ctx: Context, on: Boolean) {
        hitFeel = on
        try { prefs(ctx).edit().putBoolean(KEY_HIT_FEEL, on).apply() } catch (e: Exception) { }
    }

    /** v3.20：色盲友好配色开关（MainActivity 切换时同步调 Game.applyRarityPalette）。 */
    fun setCbPalette(ctx: Context, on: Boolean) {
        cbPalette = on
        try { prefs(ctx).edit().putBoolean(KEY_CB_PALETTE, on).apply() } catch (e: Exception) { }
    }

    /** v4.12：性能档位（GameView 每帧按此决定有效档位，自动走 Perf.Governor）。 */
    fun setPerfMode(ctx: Context, mode: Int) {
        perfMode = mode.coerceIn(0, 3)
        try { prefs(ctx).edit().putInt(KEY_PERF_MODE, perfMode).apply() } catch (e: Exception) { }
    }

    /** v4.20：界面动效开关（MainActivity 经 Perf.uiAnimEnabled 与性能档联动）。 */
    fun setUiAnim(ctx: Context, on: Boolean) {
        uiAnim = on
        try { prefs(ctx).edit().putBoolean(KEY_UI_ANIM, on).apply() } catch (e: Exception) { }
    }

    /** v4.30：新手引导开关；重新打开时清完成位，下局首层重看（降级开关）。 */
    fun setGuideOn(ctx: Context, on: Boolean) {
        guideOn = on
        if (on) guideMask = 0
        try { prefs(ctx).edit().putBoolean(KEY_GUIDE_ON, on)
            .putInt(KEY_GUIDE_MASK, guideMask).apply() } catch (e: Exception) { }
    }

    /** v4.30：引导完成位落盘（只进不退由 GuideLogic 保证，调用方传新 mask）。 */
    fun setGuideMask(ctx: Context, mask: Int) {
        guideMask = mask and GuideLogic.MASK_ALL
        try { prefs(ctx).edit().putInt(KEY_GUIDE_MASK, guideMask).apply() } catch (e: Exception) { }
    }

    /** v4.42：摇杆死区档位（ControlsView.updateJoy 现读，切换即时生效）。 */
    fun setJoyDzTier(ctx: Context, tier: Int) {
        joyDzTier = tier.coerceIn(0, 2)
        try { prefs(ctx).edit().putInt(KEY_JOY_DZ_TIER, joyDzTier).apply() } catch (e: Exception) { }
    }

    /** v4.42：触控自检透视（热区圈/死区圈/命中计数，默认关）。 */
    fun setInputDiag(ctx: Context, on: Boolean) {
        inputDiag = on
        try { prefs(ctx).edit().putBoolean(KEY_INPUT_DIAG, on).apply() } catch (e: Exception) { }
    }

    /** v4.43：局内目标提示开关（GameView 现读，切换即时生效）。 */
    fun setObjectiveOn(ctx: Context, on: Boolean) {
        objectiveOn = on
        try { prefs(ctx).edit().putBoolean(KEY_OBJECTIVE_ON, on).apply() } catch (e: Exception) { }
    }

    /** v4.43：首次系统提示完成位落盘（只进不退由 ObjectiveLogic 保证）。 */
    fun setTipMask(ctx: Context, mask: Int) {
        tipMask = mask and ObjectiveLogic.TIP_MASK_ALL
        try { prefs(ctx).edit().putInt(KEY_TIP_MASK, tipMask).apply() } catch (e: Exception) { }
    }

    /** v4.47：字号档（UiKit 阶梯现读，重开面板/HUD 重建后生效）。 */
    fun setFontTier(ctx: Context, tier: Int) {
        fontTier = tier.coerceIn(0, 2)
        try { prefs(ctx).edit().putInt(KEY_FONT_TIER, fontTier).apply() } catch (e: Exception) { }
    }

    /** v4.47：震动档（MainActivity 帧回调现读，切换即时生效）。 */
    fun setHapticTier(ctx: Context, tier: Int) {
        hapticTier = tier.coerceIn(0, 2)
        try { prefs(ctx).edit().putInt(KEY_HAPTIC_TIER, hapticTier).apply() } catch (e: Exception) { }
    }

    /** v4.47：减少闪烁（GameView 现读，切换即时生效）。 */
    fun setReduceFlash(ctx: Context, on: Boolean) {
        reduceFlash = on
        try { prefs(ctx).edit().putBoolean(KEY_REDUCE_FLASH, on).apply() } catch (e: Exception) { }
    }

    /** v4.12：存档码导入后强制重读全部设置（ensureLoaded 有 loaded 守卫、平时不重读）。 */
    fun reload(ctx: Context) {
        loaded = false
        ensureLoaded(ctx)
    }

    /** 拖动中只改内存值（ControlsView 实时跟随），落盘走 [savePositions]（松手/退出编辑时）。 */
    fun setJoyOffset(dxDp: Float, dyDp: Float) { joyDxDp = dxDp; joyDyDp = dyDp }
    fun setBtnOffset(dxDp: Float, dyDp: Float) { btnDxDp = dxDp; btnDyDp = dyDp }

    fun savePositions(ctx: Context) {
        try {
            prefs(ctx).edit()
                .putFloat(KEY_JOY_DX, joyDxDp).putFloat(KEY_JOY_DY, joyDyDp)
                .putFloat(KEY_BTN_DX, btnDxDp).putFloat(KEY_BTN_DY, btnDyDp)
                .apply()
        } catch (e: Exception) { }
    }

    /** 只重置位置（编辑模式工具条的「恢复默认位置」）。 */
    fun resetPositions(ctx: Context) {
        joyDxDp = 0f; joyDyDp = 0f; btnDxDp = 0f; btnDyDp = 0f
        savePositions(ctx)
    }

    /** 透明度/大小/位置一键回默认（设置面板的「恢复默认」）。 */
    fun resetAll(ctx: Context) {
        opacity = OPACITY_DEFAULT
        scale = SCALE_DEFAULT
        hudOpacity = HUD_OPACITY_DEFAULT
        joyDxDp = 0f; joyDyDp = 0f; btnDxDp = 0f; btnDyDp = 0f
        reduceShake = false; cbPalette = false; hitFeel = true; perfMode = 0; uiAnim = true; guideOn = true
        joyDzTier = InputLogic.DZ_DEFAULT_TIER; inputDiag = false; objectiveOn = true
        fontTier = A11yLogic.FONT_DEFAULT_TIER; hapticTier = A11yLogic.HAPTIC_DEFAULT_TIER
        reduceFlash = false
        try {
            prefs(ctx).edit()
                .putFloat(KEY_OPACITY, opacity).putFloat(KEY_SCALE, scale)
                .putFloat(KEY_HUD_OPACITY, hudOpacity)
                .putFloat(KEY_JOY_DX, 0f).putFloat(KEY_JOY_DY, 0f)
                .putFloat(KEY_BTN_DX, 0f).putFloat(KEY_BTN_DY, 0f)
                .putBoolean(KEY_REDUCE_SHAKE, false).putBoolean(KEY_CB_PALETTE, false)
                .putBoolean(KEY_HIT_FEEL, true).putInt(KEY_PERF_MODE, 0)
                .putBoolean(KEY_UI_ANIM, true).putBoolean(KEY_GUIDE_ON, true)
                .putInt(KEY_JOY_DZ_TIER, InputLogic.DZ_DEFAULT_TIER).putBoolean(KEY_INPUT_DIAG, false)
                .putBoolean(KEY_OBJECTIVE_ON, true)
                .putInt(KEY_FONT_TIER, A11yLogic.FONT_DEFAULT_TIER)
                .putInt(KEY_HAPTIC_TIER, A11yLogic.HAPTIC_DEFAULT_TIER)
                .putBoolean(KEY_REDUCE_FLASH, false)
                .apply()
        } catch (e: Exception) { }
    }
}
