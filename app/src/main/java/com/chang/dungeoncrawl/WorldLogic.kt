package com.chang.dungeoncrawl

/**
 * v4.79 大地图探索纯逻辑（无 Android 依赖，JVM 自测直测）：
 * 一区开放原野的确定性布局（1 大区 / 3 地标 / 5 群野怪 / 6 采集点 /
 * 营地传送点 / 地窟入口）与新模式数值表。
 *
 * 确定性口径：布局只由 (runSeed, 区域等级 tier) 经自有 SplitMix64 流派生，
 * 不读不写地牢生成流/战斗流——现有模式生成指纹零影响；同种子同 tier
 * 重进原野布局逐格一致（物件位置不入存档，读档按此重算）。
 * 数值口径：本表全部为新模式新数值（逐项披露见 ROADMAP v4.79），
 * 现有模式数值零改动；野怪强度复用 makeMonster 的 effFloor=floor(tier)
 * 缩放，不另起公式。
 */
object WorldLogic {

    // ---- 结构常量 ----
    const val LANDMARK_COUNT = 3
    const val GATHER_COUNT = 6
    const val GROUP_COUNT = 5
    const val OBSTACLE_TARGET = 42

    val LANDMARK_NAMES = arrayOf("风蚀石碑", "古树祭坛", "瞭望塔")
    val LANDMARK_LORE = arrayOf(
        "石碑上的刻字被风磨平了大半，只剩一句：「往北走的人，都回来了。」",
        "古树的根须缠着一只旧铁盒，盒里是前人留下的盘缠。",
        "瞭望塔的顶层还留着一盏没熄的灯——守塔人把最后一份补给留给了后来者。")

    // ---- 新模式数值表（v4.79 新增，逐项披露）----
    const val CAMP_HEAL_FRAC = 0.25f        // 营地休息回复 25% 最大生命（每区域等级一次）
    const val LANDMARK_GOLD_BASE = 30       // 地标首访金币 = 30 + 6×tier（每 tier 每地标一次）
    const val LANDMARK_GOLD_PER_TIER = 6
    const val GATHER_YIELD = 2              // 采集点产量（药草/铁矿石/皮革各 2 点轮换）
    const val GATHER_YIELD_HI = 3           // tier≥5 时产量 3
    const val GATHER_HI_TIER = 5
    const val CAVE_CLEAR_GOLD_BASE = 40     // 地窟通关返回奖励金币 = 40 + 8×tier
    const val CAVE_CLEAR_GOLD_PER_TIER = 8
    const val ELITE_GROUP_CHANCE = 0.15f    // tier≥2 时每群首领 15% 为精英（布局流掷定）

    fun landmarkGold(tier: Int): Int = LANDMARK_GOLD_BASE + LANDMARK_GOLD_PER_TIER * tier
    fun caveClearGold(tier: Int): Int = CAVE_CLEAR_GOLD_BASE + CAVE_CLEAR_GOLD_PER_TIER * tier
    fun gatherYield(tier: Int): Int = if (tier >= GATHER_HI_TIER) GATHER_YIELD_HI else GATHER_YIELD

    /** 每群野怪数：tier1-4 为 2 只，5-8 为 3 只，9+ 为 4 只（全图 10/15/20 只）。 */
    fun groupSize(tier: Int): Int = 2 + minOf(2, (tier - 1).coerceAtLeast(0) / 4)

    /** 采集点材料种类：0=药草 1=铁矿石 2=皮革（与合成系统材料池衔接，精华不入采集守门槛）。 */
    fun gatherKind(idx: Int): Int = idx % 3
    val GATHER_NAMES = arrayOf("药草丛", "铁矿脉", "兽皮架")

    /** 一次布局产物：全部为格下标（y*W+x），怪物为 (类型, 格, 是否精英)。 */
    class Layout(
        val spawn: Int,
        val camp: Int,
        val cave: Int,
        val landmarks: IntArray,
        val gathers: IntArray,
        val obstacles: IntArray,
        val monsters: List<Triple<Int, Int, Boolean>>,
    )

    /** SplitMix64：自有序列，不依赖运行时 Random 实现（种子跨版本稳定）。 */
    private class Rng(seed: Long) {
        private var state = seed
        fun nextLong(): Long {
            state += -7046029254386353131L // 0x9E3779B97F4A7C15
            var z = state
            z = (z xor (z ushr 30)) * -4658895280553007687L // 0xBF58476D1CE4E5B9
            z = (z xor (z ushr 27)) * -7723592293110705685L // 0x94D049BB133111EB
            return z xor (z ushr 31)
        }
        fun nextInt(bound: Int): Int = ((nextLong() ushr 33) % bound).toInt()
        fun nextFloat(): Float = (nextLong() ushr 40).toFloat() / (1L shl 24).toFloat()
    }

    private fun cell(x: Int, y: Int) = y * Game.W + x
    private fun cx(c: Int) = c % Game.W
    private fun cy(c: Int) = c / Game.W
    private fun dist2(a: Int, b: Int): Int {
        val dx = cx(a) - cx(b); val dy = cy(a) - cy(b)
        return dx * dx + dy * dy
    }

    /**
     * 确定性布局：锚点分区（南营地/北地窟/三地标分置西北·东北·中北/
     * 五群野怪分置中段）+ 布局流抖动；障碍落版后 BFS 连通复检，
     * 堵路的障碍逐个撤掉——关键点（营地/地窟/地标/采集）恒可达。
     */
    fun layout(runSeed: Long, tier: Int): Layout {
        val rng = Rng(runSeed xor (tier.toLong() * -7046029254386353131L) xor 0x574F524C44L) // "WORLD"
        val spawn = cell(Game.W / 2, Game.H - 3)
        val camp = cell(Game.W / 2 - 3, Game.H - 3)
        fun jitter(ax: Int, ay: Int, r: Int): Int {
            val x = (ax + rng.nextInt(2 * r + 1) - r).coerceIn(2, Game.W - 3)
            val y = (ay + rng.nextInt(2 * r + 1) - r).coerceIn(2, Game.H - 3)
            return cell(x, y)
        }
        val cave = jitter(Game.W / 2, 3, 2)
        val landmarks = intArrayOf(
            jitter(4, 4, 1), jitter(Game.W - 5, 4, 1), jitter(Game.W / 2 + 7, 9, 1))
        val reserved = HashSet<Int>()
        reserved.add(spawn); reserved.add(camp); reserved.add(cave)
        landmarks.forEach { reserved.add(it) }
        // 采集点：全图散布，离出生点 ≥4 格、彼此 ≥3 格
        val gathers = IntArray(GATHER_COUNT) { -1 }
        var gi = 0; var guard = 0
        while (gi < GATHER_COUNT && guard++ < 400) {
            val c = cell(2 + rng.nextInt(Game.W - 4), 2 + rng.nextInt(Game.H - 4))
            if (c in reserved || dist2(c, spawn) < 16) continue
            if (gathers.any { it >= 0 && dist2(c, it) < 9 }) continue
            gathers[gi++] = c; reserved.add(c)
        }
        // 兜底：散布失败时沿中线补齐（确定性，不留 -1）
        var fx = 3
        while (gi < GATHER_COUNT) {
            val c = cell(fx, Game.H / 2)
            if (c !in reserved) { gathers[gi++] = c; reserved.add(c) }
            fx += 4
        }
        // 五群野怪：锚点中段分区，类型随 tier 轮换（史莱姆/哥布林/骷髅/兽人/冲锋兽）
        val groupTypes = intArrayOf(Game.M_SLIME, Game.M_GOBLIN, Game.M_SKELETON, Game.M_ORC, Game.M_CHARGER)
        val anchors = arrayOf(
            intArrayOf(6, 14), intArrayOf(Game.W - 7, 14), intArrayOf(10, 8),
            intArrayOf(Game.W - 11, 8), intArrayOf(Game.W / 2, 16))
        val monsters = ArrayList<Triple<Int, Int, Boolean>>()
        val size = groupSize(tier)
        for (g in 0 until GROUP_COUNT) {
            val type = groupTypes[(g + tier - 1) % GROUP_COUNT]
            val anchor = jitter(anchors[g][0], anchors[g][1], 1)
            val eliteLeader = tier >= 2 && rng.nextFloat() < ELITE_GROUP_CHANCE
            var placed = 0; var g2 = 0
            while (placed < size && g2++ < 60) {
                val c = cell(
                    (cx(anchor) + rng.nextInt(5) - 2).coerceIn(1, Game.W - 2),
                    (cy(anchor) + rng.nextInt(5) - 2).coerceIn(1, Game.H - 2))
                if (c in reserved || dist2(c, spawn) < 36) continue
                if (monsters.any { it.second == c }) continue
                monsters.add(Triple(type, c, placed == 0 && eliteLeader))
                placed++
            }
        }
        // 障碍（树石柱）：避开关键点 2 格半径与怪位；BFS 不通则从尾部逐个撤
        val monCells = monsters.map { it.second }.toHashSet()
        val obstacles = ArrayList<Int>()
        guard = 0
        while (obstacles.size < OBSTACLE_TARGET && guard++ < 600) {
            val c = cell(1 + rng.nextInt(Game.W - 2), 1 + rng.nextInt(Game.H - 2))
            if (c in reserved || c in monCells || c in obstacles) continue
            if (reserved.any { dist2(c, it) <= 4 }) continue
            obstacles.add(c)
        }
        val keyCells = ArrayList<Int>()
        keyCells.add(camp); keyCells.add(cave)
        landmarks.forEach { keyCells.add(it) }
        gathers.forEach { keyCells.add(it) }
        while (obstacles.isNotEmpty() && !allReachable(spawn, obstacles.toHashSet(), keyCells)) {
            obstacles.removeAt(obstacles.size - 1)
        }
        return Layout(spawn, camp, cave, landmarks, gathers,
            obstacles.toIntArray(), monsters)
    }

    /** BFS：spawn 出发，所有关键点可达（障碍格不可走，边界墙由调用方保证）。 */
    fun allReachable(spawn: Int, obstacles: Set<Int>, targets: List<Int>): Boolean {
        val seen = HashSet<Int>()
        val stack = ArrayList<Int>()
        stack.add(spawn); seen.add(spawn)
        while (stack.isNotEmpty()) {
            val cur = stack.removeAt(stack.size - 1)
            val x = cx(cur); val y = cy(cur)
            for ((dx, dy) in arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))) {
                val nx = x + dx; val ny = y + dy
                if (nx !in 1 until Game.W - 1 || ny !in 1 until Game.H - 1) continue
                val n = cell(nx, ny)
                if (n in obstacles) continue
                if (seen.add(n)) stack.add(n)
            }
        }
        return targets.all { it in seen }
    }
}
