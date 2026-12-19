package com.chang.dungeoncrawl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LightingColorFilter
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.cos
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.PI
import kotlin.random.Random

/** 地牢画布（相机跟随玩家）+ 固定步长主循环（60 步/秒）。世界坐标以格为单位。 */
class GameView(context: Context, private val game: Game) : View(context) {

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    // v2.5：迷雾变异的光照罩（径向渐变，每帧按玩家位置新建 shader——与 HUD 每帧新建 drawable 同量级开销）
    private val fogPaint = Paint()
    private val tmpRect = RectF()
    private val drawPath = Path()
    private val ovalRect = RectF()
    private var drawAlpha = 255
    // v4.27 性能：描边 LightingColorFilter 常量化（旧版每怪每帧新建 1 个+皮肤染色 2 个）
    private val heroOutlineFilter = LightingColorFilter(0, Color.rgb(255, 238, 196))
    private val monOutlineFilter = LightingColorFilter(0, Color.rgb(244, 233, 200)) // #F4E9C8 浅描边（暗部辨识，5 模型共识）
    private val eliteOutlineFilter = LightingColorFilter(0, Color.rgb(255, 216, 74)) // #FFD84A 精英/Boss 高亮描边
    private val skinFilterCache = HashMap<Int, LightingColorFilter>()
    private fun skinFilter(ch: Int, skin: Int): LightingColorFilter =
        skinFilterCache.getOrPut(ch * 16 + skin) {
            val t = Game.skinTintOf(ch, skin) ?: intArrayOf(0xFFFFFFFF.toInt(), 0)
            LightingColorFilter(t[0], t[1])
        }
    // v4.27 性能：RadialGradient 缓存——shader 以原点建、setLocalMatrix 平移到光心，
    // 同半径档+同色阶复用（光池/暗罩/暗角/迷雾旧版每帧新建 3-4 个 shader）
    // v4.34：整型键+色阶数组缓存——旧版每帧拼字符串键+新建 intArray/floatArray
    // （光池/暗罩/暗角/迷雾 3–4 次/帧），现 code 区分用途/主题/档位，数组只建一次。
    private val gradCache = HashMap<Int, RadialGradient>()
    private val gradColors = HashMap<Int, IntArray>()
    private val gradMatrix = android.graphics.Matrix()
    private val poolStops = floatArrayOf(0f, 0.5f, 0.8f, 1f)
    private val darkStops = floatArrayOf(0f, 0.50f, 0.78f, 1f)
    private val vigStops = floatArrayOf(0.32f, 0.70f, 1f)
    private val fogStops = floatArrayOf(0f, Game.FOG_CLEAR_TILES / Game.FOG_FADE_TILES, 1f)
    private fun cachedRadialGradient(code: Int, cx: Float, cy: Float, r: Float,
                             colors: () -> IntArray, stops: FloatArray): RadialGradient {
        val k = code * 1000003 + r.toInt()
        val sh = gradCache.getOrPut(k) {
            if (gradCache.size > 24) gradCache.clear()
            RadialGradient(0f, 0f, r, gradColors.getOrPut(code) { colors() },
                stops, Shader.TileMode.CLAMP)
        }
        gradMatrix.setTranslate(cx, cy)
        sh.setLocalMatrix(gradMatrix)
        return sh
    }
    // v4.34：精英词缀名签按 affix 掩码缓存（旧版每精英每帧 filter+joinToString）
    private val eliteTagCache = HashMap<Int, String>()
    private fun eliteTags(affixes: Int): String = eliteTagCache.getOrPut(affixes) {
        Game.AFX_NAMES.indices.filter { affixes and (1 shl it) != 0 }
            .joinToString("·") { Game.AFX_NAMES[it] }
    }
    // v4.34：虚线走廊 DashPathEffect 按虚线长缓存（旧版每条虚线走廊每帧新建）
    private val dashCache = HashMap<Int, DashPathEffect>()
    private fun dashEffect(onPx: Float, offPx: Float): DashPathEffect =
        dashCache.getOrPut(onPx.toInt() * 1024 + offPx.toInt()) {
            if (dashCache.size > 8) dashCache.clear()
            DashPathEffect(floatArrayOf(onPx, offPx), 0f)
        }
    // v4.27 性能：火把坐标换层预计算（旧版每帧扫可见格+tileHash 判火把）
    private var torchKey = 0
    private var torchSeed = 0L; private var torchFloor = -1
    private var torchRoomsSig = IntArray(0)
    private var torchCells: List<IntArray> = emptyList()
    private fun torchCells(): List<IntArray> {
        // v4.34：整型哈希键（旧版每帧拼长字符串+joinToString 房间类型）；
        // 审查修复轮：命中再比对 seed/floor/房间签名全字段，哈希碰撞不复用错火把。
        var key = (game.runSeed xor (game.runSeed ushr 32)).toInt()
        key = key * 31 + game.floor; key = key * 31 + game.mode
        key = key * 31 + game.difficulty; key = key * 31 + game.ngLevel
        key = key * 31 + game.stairsX; key = key * 31 + game.stairsY
        for (r in game.rooms) key = key * 31 + r.cell * 16 + r.type
        var roomsSame = torchRoomsSig.size == game.rooms.size
        if (roomsSame) for (i in game.rooms.indices)
            if (torchRoomsSig[i] != game.rooms[i].cell * 16 + game.rooms[i].type) { roomsSame = false; break }
        if (key != torchKey || game.runSeed != torchSeed || game.floor != torchFloor || !roomsSame) {
            torchKey = key; torchSeed = game.runSeed; torchFloor = game.floor
            torchRoomsSig = IntArray(game.rooms.size) { game.rooms[it].cell * 16 + game.rooms[it].type }
            val list = ArrayList<IntArray>()
            for (y in 0 until Game.H) for (x in 0 until Game.W) {
                if (game.tile(x, y) != Game.T_WALL) continue
                if (game.tile(x, y + 1) == Game.T_WALL) continue
                if (tileHash(x, y, 7) % 100 in 3..7) list.add(intArrayOf(x, y))
            }
            torchCells = list
        }
        return torchCells
    }
    private val shakeRnd = Random(System.nanoTime())

    // ---------- v1.7.2 像素素材（0x72 Dungeon Tileset II v1.2，CC0，见 CREDITS.md） ----------
    // 图集整图在 res/drawable-nodpi/sprites.png，初始化时 decode 一次并预切帧+预翻转缓存；
    // onDraw 只 drawBitmap。任何一步失败 spritesReady=false，全部回退到 v1.7.1 矢量绘制。
    private val bmpPaint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    private val dstRect = RectF()
    private var spritesReady = false
    private var heroIdle = arrayOfNulls<Array<Bitmap>>(Game.CHAR_NAMES.size)
    private var heroIdleF = arrayOfNulls<Array<Bitmap>>(Game.CHAR_NAMES.size)
    private var heroRun = arrayOfNulls<Array<Bitmap>>(Game.CHAR_NAMES.size)
    private var heroRunF = arrayOfNulls<Array<Bitmap>>(Game.CHAR_NAMES.size)
    private var heroHit = arrayOfNulls<Bitmap>(Game.CHAR_NAMES.size)
    private var heroHitF = arrayOfNulls<Bitmap>(Game.CHAR_NAMES.size)
    private var monIdle = arrayOfNulls<Array<Bitmap>>(16)   // v2.4：扩到 11（祭司 10）；v3.21：扩到 13（盗贼 11 / 镜像 12）；v3.24：扩到 14（深渊守望者 13）；v4.10：扩到 16（狙击 14 / 潜行 15）
    private var monIdleF = arrayOfNulls<Array<Bitmap>>(16)
    // v4.6：宠物团子帧——史莱姆行青蓝染色（与敌对史莱姆一眼可分），缩小绘制
    private var petFrames: Array<Bitmap>? = null
    private var petFramesF: Array<Bitmap>? = null
    // v4.11：进化形态「团团」帧——同行深蓝染色（放大绘制 + 皇冠配饰另画）
    private var petEvoFrames: Array<Bitmap>? = null
    private var petEvoFramesF: Array<Bitmap>? = null
    private var petBranchFrames: Array<Array<Bitmap>?> = arrayOfNulls(3)   // v4.85 分支染色
    private var petBranchFramesF: Array<Array<Bitmap>?> = arrayOfNulls(3)
    private var monRun = arrayOfNulls<Array<Bitmap>>(16)
    private var monRunF = arrayOfNulls<Array<Bitmap>>(16)
    private var monW = IntArray(16)
    private var monH = IntArray(16)
    // v3.21：镜像精灵——玩家当前角色的 hero 帧 + 青色镜像染色（按角色预切 5 套，运行时按 game.character 取）
    private var mirrorIdle = arrayOfNulls<Array<Bitmap>>(Game.CHAR_NAMES.size)
    private var mirrorIdleF = arrayOfNulls<Array<Bitmap>>(Game.CHAR_NAMES.size)
    private var mirrorRun = arrayOfNulls<Array<Bitmap>>(Game.CHAR_NAMES.size)
    private var mirrorRunF = arrayOfNulls<Array<Bitmap>>(Game.CHAR_NAMES.size)
    private var floorBmps = arrayOfNulls<Bitmap>(8)
    private var wallTopBmp: Bitmap? = null
    private var wallMidBmp: Bitmap? = null
    // v1.13：四段主题色板——加载时用 LightingColorFilter 由原图生成染色副本（theme 0 = 原图引用）
    // v3.24：扩到五段（theme 4 = 深渊回廊，深青绿系，与虚空紫明确区分）
    private var floorBmpsT = Array(5) { arrayOfNulls<Bitmap>(8) }
    private var wallMidT = arrayOfNulls<Bitmap>(5)
    // v4.21：深处虚空墙（不贴开放区）改用重压暗的墙砖纹理——旧版纯色平涂，
    // 房间外整片糊成紫色平面、边界消失；压暗砖纹保留「黑暗」氛围但有结构
    private var wallVoidT = arrayOfNulls<Bitmap>(5)
    private var wallTopT = arrayOfNulls<Bitmap>(5)   // v4.22：墙顶面（亮）染色副本
    private var pillarT = arrayOfNulls<Bitmap>(5)
    private var gooT = arrayOfNulls<Bitmap>(5)
    private var curTheme = 0
    // 位图不可用时的纯色兜底也随主题（地砖 A/B 两色、墙面 A/B 两色，下标 = 主题）
    // v4.21：地面整体提亮、墙面整体压暗——可走/不可走先靠明度分开（与位图染色同口径）
    private val floorFallbackA = intArrayOf(Color.rgb(96, 86, 74), Color.rgb(104, 78, 62), Color.rgb(78, 90, 104), Color.rgb(88, 76, 98), Color.rgb(62, 92, 86))
    private val floorFallbackB = intArrayOf(Color.rgb(104, 94, 82), Color.rgb(112, 86, 70), Color.rgb(86, 98, 112), Color.rgb(96, 84, 106), Color.rgb(70, 100, 94))
    private val wallFallbackA = intArrayOf(Color.rgb(52, 47, 44), Color.rgb(62, 44, 36), Color.rgb(44, 54, 68), Color.rgb(54, 44, 66), Color.rgb(34, 58, 56))
    private val wallFallbackB = intArrayOf(Color.rgb(128, 116, 100), Color.rgb(138, 108, 88), Color.rgb(112, 126, 144), Color.rgb(124, 108, 140), Color.rgb(96, 134, 124))

    /** v1.13：色板变换——乘色压色调 + 加色提氛围，生成染色副本（不改原图）。 */
    private fun tintBmp(src: Bitmap?, mul: Int, add: Int): Bitmap? {
        if (src == null) return null
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val paint = Paint().apply {
            isFilterBitmap = false
            colorFilter = LightingColorFilter(mul, add)
        }
        cv.drawBitmap(src, 0f, 0f, paint)
        return out
    }
    /**
     * v4.22 美术重构（参考 Soul Knight / Shattered Pixel Dungeon 的配色纪律：
     * 低饱和底 + 少量强调色）：去饱和 + 明度缩放 + 暖色偏移的预染色。
     * 0x72 原图偏紫灰且裂纹对比强，v4.21 只压明度得到灰紫平板；本版先把
     * 饱和度抽掉大半再给暖灰基调，地面/墙面回归石材感，主题色只做点缀。
     */
    private fun gradeBmp(src: Bitmap?, sat: Float, scale: Float,
                         addR: Float, addG: Float, addB: Float): Bitmap? {
        if (src == null) return null
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val inv = 1f - sat
        val r = 0.213f * inv; val g = 0.715f * inv; val b = 0.072f * inv
        val cm = ColorMatrix(floatArrayOf(
            (r + sat) * scale, g * scale, b * scale, 0f, addR,
            r * scale, (g + sat) * scale, b * scale, 0f, addG,
            r * scale, g * scale, (b + sat) * scale, 0f, addB,
            0f, 0f, 0f, 1f, 0f))
        val paint = Paint().apply {
            isFilterBitmap = false
            colorFilter = ColorMatrixColorFilter(cm)
        }
        cv.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    /** v4.22：各主题光色（主角光池/火把光晕共用）——主题色只以光的形式出现。 */
    private fun themeLightColor(alpha: Int): Int = when (curTheme) {
        1 -> Color.argb(alpha, 255, 150, 80)
        2 -> Color.argb(alpha, 170, 210, 245)
        3 -> Color.argb(alpha, 190, 150, 240)
        4 -> Color.argb(alpha, 110, 225, 205)
        else -> Color.argb(alpha, 255, 196, 120)
    }

    /** v4.22：深处虚空底色——近黑微染主题，房间像浮在黑暗里（不再铺满黑砖）。 */
    private fun voidColor(): Int = when (curTheme) {
        1 -> Color.rgb(16, 10, 8)
        2 -> Color.rgb(8, 12, 18)
        3 -> Color.rgb(12, 9, 18)
        4 -> Color.rgb(6, 14, 14)
        else -> Color.rgb(11, 10, 13)
    }

    private var ladderBmp: Bitmap? = null
    private var doorClosedBmp: Bitmap? = null
    private var doorOpenBmp: Bitmap? = null
    private var chestFull = arrayOfNulls<Bitmap>(3)
    private var chestEmpty = arrayOfNulls<Bitmap>(3)
    private var crateBmp: Bitmap? = null
    // v1.8：NPC 精灵（下标 0=铁匠 knight_f / 1=罗安 elf_f）与咪噜 imp
    private var npcIdle = arrayOfNulls<Array<Bitmap>>(5)   // v4.63：NPC 扩到五位（白芷/陆九章染色变体）
    private var impIdle: Array<Bitmap>? = null
    // v1.7.6：布局/装饰素材（同 0x72 图集）
    private var pillarBmp: Bitmap? = null
    private var bannerBmps = arrayOfNulls<Bitmap>(4)
    private var gooBmp: Bitmap? = null
    private var holeBmp: Bitmap? = null
    private var skullBmp: Bitmap? = null
    private var flaskRedBmp: Bitmap? = null
    private var flaskBlueBigBmp: Bitmap? = null
    private var heartBmp: Bitmap? = null
    private var coinBmps = arrayOfNulls<Bitmap>(4)

    // v1.9：pixelfx 序列帧播放器（懒加载图集，加载失败时 draw 自动跳过，不影响游戏）
    private val fxPlayer by lazy { FxPlayer(context) }

    init { loadSprites() }

    private fun cutBmp(sheet: Bitmap, x: Int, y: Int, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(sheet, x, y, w, h)

    private fun flipBmp(src: Bitmap): Bitmap {
        val m = Matrix(); m.preScale(-1f, 1f)
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, false)
    }

    private fun animFrames(sheet: Bitmap, x: Int, y: Int, w: Int, h: Int, n: Int): Array<Bitmap> =
        Array(n) { cutBmp(sheet, x + it * w, y, w, h) }

    private fun flipped(frames: Array<Bitmap>): Array<Bitmap> =
        Array(frames.size) { flipBmp(frames[it]) }

    private fun loadSprites() {
        try {
            val res = context.resources
            val id = res.getIdentifier("sprites", "drawable", context.packageName)
            if (id == 0) return
            val opts = BitmapFactory.Options().apply { inScaled = false }
            val sheet = BitmapFactory.decodeResource(res, id, opts) ?: return
            if (sheet.width < 512 || sheet.height < 512) return
            // 主角行 y：骑士 knight_m=100 / 游侠 elf_m=36 / 法师 wizzard_m=164 / 刺客 wizzard_f=132 /
            // 唤魂者 elf_f=4（下标=CHAR_*）。图集 6 行角色至此全数占用（余下无空行）。
            // v2.3：本图集（v1.2）只有 6 行角色、无 rogue/盗贼行；刺客用未被任何角色/NPC 占用的
            // wizzard_f 行 + 深紫染色（与 v1.13 主题染色同机制 LightingColorFilter）作暗影变体兜底。
            // v3.5：唤魂者用最后的空行 elf_f（金发绿裙精灵）+ 青灰染色压成苍白招魂者观感。
            // v3.23：炼金术士——图集 6 行已全占用，无空行可切；复用法师 wizzard_m 行（y=164，
            // 法袍+法杖与炼金术士的袍+瓶轮廓最接近）+ 黄铜绿染色（mul 压红提绿、add 微提黄）
            // 作专属变体，与刺客/唤魂者的染色兜底同机制；镜像怪的炼金术士脸走同一帧再叠
            // 镜像青染（下方 mirror 循环自动覆盖）。矢量兜底见 drawPlayerFigure 的专属分支。
            // v4.15：机械师复用铁匠 knight_f 行（y=68，工匠装束与机械师最接近）+ 铜钢染色
            val heroY = intArrayOf(100, 36, 164, 132, 4, 164, 68)
            for (ch in Game.CHAR_NAMES.indices) {
                var idle = animFrames(sheet, 128, heroY[ch], 16, 28, 4)
                var run = animFrames(sheet, 192, heroY[ch], 16, 28, 4)
                var hit = cutBmp(sheet, 256, heroY[ch], 16, 28)
                if (ch == Game.CHAR_ASSASSIN) {
                    val mul = Color.rgb(108, 94, 148); val add = Color.rgb(10, 6, 20)
                    idle = Array(idle.size) { tintBmp(idle[it], mul, add) ?: idle[it] }
                    run = Array(run.size) { tintBmp(run[it], mul, add) ?: run[it] }
                    hit = tintBmp(hit, mul, add) ?: hit
                }
                if (ch == Game.CHAR_SUMMONER) {
                    val mul = Color.rgb(148, 176, 180); val add = Color.rgb(6, 10, 12)
                    idle = Array(idle.size) { tintBmp(idle[it], mul, add) ?: idle[it] }
                    run = Array(run.size) { tintBmp(run[it], mul, add) ?: run[it] }
                    hit = tintBmp(hit, mul, add) ?: hit
                }
                if (ch == Game.CHAR_ALCHEMIST) {
                    val mul = Color.rgb(178, 190, 92); val add = Color.rgb(22, 16, 0)
                    idle = Array(idle.size) { tintBmp(idle[it], mul, add) ?: idle[it] }
                    run = Array(run.size) { tintBmp(run[it], mul, add) ?: run[it] }
                    hit = tintBmp(hit, mul, add) ?: hit
                }
                if (ch == Game.CHAR_MECHANIC) {
                    // v4.15：铜钢染色（mul 压蓝提铜、add 微提暖）与铁匠 NPC 本体区分
                    val mul = Color.rgb(216, 168, 120); val add = Color.rgb(26, 14, 2)
                    idle = Array(idle.size) { tintBmp(idle[it], mul, add) ?: idle[it] }
                    run = Array(run.size) { tintBmp(run[it], mul, add) ?: run[it] }
                    hit = tintBmp(hit, mul, add) ?: hit
                }
                heroIdle[ch] = idle
                heroRun[ch] = run
                heroIdleF[ch] = flipped(idle)
                heroRunF[ch] = flipped(run)
                heroHit[ch] = hit; heroHitF[ch] = flipBmp(hit)
            }
            // v3.21：镜像帧——五名角色的 hero 帧统一青色镜像染色（mul 压暗偏青 + add 提青），
            // 与回声分身的青色罩光同语言；镜像怪「长着玩家的脸」是它的核心读图信息
            run {
                val mMul = Color.rgb(110, 195, 230); val mAdd = Color.rgb(14, 26, 38)
                for (ch in Game.CHAR_NAMES.indices) {
                    val hi = heroIdle[ch]; val hr = heroRun[ch]
                    if (hi != null && hr != null) {
                        mirrorIdle[ch] = Array(hi.size) { tintBmp(hi[it], mMul, mAdd) ?: hi[it] }
                        mirrorRun[ch] = Array(hr.size) { tintBmp(hr[it], mMul, mAdd) ?: hr[it] }
                        mirrorIdleF[ch] = flipped(mirrorIdle[ch]!!)
                        mirrorRunF[ch] = flipped(mirrorRun[ch]!!)
                    }
                }
            }
            // 怪物定义：idleX, y, runX, w, h（下标=Game.M_*，自爆怪无素材留空走矢量兜底）
            val monDef = arrayOf(
                intArrayOf(432, 112, 432, 16, 16), // 史莱姆 swampy
                intArrayOf(368, 32, 432, 16, 16),  // 哥布林 goblin
                intArrayOf(368, 80, 432, 16, 16),  // 骷髅兵 skelet
                intArrayOf(368, 204, 432, 16, 20), // 兽人 orc_warrior
                intArrayOf(16, 320, 144, 32, 32),  // 食人魔 ogre
                intArrayOf(16, 364, 144, 32, 36),  // 魔王 big_demon
                intArrayOf(368, 328, 432, 16, 24), // 冲锋兽 chort
                intArrayOf(368, 172, 432, 16, 20), // 盾卫 masked_orc
                intArrayOf(368, 268, 368, 16, 20)  // 召唤师 necromancer
            )
            for (t in monDef.indices) {
                val d = monDef[t]
                monIdle[t] = animFrames(sheet, d[0], d[1], d[3], d[4], 4)
                monRun[t] = animFrames(sheet, d[2], d[1], d[3], d[4], 4)
                monIdleF[t] = flipped(monIdle[t]!!)
                monRunF[t] = flipped(monRun[t]!!)
                monW[t] = d[3]; monH[t] = d[4]
            }
            // v4.6：团子 = 史莱姆 idle 行（432,112）青蓝染色（mul 压绿提蓝 + add 微提亮）
            run {
                val base = animFrames(sheet, 432, 112, 16, 16, 4)
                val mul = Color.rgb(90, 200, 255); val add = Color.rgb(10, 30, 40)
                petFrames = Array(base.size) { tintBmp(base[it], mul, add) ?: base[it] }
                petFramesF = flipped(petFrames!!)
                // v4.11：团团 = 同行深蓝染色（mul 更压红绿、add 提蓝紫，与团子一眼可分）
                val mulE = UiKit.petBubbleEvo; val addE = Color.rgb(25, 25, 80)
                petEvoFrames = Array(base.size) { tintBmp(base[it], mulE, addE) ?: base[it] }
                petEvoFramesF = flipped(petEvoFrames!!)
                // v4.85：二段分支染色（拾光青绿 / 战泡橙红，与团团深蓝一眼可分）
                for ((br, mulB) in listOf(1 to UiKit.petBubblePick, 2 to UiKit.petBubbleWar)) {
                    petBranchFrames[br] = Array(base.size) { tintBmp(base[it], mulB, addE) ?: base[it] }
                    petBranchFramesF[br] = flipped(petBranchFrames[br]!!)
                }
            }
            // v2.4：治疗祭司——图集未占用行 orc_shaman（idle 368,236 / run 432,236，16×20，
            // ASSET-MAP 里原作召唤师备选、从未启用）：萨满法系人形，与祭司定位相符
            monIdle[Game.M_PRIEST] = animFrames(sheet, 368, 236, 16, 20, 4)
            monRun[Game.M_PRIEST] = animFrames(sheet, 432, 236, 16, 20, 4)
            monIdleF[Game.M_PRIEST] = flipped(monIdle[Game.M_PRIEST]!!)
            monRunF[Game.M_PRIEST] = flipped(monRun[Game.M_PRIEST]!!)
            monW[Game.M_PRIEST] = 16; monH[Game.M_PRIEST] = 20
            // v3.21：盗贼——图集 y=300 红色小鬼行（idle 368,300 / run 432,300，16×20）：
            // 全图唯一未被占用且 idle/run 同一生物的完整行（y=144 行 idle 与 run 是两种
            // 不同生物、不可用）；小鬼的尖耳小个子正合盗贼的快而脆。镜像无固定行——
            // 用玩家角色帧染色（见上方 mirror* 预切），monIdle[12] 保持空、由
            // drawMonsterSprite 对 M_MIRROR 专门分支处理
            monIdle[Game.M_THIEF] = animFrames(sheet, 368, 300, 16, 20, 4)
            monRun[Game.M_THIEF] = animFrames(sheet, 432, 300, 16, 20, 4)
            monIdleF[Game.M_THIEF] = flipped(monIdle[Game.M_THIEF]!!)
            monRunF[Game.M_THIEF] = flipped(monRun[Game.M_THIEF]!!)
            monW[Game.M_THIEF] = 16; monH[Game.M_THIEF] = 20
            // v3.24：深渊守望者——无专属行，复用魔王 big_demon 行（idle 16,364 / run 144,364，
            // 32×36）+ 深青染色（与镜像/炼金术士同机制 LightingColorFilter）：红魔王压成
            // 深渊青绿守望者，与魔王本体一眼可分；矢量兜底在 drawMonsterFigure 有专属分支
            run {
                val aMul = Color.rgb(70, 200, 178); val aAdd = Color.rgb(0, 24, 20)
                val ai = animFrames(sheet, 16, 364, 32, 36, 4)
                val ar = animFrames(sheet, 144, 364, 32, 36, 4)
                monIdle[Game.M_ABYSS] = Array(ai.size) { tintBmp(ai[it], aMul, aAdd) ?: ai[it] }
                monRun[Game.M_ABYSS] = Array(ar.size) { tintBmp(ar[it], aMul, aAdd) ?: ar[it] }
                monIdleF[Game.M_ABYSS] = flipped(monIdle[Game.M_ABYSS]!!)
                monRunF[Game.M_ABYSS] = flipped(monRun[Game.M_ABYSS]!!)
                monW[Game.M_ABYSS] = 32; monH[Game.M_ABYSS] = 36
            }
            // v4.10：狙击怪——无专属行，复用骷髅兵行（idle 368,80 / run 432,80，16×16）
            // + 猩红染色：同为远程射手骨架，红衣与普通骷髅一眼可分（瞄准线另行绘制）
            run {
                val sMul = Color.rgb(255, 110, 90); val sAdd = Color.rgb(40, 0, 0)
                val si = animFrames(sheet, 368, 80, 16, 16, 4)
                val sr = animFrames(sheet, 432, 80, 16, 16, 4)
                monIdle[Game.M_SNIPER] = Array(si.size) { tintBmp(si[it], sMul, sAdd) ?: si[it] }
                monRun[Game.M_SNIPER] = Array(sr.size) { tintBmp(sr[it], sMul, sAdd) ?: sr[it] }
                monIdleF[Game.M_SNIPER] = flipped(monIdle[Game.M_SNIPER]!!)
                monRunF[Game.M_SNIPER] = flipped(monRun[Game.M_SNIPER]!!)
                monW[Game.M_SNIPER] = 16; monH[Game.M_SNIPER] = 16
            }
            // v4.10：潜行怪——复用哥布林行（idle 368,32 / run 432,32，16×16）+ 暗紫
            // 染色；隐身态在 drawMonsterSprite 按 isCloaked 压 alpha 到约 0.15
            run {
                val kMul = Color.rgb(120, 90, 200); val kAdd = Color.rgb(10, 0, 30)
                val ki = animFrames(sheet, 368, 32, 16, 16, 4)
                val kr = animFrames(sheet, 432, 32, 16, 16, 4)
                monIdle[Game.M_STALKER] = Array(ki.size) { tintBmp(ki[it], kMul, kAdd) ?: ki[it] }
                monRun[Game.M_STALKER] = Array(kr.size) { tintBmp(kr[it], kMul, kAdd) ?: kr[it] }
                monIdleF[Game.M_STALKER] = flipped(monIdle[Game.M_STALKER]!!)
                monRunF[Game.M_STALKER] = flipped(monRun[Game.M_STALKER]!!)
                monW[Game.M_STALKER] = 16; monH[Game.M_STALKER] = 16
            }
            val floorXY = arrayOf(
                intArrayOf(16, 64), intArrayOf(32, 64), intArrayOf(48, 64), intArrayOf(16, 80),
                intArrayOf(32, 80), intArrayOf(48, 80), intArrayOf(16, 96), intArrayOf(32, 96))
            for (i in 0..7) floorBmps[i] = cutBmp(sheet, floorXY[i][0], floorXY[i][1], 16, 16)
            wallTopBmp = cutBmp(sheet, 32, 0, 16, 16)
            wallMidBmp = cutBmp(sheet, 32, 16, 16, 16)
            ladderBmp = cutBmp(sheet, 48, 96, 16, 16)
            doorClosedBmp = cutBmp(sheet, 32, 224, 32, 32)
            doorOpenBmp = cutBmp(sheet, 80, 224, 32, 32)
            for (i in 0..2) {
                chestFull[i] = cutBmp(sheet, 240 + i * 16, 224, 16, 16)
                chestEmpty[i] = cutBmp(sheet, 240 + i * 16, 208, 16, 16)
            }
            crateBmp = cutBmp(sheet, 224, 202, 16, 22)
            // v1.7.6：石柱 column_mid / 旗帜 wall_banner_* / 苔藓 wall_goo / 地洞 hole / 骷髅 skull
            pillarBmp = cutBmp(sheet, 80, 96, 16, 16)
            bannerBmps[0] = cutBmp(sheet, 16, 32, 16, 16)
            bannerBmps[1] = cutBmp(sheet, 32, 32, 16, 16)
            bannerBmps[2] = cutBmp(sheet, 16, 48, 16, 16)
            bannerBmps[3] = cutBmp(sheet, 32, 48, 16, 16)
            gooBmp = cutBmp(sheet, 64, 80, 16, 16)
            holeBmp = cutBmp(sheet, 96, 144, 16, 16)
            skullBmp = cutBmp(sheet, 224, 224, 16, 16)
            flaskRedBmp = cutBmp(sheet, 288, 240, 16, 16)
            flaskBlueBigBmp = cutBmp(sheet, 304, 224, 16, 16)
            heartBmp = cutBmp(sheet, 288, 256, 16, 16)
            for (i in 0..3) coinBmps[i] = cutBmp(sheet, 288 + i * 8, 272, 8, 8)
            // v1.8：NPC 帧——铁匠 knight_f（y=68）/ 罗安 elf_f（y=4），16×28；咪噜 imp 16×16
            npcIdle[0] = animFrames(sheet, 128, 68, 16, 28, 4)
            npcIdle[1] = animFrames(sheet, 128, 4, 16, 28, 4)
            // v3.27：岑望——图集 6 行角色已全占用，复用 wizzard_f 行（y=132，刺客本体行）
            // + 深渊青绿染色（与深渊回廊主题同系：压红、提青绿）作守望者变体，与刺客的
            // 深紫染色同机制、异色可辨；头顶名签「岑望」再作区分。
            npcIdle[2] = animFrames(sheet, 128, 132, 16, 28, 4).map { frame ->
                tintBmp(frame, Color.rgb(110, 195, 175), Color.rgb(2, 18, 16)) ?: frame
            }.toTypedArray()
            // v4.63：白芷复用 elf_f 行 + 药草绿染色；陆九章复用 knight_f 行 + 旧书褐染色
            npcIdle[3] = animFrames(sheet, 128, 4, 16, 28, 4).map { frame ->
                tintBmp(frame, Color.rgb(150, 220, 130), Color.rgb(4, 20, 6)) ?: frame
            }.toTypedArray()
            npcIdle[4] = animFrames(sheet, 128, 68, 16, 28, 4).map { frame ->
                tintBmp(frame, Color.rgb(215, 180, 120), Color.rgb(22, 14, 4)) ?: frame
            }.toTypedArray()
            impIdle = animFrames(sheet, 368, 48, 16, 16, 4)
            // v1.13：主题染色副本（地砖 ×8 / 墙面 / 石柱 / 苔藓）
            // v4.21 地图可读性染色（主题染色之后再叠一层，加载时预生成、每帧零开销）：
            // 地面 = 压对比（mul<255 收拢明暗差）+ 提亮（add 抬暗部）——0x72 地砖自带
            // 满幅裂纹/网格缝，旧版与墙同明度同色系、房间边界糊成一片；墙面 = 压暗
            // 略偏冷，与地面拉开明度档；虚空墙 = 重压暗保留砖纹。五主题同一套系数，
            // 只改明度关系、不改各主题色相（熔火仍暖、寒冰仍蓝、虚空仍紫、深渊仍青）。
            // v4.22：去饱和暖灰调色（gradeBmp）——地面暖灰褐、墙面深暖灰、
            // 墙顶面亮一档（高度感靠顶面亮/立面暗，参考 Pixel Dungeon）；
            // 主题染色同步降饱和，主题差异主要靠光色与地毯/贴花点缀。
            for (i in 0..7) floorBmpsT[0][i] = gradeBmp(floorBmps[i], 0.18f, 0.45f, 24f, 21f, 16f) // 复评修: 砖内纹理再压平 // v4.23 三模型规格: 地面压暗压对比
            wallMidT[0] = gradeBmp(wallMidBmp, 0.22f, 0.48f, 7f, 6f, 5f)
            wallTopT[0] = gradeBmp(wallTopBmp, 0.25f, 1.25f, 34f, 30f, 24f)
            wallVoidT[0] = gradeBmp(wallMidBmp, 0.20f, 0.16f, 2f, 2f, 2f)
            pillarT[0] = gradeBmp(pillarBmp, 0.32f, 0.86f, 14f, 10f, 4f); gooT[0] = gooBmp
            val themeMul = intArrayOf(0, Color.rgb(238, 204, 176), Color.rgb(196, 220, 242), Color.rgb(214, 200, 236), Color.rgb(178, 228, 214))
            val themeAdd = intArrayOf(0, Color.rgb(18, 6, 0), Color.rgb(4, 8, 16), Color.rgb(7, 3, 14), Color.rgb(2, 12, 11))
            for (t in 1..4) {
                for (i in 0..7) floorBmpsT[t][i] =
                    gradeBmp(tintBmp(floorBmps[i], themeMul[t], themeAdd[t]), 0.22f, 0.45f, 23f, 20f, 16f)
                val themedWall = tintBmp(wallMidBmp, themeMul[t], themeAdd[t])
                wallMidT[t] = gradeBmp(themedWall, 0.26f, 0.48f, 6f, 5f, 4f)
                wallTopT[t] = gradeBmp(tintBmp(wallTopBmp, themeMul[t], themeAdd[t]), 0.28f, 1.25f, 32f, 28f, 23f)
                wallVoidT[t] = gradeBmp(themedWall, 0.22f, 0.16f, 2f, 2f, 3f)
                pillarT[t] = gradeBmp(tintBmp(pillarBmp, themeMul[t], themeAdd[t]), 0.34f, 0.86f, 12f, 9f, 5f)
                gooT[t] = tintBmp(gooBmp, themeMul[t], themeAdd[t])
            }
            spritesReady = true
        } catch (e: Exception) {
            spritesReady = false
        }
    }

    /** 以 (cx, bottom) 为脚底中心绘制精灵，成功返回 true。 */
    private fun drawBmp(c: Canvas, bmp: Bitmap?, cx: Float, bottom: Float, w: Float, h: Float): Boolean {
        if (bmp == null) return false
        // v4.28：目标矩形吸附整数屏幕像素，精灵边缘不落在半像素上发糊
        val dw = kotlin.math.round(w); val dh = kotlin.math.round(h)
        val left = kotlin.math.round(cx - dw / 2f); val top = kotlin.math.round(bottom - dh)
        dstRect.set(left, top, left + dw, top + dh)
        c.drawBitmap(bmp, null, dstRect, bmpPaint)
        return true
    }

    /** 把精灵等比铺满一格（src 与 dst 均为方形时无拉伸）。 */
    private fun drawBmpTile(c: Canvas, bmp: Bitmap?, left: Float, top: Float, size: Float): Boolean {
        if (bmp == null) return false
        val ds = kotlin.math.round(size)
        val dl = kotlin.math.round(left); val dt = kotlin.math.round(top)
        dstRect.set(dl, dt, dl + ds, dt + ds)
        c.drawBitmap(bmp, null, dstRect, bmpPaint)
        return true
    }

    private fun floorVariant(x: Int, y: Int): Int {
        // v4.22：地面以两种平静砖面为主（大块明暗靠棋盘微差+区域色），
        // 裂纹砖只偶尔出现——旧版 8 变体轮换满屏都是裂纹噪点
        val h = tileHash(x, y, 21) % 100
        return when {
            h < 47 -> 0
            h < 94 -> 1 // v4.23: 裂纹砖占比 12%->6% (三模型规格 12%/格上限内再压)
            else -> 2 + h % 6
        }
    }

    /** v1.7.6：确定性 per-tile 哈希（装饰分布用，不入存档，同一格永远同结果）。 */
    private fun tileHash(x: Int, y: Int, salt: Int): Int {
        var h = x * 374761393 + y * 668265263 + salt * 974634211
        h = (h xor (h ushr 13)) * 1274126177
        return (h xor (h ushr 16)) and 0x7FFFFFFF
    }

    /** v1.7.6：墙面装饰——只挂在「脸朝开放区」的墙（下方一格不是墙）上：旗帜/火把/苔藓按哈希三选一。 */
    private fun drawWallDecor(c: Canvas, x: Int, y: Int, left: Float, top: Float, tile: Float, animT: Float) {
        if (game.tile(x, y + 1) == Game.T_WALL) return
        val h = tileHash(x, y, 7) % 100
        when {
            h < 3 -> { // 旗帜（v4.22 稀疏化：装饰成簇点缀不铺满）（0x72 wall_banner_* 四色）
                val bmp = bannerBmps[tileHash(x, y, 8) % 4]
                if (spritesReady && bmp != null) {
                    dstRect.set(left + tile * 0.10f, top + tile * 0.04f, left + tile * 0.90f, top + tile * 0.92f)
                    c.drawBitmap(bmp, null, dstRect, bmpPaint)
                }
            }
            h < 8 -> { // 火把：矢量火焰（animT 闪烁）+ 光晕 + 木柄
                // v1.13：环境光晕与火焰色随主题（熔火更炽、寒冰冰焰、虚空紫焰）
                val glow = when (curTheme) {
                    1 -> Color.argb(64, 255, 110, 40)
                    2 -> Color.argb(50, 140, 200, 255)
                    3 -> Color.argb(56, 170, 90, 255)
                    4 -> Color.argb(52, 46, 220, 190)   // v3.24：深渊青焰光晕
                    else -> Color.argb(44, 255, 170, 70)
                }
                val flameOuter = when (curTheme) {
                    1 -> Color.rgb(255, 92, 30)
                    2 -> Color.rgb(150, 210, 255)
                    3 -> Color.rgb(190, 120, 255)
                    4 -> Color.rgb(64, 224, 196)   // v3.24：深渊青焰
                    else -> Color.rgb(255, 138, 42)
                }
                val flameInner = when (curTheme) {
                    1 -> Color.rgb(255, 176, 84)
                    2 -> Color.rgb(225, 246, 255)
                    3 -> Color.rgb(232, 205, 255)
                    4 -> Color.rgb(205, 255, 244)   // v3.24：深渊青焰芯
                    else -> Color.rgb(255, 214, 110)
                }
                val cxp = left + tile * 0.5f; val cyp = top + tile * 0.54f
                // v4.22：火把光晕三层柔边（呼吸），光池在地面层另有大范围铺光
                val breathe = if (game.perfTier >= Perf.TIER_SAVER) 1f
                    else 1f + 0.08f * sin(animT * 7f + (x * 3 + y * 11).toFloat())
                p.color = Color.argb(26, Color.red(glow), Color.green(glow), Color.blue(glow))
                c.drawCircle(cxp, cyp - tile * 0.10f, tile * 1.05f * breathe, p)
                p.color = Color.argb(40, Color.red(glow), Color.green(glow), Color.blue(glow))
                c.drawCircle(cxp, cyp - tile * 0.10f, tile * 0.68f * breathe, p)
                p.color = glow
                c.drawCircle(cxp, cyp - tile * 0.10f, tile * 0.40f * breathe, p)
                p.color = Color.rgb(74, 52, 34)
                tmpRect.set(cxp - tile * 0.05f, cyp, cxp + tile * 0.05f, cyp + tile * 0.22f)
                c.drawRect(tmpRect, p)
                val fl = 1f + 0.16f * sin(animT * 11f + (x * 7 + y * 13).toFloat()).toFloat()
                p.color = flameOuter
                c.drawCircle(cxp, cyp - tile * 0.11f * fl, tile * 0.15f * fl, p)
                p.color = flameInner
                c.drawCircle(cxp, cyp - tile * 0.08f * fl, tile * 0.085f * fl, p)
            }
            h < 11 -> { // 苔藓/粘液（0x72 wall_goo）
                val g = gooT[curTheme]   // v1.13：苔藓随主题染色（熔火灰烬/寒冰霜渍/虚空紫苔）
                if (spritesReady && g != null) {
                    dstRect.set(left, top, left + tile, top + tile)
                    c.drawBitmap(g, null, dstRect, bmpPaint)
                }
            }
        }
    }

    /** v1.7.6：地面贴花（纯视觉不进碰撞）：地洞/骷髅/裂纹/碎石/苔藓斑，约两成地板格中一。
     *  v1.13：裂纹槽与苔藓槽按主题换专属贴花——熔火=发光裂纹+余烬斑、寒冰=冰裂纹+霜花、
     *  虚空=裂隙纹+星尘；石砌段保持原样。分布哈希不变（同一格在各段位置一致、只换画法）。 */
    private fun drawFloorDecor(c: Canvas, x: Int, y: Int, left: Float, top: Float, tile: Float, animT: Float) {
        fun crackLines(color: Int, width: Float) {
            p.color = color
            p.strokeWidth = width
            val sx = left + tile * 0.25f; val sy = top + tile * 0.30f
            c.drawLine(sx, sy, sx + tile * 0.22f, sy + tile * 0.16f, p)
            c.drawLine(sx + tile * 0.22f, sy + tile * 0.16f, sx + tile * 0.30f, sy + tile * 0.42f, p)
            c.drawLine(sx + tile * 0.22f, sy + tile * 0.16f, sx + tile * 0.48f, sy + tile * 0.10f, p)
            p.strokeWidth = 1f
        }
        val h = tileHash(x, y, 3) % 100
        // v4.22：贴花只靠墙边/角落成簇，房间中央保持干净（参考 Soul Knight
        // 房间地面大面积留白）；中央只留极少数裂纹/骷髅
        val nearWall = game.tile(x - 1, y) == Game.T_WALL || game.tile(x + 1, y) == Game.T_WALL ||
            game.tile(x, y - 1) == Game.T_WALL || game.tile(x, y + 1) == Game.T_WALL
        if (!nearWall && h >= 3) return // v4.23: 中央贴花再减半
        when {
            h < 3 -> { // v3.8：原「地洞」黑坑贴图（0x72 hole）在深色地面上像危险区/陷阱，
                       // 改淡褐裂纹——浅褐斑打底 + 淡褐裂纹线，只改画法（分布哈希与存档不动）
                p.color = Color.argb(26, 178, 146, 104)
                c.drawOval(left + tile * 0.16f, top + tile * 0.2f, left + tile * 0.84f, top + tile * 0.8f, p)
                crackLines(Color.argb(66, 182, 148, 106), tile * 0.028f)
            }
            h < 5 -> { // 骷髅残骸（0x72 skull）
                val s = skullBmp
                if (spritesReady && s != null) {
                    // v4.21：骷髅贴花压到 65% alpha——旧版满不透明度像个可交互物件
                    bmpPaint.alpha = 165
                    dstRect.set(left + tile * 0.22f, top + tile * 0.22f, left + tile * 0.78f, top + tile * 0.78f)
                    c.drawBitmap(s, null, dstRect, bmpPaint)
                    bmpPaint.alpha = 255
                }
            }
            h < 11 -> { // 裂纹槽：按主题变体
                when (curTheme) {
                    1 -> { // 熔火：发光裂纹（宽光晕 + 亮芯，随 animT 呼吸）
                        val pulse = 0.72f + 0.28f * sin(animT * 2.2f + (x * 5 + y * 9).toFloat())
                        crackLines(Color.argb((48 * pulse).toInt(), 255, 110, 40), tile * 0.080f)
                        crackLines(Color.argb((165 * pulse).toInt(), 255, 176, 84), tile * 0.030f)
                    }
                    2 -> crackLines(Color.argb(84, 196, 232, 255), tile * 0.035f)   // 寒冰：冰裂纹
                    3 -> { // 虚空：裂隙纹（紫光晕 + 亮芯）
                        crackLines(Color.argb(62, 168, 96, 255), tile * 0.070f)
                        crackLines(Color.argb(150, 216, 178, 255), tile * 0.028f)
                    }
                    4 -> { // v3.24 深渊：深渊裂纹（深色宽痕 + 青色亮芯，缓脉冲如水下呼吸）
                        val pulse = 0.7f + 0.3f * sin(animT * 1.6f + (x * 7 + y * 3).toFloat())
                        crackLines(Color.argb(80, 4, 26, 26), tile * 0.075f)
                        crackLines(Color.argb((145 * pulse).toInt(), 64, 224, 196), tile * 0.026f)
                    }
                    else -> crackLines(Color.argb(30, 12, 10, 18), tile * 0.030f)    // 石砌：原裂纹
                }
            }
            h < 16 -> { // 碎石（小石点，全段通用）
                p.color = Color.argb(66, 150, 144, 160)
                c.drawCircle(left + tile * 0.30f, top + tile * 0.62f, tile * 0.050f, p)
                c.drawCircle(left + tile * 0.52f, top + tile * 0.45f, tile * 0.038f, p)
                c.drawCircle(left + tile * 0.68f, top + tile * 0.70f, tile * 0.045f, p)
            }
            h < 20 -> { // 苔藓槽：按主题换专属贴花
                when (curTheme) {
                    1 -> { // 熔火：余烬斑（暗红焦土 + 橙色火星）
                        p.color = Color.argb(52, 120, 44, 26)
                        c.drawCircle(left + tile * 0.38f, top + tile * 0.44f, tile * 0.17f, p)
                        c.drawCircle(left + tile * 0.58f, top + tile * 0.55f, tile * 0.11f, p)
                        p.color = Color.argb(160, 255, 150, 60)
                        c.drawCircle(left + tile * 0.34f, top + tile * 0.40f, tile * 0.030f, p)
                        c.drawCircle(left + tile * 0.50f, top + tile * 0.52f, tile * 0.024f, p)
                        c.drawCircle(left + tile * 0.62f, top + tile * 0.38f, tile * 0.020f, p)
                    }
                    2 -> { // 寒冰：霜花（淡青团 + 白色放射晶线）
                        p.color = Color.argb(42, 168, 208, 240)
                        c.drawCircle(left + tile * 0.45f, top + tile * 0.46f, tile * 0.17f, p)
                        p.color = Color.argb(130, 232, 248, 255)
                        p.strokeWidth = tile * 0.028f
                        val cxp = left + tile * 0.45f; val cyp = top + tile * 0.46f
                        for (k in 0 until 6) {
                            val a = k * 1.047f + 0.4f
                            c.drawLine(cxp, cyp, cxp + cos(a) * tile * 0.15f, cyp + sin(a) * tile * 0.15f, p)
                        }
                        p.strokeWidth = 1f
                    }
                    3 -> { // 虚空：星尘（紫白小点群，animT 闪烁）
                        val tw = 0.6f + 0.4f * sin(animT * 3.1f + (x * 11 + y * 7).toFloat())
                        p.color = Color.argb((130 * tw).toInt(), 226, 205, 255)
                        c.drawCircle(left + tile * 0.30f, top + tile * 0.36f, tile * 0.026f, p)
                        c.drawCircle(left + tile * 0.55f, top + tile * 0.58f, tile * 0.020f, p)
                        p.color = Color.argb((105 * tw).toInt(), 178, 132, 255)
                        c.drawCircle(left + tile * 0.66f, top + tile * 0.30f, tile * 0.032f, p)
                        c.drawCircle(left + tile * 0.42f, top + tile * 0.68f, tile * 0.018f, p)
                        c.drawCircle(left + tile * 0.74f, top + tile * 0.62f, tile * 0.016f, p)
                    }
                    4 -> { // v3.24 深渊：幽光孢子（青绿光点群，animT 缓闪如深海浮游）
                        val tw = 0.55f + 0.45f * sin(animT * 2.4f + (x * 13 + y * 5).toFloat())
                        p.color = Color.argb((140 * tw).toInt(), 110, 255, 220)
                        c.drawCircle(left + tile * 0.32f, top + tile * 0.42f, tile * 0.030f, p)
                        c.drawCircle(left + tile * 0.58f, top + tile * 0.60f, tile * 0.022f, p)
                        p.color = Color.argb((98 * tw).toInt(), 46, 196, 182)
                        c.drawCircle(left + tile * 0.66f, top + tile * 0.34f, tile * 0.036f, p)
                        c.drawCircle(left + tile * 0.44f, top + tile * 0.70f, tile * 0.018f, p)
                        c.drawCircle(left + tile * 0.76f, top + tile * 0.56f, tile * 0.015f, p)
                    }
                    else -> { // 石砌：苔藓斑（暗绿团）
                        p.color = Color.argb(40, 70, 130, 70)
                        c.drawCircle(left + tile * 0.35f, top + tile * 0.40f, tile * 0.16f, p)
                        c.drawCircle(left + tile * 0.55f, top + tile * 0.52f, tile * 0.11f, p)
                    }
                }
            }
        }
    }

    /**
     * v4.22 墙体高度感（参考 Pixel Dungeon / Soul Knight）：
     * - 深处虚空：近黑平涂，房间浮在黑暗里，不再满屏黑砖重复；
     * - 南墙（上方开放）：整格是墙顶面（亮），底边压暗线 + 一道克制的
     *   主题色饰线（Soul Knight 房间下沿的彩色收边，降饱和版）；
     * - 北墙（下方开放）：立面砖（暗）+ 顶部亮压顶条 + 压顶下投影线；
     * - 侧墙：立面压暗一档 + 朝房间一侧的受光边。
     */
    private fun drawWallTile(c: Canvas, x: Int, y: Int, left: Float, top: Float,
                             tile: Float, nearOpen: Boolean) {
        if (!nearOpen) {
            p.color = voidColor()
            c.drawRect(left, top, left + tile, top + tile, p)
            return
        }
        fun openAt(dx: Int, dy: Int): Boolean {
            val t = game.tile(x + dx, y + dy)
            return t != Game.T_WALL && t != Game.T_FAKE_WALL
        }
        val openBelow = openAt(0, 1)
        val openAbove = openAt(0, -1)
        if (openAbove && !openBelow) {
            // 南墙顶面
            if (!spritesReady || !drawBmpTile(c, wallTopT[curTheme], left, top, tile)) {
                p.color = wallFallbackB[curTheme]
                c.drawRect(left, top, left + tile, top + tile, p)
            }
            p.color = Color.argb(24, 255, 246, 226)
            c.drawRect(left, top, left + tile, top + tile * 0.30f, p)
            // 饰线（主题光色降 alpha）+ 底边暗线
            p.color = themeLightColor(110)
            c.drawRect(left, top + tile * 0.90f, left + tile, top + tile * 0.945f, p)
            p.color = Color.argb(150, 0, 0, 0)
            c.drawRect(left, top + tile * 0.945f, left + tile, top + tile, p)
            return
        }
        // 立面（北墙/侧墙）
        if (!spritesReady || !drawBmpTile(c, wallMidT[curTheme], left, top, tile)) {
            p.color = wallFallbackA[curTheme]
            c.drawRect(left, top, left + tile, top + tile, p)
        }
        if (!openBelow) {
            // 侧墙再压暗一档，与北墙立面分层
            p.color = Color.argb(72, 0, 0, 0)
            c.drawRect(left, top, left + tile, top + tile, p)
        }
        // 压顶条：顶部亮带（墙顶面露出的窄边）+ 其下投影线
        if (spritesReady && wallTopT[curTheme] != null) {
            dstRect.set(left, top, left + tile, top + tile * 0.20f)
            c.drawBitmap(wallTopT[curTheme]!!, null, dstRect, bmpPaint)
        } else {
            p.color = wallFallbackB[curTheme]
            c.drawRect(left, top, left + tile, top + tile * 0.20f, p)
        }
        p.color = Color.argb(120, 0, 0, 0)
        c.drawRect(left, top + tile * 0.20f, left + tile, top + tile * 0.25f, p)
        if (openBelow) {
            // 墙根受光沿（暖、克制）
            p.color = Color.argb(64, 255, 226, 182)
            c.drawRect(left, top + tile * 0.96f, left + tile, top + tile, p)
        }
        // 侧向受光边
        if (openAt(-1, 0)) {
            p.color = Color.argb(52, 255, 240, 214)
            c.drawRect(left, top, left + tile * 0.05f, top + tile, p)
        }
        if (openAt(1, 0)) {
            p.color = Color.argb(52, 255, 240, 214)
            c.drawRect(left + tile * 0.95f, top, left + tile, top + tile, p)
        }
    }

    /**
     * v4.21：墙根投影——地板格上方是墙时，格顶压两段渐暗带（墙体投在地面上的影），
     * 房间上边界一眼可辨；纯绘制、按格现算邻居，不入存档。省电档只画一段。
     */
    private fun drawWallBaseShadow(c: Canvas, x: Int, y: Int, left: Float, top: Float, tile: Float) {
        if (game.tile(x, y - 1) != Game.T_WALL && game.tile(x, y - 1) != Game.T_FAKE_WALL) return
        p.color = Color.argb(96, 0, 0, 0)
        c.drawRect(left, top, left + tile, top + tile * 0.14f, p)
        if (game.perfTier < Perf.TIER_SAVER) {
            p.color = Color.argb(44, 0, 0, 0)
            c.drawRect(left, top + tile * 0.14f, left + tile, top + tile * 0.30f, p)
        }
    }

    /**
     * v4.21：世界名签统一画法——深色胶囊底衬 + 彩色字（NPC/商人/事件/挑战/精英词缀
     * 共用）。旧版彩字直压地砖，亮色贴花上发飘；底衬后任何地面上都可读。
     * baselineY 为文字基线；字号由调用方先设 textPaint.textSize。
     */
    private fun drawNameTag(c: Canvas, text: String, cx: Float, baselineY: Float, tile: Float, color: Int) {
        // v4.25：名签直角石板底 + 程序像素字（去圆角胶囊/圆体字，与按键石板同语言）
        val size = textPaint.textSize
        val tw = PixelText.measure(text, size)
        val padX = tile * 0.08f
        val h = size * 1.28f
        p.color = UiKit.slatePlate
        tmpRect.set(cx - tw / 2 - padX, baselineY - h * 0.80f, cx + tw / 2 + padX, baselineY + h * 0.32f)
        c.drawRect(tmpRect, p)
        p.color = Color.argb(150, 122, 140, 160) // 冷钢边
        p.style = Paint.Style.STROKE
        p.strokeWidth = maxOf(1f, tile * 0.02f)
        c.drawRect(tmpRect, p)
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
        PixelText.draw(c, text, cx, baselineY, size, UiKit.desat(color, 0.18f))
    }

    private fun drawPlayerSprite(c: Canvas, cx: Float, groundY: Float, tile: Float, animT: Float, blink: Boolean): Boolean {
        val ch = game.character
        val moving = hypot(game.joyX, game.joyY) > 0.05f || game.rollT > 0f // v1.8.1：与重缩放后的输入曲线对齐，低速移动即播奔跑帧
        val flip = cos(game.faceAngle) < 0f
        val bmp: Bitmap? = when {
            game.invulnT > 0.3f && game.rollT <= 0f -> if (flip) heroHitF[ch] else heroHit[ch]
            moving -> { val f = if (flip) heroRunF[ch] else heroRun[ch]; f?.get((animT * 8f).toInt() % 4) }
            else -> { val f = if (flip) heroIdleF[ch] else heroIdle[ch]; f?.get((animT * 5f).toInt() % 4) }
        } ?: return false
        // v4.72：皮肤主色脚下光环（纯渲染、低透明度椭圆环，不遮判定物；原色不画）
        val skinNow = game.skinSelByChar.getOrElse(ch) { 0 }
        val accent = Game.skinAccentOf(ch, skinNow)
        if (accent != 0 && ControlSettings.skinAura) { // v4.73：光环开关（设置，默认开）
            p.color = accent; p.alpha = 70; p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.055f
            ovalRect.set(cx - tile * 0.58f, groundY + tile * 0.30f, cx + tile * 0.58f, groundY + tile * 0.56f)
            c.drawOval(ovalRect, p)
            p.style = Paint.Style.FILL; p.alpha = 255; p.strokeWidth = 1f
        }
        p.color = Color.argb(150, 0, 0, 0)   // v4.23 投影alpha约0.55/宽110%角色
        ovalRect.set(cx - tile * 0.62f, groundY + tile * 0.32f, cx + tile * 0.62f, groundY + tile * 0.54f)
        c.drawOval(ovalRect, p)
        val w = tile * 1.25f // v4.28 像素密度：5/4 理性倍率（旧 1.28 任意倍率粒度不匀）
        val h = w * 28f / 16f
        bmpPaint.alpha = if (blink) 110 else 255
        // v4.7：皮肤染色——绘制时叠 LightingColorFilter（不预切帧组）；原色不设滤镜。
        // 镜像怪走独立 mirror 帧恒银青，不读皮肤（drawMonsterSprite 不经此处）。
        val skin = game.skinSelByChar.getOrElse(ch) { 0 }
        // v4.23 深色描边: 四向偏移剪影 (LightingColorFilter乘0加深色) 再画本体
        bmpPaint.colorFilter = heroOutlineFilter // 复评修: 主角暖色轮廓光, 唯一亮描边体
        bmpPaint.alpha = 190
        val ow = tile * 0.035f
        drawBmp(c, bmp, cx - ow, groundY + tile * 0.46f, w, h)
        drawBmp(c, bmp, cx + ow, groundY + tile * 0.46f, w, h)
        drawBmp(c, bmp, cx, groundY + tile * 0.46f - ow, w, h)
        drawBmp(c, bmp, cx, groundY + tile * 0.46f + ow, w, h)
        bmpPaint.colorFilter = null
        bmpPaint.alpha = if (blink) 110 else 255
        if (skin in 1..Game.SKIN_PER_CHAR) bmpPaint.colorFilter = skinFilter(ch, skin)
        val ok = drawBmp(c, bmp, cx, groundY + tile * 0.46f, w, h)
        bmpPaint.colorFilter = null
        bmpPaint.alpha = 255
        return ok
    }

    private fun drawMonsterSprite(c: Canvas, m: Game.Monster, cx: Float, cy: Float, tile: Float, animT: Float): Boolean {
        val t = m.type
        if (t == Game.M_BOMBER) return false // 无素材：矢量自爆怪兜底
        // v3.21：镜像用玩家当前角色的染色帧（16×28），其余怪走 monIdle/monRun 表
        val isMirror = t == Game.M_MIRROR
        val ch = game.character.coerceIn(0, 4)
        val idle = (if (isMirror) mirrorIdle[ch] else monIdle[t]) ?: return false
        val run = (if (isMirror) mirrorRun[ch] else monRun[t]) ?: return false
        val flip = cos(m.faceAngle) < 0f
        val distP = hypot(m.fx - game.fx, m.fy - game.fy)
        val useRun = m.freezeT <= 0f && distP < 8f && m.mode != 3
        val frames = (if (flip) {
            if (useRun) (if (isMirror) mirrorRunF[ch] else monRunF[t]) else (if (isMirror) mirrorIdleF[ch] else monIdleF[t])
        } else {
            if (useRun) run else idle
        }) ?: return false
        val bmp = frames[((animT * 7f).toInt() + m.id) % 4]
        val r = tile * m.radius
        // v4.10：潜行怪隐身态——影子与本体一并压到约 0.15 alpha（微光轮廓）
        val cloaked = game.isCloaked(m)
        p.color = Color.argb(if (cloaked) 14 else 150, 0, 0, 0)   // v4.23 怪投影加深
        ovalRect.set(cx - r * 0.95f, cy + r * 0.72f, cx + r * 0.95f, cy + r * 1.02f)
        c.drawOval(ovalRect, p)
        // v4.28 像素密度：宽度走理性倍率（普通怪与地面同粒度，见 Game.spriteDrawW）
        val w = Game.spriteDrawW(tile, if (isMirror) 16 else monW[t], m.isBoss, m.elite, m.sizeMul)
        val frameW = if (isMirror) 16 else monW[t]
        val frameH = if (isMirror) 28 else monH[t]
        val h = w * frameH.toFloat() / frameW.toFloat()
        if (cloaked) bmpPaint.alpha = 40
        if (!cloaked) { // v4.27 怪 1px 浅描边 #F4E9C8（暗罩下轮廓可辨，5 模型共识）；
            // 精英/Boss 金描边高亮；省电档只画左右 2 向（剪影绘制减半）
            val elite = m.elite || m.isBoss
            bmpPaint.colorFilter = if (elite) eliteOutlineFilter else monOutlineFilter
            bmpPaint.alpha = if (elite) 225 else 150
            val ow = maxOf(1f, tile * 0.028f)
            drawBmp(c, bmp, cx - ow, cy + r * 1.02f, w, h)
            drawBmp(c, bmp, cx + ow, cy + r * 1.02f, w, h)
            if (game.perfTier < Perf.TIER_SAVER) {
                drawBmp(c, bmp, cx, cy + r * 1.02f - ow, w, h)
                drawBmp(c, bmp, cx, cy + r * 1.02f + ow, w, h)
            }
            bmpPaint.colorFilter = null
            bmpPaint.alpha = 255
        }
        val drawn = drawBmp(c, bmp, cx, cy + r * 1.02f, w, h)
        bmpPaint.alpha = 255
        return drawn
    }

    var onFrame: (() -> Unit)? = null

    // ---------- v1.7.3 相机平滑状态（View 内保存，帧率无关 lerp 跟随） ----------
    private var camInit = false
    private var camFloorSeen = -1
    private var smoothCamX = 0f
    private var smoothCamY = 0f
    private var lastCamNanos = 0L

    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var lastFrame = 0L
    private var accumulator = 0f
    private var lastIdleDrawNanos = 0L  // v4.34 暂停场景 4Hz 保底重绘计时
    // v4.12：性能自适应——真实帧时喂 Governor（自动档），手动档直接定档；
    // 有效档位写回 game.perfTier，表现层上限随之收紧（见 Perf，不碰 RNG）
    private val perfGovernor = Perf.Governor()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (lastFrame != 0L) {
                val rawDt = (frameTimeNanos - lastFrame) / 1e9f
                // v4.27：刷新率喂 Governor 归一门槛（15Hz 云机不再误降省电；取不到按 60）
                display?.refreshRate?.let { if (it > 0f) perfGovernor.refreshRateHz = it }
                game.perfTier = if (ControlSettings.perfMode == 0)
                    perfGovernor.onFrame(rawDt * 1000f)
                else ControlSettings.perfMode - 1
                var dt = rawDt
                if (dt > 0.25f) dt = 0.25f
                accumulator += dt
                val step = 1f / 60f
                var n = 0
                while (accumulator >= step && n < 5) {
                    game.update(step)
                    accumulator -= step
                    n++
                }
                if (n == 5) accumulator = 0f
            }
            lastFrame = frameTimeNanos
            // v4.34 省电：暂停/结算/弹窗背后场景静止，不再每 vsync 全屏重绘
            // （云机实测暂停面板下仍 15fps 全帧绘制）；降到 4Hz 保底刷新，
            // 大地图模态保留全帧（呼吸/图钉脉动）。恢复游玩下一帧立即全速。
            val idleScene = (game.paused || game.state != Game.STATE_PLAYING) && !bigMapOpen
            if (!idleScene || frameTimeNanos - lastIdleDrawNanos >= 250_000_000L) {
                lastIdleDrawNanos = frameTimeNanos
                invalidate()
                onFrame?.invoke()
            }
            choreographer.postFrameCallback(this)
        }
    }

    fun startLoop() {
        if (running) return
        running = true
        lastFrame = 0L
        accumulator = 0f
        choreographer.postFrameCallback(frameCallback)
    }

    fun stopLoop() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startLoop()
        // v4.27：常用 Fx 图集预热（命中/暴击/消散/治疗/开箱），首触发不卡 decode
        post { fxPlayer.prewarm(intArrayOf(FxSpecs.FX_HIT, FxSpecs.FX_CRIT, FxSpecs.FX_POOF,
            FxSpecs.FX_HEAL, FxSpecs.FX_CHEST)) }
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    /** v4.24：虚空远景——微弱大砖格(视差0.35)+确定性雾点, 填充房间外黑区。
     *  省电档只画砖格不画雾点。纯背景, 世界绘制在其上。 */
    private fun drawVoidBackdrop(canvas: Canvas, tile: Float) {
        val cell = tile * 1.6f
        val ox = -(smoothCamX * 0.35f % cell); val oy = -(smoothCamY * 0.35f % cell)
        p.style = Paint.Style.STROKE
        p.strokeWidth = maxOf(1f, tile * 0.02f)
        p.color = Color.argb(26, 150, 160, 180)
        var x = ox - cell
        while (x < width + cell) { canvas.drawLine(x, 0f, x, height.toFloat(), p); x += cell }
        var y = oy - cell
        while (y < height + cell) { canvas.drawLine(0f, y, width.toFloat(), y, p); y += cell }
        p.style = Paint.Style.FILL; p.strokeWidth = 1f
        // v4.34 省电落差收敛：雾点半密度保留（旧版全关，虚空区明显更秃）
        val saverFog = game.perfTier >= Perf.TIER_SAVER
        // 雾点: 世界坐标哈希定点, 随相机全速移动(贴地雾), alpha极低
        val step = tile * 0.9f
        val x0 = (smoothCamX / step).toInt() - 1; val y0 = (smoothCamY / step).toInt() - 1
        val nx = (width / step).toInt() + 3; val ny = (height / step).toInt() + 3
        for (j in 0 until ny) for (i in 0 until nx) {
            val wx = x0 + i; val wy = y0 + j
            var h = (wx * 374761393 + wy * 668265263)
            h = (h xor (h shr 13)) * 1274126177
            if ((h and if (saverFog) 15 else 7) != 0) continue
            val fx = wx * step - smoothCamX + ((h shr 8) and 31) / 31f * step * 0.7f
            val fy = wy * step - smoothCamY + ((h shr 16) and 31) / 31f * step * 0.7f
            p.color = Color.argb(20, 170, 180, 200)
            val s = tile * 0.10f
            canvas.drawRect(fx, fy, fx + s * 2.2f, fy + s * 0.55f, p)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        ControlSettings.ensureLoaded(context)   // v3.20：减震等开关读点（loaded 后零开销）
        curTheme = game.currentTheme()   // v1.13：主题只按层号现算；v4.0：远征恒深渊回廊（Game.currentTheme 收口）
        canvas.drawColor(voidColor())   // v4.22：清屏与虚空同色，房间浮在黑暗里
        // v1.7.3：视野拉近（旧版横向 19 格），人物约为旧版 1.6–1.8 倍；
        // 宽屏短视图时由高度约束，竖长真机上由宽度约束
        // v4.28 像素密度统一：tile 吸附 16 整数倍，16px 源图整数倍放大、每源像素等宽
        // v4.31 相机跟随：横向 10.4→9.2 格（云机 tile 64→80），纵向可见行数
        // 随之收窄，镜头纵向才有真跟随行程（旧口径可见约20行/世界27行，
        // 纵向钳死≈房间固定镜头，玩家沉进底部按键区）。只动渲染缩放。
        val tile = Game.pixelSnapTile(minOf(width.toFloat() / 9.2f, height.toFloat() / 13.5f))
        drawVoidBackdrop(canvas, tile)  // v4.24 虚空雾+远景砖影, 不再纯黑大块
        val animT = System.nanoTime() / 1e9f
        val worldW = tile * Game.W
        val worldH = tile * Game.H
        // v4.31 相机跟随（CameraLogic 纯逻辑）：锚点 50%×42% 中部偏上避开
        // 底部摇杆/技能键，有限过卷钳制不露大片虚空，死区+lerp 平滑不抖。
        // 朝向前视 0.3 格（旧 0.5 格把人推离锚点更远）。
        val lookX = game.fx + cos(game.faceAngle).toFloat() * CameraLogic.LOOKAHEAD_TILES
        val lookY = game.fy + sin(game.faceAngle).toFloat() * CameraLogic.LOOKAHEAD_TILES
        val camTarget = CameraLogic.target(lookX, lookY, tile,
            width.toFloat(), height.toFloat(), worldW, worldH)
        val targetX = camTarget[0]; val targetY = camTarget[1]
        // 平滑跟随：死区内不动、超出部分指数衰减追赶；首帧/换层/大跳
        // （新局·读档·传送）立即吸附，不滑行穿墙
        val nowNanos = System.nanoTime()
        val camDt = if (lastCamNanos == 0L) 0f
            else ((nowNanos - lastCamNanos) / 1e9f).coerceIn(0f, 0.1f)
        lastCamNanos = nowNanos
        if (!camInit || game.floor != camFloorSeen ||
            CameraLogic.shouldSnap(smoothCamX, smoothCamY, targetX, targetY, tile)) {
            smoothCamX = targetX; smoothCamY = targetY
            camInit = true; camFloorSeen = game.floor
        } else if (camDt > 0f) {
            smoothCamX = CameraLogic.stepAxis(smoothCamX, targetX, tile, camDt)
            smoothCamY = CameraLogic.stepAxis(smoothCamY, targetY, tile, camDt)
        }
        val camX = smoothCamX
        val camY = smoothCamY

        canvas.save()
        if (game.shake > 0.01f) {
            // v3.20：减震设置（ControlSettings.reduceShake）把震幅压到 35%；
            // v4.12：性能档位再乘 Perf.shakeMul（省电档震幅更弱，纯渲染侧）
            val mag = game.shake * tile * 0.22f *
                (if (ControlSettings.reduceShake) 0.35f else 1f) * Perf.shakeMul(game.perfTier)
            canvas.translate((shakeRnd.nextFloat() - 0.5f) * 2 * mag, (shakeRnd.nextFloat() - 0.5f) * 2 * mag)
        }
        canvas.translate(-camX, -camY)

        fun px(wx: Float) = wx * tile
        fun py(wy: Float) = wy * tile

        // 可见瓦片范围
        val vx0 = (camX / tile).toInt().coerceIn(0, Game.W - 1)
        val vy0 = (camY / tile).toInt().coerceIn(0, Game.H - 1)
        val vx1 = ((camX + width) / tile).toInt().coerceIn(0, Game.W - 1)
        val vy1 = ((camY + height) / tile).toInt().coerceIn(0, Game.H - 1)
        // v4.27 性能：实体视口剔除（世界格坐标+边距）；怪边距 9 格防预警线误剔
        fun inView(wx: Float, wy: Float, margin: Float): Boolean =
            wx >= vx0 - margin && wx <= vx1 + 1 + margin && wy >= vy0 - margin && wy <= vy1 + 1 + margin

        // 地面/墙/门/机关
        for (y in vy0..vy1) for (x in vx0..vx1) {
            val left = px(x.toFloat()); val top = py(y.toFloat())
            when (game.tile(x, y)) {
                Game.T_WALL -> {
                    // 0x72 的 wall_top_* 只有底部 4px 砖沿（压顶条，不能单独铺）；
                    // 贴近开放区的墙面一律用满幅 wall_mid，深处虚空墙保持暗色当"黑暗"。
                    var nearOpen = false
                    for (dy in -1..1) for (dx in -1..1) {
                        if (game.tile(x + dx, y + dy) != Game.T_WALL) nearOpen = true
                    }
                    drawWallTile(canvas, x, y, left, top, tile, nearOpen)   // v4.22 高度感墙体
                    // v1.7.6：墙面装饰（旗帜/火把/苔藓），只挂在朝向开放区的墙面上
                    if (nearOpen) drawWallDecor(canvas, x, y, left, top, tile, animT)
                }
                Game.T_FAKE_WALL -> {
                    // v2.6：伪装墙——与普通墙同贴图同装饰（伪装到位），仅多几道细微裂纹；
                    // 玩家贴近约 1 格内时裂纹轻微闪烁（给探索者的弱提示），远处不暴露
                    var nearOpen = false
                    for (dy in -1..1) for (dx in -1..1) {
                        if (game.tile(x + dx, y + dy) != Game.T_WALL) nearOpen = true
                    }
                    drawWallTile(canvas, x, y, left, top, tile, nearOpen)   // v4.22 高度感墙体
                    if (nearOpen) drawWallDecor(canvas, x, y, left, top, tile, animT)
                    val pd = hypot(game.fx - (x + 0.5f), game.fy - (y + 0.5f))
                    val crackA = if (pd <= 1.7f)
                        (120f + 80f * sin(animT * 5f + (x * 13 + y * 7).toFloat())).toInt().coerceIn(40, 200)
                    else 78
                    p.color = Color.argb(crackA, 12, 10, 18)
                    p.strokeWidth = maxOf(1f, tile * 0.035f)
                    p.style = Paint.Style.STROKE
                    val v = floorVariant(x, y)
                    val x1 = left + tile * (0.24f + v * 0.05f); val y1 = top + tile * 0.12f
                    canvas.drawLine(x1, y1, x1 + tile * 0.10f, y1 + tile * 0.30f, p)
                    canvas.drawLine(x1 + tile * 0.10f, y1 + tile * 0.30f, x1 + tile * 0.02f, y1 + tile * 0.55f, p)
                    canvas.drawLine(x1 + tile * 0.10f, y1 + tile * 0.30f, x1 + tile * 0.24f, y1 + tile * 0.48f, p)
                    p.style = Paint.Style.FILL
                    p.strokeWidth = 1f
                }
                Game.T_PILLAR -> {
                    // v1.7.6：石柱障碍——先铺地板再立柱（0x72 column_mid），碰撞走 Game.solidAt
                    if (!spritesReady || !drawBmpTile(canvas, floorBmpsT[curTheme][floorVariant(x, y)], left, top, tile)) {
                        p.color = floorFallbackB[curTheme]
                        canvas.drawRect(left, top, left + tile, top + tile, p)
                    }
                    drawWallBaseShadow(canvas, x, y, left, top, tile)
                    p.color = Color.argb(90, 0, 0, 0)
                    ovalRect.set(left + tile * 0.10f, top + tile * 0.78f, left + tile * 0.90f, top + tile * 0.97f)
                    canvas.drawOval(ovalRect, p)
                    if (!spritesReady || !drawBmpTile(canvas, pillarT[curTheme], left + tile * 0.04f, top - tile * 0.06f, tile * 0.92f)) {
                        p.color = Color.rgb(105, 100, 118)
                        tmpRect.set(left + tile * 0.14f, top + tile * 0.06f, left + tile * 0.86f, top + tile * 0.94f)
                        canvas.drawRoundRect(tmpRect, tile * 0.08f, tile * 0.08f, p)
                        p.color = Color.rgb(140, 134, 152)
                        canvas.drawRect(left + tile * 0.14f, top + tile * 0.06f, left + tile * 0.86f, top + tile * 0.2f, p)
                    }
                }
                Game.T_DOOR -> {
                    if (!spritesReady || !drawBmpTile(canvas, floorBmpsT[curTheme][floorVariant(x, y)], left, top, tile)) {
                        p.color = if ((x + y) % 2 == 0) floorFallbackA[curTheme] else floorFallbackB[curTheme]
                        canvas.drawRect(left, top, left + tile, top + tile, p)
                    }
                    drawWallBaseShadow(canvas, x, y, left, top, tile)
                    // v1.7.6：门槛地面压一层暖色调，与房间地面区分（本地图无走廊，门洞即通道）
                    // v4.21：暖色加深 + 门洞整格描边（开门金框/锁门红框），通道一眼可辨
                    p.color = Color.argb(56, 150, 98, 52)
                    canvas.drawRect(left, top, left + tile, top + tile, p)
                    // v4.22：门洞暖光溢出（光从门缝洒到门槛地面）
                    p.color = themeLightColor(34)
                    canvas.drawCircle(left + tile / 2, top + tile / 2, tile * 0.72f, p)
                    p.color = themeLightColor(30)
                    canvas.drawCircle(left + tile / 2, top + tile / 2, tile * 0.44f, p)
                    val door = game.doorAt(x, y)
                    val locked = door != null && game.doorLocked(door)
                    val doorBmp = if (locked) doorClosedBmp else doorOpenBmp
                    if (!spritesReady || !drawBmpTile(canvas, doorBmp, left, top, tile)) {
                        p.color = if (locked) Color.rgb(150, 52, 44) else Color.rgb(146, 104, 54)
                        tmpRect.set(left + tile * 0.1f, top + tile * 0.1f, left + tile * 0.9f, top + tile * 0.9f)
                        canvas.drawRoundRect(tmpRect, tile * 0.12f, tile * 0.12f, p)
                    }
                    p.color = if (locked) Color.argb(150, 168, 64, 54) else Color.argb(150, 196, 164, 104) // v4.36 锁门红框降饱和防与血条误读
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = tile * 0.03f // v4.36
                    tmpRect.set(left + tile * 0.03f, top + tile * 0.03f,
                        left + tile * 0.97f, top + tile * 0.97f)
                    canvas.drawRoundRect(tmpRect, tile * 0.08f, tile * 0.08f, p)
                    p.style = Paint.Style.FILL
                    p.strokeWidth = 1f
                    if (locked) {
                        textPaint.color = Color.WHITE
                        textPaint.textSize = tile * 0.5f
                        canvas.drawText("🔒", px(x + 0.5f), py(y + 0.5f) + tile * 0.18f, textPaint)
                    }
                }
                Game.T_SPIKES -> {
                    if (!spritesReady || !drawBmpTile(canvas, floorBmpsT[curTheme][floorVariant(x, y)], left, top, tile)) {
                        p.color = floorFallbackB[curTheme]
                        canvas.drawRect(left, top, left + tile, top + tile, p)
                    }
                    // v4.21：尖刺加深色底板整格标危险区，刺体提亮+红尖（旧版灰点融进地砖）
                    drawWallBaseShadow(canvas, x, y, left, top, tile)
                    p.color = Color.argb(112, 42, 38, 40)
                    tmpRect.set(left + tile * 0.05f, top + tile * 0.05f,
                        left + tile * 0.95f, top + tile * 0.95f)
                    canvas.drawRoundRect(tmpRect, tile * 0.08f, tile * 0.08f, p)
                    p.color = Color.argb(130, 188, 96, 76)
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = tile * 0.035f
                    canvas.drawRoundRect(tmpRect, tile * 0.08f, tile * 0.08f, p)
                    p.style = Paint.Style.FILL
                    p.strokeWidth = 1f
                    for (i in 0..2) for (j in 0..2) {
                        val cxp = left + tile * (0.22f + i * 0.28f)
                        val cyp = top + tile * (0.22f + j * 0.28f)
                        p.color = Color.rgb(196, 198, 204)
                        canvas.drawCircle(cxp, cyp, tile * 0.075f, p)
                        p.color = Color.rgb(196, 92, 76)
                        canvas.drawCircle(cxp, cyp - tile * 0.03f, tile * 0.032f, p)
                    }
                }
                Game.T_POISON -> {
                    if (!spritesReady || !drawBmpTile(canvas, floorBmpsT[curTheme][floorVariant(x, y)], left, top, tile)) {
                        p.color = floorFallbackB[curTheme]
                        canvas.drawRect(left, top, left + tile, top + tile, p)
                    }
                    // v4.21：毒池深绿底+亮绿描边整圈，危险边界明确（旧版半透绿团边界发虚）
                    drawWallBaseShadow(canvas, x, y, left, top, tile)
                    p.color = Color.argb(190, 42, 84, 50)
                    canvas.drawCircle(left + tile / 2, top + tile / 2, tile * 0.44f, p)
                    p.color = Color.argb(150, 78, 128, 80)
                    canvas.drawCircle(left + tile / 2, top + tile / 2, tile * 0.36f, p)
                    p.color = Color.argb(150, 150, 196, 142)
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = tile * 0.04f
                    canvas.drawCircle(left + tile / 2, top + tile / 2, tile * 0.44f, p)
                    p.style = Paint.Style.FILL
                    p.strokeWidth = 1f
                    p.color = Color.argb(150, 186, 220, 180)
                    canvas.drawCircle(left + tile * 0.36f, top + tile * 0.40f, tile * 0.07f, p)
                    canvas.drawCircle(left + tile * 0.62f, top + tile * 0.60f, tile * 0.055f, p)
                    canvas.drawCircle(left + tile * 0.55f, top + tile * 0.32f, tile * 0.04f, p)
                }
                Game.T_TERRAIN -> {
                    // v4.68：主题地貌格——五主题形状+颜色双区分（色觉可辨，不只靠色）
                    if (!spritesReady || !drawBmpTile(canvas, floorBmpsT[curTheme][floorVariant(x, y)], left, top, tile)) {
                        p.color = floorFallbackB[curTheme]
                        canvas.drawRect(left, top, left + tile, top + tile, p)
                    }
                    drawWallBaseShadow(canvas, x, y, left, top, tile)
                    val cxp = left + tile / 2; val cyp = top + tile / 2
                    when (curTheme) {
                        0 -> {   // 碎石带：灰褐碎石块
                            p.color = Color.argb(150, 120, 104, 84)
                            tmpRect.set(left + tile * 0.08f, top + tile * 0.08f, left + tile * 0.92f, top + tile * 0.92f)
                            canvas.drawRoundRect(tmpRect, tile * 0.1f, tile * 0.1f, p)
                            p.color = Color.rgb(168, 150, 124)
                            canvas.drawCircle(left + tile * 0.32f, top + tile * 0.38f, tile * 0.13f, p)
                            canvas.drawCircle(left + tile * 0.64f, top + tile * 0.62f, tile * 0.16f, p)
                            p.color = Color.rgb(96, 84, 66)
                            canvas.drawCircle(left + tile * 0.58f, top + tile * 0.3f, tile * 0.09f, p)
                        }
                        1 -> {   // 熔岩：橙红整格+亮黄泡
                            p.color = Color.argb(215, 196, 72, 28)
                            tmpRect.set(left + tile * 0.04f, top + tile * 0.04f, left + tile * 0.96f, top + tile * 0.96f)
                            canvas.drawRoundRect(tmpRect, tile * 0.12f, tile * 0.12f, p)
                            p.color = Color.argb(200, 255, 150, 50)
                            canvas.drawCircle(left + tile * 0.34f, top + tile * 0.4f, tile * 0.15f, p)
                            canvas.drawCircle(left + tile * 0.66f, top + tile * 0.64f, tile * 0.12f, p)
                            p.color = Color.rgb(255, 214, 110)
                            canvas.drawCircle(left + tile * 0.55f, top + tile * 0.32f, tile * 0.07f, p)
                            p.color = Color.argb(170, 255, 190, 90)
                            p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.04f
                            tmpRect.set(left + tile * 0.04f, top + tile * 0.04f, left + tile * 0.96f, top + tile * 0.96f)
                            canvas.drawRoundRect(tmpRect, tile * 0.12f, tile * 0.12f, p)
                            p.style = Paint.Style.FILL; p.strokeWidth = 1f
                        }
                        2 -> {   // 冰面： pale 蓝整格+白裂纹线
                            p.color = Color.argb(185, 150, 205, 235)
                            tmpRect.set(left + tile * 0.04f, top + tile * 0.04f, left + tile * 0.96f, top + tile * 0.96f)
                            canvas.drawRoundRect(tmpRect, tile * 0.1f, tile * 0.1f, p)
                            p.color = Color.argb(220, 240, 250, 255)
                            p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.035f
                            canvas.drawLine(left + tile * 0.2f, top + tile * 0.75f, cxp, cyp, p)
                            canvas.drawLine(cxp, cyp, left + tile * 0.82f, top + tile * 0.3f, p)
                            canvas.drawLine(cxp, cyp, left + tile * 0.7f, top + tile * 0.8f, p)
                            p.style = Paint.Style.FILL; p.strokeWidth = 1f
                        }
                        3 -> {   // 虚空裂隙：深紫菱形+亮紫芯
                            p.color = Color.argb(200, 62, 34, 96)
                            drawPath.reset()
                            drawPath.moveTo(cxp, top + tile * 0.06f); drawPath.lineTo(left + tile * 0.94f, cyp)
                            drawPath.lineTo(cxp, top + tile * 0.94f); drawPath.lineTo(left + tile * 0.06f, cyp)
                            drawPath.close(); canvas.drawPath(drawPath, p)
                            p.color = Color.rgb(196, 140, 255)
                            canvas.drawCircle(cxp, cyp, tile * 0.13f, p)
                            p.color = Color.argb(180, 150, 100, 220)
                            p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.035f
                            drawPath.reset()
                            drawPath.moveTo(cxp, top + tile * 0.06f); drawPath.lineTo(left + tile * 0.94f, cyp)
                            drawPath.lineTo(cxp, top + tile * 0.94f); drawPath.lineTo(left + tile * 0.06f, cyp)
                            drawPath.close(); canvas.drawPath(drawPath, p)
                            p.style = Paint.Style.FILL; p.strokeWidth = 1f
                        }
                        else -> {   // 幽光苔：深青底+荧光绿点簇
                            p.color = Color.argb(175, 26, 66, 58)
                            canvas.drawCircle(cxp, cyp, tile * 0.44f, p)
                            p.color = Color.rgb(110, 255, 190)
                            canvas.drawCircle(left + tile * 0.34f, top + tile * 0.4f, tile * 0.08f, p)
                            canvas.drawCircle(left + tile * 0.62f, top + tile * 0.58f, tile * 0.1f, p)
                            canvas.drawCircle(left + tile * 0.52f, top + tile * 0.3f, tile * 0.06f, p)
                            p.color = Color.argb(150, 70, 200, 150)
                            p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.035f
                            canvas.drawCircle(cxp, cyp, tile * 0.44f, p)
                            p.style = Paint.Style.FILL; p.strokeWidth = 1f
                        }
                    }
                }
                else -> {
                    if (!spritesReady || !drawBmpTile(canvas, floorBmpsT[curTheme][floorVariant(x, y)], left, top, tile)) {
                        p.color = if ((x + y) % 2 == 0) floorFallbackA[curTheme] else floorFallbackB[curTheme]
                        canvas.drawRect(left, top, left + tile, top + tile, p)
                    }
                    // v4.22：棋盘微差 + 2×2 区域色块——大块明暗变化代替逐格噪点
                    //（参考 Archero/Soul Knight 地面：变化在「块」不在「格」）
                    p.color = if ((x + y) % 2 == 0) Color.argb(7, 255, 244, 222)
                              else Color.argb(7, 6, 4, 10)
                    canvas.drawRect(left, top, left + tile, top + tile, p)
                    val regionH = tileHash(x / 2, y / 2, 31) % 100
                    if (regionH < 30) {
                        p.color = Color.argb(9, 255, 214, 160)
                        canvas.drawRect(left, top, left + tile, top + tile, p)
                    } else if (regionH > 78) {
                        p.color = Color.argb(10, 20, 18, 34)
                        canvas.drawRect(left, top, left + tile, top + tile, p)
                    }
                    drawWallBaseShadow(canvas, x, y, left, top, tile)
                    // v1.7.6：地面贴花（地洞/骷髅/裂纹/碎石/苔藓，确定性哈希，不入存档）
                    // v4.21：贴花 alpha 全面下调约四成，地面降噪（分布不变）
                    drawFloorDecor(canvas, x, y, left, top, tile, animT)
                }
            }
        }

        // v4.22：特殊房地毯——整房一块低饱和深色毯面 + 双线边框区分房型
        //（参考 Pixel Dungeon 王座房红毯：房型靠整块色面，不靠图标堆叠）
        for (r in game.rooms) {
            val carpet = when (r.type) {
                Game.RT_SHOP -> Color.rgb(36, 88, 84)
                Game.RT_TREASURE -> Color.rgb(104, 42, 50)
                Game.RT_ELITE -> Color.rgb(70, 54, 96)
                Game.RT_EXIT -> Color.rgb(98, 38, 36)
                Game.RT_EVENT -> Color.rgb(82, 50, 86)
                Game.RT_NPC -> Color.rgb(78, 86, 50)
                Game.RT_CHALLENGE -> Color.rgb(110, 60, 40)
                else -> 0
            }
            if (carpet == 0) continue
            val cl = px(r.x0 + 0.72f); val ct = py(r.y0 + 0.72f)
            val cr = px(r.x0 + Game.CW - 0.72f); val cb = py(r.y0 + Game.CH - 0.72f)
            if (cr < camX || cl > camX + width || cb < camY || ct > camY + height) continue
            p.color = Color.argb(102, Color.red(carpet), Color.green(carpet), Color.blue(carpet)) // v4.23 alpha 0.40
            tmpRect.set(cl, ct, cr, cb)
            canvas.drawRoundRect(tmpRect, tile * 0.16f, tile * 0.16f, p)
            p.color = Color.argb(150, Color.red(carpet) + 60, Color.green(carpet) + 52, Color.blue(carpet) + 44)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.045f
            canvas.drawRoundRect(tmpRect, tile * 0.16f, tile * 0.16f, p)
            p.color = Color.argb(36, 255, 238, 206)
            p.strokeWidth = tile * 0.025f
            tmpRect.set(cl + tile * 0.20f, ct + tile * 0.20f, cr - tile * 0.20f, cb - tile * 0.20f)
            canvas.drawRoundRect(tmpRect, tile * 0.12f, tile * 0.12f, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }

        // v4.22 光照层（第一杠杆，参考 Pixel Dungeon 明暗层次）：
        // 火把光池铺在地面上 + 主角暖色光池；暗角在实体之后（见 canvas.restore 前后）
        // v4.27：火把坐标换层预计算（torchCells），每帧只遍历火把并做视口剔除；
        // 省电档三圆并一圆。分布口径与 drawWallDecor 火把一致（tileHash 3..7）。
        for (tc in torchCells()) {
            val x = tc[0]; val y = tc[1]
            if (x < vx0 - 3 || x > vx1 + 3 || y < vy0 - 3 || y > vy1 + 3) continue
            val saverT = game.perfTier >= Perf.TIER_SAVER
            val breathe = if (saverT) 1f
                else 1f + 0.08f * sin(animT * 10f + (x * 3 + y * 11).toFloat())
            val tcx = px(x + 0.5f); val tcy = py(y + 1.15f)
            // v4.23 三模型规格: 火把半径2.6格/中心alpha0.45, v4.22的20-30被批等于没做
            if (saverT) {
                // v4.34：省电火把一圆→两圆（外晕+芯），与流畅三圆的落差收敛
                p.color = themeLightColor(48)
                canvas.drawCircle(tcx, tcy, tile * 2.2f, p)
                p.color = themeLightColor(96)
                canvas.drawCircle(tcx, tcy, tile * 1.2f, p)
            } else {
                p.color = themeLightColor(56)
                canvas.drawCircle(tcx, tcy, tile * 2.6f * breathe, p)
                p.color = themeLightColor(80)
                canvas.drawCircle(tcx, tcy, tile * 1.7f * breathe, p)
                p.color = themeLightColor(112)
                canvas.drawCircle(tcx, tcy, tile * 1.0f * breathe, p)
            }
        }
        run {
            val hx = px(game.fx); val hy = py(game.fy)
            val saver = game.perfTier >= Perf.TIER_SAVER
            // v4.23 三模型规格: 光池半径约25%屏宽/中心alpha0.45/50%处0.20；
            // v4.27 共识：半径 3.2→3.68 格（+15%）+ 0.8 处羽化档，暗部敌人更可辨
            val poolR = tile * 3.68f
            // v4.34：省电光池中心 alpha 77→96，向流畅 115 收敛
            fogPaint.shader = cachedRadialGradient(
                100 + curTheme * 2 + if (saver) 1 else 0, hx, hy, poolR,
                { intArrayOf(themeLightColor(if (saver) 104 else 115), // v4.36 省电光池再收敛
                    themeLightColor(51), themeLightColor(18), Color.TRANSPARENT) },
                poolStops)
            canvas.drawRect(hx - poolR, hy - poolR, hx + poolR, hy + poolR, fogPaint)
            fogPaint.shader = null
        }

        // 楼梯（0x72 floor_ladder，激活时金框高亮）
        if (game.stairsX >= 0) {
            val exitRoom = game.rooms.firstOrNull { it.type == Game.RT_EXIT }
            val active = exitRoom?.cleared == true
            if (active) {   // v4.21：激活楼梯金色辉光底（省电档静态），出口格一眼锁定
                val glowA = if (game.perfTier >= Perf.TIER_SAVER) 70
                    else (70 + 40 * sin(animT * 4f)).toInt().coerceIn(30, 110)
                p.color = Color.argb(glowA, 245, 197, 66)
                canvas.drawCircle(px(game.stairsX + 0.5f), py(game.stairsY + 0.5f), tile * 0.62f, p)
            }
            if (spritesReady && drawBmpTile(canvas, ladderBmp, px(game.stairsX.toFloat()), py(game.stairsY.toFloat()), tile)) {
                p.color = if (active) Color.rgb(255, 214, 84) else Color.argb(205, 176, 160, 128)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * (if (active) 0.07f else 0.05f)
                tmpRect.set(px(game.stairsX.toFloat()) + tile * 0.04f, py(game.stairsY.toFloat()) + tile * 0.04f,
                    px(game.stairsX + 1f) - tile * 0.04f, py(game.stairsY + 1f) - tile * 0.04f)
                canvas.drawRoundRect(tmpRect, tile * 0.1f, tile * 0.1f, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            } else {
                p.color = if (active) Color.rgb(224, 165, 38) else Color.rgb(110, 96, 70)
                tmpRect.set(px(game.stairsX.toFloat()) + tile * 0.08f, py(game.stairsY.toFloat()) + tile * 0.08f,
                    px(game.stairsX + 1f) - tile * 0.08f, py(game.stairsY + 1f) - tile * 0.08f)
                canvas.drawRoundRect(tmpRect, tile * 0.15f, tile * 0.15f, p)
                textPaint.textSize = tile * 0.62f
                textPaint.color = Color.rgb(30, 24, 10)
                canvas.drawText("⬇", px(game.stairsX + 0.5f), py(game.stairsY + 0.5f) + tile * 0.22f, textPaint)
            }
        }

        // v2.4：试炼门（与普通楼梯明确区分：深红门体 + 金边 + 「试」字 + 头顶「试炼」标，
        // 复用商人世界标记的画法；出口房清完后金边转亮，与楼梯的激活口径一致）
        if (game.trialStairsX >= 0) {
            val exitRoom = game.rooms.firstOrNull { it.type == Game.RT_EXIT }
            val active = exitRoom?.cleared == true
            val txp = px(game.trialStairsX + 0.5f); val typ = py(game.trialStairsY + 0.5f)
            p.color = if (active) Color.rgb(165, 30, 38) else Color.rgb(96, 34, 38)
            tmpRect.set(px(game.trialStairsX.toFloat()) + tile * 0.08f, py(game.trialStairsY.toFloat()) + tile * 0.08f,
                px(game.trialStairsX + 1f) - tile * 0.08f, py(game.trialStairsY + 1f) - tile * 0.08f)
            canvas.drawRoundRect(tmpRect, tile * 0.15f, tile * 0.15f, p)
            p.color = if (active) Color.rgb(245, 197, 66) else Color.argb(150, 150, 120, 70)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.05f
            tmpRect.set(px(game.trialStairsX.toFloat()) + tile * 0.04f, py(game.trialStairsY.toFloat()) + tile * 0.04f,
                px(game.trialStairsX + 1f) - tile * 0.04f, py(game.trialStairsY + 1f) - tile * 0.04f)
            canvas.drawRoundRect(tmpRect, tile * 0.1f, tile * 0.1f, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            textPaint.color = Color.WHITE
            textPaint.textSize = tile * 0.5f
            textPaint.isFakeBoldText = true
            canvas.drawText("试", txp, typ + tile * 0.18f, textPaint)
            textPaint.isFakeBoldText = false
            textPaint.textSize = tile * 0.3f
            drawNameTag(canvas, "试炼", txp, typ - tile * 0.55f, tile, Color.rgb(255, 140, 128))
        }

        // 木桶（素材缺口：以 0x72 crate 木箱代，16×22）
        for (b in game.barrels) {
            if (!b.alive || !inView(b.x + 0.5f, b.y + 0.5f, 1f)) continue
            p.color = Color.argb(60, 0, 0, 0)
            canvas.drawCircle(px(b.x + 0.5f), py(b.y + 0.55f), tile * 0.3f, p)
            // v4.45：爆裂桶红圈+爆字（与 Game 同哈希判定，进房即读得出）
            if (EnvLogic.isBlastBarrel(b.x, b.y, game.floor)) {
                p.color = Color.argb(200, 255, 90, 60); p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.05f
                canvas.drawCircle(px(b.x + 0.5f), py(b.y + 0.55f), tile * 0.42f, p)
                p.style = Paint.Style.FILL
                textPaint.color = Color.rgb(255, 120, 80); textPaint.textSize = tile * 0.3f
                textPaint.isFakeBoldText = true
                canvas.drawText("爆", px(b.x + 0.5f), py(b.y + 0.05f), textPaint)
                textPaint.isFakeBoldText = false
            }
            val crateW = tile * 0.66f
            if (!spritesReady || !drawBmp(canvas, crateBmp, px(b.x + 0.5f), py(b.y + 0.86f), crateW, crateW * 22f / 16f)) {
                p.color = Color.rgb(160, 116, 66)
                canvas.drawCircle(px(b.x + 0.5f), py(b.y + 0.5f), tile * 0.3f, p)
                p.color = Color.rgb(120, 84, 44)
                canvas.drawCircle(px(b.x + 0.5f), py(b.y + 0.5f), tile * 0.2f, p)
            }
        }

        // 宝箱（0x72 chest 动画帧：未开=满箱第 1 帧，已开=空箱末帧）
        for (c in game.chests) {
            if (!inView(c.x + 0.5f, c.y + 0.5f, 1.2f)) continue
            val cxp = px(c.x + 0.5f); val cyp = py(c.y + 0.5f)
            val chestBmp = if (c.opened) chestEmpty[2] else chestFull[0]
            if (!spritesReady || !drawBmp(canvas, chestBmp, cxp, cyp + tile * 0.34f, tile * 0.86f, tile * 0.86f)) {
                p.color = if (c.opened) Color.rgb(90, 84, 96) else Color.rgb(146, 104, 40)
                tmpRect.set(cxp - tile * 0.36f, cyp - tile * 0.28f, cxp + tile * 0.36f, cyp + tile * 0.3f)
                canvas.drawRoundRect(tmpRect, tile * 0.08f, tile * 0.08f, p)
                p.color = if (c.opened) Color.rgb(120, 114, 128) else Color.rgb(245, 197, 66)
                canvas.drawRect(cxp - tile * 0.36f, cyp - tile * 0.05f, cxp + tile * 0.36f, cyp + tile * 0.03f, p)
            }
            if (!c.opened) {
                // v4.21：未开宝箱脚下金环 + 字形深色底衬圆，与地面贴花彻底分开
                p.color = Color.argb(140, 216, 178, 96)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.045f
                ovalRect.set(cxp - tile * 0.44f, cyp + tile * 0.16f, cxp + tile * 0.44f, cyp + tile * 0.44f)
                canvas.drawOval(ovalRect, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
                p.color = Color.argb(150, 16, 14, 18)
                canvas.drawCircle(cxp, cyp - tile * 0.52f, tile * 0.21f, p)
                textPaint.color = Color.WHITE
                textPaint.textSize = tile * 0.4f
                val glyph = when (c.kind) { Game.C_WEAPON -> "⚔"; Game.C_GOLD -> "🪙"; else -> "✚" }
                canvas.drawText(glyph, cxp, cyp - tile * 0.38f, textPaint)
            }
        }

        // 商人
        if (game.hasMerchant) {
            val mxp = px(game.merchantX + 0.5f); val myp = py(game.merchantY + 0.5f)
            p.color = Color.rgb(92, 70, 110)
            canvas.drawCircle(mxp, myp, tile * 0.4f, p)
            p.color = Color.argb(160, 216, 178, 96)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.035f
            canvas.drawCircle(mxp, myp, tile * 0.4f, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            textPaint.color = Color.WHITE
            textPaint.textSize = tile * 0.5f
            textPaint.isFakeBoldText = true
            canvas.drawText("商", mxp, myp + tile * 0.18f, textPaint)
            textPaint.isFakeBoldText = false
            textPaint.textSize = tile * 0.3f
            drawNameTag(canvas, "商店", mxp, myp - tile * 0.55f, tile, Color.rgb(245, 197, 66))
        }

        // v4.9：黑市商人「影商·无面」——深紫斗篷圆 + 无面白面具 + 名签（与商店商人区分）
        if (game.hasBlackMarket) {
            val bxp = px(game.blackX + 0.5f); val byp = py(game.blackY + 0.5f)
            p.color = Color.argb(80, 0, 0, 0)
            ovalRect.set(bxp - tile * 0.36f, byp + tile * 0.26f, bxp + tile * 0.36f, byp + tile * 0.46f)
            canvas.drawOval(ovalRect, p)
            p.color = Color.rgb(46, 32, 72)
            canvas.drawCircle(bxp, byp, tile * 0.42f, p)
            p.color = Color.rgb(232, 228, 240)
            canvas.drawCircle(bxp, byp - tile * 0.08f, tile * 0.20f, p)
            p.color = Color.rgb(24, 18, 40)
            canvas.drawCircle(bxp - tile * 0.07f, byp - tile * 0.10f, tile * 0.035f, p)
            canvas.drawCircle(bxp + tile * 0.07f, byp - tile * 0.10f, tile * 0.035f, p)
            textPaint.textSize = tile * 0.3f
            drawNameTag(canvas, "影商·无面", bxp, byp - tile * 0.58f, tile, Color.rgb(206, 178, 255))
        }

        // v1.8：NPC（铁匠 / 罗安）——图集帧 idle 动画 + 头顶名字；加载失败回退色圆+字
        if (game.npcKind >= 0) {
            val nxp = px(game.npcX + 0.5f); val nyp = py(game.npcY + 0.5f)
            val frames = npcIdle[game.npcKind]
            val bmp = frames?.get((animT * 5f).toInt() % 4)
            var drawnNpc = false
            if (spritesReady && bmp != null) {
                p.color = Color.argb(70, 0, 0, 0)
                ovalRect.set(nxp - tile * 0.34f, nyp + tile * 0.28f, nxp + tile * 0.34f, nyp + tile * 0.48f)
                canvas.drawOval(ovalRect, p)
                val wNpc = tile * 1.02f
                drawnNpc = drawBmp(canvas, bmp, nxp, nyp + tile * 0.46f, wNpc, wNpc * 28f / 16f)
            }
            if (!drawnNpc) {
                p.color = when (game.npcKind) {
                    Game.NPC_SMITH -> Color.rgb(200, 120, 60)
                    Game.NPC_WATCHER -> Color.rgb(64, 160, 145)   // v3.27：岑望深渊青绿
                    Game.NPC_HERBALIST -> Color.rgb(110, 190, 90)  // v4.63：白芷药草绿
                    Game.NPC_STORYTELLER -> Color.rgb(190, 150, 90) // v4.63：陆九章旧书褐
                    else -> Color.rgb(90, 160, 90)
                }
                canvas.drawCircle(nxp, nyp, tile * 0.4f, p)
                textPaint.color = Color.WHITE
                textPaint.textSize = tile * 0.5f
                textPaint.isFakeBoldText = true
                canvas.drawText(when (game.npcKind) {
                    Game.NPC_SMITH -> "匠"
                    Game.NPC_WATCHER -> "望"
                    Game.NPC_HERBALIST -> "芷"
                    Game.NPC_STORYTELLER -> "说"
                    else -> "安"
                }, nxp, nyp + tile * 0.18f, textPaint)
                textPaint.isFakeBoldText = false
            }
            textPaint.textSize = tile * 0.3f
            drawNameTag(canvas, when (game.npcKind) {
                Game.NPC_SMITH -> "铁匠"
                Game.NPC_WATCHER -> "岑望"
                Game.NPC_HERBALIST -> "白芷"
                Game.NPC_STORYTELLER -> "陆九章"
                else -> "罗安"
            }, nxp, nyp - tile * 0.62f, tile, Color.rgb(245, 197, 66))
        }

        // v4.79：大地图原野物件（营地帐篷篝火 / 地窟洞口 / 三地标 / 采集点）
        // ——全程序绘制 + 名牌；已采集/已探访换灰败外观。仅原野（地窟层不画）。
        if (game.isWorld() && !game.worldInCave) {
            val lay = game.worldLayout
            if (lay != null) {
                fun wobj(c: Int, glyph: String, body: Int, name: String, nameColor: Int, dim: Boolean) {
                    val ox = px(c % Game.W + 0.5f); val oy = py(c / Game.W + 0.5f)
                    p.color = Color.argb(70, 0, 0, 0)
                    ovalRect.set(ox - tile * 0.36f, oy + tile * 0.26f, ox + tile * 0.36f, oy + tile * 0.46f)
                    canvas.drawOval(ovalRect, p)
                    p.color = if (dim) Color.rgb(88, 86, 84) else body
                    canvas.drawCircle(ox, oy, tile * 0.4f, p)
                    textPaint.color = Color.WHITE
                    textPaint.textSize = tile * 0.5f
                    textPaint.isFakeBoldText = true
                    canvas.drawText(glyph, ox, oy + tile * 0.18f, textPaint)
                    textPaint.isFakeBoldText = false
                    textPaint.textSize = tile * 0.3f
                    drawNameTag(canvas, name, ox, oy - tile * 0.62f, tile, nameColor)
                }
                wobj(lay.camp, "营", Color.rgb(196, 120, 52),
                    if (game.worldRegion == 1) "霜烬营地" else "原野营地",
                    Color.rgb(245, 197, 66), game.worldCampRested)
                wobj(lay.cave, "窟", Color.rgb(52, 44, 66), "地窟入口", Color.rgb(206, 178, 255), false)
                val lmGlyph = if (game.worldRegion == 1) arrayOf("碑", "烬", "台") else arrayOf("碑", "树", "塔")
                for (i in lay.landmarks.indices) {
                    val seen = game.worldLandmarkMask and (1 shl i) != 0
                    wobj(lay.landmarks[i], lmGlyph[i],
                        if (game.worldRegion == 1) Color.rgb(120, 150, 190) else Color.rgb(90, 140, 110),
                        WorldLogic.landmarkName(game.worldRegion, i), Color.rgb(160, 230, 180), seen)
                }
                val gGlyph = arrayOf("草", "矿", "皮", "精")
                val gColor = intArrayOf(Color.rgb(90, 170, 80), Color.rgb(150, 140, 130),
                    Color.rgb(180, 130, 80), Color.rgb(170, 110, 230))
                for (i in lay.gathers.indices) {
                    if (game.worldGatherMask and (1 shl i) != 0) continue
                    val k = WorldLogic.gatherKind(i, game.worldRegion)
                    wobj(lay.gathers[i], gGlyph[k], gColor[k],
                        WorldLogic.GATHER_NAMES[k], Color.rgb(200, 240, 200), false)
                }
                // v4.82：界门与野外事件点（已结算事件不画）
                if (lay.gate >= 0) {
                    val locked = game.worldRegion == 0 && game.floor < WorldLogic.REGION2_UNLOCK_TIER
                    wobj(lay.gate, "门", Color.rgb(110, 90, 160),
                        if (game.worldRegion == 1) "界门·回原野"
                        else if (locked) "界门（区域等级3解锁）" else "界门·霜烬荒原",
                        Color.rgb(210, 190, 255), locked)
                }
                val evGlyph = arrayOf("商", "遗", "兽")
                val evColor = intArrayOf(Color.rgb(200, 150, 60), Color.rgb(140, 130, 110), Color.rgb(190, 80, 60))
                for (i in lay.events.indices) {
                    if (game.worldEventMask and (1 shl i) != 0) continue
                    val k = lay.eventKinds.getOrElse(i) { 0 }
                    wobj(lay.events[i], evGlyph[k], evColor[k],
                        WorldLogic.EVENT_NAMES[k], Color.rgb(255, 220, 160), false)
                }
            }
        }

        // v3.0：事件房物件（祭坛 / 泉水 / 赌徒）——全程序绘制（石坛+坛火 / 水洼 / 人物圆），
        // 已使用换灰败外观（熄火 / 干涸）；赌徒离场（eventUsed）后不再绘制
        if (game.eventKind >= 0 && !(game.eventKind == Game.EVK_GAMBLER && game.eventUsed)) {
            val exp = px(game.eventX + 0.5f); val eyp = py(game.eventY + 0.5f)
            val used = game.eventUsed
            // 地面阴影
            p.color = Color.argb(70, 0, 0, 0)
            ovalRect.set(exp - tile * 0.36f, eyp + tile * 0.26f, exp + tile * 0.36f, eyp + tile * 0.46f)
            canvas.drawOval(ovalRect, p)
            when (game.eventKind) {
                Game.EVK_ALTAR -> {
                    // 石坛：底座 + 坛面 + 坛心火（未用时火焰随 animT 跳动，已用只剩灰）
                    p.color = if (used) Color.rgb(90, 86, 92) else Color.rgb(120, 116, 128)
                    tmpRect.set(exp - tile * 0.38f, eyp + tile * 0.05f, exp + tile * 0.38f, eyp + tile * 0.34f)
                    canvas.drawRoundRect(tmpRect, tile * 0.06f, tile * 0.06f, p)
                    p.color = if (used) Color.rgb(70, 66, 72) else Color.rgb(96, 92, 104)
                    tmpRect.set(exp - tile * 0.46f, eyp - tile * 0.10f, exp + tile * 0.46f, eyp + tile * 0.06f)
                    canvas.drawRoundRect(tmpRect, tile * 0.06f, tile * 0.06f, p)
                    if (used) {
                        p.color = Color.rgb(60, 58, 62)
                        canvas.drawCircle(exp, eyp - tile * 0.12f, tile * 0.10f, p)
                    } else {
                        val fl = 0.16f + 0.035f * sin(animT * 9f + game.eventX)
                        p.color = Color.rgb(255, 140, 50)
                        canvas.drawCircle(exp, eyp - tile * 0.16f, tile * fl, p)
                        p.color = Color.rgb(255, 205, 90)
                        canvas.drawCircle(exp, eyp - tile * 0.16f, tile * fl * 0.55f, p)
                    }
                }
                Game.EVK_SPRING -> {
                    // 泉水：石圈 + 水洼（未用时水面高光浮动，已用只剩深色湿痕）
                    p.color = Color.rgb(110, 108, 116)
                    ovalRect.set(exp - tile * 0.44f, eyp - tile * 0.10f, exp + tile * 0.44f, eyp + tile * 0.36f)
                    canvas.drawOval(ovalRect, p)
                    p.color = if (used) Color.rgb(74, 66, 58) else Color.rgb(52, 130, 200)
                    ovalRect.set(exp - tile * 0.36f, eyp - tile * 0.04f, exp + tile * 0.36f, eyp + tile * 0.29f)
                    canvas.drawOval(ovalRect, p)
                    if (!used) {
                        p.color = Color.argb(170, 190, 225, 255)
                        val hx = exp + tile * 0.12f * sin(animT * 2.2f)
                        ovalRect.set(hx - tile * 0.13f, eyp + tile * 0.05f, hx + tile * 0.13f, eyp + tile * 0.13f)
                        canvas.drawOval(ovalRect, p)
                    }
                }
                Game.EVK_WELL -> {
                    // v3.6：许愿井：石圈井栏 + 井口（未用时井水里浮着金币微光，已用井口干暗）
                    p.color = if (used) Color.rgb(88, 84, 90) else Color.rgb(118, 114, 124)
                    ovalRect.set(exp - tile * 0.44f, eyp - tile * 0.16f, exp + tile * 0.44f, eyp + tile * 0.34f)
                    canvas.drawOval(ovalRect, p)
                    p.color = if (used) Color.rgb(52, 50, 54) else Color.rgb(24, 34, 52)
                    ovalRect.set(exp - tile * 0.33f, eyp - tile * 0.08f, exp + tile * 0.33f, eyp + tile * 0.26f)
                    canvas.drawOval(ovalRect, p)
                    if (!used) {
                        p.color = Color.argb(140, 216, 178, 96)
                        val gx1 = exp + tile * 0.10f * sin(animT * 1.7f + game.eventY)
                        canvas.drawCircle(gx1, eyp + tile * 0.08f, tile * 0.045f, p)
                        val gx2 = exp - tile * 0.12f * sin(animT * 1.3f)
                        canvas.drawCircle(gx2, eyp + tile * 0.15f, tile * 0.035f, p)
                    }
                }
                Game.EVK_PACT -> {
                    // v3.6：血之契约：石碑 + 碑面血红契约卷（未用红痕微光呼吸，已用碑面转灰、红痕变暗）
                    p.color = if (used) Color.rgb(86, 82, 88) else Color.rgb(104, 98, 110)
                    tmpRect.set(exp - tile * 0.26f, eyp - tile * 0.44f, exp + tile * 0.26f, eyp + tile * 0.32f)
                    canvas.drawRoundRect(tmpRect, tile * 0.10f, tile * 0.10f, p)
                    p.color = if (used) Color.rgb(96, 60, 62) else Color.rgb(178, 40, 52)
                    tmpRect.set(exp - tile * 0.13f, eyp - tile * 0.30f, exp + tile * 0.13f, eyp + tile * 0.10f)
                    canvas.drawRoundRect(tmpRect, tile * 0.04f, tile * 0.04f, p)
                    if (!used) {
                        p.color = Color.argb(180, 255, 90, 90)
                        val fl2 = 0.05f + 0.015f * sin(animT * 5f + game.eventX)
                        canvas.drawCircle(exp, eyp - tile * 0.10f, tile * fl2, p)
                    }
                }
                Game.EVK_CURSE -> {
                    // v3.16：诅咒祭坛：黑石坛 + 坛心焰——未接受是紫焰，已接受（used）转血红
                    // 常燃不熄（与其余事件「用后灰败」相反：诅咒生效中就该烧着）
                    p.color = Color.rgb(40, 36, 48)
                    tmpRect.set(exp - tile * 0.38f, eyp + tile * 0.05f, exp + tile * 0.38f, eyp + tile * 0.34f)
                    canvas.drawRoundRect(tmpRect, tile * 0.06f, tile * 0.06f, p)
                    p.color = Color.rgb(24, 22, 30)
                    tmpRect.set(exp - tile * 0.46f, eyp - tile * 0.10f, exp + tile * 0.46f, eyp + tile * 0.06f)
                    canvas.drawRoundRect(tmpRect, tile * 0.06f, tile * 0.06f, p)
                    val fl = 0.16f + 0.035f * sin(animT * 9f + game.eventX)
                    if (used) {
                        p.color = Color.rgb(198, 30, 42)
                        canvas.drawCircle(exp, eyp - tile * 0.16f, tile * fl, p)
                        p.color = Color.rgb(255, 112, 82)
                        canvas.drawCircle(exp, eyp - tile * 0.16f, tile * fl * 0.55f, p)
                    } else {
                        p.color = Color.rgb(150, 62, 222)
                        canvas.drawCircle(exp, eyp - tile * 0.16f, tile * fl, p)
                        p.color = Color.rgb(214, 148, 255)
                        canvas.drawCircle(exp, eyp - tile * 0.16f, tile * fl * 0.55f, p)
                    }
                }
                Game.EVK_REMNANT -> {
                    // v3.29：守望者残影：半透明人形——头 + 垂落的袍身随 animT 微微浮动；
                    // 已使用（残影消散）只剩一层贴地的青灰雾痕
                    if (used) {
                        p.color = Color.argb(60, 140, 170, 180)
                        ovalRect.set(exp - tile * 0.34f, eyp + tile * 0.16f, exp + tile * 0.34f, eyp + tile * 0.36f)
                        canvas.drawOval(ovalRect, p)
                    } else {
                        val bob = tile * 0.03f * sin(animT * 2.4f + game.eventX)
                        p.color = Color.argb(120, 127, 227, 255)
                        tmpRect.set(exp - tile * 0.24f, eyp - tile * 0.06f + bob, exp + tile * 0.24f, eyp + tile * 0.38f)
                        canvas.drawRoundRect(tmpRect, tile * 0.12f, tile * 0.12f, p)
                        p.color = Color.argb(170, 190, 240, 255)
                        canvas.drawCircle(exp, eyp - tile * 0.24f + bob, tile * 0.17f, p)
                        p.color = Color.argb(220, 20, 40, 60)
                        canvas.drawCircle(exp - tile * 0.06f, eyp - tile * 0.26f + bob, tile * 0.028f, p)
                        canvas.drawCircle(exp + tile * 0.06f, eyp - tile * 0.26f + bob, tile * 0.028f, p)
                        p.color = Color.argb(90, 127, 227, 255)
                        ovalRect.set(exp - tile * 0.36f, eyp + tile * 0.28f, exp + tile * 0.36f, eyp + tile * 0.44f)
                        canvas.drawOval(ovalRect, p)
                    }
                }
                Game.EVK_FOUNDRY -> {
                    // v3.29：残火熔炉：矮铁炉 + 炉口残火（火随 animT 跳动）；已使用炉火熄成冷灰
                    p.color = if (used) Color.rgb(70, 66, 70) else Color.rgb(58, 54, 60)
                    tmpRect.set(exp - tile * 0.40f, eyp - tile * 0.08f, exp + tile * 0.40f, eyp + tile * 0.36f)
                    canvas.drawRoundRect(tmpRect, tile * 0.10f, tile * 0.10f, p)
                    p.color = if (used) Color.rgb(52, 50, 54) else Color.rgb(38, 36, 42)
                    tmpRect.set(exp - tile * 0.12f, eyp - tile * 0.30f, exp + tile * 0.12f, eyp - tile * 0.08f)
                    canvas.drawRoundRect(tmpRect, tile * 0.04f, tile * 0.04f, p)
                    if (used) {
                        p.color = Color.rgb(96, 92, 96)
                        ovalRect.set(exp - tile * 0.20f, eyp + tile * 0.06f, exp + tile * 0.20f, eyp + tile * 0.24f)
                        canvas.drawOval(ovalRect, p)
                    } else {
                        val fl = 0.13f + 0.03f * sin(animT * 10f + game.eventY)
                        p.color = Color.rgb(255, 120, 40)
                        canvas.drawCircle(exp, eyp + tile * 0.14f, tile * fl, p)
                        p.color = Color.rgb(255, 190, 80)
                        canvas.drawCircle(exp, eyp + tile * 0.14f, tile * fl * 0.55f, p)
                    }
                }
                Game.EVK_SCRIBE -> {
                    // v3.29：无名书记：小桌 + 摊开的账本 + 油灯微光（随 animT 轻晃）；
                    // 已使用书记离场——只剩空桌与一缕余烟（桌面转灰、无账本无灯）
                    p.color = if (used) Color.rgb(88, 78, 70) else Color.rgb(110, 82, 56)
                    tmpRect.set(exp - tile * 0.42f, eyp + tile * 0.02f, exp + tile * 0.42f, eyp + tile * 0.30f)
                    canvas.drawRoundRect(tmpRect, tile * 0.05f, tile * 0.05f, p)
                    if (!used) {
                        p.color = Color.rgb(226, 214, 182)
                        tmpRect.set(exp - tile * 0.30f, eyp - tile * 0.10f, exp - tile * 0.02f, eyp + tile * 0.10f)
                        canvas.drawRoundRect(tmpRect, tile * 0.03f, tile * 0.03f, p)
                        tmpRect.set(exp + tile * 0.02f, eyp - tile * 0.10f, exp + tile * 0.30f, eyp + tile * 0.10f)
                        canvas.drawRoundRect(tmpRect, tile * 0.03f, tile * 0.03f, p)
                        p.color = Color.rgb(150, 60, 60)
                        tmpRect.set(exp - tile * 0.24f, eyp - tile * 0.03f, exp - tile * 0.08f, eyp + tile * 0.01f)
                        canvas.drawRect(tmpRect, p)
                        tmpRect.set(exp + tile * 0.08f, eyp + tile * 0.03f, exp + tile * 0.24f, eyp + tile * 0.07f)
                        canvas.drawRect(tmpRect, p)
                        val fl = 0.055f + 0.012f * sin(animT * 11f + game.eventX)
                        p.color = Color.rgb(255, 176, 66)
                        canvas.drawCircle(exp + tile * 0.36f, eyp - tile * 0.16f, tile * fl, p)
                    }
                }
                Game.EVK_RIFT -> {
                    // v4.14：时空裂隙：竖椭圆紫色传送门（边缘脉冲、芯部错位亮纹）；已使用只剩淡影
                    val pulse = 0.03f * sin(animT * 5f)
                    p.color = if (used) Color.argb(50, 150, 110, 190) else Color.rgb(122, 62, 190)
                    ovalRect.set(exp - tile * (0.20f + pulse), eyp - tile * 0.52f,
                        exp + tile * (0.20f + pulse), eyp + tile * 0.40f)
                    canvas.drawOval(ovalRect, p)
                    if (!used) {
                        p.color = Color.rgb(52, 24, 92)
                        ovalRect.set(exp - tile * 0.12f, eyp - tile * 0.44f,
                            exp + tile * 0.12f, eyp + tile * 0.32f)
                        canvas.drawOval(ovalRect, p)
                        p.color = Color.rgb(216, 180, 255)
                        val wob = tile * 0.05f * sin(animT * 7f)
                        canvas.drawRect(exp - tile * 0.02f + wob, eyp - tile * 0.34f,
                            exp + tile * 0.02f + wob, eyp + tile * 0.22f, p)
                    }
                }
                Game.EVK_SACRIFICE -> {
                    // v4.14：献祭祭坛：黑石坛 + 秤杆横梁 + 无色火（白芯）；已使用转冷灰
                    p.color = if (used) Color.rgb(76, 72, 78) else Color.rgb(44, 40, 48)
                    tmpRect.set(exp - tile * 0.40f, eyp + tile * 0.02f, exp + tile * 0.40f, eyp + tile * 0.36f)
                    canvas.drawRoundRect(tmpRect, tile * 0.06f, tile * 0.06f, p)
                    p.color = if (used) Color.rgb(100, 96, 102) else Color.rgb(190, 150, 70)
                    canvas.drawRect(exp - tile * 0.34f, eyp - tile * 0.30f, exp + tile * 0.34f, eyp - tile * 0.24f, p)
                    canvas.drawRect(exp - tile * 0.03f, eyp - tile * 0.30f, exp + tile * 0.03f, eyp + tile * 0.02f, p)
                    if (!used) {
                        val fl = 0.11f + 0.025f * sin(animT * 9f + game.eventX)
                        p.color = Color.rgb(240, 244, 255)
                        canvas.drawCircle(exp, eyp - tile * 0.10f, tile * fl, p)
                        p.color = Color.rgb(180, 200, 255)
                        canvas.drawCircle(exp, eyp - tile * 0.10f, tile * fl * 0.55f, p)
                    }
                }
                Game.EVK_CURSED_CHEST -> {
                    // v4.14：诅咒宝箱：黑铁箱 + 紫咒文带 + 缝里宝光；已使用箱盖敞开转灰
                    p.color = if (used) Color.rgb(84, 80, 88) else Color.rgb(40, 36, 46)
                    tmpRect.set(exp - tile * 0.42f, eyp - tile * 0.06f, exp + tile * 0.42f, eyp + tile * 0.34f)
                    canvas.drawRoundRect(tmpRect, tile * 0.06f, tile * 0.06f, p)
                    p.color = if (used) Color.rgb(66, 62, 70) else Color.rgb(56, 48, 66)
                    tmpRect.set(exp - tile * 0.42f, eyp - tile * 0.30f, exp + tile * 0.42f, eyp - tile * 0.06f)
                    canvas.drawRoundRect(tmpRect, tile * 0.10f, tile * 0.10f, p)
                    if (!used) {
                        val glow = 0.5f + 0.5f * sin(animT * 6f)
                        p.color = Color.rgb(255, (190 + 40 * glow).toInt(), 80)
                        canvas.drawRect(exp - tile * 0.40f, eyp - tile * 0.09f, exp + tile * 0.40f, eyp - tile * 0.04f, p)
                        p.color = Color.rgb(180, 94, 224)
                        canvas.drawRect(exp - tile * 0.06f, eyp - tile * 0.30f, exp + tile * 0.06f, eyp + tile * 0.34f, p)
                        canvas.drawCircle(exp, eyp + tile * 0.02f, tile * 0.07f, p)
                    }
                }
                else -> {   // 赌徒 · 老张：人物圆 + 「赌」字（与商人同画法、异色）
                    p.color = Color.rgb(168, 52, 62)
                    canvas.drawCircle(exp, eyp, tile * 0.4f, p)
                    textPaint.color = Color.WHITE
                    textPaint.textSize = tile * 0.5f
                    textPaint.isFakeBoldText = true
                    canvas.drawText("赌", exp, eyp + tile * 0.18f, textPaint)
                    textPaint.isFakeBoldText = false
                }
            }
            textPaint.textSize = tile * 0.3f
            drawNameTag(canvas,
                when (game.eventKind) {
                    Game.EVK_ALTAR -> "祭坛"
                    Game.EVK_SPRING -> "泉水"
                    Game.EVK_WELL -> "许愿井"
                    Game.EVK_PACT -> "血之契约"
                    Game.EVK_CURSE -> "诅咒祭坛"
                    Game.EVK_REMNANT -> "守望者残影"
                    Game.EVK_FOUNDRY -> "残火熔炉"
                    Game.EVK_SCRIBE -> "无名书记"
                    Game.EVK_RIFT -> "时空裂隙"
                    Game.EVK_SACRIFICE -> "献祭祭坛"
                    Game.EVK_CURSED_CHEST -> "诅咒宝箱"
                    else -> "赌徒"
                }, exp, eyp - tile * 0.62f, tile,
                if (used) Color.rgb(168, 164, 170) else Color.rgb(245, 197, 66))
        }

        // v4.5：挑战房中央挑战旗（全程序绘制）——三态可辨：未触发金旗飘扬、
        // 进行中红旗脉冲、已结算灰旗垂落；旗面「战」字 + 头顶状态小字
        if (game.challengeCell >= 0) {
            val cr = game.roomByCell(game.challengeCell)
            if (cr != null) {
                val cxp = px(cr.centerX + 0.5f); val cyp = py(cr.centerY + 0.5f)
                val st = game.challengeState
                p.color = Color.argb(70, 0, 0, 0)
                ovalRect.set(cxp - tile * 0.30f, cyp + tile * 0.28f, cxp + tile * 0.30f, cyp + tile * 0.46f)
                canvas.drawOval(ovalRect, p)
                // 旗杆 + 底座
                p.color = Color.rgb(96, 84, 70)
                canvas.drawRect(cxp - tile * 0.035f, cyp - tile * 0.62f, cxp + tile * 0.035f, cyp + tile * 0.36f, p)
                p.color = Color.rgb(70, 64, 78)
                tmpRect.set(cxp - tile * 0.24f, cyp + tile * 0.26f, cxp + tile * 0.24f, cyp + tile * 0.40f)
                canvas.drawRoundRect(tmpRect, tile * 0.05f, tile * 0.05f, p)
                // 旗面（三角旗；已结算垂落变短、进行中随 animT 脉冲明暗）
                val wave = if (st == Game.CHALLENGE_STATE_DONE) 0f else tile * 0.05f * sin(animT * 6f)
                val flagLen = if (st == Game.CHALLENGE_STATE_DONE) tile * 0.34f else tile * 0.52f
                p.color = when (st) {
                    Game.CHALLENGE_STATE_ACTIVE ->
                        if (sin(animT * 8f) > 0f) Color.rgb(220, 52, 52) else Color.rgb(178, 38, 44)
                    Game.CHALLENGE_STATE_DONE -> Color.rgb(110, 106, 114)
                    else -> Color.rgb(232, 168, 44)
                }
                val flagPath = android.graphics.Path()
                flagPath.moveTo(cxp + tile * 0.04f, cyp - tile * 0.62f)
                flagPath.lineTo(cxp + tile * 0.04f + flagLen, cyp - tile * 0.46f + wave)
                flagPath.lineTo(cxp + tile * 0.04f, cyp - tile * 0.28f)
                flagPath.close()
                canvas.drawPath(flagPath, p)
                textPaint.color = Color.WHITE
                textPaint.textSize = tile * 0.30f
                textPaint.isFakeBoldText = true
                canvas.drawText("战", cxp + tile * 0.20f, cyp - tile * 0.36f + wave * 0.5f, textPaint)
                textPaint.isFakeBoldText = false
                textPaint.textSize = tile * 0.3f
                drawNameTag(canvas, when (st) {
                    Game.CHALLENGE_STATE_ACTIVE -> "挑战中"
                    Game.CHALLENGE_STATE_DONE -> "已结算"
                    else -> "计时挑战"
                }, cxp, cyp - tile * 0.74f, tile, when (st) {
                    Game.CHALLENGE_STATE_ACTIVE -> Color.rgb(255, 140, 128)
                    Game.CHALLENGE_STATE_DONE -> Color.rgb(168, 164, 170)
                    else -> Color.rgb(245, 197, 66)
                })
            }
        }

        // v1.8：咪噜笼子（imp 精灵 + 木箱罩作笼格 + 「？！」标记）
        if (game.impCageCell >= 0 && !game.impCageOpened) {
            val ixp = px(game.impCageX + 0.5f); val iyp = py(game.impCageY + 0.5f)
            val ib = impIdle?.get((animT * 5f).toInt() % 4)
            if (!(spritesReady && ib != null &&
                    drawBmp(canvas, ib, ixp, iyp + tile * 0.32f, tile * 0.55f, tile * 0.55f))) {
                p.color = Color.rgb(200, 90, 160)
                canvas.drawCircle(ixp, iyp, tile * 0.26f, p)
            }
            bmpPaint.alpha = 120
            if (!spritesReady || !drawBmp(canvas, crateBmp, ixp, iyp + tile * 0.44f, tile * 0.72f, tile * 0.72f * 22f / 16f)) {
                p.color = Color.argb(150, 120, 84, 44)
                canvas.drawRect(ixp - tile * 0.34f, iyp - tile * 0.3f, ixp + tile * 0.34f, iyp + tile * 0.42f, p)
            }
            bmpPaint.alpha = 255
            textPaint.color = Color.rgb(245, 197, 66)
            textPaint.textSize = tile * 0.34f
            textPaint.isFakeBoldText = true
            canvas.drawText("？！", ixp, iyp - tile * 0.48f, textPaint)
            textPaint.isFakeBoldText = false
        }

        // v1.8：咪噜再遇（宝箱房，自由站立）
        if (game.impReCell >= 0) {
            val ixp = px(game.impReX + 0.5f); val iyp = py(game.impReY + 0.5f)
            val ib = impIdle?.get((animT * 5f).toInt() % 4)
            if (!(spritesReady && ib != null &&
                    drawBmp(canvas, ib, ixp, iyp + tile * 0.32f, tile * 0.55f, tile * 0.55f))) {
                p.color = Color.rgb(200, 90, 160)
                canvas.drawCircle(ixp, iyp, tile * 0.26f, p)
            }
            textPaint.textSize = tile * 0.3f
            drawNameTag(canvas, "咪噜", ixp, iyp - tile * 0.42f, tile, Color.rgb(245, 197, 66))
        }

        // 物品
        textPaint.textSize = tile * 0.6f
        // v3.19：地面装备多时图标自适应缩小（0.68→0.52 格）——连战积压装备即便被总量
        // 上限摁住（24 件），全尺寸图标仍会糊住一小片战场；缩小后单件占位约减 42%。
        val gearOnGround = game.items.count { it.kind == Game.I_WEAPON || it.kind == Game.I_ARMOR }
        val dropIconS = tile * (if (gearOnGround > 14) 0.52f else 0.68f)
        for (item in game.items) {
            if (!inView(item.cx(), item.cy(), 1f)) continue
            val cxp = px(item.cx()); val cyp = py(item.cy())   // v4.2：磁铁吸附中的消耗品按浮点位置画
            // v4.27：掉落金描边底环（暗部一眼锁定，5 模型共识；装备框外再套一圈）
            p.color = Color.argb(150, 255, 216, 74)
            p.style = Paint.Style.STROKE; p.strokeWidth = maxOf(1.5f, tile * 0.035f)
            canvas.drawCircle(cxp, cyp + tile * 0.10f, tile * 0.42f, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
            when (item.kind) {
                Game.I_WEAPON -> {
                    // v3.8：真图标——品质框 + 按武器类型画的矢量轮廓（废弃彩盘+emoji 字形）
                    // v3.10：剩余寿命 ≤15 秒时整图标 alpha 脉冲闪烁（临期警告）
                    val w = item.weapon
                    if (w != null) {
                        val s = dropIconS
                        val blinkLayer = beginDropBlink(canvas, item, cxp, cyp, s, animT)
                        drawDropFrame(canvas, cxp, cyp, s, w.rarity, -1, animT)
                        drawWeaponShape(canvas, cxp, cyp, s, w.type, w.rarity)
                        if (blinkLayer) canvas.restore()
                    }
                }
                Game.I_POTION -> {
                    if (!spritesReady || !drawBmp(canvas, flaskRedBmp, cxp, cyp + tile * 0.30f, tile * 0.58f, tile * 0.58f)) {
                        textPaint.color = Color.WHITE; canvas.drawText("🧪", cxp, cyp + tile * 0.21f, textPaint)
                    }
                }
                Game.I_ELIXIR -> {
                    // v3.15：药剂掉落——矢量瓶形按种类着色（大=金/狂暴=红/护盾=蓝）+ 瓶下种类字
                    val col = elixirColor(item.value)
                    drawFlaskShape(canvas, cxp, cyp + tile * 0.06f, tile * 0.52f, col)
                    textPaint.textSize = tile * 0.26f
                    textPaint.color = col
                    canvas.drawText(Game.ELIX_NAMES.getOrElse(item.value) { "" }.take(1),
                        cxp, cyp + tile * 0.52f, textPaint)
                    textPaint.textSize = tile * 0.6f
                }
                Game.I_ARMOR -> {
                    // v3.8：真图标——品质框（套装件带套装色外圈、传说带光晕）+ 按槽位画的
                    // 矢量轮廓（废弃 v2.7 的「彩盘+头/胸/腿/靴单字」）
                    val ap = item.armor
                    if (ap != null) {
                        val s = dropIconS
                        val blinkLayer = beginDropBlink(canvas, item, cxp, cyp, s, animT)
                        drawDropFrame(canvas, cxp, cyp, s, ap.rarity, ap.setId, animT)
                        drawArmorShape(canvas, cxp, cyp, s, ap.slot, ap.rarity, ap.setId, ap.forgeLv)
                        if (blinkLayer) canvas.restore()
                     } else {   // v4.64 旧式防具物也画图形（胸甲轮廓），无文字图标残留
                        val s = dropIconS
                        drawDropFrame(canvas, cxp, cyp, s, item.nameIdx.coerceIn(0, 4), -1, animT)
                        drawArmorShape(canvas, cxp, cyp, s, Game.SLOT_CHEST, item.nameIdx.coerceIn(0, 4), -1, 0)
                    }
                }
                Game.I_GOLD -> {
                    val coinBmp = coinBmps[(animT * 8f).toInt() % 4]
                    if (!spritesReady || !drawBmp(canvas, coinBmp, cxp, cyp + tile * 0.24f, tile * 0.46f, tile * 0.46f)) {
                        textPaint.color = Color.WHITE; canvas.drawText("🪙", cxp, cyp + tile * 0.21f, textPaint)
                    }
                }
                Game.I_ENERGY -> {
                    if (!spritesReady || !drawBmp(canvas, flaskBlueBigBmp, cxp, cyp + tile * 0.30f, tile * 0.58f, tile * 0.58f)) {
                        textPaint.color = Color.WHITE; canvas.drawText("⚡", cxp, cyp + tile * 0.21f, textPaint)
                    }
                }
                Game.I_HEART -> {
                    if (!spritesReady || !drawBmp(canvas, heartBmp, cxp, cyp + tile * 0.28f, tile * 0.56f, tile * 0.56f)) {
                        textPaint.color = Color.WHITE; canvas.drawText("❤️", cxp, cyp + tile * 0.21f, textPaint)
                    }
                }
            }
        }

        // 子弹
        for (pr in game.projectiles) {
            if (!inView(pr.fx, pr.fy, 1f)) continue
            if (pr.kind == 1) {
                textPaint.color = Color.WHITE
                textPaint.textSize = tile * 0.55f
                canvas.drawText("🪃", px(pr.fx), py(pr.fy) + tile * 0.19f, textPaint)
            } else if (pr.kind == 2) {
                // v1.12 月刃轮：环绕中的月刃
                textPaint.color = Color.WHITE
                textPaint.textSize = tile * 0.55f
                canvas.drawText("🌙", px(pr.fx), py(pr.fy) + tile * 0.19f, textPaint)
            } else if (pr.kind == 5) {
                // v4.6：宠物泡泡——半透明青蓝泡 + 高光点
                p.color = Color.argb(70, 110, 220, 255)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.19f, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.035f
                p.color = Color.argb(220, 170, 235, 255)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.19f, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
                p.color = Color.argb(230, 255, 255, 255)
                canvas.drawCircle(px(pr.fx) - tile * 0.07f, py(pr.fy) - tile * 0.07f, tile * 0.045f, p)
            } else if (pr.kind == 6) {
                // v4.15：炮台弹——橙黄曳光弹
                p.color = Color.argb(100, 255, 180, 80)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.17f, p)
                p.color = Color.rgb(255, 205, 110)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.09f, p)
            } else if (pr.kind == 7) {
                // v4.69：敌方追踪弹——品红大弹+白芯，与普通敌弹一眼区分（复评修复轮）
                p.color = Color.argb(110, 255, 79, 216)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.26f, p)
                p.color = Color.rgb(255, 79, 216)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.15f, p)
                p.color = Color.WHITE
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.06f, p)
            } else if (pr.fromPlayer) {
                p.color = Color.argb(90, 110, 220, 255)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.20f, p)
                p.color = when (pr.effect) {
                    Game.WP_ICE -> Color.rgb(160, 230, 255)
                    Game.WP_BLAST -> Color.rgb(255, 150, 60)     // v1.12 爆裂弩：橙
                    Game.WP_THUNDER -> Color.rgb(255, 240, 140)  // v1.12 雷电法杖：电黄
                    Game.WP_POISON -> Color.rgb(150, 255, 150)
                    Game.WP_BOW -> Color.rgb(255, 230, 170)
                    Game.WP_CHARGE -> Color.rgb(255, 120, 70)    // v3.25 蓄能重炮：炽橙
                    Game.WP_HOMING -> Color.rgb(215, 255, 130)   // v3.25 追踪蜂刺：蜂黄绿
                    else -> Color.rgb(190, 240, 255)
                }
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.11f, p)
            } else {
                p.color = Color.argb(90, 255, 90, 90)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.20f, p)
                p.color = Color.rgb(255, 120, 110)
                canvas.drawCircle(px(pr.fx), py(pr.fy), tile * 0.11f, p)
            }
        }

        // v1.12 雷电法杖电弧折线（两段折线 + 中点垂直抖偏，alpha 随剩余时间淡出）
        for (z in game.zapFx) {
            val alpha = (z.t / 0.18f * 220).toInt().coerceIn(0, 220)
            val x1 = px(z.x1); val y1 = py(z.y1); val x2 = px(z.x2); val y2 = py(z.y2)
            val mx = (x1 + x2) / 2f; val my = (y1 + y2) / 2f
            val dx = x2 - x1; val dy = y2 - y1
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            val off = tile * 0.16f
            val ox = -dy / len * off; val oy = dx / len * off
            p.color = Color.argb(alpha, 255, 245, 158)
            p.strokeWidth = tile * 0.055f
            canvas.drawLine(x1, y1, mx + ox, my + oy, p)
            canvas.drawLine(mx + ox, my + oy, x2, y2, p)
            p.strokeWidth = 1f
        }

        // 激光束
        if (game.beamT > 0f) {
            p.color = Color.argb(110, 90, 220, 255)
            p.strokeWidth = tile * 0.22f
            canvas.drawLine(px(game.fx), py(game.fy), px(game.beamX), py(game.beamY), p)
            p.color = Color.argb(230, 230, 250, 255)
            p.strokeWidth = tile * 0.08f
            canvas.drawLine(px(game.fx), py(game.fy), px(game.beamX), py(game.beamY), p)
            p.strokeWidth = 1f
        }

        // 法师陨星预警圈
        for (mt in game.meteors) {
            p.color = Color.argb(70, 255, 80, 60)
            canvas.drawCircle(px(mt.fx), py(mt.fy), tile * 1.8f, p)
            p.color = Color.argb(200, 255, 120, 90)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.06f
            canvas.drawCircle(px(mt.fx), py(mt.fy), tile * 1.8f * (mt.t / 0.45f).coerceIn(0.05f, 1f), p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }

        // v3.24：深渊法阵预警圈（青圈口径同陨星：填充 = 爆发范围，内环随预警收满）
        for (ac in game.abyssCircles) {
            p.color = Color.argb(64, 32, 190, 170)
            canvas.drawCircle(px(ac.fx), py(ac.fy), tile * Game.ABYSS_CIRCLE_RADIUS, p)
            p.color = Color.argb(210, 96, 240, 216)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.06f
            val frac = (1f - ac.t / Game.ABYSS_CIRCLE_DELAY).coerceIn(0.05f, 1f)
            canvas.drawCircle(px(ac.fx), py(ac.fy), tile * Game.ABYSS_CIRCLE_RADIUS * frac, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }

        // v3.23：炼金瓶——落点元素色圈（半径 = FLASK_RADIUS 爆炸范围）+ 飞行瓶身
        // （起点→落点线性插值 + 抛物线抬升，瓶身按元素色画圆肚瓶+高光）
        for (f in game.flasks) {
            val col = Game.FLASK_COLORS[f.kind]
            p.color = Color.argb(60, Color.red(col), Color.green(col), Color.blue(col))
            canvas.drawCircle(px(f.fx), py(f.fy), tile * Game.FLASK_RADIUS, p)
            p.color = Color.argb(210, Color.red(col), Color.green(col), Color.blue(col))
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.05f
            canvas.drawCircle(px(f.fx), py(f.fy), tile * Game.FLASK_RADIUS, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            val prog = (1f - f.t / Game.FLASK_FLY_TIME).coerceIn(0f, 1f)
            val bx = f.sx + (f.fx - f.sx) * prog
            val by = f.sy + (f.fy - f.sy) * prog
            val lift = sin(prog * Math.PI.toFloat()) * 0.55f
            p.color = Color.argb(190, 205, 232, 222)
            canvas.drawCircle(px(bx), py(by) - tile * lift, tile * 0.20f, p)
            p.color = col
            canvas.drawCircle(px(bx), py(by) - tile * lift + tile * 0.05f, tile * 0.14f, p)
            p.color = Color.argb(230, 255, 255, 255)
            canvas.drawCircle(px(bx) - tile * 0.05f, py(by) - tile * lift - tile * 0.05f, tile * 0.045f, p)
        }

        // v3.17：食人魔跳劈落点预警圈（与陨星预警同口径：红圈即落地伤害范围，内环随预警收满）
        for (m in game.monsters) {
            if (m.type == Game.M_OGRE && m.leapPhase == 1) {
                p.color = Color.argb(70, 255, 80, 60)
                canvas.drawCircle(px(m.leapX), py(m.leapY), tile * Game.LEAP_RADIUS, p)
                p.color = Color.argb(200, 255, 120, 90)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.06f
                val frac = (1f - m.leapT / Game.LEAP_WARN_TIME).coerceIn(0.05f, 1f)
                canvas.drawCircle(px(m.leapX), py(m.leapY), tile * Game.LEAP_RADIUS * frac, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
        }

        // v4.10：移动激光机关——发射器底座 + 旋转光束（辉光外层 + 亮芯，长度至墙；
        // 画在怪物之下、地板之上，走位判读不被怪遮挡）
        if (game.hasLaser) {
            val lx = px(game.laserX + 0.5f); val ly = py(game.laserY + 0.5f)
            val beamLen = game.laserBeamLen()
            val ex = px(game.laserX + 0.5f + cos(game.laserPhase) * beamLen)
            val ey = py(game.laserY + 0.5f + sin(game.laserPhase) * beamLen)
            p.color = Color.argb(70, 255, 60, 50)
            p.strokeWidth = tile * 0.30f
            canvas.drawLine(lx, ly, ex, ey, p)
            p.color = Color.argb(230, 255, 90, 70)
            p.strokeWidth = tile * 0.10f
            canvas.drawLine(lx, ly, ex, ey, p)
            p.color = Color.argb(255, 255, 220, 200)
            p.strokeWidth = tile * 0.035f
            canvas.drawLine(lx, ly, ex, ey, p)
            p.strokeWidth = 1f
            // 发射器：深色底座 + 红色核心（脉冲）
            p.color = Color.rgb(45, 45, 60)
            canvas.drawCircle(lx, ly, tile * 0.30f, p)
            p.color = Color.rgb(90, 90, 115)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.05f
            canvas.drawCircle(lx, ly, tile * 0.30f, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            val pulse = 0.13f + 0.04f * sin(animT * 6f)
            p.color = Color.rgb(255, 70, 55)
            canvas.drawCircle(lx, ly, tile * pulse, p)
        }

        // 怪物（v1.7.2 像素精灵优先，无素材/加载失败回退 drawMonsterFigure 矢量造型）
        for (m in game.monsters) {
            if (!inView(m.fx, m.fy, 9f)) continue // v4.27 剔除边距 9 格，冲锋/狙击预警线不误剔
            val cxm = px(m.fx); val cym = py(m.fy)
            val r = tile * m.radius
            // v3.17：跳劈腾空——精灵按弧线升空（正弦峰值 0.85 格），影子留在地面原位；
            // 预警蓄势期精灵微微下沉作「下蹲」读感。血条/状态罩仍画在地面位（短暂 0.45s，可读性优先）
            val airH = if (m.leapPhase == 2) {
                val k = (1f - (m.leapT / Game.LEAP_AIR_TIME).coerceIn(0f, 1f))
                sin(k * Math.PI).toFloat() * tile * 0.85f
            } else 0f
            val drawCy = when {
                m.leapPhase == 2 -> cym - airH
                m.leapPhase == 1 -> cym + tile * 0.07f
                else -> cym
            }
            if (airH > 0f) {
                p.color = Color.argb(90, 0, 0, 0)
                ovalRect.set(cxm - r * 0.95f, cym + r * 0.72f, cxm + r * 0.95f, cym + r * 1.02f)
                canvas.drawOval(ovalRect, p)
            }
            if (!spritesReady || !drawMonsterSprite(canvas, m, cxm, drawCy, tile, animT)) {
                drawMonsterFigure(canvas, m, cxm, drawCy, r, tile, animT)
            }
            // v4.10：潜行怪隐身态只留微光轮廓——精英环/状态罩/血条/名签全藏
            //（显形瞬间才全亮，隐身读法纯粹；矢量兜底同口径靠此 continue）
            if (game.isCloaked(m)) continue
            if (m.elite) {
                // v4.22：精英标记改脚下细金椭圆 + 头顶小皇冠（旧版大金环套全身太吵）；
                // 冠军双椭圆 + 大皇冠（下方）与普通精英一眼可分
                p.color = Color.argb(190, 216, 178, 96)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * (if (m.champion) 0.045f else 0.032f)
                ovalRect.set(cxm - r * 1.12f, cym + r * 0.58f, cxm + r * 1.12f, cym + r * 1.06f)
                canvas.drawOval(ovalRect, p)
                if (m.champion) {
                    p.strokeWidth = tile * 0.026f
                    ovalRect.set(cxm - r * 1.30f, cym + r * 0.50f, cxm + r * 1.30f, cym + r * 1.14f)
                    canvas.drawOval(ovalRect, p)
                } else {
                    textPaint.color = Color.WHITE
                    textPaint.textSize = tile * 0.30f
                    canvas.drawText("👑", cxm, cym - r - tile * 0.22f, textPaint)
                }
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // v4.5：冠军头顶皇冠（与盗贼钱袋/眩晕 💫 同口径的头顶记号；名签在击杀播报里）
            if (m.champion) {
                textPaint.color = Color.WHITE
                textPaint.textSize = tile * 0.42f
                canvas.drawText("👑", cxm, cym - r - tile * 0.30f, textPaint)
            }
            if (m.slowT > 0f) {
                p.color = Color.argb(110, 140, 210, 255)
                canvas.drawCircle(cxm, cym, r, p)
            }
            if (m.poisonT > 0f) {
                p.color = Color.argb(80, 90, 220, 110)
                canvas.drawCircle(cxm, cym, r, p)
            }
            if (m.burnT > 0f) {
                p.color = Color.argb(90, 255, 130, 50)
                canvas.drawCircle(cxm, cym, r, p)
            }
            if (m.freezeT > 0f) {
                p.color = Color.argb(160, 170, 225, 255)
                canvas.drawCircle(cxm, cym, r, p)
                p.color = Color.rgb(230, 248, 255)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.05f
                canvas.drawCircle(cxm, cym, r, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            if (m.flashT > 0f) {
                // v4.28：闪白 alpha 随剩余时间衰减 + 外扩描边脉冲环，命中瞬间可读
                val fk = (m.flashT / Game.HIT_FLASH_CRIT).coerceIn(0f, 1f) *
                    A11yLogic.monsterFlashMul(ControlSettings.reduceFlash)  // v4.47
                p.color = Color.argb((225 * fk).toInt(), 255, 255, 255)
                canvas.drawCircle(cxm, cym, r, p)
                p.color = Color.argb((200 * fk).toInt(), 255, 240, 200)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.045f
                canvas.drawCircle(cxm, cym, r * (1.15f + 0.55f * (1f - fk)), p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // v3.17：回声分身视觉——半透明青色罩 + 青描边（与狂暴红罩同为叠加层口径，区分本体）
            if (m.isEcho) {
                p.color = Color.argb(95, 90, 220, 255)
                canvas.drawCircle(cxm, cym, r, p)
                p.color = Color.rgb(127, 227, 255)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.055f
                canvas.drawCircle(cxm, cym, r + tile * 0.05f, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // v2.4：Boss 狂暴视觉——红色罩色 + 红描边（与减速蓝/中毒绿/燃烧橙同为叠加层口径）
            if (m.enraged) {
                p.color = Color.argb(70, 255, 40, 30)
                canvas.drawCircle(cxm, cym, r, p)
                p.color = Color.rgb(255, 60, 45)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.055f
                canvas.drawCircle(cxm, cym, r + tile * 0.05f, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // 冲锋兽蓄力预警线（v2.4：长度沿冲锋方向步进到撞墙为止——柱子能挡冲锋，线也只画到柱子）
            // v3.24：深渊守望者裂渊冲锋共用此线（青色以别于冲锋兽的红线，长度上限随冲锋射程放宽）
            if ((m.type == Game.M_CHARGER || m.type == Game.M_ABYSS) && m.mode == 1) {
                var warnLen = 0.3f
                val warnMax = if (m.type == Game.M_ABYSS) 8f else 5.5f
                while (warnLen < warnMax) {
                    val nx = m.fx + m.chargeDx * (warnLen + 0.25f)
                    val ny = m.fy + m.chargeDy * (warnLen + 0.25f)
                    if (game.solidAt(nx.toInt(), ny.toInt())) break
                    warnLen += 0.25f
                }
                p.color = if (m.type == Game.M_ABYSS) Color.argb(90, 46, 220, 196) else Color.argb(90, 255, 70, 60)
                p.strokeWidth = tile * m.radius * 1.4f
                canvas.drawLine(cxm, cym,
                    px(m.fx + m.chargeDx * warnLen), py(m.fy + m.chargeDy * warnLen), p)
                p.strokeWidth = 1f
            }
            // v4.10：狙击怪瞄准线——蓄力期细红线沿 aimAngle 步进到撞墙，alpha 随
            // 蓄力进度加深（线越亮越接近射出）；线宽细于冲锋预警（弹道而非冲锋面）
            if (m.type == Game.M_SNIPER && m.mode == 1) {
                var warnLen = 0.3f
                while (warnLen < 9f) {
                    val nx = m.fx + cos(m.aimAngle) * (warnLen + 0.25f)
                    val ny = m.fy + sin(m.aimAngle) * (warnLen + 0.25f)
                    if (game.solidAt(nx.toInt(), ny.toInt())) break
                    warnLen += 0.25f
                }
                val prog = 1f - (m.stateT / Game.SNIPER_AIM_TIME).coerceIn(0f, 1f)
                p.color = Color.argb((70 + 150 * prog).toInt(), 255, 60, 50)
                p.strokeWidth = tile * 0.045f
                canvas.drawLine(cxm, cym,
                    px(m.fx + cos(m.aimAngle) * warnLen), py(m.fy + sin(m.aimAngle) * warnLen), p)
                p.strokeWidth = 1f
            }
            if ((m.type == Game.M_CHARGER || m.type == Game.M_ABYSS) && m.mode == 3) {   // v3.24：深渊守望者眩晕同标记
                textPaint.color = Color.WHITE
                textPaint.textSize = tile * 0.4f
                canvas.drawText("💫", cxm, cym - r - tile * 0.28f, textPaint)
            }
            // v3.10：兽人旋风斩蓄力预警圈（与陨星预警同口径：红圈即命中范围，蓄满即放——圈亮就退）
            if (m.type == Game.M_ORC && m.mode == 1) {
                p.color = Color.argb(70, 255, 80, 60)
                canvas.drawCircle(cxm, cym, tile * Game.ORC_SPIN_RANGE, p)
                p.color = Color.argb(200, 255, 120, 90)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.06f
                canvas.drawCircle(cxm, cym, tile * Game.ORC_SPIN_RANGE, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // v3.21：镜像识别罩——青色罩 + 青描边（与回声分身同语言：凡「学你的东西」都是青色）
            if (m.type == Game.M_MIRROR) {
                p.color = Color.argb(70, 110, 215, 255)
                canvas.drawCircle(cxm, cym, r, p)
                p.color = Color.rgb(127, 227, 255)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.05f
                canvas.drawCircle(cxm, cym, r + tile * 0.05f, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // v3.21：镜像法阵预警圈——红圈画在法阵落点（玩家脚下），与旋风斩同口径：圈亮就走开
            if (m.type == Game.M_MIRROR && m.circleT > 0f) {
                val ccx = px(m.circleX); val ccy = py(m.circleY)
                p.color = Color.argb(70, 255, 80, 60)
                canvas.drawCircle(ccx, ccy, tile * Game.MIRROR_CIRCLE_RADIUS, p)
                p.color = Color.argb(200, 255, 120, 90)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.06f
                canvas.drawCircle(ccx, ccy, tile * Game.MIRROR_CIRCLE_RADIUS, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // v3.21：盗贼赃款袋标记——偷到金币后头顶钱袋（与冲锋兽眩晕 💫 同口径的头顶记号）
            if (m.type == Game.M_THIEF && m.stolenGold > 0) {
                textPaint.color = Color.WHITE
                textPaint.textSize = tile * 0.4f
                canvas.drawText("💰", cxm, cym - r - tile * 0.28f, textPaint)
            }
            if (m.hp < m.maxHp || m.isBoss) {
                val w = tile * (if (m.isBoss) 1.1f else 0.8f)
                val bx = cxm - w / 2; val by = cym - r - tile * 0.18f
                // v4.21：血条加黑描边底并加高 0.09→0.11 格，亮地面上不被吃掉
                p.color = Color.argb(210, 10, 8, 16)
                canvas.drawRect(bx - tile * 0.02f, by - tile * 0.02f,
                    bx + w + tile * 0.02f, by + tile * 0.13f, p)
                p.color = Color.rgb(60, 20, 20)
                canvas.drawRect(bx, by, bx + w, by + tile * 0.11f, p)
                p.color = Color.rgb(232, 64, 64)
                canvas.drawRect(bx, by, bx + w * m.hp / m.maxHp, by + tile * 0.11f, p)
                // v4.39 UI: 血条发数刻度——按当前单发伤害分段(2-6段才画), 直观看几发死
                val shot = game.shotDamageEstimate()
                if (shot > 0) {
                    val segs = (m.maxHp + shot - 1) / shot
                    if (segs in 2..6) {
                        p.color = Color.argb(200, 10, 8, 16)
                        for (i in 1 until segs) {
                            val tx = bx + w * (i * shot).toFloat() / m.maxHp
                            canvas.drawRect(tx, by, tx + maxOf(1f, tile * 0.015f), by + tile * 0.11f, p)
                        }
                    }
                }
                // v3.20：精英头顶血条描金边（与普通怪拉开识别；Boss 另有顶部大血条）
                if (m.elite) {
                    p.color = Color.rgb(245, 197, 66)
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = maxOf(1f, tile * 0.02f)
                    canvas.drawRect(bx, by, bx + w, by + tile * 0.11f, p)
                    p.style = Paint.Style.FILL
                    p.strokeWidth = 1f
                }
            }
            // 精英护盾词缀：青色护盾条（只要护盾还在就画，不依赖血条是否显示）
            if (m.maxShieldHp > 0 && m.shieldHp > 0) {
                val w = tile * (if (m.isBoss) 1.1f else 0.8f)
                val bx = cxm - w / 2
                val hpShown = m.hp < m.maxHp || m.isBoss
                val by = cym - r - tile * 0.16f - if (hpShown) tile * 0.11f else 0f
                p.color = Color.rgb(20, 60, 70)
                canvas.drawRect(bx, by, bx + w, by + tile * 0.08f, p)
                p.color = Color.rgb(110, 225, 255)
                canvas.drawRect(bx, by, bx + w * m.shieldHp / m.maxShieldHp, by + tile * 0.08f, p)
            }
            // v4.54 重甲词缀：正面减伤锥弧光（朝向 ±1.0rad 与判定同口径，玩家
            // 一眼看出绕哪边打全额；纯绘制不入存档，省电档同画——判定可读性优先）
            if (m.affixes and (1 shl Game.AFX_ARMOR) != 0) {
                val ar = r + tile * 0.10f
                tmpRect.set(cxm - ar, cym - ar, cxm + ar, cym + ar)
                p.style = Paint.Style.STROKE
                p.strokeWidth = maxOf(2f, tile * 0.045f)
                p.color = Color.argb(170, 201, 184, 255)
                canvas.drawArc(tmpRect,
                    Math.toDegrees(m.faceAngle.toDouble()).toFloat() - 57.3f, 114.6f, false, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // 精英词缀名签（金字小标签，玩家可读）
            if (m.elite && m.affixes != 0) {
                val tags = eliteTags(m.affixes)
                textPaint.textSize = tile * 0.26f
                drawNameTag(canvas, tags, cxm, cym - r - tile * 0.34f, tile,
                    Color.rgb(255, 214, 84))
            }
            // 自爆怪引信进度
            if (m.type == Game.M_BOMBER && m.mode == 1) {
                val w = tile * 0.8f
                val bx = cxm - w / 2; val by = cym - r - tile * 0.3f
                p.color = Color.rgb(70, 30, 20)
                canvas.drawRect(bx, by, bx + w, by + tile * 0.09f, p)
                p.color = Color.rgb(255, 90, 60)
                canvas.drawRect(bx, by, bx + w * (m.fuseT / 1.0f).coerceIn(0f, 1f), by + tile * 0.09f, p)
            }
        }

        // v3.5：骷髅盟友（唤魂者召唤物）——复用骷髅兵精灵绘制，脚下半透明青光环标区分敌我，
        // 头顶细环按剩余存续时间收缩（不画血条：盟友无 HP）。精灵不可用时矢量兜底画简笔骷髅。
        // v3.8：圈色由青绿（110,230,200，与中毒绿/苔藓绿相近）改天蓝青（70,190,255 系），
        // 与掉落高亮的金黄、状态绿都拉开距离，一眼可辨「这是自己人」。
        game.ally?.let { a ->
            val cxa = px(a.fx); val cya = py(a.fy)
            val ra = tile * a.radius
            p.color = Color.argb(90, 70, 190, 255)
            canvas.drawCircle(cxa, cya + ra * 0.72f, ra * 1.05f, p)
            p.color = Color.argb(200, 120, 215, 255)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.045f
            canvas.drawCircle(cxa, cya + ra * 0.72f, ra * 1.05f, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            if (!spritesReady || !drawMonsterSprite(canvas, a, cxa, cya, tile, animT)) {
                drawMonsterFigure(canvas, a, cxa, cya, ra, tile, animT)
            }
            // 存续时间环（天蓝青弧，满圈 = 刚召唤；v3.8 与脚下圈同色系）
            p.color = Color.argb(220, 120, 215, 255)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.05f
            tmpRect.set(cxa - ra * 0.8f, cya - ra - tile * 0.34f, cxa + ra * 0.8f, cya - ra + tile * 0.02f)
            canvas.drawArc(tmpRect, -90f, 360f * (game.allyT / game.allyMaxT).coerceIn(0f, 1f), false, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }


        // v4.70：雇佣兵——借怪种精灵 + 金圈区分敌我 + 头顶血条与名牌（有真实血量）
        if (game.mercAlive()) {
        val a = game.merc!!
        val cxa = px(a.fx); val cya = py(a.fy)
        val ra = tile * a.radius
        p.color = Color.argb(90, 255, 200, 80)
        canvas.drawCircle(cxa, cya + ra * 0.72f, ra * 1.05f, p)
        p.color = Color.argb(220, 255, 205, 90)
        p.style = Paint.Style.STROKE
        p.strokeWidth = tile * 0.045f
        canvas.drawCircle(cxa, cya + ra * 0.72f, ra * 1.05f, p)
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
        if (!spritesReady || !drawMonsterSprite(canvas, a, cxa, cya, tile, animT)) {
        drawMonsterFigure(canvas, a, cxa, cya, ra, tile, animT)
        }
        val bw = tile * 0.9f; val bx = cxa - bw / 2; val by = cya - ra - tile * 0.42f
        p.color = Color.argb(160, 0, 0, 0)
        canvas.drawRect(bx, by, bx + bw, by + tile * 0.11f, p)
        p.color = Color.argb(255, 255, 205, 90)
        canvas.drawRect(bx, by, bx + bw * (game.mercHp.toFloat() / game.mercMaxHp).coerceIn(0f, 1f), by + tile * 0.11f, p)
        }

        // v4.6：宠物团子——青蓝小史莱姆蹦跳跟随（正弦取高、落地压扁），影子随高度
        // 缩小；精灵不可用时矢量兜底画青蓝团子。无名牌、不画血条（不吃伤害）。
        // v4.11：进化形态「团团」深蓝染色、绘制 ×1.35、蹦跳幅度略增、头顶小皇冠。
        if (game.petOn && game.petFx > -50f && game.state == Game.STATE_PLAYING) {
            val evo = game.petEvolved()
            val scale = if (evo) 1.35f else 1f
            val cxp2 = px(game.petFx); val cyp2 = py(game.petFy)
            val hop = kotlin.math.abs(kotlin.math.sin(game.petHopT * 6.28f))
            val lift = hop * tile * if (evo) 0.20f else 0.16f
            val squash = 1f - (1f - hop) * 0.18f   // 落地压扁、腾空拉长
            p.color = Color.argb((70 - hop * 30).toInt(), 0, 0, 0)
            ovalRect.set(cxp2 - tile * 0.26f * scale * (1f - hop * 0.25f), cyp2 + tile * 0.24f,
                cxp2 + tile * 0.26f * scale * (1f - hop * 0.25f), cyp2 + tile * 0.40f)
            canvas.drawOval(ovalRect, p)
            val branch = if (evo && game.petBranch in 1..2) game.petBranch else 0
            val frames = when {
                branch in 1..2 -> if (game.petFace < 0) petBranchFramesF[branch] else petBranchFrames[branch]
                evo -> if (game.petFace < 0) petEvoFramesF else petEvoFrames
                game.petFace < 0 -> petFramesF
                else -> petFrames
            }
            val bmp = if (spritesReady) frames?.get((game.petHopT * 6f).toInt() % 4) else null
            val w = tile * 0.62f * scale / squash
            val h = tile * 0.62f * scale * squash
            if (bmp == null || !drawBmp(canvas, bmp, cxp2, cyp2 + tile * 0.36f - lift, w, h)) {
                p.color = when (branch) {
                    1 -> UiKit.petBubblePick
                    2 -> UiKit.petBubbleWar
                    else -> if (evo) UiKit.petBubbleEvo else Color.rgb(90, 200, 255)
                }
                ovalRect.set(cxp2 - w / 2, cyp2 + tile * 0.36f - lift - h, cxp2 + w / 2,
                    cyp2 + tile * 0.36f - lift)
                canvas.drawOval(ovalRect, p)
                p.color = Color.rgb(20, 60, 90)
                val ex = tile * 0.11f * scale * game.petFace
                canvas.drawCircle(cxp2 + ex - tile * 0.09f * scale, cyp2 + tile * 0.36f - lift - h * 0.55f, tile * 0.035f * scale, p)
                canvas.drawCircle(cxp2 + ex + tile * 0.09f * scale, cyp2 + tile * 0.36f - lift - h * 0.55f, tile * 0.035f * scale, p)
            }
            if (evo) {
                // v4.11：小皇冠配饰（金色三尖 + 红宝石，随蹦跳起伏）
                val cw = tile * 0.34f; val chh = tile * 0.20f
                val crownBaseY = cyp2 + tile * 0.36f - lift - h * 0.92f
                val path = android.graphics.Path().apply {
                    moveTo(cxp2 - cw / 2, crownBaseY)
                    lineTo(cxp2 - cw / 2, crownBaseY - chh * 0.55f)
                    lineTo(cxp2 - cw * 0.25f, crownBaseY - chh * 0.25f)
                    lineTo(cxp2, crownBaseY - chh)
                    lineTo(cxp2 + cw * 0.25f, crownBaseY - chh * 0.25f)
                    lineTo(cxp2 + cw / 2, crownBaseY - chh * 0.55f)
                    lineTo(cxp2 + cw / 2, crownBaseY)
                    close()
                }
                p.color = Color.rgb(250, 200, 60)
                canvas.drawPath(path, p)
                p.color = when (branch) {   // v4.85 皇冠宝石随分支变色
                    1 -> Color.rgb(60, 220, 140)
                    2 -> Color.rgb(255, 140, 40)
                    else -> Color.rgb(220, 60, 80)
                }
                canvas.drawCircle(cxp2, crownBaseY - chh * 0.32f, tile * 0.045f, p)
            }
        }

        // v4.15：机械师炮台——程序化绘制（三角底座 + 炮身 + 转向炮管 + 存续环）
        if (game.turretActive() && game.state == Game.STATE_PLAYING) {
            val tcx = px(game.turretFx); val tcy = py(game.turretFy)
            p.color = Color.argb(70, 0, 0, 0)
            ovalRect.set(tcx - tile * 0.34f, tcy + tile * 0.22f, tcx + tile * 0.34f, tcy + tile * 0.40f)
            canvas.drawOval(ovalRect, p)
            // 三角支架
            p.color = Color.rgb(90, 96, 110); p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.07f
            canvas.drawLine(tcx, tcy - tile * 0.05f, tcx - tile * 0.30f, tcy + tile * 0.34f, p)
            canvas.drawLine(tcx, tcy - tile * 0.05f, tcx + tile * 0.30f, tcy + tile * 0.34f, p)
            canvas.drawLine(tcx, tcy - tile * 0.05f, tcx, tcy + tile * 0.36f, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
            // 炮身（铜钢圆座）+ 炮管（随 turretAngle 转向）
            p.color = Color.rgb(150, 110, 70)
            canvas.drawCircle(tcx, tcy - tile * 0.12f, tile * 0.26f, p)
            p.color = Color.rgb(196, 150, 92)
            canvas.drawCircle(tcx, tcy - tile * 0.16f, tile * 0.19f, p)
            val ba = game.turretAngle
            p.color = Color.rgb(70, 76, 92); p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.13f
            p.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(tcx, tcy - tile * 0.16f,
                tcx + kotlin.math.cos(ba) * tile * 0.52f, tcy - tile * 0.16f + kotlin.math.sin(ba) * tile * 0.52f, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f; p.strokeCap = Paint.Cap.BUTT
            p.color = Color.rgb(255, 205, 110)
            canvas.drawCircle(tcx, tcy - tile * 0.16f, tile * 0.07f, p)
            // 存续环（橙弧，满圈 = 刚部署）
            p.color = Color.argb(220, 255, 180, 80)
            p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.05f
            tmpRect.set(tcx - tile * 0.40f, tcy - tile * 0.56f, tcx + tile * 0.40f, tcy + tile * 0.24f)
            canvas.drawArc(tmpRect, -90f, 360f * (game.turretT / game.turretMaxT).coerceIn(0f, 1f), false, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
        }

        // 近战挥砍弧
        if (game.swingT > 0f) {
            val rangeTiles = when (game.weapon.type) {
                Game.WP_GREATSWORD -> 2.55f
                Game.WP_SPEAR -> Game.SPEAR_RANGE + 0.25f   // v1.12 战矛
                else -> Game.MELEE_RANGE + 0.25f
            }
            val arcHalf = when (game.weapon.type) {
                Game.WP_GREATSWORD -> 1.7f
                Game.WP_SPEAR -> Game.SPEAR_ARC             // v1.12 战矛
                else -> Game.MELEE_ARC
            }
            val a0 = Math.toDegrees(game.swingAngle - arcHalf.toDouble()).toFloat()
            val sweep = Math.toDegrees((arcHalf * 2).toDouble()).toFloat()
            val rr = tile * rangeTiles
            tmpRect.set(px(game.fx) - rr, py(game.fy) - rr, px(game.fx) + rr, py(game.fy) + rr)
            p.color = Color.argb(110, 255, 240, 190)
            canvas.drawArc(tmpRect, a0, sweep, true, p)
        }

        // v4.21：英雄脚下金色标记环——怪群/贴花里一眼锁定自己（省电档静态环，
        // 其余档位呼吸脉动）；画在本体之前，精灵与矢量兜底两路共用
        run {
            val hx = px(game.fx); val hy = py(game.fy) + tile * 0.40f
            val pulse = if (game.perfTier >= Perf.TIER_SAVER) 0f else 0.035f * sin(animT * 4.5f)
            p.color = Color.argb(36, 216, 178, 96)
            ovalRect.set(hx - tile * (0.40f + pulse), hy - tile * 0.13f,
                hx + tile * (0.40f + pulse), hy + tile * 0.13f)
            canvas.drawOval(ovalRect, p)
            p.color = Color.argb(175, 226, 192, 116)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.032f
            canvas.drawOval(ovalRect, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        // 玩家（v1.7.2 像素精灵优先，回退 drawPlayerFigure 矢量四职业造型）
        val blink = (game.invulnT > 0f || game.rollT > 0f) &&
            ((System.nanoTime() / 90_000_000L) % 2L == 0L)
        if (!spritesReady || !drawPlayerSprite(canvas, px(game.fx), py(game.fy), tile, animT, blink)) {
            drawPlayerFigure(canvas, px(game.fx), py(game.fy), tile, animT, blink)
        }
        // 骑士圣盾 / 游侠爆发光环
        if (game.shieldT > 0f) {
            p.color = Color.argb(220, 130, 220, 255)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.07f
            canvas.drawCircle(px(game.fx), py(game.fy), tile * 0.56f, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        if (game.burstT > 0f) {
            p.color = Color.argb(140, 216, 178, 96)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.06f
            canvas.drawCircle(px(game.fx), py(game.fy), tile * 0.54f, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        // v4.28：技能释放光圈——脚下椭圆环扩散（前 30% 蓄势收缩、后扩散淡出）
        if (game.skillCastT > 0f) {
            val prog = 1f - game.skillCastT / Game.SKILL_CAST_TIME
            val rr = tile * (0.42f + 1.0f * prog)  // v4.32 光圈加大
            val a = (245 * (1f - prog)).toInt().coerceIn(0, 245)
            val col = game.skillCastColor
            p.color = Color.argb(a, Color.red(col), Color.green(col), Color.blue(col))
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.10f * (1f - prog * 0.6f)  // v4.32 光圈加粗
            ovalRect.set(px(game.fx) - rr, py(game.fy) + tile * 0.40f - rr * 0.34f,
                px(game.fx) + rr, py(game.fy) + tile * 0.40f + rr * 0.34f)
            canvas.drawOval(ovalRect, p)
            // v4.32 白芯内环（评审团：光圈弱）
            p.color = Color.argb((a * 0.75f).toInt(), 255, 255, 255)
            p.strokeWidth = tile * 0.035f
            val rr2 = rr * 0.82f
            ovalRect.set(px(game.fx) - rr2, py(game.fy) + tile * 0.40f - rr2 * 0.34f,
                px(game.fx) + rr2, py(game.fy) + tile * 0.40f + rr2 * 0.34f)
            canvas.drawOval(ovalRect, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        // v4.28：Boss 阶段脉冲环（半血/狂暴扩散红环+内环）
        if (game.bossPhaseT > 0f) {
            val prog = 1f - game.bossPhaseT / Game.BOSS_PHASE_TIME
            for (ring in 0..1) {
                val rp = (prog - ring * 0.18f).coerceIn(0f, 1f)
                if (rp <= 0f) continue
                val rr = tile * (0.6f + 2.6f * rp)
                p.color = Color.argb((210 * (1f - rp)).toInt(), 255, 64, 48)
                p.style = Paint.Style.STROKE
                p.strokeWidth = tile * 0.09f * (1f - rp * 0.7f)
                canvas.drawCircle(px(game.bossPhaseX), py(game.bossPhaseY), rr, p)
            }
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        // v3.25：蓄能重炮蓄力环（炽橙弧随蓄力长满，满蓄转金）
        if (game.chargeT > 0f) {
            val cfrac = (game.chargeT / Game.CHARGE_TIME).coerceIn(0f, 1f)
            p.color = if (cfrac >= 0.99f) Color.argb(235, 255, 215, 94) else Color.argb(215, 255, 120, 70)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.06f
            val crr = tile * 0.62f
            tmpRect.set(px(game.fx) - crr, py(game.fy) - crr, px(game.fx) + crr, py(game.fy) + crr)
            canvas.drawArc(tmpRect, -90f, 360f * cfrac, false, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        // v1.14：疾风风线（程序化短流线，与金圈同金色系；alpha 按寿命正弦淡入淡出，
        // 线身沿移动方向、主体拖在出生点身后；纯 Canvas 绘制，无素材）
        if (game.windStreaks.isNotEmpty()) {
            p.style = Paint.Style.STROKE
            p.strokeCap = Paint.Cap.ROUND
            p.strokeWidth = tile * 0.05f
            for (s in game.windStreaks) {
                val frac = (s.life / s.maxLife).coerceIn(0f, 1f)
                val a = (Math.sin(frac * Math.PI) * 175).toInt().coerceIn(0, 175)
                // v2.3：颜色取实例自带色（疾风金 / 影袭深紫），alpha 仍按寿命淡入淡出
                p.color = Color.argb(a, Color.red(s.color), Color.green(s.color), Color.blue(s.color))
                val cxp = px(s.fx); val cyp = py(s.fy)
                val dxl = Math.cos(s.angle.toDouble()).toFloat() * tile * s.len
                val dyl = Math.sin(s.angle.toDouble()).toFloat() * tile * s.len
                canvas.drawLine(cxp - dxl, cyp - dyl, cxp + dxl * 0.3f, cyp + dyl * 0.3f, p)
            }
            p.strokeCap = Paint.Cap.BUTT
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        // 复活币标记
        if (game.reviveCoin) {
            textPaint.textSize = tile * 0.34f
            canvas.drawText("🪙", px(game.fx) + tile * 0.42f, py(game.fy) - tile * 0.3f, textPaint)
        }

        // 粒子
        for (pt in game.particles) {
            if (!inView(pt.fx, pt.fy, 1f)) continue
            val a = (pt.life / pt.maxLife * 255).toInt().coerceIn(0, 255)
            p.color = (pt.color and 0x00FFFFFF) or (a shl 24)
            // v4.28：粒子改方形像素块（与场景同粒度语言，旧版圆点偏现代）
            val ps = maxOf(2f, tile * pt.size * 2f)
            canvas.drawRect(px(pt.fx) - ps / 2, py(pt.fy) - ps / 2,
                px(pt.fx) + ps / 2, py(pt.fy) + ps / 2, p)
        }

        // v1.9 序列帧特效（pixelfx）：跟随型特效取玩家当前位置，其余在生成点播放
        for (a in game.fxAnims) {
            val wx = if (a.follow) game.fx else a.x
            val wy = if (a.follow) game.fy else a.y
            if (!inView(wx, wy, 2.5f)) continue
            fxPlayer.draw(canvas, a, tile, wx, wy)
        }

        // 飘字（v3.20 分档字号；v4.28 出生弹跳缩放+深描边，暴击金字放大最醒目）
        // v4.77 信息降噪：同屏绘制上限 20，big 全保留、小字只留最新（UiLogic 纯函数选）
        val floaterIdx = if (game.floaters.size <= UiLogic.MAX_FLOATERS_DRAWN) game.floaters.indices
            else UiLogic.floaterDrawIndices(game.floaters.map { it.big || it.tier == Game.DMG_TIER_CRIT })   // v4.77 审查P2：未超上限零分配
        for (fi in floaterIdx) { val f = game.floaters[fi]
            val a = minOf(255, (f.life / 0.7f * 255).toInt()).coerceIn(0, 255)
            val ageFrac = if (f.maxLife > 0f) (1f - f.life / f.maxLife).coerceIn(0f, 1f) else 1f
            val pop = Game.floaterPopScale(ageFrac, f.tier, f.big)
            textPaint.textSize = tile * pop * when {
                f.tier == Game.DMG_TIER_CRIT -> 0.62f
                f.tier == Game.DMG_TIER_HEAVY -> 0.52f
                f.big -> 0.55f
                else -> 0.44f
            }
            textPaint.isFakeBoldText = true
            val tx = px(f.fx); val ty = py(f.fy)
            val ow = maxOf(1.5f, tile * 0.035f)
            textPaint.color = Color.argb(a, 16, 10, 6)
            canvas.drawText(f.text, tx - ow, ty, textPaint)
            canvas.drawText(f.text, tx + ow, ty, textPaint)
            canvas.drawText(f.text, tx, ty - ow, textPaint)
            canvas.drawText(f.text, tx, ty + ow, textPaint)
            textPaint.color = (f.color and 0x00FFFFFF) or (a shl 24)
            canvas.drawText(f.text, tx, ty, textPaint)
            textPaint.isFakeBoldText = false
        }

        // v2.5：迷雾变异——玩家周围一圈清晰、向外渐暗的光照罩（世界坐标内绘制，
        // 罩外约 92% 压暗：怪与地形只剩轮廓，纯视觉不改任何判定）。清晰半径
        // FOG_CLEAR_TILES ≈ 常态参照 4.5 格 ×0.65（缩小约 35%），渐暗到 FOG_FADE_TILES 封顶。
        if (game.floorMutation == Game.MUT_FOG) {
            val cxp = px(game.fx); val cyp = py(game.fy)
            val fadeR = tile * Game.FOG_FADE_TILES
            fogPaint.shader = cachedRadialGradient(200, cxp, cyp, fadeR,
                { intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(235, 5, 5, 12)) },
                fogStops)
            canvas.drawRect(camX - tile, camY - tile,
                camX + width + tile, camY + height + tile, fogPaint)
            fogPaint.shader = null
        }

        // v4.23 强光影核心 (三模型共识): 世界暗罩——以主角为中心全亮区向外渐暗。
        // v4.27 共识微调（不推翻强光影）：边缘 alpha 185→158（约降 11 个百分点）、
        // 中段 118→96、全亮半径 0.45→0.50（3.0 格），暗部敌人/掉落辨识提升。
        // 画在实体之后: 远处怪/地形沉入黑暗, 焦点锁主角周围; HUD/小地图在restore后不受影响。
        run {
            val saver = game.perfTier >= Perf.TIER_SAVER
            val cxp = px(game.fx); val cyp = py(game.fy)
            val darkR = tile * 6.0f
            // v4.34：省电暗罩向流畅收敛（边缘 118→132、中段 70→82）
            fogPaint.shader = cachedRadialGradient(300 + if (saver) 1 else 0, cxp, cyp, darkR,
                { intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT,
                    Color.argb(if (saver) 82 else 96, 4, 3, 6),
                    Color.argb(if (saver) 140 else 158, 3, 2, 5)) }, // v4.36 省电暗罩边缘加深提对比
                darkStops)
            canvas.drawRect(camX - tile, camY - tile,
                camX + width + tile, camY + height + tile, fogPaint)
            fogPaint.shader = null
        }

        canvas.restore()

        // v4.22：屏幕暗角（vignette）——以主角为光心向边缘渐暗，远离光源的
        // 房间自然沉下去；省电档保留静态弱暗角。画在小地图/HUD 之下不压 UI。
        run {
            val saver = game.perfTier >= Perf.TIER_SAVER
            val cxp = px(game.fx) - camX; val cyp = py(game.fy) - camY
            val vr = maxOf(width, height) * 0.74f
            // v4.27：暗角同步降约 11 个百分点（205→178/120→100），与暗罩同口径
            // v4.34：省电暗角向流畅收敛（边缘 128→148、中段 66→80）
            fogPaint.shader = cachedRadialGradient(400 + if (saver) 1 else 0, cxp, cyp, vr,
                { intArrayOf(Color.TRANSPARENT,
                    Color.argb(if (saver) 80 else 100, 5, 4, 9),
                    Color.argb(if (saver) 148 else 178, 3, 3, 7)) },
                vigStops)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fogPaint)
            fogPaint.shader = null
            // 漂浮尘埃（克制：22 粒慢漂；v4.34 省电保留 8 粒不再全关）
            if (game.state == Game.STATE_PLAYING) {
                p.color = Color.argb(34, 255, 238, 210)
                for (i in 0 until if (saver) 8 else 22) {
                    val seedX = (i * 173 % 997) / 997f
                    val seedY = (i * 271 % 991) / 991f
                    val dxp = ((seedX + animT * 0.006f * (1 + i % 3)) % 1f) * width
                    val dyp = ((seedY + 0.012f * sin(animT * 0.5f + i * 1.7f)) % 1f) * height
                    canvas.drawCircle(dxp, dyp, 1.4f + (i % 3) * 0.7f, p)
                }
            }
        }

        // v4.21：小地图（MapUi 几何，点按展开大地图）；大地图在最上层绘制
        drawMinimap(canvas, animT)

        // v3.8：Boss 大血条（屏幕下方中央；结束遮罩之下，结算时不抢戏）
        if (game.state == Game.STATE_PLAYING) drawBossBar(canvas, animT)
        if (game.state == Game.STATE_PLAYING) { drawCombo(canvas); drawLockedRemaining(canvas) }   // v4.2 连击 / v4.35 残敌

        // v3.20：屏幕级反馈层（受击方向红弧 / 低血红晕 / 出口箭头）
        if (game.state == Game.STATE_PLAYING) drawScreenFx(canvas, tile, animT, camX, camY)
        if (game.state == Game.STATE_PLAYING) drawGuide(canvas)   // v4.30 新手引导（模态地图下不画）
        if (game.state == Game.STATE_PLAYING) drawBigMap(canvas, animT)   // v4.21

        // 结束遮罩
        if (game.state != Game.STATE_PLAYING) {
            p.color = Color.argb(190, 8, 6, 14)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
            textPaint.color = if (game.state == Game.STATE_VICTORY) Color.rgb(245, 197, 66) else Color.rgb(224, 80, 80)
            textPaint.textSize = tile * 1.15f
            textPaint.isFakeBoldText = true
            val title = if (game.state == Game.STATE_VICTORY) "🎉 通关！" else "💀 你倒下了"
            canvas.drawText(title, width / 2f, height / 2f - tile * 0.4f, textPaint)
            textPaint.isFakeBoldText = false
            textPaint.color = Color.WHITE
            textPaint.textSize = tile * 0.52f
            canvas.drawText("到达第 ${game.floor} 层 · 击杀 ${game.kills} · 金币 ${game.gold}",
                width / 2f, height / 2f + tile * 0.5f, textPaint)
        }
    }


    // ---------- 矢量造型绘制小工具（复用 Paint/Path/RectF，onDraw 不新建大对象） ----------
    private fun tinted(color: Int): Int {
        if (drawAlpha >= 255) return color
        val a = (android.graphics.Color.alpha(color) * drawAlpha / 255).coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }
    private fun fillCircle(c: Canvas, x: Float, y: Float, r: Float, color: Int) {
        if (r <= 0f) return
        p.color = tinted(color); c.drawCircle(x, y, r, p)
    }
    private fun fillOval(c: Canvas, x: Float, y: Float, rx: Float, ry: Float, color: Int) {
        p.color = tinted(color); ovalRect.set(x - rx, y - ry, x + rx, y + ry); c.drawOval(ovalRect, p)
    }
    private fun strokeCircle(c: Canvas, x: Float, y: Float, r: Float, color: Int, w: Float) {
        p.color = tinted(color); p.style = Paint.Style.STROKE; p.strokeWidth = w
        c.drawCircle(x, y, r, p); p.style = Paint.Style.FILL; p.strokeWidth = 1f
    }
    private fun strokeOval(c: Canvas, x: Float, y: Float, rx: Float, ry: Float, color: Int, w: Float) {
        p.color = tinted(color); p.style = Paint.Style.STROKE; p.strokeWidth = w
        ovalRect.set(x - rx, y - ry, x + rx, y + ry); c.drawOval(ovalRect, p)
        p.style = Paint.Style.FILL; p.strokeWidth = 1f
    }
    private fun fillRoundRect(c: Canvas, l: Float, t: Float, r: Float, b: Float, rad: Float, color: Int) {
        p.color = tinted(color); ovalRect.set(l, t, r, b); c.drawRoundRect(ovalRect, rad, rad, p)
    }
    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, w: Float) {
        p.color = tinted(color); p.strokeWidth = w; p.strokeCap = Paint.Cap.ROUND
        c.drawLine(x1, y1, x2, y2, p); p.strokeWidth = 1f; p.strokeCap = Paint.Cap.BUTT
    }
    private fun poly(c: Canvas, pts: FloatArray, color: Int) {
        if (pts.size < 4) return
        drawPath.reset(); drawPath.moveTo(pts[0], pts[1])
        var i = 2; while (i + 1 < pts.size) { drawPath.lineTo(pts[i], pts[i + 1]); i += 2 }
        drawPath.close(); p.color = tinted(color); c.drawPath(drawPath, p)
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
    private fun drawEyes(c: Canvas, cx: Float, cy: Float, lookX: Float, lookY: Float,
                         spacing: Float, eyeR: Float, pupil: Int = android.graphics.Color.rgb(24, 18, 30)) {
        fillCircle(c, cx - spacing, cy, eyeR, android.graphics.Color.WHITE)
        fillCircle(c, cx + spacing, cy, eyeR, android.graphics.Color.WHITE)
        fillCircle(c, cx - spacing + lookX * eyeR * 0.45f, cy + lookY * eyeR * 0.45f, eyeR * 0.55f, pupil)
        fillCircle(c, cx + spacing + lookX * eyeR * 0.45f, cy + lookY * eyeR * 0.45f, eyeR * 0.55f, pupil)
    }

    // ---------- v3.8：地面掉落真图标（废弃「彩盘+单字/emoji」） ----------

    // v3.9：绘制实现已抽到 DropIcons（与背包面板共用同一套矢量图标），此处只作委托——
    // 原实现经 tinted() 乘 drawAlpha，而掉落图标绘制时 drawAlpha 恒 255，行为逐值不变。
    private fun drawDropFrame(c: Canvas, cx: Float, cy: Float, s: Float, rarity: Int, setId: Int, animT: Float) =
        DropIcons.drawFrame(c, cx, cy, s, rarity, setId, animT)

    private fun drawArmorShape(c: Canvas, cx: Float, cy: Float, s: Float, slot: Int,
                               rarity: Int = 2, setId: Int = -1, forgeLv: Int = 0) =
        DropIcons.drawArmorShape(c, cx, cy, s, slot, rarity, setId, forgeLv)

    private fun drawWeaponShape(c: Canvas, cx: Float, cy: Float, s: Float, type: Int, rarity: Int = 2) =
        DropIcons.drawWeaponShape(c, cx, cy, s, type, rarity)

    // ---------- v3.15：药剂瓶形（地面掉落与喝药长按选单共用） ----------

    /** 药剂种类色：大药水=金、狂暴=红、护盾=蓝（非法种类回退普通药水红）。 */
    private fun elixirColor(kind: Int): Int = when (kind) {
        Game.ELIX_BIG -> Color.rgb(245, 197, 66)
        Game.ELIX_RAGE -> Color.rgb(255, 92, 60)
        Game.ELIX_SHIELD -> Color.rgb(96, 178, 255)
        else -> Color.rgb(232, 84, 84)
    }

    /** 矢量药瓶：圆肚 + 短颈 + 瓶口，深色描边 + 左上高光点。(cx, cy) 为瓶身中心，s 为瓶高。 */
    private fun drawFlaskShape(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        val bodyR = s * 0.34f
        val bodyCy = cy + s * 0.14f
        val ow = s * 0.045f   // 描边外扩（GameView 无 dp()，按瓶高比例取）
        p.alpha = 255
        p.style = Paint.Style.FILL
        p.color = UiKit.strokeDark
        c.drawCircle(cx, bodyCy, bodyR + ow, p)
        c.drawRect(cx - s * 0.13f - ow, cy - s * 0.42f, cx + s * 0.13f + ow, bodyCy, p)
        p.color = color
        c.drawCircle(cx, bodyCy, bodyR, p)
        c.drawRect(cx - s * 0.13f, cy - s * 0.40f, cx + s * 0.13f, bodyCy, p)
        p.color = UiKit.strokeDark
        c.drawRect(cx - s * 0.17f, cy - s * 0.50f, cx + s * 0.17f, cy - s * 0.38f, p)
        p.color = Color.argb(150, 255, 255, 255)
        c.drawRect(cx - bodyR * 0.55f, bodyCy - bodyR * 0.45f, cx - bodyR * 0.15f, bodyCy - bodyR * 0.05f, p)
        p.color = Color.WHITE
    }

    /** v3.10：地面装备临期闪烁——剩余寿命进入 DROP_BLINK_WINDOW（15 秒）时，用
     *  saveLayerAlpha 把整段图标绘制包进一层 alpha 脉冲（约 45–255 间正弦摆动）；
     *  返回 true 表示已开层，调用方画完须 canvas.restore()。不在窗口内返回 false。 */
    private fun beginDropBlink(c: Canvas, item: Game.Item, cx: Float, cy: Float, s: Float, animT: Float): Boolean {
        val lt = item.lifeT
        if (lt < 0f || lt > Game.DROP_BLINK_WINDOW) return false
        val alpha = (150 + 105 * sin(animT * 9f)).toInt().coerceIn(45, 255)
        c.saveLayerAlpha(RectF(cx - s, cy - s, cx + s, cy + s), alpha)
        return true
    }

    // ---------- 玩家四职业造型 ----------
    private fun drawPlayerFigure(c: Canvas, cx: Float, cyGround: Float, tile: Float, animT: Float, blink: Boolean) {
        val r = tile * 0.46f
        val a = game.faceAngle
        val fx = cos(a).toFloat(); val fy = sin(a).toFloat()
        val pxn = -fy; val pyn = fx
        val bob = sin(animT * 3.1f) * tile * 0.014f
        val cy = cyGround + bob
        fillOval(c, cx, cyGround + r * 0.86f, r * 0.92f, r * 0.30f, android.graphics.Color.argb(70, 0, 0, 0))
        drawAlpha = if (blink) 105 else 255
        val headY = cy - r * 0.52f; val headR = r * 0.46f
        when (game.character) {
            Game.CHAR_KNIGHT -> {
                // 躯干：蓝金铠甲 + 腰带 + 靴
                fillOval(c, cx - r * 0.26f, cy + r * 0.88f, r * 0.20f, r * 0.12f, android.graphics.Color.rgb(52, 40, 34))
                fillOval(c, cx + r * 0.26f, cy + r * 0.88f, r * 0.20f, r * 0.12f, android.graphics.Color.rgb(52, 40, 34))
                fillRoundRect(c, cx - r * 0.54f, cy - r * 0.22f, cx + r * 0.54f, cy + r * 0.82f, r * 0.22f, android.graphics.Color.rgb(43, 78, 162))
                line(c, cx, cy - r * 0.18f, cx, cy + r * 0.55f, android.graphics.Color.rgb(245, 197, 66), r * 0.10f)
                fillRoundRect(c, cx - r * 0.54f, cy + r * 0.52f, cx + r * 0.54f, cy + r * 0.70f, r * 0.06f, android.graphics.Color.rgb(110, 74, 36))
                // 盾牌（背向手一侧，带十字纹）
                val sx = cx - pxn * r * 0.78f; val sy = cy + r * 0.22f
                poly(c, floatArrayOf(sx - r * 0.34f, sy - r * 0.48f, sx + r * 0.34f, sy - r * 0.48f,
                    sx + r * 0.34f, sy + r * 0.18f, sx, sy + r * 0.58f, sx - r * 0.34f, sy + r * 0.18f),
                    android.graphics.Color.rgb(168, 178, 196))
                line(c, sx, sy - r * 0.38f, sx, sy + r * 0.34f, android.graphics.Color.rgb(196, 48, 48), r * 0.13f)
                line(c, sx - r * 0.22f, sy - r * 0.12f, sx + r * 0.22f, sy - r * 0.12f, android.graphics.Color.rgb(196, 48, 48), r * 0.13f)
                // 头：银盔 + 红羽缨 + 面甲缝
                fillOval(c, cx - fx * r * 0.34f, headY - headR * 0.78f, headR * 0.34f, headR * 0.20f, android.graphics.Color.rgb(214, 48, 49))
                fillOval(c, cx, headY - headR * 0.92f, headR * 0.42f, headR * 0.24f, android.graphics.Color.rgb(230, 64, 60))
                fillCircle(c, cx, headY, headR, android.graphics.Color.rgb(198, 206, 220))
                fillRoundRect(c, cx - headR * 1.02f, headY + headR * 0.05f, cx + headR * 1.02f, headR * 0.30f + headY, headR * 0.10f, android.graphics.Color.rgb(150, 158, 176))
                fillRoundRect(c, cx - headR * 0.72f, headY - headR * 0.18f, cx + headR * 0.72f, headY + headR * 0.16f, headR * 0.14f, android.graphics.Color.rgb(38, 34, 48))
                fillCircle(c, cx - headR * 0.36f + fx * 2f, headY, headR * 0.10f, android.graphics.Color.rgb(255, 240, 190))
                fillCircle(c, cx + headR * 0.36f + fx * 2f, headY, headR * 0.10f, android.graphics.Color.rgb(255, 240, 190))
                line(c, cx, headY + headR * 0.16f, cx, headY + headR * 0.78f, android.graphics.Color.rgb(120, 128, 146), r * 0.09f)
                // 剑（朝向侧手持）
                val hx = cx + fx * r * 0.55f + pxn * r * 0.42f; val hy = cy + r * 0.28f + fy * r * 0.55f + pyn * r * 0.42f
                c.save(); c.translate(hx, hy); c.rotate(Math.toDegrees(a.toDouble()).toFloat())
                poly(c, floatArrayOf(-r * 0.10f, 0f, r * 0.72f, -r * 0.10f, r * 0.95f, 0f, r * 0.72f, r * 0.10f, -r * 0.10f, 0f), android.graphics.Color.rgb(226, 232, 242))
                line(c, 0f, -r * 0.22f, 0f, r * 0.22f, android.graphics.Color.rgb(245, 197, 66), r * 0.10f)
                line(c, -r * 0.28f, 0f, 0f, 0f, android.graphics.Color.rgb(110, 74, 36), r * 0.12f)
                c.restore()
            }
            Game.CHAR_RANGER -> {
                // 斗篷 + 躯干
                poly(c, floatArrayOf(cx - r * 0.62f, cy + r * 0.92f, cx - r * 0.34f, cy - r * 0.30f,
                    cx + r * 0.40f, cy - r * 0.30f, cx + r * 0.70f, cy + r * 0.92f), android.graphics.Color.rgb(34, 96, 52))
                fillRoundRect(c, cx - r * 0.46f, cy - r * 0.20f, cx + r * 0.46f, cy + r * 0.80f, r * 0.20f, android.graphics.Color.rgb(74, 128, 62))
                line(c, cx - r * 0.40f, cy + r * 0.42f, cx + r * 0.40f, cy + r * 0.42f, android.graphics.Color.rgb(110, 74, 36), r * 0.12f)
                // 背上箭筒（弓的反侧）
                val qx = cx - pxn * r * 0.62f - fx * r * 0.18f; val qy = cy - r * 0.05f
                c.save(); c.translate(qx, qy); c.rotate(28f)
                fillRoundRect(c, -r * 0.14f, -r * 0.34f, r * 0.14f, r * 0.40f, r * 0.08f, android.graphics.Color.rgb(128, 88, 46))
                line(c, -r * 0.08f, -r * 0.34f, -r * 0.16f, -r * 0.62f, android.graphics.Color.rgb(220, 220, 210), r * 0.06f)
                line(c, r * 0.08f, -r * 0.34f, r * 0.18f, -r * 0.60f, android.graphics.Color.rgb(220, 220, 210), r * 0.06f)
                c.restore()
                // 尖兜帽 + 脸
                fillCircle(c, cx, headY, headR * 1.08f, android.graphics.Color.rgb(40, 112, 58))
                poly(c, floatArrayOf(cx - headR * 0.72f, headY - headR * 0.55f, cx + headR * 0.10f, headY - headR * 1.42f,
                    cx + headR * 0.78f, headY - headR * 0.50f, cx, headY - headR * 0.95f), android.graphics.Color.rgb(40, 112, 58))
                fillCircle(c, cx + fx * headR * 0.10f, headY + headR * 0.12f, headR * 0.78f, android.graphics.Color.rgb(240, 200, 160))
                drawEyes(c, cx + fx * headR * 0.12f, headY + headR * 0.05f, fx, fy, headR * 0.34f, headR * 0.15f)
                // 弓（朝向侧）+ 弦 + 箭
                val hx = cx + fx * r * 0.72f; val hy = cy + r * 0.18f + fy * r * 0.72f
                c.save(); c.translate(hx, hy); c.rotate(Math.toDegrees(a.toDouble()).toFloat())
                p.color = tinted(android.graphics.Color.rgb(128, 88, 46)); p.style = Paint.Style.STROKE; p.strokeWidth = r * 0.11f
                ovalRect.set(-r * 0.28f, -r * 0.78f, r * 0.28f, r * 0.78f); c.drawArc(ovalRect, -72f, 144f, false, p)
                p.style = Paint.Style.FILL; p.strokeWidth = 1f
                line(c, r * 0.24f, -r * 0.72f, r * 0.24f, r * 0.72f, android.graphics.Color.rgb(235, 235, 225), r * 0.045f)
                line(c, -r * 0.30f, 0f, r * 0.62f, 0f, android.graphics.Color.rgb(220, 200, 160), r * 0.07f)
                poly(c, floatArrayOf(r * 0.62f, -r * 0.11f, r * 0.88f, 0f, r * 0.62f, r * 0.11f), android.graphics.Color.rgb(226, 232, 242))
                c.restore()
            }
            Game.CHAR_ASSASSIN -> {
                // v2.3 矢量兜底：深紫黑斗篷 + 兜帽遮面 + 短匕（与精灵染色变体同色系）
                poly(c, floatArrayOf(cx - r * 0.60f, cy + r * 0.92f, cx - r * 0.36f, cy - r * 0.28f,
                    cx + r * 0.38f, cy - r * 0.28f, cx + r * 0.66f, cy + r * 0.92f), android.graphics.Color.rgb(43, 34, 66))
                fillRoundRect(c, cx - r * 0.44f, cy - r * 0.18f, cx + r * 0.44f, cy + r * 0.78f, r * 0.20f, android.graphics.Color.rgb(56, 44, 84))
                line(c, cx - r * 0.38f, cy + r * 0.40f, cx + r * 0.38f, cy + r * 0.40f, android.graphics.Color.rgb(110, 79, 163), r * 0.11f)
                // 兜帽 + 阴影脸（只露一双眼）
                fillCircle(c, cx, headY, headR * 1.10f, android.graphics.Color.rgb(38, 30, 58))
                poly(c, floatArrayOf(cx - headR * 0.74f, headY - headR * 0.50f, cx + headR * 0.06f, headY - headR * 1.40f,
                    cx + headR * 0.80f, headY - headR * 0.46f, cx, headY - headR * 0.92f), android.graphics.Color.rgb(38, 30, 58))
                fillCircle(c, cx + fx * headR * 0.10f, headY + headR * 0.14f, headR * 0.76f, android.graphics.Color.rgb(24, 20, 36))
                fillCircle(c, cx - headR * 0.30f + fx * 2f, headY + headR * 0.08f, headR * 0.09f, android.graphics.Color.rgb(200, 170, 255))
                fillCircle(c, cx + headR * 0.30f + fx * 2f, headY + headR * 0.08f, headR * 0.09f, android.graphics.Color.rgb(200, 170, 255))
                // 短匕（朝向侧手持，短而亮）
                val hx = cx + fx * r * 0.58f + pxn * r * 0.40f; val hy = cy + r * 0.26f + fy * r * 0.58f + pyn * r * 0.40f
                c.save(); c.translate(hx, hy); c.rotate(Math.toDegrees(a.toDouble()).toFloat())
                poly(c, floatArrayOf(-r * 0.06f, 0f, r * 0.42f, -r * 0.08f, r * 0.58f, 0f, r * 0.42f, r * 0.08f, -r * 0.06f, 0f), android.graphics.Color.rgb(226, 232, 242))
                line(c, -r * 0.22f, 0f, 0f, 0f, android.graphics.Color.rgb(60, 48, 84), r * 0.12f)
                c.restore()
            }
            Game.CHAR_SUMMONER -> {
                // v3.5 矢量兜底：青灰长袍 + 兜帽苍白脸 + 手中魂火（与精灵 elf_f 青灰染色同色系）
                poly(c, floatArrayOf(cx - r * 0.70f, cy + r * 0.92f, cx - r * 0.34f, cy - r * 0.26f,
                    cx + r * 0.34f, cy - r * 0.26f, cx + r * 0.70f, cy + r * 0.92f), android.graphics.Color.rgb(74, 96, 102))
                line(c, cx, cy - r * 0.18f, cx, cy + r * 0.84f, android.graphics.Color.rgb(140, 220, 200), r * 0.08f)
                // 兜帽 + 苍白脸（眼窝幽光）
                fillCircle(c, cx, headY, headR * 1.08f, android.graphics.Color.rgb(58, 78, 84))
                fillCircle(c, cx + fx * headR * 0.10f, headY + headR * 0.12f, headR * 0.76f, android.graphics.Color.rgb(216, 224, 218))
                fillCircle(c, cx - headR * 0.30f + fx * 2f, headY + headR * 0.06f, headR * 0.10f, android.graphics.Color.rgb(64, 200, 170))
                fillCircle(c, cx + headR * 0.30f + fx * 2f, headY + headR * 0.06f, headR * 0.10f, android.graphics.Color.rgb(64, 200, 170))
                // 魂火（朝向侧手托一团青火）
                val hx = cx + fx * r * 0.62f + pxn * r * 0.40f; val hy = cy + r * 0.16f + fy * r * 0.62f + pyn * r * 0.40f
                fillCircle(c, hx, hy, r * 0.20f, android.graphics.Color.argb(150, 110, 235, 205))
                fillCircle(c, hx, hy - r * 0.05f, r * 0.11f, android.graphics.Color.rgb(190, 255, 235))
            }
            Game.CHAR_ALCHEMIST -> {
                // v3.23 矢量兜底：橄榄长袍 + 皮围裙 + 头巾，黄铜绿系（与精灵 wizzard_m 行
                // 黄铜绿染色同色系）；朝向侧手持一只冒泡的炼金瓶、背侧斜挎药剂带
                poly(c, floatArrayOf(cx - r * 0.68f, cy + r * 0.92f, cx - r * 0.34f, cy - r * 0.26f,
                    cx + r * 0.34f, cy - r * 0.26f, cx + r * 0.68f, cy + r * 0.92f), android.graphics.Color.rgb(106, 116, 52))
                // 皮围裙（胸前一块深褐）
                poly(c, floatArrayOf(cx - r * 0.30f, cy + r * 0.02f, cx + r * 0.30f, cy + r * 0.02f,
                    cx + r * 0.38f, cy + r * 0.80f, cx - r * 0.38f, cy + r * 0.80f), android.graphics.Color.rgb(110, 74, 36))
                // 药剂带（背侧斜挎，三只小瓶）
                val bx = cx - pxn * r * 0.52f; val by = cy + r * 0.30f
                line(c, bx - r * 0.16f, by - r * 0.30f, bx + r * 0.16f, by + r * 0.30f, android.graphics.Color.rgb(74, 50, 26), r * 0.13f)
                fillCircle(c, bx - r * 0.10f, by - r * 0.08f, r * 0.09f, android.graphics.Color.rgb(255, 138, 59))
                fillCircle(c, bx + r * 0.02f, by + r * 0.06f, r * 0.09f, android.graphics.Color.rgb(158, 216, 255))
                fillCircle(c, bx + r * 0.13f, by + r * 0.19f, r * 0.09f, android.graphics.Color.rgb(123, 227, 130))
                // 头巾 + 脸
                fillCircle(c, cx + fx * headR * 0.08f, headY + headR * 0.10f, headR * 0.80f, android.graphics.Color.rgb(240, 200, 160))
                poly(c, floatArrayOf(cx - headR * 1.02f, headY - headR * 0.30f, cx + headR * 1.02f, headY - headR * 0.30f,
                    cx + headR * 0.62f, headY - headR * 0.95f, cx - headR * 0.55f, headY - headR * 0.98f), android.graphics.Color.rgb(140, 128, 44))
                fillRoundRect(c, cx - headR * 1.04f, headY - headR * 0.38f, cx + headR * 1.04f, headY - headR * 0.16f, headR * 0.08f, android.graphics.Color.rgb(178, 160, 60))
                drawEyes(c, cx + fx * headR * 0.10f, headY + headR * 0.02f, fx, fy, headR * 0.34f, headR * 0.15f)
                // 炼金瓶（朝向侧手持：圆肚细颈 + 荧光药液 + 气泡）
                val hx = cx + fx * r * 0.62f + pxn * r * 0.42f; val hy = cy + r * 0.22f + fy * r * 0.62f + pyn * r * 0.42f
                fillCircle(c, hx, hy + r * 0.06f, r * 0.21f, android.graphics.Color.argb(190, 210, 235, 220))
                fillCircle(c, hx, hy + r * 0.11f, r * 0.155f, android.graphics.Color.rgb(140, 220, 90))
                fillRoundRect(c, hx - r * 0.07f, hy - r * 0.30f, hx + r * 0.07f, hy - r * 0.06f, r * 0.04f, android.graphics.Color.argb(190, 210, 235, 220))
                fillCircle(c, hx - r * 0.05f, hy + r * 0.08f, r * 0.035f, android.graphics.Color.argb(220, 255, 255, 255))
                fillCircle(c, hx + r * 0.06f, hy + r * 0.16f, r * 0.028f, android.graphics.Color.argb(220, 255, 255, 255))
            }
            Game.CHAR_MECHANIC -> {
                // v4.15 矢量兜底：铜钢工装 + 工具腰带 + 护目镜 + 手持扳手
                fillOval(c, cx - r * 0.26f, cy + r * 0.88f, r * 0.20f, r * 0.12f, android.graphics.Color.rgb(52, 40, 34))
                fillOval(c, cx + r * 0.26f, cy + r * 0.88f, r * 0.20f, r * 0.12f, android.graphics.Color.rgb(52, 40, 34))
                fillRoundRect(c, cx - r * 0.50f, cy - r * 0.20f, cx + r * 0.50f, cy + r * 0.80f, r * 0.18f, android.graphics.Color.rgb(122, 92, 58))
                fillRoundRect(c, cx - r * 0.50f, cy + r * 0.44f, cx + r * 0.50f, cy + r * 0.62f, r * 0.06f, android.graphics.Color.rgb(70, 52, 30))
                fillCircle(c, cx - r * 0.28f, cy + r * 0.53f, r * 0.07f, android.graphics.Color.rgb(196, 150, 92))
                fillCircle(c, cx + r * 0.02f, cy + r * 0.53f, r * 0.07f, android.graphics.Color.rgb(150, 160, 180))
                fillCircle(c, cx + fx * headR * 0.08f, headY + headR * 0.10f, headR * 0.80f, android.graphics.Color.rgb(240, 200, 160))
                // 护目镜（额前铜框双镜）+ 工帽
                fillRoundRect(c, cx - headR * 0.92f, headY - headR * 0.72f, cx + headR * 0.92f, headY - headR * 0.34f, headR * 0.16f, android.graphics.Color.rgb(90, 64, 36))
                fillCircle(c, cx - headR * 0.38f, headY - headR * 0.53f, headR * 0.24f, android.graphics.Color.rgb(150, 220, 240))
                fillCircle(c, cx + headR * 0.38f, headY - headR * 0.53f, headR * 0.24f, android.graphics.Color.rgb(150, 220, 240))
                drawEyes(c, cx + fx * headR * 0.10f, headY + headR * 0.08f, fx, fy, headR * 0.34f, headR * 0.15f)
                // 扳手（朝向侧手持）
                val hx = cx + fx * r * 0.58f + pxn * r * 0.40f; val hy = cy + r * 0.26f + fy * r * 0.58f + pyn * r * 0.40f
                c.save(); c.translate(hx, hy); c.rotate(Math.toDegrees(a.toDouble()).toFloat())
                line(c, -r * 0.26f, 0f, r * 0.34f, 0f, android.graphics.Color.rgb(170, 178, 196), r * 0.13f)
                fillCircle(c, r * 0.44f, 0f, r * 0.17f, android.graphics.Color.rgb(170, 178, 196))
                fillCircle(c, r * 0.50f, 0f, r * 0.09f, android.graphics.Color.rgb(122, 92, 58))
                c.restore()
            }
            else -> { // 法师
                // 长袍
                poly(c, floatArrayOf(cx - r * 0.72f, cy + r * 0.92f, cx - r * 0.34f, cy - r * 0.28f,
                    cx + r * 0.34f, cy - r * 0.28f, cx + r * 0.72f, cy + r * 0.92f), android.graphics.Color.rgb(96, 52, 168))
                line(c, cx, cy - r * 0.20f, cx, cy + r * 0.86f, android.graphics.Color.rgb(245, 197, 66), r * 0.09f)
                fillCircle(c, cx + fx * headR * 0.08f, headY + headR * 0.10f, headR * 0.80f, android.graphics.Color.rgb(240, 200, 160))
                poly(c, floatArrayOf(cx - headR * 0.42f, headY + headR * 0.48f, cx + headR * 0.42f, headY + headR * 0.48f,
                    cx, headY + headR * 1.18f), android.graphics.Color.rgb(232, 232, 238))
                drawEyes(c, cx + fx * headR * 0.10f, headY + headR * 0.02f, fx, fy, headR * 0.34f, headR * 0.15f)
                // 尖顶帽：宽弯沿 + 帽身 + 金星
                fillOval(c, cx, headY - headR * 0.42f, headR * 1.22f, headR * 0.30f, android.graphics.Color.rgb(70, 36, 128))
                poly(c, floatArrayOf(cx - headR * 0.78f, headY - headR * 0.48f, cx + headR * 0.72f, headY - headR * 0.48f,
                    cx + headR * 0.52f, headY - headR * 1.55f, cx + headR * 0.95f, headY - headR * 1.72f), android.graphics.Color.rgb(96, 52, 168))
                fillRoundRect(c, cx - headR * 0.74f, headY - headR * 0.62f, cx + headR * 0.70f, headY - headR * 0.40f, headR * 0.08f, android.graphics.Color.rgb(245, 197, 66))
                star(c, cx + headR * 0.18f, headY - headR * 1.02f, headR * 0.26f, android.graphics.Color.rgb(255, 224, 92))
                // 法杖（朝向侧）+ 发光法球
                val hx = cx + fx * r * 0.68f + pxn * r * 0.30f; val hy = cy + r * 0.20f + fy * r * 0.68f + pyn * r * 0.30f
                c.save(); c.translate(hx, hy); c.rotate(Math.toDegrees(a.toDouble()).toFloat())
                line(c, 0f, -r * 0.95f, 0f, r * 0.72f, android.graphics.Color.rgb(110, 74, 36), r * 0.11f)
                fillCircle(c, r * 0.05f, -r * 1.08f, r * 0.30f, android.graphics.Color.argb(110, 150, 120, 255))
                fillCircle(c, r * 0.05f, -r * 1.08f, r * 0.19f, android.graphics.Color.rgb(196, 160, 255))
                fillCircle(c, r * 0.05f, -r * 1.08f, r * 0.08f, android.graphics.Color.WHITE)
                c.restore()
            }
        }
        drawAlpha = 255
    }

    // ---------- 10 种怪物造型 ----------
    private fun drawMonsterFigure(c: Canvas, m: Game.Monster, cx: Float, cyGround: Float, r: Float, tile: Float, animT: Float) {
        val phase = m.id * 1.93f
        val bob = sin(animT * 2.3f + phase) * r * 0.045f
        var cy = cyGround + bob
        val fx = cos(m.faceAngle).toFloat(); val fy = sin(m.faceAngle).toFloat()
        val base = Game.MON_COLORS[m.type]
        fillOval(c, cx, cyGround + r * 0.88f, r * 0.95f, r * 0.30f, android.graphics.Color.argb(65, 0, 0, 0))
        when (m.type) {
            Game.M_SLIME -> {
                val sq = sin(animT * 3.4f + phase)
                val rx = r * (1.08f - sq * 0.07f); val ry = r * (0.88f + sq * 0.09f)
                cy = cyGround + r * 0.14f - sq * r * 0.03f
                fillOval(c, cx, cy, rx, ry, base)
                fillOval(c, cx - rx * 0.30f, cy - ry * 0.42f, rx * 0.34f, ry * 0.22f, android.graphics.Color.argb(150, 255, 255, 255))
                fillCircle(c, cx + rx * 0.38f, cy + ry * 0.18f, r * 0.10f, android.graphics.Color.argb(130, 255, 255, 255))
                fillCircle(c, cx - rx * 0.52f, cy + ry * 0.30f, r * 0.07f, android.graphics.Color.argb(130, 255, 255, 255))
                drawEyes(c, cx + fx * r * 0.10f, cy - ry * 0.10f, fx, fy, r * 0.30f, r * 0.15f)
                line(c, cx - r * 0.14f, cy + ry * 0.34f, cx + r * 0.14f, cy + ry * 0.34f, android.graphics.Color.rgb(28, 84, 44), r * 0.07f)
            }
            Game.M_GOBLIN -> {
                fillRoundRect(c, cx - r * 0.44f, cy - r * 0.05f, cx + r * 0.44f, cy + r * 0.82f, r * 0.16f, android.graphics.Color.rgb(122, 84, 48))
                poly(c, floatArrayOf(cx - r * 0.42f, cy - r * 0.52f, cx - r * 1.06f, cy - r * 0.86f, cx - r * 0.94f, cy - r * 0.22f), base)
                poly(c, floatArrayOf(cx + r * 0.42f, cy - r * 0.52f, cx + r * 1.06f, cy - r * 0.86f, cx + r * 0.94f, cy - r * 0.22f), base)
                fillCircle(c, cx, cy - r * 0.34f, r * 0.58f, base)
                line(c, cx - r * 0.42f, cy - r * 0.58f, cx - r * 0.10f, cy - r * 0.44f, android.graphics.Color.rgb(40, 26, 16), r * 0.09f)
                line(c, cx + r * 0.42f, cy - r * 0.58f, cx + r * 0.10f, cy - r * 0.44f, android.graphics.Color.rgb(40, 26, 16), r * 0.09f)
                drawEyes(c, cx + fx * r * 0.08f, cy - r * 0.36f, fx, fy, r * 0.24f, r * 0.13f, android.graphics.Color.rgb(178, 30, 30))
                poly(c, floatArrayOf(cx - r * 0.16f, cy - r * 0.02f, cx - r * 0.05f, cy + r * 0.14f, cx + r * 0.02f, cy - r * 0.02f), android.graphics.Color.WHITE)
                poly(c, floatArrayOf(cx + r * 0.18f, cy - r * 0.02f, cx + r * 0.08f, cy + r * 0.14f, cx + r * 0.01f, cy - r * 0.02f), android.graphics.Color.WHITE)
            }
            Game.M_SKELETON -> {
                fillRoundRect(c, cx - r * 0.40f, cy + r * 0.02f, cx + r * 0.40f, cy + r * 0.84f, r * 0.14f, android.graphics.Color.rgb(52, 48, 66))
                for (i in 0..2) {
                    val ry2 = cy + r * (0.20f + i * 0.20f)
                    line(c, cx - r * 0.32f, ry2, cx + r * 0.32f, ry2, android.graphics.Color.rgb(226, 226, 234), r * 0.08f)
                }
                fillOval(c, cx, cy - r * 0.36f, r * 0.56f, r * 0.62f, android.graphics.Color.rgb(232, 232, 238))
                fillRoundRect(c, cx - r * 0.34f, cy + r * 0.08f, cx + r * 0.34f, cy + r * 0.36f, r * 0.08f, android.graphics.Color.rgb(214, 214, 224))
                fillOval(c, cx - r * 0.26f, cy - r * 0.42f, r * 0.17f, r * 0.21f, android.graphics.Color.rgb(16, 12, 24))
                fillOval(c, cx + r * 0.26f, cy - r * 0.42f, r * 0.17f, r * 0.21f, android.graphics.Color.rgb(16, 12, 24))
                fillCircle(c, cx - r * 0.26f, cy - r * 0.42f, r * 0.06f, android.graphics.Color.rgb(255, 70, 60))
                fillCircle(c, cx + r * 0.26f, cy - r * 0.42f, r * 0.06f, android.graphics.Color.rgb(255, 70, 60))
                poly(c, floatArrayOf(cx, cy - r * 0.20f, cx - r * 0.09f, cy - r * 0.02f, cx + r * 0.09f, cy - r * 0.02f), android.graphics.Color.rgb(16, 12, 24))
                for (i in -1..1) line(c, cx + i * r * 0.18f, cy + r * 0.10f, cx + i * r * 0.18f, cy + r * 0.34f, android.graphics.Color.rgb(90, 90, 104), r * 0.05f)
            }
            Game.M_ORC -> {
                fillCircle(c, cx - r * 0.62f, cy - r * 0.02f, r * 0.26f, android.graphics.Color.rgb(140, 148, 162))
                fillCircle(c, cx + r * 0.62f, cy - r * 0.02f, r * 0.26f, android.graphics.Color.rgb(140, 148, 162))
                fillRoundRect(c, cx - r * 0.52f, cy - r * 0.10f, cx + r * 0.52f, cy + r * 0.84f, r * 0.18f, android.graphics.Color.rgb(96, 70, 44))
                fillCircle(c, cx, cy - r * 0.30f, r * 0.62f, base)
                poly(c, floatArrayOf(cx - r * 0.30f, cy - r * 0.86f, cx - r * 0.08f, cy - r * 1.14f, cx + r * 0.06f, cy - r * 0.84f,
                    cx + r * 0.26f, cy - r * 1.10f, cx + r * 0.36f, cy - r * 0.80f), android.graphics.Color.rgb(178, 44, 40))
                line(c, cx - r * 0.44f, cy - r * 0.52f, cx - r * 0.10f, cy - r * 0.38f, android.graphics.Color.rgb(30, 40, 18), r * 0.10f)
                line(c, cx + r * 0.44f, cy - r * 0.52f, cx + r * 0.10f, cy - r * 0.38f, android.graphics.Color.rgb(30, 40, 18), r * 0.10f)
                drawEyes(c, cx + fx * r * 0.08f, cy - r * 0.32f, fx, fy, r * 0.26f, r * 0.13f)
                poly(c, floatArrayOf(cx - r * 0.30f, cy + r * 0.22f, cx - r * 0.20f, cy - r * 0.04f, cx - r * 0.08f, cy + r * 0.22f), android.graphics.Color.WHITE)
                poly(c, floatArrayOf(cx + r * 0.30f, cy + r * 0.22f, cx + r * 0.20f, cy - r * 0.04f, cx + r * 0.08f, cy + r * 0.22f), android.graphics.Color.WHITE)
            }
            Game.M_OGRE -> {
                fillOval(c, cx, cy + r * 0.18f, r * 0.88f, r * 0.78f, base)
                fillOval(c, cx, cy + r * 0.34f, r * 0.52f, r * 0.44f, android.graphics.Color.rgb(206, 170, 220))
                poly(c, floatArrayOf(cx - r * 0.52f, cy - r * 0.52f, cx - r * 0.94f, cy - r * 0.98f, cx - r * 0.78f, cy - r * 0.30f), android.graphics.Color.rgb(238, 228, 200))
                poly(c, floatArrayOf(cx + r * 0.52f, cy - r * 0.52f, cx + r * 0.94f, cy - r * 0.98f, cx + r * 0.78f, cy - r * 0.30f), android.graphics.Color.rgb(238, 228, 200))
                fillCircle(c, cx, cy - r * 0.34f, r * 0.60f, base)
                fillRoundRect(c, cx - r * 0.58f, cy - r * 0.62f, cx + r * 0.58f, cy - r * 0.44f, r * 0.08f, android.graphics.Color.rgb(110, 62, 140))
                drawEyes(c, cx + fx * r * 0.08f, cy - r * 0.34f, fx, fy, r * 0.26f, r * 0.13f, android.graphics.Color.rgb(120, 20, 20))
                poly(c, floatArrayOf(cx - r * 0.12f, cy + r * 0.16f, cx, cy - r * 0.16f, cx + r * 0.14f, cy + r * 0.16f), android.graphics.Color.WHITE)
                poly(c, floatArrayOf(cx + r * 0.34f, cy + r * 0.14f, cx + r * 0.24f, cy - r * 0.06f, cx + r * 0.16f, cy + r * 0.14f), android.graphics.Color.WHITE)
            }
            Game.M_DEMON -> {
                poly(c, floatArrayOf(cx - r * 0.55f, cy - r * 0.25f, cx - r * 1.45f, cy - r * 0.95f, cx - r * 1.22f, cy - r * 0.18f,
                    cx - r * 1.48f, cy + r * 0.05f, cx - r * 1.05f, cy + r * 0.16f, cx - r * 1.18f, cy + r * 0.52f, cx - r * 0.55f, cy + r * 0.30f),
                    android.graphics.Color.rgb(96, 26, 38))
                poly(c, floatArrayOf(cx + r * 0.55f, cy - r * 0.25f, cx + r * 1.45f, cy - r * 0.95f, cx + r * 1.22f, cy - r * 0.18f,
                    cx + r * 1.48f, cy + r * 0.05f, cx + r * 1.05f, cy + r * 0.16f, cx + r * 1.18f, cy + r * 0.52f, cx + r * 0.55f, cy + r * 0.30f),
                    android.graphics.Color.rgb(96, 26, 38))
                fillOval(c, cx, cy + r * 0.16f, r * 0.78f, r * 0.76f, base)
                poly(c, floatArrayOf(cx - r * 0.48f, cy - r * 0.62f, cx - r * 0.86f, cy - r * 1.30f, cx - r * 0.40f, cy - r * 1.02f,
                    cx - r * 0.24f, cy - r * 0.66f), android.graphics.Color.rgb(245, 224, 170))
                poly(c, floatArrayOf(cx + r * 0.48f, cy - r * 0.62f, cx + r * 0.86f, cy - r * 1.30f, cx + r * 0.40f, cy - r * 1.02f,
                    cx + r * 0.24f, cy - r * 0.66f), android.graphics.Color.rgb(245, 224, 170))
                fillCircle(c, cx, cy - r * 0.30f, r * 0.58f, base)
                fillOval(c, cx - r * 0.27f, cy - r * 0.36f, r * 0.16f, r * 0.11f, android.graphics.Color.rgb(255, 214, 64))
                fillOval(c, cx + r * 0.27f, cy - r * 0.36f, r * 0.16f, r * 0.11f, android.graphics.Color.rgb(255, 214, 64))
                fillCircle(c, cx - r * 0.27f, cy - r * 0.36f, r * 0.05f, android.graphics.Color.rgb(20, 8, 8))
                fillCircle(c, cx + r * 0.27f, cy - r * 0.36f, r * 0.05f, android.graphics.Color.rgb(20, 8, 8))
                poly(c, floatArrayOf(cx - r * 0.34f, cy - r * 0.02f, cx - r * 0.22f, cy + r * 0.18f, cx - r * 0.10f, cy - r * 0.02f), android.graphics.Color.WHITE)
                poly(c, floatArrayOf(cx + r * 0.34f, cy - r * 0.02f, cx + r * 0.22f, cy + r * 0.18f, cx + r * 0.10f, cy - r * 0.02f), android.graphics.Color.WHITE)
                poly(c, floatArrayOf(cx - r * 0.08f, cy + r * 0.02f, cx, cy + r * 0.20f, cx + r * 0.08f, cy + r * 0.02f), android.graphics.Color.WHITE)
            }
            Game.M_ABYSS -> {
                // v3.24：深渊守望者矢量兜底——深青躯体 + 背鳍 + 独目巨眼（与魔王双角红身明确区分）；
                // 正常路径走 big_demon 行深青染色精灵，此处仅图集不可用时兜底
                poly(c, floatArrayOf(cx - r * 0.30f, cy - r * 0.55f, cx - r * 0.52f, cy - r * 1.25f, cx - r * 0.10f, cy - r * 0.95f,
                    cx + r * 0.02f, cy - r * 1.32f, cx + r * 0.14f, cy - r * 0.95f, cx + r * 0.52f, cy - r * 1.22f, cx + r * 0.30f, cy - r * 0.55f),
                    android.graphics.Color.rgb(24, 110, 100))
                fillOval(c, cx, cy + r * 0.16f, r * 0.80f, r * 0.78f, base)
                fillOval(c, cx, cy + r * 0.36f, r * 0.46f, r * 0.40f, android.graphics.Color.rgb(16, 74, 70))
                fillCircle(c, cx, cy - r * 0.30f, r * 0.60f, base)
                // 独目：外圈幽光 + 竖瞳（随 animT 微张合，守望者「注视」感）
                val eyeOpen = 0.75f + 0.25f * sin(animT * 1.8f + phase)
                fillOval(c, cx + fx * r * 0.06f, cy - r * 0.32f, r * 0.30f, r * 0.30f * eyeOpen, android.graphics.Color.rgb(190, 255, 240))
                fillOval(c, cx + fx * r * 0.06f, cy - r * 0.32f, r * 0.10f, r * 0.24f * eyeOpen, android.graphics.Color.rgb(6, 30, 28))
                poly(c, floatArrayOf(cx - r * 0.34f, cy + r * 0.02f, cx - r * 0.22f, cy + r * 0.20f, cx - r * 0.10f, cy + r * 0.02f), android.graphics.Color.WHITE)
                poly(c, floatArrayOf(cx + r * 0.34f, cy + r * 0.02f, cx + r * 0.22f, cy + r * 0.20f, cx + r * 0.10f, cy + r * 0.02f), android.graphics.Color.WHITE)
            }
            Game.M_CHARGER -> {
                fillOval(c, cx, cy + r * 0.10f, r * 1.02f, r * 0.72f, base)
                fillOval(c, cx - r * 0.34f, cy + r * 0.74f, r * 0.16f, r * 0.10f, android.graphics.Color.rgb(90, 56, 32))
                fillOval(c, cx + r * 0.34f, cy + r * 0.74f, r * 0.16f, r * 0.10f, android.graphics.Color.rgb(90, 56, 32))
                val hx = cx + fx * r * 0.52f; val hy = cy + fy * r * 0.52f
                val qx = -fy; val qy = fx
                poly(c, floatArrayOf(hx - qx * r * 0.34f, hy - qy * r * 0.34f, hx - qx * r * 0.86f, hy - qy * r * 0.86f - r * 0.34f,
                    hx - qx * r * 0.30f, hy - qy * r * 0.30f - r * 0.30f), android.graphics.Color.rgb(240, 234, 214))
                poly(c, floatArrayOf(hx + qx * r * 0.34f, hy + qy * r * 0.34f, hx + qx * r * 0.86f, hy + qy * r * 0.86f - r * 0.34f,
                    hx + qx * r * 0.30f, hy + qy * r * 0.30f - r * 0.30f), android.graphics.Color.rgb(240, 234, 214))
                fillCircle(c, hx, hy, r * 0.52f, android.graphics.Color.rgb(196, 106, 44))
                fillOval(c, hx + fx * r * 0.30f, hy + fy * r * 0.30f, r * 0.30f, r * 0.24f, android.graphics.Color.rgb(226, 150, 96))
                fillCircle(c, hx + fx * r * 0.36f - qx * r * 0.12f, hy + fy * r * 0.36f - qy * r * 0.12f, r * 0.055f, android.graphics.Color.rgb(80, 44, 24))
                fillCircle(c, hx + fx * r * 0.36f + qx * r * 0.12f, hy + fy * r * 0.36f + qy * r * 0.12f, r * 0.055f, android.graphics.Color.rgb(80, 44, 24))
                strokeCircle(c, hx + fx * r * 0.52f, hy + fy * r * 0.52f, r * 0.15f, android.graphics.Color.rgb(245, 197, 66), r * 0.07f)
                drawEyes(c, hx - qx * r * 0.02f, hy - qy * r * 0.02f - r * 0.18f, fx, fy, r * 0.22f, r * 0.115f, android.graphics.Color.rgb(150, 26, 20))
            }
            Game.M_SHIELD -> {
                fillRoundRect(c, cx - r * 0.48f, cy - r * 0.05f, cx + r * 0.48f, cy + r * 0.84f, r * 0.16f, android.graphics.Color.rgb(70, 92, 122))
                fillCircle(c, cx, cy - r * 0.32f, r * 0.52f, android.graphics.Color.rgb(226, 186, 150))
                fillOval(c, cx, cy - r * 0.52f, r * 0.56f, r * 0.36f, android.graphics.Color.rgb(158, 168, 184))
                fillRoundRect(c, cx - r * 0.58f, cy - r * 0.34f, cx + r * 0.58f, cy - r * 0.22f, r * 0.05f, android.graphics.Color.rgb(120, 130, 148))
                drawEyes(c, cx + fx * r * 0.06f, cy - r * 0.28f, fx, fy, r * 0.22f, r * 0.115f)
                // 朝向大盾 + 纹章
                val sx = cx + fx * r * 0.66f; val sy = cy + fy * r * 0.66f + r * 0.05f
                c.save(); c.translate(sx, sy); c.rotate(Math.toDegrees(m.faceAngle.toDouble()).toFloat())
                fillRoundRect(c, -r * 0.52f, -r * 0.72f, r * 0.52f, r * 0.55f, r * 0.18f, android.graphics.Color.rgb(126, 156, 190))
                poly(c, floatArrayOf(-r * 0.52f, r * 0.30f, r * 0.52f, r * 0.30f, 0f, r * 0.88f), android.graphics.Color.rgb(126, 156, 190))
                strokeOval(c, 0f, -r * 0.02f, r * 0.36f, r * 0.52f, android.graphics.Color.rgb(226, 234, 244), r * 0.06f)
                line(c, 0f, -r * 0.48f, 0f, r * 0.42f, android.graphics.Color.rgb(245, 197, 66), r * 0.11f)
                line(c, -r * 0.26f, -r * 0.16f, r * 0.26f, -r * 0.16f, android.graphics.Color.rgb(245, 197, 66), r * 0.11f)
                fillCircle(c, 0f, -r * 0.16f, r * 0.10f, android.graphics.Color.rgb(196, 48, 48))
                c.restore()
            }
            Game.M_SUMMONER -> {
                strokeOval(c, cx, cyGround + r * 0.82f, r * 1.02f, r * 0.36f, android.graphics.Color.argb(170, 178, 94, 224), r * 0.07f)
                for (i in 0 until 6) {
                    val ang = animT * 0.8f + i * PI.toFloat() / 3f + phase
                    val tx = cx + cos(ang) * r * 1.02f; val ty = cyGround + r * 0.82f + sin(ang) * r * 0.36f
                    line(c, tx, ty - r * 0.07f, tx, ty + r * 0.07f, android.graphics.Color.argb(200, 210, 140, 255), r * 0.06f)
                }
                poly(c, floatArrayOf(cx - r * 0.68f, cy + r * 0.90f, cx - r * 0.32f, cy - r * 0.20f,
                    cx + r * 0.32f, cy - r * 0.20f, cx + r * 0.68f, cy + r * 0.90f), android.graphics.Color.rgb(88, 44, 140))
                fillCircle(c, cx, cy - r * 0.34f, r * 0.54f, android.graphics.Color.rgb(64, 30, 104))
                poly(c, floatArrayOf(cx - r * 0.52f, cy - r * 0.52f, cx + r * 0.06f, cy - r * 1.22f, cx + r * 0.56f, cy - r * 0.46f,
                    cx, cy - r * 0.78f), android.graphics.Color.rgb(64, 30, 104))
                fillOval(c, cx, cy - r * 0.30f, r * 0.36f, r * 0.40f, android.graphics.Color.rgb(30, 18, 48))
                fillCircle(c, cx - r * 0.16f, cy - r * 0.38f, r * 0.075f, android.graphics.Color.rgb(140, 240, 255))
                fillCircle(c, cx + r * 0.16f, cy - r * 0.38f, r * 0.075f, android.graphics.Color.rgb(140, 240, 255))
                val hx = cx + fx * r * 0.62f; val hy = cy + r * 0.15f + fy * r * 0.62f
                line(c, hx, hy + r * 0.55f, hx, hy - r * 0.62f, android.graphics.Color.rgb(110, 74, 36), r * 0.09f)
                fillCircle(c, hx, hy - r * 0.74f, r * 0.20f, android.graphics.Color.argb(120, 170, 110, 255))
                fillCircle(c, hx, hy - r * 0.74f, r * 0.12f, android.graphics.Color.rgb(190, 140, 255))
            }
            Game.M_PRIEST -> {
                // v2.4：矢量兜底（精灵加载失败时）——白绿长袍 + 兜帽 + 十字法杖，与召唤师的紫袍造型区分
                poly(c, floatArrayOf(cx - r * 0.66f, cy + r * 0.90f, cx - r * 0.30f, cy - r * 0.18f,
                    cx + r * 0.30f, cy - r * 0.18f, cx + r * 0.66f, cy + r * 0.90f), android.graphics.Color.rgb(196, 226, 200))
                line(c, cx - r * 0.30f, cy + r * 0.30f, cx + r * 0.30f, cy + r * 0.30f, android.graphics.Color.rgb(88, 168, 104), r * 0.10f)
                fillCircle(c, cx, cy - r * 0.34f, r * 0.54f, android.graphics.Color.rgb(88, 150, 96))
                fillOval(c, cx, cy - r * 0.28f, r * 0.36f, r * 0.40f, android.graphics.Color.rgb(226, 200, 168))
                fillCircle(c, cx - r * 0.15f, cy - r * 0.34f, r * 0.07f, android.graphics.Color.rgb(30, 40, 26))
                fillCircle(c, cx + r * 0.15f, cy - r * 0.34f, r * 0.07f, android.graphics.Color.rgb(30, 40, 26))
                val hx = cx + fx * r * 0.62f; val hy = cy + r * 0.15f + fy * r * 0.62f
                line(c, hx, hy + r * 0.55f, hx, hy - r * 0.62f, android.graphics.Color.rgb(110, 74, 36), r * 0.09f)
                line(c, hx, hy - r * 0.86f, hx, hy - r * 0.44f, android.graphics.Color.rgb(123, 227, 130), r * 0.13f)
                line(c, hx - r * 0.16f, hy - r * 0.72f, hx + r * 0.16f, hy - r * 0.72f, android.graphics.Color.rgb(123, 227, 130), r * 0.13f)
            }
            Game.M_THIEF -> {
                // v3.21：矢量兜底——红小鬼造型（与精灵行同生物）：尖耳小个子 + 金色腰带，
                // 带赃款时身侧挂钱袋（与精灵路径的头顶 💰 互为冗余标记）
                fillRoundRect(c, cx - r * 0.40f, cy - r * 0.02f, cx + r * 0.40f, cy + r * 0.82f, r * 0.15f, android.graphics.Color.rgb(120, 44, 36))
                poly(c, floatArrayOf(cx - r * 0.38f, cy - r * 0.50f, cx - r * 0.98f, cy - r * 0.82f, cx - r * 0.86f, cy - r * 0.20f), base)
                poly(c, floatArrayOf(cx + r * 0.38f, cy - r * 0.50f, cx + r * 0.98f, cy - r * 0.82f, cx + r * 0.86f, cy - r * 0.20f), base)
                fillCircle(c, cx, cy - r * 0.32f, r * 0.54f, base)
                line(c, cx - r * 0.40f, cy + r * 0.30f, cx + r * 0.40f, cy + r * 0.30f, android.graphics.Color.rgb(245, 197, 66), r * 0.10f)
                drawEyes(c, cx + fx * r * 0.08f, cy - r * 0.34f, fx, fy, r * 0.23f, r * 0.12f, android.graphics.Color.rgb(255, 214, 64))
                if (m.stolenGold > 0) {
                    fillCircle(c, cx + r * 0.62f, cy + r * 0.42f, r * 0.26f, android.graphics.Color.rgb(190, 148, 52))
                    line(c, cx + r * 0.62f, cy + r * 0.16f, cx + r * 0.62f, cy + r * 0.26f, android.graphics.Color.rgb(120, 92, 30), r * 0.07f)
                }
            }
            Game.M_MIRROR -> {
                // v3.21：矢量兜底（镜像帧缺失时）——青色半透明人形 + 镜框轮廓，
                // 与精灵路径同语言（青罩在怪物绘制层另有叠加）
                fillRoundRect(c, cx - r * 0.42f, cy - r * 0.02f, cx + r * 0.42f, cy + r * 0.84f, r * 0.16f, android.graphics.Color.argb(170, 110, 200, 235))
                fillCircle(c, cx, cy - r * 0.32f, r * 0.52f, android.graphics.Color.argb(190, 140, 220, 245))
                strokeOval(c, cx, cy + r * 0.05f, r * 0.78f, r * 1.05f, android.graphics.Color.rgb(127, 227, 255), r * 0.07f)
                drawEyes(c, cx + fx * r * 0.08f, cy - r * 0.32f, fx, fy, r * 0.22f, r * 0.11f, android.graphics.Color.rgb(20, 60, 80))
            }
            Game.M_SNIPER, Game.M_STALKER -> { // v4.10 矢量兜底：兜帽身形 + 本体色（精灵在场时不走此处）
                fillRoundRect(c, cx - r * 0.46f, cy - r * 0.10f, cx + r * 0.46f, cy + r * 0.85f, r * 0.18f, base)
                poly(c, floatArrayOf(cx - r * 0.55f, cy - r * 0.30f, cx, cy - r * 1.05f, cx + r * 0.55f, cy - r * 0.30f), base)
                fillCircle(c, cx, cy - r * 0.34f, r * 0.40f, android.graphics.Color.rgb(24, 20, 30))
                drawEyes(c, cx + fx * r * 0.08f, cy - r * 0.34f, fx, fy, r * 0.20f, r * 0.10f,
                    if (m.type == Game.M_SNIPER) android.graphics.Color.rgb(255, 80, 60)
                    else android.graphics.Color.rgb(183, 156, 255))
            }
            else -> { // 自爆怪：圆炸弹身 + 引线火花 + 慌张眼
                fillOval(c, cx - r * 0.30f, cy + r * 0.82f, r * 0.18f, r * 0.10f, android.graphics.Color.rgb(60, 52, 40))
                fillOval(c, cx + r * 0.30f, cy + r * 0.82f, r * 0.18f, r * 0.10f, android.graphics.Color.rgb(60, 52, 40))
                fillCircle(c, cx, cy + r * 0.05f, r * 0.92f, android.graphics.Color.rgb(52, 50, 58))
                fillOval(c, cx - r * 0.32f, cy - r * 0.28f, r * 0.26f, r * 0.16f, android.graphics.Color.argb(120, 255, 255, 255))
                fillRoundRect(c, cx - r * 0.42f, cy + r * 0.30f, cx + r * 0.42f, cy + r * 0.48f, r * 0.06f, android.graphics.Color.rgb(201, 209, 59))
                line(c, cx, cy - r * 0.82f, cx + r * 0.10f, cy - r * 1.12f, android.graphics.Color.rgb(150, 120, 80), r * 0.09f)
                val sparkPulse = 0.20f + 0.07f * sin(animT * 17f + phase)
                val sparkColor = if (((animT * 7f + phase) % 2f) < 1f) android.graphics.Color.rgb(255, 170, 40) else android.graphics.Color.rgb(255, 236, 130)
                star(c, cx + r * 0.12f, cy - r * 1.20f, r * sparkPulse, sparkColor)
                fillCircle(c, cx - r * 0.30f, cy - r * 0.16f, r * 0.17f, android.graphics.Color.WHITE)
                fillCircle(c, cx + r * 0.30f, cy - r * 0.16f, r * 0.17f, android.graphics.Color.WHITE)
                fillCircle(c, cx - r * 0.30f + fx * r * 0.05f, cy - r * 0.16f + fy * r * 0.05f, r * 0.07f, android.graphics.Color.rgb(20, 16, 24))
                fillCircle(c, cx + r * 0.30f + fx * r * 0.05f, cy - r * 0.16f + fy * r * 0.05f, r * 0.07f, android.graphics.Color.rgb(20, 16, 24))
                line(c, cx - r * 0.44f, cy - r * 0.46f, cx - r * 0.16f, cy - r * 0.36f, android.graphics.Color.rgb(230, 230, 230), r * 0.07f)
                line(c, cx + r * 0.44f, cy - r * 0.46f, cx + r * 0.16f, cy - r * 0.36f, android.graphics.Color.rgb(230, 230, 230), r * 0.07f)
                fillOval(c, cx, cy + r * 0.14f, r * 0.13f, r * 0.17f, android.graphics.Color.rgb(16, 12, 20))
            }
        }
    }

    /**
     * v3.20：屏幕级反馈层（纯表现，不参与任何判定）——在世界绘制与 Boss 血条之后、
     * 结束遮罩之前以屏幕坐标绘制三件：
     * ① 受击方向红弧：以玩家屏幕位置为圆心、朝攻击者方向张 80°，0.9 秒内淡出
     *   （背后偷袭也能立刻读出方向，数据来自 Game.lastHurtAngle/lastHurtT）；
     * ② 低血红晕：生命 ≤25% 时屏幕边缘红框以约 0.8Hz 脉动（远低于 3 次/秒闪烁上限）；
     * ③ 出口箭头：楼梯位置已知（口径与小地图出口提示完全一致：已探索 / 看透本层 /
     *   罗安旧地图且非迷雾层）且楼梯不在屏内时，屏缘橙色三角指向楼梯。
     */
    private fun drawScreenFx(canvas: Canvas, tile: Float, animT: Float, camX: Float, camY: Float) {
        val w = width.toFloat(); val h = height.toFloat()
        // v4.28：受击全屏红闪（边缘更重、中心透，alpha 上限 110 不遮信息）
        val hfa = Game.hurtFlashAlpha(game.hurtFlashT, ControlSettings.reduceFlash)  // v4.47
        if (hfa > 0) {
            p.color = Color.argb(hfa / 3, 200, 26, 20)
            canvas.drawRect(0f, 0f, w, h, p)
            p.color = Color.argb(hfa, 210, 30, 22)
            p.style = Paint.Style.STROKE
            p.strokeWidth = tile * 0.85f
            canvas.drawRect(0f, 0f, w, h, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        // v4.28：金币飞向 HUD 金币位（右上金币胶囊近似点，弧线加速飞入+方像素币）
        if (game.coinFlies.isNotEmpty()) {
            val dens = resources.displayMetrics.density
            val txp = w - 64f * dens; val typ = hudInsetPx + 30f * dens
            for (cf in game.coinFlies) {
                if (cf.delay > 0f) continue
                val prog = (cf.t / Game.COIN_FLY_TIME).coerceIn(0f, 1f)
                val k = Game.coinFlyK(prog)
                val sx = cf.fx * tile - camX; val sy = cf.fy * tile - camY
                val cxp = sx + (txp - sx) * k
                val cyp = sy + (typ - sy) * k - Game.coinFlyArc(prog) * tile * 0.9f
                val cs = tile * 0.16f * (1f - prog * 0.35f)
                p.color = Color.argb(255, 245, 197, 66)
                canvas.drawRect(cxp - cs / 2, cyp - cs / 2, cxp + cs / 2, cyp + cs / 2, p)
                p.color = Color.argb(255, 255, 232, 150)
                canvas.drawRect(cxp - cs / 4, cyp - cs / 4, cxp + cs / 4, cyp + cs / 4, p)
            }
        }
        if (game.lastHurtT > 0f) {
            val cxp = game.fx * tile - camX; val cyp = game.fy * tile - camY
            val a = (game.lastHurtT / Game.HURT_DIR_TIME * 200).toInt().coerceIn(0, 200)
            val r = tile * 1.15f
            p.color = Color.argb(a, 255, 64, 48)
            p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.16f
            tmpRect.set(cxp - r, cyp - r, cxp + r, cyp + r)
            val deg = Math.toDegrees(game.lastHurtAngle.toDouble()).toFloat()
            canvas.drawArc(tmpRect, deg - 40f, 80f, false, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
        }
        if (UiLogic.isDanger(game.hp, game.maxHp)) {
            // v4.77 危险视觉化统一：30% 线与 HUD 血条 alert 同口径（旧 25% 漂移），
            // alpha 随血深加重、封顶 130，reduceFlash 恒定不闪
            val hpFrac = game.hp.toFloat() / game.maxHp
            val va = UiLogic.dangerVignetteAlpha(hpFrac,
                0.5f + 0.5f * sin(animT * 5f), ControlSettings.reduceFlash)
            p.color = Color.argb(va, 200, 30, 30)
            p.style = Paint.Style.STROKE; p.strokeWidth = tile * 0.55f
            canvas.drawRect(0f, 0f, w, h, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
        }
        if (!game.isRush() && game.stairsX >= 0) {
            val exitRoom = game.rooms.firstOrNull { it.type == Game.RT_EXIT }
            val known = exitRoom != null && (exitRoom.visited || game.floorRevealed ||
                (game.veteranMapOwned && game.floorMutation != Game.MUT_FOG))
            if (known) {
                val sx = (game.stairsX + 0.5f) * tile - camX
                val sy = (game.stairsY + 0.5f) * tile - camY
                if (sx < 0f || sx > w || sy < 0f || sy > h) {
                    // v4.31：箭头以玩家锚点（50%×42%）为圆心，不再用屏心
                    val anchorX = w * CameraLogic.ANCHOR_X
                    val anchorY = h * CameraLogic.ANCHOR_Y
                    val ang = atan2(sy - anchorY, sx - anchorX)
                    val s = tile * 0.30f   // v4.35 评审团：箭头缩小减误触感
                    // v4.31 修复轮：箭头避让 HUD/小地图（五模型共识缺陷）
                    val safe = MapUi.exitArrowSafe(
                        (anchorX + cos(ang) * (minOf(w, h) * 0.40f)).coerceIn(28f, w - 28f),
                        (anchorY + sin(ang) * (minOf(w, h) * 0.40f)).coerceIn(28f, h - 28f),
                        s, width, hudInsetPx, resources.displayMetrics.density)
                    val ax = safe[0]; val ay = safe[1]
                    val ca = cos(ang); val sa = sin(ang)
                    drawPath.reset()
                    drawPath.moveTo(ax + ca * s, ay + sa * s)
                    drawPath.lineTo(ax - sa * s * 0.62f - ca * s * 0.5f, ay + ca * s * 0.62f - sa * s * 0.5f)
                    drawPath.lineTo(ax + sa * s * 0.62f - ca * s * 0.5f, ay - ca * s * 0.62f - sa * s * 0.5f)
                    drawPath.close()
                    // v4.21：出口箭头加深色描边，亮地面/掉落物上不发飘
                    p.color = Color.argb(220, 20, 14, 8)
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = tile * 0.07f
                    p.strokeJoin = Paint.Join.ROUND
                    canvas.drawPath(drawPath, p)
                    p.style = Paint.Style.FILL
                    p.strokeWidth = 1f
                    p.color = Color.argb(215, 255, 176, 64)   // v4.35 alpha 240→215
                    canvas.drawPath(drawPath, p)
                }
            }
        }
    }

    /** 右上角小地图：已探索房间按类型着色，当前房间白框。 */

    /** v1.7.5：悬浮 HUD 的高度（px），小地图画在它下方避免相撞；由 MainActivity 注入。 */
    var hudInsetPx = 0f

    // v3.8：Boss 大血条的淡出快照（Boss 死亡后按最后所见数值淡出 0.6 秒）
    private var bossBarName = ""
    private var bossBarHp = 0
    private var bossBarMax = 1
    private var bossBarEnraged = false
    private var bossBarPhase = 0     // v4.69：阶段快照（淡出期与名/血同口径）
    private var bossBarDiff = 1      // v4.69：难度快照（刻度线按当档门槛画，清单轮 GLM）
    private var bossGoneNs = 0L

    /** v3.8：Boss 大血条——目标走 Game.bossForBar（连战=场上存活 Boss；其余=与玩家同房）；
     *  狂暴后血条转红脉动；Boss 死后按快照淡出。
     *  v3.19：位置由屏幕下方中央改到顶部 HUD 下方——旧位（height−152dp）正落在操作键簇
     *  （药水/复活/攻击键）一带，右侧血量数字被药水键盖住只剩前半截（用户真机截图实证）；
     *  顶部新位在日志浮条（HUD+6 起、最长 3 行约 66dp）之下、战场上沿，整条不被任何键遮挡。
     *  头顶小血条不动，两者并存。 */
    private fun drawBossBar(canvas: Canvas, animT: Float) {
        val boss = Game.bossForBar(game.monsters, game.playerCell(), game.isRush())
        var alpha = 1f
        if (boss != null) {
            bossBarName = boss.name
            bossBarHp = boss.hp; bossBarMax = boss.maxHp; bossBarEnraged = boss.enraged
            bossBarPhase = game.bossPhaseNow(boss); bossBarDiff = game.difficulty
            bossGoneNs = 0L
        } else {
            if (bossBarName.isEmpty()) return
            if (bossGoneNs == 0L) bossGoneNs = System.nanoTime()
            alpha = 1f - (System.nanoTime() - bossGoneNs) / 600_000_000f
            if (alpha <= 0f) { bossBarName = ""; return }
        }
        val dens = resources.displayMetrics.density
        val bw = minOf(width * 0.66f, 430f * dens)
        val bh = 30f * dens
        val bx = (width - bw) / 2f
        val by = hudInsetPx + UiKit.hudBossTopDp * dens   // v4.18：纵向槽位走 UiKit 表（日志/委托浮条之下）
        if (by + bh > height * 0.45f) return   // 极矮屏宁可不画，也不压住战场中央
        val a = (alpha * 255).toInt().coerceIn(0, 255)
        val pad = 4f * dens
        p.color = Color.argb((205 * alpha).toInt().coerceIn(0, 255), 16, 12, 24)
        tmpRect.set(bx, by, bx + bw, by + bh)
        canvas.drawRect(tmpRect, p) // v4.25 Boss条直角石板
        val innerT = by + bh * 0.52f
        val innerB = by + bh - pad
        val innerH = innerB - innerT
        p.color = Color.argb(a, 60, 20, 20)
        tmpRect.set(bx + pad, innerT, bx + bw - pad, innerB)
        canvas.drawRect(tmpRect, p)
        val frac = (bossBarHp.toFloat() / bossBarMax).coerceIn(0f, 1f)
        if (frac > 0f) {
            val pulse = if (bossBarEnraged) 0.72f + 0.28f * sin(animT * 6f) else 1f
            p.color = if (bossBarEnraged)
                Color.argb(a, 255, (64 * pulse + 20).toInt().coerceIn(20, 100), 45)
            else Color.argb(a, 216, 56, 56)
            tmpRect.set(bx + pad, innerT, bx + pad + (bw - pad * 2) * frac, innerB)
            canvas.drawRect(tmpRect, p)
        }
        // v4.69：阶段刻度线（70/40%，简单档 60/30，按当档门槛动态画）
        p.color = Color.argb(a, 255, 255, 255)
        for (pct in Game.bossPhasePcts(bossBarDiff)) {
            val tx = bx + pad + (bw - pad * 2) * pct / 100f
            canvas.drawRect(tx - dens * 0.75f, innerT, tx + dens * 0.75f, innerB, p)
        }
        p.style = Paint.Style.STROKE
        p.strokeWidth = maxOf(1.5f, dens)
        p.color = if (bossBarEnraged) Color.argb(a, 255, 120, 60) else Color.argb(a, 245, 197, 66)
        tmpRect.set(bx, by, bx + bw, by + bh)
        canvas.drawRect(tmpRect, p) // v4.25 Boss条直角石板
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
        textPaint.alpha = a
        textPaint.textSize = bh * 0.4f
        textPaint.color = Color.WHITE
        val oldAlign = textPaint.textAlign
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(bossBarName + " · " + Game.BOSS_PHASE_NAMES[bossBarPhase],
            bx + pad * 2, by + bh * 0.4f, textPaint)   // v4.69：阶段名随血条
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("$bossBarHp/$bossBarMax", bx + bw - pad * 2, by + bh * 0.4f, textPaint)
        textPaint.textAlign = oldAlign
        textPaint.alpha = 255
    }

    /** v4.2：连击 HUD——连击 ≥ COMBO_SHOW_AT 时屏幕上方中央火焰色大字 + 窗口剩余细条。 */
    private fun drawCombo(canvas: Canvas) {
        if (game.combo < Game.COMBO_SHOW_AT) return
        val dens = resources.displayMetrics.density
        val cx = width / 2f
        val top = hudInsetPx + UiKit.hudComboTopDp * dens   // v4.18：槽位表（Boss 条下方，不重叠）
        textPaint.textSize = 30f * dens
        // v4.18：连击字加深色底衬——旧版火焰字直压亮色地砖/掉落物上发飘
        // v4.59：连击行追加距下一里程碑（50+ 不显）；字号随长度微缩防小屏溢出
        val toNext = Game.comboToNextMilestone(game.combo)
        val comboText = "🔥 ${game.combo} 连击" +
            if (toNext > 0) " · 距里程碑还差 $toNext" else ""
        if (toNext > 0) textPaint.textSize = 24f * dens
        val tw = textPaint.measureText(comboText)
        p.color = UiKit.scrimPill
        tmpRect.set(cx - tw / 2 - 14f * dens, top - 34f * dens,
            cx + tw / 2 + 14f * dens, top + 18f * dens)
        canvas.drawRect(tmpRect, p) // v4.25 连击底衬直角
        // v4.36 评审团：断连示警提前到 0.8 秒 + 字号脉冲（音效两家否决，只做视觉）
        val expiring = game.comboT <= 0.8f
        if (expiring) textPaint.textSize = 30f * dens * (1f + 0.08f * kotlin.math.sin(game.comboT * 25f))
        textPaint.color = if (expiring) Color.rgb(168, 156, 142) else Color.rgb(255, 138, 60)
        canvas.drawText(comboText, cx, top, textPaint)
        val bw = 120f * dens; val bh = 4f * dens
        val frac = (game.comboT / Game.COMBO_WINDOW).coerceIn(0f, 1f)
        p.color = Color.argb(120, 20, 16, 30)
        tmpRect.set(cx - bw / 2, top + 8f * dens, cx + bw / 2, top + 8f * dens + bh)
        canvas.drawRect(tmpRect, p)
        p.color = if (expiring) Color.rgb(168, 156, 142) else Color.rgb(255, 138, 60)
        tmpRect.set(cx - bw / 2, top + 8f * dens, cx - bw / 2 + bw * frac, top + 8f * dens + bh)
        canvas.drawRect(tmpRect, p)
        textPaint.color = Color.WHITE
    }

    /** v4.35 评审团：锁门房残敌计数——HUD 下方居中石板签，清怪进度可预期。 */
    private fun drawLockedRemaining(canvas: Canvas) {
        val n = game.lockedRemaining()
        if (n <= 0) return
        val dens = resources.displayMetrics.density
        val cx = width / 2f
        val top = hudInsetPx + UiKit.hudComboTopDp * dens + 34f * dens
        val label = "⚔ 残敌 $n"
        textPaint.textSize = 15f * dens
        val tw = textPaint.measureText(label)
        p.color = UiKit.scrimPill
        tmpRect.set(cx - tw / 2 - 10f * dens, top - 17f * dens,
            cx + tw / 2 + 10f * dens, top + 7f * dens)
        canvas.drawRect(tmpRect, p)
        // v4.37 评审团：残敌 ≤2 收尾阶段字转红，信息层级拉满
        textPaint.color = if (n <= 2) Color.rgb(255, 85, 85) else Color.rgb(244, 231, 186)
        canvas.drawText(label, cx, top, textPaint)
        textPaint.color = Color.WHITE
        // v4.37 评审团：签下方向微箭头指向最近残敌（近距隐藏不添乱，远距淡显）
        val near = game.lockedNearest()
        if (near != null && near[1] >= 3.5f) {
            val ang = near[0]
            val ax = cx; val ay = top + 16f * dens
            val r = 7f * dens
            val ca = kotlin.math.cos(ang); val sa = kotlin.math.sin(ang)
            val path = android.graphics.Path()
            path.moveTo(ax + ca * r, ay + sa * r)
            path.lineTo(ax - sa * r * 0.55f - ca * r * 0.5f, ay + ca * r * 0.55f - sa * r * 0.5f)
            path.lineTo(ax + sa * r * 0.55f - ca * r * 0.5f, ay - ca * r * 0.55f - sa * r * 0.5f)
            path.close()
            // v4.37 修复轮：箭头连续淡入（3.5→5 格）+ 深色描边，远距低对比底上也可扫到
            val fadeIn = ((near[1] - 3.5f) / 1.5f).coerceIn(0f, 1f)
            val baseA = if (near[1] > 9f) 170 else 235
            p.style = Paint.Style.STROKE; p.strokeWidth = 2.5f * dens
            p.color = Color.argb((200 * fadeIn).toInt(), 20, 14, 8)
            canvas.drawPath(path, p)
            p.style = Paint.Style.FILL
            p.color = Color.argb((baseA * fadeIn).toInt(), 255, 175, 95)
            canvas.drawPath(path, p)
        }
    }

    /** v4.21：小地图高度（px，与 MapUi 同公式）；MainActivity 据此把暂停键排在小地图下方。 */
    fun minimapHeightPx(): Float {
        if (width <= 0 || height <= 0) return 0f
        return MapUi.mapSizePx(width, resources.displayMetrics.density)
    }

    // v4.21：展开大地图状态（点小地图开、点任意处关；打开时 game.paused 冻结，
    // 关闭恢复。暂停菜单/按键编辑/回主页由 MainActivity 先 closeBigMap(false)
    // 再走各自的 paused 口径，杜绝「关地图顺手把菜单的暂停也解了」）
    var bigMapOpen = false
        private set
    // v4.59：大地图最近一帧面板几何（点房切手动钉命中用，与绘制同源不另算公式）
    private var bigOx = 0f; private var bigOy = 0f
    private var bigCell = 0f; private var bigOffX = 0f; private var bigOffY = 0f
    private var bigPanelW = 0f; private var bigPanelH = 0f
    private var bigMapNoPinHintUntilMs = 0L   // v4.59 修复轮：点未探索房即时提示截止时刻（防 no-op 误判卡顿）
    /** 大地图开/关通知（MainActivity 据此隐藏/恢复按键层与暂停键，干净模态层）。 */
    var onBigMapChanged: ((Boolean) -> Unit)? = null

    // v4.30 新手引导：开关/完成位由 MainActivity 从 prefs 灌入，完成位变化回调落盘
    var guideEnabled = true
    var guideMask = 0
    var onGuideMaskChanged: ((Int) -> Unit)? = null
    // v4.43：局内目标提示开关 + 首次系统提示完成位（MainActivity 从 prefs 灌入）
    var objectiveEnabled = true
    var hudLogVisible = false   // v4.77：MainActivity 同步日志浮条在场，目标条避让
    var hudLogHeightPx = 0f     // v4.77：日志浮条实测高度（审查 P1）
    var tipMask = 0
    var onTipMaskChanged: ((Int) -> Unit)? = null
    private var tipShown = -1
    private var tipShownAtMs = 0L
    private val guideNextRect = RectF()
    private val guideSkipRect = RectF()
    private var guideStepShown = -1
    var onGuideStepChanged: ((Int) -> Unit)? = null
    private fun setGuideStep(step: Int) {
        if (guideStepShown != step) {
            guideStepShown = step
            onGuideStepChanged?.invoke(step)
        }
    }

    /**
     * v4.21：地图点按入口（ControlsView 在战斗键/摇杆判定之前转发）。
     * 返回 true = 本次点按被地图/引导消费。已因弹窗/菜单 paused 时不抢（热区只在
     * 正常游玩时生效）；连战无小地图不响应。
     * v4.30：引导「知道了/跳过引导」按钮同走此入口（绘制时登记热区）。
     */
    fun handleMapTap(x: Float, y: Float): Boolean {
        if (bigMapOpen) {
            // v4.59：点已探索/看透房切换手动钉（不关图）；点未探索房 no-op 不关不泄露；
            // 点面板外/图例/非房间缝隙才关图。单格远超 48dp，热区无虞。
            if (bigCell > 0f && x >= bigOx && x < bigOx + bigPanelW &&
                y >= bigOy && y < bigOy + bigPanelH) {
                val cx = kotlin.math.floor((x - bigOx - bigOffX) / bigCell).toInt()
                val cy = kotlin.math.floor((y - bigOy - bigOffY) / bigCell).toInt()
                val room = game.rooms.firstOrNull { it.cx == cx && it.cy == cy }
                if (room != null) {
                    if (game.toggleManualPin(room)) invalidate()
                    else {
                        // v4.59 修复轮（MiMo）：未探索房 no-op 给即时提示，不关图不泄露房型
                        bigMapNoPinHintUntilMs = System.currentTimeMillis() + 1200
                        invalidate()
                    }
                    return true
                }
            }
            closeBigMap(); return true
        }
        if (tipShown >= 0 && game.state == Game.STATE_PLAYING && !game.paused &&
            guideNextRect.contains(x, y)) {
            tipMask = ObjectiveLogic.markTip(tipMask, tipShown)
            onTipMaskChanged?.invoke(tipMask)
            tipShown = -1
            invalidate(); return true
        }
        if (guideStepShown >= 0 && game.state == Game.STATE_PLAYING && !game.paused) {
            if (guideSkipRect.contains(x, y)) {
                guideMask = GuideLogic.MASK_ALL
                onGuideMaskChanged?.invoke(guideMask)
                setGuideStep(-1)
                invalidate(); return true
            }
            if (guideNextRect.contains(x, y)) {
                guideMask = GuideLogic.markDone(guideMask, guideStepShown)
                onGuideMaskChanged?.invoke(guideMask)
                invalidate(); return true
            }
        }
        if (game.isRush() || game.state != Game.STATE_PLAYING || game.paused) return false
        if (width <= 0) return false
        if (!MapUi.minimapHit(x, y, width, hudInsetPx, resources.displayMetrics.density)) return false
        bigMapOpen = true
        onBigMapChanged?.invoke(true)
        game.paused = true
        game.joyX = 0f; game.joyY = 0f; game.attackHeld = false
        invalidate()
        return true
    }

    /** v4.30：大地图模态层触摸拦截——按键层隐藏后触摸落到 GameView，任意点按只关地图。 */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bigMapOpen && event.actionMasked == MotionEvent.ACTION_DOWN) {
            handleMapTap(event.x, event.y); return true   // v4.59：点房切钉/点外关图同入口
        }
        return super.onTouchEvent(event)
    }

    /** 关闭大地图；restorePause=false 时不碰 game.paused（调用方接管暂停口径）。 */
    fun closeBigMap(restorePause: Boolean = true) {
        if (!bigMapOpen) return
        bigMapOpen = false
        onBigMapChanged?.invoke(false)
        if (restorePause) game.paused = false
        invalidate()
    }

    /** 本层应在地图上画出的房间（探索口径唯一判定，小/大地图与图例共用）：
     *  已探索、或看透本层、或旧地图提示的出口房（只画框不给字）。 */
    // v4.34：复用列表（小地图每帧调用，旧版每帧 filter 新建列表）
    private val visibleRoomsBuf = ArrayList<Game.FloorRoom>()
    private val doorPairsBuf = HashMap<Int, FloatArray>()
    private val doorPairPool = ArrayList<FloatArray>()
    private val corridorPairsBuf = HashSet<Int>()
    /** v4.40 前线房掩码（现算）：与已探索相邻的未探索房给门后预览；
     *  看透本层时无前线（全亮口径不变）；雾变异层预览失效（同旧地图口径）。 */
    // v4.56：frontier 掩码每帧只算一次——旧版 roomSymbolOf/isFrontier
    // 每房重算并 new IntArray(doors*2)，presentMapSymbols 再算一遍
    // （O(房×门)+每帧分配）。现 visibleMapRooms（每帧地图绘制入口，
    // 小/大地图都先调它）force 重算并存字段，本帧后续 roomSymbolOf/
    // isFrontier/presentMapSymbols 只读字段；pairs 缓冲复用零分配。
    // 判定口径与旧版逐值一致。
    private var frontierFrameMask: Int? = null
    private var frontierPairsBuf = IntArray(0)
    private fun frontierMaskNow(force: Boolean = false): Int {
        if (!force) frontierFrameMask?.let { return it }
        val mask = if (game.floorRevealed || game.floorMutation == Game.MUT_FOG) 0 else {
            var visitedMask = 0
            for (r in game.rooms) if (r.visited && r.cell in 0..30)
                visitedMask = visitedMask or (1 shl r.cell)
            val doors = game.doors
            if (frontierPairsBuf.size < doors.size * 2) frontierPairsBuf = IntArray(doors.size * 2)
            doors.forEachIndexed { i, d -> frontierPairsBuf[i * 2] = d.roomA; frontierPairsBuf[i * 2 + 1] = d.roomB }
            // MapUi.frontierMask 按 pairs 全长遍历，须传恰长视图：缓冲恰长时
            // 直传，否则 copyOf 截断（仅换层 doors 变少时，非每帧）
            val pairs = if (frontierPairsBuf.size == doors.size * 2) frontierPairsBuf
                else frontierPairsBuf.copyOf(doors.size * 2)
            MapUi.frontierMask(visitedMask, pairs)
        }
        frontierFrameMask = mask
        return mask
    }
    private fun isFrontier(r: Game.FloorRoom): Boolean =
        !r.visited && r.cell in 0..30 && (frontierMaskNow() shr r.cell) and 1 == 1

    // v4.58：地图帧内快照——Boss 所在房/已探索房掩码+cell→房表，每帧入口算一次；
    // 旧版 roomSymbolOf 每房 monsters.any 扫描、图例再算一遍、走廊每门 rooms.firstOrNull，
    // 合计每帧 O(房×怪+门×房)。判定口径逐值不变（cell 越界 0..30 时回退旧扫描）。
    private var bossFrameMask = 0
    private var visitedFrameMask = 0
    private val roomByCellFrame = arrayOfNulls<Game.FloorRoom>(31)
    private fun bossHereFrame(cell: Int): Boolean =
        if (cell in 0..30) MapUi.maskHas(bossFrameMask, cell)
        else game.monsters.any { it.isBoss && it.roomCell == cell }
    private fun roomByCellFrame(cell: Int): Game.FloorRoom? =
        if (cell in 0..30) roomByCellFrame[cell]
        else game.rooms.firstOrNull { it.cell == cell }

    private fun visibleMapRooms(): List<Game.FloorRoom> {
        val revealAll = game.floorRevealed
        val frontier = frontierMaskNow(force = true)   // v4.56：每帧入口重算一次
        bossFrameMask = 0
        for (m in game.monsters) if (m.isBoss && m.roomCell in 0..30)
            bossFrameMask = bossFrameMask or (1 shl m.roomCell)
        visitedFrameMask = 0
        roomByCellFrame.fill(null)
        for (r in game.rooms) if (r.cell in 0..30) {
            roomByCellFrame[r.cell] = r
            if (r.visited) visitedFrameMask = visitedFrameMask or (1 shl r.cell)
        }
        visibleRoomsBuf.clear()
        for (r in game.rooms) {
            val showExit = ((game.veteranMapOwned && game.floorMutation != Game.MUT_FOG) || revealAll) &&
                r.type == Game.RT_EXIT
            val showPreview = r.cell in 0..30 && (frontier shr r.cell) and 1 == 1
            if (r.visited || revealAll || showExit || showPreview) visibleRoomsBuf.add(r)
        }
        return visibleRoomsBuf
    }

    /** 某房主符号（未探索且未看透不给字防泄露；口径见 MapUi.roomSymbol）。 */
    private fun roomSymbolOf(r: Game.FloorRoom): MapUi.MapSymbol? {
        if (!r.visited && !game.floorRevealed) {
            // v4.40 门后预览：前线房只露房型大类（不露种类/黑市）
            return if (isFrontier(r)) MapUi.previewSymbol(r.type,
                bossHereFrame(r.cell)) else null
        }
        return MapUi.roomSymbol(
            r.type,
            bossHere = bossHereFrame(r.cell),
            npcKindHere = if (game.npcCell == r.cell) game.npcKind else -1,
            eventKindHere = if (game.eventCell == r.cell) game.eventKind else -1,
            blackHere = game.hasBlackMarket && game.blackCell == r.cell
        )
    }

    /** v4.30：本层已实际画出的符号集（动态图例数据源，与绘制同一判定不漂移）。 */
    private fun presentMapSymbols(visible: List<Game.FloorRoom>): Set<MapUi.MapSymbol> {
        val out = HashSet<MapUi.MapSymbol>()
        out += MapUi.MapSymbol.PLAYER
        out += MapUi.MapSymbol.CURRENT
        for (r in visible) roomSymbolOf(r)?.let { out += it }
        if (game.doors.any { d ->
                MapUi.maskHas(visitedFrameMask, d.roomA) ||
                    MapUi.maskHas(visitedFrameMask, d.roomB) ||
                    (game.floorRevealed &&
                        (roomByCellFrame(d.roomA) != null || roomByCellFrame(d.roomB) != null)) ||
                    // cell 越界时掩码恒假，回退旧扫描保口径逐值一致
                    ((d.roomA !in 0..30 || d.roomB !in 0..30) && game.rooms.any {
                        (it.cell == d.roomA || it.cell == d.roomB) &&
                            (it.visited || game.floorRevealed) })
            }) out += MapUi.MapSymbol.DOOR
        if (game.trialStairsX >= 0 && visible.any { it.type == Game.RT_EXIT && (it.visited || game.floorRevealed) })
            out += MapUi.MapSymbol.TRIAL
        if (game.secretFound && game.secretWallX >= 0 && game.secretW > 0)
            out += MapUi.MapSymbol.SECRET
        if (visible.any { game.autoPinRoom(it) }) out += MapUi.MapSymbol.PIN
        out += MapUi.MapSymbol.MANUAL_PIN   // v4.59：图例常驻手动钉条目（教点房钉/取消）
        if (visible.any { isFrontier(it) }) out += MapUi.MapSymbol.PREVIEW
        return out
    }

    private fun drawMinimap(canvas: Canvas, animT: Float) {
        // v3.8：Boss 连战是单房间竞技场，小地图无信息量——自动隐藏（暂停键随之上移补位）
        // v4.30：大地图模态打开时小地图不画（干净模态层）
        if (game.isRush() || game.isArena() || bigMapOpen) return   // v4.88 竞技场同连战隐藏小地图
        val dens = resources.displayMetrics.density
        val rect = MapUi.minimapRect(width, hudInsetPx, dens)
        drawMapPanel(canvas, rect[0], rect[1], rect[2], rect[2], MapUi.cellPx(width, dens),
            MapUi.PAD_DP * dens, MapUi.PAD_DP * dens, animT, big = false)
    }

    /**
     * v4.30：展开大地图——干净模态层（全屏近不透明遮罩，按键/暂停键由
     * MainActivity 隐藏，小地图不画，触摸只关地图，返回键只关地图）；
     * 面板占屏宽 94%（≥55% 目标），内容按已探索包围盒居中放大不偏右下；
     * 图例动态化只列本层已画符号、两列压缩。
     */
    private fun drawBigMap(canvas: Canvas, animT: Float) {
        if (!bigMapOpen) return
        val dens = resources.displayMetrics.density
        p.color = Color.argb(246, 7, 7, 11)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
        val visible = visibleMapRooms()
        val legend = MapUi.legendFor(presentMapSymbols(visible))
        val rows = (legend.size + 1) / 2
        val rowH = 26f * dens  // v4.32 图例行高
        val bw = if (visible.isEmpty()) 3 else visible.maxOf { it.cx } - visible.minOf { it.cx } + 1
        val bh = if (visible.isEmpty()) 3 else visible.maxOf { it.cy } - visible.minOf { it.cy } + 1
        val rect = MapUi.bigPanelRect(width, height, bw, bh)
        val panelW = rect[0]; val panelH = rect[1]
        val legendW = width * 0.94f
        val titleH = 34f * dens
        val legendH = rows * rowH + 14f * dens
        val closeH = 30f * dens
        val totalH = titleH + panelH + legendH + closeH
        val ox = (width - panelW) / 2f
        val legendOx = (width - legendW) / 2f
        val oy = ((height - 40f * dens - totalH) / 2f).coerceAtLeast(28f * dens) + titleH
        PixelText.draw(canvas, "第 ${game.floor} 层 · ${Game.THEME_NAMES[curTheme]}",
            width / 2f, oy - 12f * dens, 18f * dens, UiKit.legendText)
        val pad = minOf(panelW, panelH) * 0.035f
        val fit = if (visible.isEmpty()) floatArrayOf(panelW / 3f, pad, pad)
            else MapUi.bigFit(panelW, panelH, pad,
                visible.minOf { it.cx }, visible.minOf { it.cy },
                visible.maxOf { it.cx }, visible.maxOf { it.cy })
        bigOx = ox; bigOy = oy; bigCell = fit[0]; bigOffX = fit[1]; bigOffY = fit[2]
        bigPanelW = panelW; bigPanelH = panelH   // v4.59：登记几何供点房切钉命中
        drawMapPanel(canvas, ox, oy, panelW, panelH, fit[0], fit[1], fit[2], animT, big = true)
        val panel = panelH // 图例纵向接面板底（横向另用 legendW/legendOx）
        // 动态图例（两列，字形/颜色与地图同源 MapSymbol）
        val legendTop = oy + panel + 24f * dens
        val plateTop = oy + panel + 8f * dens
        val plateBottom = legendTop + (rows - 1) * rowH + 12f * dens
        p.color = UiKit.legendPlate
        canvas.drawRect(legendOx, plateTop, legendOx + legendW, plateBottom, p)
        p.color = Color.argb(190, 122, 140, 160)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * dens
        canvas.drawRect(legendOx, plateTop, legendOx + legendW, plateBottom, p)
        p.style = Paint.Style.FILL; p.strokeWidth = 1f
        val oldAlign = textPaint.textAlign
        textPaint.textAlign = Paint.Align.LEFT
        val colW = legendW / 2f
        legend.forEachIndexed { i, sym ->
            val lx = legendOx + (i % 2) * colW + 16f * dens
            val ly = legendTop + (i / 2) * rowH
            when (sym) {
                MapUi.MapSymbol.PLAYER -> {
                    p.color = Color.rgb(20, 16, 32)
                    canvas.drawCircle(lx + 10f * dens, ly - 5f * dens, 7.5f * dens, p)
                    p.color = Color.WHITE
                    canvas.drawCircle(lx + 10f * dens, ly - 5f * dens, 5.5f * dens, p)
                }
                MapUi.MapSymbol.CURRENT -> {
                    p.color = sym.color
                    p.style = Paint.Style.STROKE; p.strokeWidth = 2f * dens
                    canvas.drawRect(lx + 2f * dens, ly - 13f * dens,
                        lx + 18f * dens, ly + 3f * dens, p)
                    p.style = Paint.Style.FILL; p.strokeWidth = 1f
                }
                MapUi.MapSymbol.DOOR -> {
                    p.color = sym.color
                    canvas.drawRect(lx + 0f * dens, ly - 8f * dens,
                        lx + 13f * dens, ly - 2f * dens, p)
                    canvas.drawRect(lx + 16f * dens, ly - 15f * dens,
                        lx + 21f * dens, ly + 2f * dens, p)  // v4.32 修复轮图例门字形放大对齐
                }
                MapUi.MapSymbol.PIN -> {
                    p.color = Color.argb(255, 216, 178, 96)
                    canvas.drawCircle(lx + 10f * dens, ly - 9f * dens, 5.5f * dens, p)
                    p.color = Color.argb(255, 255, 84, 64)
                    canvas.drawCircle(lx + 10f * dens, ly - 9f * dens, 3.5f * dens, p)
                    p.color = Color.argb(210, 216, 178, 96)
                    drawPath.reset()
                    drawPath.moveTo(lx + 6f * dens, ly - 5f * dens)
                    drawPath.lineTo(lx + 14f * dens, ly - 5f * dens)
                    drawPath.lineTo(lx + 10f * dens, ly + 3f * dens)
                    drawPath.close()
                    canvas.drawPath(drawPath, p)
                }
                else -> PixelText.draw(canvas, sym.glyph, lx + 10f * dens, ly,
                    17f * dens, UiKit.desat(sym.color, 0.15f, 1.0f))  // v4.32 字形放大提亮
            }
            textPaint.textSize = 15f * dens  // v4.32 图例字号
            textPaint.color = UiKit.legendText
            canvas.drawText(sym.label, lx + 30f * dens, ly, textPaint)
        }
        textPaint.textAlign = oldAlign
        textPaint.color = UiKit.legendText
        textPaint.textSize = 13.5f * dens  // v4.32 关闭提示提亮
        val hintText = if (System.currentTimeMillis() < bigMapNoPinHintUntilMs)
            "未探索的房间不能钉——先去探索它" else "点房间钉/取消手动钉 · 点地图外或返回键关闭（游戏已暂停）"
        canvas.drawText(hintText, width / 2f,
            plateBottom + 20f * dens, textPaint)
        textPaint.color = Color.WHITE
    }

    /**
     * 地图面板（小地图/大地图共用绘制，符号同源 MapUi.MapSymbol）。
     * v4.30 绘制序：底板 → 走廊（已探索实线/未探索虚线，不再圆点串）→ 房间
     * （石板填充+房型字，玩家所在房字让位左上）→ 密室 → 门墙线缺口短矩形 →
     * 当前房金框呼吸 + 玩家白芯深描边最后绘制（永不被字/标记压住）。
     * offX/offY 为格坐标 (0,0) 房左上角相对面板左上角偏移（大地图包围盒居中用）。
     */
    private fun drawMapPanel(canvas: Canvas, ox: Float, oy: Float,
                             panelW: Float, panelH: Float,
                             cell: Float, offX: Float, offY: Float,
                             animT: Float, big: Boolean) {
        val dens = resources.displayMetrics.density
        p.color = if (big) Color.argb(248, 13, 15, 20) else Color.argb(248, 17, 20, 24)
        tmpRect.set(ox, oy, ox + panelW, oy + panelH)
        canvas.drawRect(tmpRect, p)
        p.color = Color.BLACK
        p.style = Paint.Style.STROKE; p.strokeWidth = maxOf(1f, dens)
        canvas.drawRect(tmpRect, p)
        p.color = Color.argb(220, 138, 151, 168)
        p.strokeWidth = 1.5f * dens
        canvas.drawRect(tmpRect, p)
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
        val pc = game.playerCell()
        val visible = visibleMapRooms()
        // v4.34：可见格位掩码（旧版每帧 map+toSet）
        var visibleMask = 0
        for (r in visible) if (r.cell in 0..30) visibleMask = visibleMask or (1 shl r.cell)
        fun cellVisible(cell: Int) = cell in 0..30 && (visibleMask shr cell) and 1 == 1
        fun roomX(cx: Int) = ox + offX + cx * cell
        fun roomY(cy: Int) = oy + offY + cy * cell
        // ---- 走廊：房间对去重，中心连线；一端已探索即画（虚线通向未探索）----
        corridorPairsBuf.clear(); val pairs = corridorPairsBuf
        for (d in game.doors) {
            val key = minOf(d.roomA, d.roomB) * 16 + maxOf(d.roomA, d.roomB)
            if (!pairs.add(key)) continue
            val ra = roomByCellFrame(d.roomA) ?: continue
            val rb = roomByCellFrame(d.roomB) ?: continue
            if (!game.floorRevealed && !ra.visited && !rb.visited) continue
            val dashed = MapUi.corridorDashed(ra.visited, rb.visited, game.floorRevealed)
            p.color = if (dashed) Color.argb(150, 150, 158, 178)
                      else Color.argb(215, 188, 176, 150)
            p.style = Paint.Style.STROKE
            p.strokeWidth = maxOf(2f, minOf(cell * 0.085f, 6f * dens))
            p.strokeCap = Paint.Cap.ROUND
            p.pathEffect = if (dashed) dashEffect(
                minOf(cell * 0.16f, 13f * dens),
                minOf(cell * 0.11f, 9f * dens)) else null
            // 未探索端只画到两房中点（门位）为止：虚线示意通向，不伸进未画房间泄露布局
            var x1 = roomX(ra.cx) + cell / 2f; var y1 = roomY(ra.cy) + cell / 2f
            var x2 = roomX(rb.cx) + cell / 2f; var y2 = roomY(rb.cy) + cell / 2f
            val mx = (x1 + x2) / 2f; val my = (y1 + y2) / 2f
            if (!cellVisible(ra.cell)) { x1 = mx; y1 = my }
            if (!cellVisible(rb.cell)) { x2 = mx; y2 = my }
            canvas.drawLine(x1, y1, x2, y2, p)
            p.pathEffect = null
            p.strokeCap = Paint.Cap.BUTT
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
        }
        // ---- 房间 ----
        textPaint.isFakeBoldText = true
        textPaint.setShadowLayer(2f * dens, 0f, 1f * dens, Color.argb(220, 0, 0, 0))
        for (r in visible) {
            val rx = roomX(r.cx); val ry = roomY(r.cy)
            val sym = roomSymbolOf(r)
            val accent = sym?.color ?: Color.rgb(168, 176, 198)
            p.color = if (r.cell == pc) Color.rgb(52, 58, 76) else Color.rgb(27, 30, 41)
            val inset = maxOf(2f, cell * 0.045f)
            tmpRect.set(rx + inset, ry + inset, rx + cell - inset, ry + cell - inset)
            canvas.drawRect(tmpRect, p)
            // 房型色细边（特殊房一眼分色，普通房钢灰）
            p.color = if (sym != null) UiKit.desat(accent, 0.35f, 0.75f)
                      else Color.argb(120, 138, 151, 168)
            p.style = Paint.Style.STROKE
            p.strokeWidth = maxOf(1f, cell * 0.03f)
            canvas.drawRect(tmpRect, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            // v4.40 前线预览房：虚框+压暗填充，与已探索实框一眼区分
            val preview = isFrontier(r)
            if (preview) {
                p.color = Color.argb(120, 13, 16, 24)
                canvas.drawRect(tmpRect, p)
                p.color = Color.argb(200, 159, 180, 204)
                p.style = Paint.Style.STROKE
                p.strokeWidth = maxOf(1.5f, cell * 0.04f)
                p.pathEffect = dashEffect(minOf(cell * 0.14f, 11f * dens),
                    minOf(cell * 0.10f, 8f * dens))
                canvas.drawRect(tmpRect, p)
                p.pathEffect = null
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
                // 危度红点（右上角，点数=危度档 1怪/2英战/3王）
                val tier = MapUi.dangerTier(r.type, bossHereFrame(r.cell))
                for (k in 0 until if (tier >= 3) 0 else tier) {
                    val px = rx + cell * (0.85f - k * 0.17f)
                    val py = ry + cell * 0.16f
                    p.color = Color.rgb(20, 16, 32)
                    canvas.drawCircle(px, py, minOf(cell * 0.085f, 6f * dens), p)
                    p.color = Color.argb(255, 230, 84, 66)
                    canvas.drawCircle(px, py, minOf(cell * 0.065f, 4.6f * dens), p)
                }
                // 利好金点（左上角：宝/商/事/人，无危有收益）
                if (tier == 0 && r.type != Game.RT_EXIT && r.type != Game.RT_START) {
                    val dxp = rx + cell * 0.15f; val dyp = ry + cell * 0.16f
                    val dr = minOf(cell * 0.09f, 6.5f * dens)
                    p.color = Color.rgb(20, 16, 32)
                    drawPath.reset()
                    drawPath.moveTo(dxp, dyp - dr); drawPath.lineTo(dxp + dr, dyp)
                    drawPath.lineTo(dxp, dyp + dr); drawPath.lineTo(dxp - dr, dyp)
                    drawPath.close(); canvas.drawPath(drawPath, p)
                    p.color = Color.argb(255, 255, 214, 110)
                    val dr2 = dr * 0.72f
                    drawPath.reset()
                    drawPath.moveTo(dxp, dyp - dr2); drawPath.lineTo(dxp + dr2, dyp)
                    drawPath.lineTo(dxp, dyp + dr2); drawPath.lineTo(dxp - dr2, dyp)
                    drawPath.close(); canvas.drawPath(drawPath, p)
                }
            }
            // 未探索的出口提示房（旧地图）橙色描边，与已探索房区分
            if (!r.visited && !game.floorRevealed && !preview) {
                p.color = Color.argb(190, 226, 164, 96)
                p.style = Paint.Style.STROKE
                p.strokeWidth = maxOf(1.5f, cell * 0.045f)
                canvas.drawRect(tmpRect, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            // 已探索房间内的石柱障碍点
            p.color = Color.argb(200, 24, 26, 36)
            for (yy in r.y0 until r.y0 + Game.CH) for (xx in r.x0 until r.x0 + Game.CW) {
                if (game.tile(xx, yy) != Game.T_PILLAR) continue
                val dxp = rx + (xx - r.x0 + 0.5f) / Game.CW * cell
                val dyp = ry + (yy - r.y0 + 0.5f) / Game.CH * cell
                val ds = minOf(cell * 0.085f, 5f * dens)
                canvas.drawRect(dxp - ds, dyp - ds, dxp + ds, dyp + ds, p)
            }
            // 房型字（单一符号源）；已用事件/已结算挑战转灰；玩家所在房字让位左上
            if (sym != null) {
                var col = UiKit.desat(sym.color, 0.3f, 0.92f)
                if (r.type == Game.RT_EVENT && game.eventCell == r.cell && game.eventUsed)
                    col = Color.rgb(165, 165, 165)
                if (r.type == Game.RT_CHALLENGE && game.challengeState == Game.CHALLENGE_STATE_DONE)
                    col = Color.rgb(165, 165, 165)
                val inCurrent = r.cell == pc
                val size = (if (big) minOf(cell * 0.36f, 26f * dens) else cell * 0.46f) *  // v4.32 小地图字防贴边
                    (if (inCurrent) 0.62f else 1f)
                val gx = if (inCurrent) rx + cell * 0.22f else rx + cell / 2f
                val gy = if (inCurrent) ry + cell * 0.30f
                         else ry + cell / 2f + size * 0.36f
                val glyphAlpha = when {
                    preview -> 175  // v4.40 预览字半亮，未进先知大类
                    r.visited || !game.floorRevealed -> 255
                    else -> 150
                }
                val outlineCol = if (sym == MapUi.MapSymbol.BOSS)
                    Color.rgb(192, 57, 43) else Color.rgb(10, 12, 18)
                val ow2 = maxOf(1f, dens)
                for ((odx, ody) in listOf(-ow2 to 0f, ow2 to 0f, 0f to -ow2, 0f to ow2))
                    PixelText.draw(canvas, sym.glyph, gx + odx, gy + ody, size, outlineCol, glyphAlpha)
                PixelText.draw(canvas, sym.glyph, gx, gy, size, col, glyphAlpha)
            }
            // 已探索未清的战斗/精英/挑战房右上角红点（残怪提示，与玩家白点异形异色）
            if (r.visited && !r.cleared &&
                (r.type == Game.RT_COMBAT || r.type == Game.RT_ELITE || r.type == Game.RT_CHALLENGE)) {
                p.color = Color.rgb(20, 16, 32)
                canvas.drawCircle(rx + cell * 0.87f, ry + cell * 0.13f, minOf(cell * 0.095f, 6.5f * dens), p)
                p.color = Color.argb(255, 205, 96, 84)
                canvas.drawCircle(rx + cell * 0.87f, ry + cell * 0.13f, minOf(cell * 0.075f, 5f * dens), p)
            }
            // 自动地图钉（未用完事件/未买空商店/NPC 在场）左上角
            if (game.autoPinRoom(r)) {
                val pulse = if (game.perfTier >= Perf.TIER_SAVER) 1f
                    else 1f + 0.25f * sin(animT * 5f)
                val pinX = rx + cell * 0.14f; val pinY = ry + cell * 0.14f
                p.color = Color.argb(255, 216, 178, 96)
                canvas.drawCircle(pinX, pinY, cell * 0.068f * pulse, p)
                p.color = Color.argb(255, 255, 84, 64)
                canvas.drawCircle(pinX, pinY, cell * 0.045f * pulse, p)
                p.color = Color.argb(210, 216, 178, 96)
                drawPath.reset()
                drawPath.moveTo(pinX - cell * 0.05f, pinY + cell * 0.06f)
                drawPath.lineTo(pinX + cell * 0.05f, pinY + cell * 0.06f)
                drawPath.lineTo(pinX, pinY + cell * 0.24f)
                drawPath.close()
                canvas.drawPath(drawPath, p)
            }
            // v4.59：手动图钉右下青菱（自动金钉左上圆钉、残怪红点右上，三者位置+形状+颜色全分）
            if (game.manualPinned(r)) {
                val mx = rx + cell * 0.86f; val my = ry + cell * 0.86f
                val mr = minOf(cell * 0.11f, 9f * dens)
                p.color = Color.rgb(10, 18, 24)
                drawPath.reset()
                drawPath.moveTo(mx, my - mr); drawPath.lineTo(mx + mr, my)
                drawPath.lineTo(mx, my + mr); drawPath.lineTo(mx - mr, my); drawPath.close()
                canvas.drawPath(drawPath, p)
                p.color = MapUi.MapSymbol.MANUAL_PIN.color
                val mr2 = mr * 0.72f
                drawPath.reset()
                drawPath.moveTo(mx, my - mr2); drawPath.lineTo(mx + mr2, my)
                drawPath.lineTo(mx, my + mr2); drawPath.lineTo(mx - mr2, my); drawPath.close()
                canvas.drawPath(drawPath, p)
            }
            // 试炼门与楼梯同在出口房：房角小「试」（单一符号源，图例动态跟随）
            if (game.trialStairsX >= 0 && r.type == Game.RT_EXIT && (r.visited || game.floorRevealed) &&
                (game.trialStairsY / Game.CH) * 3 + (game.trialStairsX / Game.CW) == r.cell) {
                val ts = MapUi.MapSymbol.TRIAL
                PixelText.draw(canvas, ts.glyph, rx + cell * 0.78f, ry + cell * 0.32f,
                    minOf(cell * 0.24f, 17f * dens), UiKit.desat(ts.color, 0.3f, 0.92f))
            }
        }
        // ---- 密室：未发现不画；发现后按实际位置（单一符号源「密」）----
        if (game.secretFound && game.secretWallX >= 0 && game.secretW > 0) {
            val sx = ox + offX + game.secretX0 * (cell / Game.CW)
            val sy = oy + offY + game.secretY0 * (cell / Game.CH)
            val sw = game.secretW * (cell / Game.CW)
            val sh = game.secretH * (cell / Game.CH)
            p.color = Color.rgb(52, 54, 66)
            tmpRect.set(sx, sy, sx + sw, sy + sh)
            canvas.drawRect(tmpRect, p)
            p.color = Color.argb(170, 200, 174, 110)
            p.style = Paint.Style.STROKE
            p.strokeWidth = maxOf(1f, cell * 0.028f)
            canvas.drawRect(tmpRect, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            val secSize = minOf(cell * 0.34f, sw * 0.85f)
            PixelText.draw(canvas, MapUi.MapSymbol.SECRET.glyph,
                sx + sw / 2, sy + sh / 2 + secSize * 0.36f, secSize,
                UiKit.desat(MapUi.MapSymbol.SECRET.color, 0.3f, 0.92f))
        }
        // ---- 门：墙线缺口短矩形（房间对去重取门位均值，沿墙方向；非白点）----
        // v4.34 复用 map+数组池（旧版每帧新建 HashMap+FloatArray）
        for (e in doorPairsBuf.values) doorPairPool.add(e)
        doorPairsBuf.clear()
        val doorPairs = doorPairsBuf // key -> [sumX,sumY,count,roomA,roomB]
        for (d in game.doors) {
            val key = minOf(d.roomA, d.roomB) * 16 + maxOf(d.roomA, d.roomB)
            val e = doorPairs.getOrPut(key) {
                val a = if (doorPairPool.isEmpty()) FloatArray(5)
                        else doorPairPool.removeAt(doorPairPool.size - 1)
                a[0] = 0f; a[1] = 0f; a[2] = 0f
                a[3] = d.roomA.toFloat(); a[4] = d.roomB.toFloat(); a
            }
            e[0] += d.x + 0.5f; e[1] += d.y + 0.5f; e[2] += 1f
        }
        for ((_, e) in doorPairs) {
            val ra = game.rooms.firstOrNull { it.cell == e[3].toInt() } ?: continue
            val rb = game.rooms.firstOrNull { it.cell == e[4].toInt() } ?: continue
            if (!game.floorRevealed && !ra.visited && !rb.visited) continue
            if (!cellVisible(ra.cell) && !cellVisible(rb.cell)) continue
            val dxp = ox + offX + (e[0] / e[2]) / Game.CW * cell
            val dyp = oy + offY + (e[1] / e[2]) / Game.CH * cell
            val horizontalWall = ra.cy != rb.cy // 上下相邻：墙是横线，缺口横矩形
            val len = minOf(cell * 0.30f, 30f * dens); val thick = maxOf(3f, minOf(cell * 0.09f, 6f * dens))  // v4.32 门缺口加长加粗
            p.color = Color.rgb(13, 15, 20) // 缺口底（盖住墙线/走廊端）
            if (horizontalWall) canvas.drawRect(dxp - len / 2, dyp - thick, dxp + len / 2, dyp + thick, p)
            else canvas.drawRect(dxp - thick, dyp - len / 2, dxp + thick, dyp + len / 2, p)
            p.color = MapUi.MapSymbol.DOOR.color
            if (horizontalWall) canvas.drawRect(dxp - len / 2, dyp - thick / 2, dxp + len / 2, dyp + thick / 2, p)
            else canvas.drawRect(dxp - thick / 2, dyp - len / 2, dxp + thick / 2, dyp + len / 2, p)
        }
        // ---- 当前房金框呼吸 + 玩家白芯深描边：最后绘制，永不被压 ----
        val cur = game.rooms.firstOrNull { it.cell == pc }
        if (cur != null && cellVisible(cur.cell)) {
            val rx = roomX(cur.cx); val ry = roomY(cur.cy)
            val breathe = if (game.perfTier >= Perf.TIER_SAVER) 230
                else (200 + 55 * sin(animT * 4f)).toInt().coerceIn(140, 255)
            p.color = Color.argb(breathe, 255, 214, 110)
            p.style = Paint.Style.STROKE
            p.strokeWidth = maxOf(2f, minOf(cell * 0.05f, 3f * dens))
            val inset = maxOf(1.5f, cell * 0.025f)
            canvas.drawRect(rx + inset, ry + inset, rx + cell - inset, ry + cell - inset, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            val dotX = (rx + (game.fx - cur.x0) / Game.CW * cell)
                .coerceIn(rx + cell * 0.12f, rx + cell * 0.88f)
            val dotY = (ry + (game.fy - cur.y0) / Game.CH * cell)
                .coerceIn(ry + cell * 0.12f, ry + cell * 0.88f)
            if (game.perfTier < Perf.TIER_SAVER) {
                val pr = minOf(cell * (0.20f + 0.05f * sin(animT * 5f)), 16f * dens)
                p.color = Color.argb(170, 255, 255, 255)
                p.style = Paint.Style.STROKE
                p.strokeWidth = maxOf(1.5f, cell * 0.04f)
                canvas.drawCircle(dotX, dotY, pr, p)
                p.style = Paint.Style.FILL
                p.strokeWidth = 1f
            }
            p.color = Color.rgb(10, 10, 16)
            canvas.drawCircle(dotX, dotY, minOf(cell * 0.145f, 10f * dens), p)
            p.color = Color.WHITE
            canvas.drawCircle(dotX, dotY, minOf(cell * 0.105f, 7.5f * dens), p)
        }
        textPaint.clearShadowLayer()
        textPaint.isFakeBoldText = false
        textPaint.color = Color.WHITE
    }

    /**
     * v4.30 新手引导浮层（首层三步，GuideLogic 判定）：HUD 下左列石板卡，
     * 不盖小地图（右上）与按键簇（右下）；「知道了」推进、「跳过引导」整段跳过，
     * 自动达成（进房/首杀/探索）即推进并回调落盘。省电档静态呈现。
     */
    private fun drawGuide(canvas: Canvas) {
        if (bigMapOpen) { setGuideStep(-1); tipShown = -1; return }
        val visited = game.rooms.count { it.visited }
        val advanced = GuideLogic.advance(guideMask, visited, game.kills, game.floor)
        if (advanced != guideMask) {
            guideMask = advanced
            onGuideMaskChanged?.invoke(guideMask)
        }
        val step = GuideLogic.currentStep(guideMask, guideEnabled, game.floor,
            game.state == Game.STATE_PLAYING && !game.paused)
        setGuideStep(step)
        if (step < 0) { drawObjectiveAndTip(canvas); return }
        onGuideStepChanged?.invoke(step) // 每帧驱动按键脉冲环重绘
        val dens = resources.displayMetrics.density
        val w = minOf(width * 0.60f, 315f * dens)
        val h = 128f * dens
        val x = 12f * dens
        val y = hudInsetPx + 10f * dens
        p.color = Color.argb(238, 17, 20, 28)
        canvas.drawRect(x, y, x + w, y + h, p)
        p.color = Color.argb(220, 255, 214, 110)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * dens
        canvas.drawRect(x, y, x + w, y + h, p)
        p.style = Paint.Style.FILL; p.strokeWidth = 1f
        val oldAlign = textPaint.textAlign
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.isFakeBoldText = true
        textPaint.color = Color.rgb(255, 214, 110)
        textPaint.textSize = 14.5f * dens
        canvas.drawText("新手引导 ${step + 1}/3 · ${GuideLogic.TITLES[step]}",
            x + 12f * dens, y + 22f * dens, textPaint)
        textPaint.isFakeBoldText = false
        textPaint.color = Color.rgb(232, 236, 245)
        textPaint.textSize = 13.5f * dens
        GuideLogic.BODIES[step].split("\n").forEachIndexed { i, line ->
            canvas.drawText(line, x + 12f * dens, y + (44 + i * 19) * dens, textPaint)
        }
        // 按钮行：知道了（主）/ 跳过引导（弱），热区登记供 handleMapTap
        val btnY = y + h - 56f * dens
        val btnH = 48f * dens   // v4.43：热区补到 48dp（旧 28dp 不达标）
        guideNextRect.set(x + 12f * dens, btnY,
            x + 104f * dens, btnY + btnH)
        guideSkipRect.set(x + w - 104f * dens, btnY,
            x + w - 12f * dens, btnY + btnH)
        p.color = Color.argb(255, 52, 58, 76)
        canvas.drawRect(guideNextRect, p)
        p.color = Color.argb(200, 138, 151, 168)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.2f * dens
        canvas.drawRect(guideNextRect, p)
        p.style = Paint.Style.FILL; p.strokeWidth = 1f
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.rgb(255, 214, 110)
        textPaint.textSize = 13f * dens
        canvas.drawText("知道了 ▸", guideNextRect.centerX(),
            guideNextRect.centerY() + 4.5f * dens, textPaint)
        textPaint.color = UiKit.labelSteel
        canvas.drawText("跳过引导", guideSkipRect.centerX(),
            guideSkipRect.centerY() + 4.5f * dens, textPaint)
        textPaint.textAlign = oldAlign
        textPaint.color = Color.WHITE
        if (step == 2 && !game.isRush()) {
            val r = MapUi.minimapRect(width, hudInsetPx, dens)
            val pulse = 0.65f + 0.35f * sin(System.currentTimeMillis() / 280.0).toFloat()
            p.color = Color.argb((220 * pulse).toInt(), 255, 214, 110)
            p.style = Paint.Style.STROKE; p.strokeWidth = 2.5f * dens
            canvas.drawRect(r[0] - 4f * dens, r[1] - 4f * dens,
                r[0] + r[2] + 4f * dens, r[1] + r[2] + 4f * dens, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
        }
    }

    /**
     * v4.43：局内目标条（常驻一行，设置可关）+ 首次系统提示卡（每条一生
     * 一次，点「知道了」关闭）。目标条在引导卡缺席时占左上，半透明不挡
     * 小地图（右上）与按键簇（右下）；提示卡复用引导卡版式与热区。
     */
    private fun drawObjectiveAndTip(canvas: Canvas) {
        if (game.paused) { tipShown = -1; return }
        val dens = resources.displayMetrics.density
        val room = game.roomByCell(game.playerCell())
        val hpFrac = if (game.maxHp > 0) game.hp.toFloat() / game.maxHp else 1f
        val potions = game.potions + game.bigPotions
        var topY = hudInsetPx + (10f + UiLogic.objectiveTopShiftDp(hudLogVisible, hudLogHeightPx / dens)) * dens   // v4.77 日志在场下移避让
        // 首次系统提示卡
        var tip = ObjectiveLogic.tipFor(room?.type ?: 0, hpFrac, potions, tipMask, guideEnabled)
        // v4.43修复轮: 提示卡不抢操作焦点——展示满 8 秒自动记为已看并消退,
        // 点「知道了」可提前关; 战斗中也不强制停手点按
        if (tip >= 0 && tip == tipShown && System.currentTimeMillis() - tipShownAtMs > 8000L) {
            tipMask = ObjectiveLogic.markTip(tipMask, tip)
            onTipMaskChanged?.invoke(tipMask)
            tip = -1
        }
        if (tip != tipShown) tipShownAtMs = System.currentTimeMillis()
        tipShown = tip
        if (tip >= 0) {
            val w = minOf(width * 0.60f, 315f * dens)
            val h = 128f * dens
            val x = 12f * dens
            val y = topY
            p.color = Color.argb(238, 17, 20, 28)
            canvas.drawRect(x, y, x + w, y + h, p)
            p.color = Color.argb(220, 140, 200, 255)
            p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * dens
            canvas.drawRect(x, y, x + w, y + h, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
            val oldAlign = textPaint.textAlign
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.isFakeBoldText = true
            textPaint.color = Color.rgb(140, 200, 255)
            textPaint.textSize = 14.5f * dens
            canvas.drawText("首次提示 · ${ObjectiveLogic.TIP_TITLES[tip]}",
                x + 12f * dens, y + 22f * dens, textPaint)
            textPaint.isFakeBoldText = false
            textPaint.color = Color.rgb(232, 236, 245)
            textPaint.textSize = 13.5f * dens
            ObjectiveLogic.TIP_BODIES[tip].split("\n").forEachIndexed { i, line ->
                canvas.drawText(line, x + 12f * dens, y + (44 + i * 19) * dens, textPaint)
            }
            val btnY = y + h - 56f * dens
            guideNextRect.set(x + 12f * dens, btnY, x + 104f * dens, btnY + 48f * dens)
            p.color = Color.argb(255, 52, 58, 76)
            canvas.drawRect(guideNextRect, p)
            p.color = Color.argb(200, 138, 151, 168)
            p.style = Paint.Style.STROKE; p.strokeWidth = 1.2f * dens
            canvas.drawRect(guideNextRect, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = Color.rgb(140, 200, 255)
            textPaint.textSize = 13f * dens
            canvas.drawText("知道了 ▸", guideNextRect.centerX(),
                guideNextRect.centerY() + 4.5f * dens, textPaint)
            textPaint.textAlign = oldAlign
            textPaint.color = Color.WHITE
            topY = y + h + 8f * dens
        }
        if (!objectiveEnabled) return
        val questShort = game.questHudText().removePrefix("📜 ")
        val rawText = ObjectiveLogic.objectiveText(
            rush = game.isRush(), bossFloor = game.bossTypeAt(game.floor) >= 0,
            roomType = room?.type ?: 0, roomCleared = room?.cleared ?: true,
            visited = game.rooms.count { it.visited }, total = game.rooms.size,
            exitVisited = game.rooms.any { it.type == Game.RT_EXIT && it.visited },
            questShort = questShort, hpFrac = hpFrac, potions = potions,
            challengeActive = game.challengeState == Game.CHALLENGE_STATE_ACTIVE,
            world = game.isWorld(), worldInCave = game.worldInCave,
            worldRegion = game.worldRegion, worldTier = game.floor,
            endless = game.isEndless(), floor = game.floor,   // v4.87
            arena = game.isArena(), arenaWave = game.arenaWave,   // v4.88
            arenaRemaining = game.monsters.size,
            arenaIntermission = game.arenaIntermission)
        val text = ObjectiveLogic.fitText(rawText, 36)
        val oldAlign = textPaint.textAlign
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.isFakeBoldText = false
        textPaint.textSize = 13f * dens
        val tw = textPaint.measureText(text)
        val x = 12f * dens
        val mapLeft = if (game.isRush() || game.isArena()) width.toFloat()
            else MapUi.minimapRect(width, hudInsetPx, dens)[0]
        val pillW = minOf(tw + 20f * dens, mapLeft - 24f * dens)
        val pillH = 26f * dens
        p.color = Color.argb(170, 17, 20, 28)
        canvas.drawRect(x, topY, x + pillW, topY + pillH, p)
        p.color = Color.argb(140, 255, 214, 110)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1f * dens
        canvas.drawRect(x, topY, x + pillW, topY + pillH, p)
        p.style = Paint.Style.FILL; p.strokeWidth = 1f
        if (tw > pillW - 20f * dens && tw > 0f)
            textPaint.textSize = 13f * dens * (pillW - 20f * dens) / tw
        textPaint.color = if (text.startsWith("⚠")) Color.rgb(255, 170, 90)
            else Color.rgb(232, 236, 245)
        canvas.drawText(text, x + 10f * dens, topY + 17.5f * dens, textPaint)
        textPaint.textAlign = oldAlign
        textPaint.color = Color.WHITE
    }
}

/** 触控区：左侧虚拟摇杆（动态原点），右侧攻击/翻滚/喝药圆钮。多点触控各记 pointerId。 */
class ControlsView(context: Context, private val game: Game) : View(context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }

    // v1.7.4：操作键图标（0x72 图集，经 UiKit 缓存 decode 一次；取不到图时回退原文字画法）
    private val bmpPaint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    private val dstRect = RectF()
    private val arrowRect = RectF()
    private val uiSprites = UiKit.sprites(context)

    init { ControlSettings.ensureLoaded(context) }  // v1.10.0：按键设置先行加载（幂等）

    // v4.20：一次性触发键（翻滚/技能/快切/宠物技）按压闪光时刻——按下后 160ms 内
    // 底盘提亮 + 半径缩 0.97，与攻击键按住高亮、药水键按住高亮同一口径
    private var rollFlashMs = 0L
    private var skillFlashMs = 0L
    private var swapFlashMs = 0L
    private var petFlashMs = 0L
    private fun flashing(sinceMs: Long): Boolean =
        System.currentTimeMillis() - sinceMs < 160L

    private var joyPointer = -1
    private var joyOx = 0f; private var joyOy = 0f
    private var joyKx = 0f; private var joyKy = 0f
    private var atkPointer = -1

    // v3.15：喝药长按选单——按下药水键先不喝：0.35 秒内抬手 = 短按喝普通药水；
    // 按满 0.35 秒（potLongRunnable）弹出四种药水横排选单（战斗内浮层、不暂停），
    // 抬手后选单保留，再点一格即喝并关闭，点选单外任意处关闭（该次点按被吞、不触发别的键）。
    private var potPointer = -1
    private var potLongFired = false
    private var potionMenuOpen = false
    private val potLongRunnable = Runnable {
        if (potPointer >= 0 && !potLongFired) {
            potLongFired = true
            potionMenuOpen = true
            invalidate()
        }
    }

    private val potMenuR get() = potR * 0.82f

    /** 选单四格中心（0=普通药水 1=大药水 2=狂暴 3=护盾）：以药水键为右端向左横排，纵向在药水键上方。 */
    private fun potMenuCenter(i: Int): FloatArray {
        val gap = potMenuR * 2.3f
        return floatArrayOf(potCx - (3 - i) * gap, potCy - potR - potMenuR - dp(16f))
    }

    private fun potMenuCount(i: Int): Int = when (i) {
        0 -> game.potions
        1 -> game.bigPotions
        2 -> game.ragePotions
        else -> game.shieldPotions
    }

    private fun potMenuDrink(i: Int) {
        when (i) {
            0 -> game.drinkPotion()
            1 -> game.drinkBigPotion()
            2 -> game.drinkRagePotion()
            else -> game.drinkShieldPotion()
        }
    }

    // 药剂瓶形与种类色：与 GameView 地面掉落物同实现同色系（两 View 类各自自带绘制工具，此处一份镜像）
    private fun elixirColor(kind: Int): Int = when (kind) {
        Game.ELIX_BIG -> Color.rgb(245, 197, 66)
        Game.ELIX_RAGE -> Color.rgb(255, 92, 60)
        Game.ELIX_SHIELD -> Color.rgb(96, 178, 255)
        else -> Color.rgb(232, 84, 84)
    }

    private fun drawFlaskShape(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        val bodyR = s * 0.34f
        val bodyCy = cy + s * 0.14f
        p.alpha = 255
        p.style = Paint.Style.FILL
        p.color = UiKit.strokeDark
        c.drawRect(cx - bodyR - dp(1.5f), bodyCy - bodyR * 0.8f, cx + bodyR + dp(1.5f), bodyCy + bodyR + dp(1.5f), p)
        c.drawRect(cx - s * 0.13f - dp(1.5f), cy - s * 0.42f, cx + s * 0.13f + dp(1.5f), bodyCy, p)
        p.color = color
        c.drawRect(cx - bodyR, bodyCy - bodyR * 0.8f, cx + bodyR, bodyCy + bodyR, p)
        c.drawRect(cx - s * 0.13f, cy - s * 0.40f, cx + s * 0.13f, bodyCy, p)
        p.color = UiKit.strokeDark
        c.drawRect(cx - s * 0.17f, cy - s * 0.50f, cx + s * 0.17f, cy - s * 0.38f, p)
        p.color = Color.argb(150, 255, 255, 255)
        c.drawRect(cx - bodyR * 0.55f, bodyCy - bodyR * 0.45f, cx - bodyR * 0.15f, bodyCy - bodyR * 0.05f, p)
        p.color = Color.WHITE
    }

    // v1.7.7：悬浮层半透明——静止时键群整体变透让地图透出，触摸时平滑提亮；
    // 只改绘制 alpha，触摸命中区域一律不动。底盘比图标更透，图标保持可辨认。
    // v1.10.0：静止 alpha 的来源换成 ControlSettings.opacity（默认 25%），提亮态不变。
    private var fadeT = 0f        // 0=静止透态，1=触摸亮态
    private var lastDrawNs = 0L
    private var lastPressMs = 0L  // 最近一次点按时刻（翻滚/喝药/技能是一次性触发，靠时间窗算「活动中」）
    private var baseA = 64        // 本帧底盘 alpha（onDraw 按 fadeT 与设置算好，绘制函数共用）
    private var iconA = 131       // 本帧图标/文字 alpha（比底盘实，保辨识度）

    private fun touchActive(): Boolean =
        joyPointer >= 0 || atkPointer >= 0 ||
            System.currentTimeMillis() - lastPressMs < 220L

    /** v3.8：HUD 闲置淡出的活跃信号（MainActivity 每帧读：操作中不淡出）。 */
    fun isUserActive(): Boolean = touchActive()

    // v1.8.1：按钮与摇杆视觉整体缩小约 20%（用户真机反馈太大）；命中判定仍走视觉半径 +dp(10)，
    // 命中直径（攻击 88dp / 小键 70dp）远大于视觉直径，按压手感不变难按。
    // v1.10.0：视觉半径再乘设置里的整体缩放（80%–130%）；命中 = max(视觉+10dp, 24dp)，
    // 即命中直径永远 ≥48dp（v4.17），缩放拉到最小也不会难按。
    private val ctlScale get() = ControlSettings.scale
    private var atkCx = 0f; private var atkCy = 0f; private val atkR get() = dp(39f) * ctlScale // v4.25 攻击键放大1.15倍层级最明
    private var rollCx = 0f; private var rollCy = 0f; private val rollR get() = dp(25f) * ctlScale
    private var potCx = 0f; private var potCy = 0f; private val potR get() = dp(25f) * ctlScale
    private var skCx = 0f; private var skCy = 0f; private val skR get() = dp(26f) * ctlScale // v4.25 技能次之
    // v4.3：副武器快切小圆钮（翻滚键上方、技能键左侧的空位，不遮挡既有四键；
    // 无副武器时不画不命中——swapButtonVisible 判定；半径/透明度跟随按键设置同口径）
    private var swapCx = 0f; private var swapCy = 0f; private val swapR get() = dp(21f) * ctlScale
    // v4.16：宠物主动技小圆钮（技能键正上方空位，与快切钮同列对称；未携带宠物
    // 不画不命中——petSkillButtonVisible 判定；半径/透明度跟随按键设置同口径）
    private var petCx = 0f; private var petCy = 0f; private val petR get() = dp(21f) * ctlScale
    private var joyHomeX = 0f; private var joyHomeY = 0f; private val joyBaseR get() = dp(45f) * ctlScale
    private val knobR get() = dp(21f) * ctlScale
    // v4.17：命中直径下限 44→48dp（半径下限 24dp），与全界面热区口径统一
    private fun hitR(visualR: Float): Float = maxOf(visualR + dp(10f), dp(UiKit.minHitDp / 2f))

    // v1.10.0 按键位置：默认锚点（按屏幕尺寸算）+ 设置里的簇偏移（dp→px），
    // 应用后再按整簇包围盒钳制进屏幕，eff* 是钳制后的实际偏移（绘制/命中/拖动共用）。
    private var viewW = 0; private var viewH = 0
    private var effJoyDx = 0f; private var effJoyDy = 0f
    private var effBtnDx = 0f; private var effBtnDy = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewW = w; viewH = h
        computeLayout()
    }

    /** 设置变更（透明度/大小/位置）后由 MainActivity 调用：重排位置并重绘。 */
    fun applyControlSettings() {
        computeLayout()
        invalidate()
    }

    private fun computeLayout() {
        if (viewW <= 0 || viewH <= 0) return
        ControlSettings.ensureLoaded(context)
        val w = viewW.toFloat(); val h = viewH.toFloat()
        // 默认锚点（v1.8.1 的收紧间距，相对位置关系不变）
        // v4.25 右侧纵向间距拉开（Kimi：四键粘连，间距扩至约12dp+）：攻击顶97/技能底120
        // 间隔23dp含标签行、技能顶172/宠物底197间隔25dp含标签行；左列翻滚/药水间隔
        // 14dp、快切上移。热区 hitR 不变（≥48dp 直径），整簇包围盒钳制口径不变。
        val dAtkX = w - dp(62f); val dAtkY = h - dp(58f)  // v4.32 右列左移4dp离屏边
        val dRollX = w - dp(132f); val dRollY = h - dp(104f)
        val dPotX = w - dp(134f); val dPotY = h - dp(39f)
        val dSkX = w - dp(62f); val dSkY = h - dp(150f)  // v4.32 纵距拉开
        val dSwapX = w - dp(132f); val dSwapY = h - dp(178f)   // v4.3：快切钮锚点（翻滚键正上方）
        val dPetX = w - dp(62f); val dPetY = h - dp(228f)  // v4.32 纵距拉开      // v4.16：宠物技钮锚点（技能键正上方）
        val dJoyX = dp(74f); val dJoyY = h - dp(88f) // v1.7.5 全屏悬浮：摇杆 home 在左下角
        // 簇偏移钳制：整簇包围盒不许出屏（摇杆簇 = 基座圆；按键簇 = 四键圆并集，
        // 技能键下方还有技能名小字，包围盒向下多留一行字高）
        val jr = joyBaseR
        effJoyDx = (ControlSettings.joyDxDp * density)
            .coerceIn(-(dJoyX - jr), w - (dJoyX + jr))
        effJoyDy = (ControlSettings.joyDyDp * density)
            .coerceIn(-(dJoyY - jr), h - (dJoyY + jr))
        val labelPad = dp(16f)
        // v4.3：包围盒恒含快切钮（无副武器时不画，但钳制口径恒定、钮出现时整簇不跳位）
        // v4.16：包围盒恒含宠物技钮（同快切钮口径，钮出现/消失整簇不跳位）
        val bMinX = minOf(dAtkX - atkR, dRollX - rollR, dPotX - potR, dSkX - skR, dSwapX - swapR, dPetX - petR)
        val bMaxX = maxOf(dAtkX + atkR, dRollX + rollR, dPotX + potR, dSkX + skR, dSwapX + swapR, dPetX + petR)
        val bMinY = minOf(dAtkY - atkR, dRollY - rollR, dPotY - potR, dSkY - skR, dSwapY - swapR, dPetY - petR)
        val bMaxY = maxOf(dAtkY + atkR, dRollY + rollR, dPotY + potR, dSkY + skR + labelPad, dSwapY + swapR, dPetY + petR)
        effBtnDx = (ControlSettings.btnDxDp * density).coerceIn(-bMinX, w - bMaxX)
        effBtnDy = (ControlSettings.btnDyDp * density).coerceIn(-bMinY, h - bMaxY)
        atkCx = dAtkX + effBtnDx; atkCy = dAtkY + effBtnDy
        rollCx = dRollX + effBtnDx; rollCy = dRollY + effBtnDy
        potCx = dPotX + effBtnDx; potCy = dPotY + effBtnDy
        skCx = dSkX + effBtnDx; skCy = dSkY + effBtnDy
        swapCx = dSwapX + effBtnDx; swapCy = dSwapY + effBtnDy   // v4.3：快切钮随按键簇偏移
        petCx = dPetX + effBtnDx; petCy = dPetY + effBtnDy       // v4.16：宠物技钮随按键簇偏移
        joyHomeX = dJoyX + effJoyDx; joyHomeY = dJoyY + effJoyDy
    }

    // ---- v1.10.0 位置编辑模式：拖整簇（摇杆簇 / 按键簇独立），游戏侧由 MainActivity 置 paused ----
    var editMode = false
        set(value) { field = value; invalidate() }
    private var dragCluster = 0          // 0=无 1=摇杆簇 2=按键簇
    private var dragStartX = 0f; private var dragStartY = 0f
    private var dragStartDxDp = 0f; private var dragStartDyDp = 0f  // 手势起点时的「有效」偏移（钳制后）

    private val editPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = UiKit.gold
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(10f, 7f), 0f)
    }
    private val editRect = RectF()

    /** 簇包围盒（摇杆=基座圆；按键=四键并集+技能名行），编辑模式画框与命中判定共用。 */
    private fun clusterRect(joy: Boolean): RectF {
        return if (joy) {
            val bx = if (joyPointer >= 0) joyOx else joyHomeX
            val by = if (joyPointer >= 0) joyOy else joyHomeY
            RectF(bx - joyBaseR, by - joyBaseR, bx + joyBaseR, by + joyBaseR)
        } else {
            RectF(
                minOf(atkCx - atkR, rollCx - rollR, potCx - potR, skCx - skR, swapCx - swapR, petCx - petR),
                minOf(atkCy - atkR, rollCy - rollR, potCy - potR, skCy - skR, swapCy - swapR, petCy - petR),
                maxOf(atkCx + atkR, rollCx + rollR, potCx + potR, skCx + skR, swapCx + swapR, petCx + petR),
                maxOf(atkCy + atkR, rollCy + rollR, potCy + potR, skCy + skR + dp(16f), swapCy + swapR, petCy + petR)
            )
        }
    }

    /**
     * v4.24 按键像素化（GLM: 现代圆润与像素割裂 / MiMo: 暖描边冷暖不协调）：
     * 切角八边形石板 + 平涂深底（去径向渐变/高光弧）+ 全套统一冷钢描边，
     * 功能色只作内框细线与四角铆钉。热区/alpha口径不变。
     */
    private fun platePath(cx: Float, cy: Float, r: Float): Path {
        val c = r * 0.34f
        val path = Path()
        path.moveTo(cx - r + c, cy - r); path.lineTo(cx + r - c, cy - r)
        path.lineTo(cx + r, cy - r + c); path.lineTo(cx + r, cy + r - c)
        path.lineTo(cx + r - c, cy + r); path.lineTo(cx - r + c, cy + r)
        path.lineTo(cx - r, cy + r - c); path.lineTo(cx - r, cy - r + c)
        path.close()
        return path
    }

    private fun jellyCircle(canvas: Canvas, cx: Float, cy: Float, r: Float, fill: Int, edge: Int) {
        // 黑背板(切角)与场景分离
        p.alpha = maxOf(baseA, 150); p.style = Paint.Style.FILL; p.color = Color.BLACK
        canvas.drawPath(platePath(cx, cy, r * 1.14f), p)
        // 硬阴影(下移, 无模糊像素感)
        p.alpha = baseA; p.color = UiKit.strokeDark
        canvas.drawPath(platePath(cx, cy + dp(2.5f), r), p)
        // 平涂底 + 顶部一档亮面(阶梯受光, 非渐变)
        p.color = fill
        canvas.drawPath(platePath(cx, cy, r), p)
        p.color = UiKit.brighten(fill, 0.16f)
        canvas.save(); canvas.clipPath(platePath(cx, cy, r))
        canvas.drawRect(cx - r, cy - r, cx + r, cy - r * 0.55f, p)
        canvas.restore()
        // 冷钢外框统一 + 功能色内框
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(2.5f); p.color = UiKit.steelEdge
        canvas.drawPath(platePath(cx, cy, r - dp(1f)), p)
        p.strokeWidth = dp(1.4f); p.color = edge
        canvas.drawPath(platePath(cx, cy, r - dp(4.5f)), p)
        // 四角铆钉(功能色像素块)
        p.style = Paint.Style.FILL; p.color = edge
        val s = dp(2.6f); val o = r * 0.72f
        for ((dx, dy) in listOf(-o to -o, o to -o, -o to o, o to o))
            canvas.drawRect(cx + dx - s / 2, cy + dy - s / 2, cx + dx + s / 2, cy + dy + s / 2, p)
        p.strokeWidth = 1f; p.alpha = 255
    }

    // v4.27：drawPx 图标 Bitmap 缓存（旧版每帧逐像素 drawRect，技能/翻滚/宠物键约 40-70 次）
    private val pxCache = HashMap<String, Bitmap>()
    /** v4.24 像素块图标: rows 每字符一像素, palette 字符->色, '.'透明。unit=单像素边长 */
    private fun drawPx(canvas: Canvas, rows: Array<String>, palette: Map<Char, Int>,
                       cx: Float, cy: Float, unit: Float) {
        val w = rows.maxOf { it.length }; val h = rows.size
        val key = rows.joinToString("/") + "|" +
            palette.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
        val bmp = pxCache.getOrPut(key) {
            if (pxCache.size > 32) pxCache.clear()
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val bc = Canvas(b)
            val bp = Paint()
            for (j in rows.indices) for (i in rows[j].indices) {
                val col = palette[rows[j][i]] ?: continue
                bp.color = col
                bc.drawRect(i.toFloat(), j.toFloat(), i + 1f, j + 1f, bp)
            }
            b
        }
        // v4.28：图标单像素吸附整数屏幕像素，与场景同粒度、不半像素发糊
        val u = maxOf(2f, kotlin.math.round(unit).toFloat())
        val dl = kotlin.math.round(cx - w * u / 2f); val dt = kotlin.math.round(cy - h * u / 2f)
        dstRect.set(dl, dt, dl + w * u, dt + h * u)
        bmpPaint.alpha = p.alpha
        canvas.drawBitmap(bmp, null, dstRect, bmpPaint)
        bmpPaint.alpha = 255
    }

    /** 以 (cx, cy) 为中心按高度 h 等比绘制像素图标（最近邻）。无图返回 false。 */
    private fun drawIcon(canvas: Canvas, bmp: Bitmap?, cx: Float, cy: Float, h: Float): Boolean {
        if (bmp == null) return false
        val w = h * bmp.width / bmp.height
        dstRect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        canvas.drawBitmap(bmp, null, dstRect, bmpPaint)
        return true
    }

    /** v4.24 翻滚键像素箭头(阶梯弧+块箭头, 去平滑弧线)。 */
    private fun drawRollArrow(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val u = r * 0.16f
        drawPx(canvas, arrayOf(
            "...WWWW...",
            ".WW....WW.",
            "W........W",
            "W........W",
            "W.........",
            ".W....WW..",
            "..WWWW.WW.",
            "......W...",
        ), mapOf('W' to Color.rgb(232, 236, 242)), cx, cy, u)
    }

    /** v4.24 职业技能像素图标: 12x12像素块字形, 与16px素材同语言。
     *  骑士盾/游侠风/法师陨星/刺客匕首/唤魂骷髅/炼金瓶/机械炮台。 */
    private fun drawSkillIcon(canvas: Canvas, character: Int, cx: Float, cy: Float, r: Float) {
        val u = r * 0.145f
        val dark = Color.rgb(18, 16, 22)
        when (character) {
            Game.CHAR_KNIGHT -> drawPx(canvas, arrayOf(
                ".DDDDDDDD.",
                "DSSSSSSSS D".replace(" ",""),
                "DSSSGGSSSD",
                "DSSSGGSSSD",
                "DSGGGGGGSD",
                "DSGGGGGGSD",
                "DSSSGGSSSD",
                ".DSSGGSSD.",
                ".DSSSSSSD.",
                "..DSSSSD..",
                "...DSSD...",
                "....DD....",
            ), mapOf('D' to dark, 'S' to Color.rgb(150, 176, 208), 'G' to Color.rgb(232, 192, 96)), cx, cy, u)
            Game.CHAR_RANGER -> drawPx(canvas, arrayOf(
                "....GGGGG.",
                "..GG......",
                ".G........",
                "..GGGGGG..",
                "........GG",
                ".GGGGGG...",
                "G.........",
                "..G.......",
                "...GGGGG..",
                "..........",
                "..GG..GG..",
                "..........",
            ), mapOf('G' to Color.rgb(126, 232, 158)), cx, cy, u)
            Game.CHAR_MAGE -> drawPx(canvas, arrayOf(
                "......OOO.",
                ".....OYO O".replace(" ",""),
                "....OYOO..",
                "...OOO....",
                "..OO......",
                ".O..O.....",
                "O....O....",
                ".....O....",
                "..O.......",
                "..........",
                ".O....O...",
                "..........",
            ), mapOf('O' to Color.rgb(255, 150, 60), 'Y' to Color.rgb(255, 224, 130)), cx, cy, u)
            Game.CHAR_ASSASSIN -> drawPx(canvas, arrayOf(
                ".........WW",
                "........WW.",
                ".......WW..",
                "......WW...",
                ".....WW....",
                "....PP.....",
                "...PPPP....",
                "..DD.......",
                ".DD........",
                "DD.........",
                "P..........",
                "..........",
            ), mapOf('W' to Color.rgb(214, 220, 232), 'P' to Color.rgb(160, 128, 208), 'D' to Color.rgb(70, 58, 44)), cx, cy, u)
            Game.CHAR_ALCHEMIST -> drawPx(canvas, arrayOf(
                "....CCC...",
                "....CCC...",
                ".....W....",
                "....WWW...",
                "...WGGG W.".replace(" ",""),
                "..WGGGGGW.",
                "..GGgGGG..",
                "..GGGGgG..",
                "..GGGGGG..",
                "...GGGG...",
                "....DD....",
                "..........",
            ), mapOf('C' to Color.rgb(196, 160, 90), 'W' to Color.rgb(205, 232, 222),
                'G' to Color.rgb(140, 220, 90), 'g' to Color.rgb(230, 255, 220), 'D' to dark), cx, cy, u)
            Game.CHAR_MECHANIC -> drawPx(canvas, arrayOf(
                ".......BB.",
                "......BB..",
                ".....BB...",
                "....OO....",
                "...OOOO...",
                "...OYOO...",
                "...OOOO...",
                "..S.SS.S..",
                ".S..SS..S.",
                "S...SS...S",
                "..........",
                "..........",
            ), mapOf('B' to Color.rgb(196, 150, 92), 'O' to Color.rgb(150, 110, 70),
                'Y' to Color.rgb(255, 205, 110), 'S' to Color.rgb(150, 160, 180)), cx, cy, u)
            else -> drawPx(canvas, arrayOf(
                "..DDDDDD..",
                ".DWWWWWW D".replace(" ",""),
                "DWWWWWWWD.",
                "DWWDDWWD..",
                "DWWDDWWD..",
                ".DWWDDWD..",
                ".DWWWWWD..",
                "..DWDWD...",
                "..DWDWD...",
                "...DDD....",
                "..........",
                "..........",
            ), mapOf('D' to dark, 'W' to Color.rgb(232, 232, 240)), cx, cy, u)
        }
    }

    /** v4.25 键下标签：直角石板底签 + 冷钢像素字（替代圆体白字黑描边）。 */
    private fun drawKeyLabel(canvas: Canvas, text: String, cx: Float, baselineY: Float) {
        val size = dp(12.5f) * ctlScale  // v4.32 标签放大
        val tw = PixelText.measure(text, size)
        val padX = dp(7f) * ctlScale; val h = size * 1.42f  // v4.32 修复轮标签内边距
        p.alpha = maxOf(baseA, 200); p.style = Paint.Style.FILL; p.color = UiKit.labelPlate // v4.27 #3A4450
        canvas.drawRect(cx - tw / 2 - padX, baselineY - h * 0.82f, cx + tw / 2 + padX, baselineY + h * 0.30f, p)
        p.alpha = iconA; p.style = Paint.Style.STROKE; p.strokeWidth = dp(1.2f); p.color = UiKit.steelEdge
        canvas.drawRect(cx - tw / 2 - padX, baselineY - h * 0.82f, cx + tw / 2 + padX, baselineY + h * 0.30f, p)
        p.style = Paint.Style.FILL; p.strokeWidth = 1f; p.alpha = 255
        PixelText.draw(canvas, text, cx, baselineY, size, UiKit.labelSteelBright, iconA)
    }

    /** v4.35 评审团：CD 剩余 ≤2 秒键外金环（宠物青环区分），快就绪可预读。 */
    private fun cdReadyRing(canvas: Canvas, cx: Float, cy: Float, r: Float, cdT: Float, pet: Boolean = false) {
        if (cdT <= 0f || cdT > 2f) return
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(2.5f)
        p.color = if (pet) Color.argb(230, 96, 200, 220) else Color.argb(230, 255, 216, 74)
        val rr = r + dp(3f)
        canvas.drawArc(RectF(cx - rr, cy - rr, cx + rr, cy + rr), -90f, 360f * (1f - cdT / 2f), false, p)
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
    }

    /** 冷却扇形（保留原语义，仅遮罩 alpha 按 token 降到 122，内容画在扇形之后保持可读）。 */
    private fun cdMask(canvas: Canvas, cx: Float, cy: Float, r: Float, frac: Float) {
        p.color = UiKit.cdMask
        canvas.save(); canvas.clipPath(platePath(cx, cy, r))
        val f = frac.coerceIn(0f, 1f) // v4.24 冷却竖条遮罩(扇形锯齿破坏像素感, 三模型规格)
        canvas.drawRect(cx - r, cy - r, cx + r, cy - r + 2 * r * f, p)
        p.color = Color.argb(170, 200, 214, 232)
        canvas.drawRect(cx - r, cy - r + 2 * r * f - dp(1f), cx + r, cy - r + 2 * r * f, p)
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // v1.7.5：全屏悬浮——本 View 铺满全屏但背景透明，游戏画面从底下透出，只画摇杆与按钮

        // v1.7.7 半透明插值：fadeT 向目标（触摸中=1 / 静止=0）按时间平滑靠拢，
        // 仅在过渡未完成时自续一帧重绘，不开常驻高频刷新（游戏主循环本身每帧也会 invalidate）
        val nowNs = System.nanoTime()
        val dt = if (lastDrawNs == 0L) 0f
            else ((nowNs - lastDrawNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
        lastDrawNs = nowNs
        val fadeTarget = if (editMode || touchActive()) 1f else 0f
        if (dt > 0f && fadeT != fadeTarget) {
            val step = dt * 5f
            fadeT = if (fadeT < fadeTarget) minOf(fadeTarget, fadeT + step)
                else maxOf(fadeTarget, fadeT - step)
        }
        // v1.10.0：静止不透明度改由设置滑杆驱动（默认 25%，兑现用户「按键挡图」反馈）；
        // 图标在底盘基础上补一段保证可辨认；触摸提亮态与滑杆无关，底盘至少 95%、图标 100%
        //（= max(滑杆值, 90%) 再往上，语义同旧版 v1.7.7 的 95%/100%）。
        val idleBase = (ControlSettings.opacity * 255f).toInt()
        val idleIcon = idleBase + ((255 - idleBase) * 0.35f).toInt()
        val pressBase = maxOf(idleBase, 242)
        baseA = (idleBase + (pressBase - idleBase) * fadeT).toInt()
        iconA = (idleIcon + (255 - idleIcon) * fadeT).toInt()
        if (fadeT != fadeTarget) invalidate()

        // 摇杆（v1.7.4 换皮：深色实心底 + 描边 + 主色摇杆头 + 中心凹点，去掉半透明白雾与「移动」字）
        // v1.7.7：底盘按 baseA 透、摇杆头按 iconA 较实
        val bx = if (joyPointer >= 0) joyOx else joyHomeX
        val by = if (joyPointer >= 0) joyOy else joyHomeY
        p.alpha = baseA
        p.color = UiKit.panelFill
        canvas.drawPath(platePath(bx, by, joyBaseR), p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(2.5f)
        p.color = UiKit.steelEdge // v4.24 摇杆冷钢边统一
        canvas.drawPath(platePath(bx, by, joyBaseR - dp(1f)), p)
        p.strokeWidth = dp(1.2f)
        p.color = UiKit.withAlpha(UiKit.steelDeep, 140)
        canvas.drawPath(platePath(bx, by, joyBaseR * 0.62f), p)
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
        val kx = if (joyPointer >= 0) joyKx else bx
        val ky = if (joyPointer >= 0) joyKy else by
        p.alpha = iconA
        p.color = UiKit.knobFill
        canvas.drawPath(platePath(kx, ky, knobR), p)
        p.color = UiKit.brighten(UiKit.knobFill, 0.22f)
        canvas.save(); canvas.clipPath(platePath(kx, ky, knobR))
        canvas.drawRect(kx - knobR, ky - knobR, kx + knobR, ky - knobR * 0.5f, p)
        canvas.restore()
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(2f)
        p.color = UiKit.steelEdge
        canvas.drawPath(platePath(kx, ky, knobR - dp(1f)), p)
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
        p.color = UiKit.panelFillAlt
        val cs = dp(5f) * ctlScale
        canvas.drawRect(kx - cs / 2, ky - cs / 2, kx + cs / 2, ky + cs / 2, p)
        p.alpha = 255

        // 攻击键：果冻圆 + 骑士剑图标（无图回退「攻击」字）
        val atkFill = if (atkPointer >= 0) UiKit.atkPressed else UiKit.btnAttack
        jellyCircle(canvas, atkCx, atkCy,
            if (atkPointer >= 0) atkR * UiKit.pressScale else atkR,
            atkFill, UiKit.btnAttackEdge)
        bmpPaint.alpha = iconA
        tp.alpha = iconA
        if (!drawIcon(canvas, uiSprites?.sword, atkCx, atkCy, dp(33f) * ctlScale)) {  // v4.32 修复轮攻击图标放大
            tp.color = Color.WHITE; tp.textSize = dp(UiKit.textSmall) * ctlScale
            canvas.drawText("攻击", atkCx, atkCy + dp(5f) * ctlScale, tp)
        }

        // 翻滚键：果冻圆 + 弧形箭头；冷却扇形画在箭头之上保持原语义
        jellyCircle(canvas, rollCx, rollCy,
            if (flashing(rollFlashMs)) rollR * UiKit.pressScale else rollR,
            if (flashing(rollFlashMs)) UiKit.brighten(UiKit.btnRoll) else UiKit.btnRoll,
            UiKit.btnRollEdge)
        p.alpha = iconA
        drawRollArrow(canvas, rollCx, rollCy, rollR)
        if (game.rollCdT > 0f) {
            cdMask(canvas, rollCx, rollCy, rollR, game.rollCdT / Game.ROLL_CD)
        }
        p.alpha = 255

        // 喝药键：果冻圆 + 大红药瓶图标 + 右下角数量角标（无图回退「喝药」字）
        // v4.35 评审团：药水为 0 整键置灰，一眼知不可用
        val potEmpty = game.potions <= 0
        jellyCircle(canvas, potCx, potCy,
            if (potPointer >= 0) potR * UiKit.pressScale else potR,
            if (potEmpty) UiKit.disabledFill
            else if (potPointer >= 0) UiKit.brighten(UiKit.btnPotion) else UiKit.btnPotion,
            if (potEmpty) UiKit.borderSoft else UiKit.btnPotionEdge)
        if (!drawIcon(canvas, uiSprites?.flaskBigRed, potCx, potCy, dp(24f) * ctlScale)) {
            tp.color = Color.WHITE; tp.textSize = dp(UiKit.textMicro) * ctlScale
            canvas.drawText("喝药", potCx, potCy + dp(4f) * ctlScale, tp)
        }
        val badgeR = dp(12f) * ctlScale   // v4.18：药水数量角标再放大一档（两位数不挤）
        val badgeX = potCx + potR * 0.80f; val badgeY = potCy + potR * 0.80f // v4.25 角标外移不与邻键切角重叠
        p.alpha = maxOf(baseA, 170)
        p.color = UiKit.panelFill
        canvas.drawPath(platePath(badgeX, badgeY, badgeR), p)
        p.alpha = iconA
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1.5f)
        p.color = UiKit.btnPotionEdge // v4.28 角标金边与药水键同语义
        canvas.drawPath(platePath(badgeX, badgeY, badgeR - dp(0.5f)), p)
        p.style = Paint.Style.FILL
        p.strokeWidth = 1f
        p.alpha = 255
        PixelText.draw(canvas, "×${game.potions}", badgeX, badgeY + dp(4f) * ctlScale,
            dp(UiKit.textMicro + 2f) * ctlScale,
            if (potEmpty) Color.rgb(255, 120, 100) else Color.WHITE, iconA) // v4.35 空药水角标转红
        // v4.37 评审团：药水低量（1–2 瓶）键左上红点呼吸闪烁，高压时不遗漏补给状态
        if (game.potions in 1..2) {
            val blink = 0.35f + 0.65f * (0.5f + 0.5f * kotlin.math.sin(System.currentTimeMillis() / 220.0)).toFloat()
            p.color = Color.argb((255 * blink).toInt(), 255, 70, 60)
            canvas.drawCircle(potCx - potR * 0.72f, potCy - potR * 0.72f, dp(4.5f) * ctlScale, p)
            p.color = Color.argb((200 * blink).toInt(), 255, 255, 255)
            canvas.drawCircle(potCx - potR * 0.72f, potCy - potR * 0.72f, dp(1.8f) * ctlScale, p)
        }

        // 技能键（攻击键上方）：果冻圆 + 职业专属图标；冷却扇形 + 秒数画在图标之上，
        // 技能名移到键下方小字一行（冷却中下方仍显技能名，圆内只留秒数）
        jellyCircle(canvas, skCx, skCy,
            if (flashing(skillFlashMs)) skR * UiKit.pressScale else skR,
            if (flashing(skillFlashMs)) UiKit.brighten(UiKit.btnSkill) else UiKit.btnSkill,
            UiKit.btnSkillEdge)
        // v3.8：技能图标改职业专属矢量图（盾/疾风弧/陨星/匕首/骷髅头），废弃职业头像
        // （小圆里侧面头像读不出是谁，且与「换职业换图标」的识别目标不符）
        p.alpha = iconA
        drawSkillIcon(canvas, game.character, skCx, skCy, skR)
        p.alpha = 255
        if (game.skillCdT > 0f) {
            p.alpha = iconA
            cdMask(canvas, skCx, skCy, skR, game.skillCdT / game.skillCdMax)
            p.alpha = 255
            PixelText.draw(canvas, "${game.skillCdT.toInt() + 1}s", skCx, skCy + dp(5f) * ctlScale,
                dp(UiKit.textSmall) * ctlScale, Color.WHITE, iconA) // v4.25 CD 像素字
            cdReadyRing(canvas, skCx, skCy, skR, game.skillCdT)   // v4.35 快就绪金环
        }
        // v4.36 评审团：低血（<30%）且技能就绪时键外脉冲环喊人（血条闪烁已有，补行动引导）
        if (game.skillCdT <= 0f && game.maxHp > 0 && game.hp.toFloat() / game.maxHp < 0.3f) {
            val pulse = (0.5 + 0.5 * kotlin.math.sin(System.nanoTime() / 1e9 * 7.85)).toFloat()
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(2.5f)
            p.color = Color.argb((120 + 110 * pulse).toInt(), 255, 120, 80)
            val rr = skR + dp(3f + 2f * pulse)
            canvas.drawArc(RectF(skCx - rr, skCy - rr, skCx + rr, skCy + rr), -90f, 360f, false, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
        }
        drawKeyLabel(canvas, Game.SKILL_NAMES[game.character], skCx, skCy + skR + dp(14f) * ctlScale) // v4.25 冷钢像素标签
        tp.alpha = 255
        bmpPaint.alpha = 255

        // v4.3：副武器快切钮——圆内画副武器 glyph（一眼知道切过去是什么），右上角
        // ⇄ 小角标；冷却中叠 CD 扇形（与翻滚/技能同口径）。无副武器整钮不画。
        // 底盘/图标 alpha 走 baseA/iconA，与其余按键同跟随 ControlSettings 透明度。
        if (game.swapButtonVisible()) {
            val sub = game.subWeapon!!
            jellyCircle(canvas, swapCx, swapCy,
                if (flashing(swapFlashMs)) swapR * UiKit.pressScale else swapR,
                if (flashing(swapFlashMs)) UiKit.brighten(UiKit.btnRoll) else UiKit.btnRoll,
                UiKit.btnRollEdge)
            // v4.64 快切钮画副武器图形图标(原 emoji 文字)
            DropIcons.drawWeaponShape(canvas, swapCx, swapCy, swapR * 1.15f, sub.type, sub.rarity)
            tp.color = UiKit.steelEdge; tp.textSize = dp(UiKit.textMicro) * ctlScale
            canvas.drawText("⇄", swapCx + swapR * 0.72f, swapCy - swapR * 0.55f, tp)
            tp.alpha = 255
            if (game.swapCdT > 0f) {
                p.alpha = iconA
                cdMask(canvas, swapCx, swapCy, swapR, game.swapCdT / Game.SUB_SWAP_CD)
                p.alpha = 255
            }
            // v4.66：切入一击窗口金环（剩余比例扫弧，窗口内首击 +12%）
            if (game.swapStrikeT > 0f) {
                p.style = Paint.Style.STROKE; p.strokeWidth = dp(3f)
                p.color = 0xFFF5C542.toInt(); p.alpha = 255
                canvas.drawArc(swapCx - swapR - dp(3f), swapCy - swapR - dp(3f),
                    swapCx + swapR + dp(3f), swapCy + swapR + dp(3f),
                    -90f, 360f * game.swapStrikeT / Game.SWAP_STRIKE_WINDOW, false, p)
                p.style = Paint.Style.FILL
            }
        }

        // v4.16：宠物主动技钮——圆内画泡泡（团子青蓝/团团深蓝同宠物染色口径），
        // 钮下小字技能名（治愈泡泡/泡泡风暴随形态），冷却扇形 + 秒数同技能键口径。
        // 未携带宠物整钮不画；底盘/图标 alpha 走 baseA/iconA 同跟随透明度设置。
        if (game.petSkillButtonVisible()) {
            jellyCircle(canvas, petCx, petCy,
                if (flashing(petFlashMs)) petR * UiKit.pressScale else petR,
                if (flashing(petFlashMs)) UiKit.brighten(UiKit.btnSkill) else UiKit.btnSkill,
                UiKit.btnSkillEdge)
            p.alpha = iconA
            drawPx(canvas, arrayOf(
                "..BBBB..",
                ".BWWBBB.",
                "BWBBBBBB",
                "BBBBBBBb",
                "BBBBBB..",
                ".BBBB...",
                "..BB....",
            ), mapOf('B' to if (game.petEvolved()) UiKit.petBubbleEvo else UiKit.petBubble,
                'b' to UiKit.brighten(if (game.petEvolved()) UiKit.petBubbleEvo else UiKit.petBubble, 0.3f),
                'W' to Color.WHITE), petCx, petCy, petR * 0.17f)
            p.alpha = 255
            if (game.petSkillCdT > 0f) {
                p.alpha = iconA
                cdMask(canvas, petCx, petCy, petR, game.petSkillCdT / Game.PET_SKILL_CD)
                p.alpha = 255
                PixelText.draw(canvas, "${game.petSkillCdT.toInt() + 1}s", petCx, petCy + dp(5f) * ctlScale,
                    dp(UiKit.textSmall) * ctlScale, Color.WHITE, iconA) // v4.25 CD 像素字
                cdReadyRing(canvas, petCx, petCy, petR, game.petSkillCdT, pet = true)
            }
            drawKeyLabel(canvas, game.petSkillName(), petCx, petCy + petR + dp(13f) * ctlScale) // v4.25 冷钢像素标签
            tp.alpha = 255
        }

        // v3.15：喝药长按选单（战斗内浮层；暂停/非进行态不画，防与弹窗叠层）
        if (potionMenuOpen && !game.paused && game.state == Game.STATE_PLAYING) {
            val names = arrayOf("药水", "大药水", "狂暴", "护盾")
            val c0 = potMenuCenter(0); val c3 = potMenuCenter(3)
            p.alpha = 215
            p.style = Paint.Style.FILL
            p.color = UiKit.panelFill
            val padX = potMenuR + dp(10f); val padY = potMenuR + dp(16f)
            canvas.drawRect(c0[0] - padX, c0[1] - padY, c3[0] + padX, c0[1] + padY, p) // v4.25 直角石板选单
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1.5f)
            p.color = UiKit.steelEdge
            canvas.drawRect(c0[0] - padX, c0[1] - padY, c3[0] + padX, c0[1] + padY, p)
            p.style = Paint.Style.FILL
            p.strokeWidth = 1f
            p.alpha = 255
            for (i in 0..3) {
                val ctr = potMenuCenter(i)
                val cnt = potMenuCount(i)
                val col = if (i == 0) Color.rgb(232, 84, 84) else elixirColor(i - 1)
                jellyCircle(canvas, ctr[0], ctr[1], potMenuR, UiKit.btnPotion, UiKit.btnPotionEdge)
                drawFlaskShape(canvas, ctr[0], ctr[1] - dp(2f), potMenuR * 1.05f, col)
                if (cnt <= 0) {   // 无库存压暗（仍可点，点了由 Game 侧 say 拒绝原因）
                    p.alpha = 130
                    p.color = UiKit.panelFill
                    canvas.drawCircle(ctr[0], ctr[1], potMenuR, p)
                    p.alpha = 255
                }
                PixelText.draw(canvas, names[i], ctr[0], ctr[1] + potMenuR + dp(12f) * ctlScale,
                    dp(UiKit.textMicro) * ctlScale, UiKit.labelSteelBright) // v4.25 选单名像素字
                PixelText.draw(canvas, "×$cnt", ctr[0], ctr[1] - potMenuR - dp(4f) * ctlScale,
                    dp(UiKit.textMicro) * ctlScale, UiKit.gold)
                tp.alpha = 255
            }
        }

        // v4.30 引导按键脉冲指引环（步0摇杆/步1攻击/步2翻滚+药水）
        if (guideStep >= 0 && !editMode) {
            val pulse = 0.65f + 0.35f * sin(System.currentTimeMillis() / 280.0).toFloat()
            p.color = Color.argb((230 * pulse).toInt(), 255, 214, 110)
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(3f)
            when (guideStep) {
                0 -> canvas.drawCircle(joyHomeX, joyHomeY, joyBaseR + dp(6f), p)
                1 -> canvas.drawCircle(atkCx, atkCy, atkR + dp(6f), p)
                else -> {
                    canvas.drawCircle(rollCx, rollCy, rollR + dp(6f), p)
                    canvas.drawCircle(potCx, potCy, potR + dp(6f), p)
                }
            }
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
        }
        // v4.42 触控自检透视（设置开关，默认关）：真实热区圈+直径dp标注、
        // 摇杆死区圈、最近触点、命中/落空计数与八向识别——真机手感自验用
        if (ControlSettings.inputDiag && !editMode) {
            val keys = arrayOf(
                floatArrayOf(atkCx, atkCy, atkR, 39f), floatArrayOf(rollCx, rollCy, rollR, 25f),
                floatArrayOf(potCx, potCy, potR, 25f), floatArrayOf(skCx, skCy, skR, 26f),
                floatArrayOf(swapCx, swapCy, swapR, 21f), floatArrayOf(petCx, petCy, petR, 21f))
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(1.5f)
            for ((i, k) in keys.withIndex()) {
                if (i == 4 && !game.swapButtonVisible()) continue
                if (i == 5 && !game.petSkillButtonVisible()) continue
                p.color = Color.argb(220, 80, 220, 255)
                canvas.drawCircle(k[0], k[1], hitR(k[2]), p)
                tp.color = Color.rgb(160, 240, 255); tp.textSize = dp(UiKit.textMicro)
                // 标注放圈内顶部，避免与技能名/邻键标签重叠（云机实拍修正）
                canvas.drawText("${InputLogic.hitDiameterDp(k[3], ctlScale).toInt()}dp",
                    k[0], k[1] - hitR(k[2]) + dp(13f), tp)
            }
            // 死区圈（橙）+ 输出向量（绿线）
            p.color = Color.argb(230, 255, 170, 60)
            canvas.drawCircle(bx, by, joyBaseR * InputLogic.dzOf(ControlSettings.joyDzTier), p)
            p.color = Color.argb(230, 120, 255, 140); p.strokeWidth = dp(2.5f)
            canvas.drawLine(bx, by, bx + game.joyX * joyBaseR, by + game.joyY * joyBaseR, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
            if (diagLastX >= 0f) {
                p.color = Color.argb(200, 255, 90, 90)
                canvas.drawCircle(diagLastX, diagLastY, dp(5f), p)
            }
            // 计数面板（左中，不盖摇杆/按键簇）
            val hits = diagHits.sum()
            val oct = (0..7).joinToString("") { if (diagOctants and (1 shl it) != 0) "●" else "○" }
            val lineList = mutableListOf(
                "触控自检 · 死区${InputLogic.DZ_NAMES[ControlSettings.joyDzTier]}",
                "攻${diagHits[0]} 滚${diagHits[1]} 药${diagHits[2]} 技${diagHits[3]} 切${diagHits[4]} 宠${diagHits[5]}",
                "摇杆$diagJoy 左误触$diagLeftMiss 取消$diagCancel",
                "${InputLogic.missRateText(hits, diagMiss)} 八向 $oct")
            // v4.42修复轮：落空率偏高时给一句可执行建议（评审团共识）
            if (diagMiss >= 3 && hits + diagMiss > 0 && diagMiss * 100 / (hits + diagMiss) >= 20)
                lineList.add("建议：落空偏高，调大按键")
            val lines = lineList.toTypedArray()
            val pw = dp(216f); val ph = dp(20f) * lines.size + dp(12f)
            val px0 = dp(10f); val py0 = height * 0.30f
            p.color = Color.argb(165, 10, 14, 20) // 修复轮: 面板更透少遮战况
            canvas.drawRect(px0, py0, px0 + pw, py0 + ph, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(1.5f); p.color = UiKit.steelEdge
            canvas.drawRect(px0, py0, px0 + pw, py0 + ph, p)
            p.style = Paint.Style.FILL; p.strokeWidth = 1f
            tp.textAlign = Paint.Align.LEFT
            for ((i, s) in lines.withIndex()) {
                tp.color = if (i == 0) UiKit.gold else Color.WHITE
                tp.textSize = dp(UiKit.textMicro + 1f)
                canvas.drawText(s, px0 + dp(8f), py0 + dp(20f) * (i + 1), tp)
            }
            tp.textAlign = Paint.Align.CENTER
        }
        // v1.10.0 位置编辑模式：两簇各画金色虚线框 + 簇名，提示可整簇拖动
        if (editMode) {
            editPaint.strokeWidth = dp(1.5f)
            val jr = clusterRect(true)
            editRect.set(jr.left - dp(6f), jr.top - dp(6f), jr.right + dp(6f), jr.bottom + dp(6f))
            canvas.drawRect(editRect, editPaint)
            val br = clusterRect(false)
            editRect.set(br.left - dp(6f), br.top - dp(6f), br.right + dp(6f), br.bottom + dp(6f))
            canvas.drawRect(editRect, editPaint)
            tp.color = UiKit.gold; tp.textSize = dp(UiKit.textSmall)
            canvas.drawText("摇杆（可拖动）", (jr.left + jr.right) / 2f, jr.top - dp(12f), tp)
            canvas.drawText("按键（可拖动）", (br.left + br.right) / 2f, br.top - dp(12f), tp)
        }
    }

    // v4.21：地图点按转发（MainActivity 注入 gameView.handleMapTap）——小地图
    // 热区在右上列，与暂停键（独立 View 在其下方）、摇杆（左半屏）、技能键簇
    // （右下）均不重叠；大地图展开时任意点按先关地图、吞掉不落战斗键
    var onMapTap: ((Float, Float) -> Boolean)? = null
    var guideStep = -1

    // v4.42 触控自检计数（仅透视开启时累积，开启时清零；瞬时量不落盘）
    private var diagHits = IntArray(6)   // 攻击/翻滚/药水/技能/快切/宠物
    private var diagJoy = 0; private var diagMiss = 0; private var diagCancel = 0; private var diagLeftMiss = 0
    private var diagOctants = 0
    private var diagLastX = -1f; private var diagLastY = -1f
    fun resetInputDiag() {
        diagHits = IntArray(6); diagJoy = 0; diagMiss = 0; diagCancel = 0; diagLeftMiss = 0
        diagOctants = 0; diagLastX = -1f; diagLastY = -1f; invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // v1.10.0 编辑模式：触摸只用于拖整簇，绝不进游戏输入（且进入编辑前 MainActivity 已置 paused）
        if (editMode) return onEditTouch(event)
        val idx = event.actionIndex
        val pid = event.getPointerId(idx)
        val x = event.getX(idx); val y = event.getY(idx)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                diagLastX = x; diagLastY = y // v4.42修复轮: 计数常驻累积, 透视只展示不清零
                // v4.21：地图点按优先（开/关大地图）；未命中返回 false 继续正常判定
                if (onMapTap?.invoke(x, y) == true) { invalidate(); return true }
                // v3.15：选单开着时，点按只服务于选单（命中格子→喝并关闭；点别处→关闭），
                // 一律吞掉、不落到任何战斗键/摇杆上
                if (potionMenuOpen) {
                    potionMenuOpen = false
                    for (i in 0..3) {
                        val ctr = potMenuCenter(i)
                        if (hypot(x - ctr[0], y - ctr[1]) <= hitR(potMenuR)) {
                            lastPressMs = System.currentTimeMillis()
                            potMenuDrink(i)
                            break
                        }
                    }
                    invalidate()
                    return true
                }
                when {
                    hypot(x - atkCx, y - atkCy) <= hitR(atkR) -> {
                        diagHits[0]++; atkPointer = pid; game.attackHeld = true; game.attackBufferT = Game.ATTACK_BUFFER_S // v4.37 预输入 160ms
                    }
                    hypot(x - rollCx, y - rollCy) <= hitR(rollR) -> {
                        diagHits[1]++; lastPressMs = System.currentTimeMillis(); rollFlashMs = lastPressMs; game.queueRoll()
                    }
                    hypot(x - potCx, y - potCy) <= hitR(potR) -> {
                        // v3.15：按下先不喝——短按（抬手时未触发长按）喝普通药水，
                        // 长按 0.35 秒弹选单（见 potLongRunnable 与 ACTION_UP 分支）
                        lastPressMs = System.currentTimeMillis()
                        diagHits[2]++; potPointer = pid; potLongFired = false
                        removeCallbacks(potLongRunnable)
                        postDelayed(potLongRunnable, 350L)
                    }
                    hypot(x - skCx, y - skCy) <= hitR(skR) -> {
                        diagHits[3]++; lastPressMs = System.currentTimeMillis(); skillFlashMs = lastPressMs; game.useSkill()
                    }
                    // v4.3：快切钮（无副武器不命中、点按落回摇杆区判定）
                    game.swapButtonVisible() && hypot(x - swapCx, y - swapCy) <= hitR(swapR) -> {
                        diagHits[4]++; lastPressMs = System.currentTimeMillis(); swapFlashMs = lastPressMs; game.swapWeapons()
                    }
                    // v4.16：宠物主动技钮（未携带不命中、点按落回摇杆区判定）
                    game.petSkillButtonVisible() && hypot(x - petCx, y - petCy) <= hitR(petR) -> {
                        diagHits[5]++; lastPressMs = System.currentTimeMillis(); petFlashMs = lastPressMs; game.usePetSkill()
                    }
                    x < width * 0.48f && joyPointer < 0 -> {
                        diagJoy++; joyPointer = pid; joyOx = x; joyOy = y; joyKx = x; joyKy = y
                        updateJoy(x, y)
                    }
                    // v4.42修复轮：左半屏第二指（摇杆已被占）= 左误触入账
                    x < width * 0.48f -> diagLeftMiss++
                    // v4.42：右半屏按下未命中任何键 = 落空（自检证据，行为不变）
                    else -> diagMiss++
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    if (event.getPointerId(i) == joyPointer) {
                        updateJoy(event.getX(i), event.getY(i))
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (pid == joyPointer) {
                    joyPointer = -1; game.joyX = 0f; game.joyY = 0f
                }
                if (pid == atkPointer) {
                    atkPointer = -1; game.attackHeld = false
                }
                if (pid == potPointer) {
                    // v3.15：短按抬手才喝普通药水；长按已弹选单时抬手不喝、选单保留待点选
                    removeCallbacks(potLongRunnable)
                    if (!potLongFired && event.actionMasked != MotionEvent.ACTION_CANCEL) {
                        game.drinkPotion()
                    }
                    potPointer = -1; potLongFired = false
                }
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    diagCancel++
                    joyPointer = -1; atkPointer = -1; potPointer = -1
                    removeCallbacks(potLongRunnable)
                    game.joyX = 0f; game.joyY = 0f; game.attackHeld = false
                }
            }
        }
        invalidate()
        return true
    }

    /** 编辑模式拖动：按下命中哪簇的包围盒（外扩 14dp 好抓）就拖哪簇；偏移以手势起点
     *  的「有效偏移（钳制后）」为基准 + 总位移换算，拖动中实时写内存值并重排（computeLayout
     *  再钳制一次，整簇永不出屏），松手把钳制后的有效偏移写回设置并落盘。 */
    private fun onEditTouch(event: MotionEvent): Boolean {
        val x = event.getX(0); val y = event.getY(0)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pad = dp(14f)
                val jr = clusterRect(true); val br = clusterRect(false)
                dragCluster = when {
                    x >= jr.left - pad && x <= jr.right + pad &&
                        y >= jr.top - pad && y <= jr.bottom + pad -> 1
                    x >= br.left - pad && x <= br.right + pad &&
                        y >= br.top - pad && y <= br.bottom + pad -> 2
                    else -> 0
                }
                if (dragCluster != 0) {
                    dragStartX = x; dragStartY = y
                    if (dragCluster == 1) {
                        dragStartDxDp = effJoyDx / density; dragStartDyDp = effJoyDy / density
                    } else {
                        dragStartDxDp = effBtnDx / density; dragStartDyDp = effBtnDy / density
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragCluster != 0) {
                    val ndx = dragStartDxDp + (x - dragStartX) / density
                    val ndy = dragStartDyDp + (y - dragStartY) / density
                    if (dragCluster == 1) ControlSettings.setJoyOffset(ndx, ndy)
                    else ControlSettings.setBtnOffset(ndx, ndy)
                    computeLayout()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragCluster != 0) {
                    // 落盘的是钳制后的有效偏移，避免存下出屏值下次进来又被钳一次产生跳变
                    if (dragCluster == 1) {
                        ControlSettings.setJoyOffset(effJoyDx / density, effJoyDy / density)
                    } else {
                        ControlSettings.setBtnOffset(effBtnDx / density, effBtnDy / density)
                    }
                    ControlSettings.savePositions(context)
                    dragCluster = 0
                }
            }
        }
        invalidate()
        return true
    }

    private fun updateJoy(x: Float, y: Float) {
        var dx = x - joyOx; var dy = y - joyOy
        val d = hypot(dx, dy)
        val maxR = joyBaseR
        if (d > maxR) {
            // v1.8.1 动态基座（floating joystick）：手指拖出半径时基座跟随平移，
            // 旋钮始终贴在边缘——手指与旋钮不再攒过冲位移差，反向推杆立即响应（修「不跟手」主因）
            val over = d - maxR
            joyOx += dx / d * over; joyOy += dy / d * over
            dx = dx / d * maxR; dy = dy / d * maxR
        }
        joyKx = joyOx + dx; joyKy = joyOy + dy
        val nx = dx / maxR; val ny = dy / maxR
        val mag = hypot(nx, ny)
        // v4.42：死区三档（默认标准 14% 与旧固定值逐值一致），输出走 InputLogic 纯函数
        val out = InputLogic.joyOutput(nx, ny, InputLogic.dzOf(ControlSettings.joyDzTier))
        game.joyX = out[0]; game.joyY = out[1]
        val oct = InputLogic.octantOf(out[0], out[1])
        if (oct >= 0) diagOctants = diagOctants or (1 shl oct)
    }
}
