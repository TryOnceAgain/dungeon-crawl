package com.chang.dungeoncrawl

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * v3.9：掉落图标绘制的共享实现——从 GameView 的 v3.8 私有绘制（drawDropFrame /
 * drawArmorShape / drawWeaponShape）原样抽出为对象，GameView 地面掉落与
 * MainActivity 背包面板（自定义 View）共用同一套矢量图标，保证两处长得一样。
 * GameView 原实现经 tinted() 乘 drawAlpha，而掉落图标绘制时 drawAlpha 恒 255
 * （只有玩家造型闪烁段临时改它），故此处不做 tint、行为逐值不变。
 * 自带 Paint/RectF/Path，与 GameView 的绘制状态互不干扰。
 */
object DropIcons {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmpRect = RectF()
    private val drawPath = Path()

    private fun fillCircle(c: Canvas, x: Float, y: Float, r: Float, color: Int) {
        if (r <= 0f) return
        p.color = color; c.drawCircle(x, y, r, p)
    }
    private fun fillRoundRect(c: Canvas, l: Float, t: Float, r: Float, b: Float, rad: Float, color: Int) {
        p.color = color; tmpRect.set(l, t, r, b); c.drawRoundRect(tmpRect, rad, rad, p)
    }
    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, w: Float) {
        p.color = color; p.strokeWidth = w; p.strokeCap = Paint.Cap.ROUND
        c.drawLine(x1, y1, x2, y2, p); p.strokeWidth = 1f; p.strokeCap = Paint.Cap.BUTT
    }
    private fun poly(c: Canvas, pts: FloatArray, color: Int) {
        if (pts.size < 4) return
        drawPath.reset(); drawPath.moveTo(pts[0], pts[1])
        var i = 2; while (i + 1 < pts.size) { drawPath.lineTo(pts[i], pts[i + 1]); i += 2 }
        drawPath.close(); p.color = color; c.drawPath(drawPath, p)
    }
    private fun star(c: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        val pts = FloatArray(16)
        for (i in 0 until 8) {
            val ang = -PI / 2 + i * PI / 4
            val rr = if (i % 2 == 0) r else r * 0.42f
            pts[i * 2] = cx + cos(ang).toFloat() * rr; pts[i * 2 + 1] = cy + sin(ang).toFloat() * rr
        }
        poly(c, pts, color)
    }

    /** 掉落图标底框：深色圆角框 + 品质色描边；套装件再加一圈套装色外描边；
     *  传说品质（最高档）在框后加呼吸光晕。s = 图标边长（px），图标本体由
     *  drawArmorShape / drawWeaponShape 在框内绘制。 */
    fun drawFrame(c: Canvas, cx: Float, cy: Float, s: Float, rarity: Int, setId: Int, animT: Float) {
        val rc = Game.RARITY_COLORS[rarity.coerceIn(0, Game.RARITY_COLORS.size - 1)]
        if (rarity >= Game.RARITY_COLORS.size - 1) {
            val pulse = 0.6f + 0.4f * sin(animT * 3.2f + cx * 0.01f + cy * 0.013f)
            p.color = Color.argb((80 * pulse).toInt().coerceIn(0, 110),
                Color.red(rc), Color.green(rc), Color.blue(rc))
            c.drawCircle(cx, cy, s * 0.74f, p)
        }
        if (setId in Game.SET_COLORS.indices) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = s * 0.05f
            p.color = Game.SET_COLORS[setId]
            tmpRect.set(cx - s * 0.59f, cy - s * 0.59f, cx + s * 0.59f, cy + s * 0.59f)
            c.drawRoundRect(tmpRect, s * 0.15f, s * 0.15f, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        p.color = Color.argb(215, 22, 18, 32)
        tmpRect.set(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2)
        c.drawRoundRect(tmpRect, s * 0.12f, s * 0.12f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.06f
        p.color = rc
        c.drawRoundRect(tmpRect, s * 0.12f, s * 0.12f, p)
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
    }

    /** 防具矢量图标（按槽位画轮廓）：头盔=穹顶+盔檐+面甲缝、胸甲=躯干廓形、
     *  护腿=双片+腰带、战靴=双靴（趾向外）。u = s/2，坐标均为相对中心的比例。 */
    /** v4.64：每件独立图标 = 槽位轮廓 × 品质材质色 × 套装纹样 × 强化点。
     *  品质材质：普通粗布褐/优秀青铜绿/稀有钢蓝/史诗紫晶/传说鎏金；
     *  套装纹样：守望者眼/疾风翼线/熔火焰星/霜语雪花（形状+颜色双通道）；
     *  程序化矢量（评审团选优：外部素材许可/风格/体积风险高，见 CREDITS）。 */
    fun drawArmorShape(c: Canvas, cx: Float, cy: Float, s: Float, slot: Int,
                       rarity: Int = 2, setId: Int = -1, forgeLv: Int = 0) {
        val ink = when (rarity.coerceIn(0, 4)) {
            0 -> Color.rgb(196, 164, 128)
            1 -> Color.rgb(150, 205, 160)
            2 -> Color.rgb(165, 200, 245)
            3 -> Color.rgb(205, 165, 255)
            else -> Color.rgb(255, 214, 110)
        }
        val dark = Color.rgb(22, 18, 30)
        val u = s / 2f
        fun lx(v: Float) = cx + v * u
        fun ly(v: Float) = cy + v * u
        when (slot) {
            Game.SLOT_HELM -> {
                p.color = ink
                tmpRect.set(lx(-0.72f), ly(-0.8f), lx(0.72f), ly(0.36f))
                c.drawArc(tmpRect, 180f, 180f, true, p)
                fillRoundRect(c, lx(-0.84f), ly(-0.04f), lx(0.84f), ly(0.14f), u * 0.07f, ink)
                line(c, lx(0f), ly(-0.12f), lx(0f), ly(0.66f), dark, s * 0.06f)
                line(c, lx(-0.42f), ly(0.34f), lx(0.42f), ly(0.34f), dark, s * 0.045f)
            }
            Game.SLOT_CHEST -> {
                poly(c, floatArrayOf(
                    lx(-0.52f), ly(-0.72f), lx(-0.8f), ly(-0.42f), lx(-0.62f), ly(0.68f),
                    lx(0.62f), ly(0.68f), lx(0.8f), ly(-0.42f), lx(0.52f), ly(-0.72f),
                    lx(0.2f), ly(-0.52f), lx(-0.2f), ly(-0.52f)), ink)
                line(c, lx(0f), ly(-0.44f), lx(0f), ly(0.62f), dark, s * 0.05f)
                line(c, lx(-0.6f), ly(0.1f), lx(0.6f), ly(0.1f), dark, s * 0.04f)
            }
            Game.SLOT_LEGS -> {
                fillRoundRect(c, lx(-0.68f), ly(-0.74f), lx(0.68f), ly(-0.5f), u * 0.06f, ink)
                fillRoundRect(c, lx(-0.64f), ly(-0.44f), lx(-0.1f), ly(0.7f), u * 0.1f, ink)
                fillRoundRect(c, lx(0.1f), ly(-0.44f), lx(0.64f), ly(0.7f), u * 0.1f, ink)
                line(c, lx(-0.37f), ly(-0.1f), lx(-0.37f), ly(0.55f), dark, s * 0.04f)
                line(c, lx(0.37f), ly(-0.1f), lx(0.37f), ly(0.55f), dark, s * 0.04f)
            }
            else -> {   // SLOT_BOOTS：双靴，趾向外
                for (sgn in floatArrayOf(-1f, 1f)) {
                    val bx = cx + sgn * u * 0.4f
                    poly(c, floatArrayOf(
                        bx - u * 0.18f, ly(-0.72f), bx + u * 0.18f, ly(-0.72f),
                        bx + u * 0.18f, ly(0.3f), bx + sgn * u * 0.44f, ly(0.48f),
                        bx + sgn * u * 0.44f, ly(0.7f), bx - u * 0.18f, ly(0.7f)), ink)
                    line(c, bx - u * 0.18f, ly(0.3f), bx + u * 0.18f, ly(0.3f), dark, s * 0.04f)
                }
            }
        }
        // v4.64 套装纹样（中心徽记，形状区分不只靠颜色）
        if (setId in Game.SET_COLORS.indices) {
            val sc = Game.SET_COLORS[setId]
            when (setId) {
                Game.SET_WATCHER -> {   // 眼
                    fillCircle(c, cx, cy + u * 0.08f, u * 0.2f, sc)
                    fillCircle(c, cx, cy + u * 0.08f, u * 0.09f, dark)
                }
                Game.SET_GALE -> {   // 翼线
                    line(c, lx(-0.34f), ly(0.22f), lx(0.3f), ly(-0.08f), sc, s * 0.055f)
                    line(c, lx(-0.26f), ly(0.4f), lx(0.22f), ly(0.12f), sc, s * 0.045f)
                }
                Game.SET_EMBER -> star(c, cx, cy + u * 0.1f, u * 0.24f, sc)   // 焰星
                else -> {   // 霜语雪花
                    for (a in floatArrayOf(0f, 60f, 120f)) {
                        val rad = Math.toRadians(a.toDouble())
                        line(c, cx - cos(rad).toFloat() * u * 0.22f, cy + u * 0.1f - sin(rad).toFloat() * u * 0.22f,
                            cx + cos(rad).toFloat() * u * 0.22f, cy + u * 0.1f + sin(rad).toFloat() * u * 0.22f,
                            sc, s * 0.04f)
                    }
                }
            }
        }
        // v4.64 品质饰边：史诗/传说加顶部宝石点（传说双点）
        if (rarity >= 3) {
            fillCircle(c, cx, ly(-0.86f), u * 0.1f,
                if (rarity >= 4) Color.rgb(255, 240, 170) else Color.rgb(225, 190, 255))
            if (rarity >= 4) {
                fillCircle(c, lx(-0.34f), ly(-0.78f), u * 0.07f, Color.rgb(255, 240, 170))
                fillCircle(c, lx(0.34f), ly(-0.78f), u * 0.07f, Color.rgb(255, 240, 170))
            }
        }
        // v4.64 强化点（底部金点 = forgeLv）
        for (i in 0 until forgeLv.coerceIn(0, 3)) {
            fillCircle(c, cx + (i - (forgeLv - 1) / 2f) * u * 0.34f, ly(0.88f),
                u * 0.09f, UiKit.gold)
        }
    }

    /** 武器矢量图标（按类型画轮廓特征）：枪/弩/弓/镖/杖/剑/矛/轮各有辨识形。 */
    fun drawWeaponShape(c: Canvas, cx: Float, cy: Float, s: Float, type: Int, rarity: Int = 2) {
        val steel = Color.rgb(206, 213, 225)
        val wood = Color.rgb(158, 108, 62)
        val dark = Color.rgb(22, 18, 30)
        val u = s / 2f
        fun lx(v: Float) = cx + v * u
        fun ly(v: Float) = cy + v * u
        fun crossbow(poison: Boolean, blast: Boolean) {
            line(c, lx(-0.52f), ly(-0.6f), lx(0f), ly(0f), wood, s * 0.075f)
            line(c, lx(-0.52f), ly(0.6f), lx(0f), ly(0f), wood, s * 0.075f)
            line(c, lx(-0.52f), ly(-0.6f), lx(-0.52f), ly(0.6f), steel, s * 0.03f)
            line(c, lx(-0.1f), ly(0f), lx(0.72f), ly(0f), wood, s * 0.09f)
            line(c, lx(0.05f), ly(0f), lx(0.6f), ly(0f), steel, s * 0.045f)
            poly(c, floatArrayOf(lx(0.6f), ly(-0.12f), lx(0.82f), ly(0f), lx(0.6f), ly(0.12f)), steel)
            if (poison) fillCircle(c, lx(0.15f), ly(0.48f), u * 0.17f, Color.rgb(130, 230, 110))
            if (blast) star(c, lx(0.62f), ly(-0.34f), u * 0.3f, Color.rgb(255, 150, 60))
        }
        fun staff(orb: () -> Unit) {
            line(c, lx(-0.55f), ly(0.62f), lx(0.32f), ly(-0.32f), wood, s * 0.075f)
            orb()
        }
        when (type) {
            Game.WP_PISTOL -> {
                fillRoundRect(c, lx(-0.72f), ly(-0.38f), lx(0.52f), ly(-0.02f), u * 0.08f, steel)
                fillRoundRect(c, lx(0.38f), ly(-0.32f), lx(0.8f), ly(-0.1f), u * 0.05f, steel)
                poly(c, floatArrayOf(
                    lx(-0.48f), ly(0f), lx(-0.14f), ly(0f),
                    lx(-0.28f), ly(0.64f), lx(-0.6f), ly(0.64f)), dark)
                fillCircle(c, lx(-0.3f), ly(-0.2f), u * 0.09f, UiKit.gold)
            }
            Game.WP_SCATTER -> crossbow(poison = false, blast = false)
            Game.WP_BOW -> {
                p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.07f; p.color = wood
                tmpRect.set(lx(-0.88f), ly(-0.98f), lx(0.88f), ly(0.98f))
                c.drawArc(tmpRect, 100f, 160f, false, p)
                p.style = Paint.Style.FILL; p.strokeWidth = 1f
                line(c, lx(-0.15f), ly(-0.94f), lx(-0.15f), ly(0.94f), steel, s * 0.03f)
                line(c, lx(-0.15f), ly(0f), lx(0.66f), ly(0f), steel, s * 0.045f)
                poly(c, floatArrayOf(lx(0.66f), ly(-0.11f), lx(0.86f), ly(0f), lx(0.66f), ly(0.11f)), steel)
            }
            Game.WP_BOOMERANG -> {
                poly(c, floatArrayOf(
                    lx(0.68f), ly(-0.58f), lx(0.12f), ly(0.02f), lx(0.62f), ly(0.6f),
                    lx(0.3f), ly(0.7f), lx(-0.3f), ly(0.12f), lx(0.3f), ly(-0.7f)), steel)
                fillCircle(c, lx(0.16f), ly(0.02f), u * 0.1f, dark)
            }
            Game.WP_LASER -> staff {
                fillCircle(c, lx(0.5f), ly(-0.5f), u * 0.3f, Color.rgb(190, 130, 255))
                fillCircle(c, lx(0.5f), ly(-0.5f), u * 0.16f, Color.rgb(232, 205, 255))
                line(c, lx(0.5f), ly(-0.92f), lx(0.5f), ly(-0.78f), Color.rgb(190, 130, 255), s * 0.04f)
                line(c, lx(0.08f), ly(-0.5f), lx(0.22f), ly(-0.5f), Color.rgb(190, 130, 255), s * 0.04f)
                line(c, lx(0.78f), ly(-0.5f), lx(0.92f), ly(-0.5f), Color.rgb(190, 130, 255), s * 0.04f)
            }
            Game.WP_ICE -> staff {
                poly(c, floatArrayOf(
                    lx(0.5f), ly(-0.82f), lx(0.72f), ly(-0.38f),
                    lx(0.5f), ly(0.02f), lx(0.28f), ly(-0.38f)), Color.rgb(160, 225, 255))
                line(c, lx(0.5f), ly(-0.66f), lx(0.5f), ly(-0.14f), Color.rgb(230, 248, 255), s * 0.035f)
            }
            Game.WP_POISON -> crossbow(poison = true, blast = false)
            Game.WP_GREATSWORD -> {
                c.save(); c.rotate(45f, cx, cy)
                poly(c, floatArrayOf(
                    lx(0f), ly(-0.82f), lx(0.14f), ly(-0.3f), lx(0.14f), ly(0.06f),
                    lx(-0.14f), ly(0.06f), lx(-0.14f), ly(-0.3f)), steel)
                fillRoundRect(c, lx(-0.36f), ly(0.08f), lx(0.36f), ly(0.22f), u * 0.05f, UiKit.gold)
                fillRoundRect(c, lx(-0.08f), ly(0.22f), lx(0.08f), ly(0.58f), u * 0.04f, dark)
                fillCircle(c, lx(0f), ly(0.66f), u * 0.1f, UiKit.gold)
                c.restore()
            }
            Game.WP_SPEAR -> {
                c.save(); c.rotate(45f, cx, cy)
                line(c, lx(0f), ly(-0.5f), lx(0f), ly(0.78f), wood, s * 0.065f)
                poly(c, floatArrayOf(
                    lx(0f), ly(-0.9f), lx(0.15f), ly(-0.48f), lx(-0.15f), ly(-0.48f)), steel)
                c.restore()
            }
            Game.WP_MOONBLADE -> {
                fillCircle(c, lx(0f), ly(0f), u * 0.58f, Color.rgb(230, 235, 255))
                fillCircle(c, lx(0.3f), ly(-0.14f), u * 0.48f, Color.rgb(22, 18, 32))
                star(c, lx(-0.42f), ly(0.42f), u * 0.14f, Color.rgb(255, 240, 170))
            }
            Game.WP_BLAST -> crossbow(poison = false, blast = true)
            Game.WP_THUNDER -> staff {
                poly(c, floatArrayOf(
                    lx(0.58f), ly(-0.84f), lx(0.3f), ly(-0.26f), lx(0.5f), ly(-0.26f),
                    lx(0.24f), ly(0.18f), lx(0.66f), ly(-0.4f), lx(0.46f), ly(-0.4f)),
                    Color.rgb(255, 235, 130))
            }
            Game.WP_CHARGE -> {
                // 蓄能重炮：粗炮管 + 炮口 + 双轮 + 蓄能核心
                c.save(); c.rotate(-18f, cx, cy)
                fillRoundRect(c, lx(-0.62f), ly(-0.2f), lx(0.55f), ly(0.2f), u * 0.09f, steel)
                fillRoundRect(c, lx(0.48f), ly(-0.3f), lx(0.78f), ly(0.3f), u * 0.07f, dark)
                fillCircle(c, lx(-0.18f), ly(0f), u * 0.17f, Color.rgb(255, 120, 70))
                fillCircle(c, lx(-0.18f), ly(0f), u * 0.09f, Color.rgb(255, 215, 94))
                c.restore()
                fillCircle(c, lx(-0.34f), ly(0.52f), u * 0.2f, dark)
                fillCircle(c, lx(0.3f), ly(0.52f), u * 0.2f, dark)
                fillCircle(c, lx(-0.34f), ly(0.52f), u * 0.08f, steel)
                fillCircle(c, lx(0.3f), ly(0.52f), u * 0.08f, steel)
            }
            Game.WP_HOMING -> {
                // 追踪蜂刺：细刺 + 尾翼 + 蜂黄绿毒囊
                c.save(); c.rotate(45f, cx, cy)
                line(c, lx(0f), ly(-0.78f), lx(0f), ly(0.55f), steel, s * 0.055f)
                poly(c, floatArrayOf(
                    lx(0f), ly(-0.92f), lx(0.13f), ly(-0.52f), lx(-0.13f), ly(-0.52f)), steel)
                poly(c, floatArrayOf(
                    lx(0f), ly(0.3f), lx(0.3f), ly(0.72f), lx(0f), ly(0.6f)), Color.rgb(215, 255, 130))
                poly(c, floatArrayOf(
                    lx(0f), ly(0.3f), lx(-0.3f), ly(0.72f), lx(0f), ly(0.6f)), Color.rgb(215, 255, 130))
                fillCircle(c, lx(0f), ly(0.05f), u * 0.13f, Color.rgb(215, 255, 130))
                c.restore()
            }
            else -> {   // 未知类型兜底：剑形（不留空白）
                line(c, lx(-0.5f), ly(0.55f), lx(0.5f), ly(-0.55f), steel, s * 0.09f)
                line(c, lx(0.18f), ly(-0.02f), lx(-0.02f), ly(0.18f), UiKit.gold, s * 0.07f)
            }
        }
    }
}
