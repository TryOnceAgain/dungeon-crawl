package com.chang.dungeoncrawl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * v1.7.4 UI 工具箱（按 UI-REDESIGN.md §5 的设计 token 落地）：
 * 全项目 UI 的颜色常量、面板/果冻按钮/胶囊 drawable 工厂、0x72 图集 UI 图标缓存、描边标题。
 * MainActivity 与 ControlsView 都只从这里取色取图，不再散写裸 Color.rgb 字面量。
 */
object UiKit {

    // ---------- §5.1 基础色 ----------
    val bgDeep = Color.rgb(16, 15, 20)        // #1A1628 全局底色
    val panelFill = Color.rgb(38, 36, 44)     // #2B2440 面板/胶囊填充
    val panelFillAlt = Color.rgb(50, 47, 56)  // #342E4A 次级填充、条槽底色
    val strokeDark = Color.rgb(12, 11, 15)    // #100C1A 主描边/硬阴影
    val shadowHard = Color.rgb(8, 7, 10)     // #0A0812 硬阴影
    val textMain = Color.rgb(238, 234, 226)   // #F0ECFA
    val textSub = Color.rgb(198, 193, 184)    // #BEB9D7
    val textWeak = Color.rgb(148, 143, 136)   // #8C86A5
    val gold = Color.rgb(216, 178, 96)        // #F5C542
    val goldDeep = Color.rgb(148, 114, 62)    // #B0841E

    // ---------- §5.2 功能色 ----------
    val hpRed = Color.rgb(214, 58, 46) // v4.23 规格 #D63A2E        // #D64545
    val hpRedLow = Color.rgb(142, 46, 42)     // #A02626
    val enBlue = Color.rgb(74, 144, 232) // v4.23 规格 #4A90E8      // #54A0E0
    val btnAttack = Color.rgb(66, 48, 46)    // #D6543E
    val btnAttackEdge = Color.rgb(232, 163, 61) // v4.27 #E8A33D 暖橙内框（与技能冷蓝区分，外框仍冷钢统一）
    val btnRoll = Color.rgb(44, 52, 66)     // #466EA0
    val btnRollEdge = Color.rgb(104, 134, 172)
    val btnPotion = Color.rgb(78, 54, 48)    // v4.28 暖红底（旧暗绿与绿怪撞色，五模型共识）
    val btnPotionEdge = Color.rgb(232, 190, 92) // v4.28 金描边，紧急时一眼找到
    val btnSkill = Color.rgb(56, 48, 74)    // #7C4DC8
    val btnSkillEdge = Color.rgb(92, 158, 216) // v4.27 冷蓝内框（#4AA3E8 降一档饱和与石板调和）
    val cdMask = Color.argb(122, 10, 10, 16)  // 冷却扇形遮罩（§5.2 约 0.48 alpha）
    val knobFill = Color.rgb(64, 70, 82)     // v4.24 摇杆头冷钢灰（去紫）
    val steelEdge = Color.rgb(138, 155, 171) // v4.27 #8A9BAD 外框提亮（共识，暗地面不融边） // 规格#4A607A提亮一档保可见 // v4.24 全套按键/小地图统一冷钢描边（MiMo冷暖不协调）
    val steelDeep = Color.rgb(62, 74, 92)   // v4.24 冷钢暗档（内框/次级线）
    // v4.25 标签/图例统一 token（三模型复评残余：标签现代圆体、图例底板弱）
    val labelSteel = Color.rgb(143, 163, 184)      // #8fa3b8 GLM 规格冷钢蓝灰（键下标签字色）
    val labelSteelBright = Color.rgb(186, 203, 220) // 标签提亮档（压暗地砖仍可读，同色系）
    val legendPlate = Color.argb(238, 20, 21, 28)  // v4.32 底板加不透明提对比  // #14151c 85% 不透明图例底板（GLM 规格）
    val legendText = Color.rgb(244, 231, 186)  // v4.32 图例字提亮       // #e8d9a0 图例统一字色
    val slatePlate = Color.argb(205, 18, 20, 27)   // 标签石板底（近不透明，盖住场景残影）
    val labelPlate = Color.argb(238, 42, 50, 62)  // v4.32 标签底板压暗提对比   // v4.27 #3A4450 键下标签统一冷钢灰（圣盾偏蓝修正）

    /** v4.25：颜色降饱和（向亮度灰靠拢 amt 比例）+ 可选压暗——地图字形去艳统一口径。 */
    fun desat(color: Int, amt: Float = 0.35f, darkenF: Float = 1f): Int {
        val r = Color.red(color); val g = Color.green(color); val b = Color.blue(color)
        val lum = (0.299f * r + 0.587f * g + 0.114f * b)
        fun ch(v: Int) = ((v + (lum - v) * amt) * darkenF).toInt().coerceIn(0, 255)
        return Color.argb(Color.alpha(color), ch(r), ch(g), ch(b))
    }

    // ---------- §5.3 流派色（天赋卡边框） ----------
    val treeBullet = Color.rgb(224, 123, 57)  // 子弹流·橙
    val treeElem = Color.rgb(180, 94, 224)    // 元素流·紫
    val treeGeneral = Color.rgb(127, 168, 201) // 通用·灰蓝
    val treeExclusive = Color.rgb(232, 93, 144) // v4.8 角色专属·玫红（与羁绊临界金边区分）
    val upGreen = Color.rgb(111, 227, 130)    // 「↑更强」角标绿（= 优秀品质色）

    fun dp(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

    // ---------- v4.17 字号阶梯（sp）：四档 + 展示/字形两例外 ----------
    // 全界面文本只许取这四档；微字 11.5 为可读下限（旧 8.5–11 散值全部抬到此档）。
    // 例外：textDisplay=开始页游戏名大标题；textGlyph=卡片职业/武器字形图标（非正文）。
    // 海报 Canvas 的 px 字号是图片排版、不在 sp 阶梯内。
    // v4.47 无障碍字号档：四档现读 ControlSettings.fontTier 缩放（100/115/130%），
    // 默认档逐值不变；展示/字形/评级三例外不缩放防溢出。
    val textTitle: Float get() = A11yLogic.scaledSp(20f, ControlSettings.fontTier)
    val textBody: Float get() = A11yLogic.scaledSp(15f, ControlSettings.fontTier)
    val textSmall: Float get() = A11yLogic.scaledSp(13f, ControlSettings.fontTier)
    val textMicro: Float get() = A11yLogic.scaledSp(11.5f, ControlSettings.fontTier)
    const val textDisplay = 44f  // 例外：游戏名大标题
    const val textGlyph = 26f    // 例外：字形图标
    const val textGrade = 56f    // 例外（v4.20）：结算评级大字 S/A/B/C
    const val minHitDp = 48      // v4.17 可点元素热区下限（dp，视觉可小于热区）

    // ---------- v4.18 HUD 纵向槽位（dp，相对 HUD 实测底边 hudBottom） ----------
    // 顶部悬浮元素各占一槽、互不重叠：日志浮条（≤2 行）→ 委托浮条 → Boss 大血条
    // → 连击计数 → 主题横幅。MainActivity（浮条 topMargin）与 GameView（Boss 条/
    // 连击绘制 y）共用这张表，改槽位只改这里；小地图/暂停键在右侧列独立排布，
    // 中央槽位元素限宽（浮条 maxWidth=屏宽−168dp、Boss 条宽 66%）不侵入右列。
    const val hudLogTopDp = 6        // 日志浮条（2 行封顶，高 ≈44dp）
    const val hudQuestTopDp = 54     // 委托浮条（单行，高 ≈30dp）
    const val hudBossTopDp = 88      // Boss 大血条（高 30dp）
    const val hudComboTopDp = 146    // 连击大字基线（字顶 ≈ 基线−24dp，细条在基线下 8–12dp）
    // v4.21：主题横幅槽 166→92 并改小（高 ≈28dp）——旧位在屏高约 44% 处居中
    // 正压英雄（改前截图实证）；云机实拍 122 仍压英雄头顶（HUD 含徽章排更高、
    // 相机钳制时英雄在屏上半），再上移到 Boss 条槽同高。Boss 条与横幅理论同槽，
    // 但横幅只在进层 2.2 秒出现、起始房无 Boss 条，实际不共存。
    const val hudThemeTopDp = 92     // 主题横幅（单行小胶囊，高 ≈28dp）

    // ---------- v4.17 配色 token 收敛 ----------
    // 同类元素一个色：主按钮=金边 panelFill、次按钮=panelFillAlt、危险=hpRed 系、
    // 禁用=textWeak + disabledFill、金色强调=gold。各面板不再自创色值；
    // 稀有度色/角色色/流派色/HUD 状态徽章色为语义色，保留各自色板（徽章收口于此）。
    val borderSoft = Color.rgb(98, 92, 84)      // 次级描边/分隔
    val disabledFill = Color.rgb(56, 54, 60)     // 禁用态填充
    val danger = hpRed                           // 危险/删除/警示
    val dangerSoft = Color.rgb(255, 158, 94)     // 软警示文字（崩溃报告等）
    val infoBlue = Color.rgb(164, 196, 226)      // 信息蓝（角色说明等）
    val infoBluePale = Color.rgb(170, 205, 255)
    val successGreen = Color.rgb(126, 200, 120)
    val paleGold = Color.rgb(232, 206, 150)
    val textSoft = Color.rgb(220, 216, 206)
    val badgeRed = Color.rgb(172, 62, 58)        // 属性点角标
    val scrimPill = Color.argb(190, 22, 20, 24)  // HUD 胶囊/暂停键半透底
    val scrimHud = Color.argb(168, 20, 19, 23)   // HUD 顶栏底
    val scrimHudDeep = Color.argb(140, 14, 12, 12) // v4.23 HUD底更透更暗
    val scrimBar = Color.argb(150, 28, 26, 30)
    val scrimBarLight = Color.argb(120, 28, 26, 30)
    val overlayDark = Color.argb(150, 10, 9, 12)
    val trackDark = Color.rgb(36, 34, 38)        // 进度条槽
    val petBubble = Color.rgb(140, 196, 220)     // 团子泡泡
    val petBubbleEvo = Color.rgb(96, 148, 204)   // 团团泡泡
    val petBubblePick = Color.rgb(110, 210, 160)  // v4.85 拾光团团（青绿）
    val petBubbleWar = Color.rgb(240, 140, 90)    // v4.85 战泡团团（橙红）
    val atkPressed = Color.rgb(128, 78, 64)     // 攻击键按下态

    /** 任意 token 色换 alpha（面板半透底等不再散写 argb 字面量）。 */
    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    /** v4.20：颜色按系数压暗（按钮按压态底色加深统一口径，f<1 变暗）。 */
    fun darken(color: Int, f: Float = 0.82f): Int = Color.argb(
        Color.alpha(color),
        (Color.red(color) * f).toInt().coerceIn(0, 255),
        (Color.green(color) * f).toInt().coerceIn(0, 255),
        (Color.blue(color) * f).toInt().coerceIn(0, 255))

    /** v4.20：颜色向白提亮（Canvas 按钮按压高亮统一口径，f=0 原色、1 纯白）。 */
    fun brighten(color: Int, f: Float = 0.35f): Int = Color.argb(
        Color.alpha(color),
        (Color.red(color) + (255 - Color.red(color)) * f).toInt().coerceIn(0, 255),
        (Color.green(color) + (255 - Color.green(color)) * f).toInt().coerceIn(0, 255),
        (Color.blue(color) + (255 - Color.blue(color)) * f).toInt().coerceIn(0, 255))

    /** v4.20：结算评级配色——S 金 / A 浅金 / B 信息蓝 / C 弱灰，权重随评级递减。 */
    fun gradeColor(grade: String): Int = when (grade) {
        "S" -> gold
        "A" -> paleGold
        "B" -> infoBlue
        else -> textWeak
    }

    /** v4.17 HUD 状态徽章语义色板（按徽章首字分色，值与旧散写逐一相同）。 */
    fun hudBadgeFill(badge: String): Int = when {
        badge.startsWith("⚔") -> Color.argb(180, 122, 52, 52)
        badge.startsWith("🩸") -> Color.argb(180, 112, 32, 44)
        badge.startsWith("✨") -> Color.argb(180, 122, 96, 32)
        badge.startsWith("🔥") -> Color.argb(180, 146, 66, 30)
        badge.startsWith("💨") -> Color.argb(180, 44, 100, 112)
        badge.startsWith("🛡") -> Color.argb(180, 66, 86, 124)
        badge.startsWith("✦") -> Color.argb(180, 104, 74, 148)
        badge.startsWith("💀") -> Color.argb(180, 96, 44, 140)
        badge.startsWith("⏳") -> Color.argb(190, 160, 52, 40)
        else -> Color.argb(180, 82, 56, 122)
    }


    // ---------- drawable 工厂 ----------

    /** 粗边框圆角面板 + 右下硬阴影（规格 L1 的 A 案：GradientDrawable + layer-list）。 */
    fun panelBg(ctx: Context, fill: Int = panelFill, stroke: Int = steelDeep,
                radiusDp: Float = 3f, shadowDp: Float = 4f): LayerDrawable { // v4.25 直角石板面板+冷钢边
        val d = dp(ctx, 1f)
        val shadowPx = (shadowDp * d).toInt()
        val shadow = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * d
            setColor(shadowHard)
        }
        val main = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * d
            setColor(fill)
            setStroke((3f * d).toInt(), stroke)
        }
        val ld = LayerDrawable(arrayOf(shadow, main))
        ld.setLayerInset(1, 0, 0, shadowPx, shadowPx)
        return ld
    }

    /**
     * 果冻按钮（规格 L4）：底层深色做「厚度边」，上层主面带描边；
     * 按下态主面下移、厚度边只剩 1dp，视觉上像被按下去。
     */
    fun jellyBtn(ctx: Context, fill: Int, edge: Int, stroke: Int,
                 radiusDp: Float = 4f, baseDp: Float = 4f): StateListDrawable { // v4.25 按钮收小圆角成石板键
        val d = dp(ctx, 1f)
        fun layer(topInsetDp: Float, bottomInsetDp: Float, face: Int): LayerDrawable {
            val bottom = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusDp * d
                setColor(edge)
            }
            val top = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusDp * d
                setColor(face)
                setStroke((2.5f * d).toInt().coerceAtLeast(1), stroke)
            }
            val ld = LayerDrawable(arrayOf(bottom, top))
            ld.setLayerInset(1, 0, (topInsetDp * d).toInt(), 0, (bottomInsetDp * d).toInt())
            return ld
        }
        val sld = StateListDrawable()
        // v4.20：按压态 = 主面下沉（旧）+ 底色加深（新），与 pressFeedback 缩放叠加
        sld.addState(intArrayOf(android.R.attr.state_pressed),
            layer(baseDp - 1f, 1f, darken(fill)))
        sld.addState(intArrayOf(), layer(0f, baseDp, fill))
        return sld
    }

    /** 货币胶囊背景：v4.25 改直角石板签（原全圆角胶囊与像素键割裂）+ 金色细描边。 */
    fun pillBg(ctx: Context): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(ctx, 3f)
        setColor(withAlpha(scrimPill, 200))
        setStroke((1.5f * dp(ctx, 1f)).toInt().coerceAtLeast(1), gold)
    }

    // ---------- v4.1 PokeCatch 式卡片/标签/属性条（参考图文：深蓝圆角卡 + 彩色描边 + 属性条 + 彩色小标签） ----------

    /** 任意描边色的圆角卡片背景（图鉴条目卡用：按怪物本色/品质色描边）。 */
    fun strokeCardBg(ctx: Context, stroke: Int, fill: Int = panelFillAlt,
                     radiusDp: Float = 4f, strokeDp: Float = 2f): GradientDrawable = GradientDrawable().apply { // v4.25 卡片直角化
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(ctx, radiusDp)
        setColor(fill)
        setStroke((strokeDp * dp(ctx, 1f)).toInt().coerceAtLeast(1), stroke)
    }

    /** 彩色小标签（胶囊）：宝可梦式属性/状态 chip，填充色即语义色，文字深色保可读。 */
    fun chipView(ctx: Context, text: String, fill: Int, textColor: Int = strokeDark): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = textMicro
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(textColor)
            setPadding((7f * dp(ctx, 1f)).toInt(), (2f * dp(ctx, 1f)).toInt(),
                (7f * dp(ctx, 1f)).toInt(), (2f * dp(ctx, 1f)).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 3f) // v4.25 chip 直角石板签
                setColor(fill)
            }
        }

    /** 属性条一行：短标签 + MiniBar + 数值（宝可梦详情页式 stat bar）。 */
    fun statRow(ctx: Context, label: String, valueText: String, fraction: Float, fillColor: Int): LinearLayout {
        val d = dp(ctx, 1f)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (2f * d).toInt(), 0, 0)
            addView(TextView(ctx).apply {
                text = label
                textSize = textMicro
                setTextColor(textSub)
                layoutParams = LinearLayout.LayoutParams((30f * d).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            addView(MiniBarView(ctx, fillColor).apply {
                this.fraction = fraction
                layoutParams = LinearLayout.LayoutParams(0, (8f * d).toInt(), 1f)
            })
            addView(TextView(ctx).apply {
                text = valueText
                textSize = textMicro
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(textMain)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams((40f * d).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
        }
    }

    /** 收集进度条（章节卡式）：金色填充 + 右侧计数由调用方另排，本函数只给条本体。 */
    fun progressBar(ctx: Context, fraction: Float, fillColor: Int = gold, heightDp: Float = 7f): MiniBarView =
        MiniBarView(ctx, fillColor, trackColor = panelFillAlt).apply { this.fraction = fraction }

    /**
     * v4.18 分区标题：左右细线 + 中央小字标签（开始页 角色/难度/模式/周目 四区共用），
     * 替代旧版光秃秃的居中灰字——分区边界一眼可辨，长菜单滚动时不迷路。
     */
    fun sectionHeader(ctx: Context, text: String): LinearLayout {
        val d = dp(ctx, 1f)
        fun line() = View(ctx).apply {
            setBackgroundColor(steelDeep) // v4.25 分区线冷钢
            layoutParams = LinearLayout.LayoutParams(0, (1f * d).toInt().coerceAtLeast(1), 1f)
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((4f * d).toInt(), (4f * d).toInt(), (4f * d).toInt(), (4f * d).toInt()) // v4.36 分区标题上下 6→4dp
            addView(line())
            addView(TextView(ctx).apply {
                this.text = text
                textSize = textSmall
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                letterSpacing = 0.12f // v4.25 分区标题字距拉开像素气质
                setTextColor(labelSteel)
                setPadding((10f * d).toInt(), 0, (10f * d).toInt(), 0)
            })
            addView(line())
        }
    }

    // ---------- v4.19 面板系统一卡片/列表组件 ----------
    // 全面板列表行/卡片共用一套几何：圆角 12dp、内边距 10×8dp、卡间距 8dp、
    // 最小高 48dp（热区下限）；状态语义：选中=金边 3dp+panelFill、强调=语义色边 2dp、
    // 普通=borderSoft 边 2dp+panelFillAlt、禁用=borderSoft 边+disabledFill（另配 setDimmed）。
    const val cardRadiusDp = 4f   // v4.25 列表卡直角石板（原12圆角）
    const val cardPadHDp = 10
    const val cardPadVDp = 8
    const val cardGapDp = 8
    const val disabledAlpha = 0.45f   // 禁用/不可购统一置灰透明度（说明文案由调用方写进标签）

    /** 统一列表卡片容器：调用方往里加文本/图标/按钮，不再各面板自创底色边框。 */
    fun listCard(ctx: Context, accent: Int? = null, selected: Boolean = false,
                 disabled: Boolean = false, horizontal: Boolean = false): LinearLayout {
        val d = dp(ctx, 1f)
        return LinearLayout(ctx).apply {
            orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (horizontal) gravity = Gravity.CENTER_VERTICAL
            background = when {
                selected -> strokeCardBg(ctx, gold, fill = panelFill, radiusDp = cardRadiusDp, strokeDp = 3f)
                disabled -> strokeCardBg(ctx, borderSoft, fill = disabledFill, radiusDp = cardRadiusDp)
                accent != null -> strokeCardBg(ctx, accent, radiusDp = cardRadiusDp)
                else -> strokeCardBg(ctx, borderSoft, radiusDp = cardRadiusDp)
            }
            setPadding((cardPadHDp * d).toInt(), (cardPadVDp * d).toInt(),
                (cardPadHDp * d).toInt(), (cardPadVDp * d).toInt())
            minimumHeight = (minHitDp * d).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (cardGapDp * d).toInt() }
        }
    }

    /** 禁用/不可购置灰统一口径（保留点击弹说明的按钮也用它，只改视觉不改 enabled）。 */
    fun setDimmed(view: View, dimmed: Boolean) {
        view.alpha = if (dimmed) disabledAlpha else 1f
    }

    // ---------- v4.20 动效与按压反馈 ----------
    const val animPanelMs = 150L     // 面板打开/关闭统一时长
    const val animStaggerMs = 60L    // draft 卡片错峰间隔
    const val pressScale = 0.97f     // 按钮按压缩放

    /**
     * v4.20：按钮按压反馈统一收口——按下缩放 0.97、抬起/取消还原（底色加深在
     * jellyBtn 按压态里）。触摸监听不消费事件，点击/滚动照常；禁用按钮不缩放。
     * 已有 scale 的控件（选人卡选中 1.05）不要挂这个。
     */
    fun pressFeedback(view: View) {
        view.setOnTouchListener { v, e ->
            if (v.isEnabled) {
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN ->
                        v.animate().scaleX(pressScale).scaleY(pressScale).setDuration(60).start()
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                }
            }
            false
        }
    }

    /** v4.20：面板入场——淡入 + 轻微上滑（14dp），统一 150ms。enabled=false 时静态。 */
    fun animatePanelIn(ctx: Context, view: View, enabled: Boolean) {
        if (!enabled) { view.alpha = 1f; view.translationY = 0f; return }
        view.alpha = 0f
        view.translationY = dp(ctx, 14f)
        view.animate().alpha(1f).translationY(0f).setDuration(animPanelMs)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    /** v4.20：面板退场——淡出 + 轻微下滑，播完回调（关闭动画收口，见 panelDialog）。 */
    fun animatePanelOut(ctx: Context, view: View, enabled: Boolean, done: () -> Unit) {
        if (!enabled) { done(); return }
        view.animate().alpha(0f).translationY(dp(ctx, 10f))
            .setDuration(animPanelMs - 30)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction(done).start()
    }

    /** v4.20：draft 卡片入场错峰——逐张淡入上滑（间隔 60ms）；关动效时静态直显。 */
    fun animateStaggerIn(ctx: Context, views: List<View>, enabled: Boolean) {
        if (!enabled) return
        for ((i, v) in views.withIndex()) {
            v.alpha = 0f
            v.translationY = dp(ctx, 18f)
            v.animate().alpha(1f).translationY(0f).setDuration(180)
                .setStartDelay(i * animStaggerMs)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
    }

    /**
     * 面板长列表滚动容器：高度封顶屏高 58%（标题+底部按钮恒在滚动区外可达），
     * 内容矮于上限时 WRAP 收缩；嵌套滚动开启，与 panelDialog 外层限高滚动共存。
     */
    fun listScroll(ctx: Context, content: View, maxFrac: Float = 0.58f): MaxHeightScrollView {
        val cap = (ctx.resources.displayMetrics.heightPixels * maxFrac).toInt()
        return MaxHeightScrollView(ctx, cap).apply {
            isNestedScrollingEnabled = true
            addView(content)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    /** 选人卡片背景：描边色/宽度随选中态切换。 */
    fun cardBg(ctx: Context, selected: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(ctx, 4f) // v4.25 选人/难度/模式卡直角化
        setColor(if (selected) panelFill else panelFillAlt)
        setStroke(
            ((if (selected) 3f else 2f) * dp(ctx, 1f)).toInt().coerceAtLeast(1),
            if (selected) gold else steelDeep // v4.25 未选边冷钢（原黑边）
        )
    }

    // ---------- 0x72 图集 UI 图标（decode 一次缓存，最近邻） ----------

    class Sprites(
        val heart: Bitmap, val heartHalf: Bitmap, val heartEmpty: Bitmap,
        val coin: Bitmap,
        val flaskRed: Bitmap, val flaskBigRed: Bitmap, val flaskBigBlue: Bitmap,
        val sword: Bitmap,
        val heroIdle: Array<Bitmap>,   // 五职业 idle 第 1 帧（16x28）
        val heroHead: Array<Bitmap>    // 五职业头像（idle 帧顶部 16x16 裁切）
    )

    private var spriteCache: Sprites? = null

    /** 取 UI 图标集；图集缺失/损坏时返回 null，调用方回退纯色/文字表现，绝不崩溃。 */
    fun sprites(ctx: Context): Sprites? {
        spriteCache?.let { return it }
        val s = try {
            val res = ctx.resources
            val id = res.getIdentifier("sprites", "drawable", ctx.packageName)
            if (id == 0) return null
            val opts = BitmapFactory.Options().apply { inScaled = false }
            val sheet = BitmapFactory.decodeResource(res, id, opts) ?: return null
            if (sheet.width < 512 || sheet.height < 512) return null
            fun cut(x: Int, y: Int, w: Int, h: Int) = Bitmap.createBitmap(sheet, x, y, w, h)
            // v2.3：刺客 = wizzard_f 行（y=132）+ 深紫染色，与 GameView 同表同参数
            fun tint(src: Bitmap, mul: Int, add: Int): Bitmap {
                val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                val paint = Paint().apply {
                    isFilterBitmap = false
                    colorFilter = android.graphics.LightingColorFilter(mul, add)
                }
                Canvas(out).drawBitmap(src, 0f, 0f, paint)
                return out
            }
            val heroY = intArrayOf(100, 36, 164, 132, 4, 164, 68) // knight_m / elf_m / wizzard_m / wizzard_f / elf_f / 炼金术士复用 wizzard_m / 机械师复用 knight_f（与 GameView 同表）
            val idle = Array(Game.CHAR_NAMES.size) {
                val raw = cut(128, heroY[it], 16, 28)
                when (it) {
                    Game.CHAR_ASSASSIN -> tint(raw, Color.rgb(108, 94, 148), Color.rgb(10, 6, 20))
                    // v3.5：唤魂者 = elf_f 行 + 青灰染色（与 GameView 同表同参数）
                    Game.CHAR_SUMMONER -> tint(raw, Color.rgb(148, 176, 180), Color.rgb(6, 10, 12))
                    // v3.23：炼金术士 = wizzard_m 行 + 黄铜绿染色（与 GameView 同表同参数）
                    Game.CHAR_ALCHEMIST -> tint(raw, Color.rgb(178, 190, 92), Color.rgb(22, 16, 0))
                    // v4.15：机械师 = knight_f 行 + 铜钢染色（与 GameView 同表同参数）
                    Game.CHAR_MECHANIC -> tint(raw, Color.rgb(216, 168, 120), Color.rgb(26, 14, 2))
                    else -> raw
                }
            }
            val head = Array(Game.CHAR_NAMES.size) { Bitmap.createBitmap(idle[it], 0, 0, 16, 16) }
            Sprites(
                heart = cut(288, 256, 16, 16),
                heartHalf = cut(304, 256, 16, 16),
                heartEmpty = cut(320, 256, 16, 16),
                coin = cut(288, 272, 8, 8),
                flaskRed = cut(288, 240, 16, 16),
                flaskBigRed = cut(288, 224, 16, 16),
                flaskBigBlue = cut(304, 224, 16, 16),
                sword = cut(339, 114, 10, 29), // weapon_knight_sword
                heroIdle = idle,
                heroHead = head
            )
        } catch (e: Exception) {
            null
        }
        spriteCache = s
        return s
    }

    /** 最近邻整数倍放大（filter=false），给 ImageView 用，避免像素图被双线性抹糊。 */
    fun nearest(src: Bitmap, factor: Int): Bitmap =
        if (factor <= 1) src else Bitmap.createScaledBitmap(src, src.width * factor, src.height * factor, false)

    // ---------- v3.1 图鉴怪物头像（与 GameView.loadSprites 同图集同坐标，取 idle 首帧） ----------

    private var monPortraitCache: Array<Bitmap?>? = null

    /**
     * 怪物图鉴头像（下标同 Game.M_*）：自爆怪在图集里无素材（游戏内走矢量兜底），返回 null，
     * 调用方用 MON_GLYPH 字形兜底。图集缺失/损坏时整表为 null 元素，绝不崩溃。
     */
    fun monsterPortraits(ctx: Context): Array<Bitmap?> {
        monPortraitCache?.let { return it }
        val out = arrayOfNulls<Bitmap>(Game.MON_NAMES.size)
        try {
            val sheet = sheet(ctx)
            if (sheet != null && sheet.width >= 512 && sheet.height >= 512) {
                // idleX, y, w, h（与 GameView monDef 同表；治疗祭司行为 orc_shaman 行）
                val def = arrayOf(
                    intArrayOf(432, 112, 16, 16), // 史莱姆
                    intArrayOf(368, 32, 16, 16),  // 哥布林
                    intArrayOf(368, 80, 16, 16),  // 骷髅兵
                    intArrayOf(368, 204, 16, 20), // 兽人战士
                    intArrayOf(16, 320, 32, 32),  // 食人魔
                    intArrayOf(16, 364, 32, 36),  // 地牢魔王
                    intArrayOf(368, 328, 16, 24), // 冲锋兽
                    intArrayOf(368, 172, 16, 20), // 盾卫
                    intArrayOf(368, 268, 16, 20), // 召唤师
                    null,                          // 自爆怪：无素材
                    intArrayOf(368, 236, 16, 20), // 治疗祭司
                    intArrayOf(368, 300, 16, 20)  // v3.21 盗贼：红色小鬼行（与 GameView 同行）
                )
                for (t in def.indices) {
                    val d = def[t] ?: continue
                    out[t] = Bitmap.createBitmap(sheet, d[0], d[1], d[2], d[3])
                }
                // v3.21：镜像头像——骑士 idle 帧（128,100，16×28）+ 与 GameView 镜像帧
                // 同参的青色染色（mul/add 一致），图鉴里也是「玩家的脸」
                if (sheet != null && sheet.width >= 512 && sheet.height >= 512) {
                    val knight = Bitmap.createBitmap(sheet, 128, 100, 16, 28)
                    val paint = Paint().apply {
                        colorFilter = LightingColorFilter(
                            android.graphics.Color.rgb(110, 195, 230),
                            android.graphics.Color.rgb(14, 26, 38))
                    }
                    val tinted = Bitmap.createBitmap(16, 28, Bitmap.Config.ARGB_8888)
                    Canvas(tinted).drawBitmap(knight, 0f, 0f, paint)
                    out[Game.M_MIRROR] = tinted
                }
                // v3.24：深渊守望者头像——魔王 idle 帧（16,364，32×36）+ 与 GameView
                // 深渊帧同参的深青染色（mul/add 一致）
                if (sheet != null && sheet.width >= 512 && sheet.height >= 512) {
                    val demon = Bitmap.createBitmap(sheet, 16, 364, 32, 36)
                    val paint = Paint().apply {
                        colorFilter = LightingColorFilter(
                            android.graphics.Color.rgb(70, 200, 178),
                            android.graphics.Color.rgb(0, 24, 20))
                    }
                    val tinted = Bitmap.createBitmap(32, 36, Bitmap.Config.ARGB_8888)
                    Canvas(tinted).drawBitmap(demon, 0f, 0f, paint)
                    out[Game.M_ABYSS] = tinted
                }
            }
        } catch (e: Exception) { /* 图鉴头像取不到就走字形兜底 */ }
        monPortraitCache = out
        return out
    }

    /** 剪影化：同图深色化（乘暗灰、保留 alpha 轮廓），给图鉴未解锁条目用。 */
    fun silhouette(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            isFilterBitmap = false
            colorFilter = android.graphics.LightingColorFilter(Color.rgb(26, 24, 38), 0)
        }
        Canvas(out).drawBitmap(src, 0f, 0f, paint)
        return out
    }

    // ---------- v1.7.5 开始画面砖墙纹理（0x72 wall_mid 平铺 + 压暗罩） ----------

    private var sheetCache: Bitmap? = null

    /** 图集整图（decode 一次缓存）；取不到返回 null。 */
    fun sheet(ctx: Context): Bitmap? {
        sheetCache?.let { return it }
        val s = try {
            val res = ctx.resources
            val id = res.getIdentifier("sprites", "drawable", ctx.packageName)
            if (id == 0) return null
            val opts = BitmapFactory.Options().apply { inScaled = false }
            BitmapFactory.decodeResource(res, id, opts)
        } catch (e: Exception) {
            null
        }
        sheetCache = s
        return s
    }

    private var brickCache: android.graphics.drawable.Drawable? = null

    /** 开始画面背景：wall_mid 砖墙 3 倍最近邻平铺 + 半透明暗罩压暗保文字可读；失败返回 null 由调用方回退纯色。 */
    fun brickWallpaper(ctx: Context): android.graphics.drawable.Drawable? {
        brickCache?.let { return it }
        val d = try {
            val sheet = sheet(ctx) ?: return null
            if (sheet.width < 512 || sheet.height < 512) return null
            val wall = Bitmap.createBitmap(sheet, 32, 16, 16, 16) // wall_mid（与 GameView 同坐标）
            val bmp = android.graphics.drawable.BitmapDrawable(
                ctx.resources, nearest(wall, 3)
            ).apply {
                tileModeX = android.graphics.Shader.TileMode.REPEAT
                tileModeY = android.graphics.Shader.TileMode.REPEAT
            }
            val overlay = android.graphics.drawable.ColorDrawable(Color.argb(112, 14, 10, 24))
            LayerDrawable(arrayOf(bmp, overlay))
        } catch (e: Exception) {
            null
        }
        brickCache = d
        return d
    }
}

/**
 * 描边标题（规格 §3.3）：手动三遍 drawText —— 硬投影 → STROKE 描边 → FILL 本色。
 * 不走 TextView 自身的文本绘制（避免在 onDraw 里改 textColor 触发重绘循环），
 * 度量仍由 TextView 负责，本类只接管单行标题的画法。
 */
class StrokeTitleView(context: Context) : TextView(context) {
    var strokeColor: Int = Color.rgb(40, 26, 18)
    var strokeWidthPx: Float = 6f
    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    override fun onDraw(canvas: Canvas) {
        val t = text?.toString().orEmpty()
        if (t.isEmpty()) return
        drawPaint.textSize = textSize
        drawPaint.typeface = typeface
        drawPaint.letterSpacing = 0.06f // v4.25 标题字距
        val cx = (paddingLeft + width - paddingRight) / 2f
        val fm = drawPaint.fontMetrics
        val baseline = paddingTop - fm.ascent
        val off = strokeWidthPx * 0.5f
        // 1) 硬投影
        drawPaint.style = Paint.Style.FILL
        drawPaint.color = UiKit.shadowHard
        canvas.drawText(t, cx + off, baseline + off, drawPaint)
        // 2) 描边
        drawPaint.style = Paint.Style.STROKE
        drawPaint.strokeWidth = strokeWidthPx
        drawPaint.color = strokeColor
        canvas.drawText(t, cx, baseline, drawPaint)
        // 3) 本色填充
        drawPaint.style = Paint.Style.FILL
        drawPaint.strokeWidth = 0f
        drawPaint.color = currentTextColor
        canvas.drawText(t, cx, baseline, drawPaint)
    }
}

/**
 * v4.1 迷你属性/进度条（Canvas 直画：深色槽 + 圆角填充，按 fraction 截断；
 * 参考 PokeCatch 详情页 stat bar 与章节进度条的细条样式）。
 */
class MiniBarView(context: Context, private val fillColor: Int, trackColor: Int = UiKit.panelFill) : View(context) {
    var fraction: Float = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = trackColor; style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor; style = Paint.Style.FILL }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // v4.25 方头像素条（原全圆角胶囊条与石板 UI 割裂）
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), trackPaint)
        val fw = width * fraction
        if (fw > 0f) canvas.drawRect(0f, 0f, maxOf(fw, height.toFloat()), height.toFloat(), fillPaint)
    }
}

/**
 * v4.17 限高滚动层：内容矮于上限时与普通 WRAP_CONTENT 无异（不滚动、不改观感），
 * 超过上限则封顶并可纵向滚动——小屏（720×1280@320dpi）下设置/铁匠等长面板
 * 底部按钮不再被裁出屏外不可达。panelDialog 统一套用。
 */
/**
 * v4.33：只底部渐隐的滚动层（评审团遗留：原生 isVerticalFadingEdgeEnabled 双边
 * 渐隐——顶部在 scrollY=0 时也淡出成「残影」，底部 alpha 掩膜压不住金色选中边
 * 「穿渐隐」）。改法：dispatchDraw 后在底部 36dp 画透明→面板色的实色渐变盖层，
 * 仅当还能继续下滑时显示，滑到底自动消失；顶部永不渐隐。
 */
open class BottomFadeScrollView(ctx: Context, private val fadeColor: Int? = UiKit.panelFill) : ScrollView(ctx) {
    private val fadePaint = Paint()
    private val fadeRect = RectF()
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val fc = fadeColor ?: return
        if (!canScrollVertically(1)) return
        val h = UiKit.dp(context, 36f)
        val top = height - h
        fadePaint.shader = LinearGradient(0f, top, 0f, height.toFloat(),
            Color.TRANSPARENT, Color.argb(242, Color.red(fc), Color.green(fc), Color.blue(fc)),
            Shader.TileMode.CLAMP)
        fadeRect.set(0f, top, width.toFloat(), height.toFloat())
        canvas.drawRect(fadeRect, fadePaint)
        fadePaint.shader = null
    }
}

class MaxHeightScrollView(ctx: Context, private val maxHeightPx: Int,
                          fadeColor: Int? = UiKit.panelFill) : BottomFadeScrollView(ctx, fadeColor) {
    init {
        isFillViewport = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val capped = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, capped)
    }
}

/**
 * v4.25 程序像素字：不引外部字体（许可证/来源风险），把系统字先渲染到
 * 约 0.55 倍小图再最近邻放大回目标字号，得到硬边缘像素块字形；
 * 配冷钢字色 + 石板底签，替代现代圆体白字黑描边标签（GLM 复评残余）。
 * 缓存按 文本|字号|颜色，条数封顶防无限增长（标签/名签文本有限集）。
 */
object PixelText {
    private const val SCALE = 0.42f  // v4.32 像素颗粒加粗（评审团：标签仍显圆体）
    // v4.27：真 LRU（accessOrder）+ 基线偏移随条目缓存，draw 不再每帧取 fontMetrics；
    // 旧版超 160 条整表 clear 会引发一帧全量重渲染
    private class Entry(val bmp: Bitmap, val baseOff: Float)
    private val cache = LinkedHashMap<String, Entry>(64, 0.75f, true)
    private val measureCache = LinkedHashMap<String, Float>(64, 0.75f, true)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFakeBoldText = true; textAlign = Paint.Align.CENTER; letterSpacing = 0.04f
    }
    private val bmpPaint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    private val dst = android.graphics.RectF()

    fun measure(text: String, sizePx: Float): Float {
        val key = "$text|${sizePx.toInt()}"
        measureCache[key]?.let { return it }
        paint.textSize = sizePx
        val w = paint.measureText(text)
        if (measureCache.size > 160) measureCache.remove(measureCache.keys.first())
        measureCache[key] = w
        return w
    }

    /** 以 cx 为中心、baselineY 为基线绘制像素字；alpha 0..255。 */
    fun draw(canvas: Canvas, text: String, cx: Float, baselineY: Float,
             sizePx: Float, color: Int, alpha: Int = 255) {
        if (text.isEmpty() || sizePx <= 0f) return
        val key = "$text|${sizePx.toInt()}|$color"
        var entry = cache[key]
        if (entry == null) {
            paint.textSize = sizePx * SCALE
            paint.color = color
            val w = maxOf(1, kotlin.math.ceil(paint.measureText(text)).toInt() + 2)
            val fm = paint.fontMetrics
            val h = maxOf(1, kotlin.math.ceil(fm.descent - fm.ascent).toInt() + 2)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawText(text, w / 2f, -fm.ascent + 1f, paint)
            // 基线对齐：小图内基线在 -ascent+1 处，放大后同比例（随条目缓存）
            entry = Entry(bmp, (-fm.ascent + 1f) / SCALE)
            if (cache.size > 160) cache.remove(cache.keys.first())
            cache[key] = entry
        }
        val bmp = entry.bmp
        val dw = bmp.width / SCALE; val dh = bmp.height / SCALE
        val baseOff = entry.baseOff
        dst.set(cx - dw / 2f, baselineY - baseOff, cx + dw / 2f, baselineY - baseOff + dh)
        bmpPaint.alpha = alpha
        canvas.drawBitmap(bmp, null, dst, bmpPaint)
        bmpPaint.alpha = 255
    }
}
