package com.chang.dungeoncrawl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF

/**
 * v1.9 序列帧特效（素材来自开源库 pixelfx，MIT，见 CREDITS.md）：
 * 官方 render.mjs 以 --sheet --no-actor 导出透明 PNG 图集后，按本工程的瘦身口径
 * 裁有效帧段、15fps、调色板量化打包进 res/drawable-nodpi/fx_*.png。
 * FxSpecs 是纯数据规格（Game 侧靠它算播放时长，不碰 Android 类）；
 * FxPlayer 只负责切片绘制：整图集 decode 一次，drawBitmap 源矩形切片，不预切帧。
 */
object FxSpecs {
    const val FX_HIT = 0          // 近战/远程命中火花（impacts/hit-spark）
    const val FX_CRIT = 1         // 暴击（impacts/crit-hit）
    const val FX_POOF = 2         // 小怪死亡消散（spawn/poof）
    const val FX_DISINTEGRATE = 3 // 精英/Boss 死亡粒子升腾（spawn/disintegrate 后段，避开人形剪影段）
    const val FX_EXPLOSION = 4    // 自爆怪/精英爆裂（explosions/small-explosion 爆点段）
    const val FX_CHEST = 5        // 开箱金色光柱（pickups/loot-beam 换金色板，循环+淡出收尾）
    const val FX_LEVELUP = 6      // 升级光柱（ui/level-up 光柱段；后段烘焙有英文 LEVEL UP 字样故只取前 8 帧，慢放至 10fps）
    const val FX_SLAM = 7         // Boss 登场震地（impacts/ground-slam）
    const val FX_HEAL = 8         // 喝药/罗安治疗（holy/heal-aoe 绿色治疗环；原 holy/heal 带演员剪影不可用）
    const val FX_SHIELD = 9       // 骑士圣盾（holy/divine-shield，循环，按圣盾时长截断+淡出）
    const val FX_METEOR = 10      // 法师陨星落点（fire/meteor 落点段）
    const val FX_FORGE = 11       // 铁匠锻造火花（impacts/hit-spark 换 ember 橙色板）

    class Spec(
        val res: String, val frameW: Int, val frameH: Int, val cols: Int,
        val count: Int, val fps: Float, val pivotX: Float, val pivotY: Float,
        val worldW: Float, val loop: Boolean
    )

    // pivot 为原特效锚点在帧内的比例坐标（导出 JSON 的 pixelfx.pivot / frameSize）；
    // worldW 为默认绘制宽度（世界格），按笔记口径约为原生像素的 0.3 倍/16px 格。
    val SPECS = arrayOf(
        Spec("fx_hit_spark",    136, 80,  7, 7,  15f, 0.3235f, 0.8000f, 2.4f, false),
        Spec("fx_crit_hit",     216, 136, 8, 9,  15f, 0.3889f, 0.7794f, 3.4f, false),
        Spec("fx_poof",         112, 92,  8, 17, 15f, 0.5000f, 0.8696f, 1.9f, false),
        Spec("fx_disintegrate", 176, 100, 8, 16, 15f, 0.2727f, 0.8600f, 2.8f, false),
        Spec("fx_explosion",    150, 120, 8, 25, 15f, 0.5000f, 0.8167f, 3.6f, false),
        Spec("fx_chest",        96,  176, 8, 24, 15f, 0.5000f, 0.9205f, 1.5f, true),
        Spec("fx_level_up",     176, 138, 8, 8,  10f, 0.5000f, 0.8261f, 2.6f, false),
        Spec("fx_ground_slam",  144, 104, 8, 33, 15f, 0.5000f, 0.7885f, 4.2f, false),
        Spec("fx_heal",         256, 136, 8, 28, 15f, 0.5000f, 0.7647f, 2.3f, false),
        Spec("fx_divine_shield", 88, 84,  8, 36, 15f, 0.5000f, 0.8095f, 1.9f, true),
        Spec("fx_meteor",       136, 116, 8, 27, 15f, 0.5515f, 0.8966f, 3.8f, false),
        Spec("fx_forge_spark",  136, 80,  7, 7,  15f, 0.3235f, 0.8000f, 1.7f, false)
    )

    fun duration(id: Int): Float {
        val s = SPECS[id]
        return s.count / s.fps
    }
}

class FxPlayer(ctx: Context) {
    private val appCtx = ctx.applicationContext
    private val paint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    private val sheets = HashMap<Int, Bitmap?>()
    private val sheetsFlipped = HashMap<Int, Bitmap?>()
    private val src = Rect()
    private val dst = RectF()

    private fun sheet(id: Int, flip: Boolean): Bitmap? {
        val cache = if (flip) sheetsFlipped else sheets
        if (cache.containsKey(id)) return cache[id]
        val bmp = try {
            val spec = FxSpecs.SPECS[id]
            val res = appCtx.resources
            val resId = res.getIdentifier(spec.res, "drawable", appCtx.packageName)
            if (resId == 0) null
            else {
                val opts = BitmapFactory.Options().apply { inScaled = false }
                val raw = BitmapFactory.decodeResource(res, resId, opts)
                if (raw != null && flip) {
                    val m = Matrix(); m.preScale(-1f, 1f)
                    Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, false)
                } else raw
            }
        } catch (e: Exception) { null }
        cache[id] = bmp
        return bmp
    }

    /** v4.27：预热常用图集（decode 进缓存），避免战斗首触发时同步解码卡顿。 */
    fun prewarm(ids: IntArray) { for (id in ids) sheet(id, false) }

    /**
     * 在已 translate 到世界坐标的画布上画一帧：(wx, wy) 为世界坐标（格），
     * tile 为每格像素边长。锚点 pivot 对准 (wx, wy)，翻转时锚点同步镜像。
     */
    fun draw(c: Canvas, a: Game.FxAnim, tile: Float, wx: Float, wy: Float) {
        val spec = FxSpecs.SPECS[a.id]
        val bmp = sheet(a.id, a.flip) ?: return
        var idx = (a.t * spec.fps).toInt()
        idx = if (spec.loop) idx % spec.count else idx.coerceAtMost(spec.count - 1)
        if (idx < 0) idx = 0
        val sx = (idx % spec.cols) * spec.frameW
        val sy = (idx / spec.cols) * spec.frameH
        src.set(sx, sy, sx + spec.frameW, sy + spec.frameH)
        val wTiles = if (a.worldW > 0f) a.worldW else spec.worldW
        val wPx = wTiles * tile
        val hPx = wPx * spec.frameH / spec.frameW
        val pivX = if (a.flip) 1f - spec.pivotX else spec.pivotX
        val left = wx * tile - pivX * wPx
        val top = wy * tile - spec.pivotY * hPx
        dst.set(left, top, left + wPx, top + hPx)
        paint.alpha = if (a.fadeOut && a.maxT > 0f) {
            val remain = a.maxT - a.t
            if (remain < 0.3f) (remain / 0.3f * 255).toInt().coerceIn(0, 255) else 255
        } else 255
        c.drawBitmap(bmp, src, dst, paint)
    }
}
