package com.chang.dungeoncrawl

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sign

/**
 * v4.31 相机跟随纯逻辑（渲染层专用，不碰玩法判定/数值/存档/生成，JVM 直测）。
 *
 * 病根（v4.30 及以前）：相机目标虽以玩家为中心，但钳制在世界边界内
 * [0, world-view]。竖屏可见约 20 行、世界总高 27 行，纵向可动范围只剩约
 * 7 格，玩家在房间内上下移动时镜头几乎不动（观感=房间固定镜头），人走到
 * 房底就沉进底部摇杆/技能键区、走到房顶顶进 HUD/小地图区。
 *
 * 修法三件套：
 * 1. 锚点偏上：玩家锚在屏幕 50% × 42%（中部偏上），给底部按键簇留净空。
 * 2. 有限过卷：允许镜头越过世界边界有限距离（横 13% 屏宽 / 纵 28% 屏高），
 *    越界露出的虚空主要落在 HUD 与按键覆盖区，不露大片空白战场；到世界
 *    极边玩家仍偏离锚点，但被钳在约 36%–64% 屏高内，不进按键区。
 * 3. 死区 + 帧率无关 lerp：目标与当前差 ≤0.35 格时镜头不动（站定/微调
 *    不抖），超出部分指数衰减追赶；大跳（新局/读档/传送/换层）直接吸附，
 *    不滑行穿墙。
 */
object CameraLogic {
    const val ANCHOR_X = 0.50f
    const val ANCHOR_Y = 0.42f
    const val OVERSCROLL_X_FRAC = 0.13f
    const val OVERSCROLL_Y_FRAC = 0.28f
    const val DEAD_ZONE_TILES = 0.35f
    const val LOOKAHEAD_TILES = 0.30f
    const val LERP_RATE = 9f
    const val SNAP_TILES = 3.5f

    /** 相机目标（世界像素坐标的视口左上角）。playerX/playerY 为含朝向前视的格坐标。 */
    fun target(
        playerX: Float, playerY: Float, tile: Float,
        viewW: Float, viewH: Float, worldW: Float, worldH: Float
    ): FloatArray {
        val tx = clampAxis(playerX * tile - viewW * ANCHOR_X, viewW, worldW, OVERSCROLL_X_FRAC)
        val ty = clampAxis(playerY * tile - viewH * ANCHOR_Y, viewH, worldH, OVERSCROLL_Y_FRAC)
        return floatArrayOf(tx, ty)
    }

    private fun clampAxis(raw: Float, view: Float, world: Float, overFrac: Float): Float {
        // 世界不比视口大时居中，不钳到一侧
        if (world <= view) return (world - view) / 2f
        val over = view * overFrac
        val lo = -over
        val hi = world - view + over
        return raw.coerceIn(lo, hi)
    }

    /** 是否应直接吸附（首帧/换层由调用方判断；这里只判距离大跳）。 */
    fun shouldSnap(curX: Float, curY: Float, targetX: Float, targetY: Float, tile: Float): Boolean =
        tile > 0f && hypot(targetX - curX, targetY - curY) / tile > SNAP_TILES

    /**
     * 单轴推进：死区内不动；超出死区的部分按指数衰减追赶到「目标-死区」，
     * 停稳时与目标差恰为死区，玩家偏离锚点 ≤0.35 格。
     */
    fun stepAxis(cur: Float, target: Float, tile: Float, dt: Float): Float {
        if (dt <= 0f || tile <= 0f) return cur
        val diff = target - cur
        val dead = DEAD_ZONE_TILES * tile
        if (abs(diff) <= dead) return cur
        val goal = target - sign(diff) * dead
        val k = 1f - exp(-LERP_RATE * dt)
        return cur + (goal - cur) * k
    }

    /** 玩家在屏幕上的位置占比（验证/自测用）：返回 [xFrac, yFrac]。 */
    fun screenFrac(
        playerX: Float, playerY: Float, tile: Float,
        camX: Float, camY: Float, viewW: Float, viewH: Float
    ): FloatArray = floatArrayOf(
        (playerX * tile - camX) / viewW,
        (playerY * tile - camY) / viewH
    )
}
