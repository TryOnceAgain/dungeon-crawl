package com.chang.dungeoncrawl

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * 地牢探险 v1.6 — 实时动作 + 武器系统 + 房间制楼层。
 * 世界：3×3 房间格（每格 11×9 瓦片），总网格 33×27。坐标以「格」为单位的浮点数。
 * 瓦片：0=墙 1=地面 2=门 3=地刺 4=毒池 5=石柱（v1.7.6 布局模板障碍，挡人挡弹）。
 * 主循环由 GameView 以固定步长 1/60 调用 update(dt)。
 */
class Weapon(var type: Int, var rarity: Int, var power: Int,
             var crit: Int = 0, var rateMul: Float = 1f, var energyMul: Float = 1f,
             var split: Boolean = false,
             var evolved: Int = 0,   // v3.11 进化 / v4.4 分支：0 未进化 / 1 A 形态「觉醒」/ 2 B 形态「狂怒」（编码第 9 字段；旧档 1 天然 = A）
             var affix: Int = -1) {   // v3.14：武器词条（暗黑式随机词缀，WAFF_* 下标，-1 = 无；跟武器本体走、进编码第 10 字段，数值按品质分档现算）
    // v4.61：耐久（编码第 11 字段，旧编码缺省满耐久）+ 每件强化等级（第 12 字段，旧缺省 0）
    var durability: Int = Game.DURABILITY_MAX[rarity.coerceIn(0, Game.DURABILITY_MAX.size - 1)]
    var enhanceLv: Int = 0
    var evo2: Int = 0   // v4.84 二段进化「升华」分支（编码第 13 字段）：0 未升华 / 1 专精 / 2 共鸣；旧编码缺省 0
    var wearAcc: Float = 0f          // 磨损累积器（瞬时量不入档：高速/简单档半耗靠它确定性折算）
    var durWarnTier: Int = 0         // 已警告钝化档（瞬时量；修理/强化回满后重置，二次钝化再警告）
    fun durabilityMax(): Int = Game.DURABILITY_MAX[rarity.coerceIn(0, Game.DURABILITY_MAX.size - 1)]
    fun durabilityFrac(): Float = if (durabilityMax() <= 0) 0f else durability.toFloat() / durabilityMax()
    /** 钝化档：0 全额 / 1 轻钝(<=30%) / 2 重钝(<=10%) / 3 破损(0)。不销毁不缴械。 */
    fun bluntTier(): Int = when {
        durability <= 0 -> 3
        durabilityFrac() <= 0.10f -> 2
        durabilityFrac() <= 0.30f -> 1
        else -> 0
    }
    fun bluntMul(): Float = Game.BLUNT_MUL[bluntTier()]
    fun enhanceMul(): Float = 1f + Game.ENHANCE_PER_LEVEL * enhanceLv
    // v1.15：已装改装件 id 列表（MOD_* 下标）。只活在玩家当前武器上：
    // 换武器时 Game.stripModsToBag 先把它们卸回背包，离手武器恒为空槽。
    // v4.3 例外：副武器整件保留改装件（快切不剥离，两把各带各的，见 swapWeapons）。
    val mods = ArrayList<Int>()
    /** 改装槽数：普通 1 个，传说（rarity 4）2 个。 */
    fun slotCount(): Int = if (rarity == 4) 2 else 1
    fun hasMod(id: Int): Boolean = mods.contains(id)
    /** v3.11：显示名在显示层拼「觉醒·」前缀（基础名不改，编码/存档只存 evolved 标志）。
     *  v3.14：词条名同理在显示层拼后缀「·<词条名>」（如 稀有·雷电法杖·锋利）。 */
    fun displayName(): String = (if (durability <= 0) "破损·" else "") +
        "${if (evo2 > 0) "升华·" else ""}${when (evolved) { 1 -> "觉醒·"; 2 -> "狂怒·"; else -> "" }}${Game.RARITY_NAMES[rarity]}·${Game.WP_NAMES[type]}" +
        (if (affix in Game.WAFF_NAMES.indices) "·${Game.WAFF_NAMES[affix]}" else "") +
        if (enhanceLv > 0) " +$enhanceLv" else ""
    // v4.56：等级成长与结算 dmgScale 同源常量（旧 0.10 与结算 0.09 漂移，
    // UI 估算偏高；纯显示修正，结算数值零改动）
    fun approxDamage(level: Int): Int =
        (power * Game.WP_DMG_MUL[type] * (1f + (level - 1) * Game.LEVEL_DMG_RATE)).roundToInt()
    fun describe(level: Int): String {
        val sb = StringBuilder()
        sb.append(displayName()).append("（基础伤害 ~").append(approxDamage(level))   // v4.66：卡面为基础口径，HUD/当前武器为结算口径 displayDamage
        if (type == Game.WP_LASER) sb.append("/跳")
        sb.append("）")
        when (type) {
            Game.WP_SPEAR -> sb.append(" 长距穿透")
            Game.WP_MOONBLADE -> sb.append(" 环绕切割/击")
            Game.WP_BLAST -> sb.append(" 爆炸溅射")
            Game.WP_THUNDER -> sb.append(" 电弧跳跃")
        }
        if (crit > 0) sb.append(" 暴击").append(crit).append("%")
        // v4.56：按实际倍率动态生成，文案与数值永不漂移（现值 1.15/0.8 显示不变）
        if (rateMul > 1.01f) sb.append(" 射速+").append(((rateMul - 1f) * 100).roundToInt()).append("%")
        if (energyMul < 0.99f) sb.append(" 耗能-").append(((1f - energyMul) * 100).roundToInt()).append("%")
        if (split) sb.append(" 命中分裂")
        // v1.15：改装槽与已装件（对比卡/武器卡共用此描述）
        sb.append(" 槽×").append(slotCount())
        if (mods.isNotEmpty()) sb.append(" 🔧").append(mods.joinToString("/") { Game.MOD_NAMES[it] })
        // v3.11：进化标记与专属效果（伤害 ×1.25 / 攻速间隔 ×0.92 的通用增益另在结算漏斗）
        if (evolved == 1) sb.append(" ✨觉醒：").append(Game.EVO_DESC[type])
        if (evolved == 2) sb.append(" 🔥狂怒：").append(Game.EVO_B_DESC[type])
        if (evo2 in 1..2) sb.append(" ⬆升华·").append(Game.EVO2_NAMES[evo2]).append("：").append(Game.evo2Desc(evo2))
        sb.append(" 耐久 ").append(durability).append("/").append(durabilityMax())
        if (enhanceLv > 0) sb.append(" 强化 +").append(enhanceLv)
            .append("（伤害 +").append(enhanceLv * 4).append("%）")
        when (bluntTier()) {
            1 -> sb.append(" ⚠轻钝（伤害 ×0.90）")
            2 -> sb.append(" ⚠重钝（伤害 ×0.80）")
            3 -> sb.append(" ⚠破损（伤害 ×0.65，找铁匠修理）")
        }
        // v4.80：专属归属与机制（所有武器卡/图鉴/对比共用 describe，一处可见）
        val owner = Game.WP_OWNER[type]
        sb.append(" 专属：").append(Game.CHAR_NAMES[owner]).append("·")
            .append(Game.SIG_NAMES[owner]).append("（每").append(Game.SIG_EVERY[owner])
            .append("次命中").append(Game.SIG_DESC[owner]).append("）；作副武器被动：")
            .append(Game.subPassiveText(type))
        // v3.14：词条行（数值按本武器品质档现算，与结算漏斗同源）
        if (affix in Game.WAFF_NAMES.indices) sb.append(" 词条·").append(Game.WAFF_NAMES[affix])
            .append("：").append(Game.weaponAffixText(this))
        return sb.toString()
    }
    fun encode(): String =
        // v1.15：第 8 字段 = 已装改装件，件间用 "." 分隔——编码会嵌进逗号分隔的
        // 玩家段/商人段与冒号分隔的物品段，绝不能用 "," 或 ":" 当件间分隔符
        // v3.11：第 9 字段 = 进化标志（0/1）；旧编码（7/8 字段）无此字段，decode 默认未进化
        // v3.14：第 10 字段 = 词条 id（-1 = 无）；旧编码（≤9 字段）无此字段，decode 默认无词条
        // v4.61：第 11/12 字段 = 耐久 / 每件强化等级（旧编码无此二字段，decode 缺省满耐久 / 未强化）
        "$type|$rarity|$power|$crit|${(rateMul * 100).roundToInt()}|${(energyMul * 100).roundToInt()}|${if (split) 1 else 0}|${if (mods.isEmpty()) "-" else mods.joinToString(".")}|$evolved|$affix|$durability|$enhanceLv|$evo2"
    companion object {
        fun decode(s: String): Weapon? = try {
            val f = s.split("|")
            // v1.7.8：type/rarity 等一律 coerce 进合法范围，任何调用点拿到手都不会
            // 在 WP_NAMES/RARITY_NAMES 下标处越界（主存档的原始范围校验在 deserialize 里另做）
            val w = Weapon(f[0].toInt().coerceIn(0, Game.WP_NAMES.size - 1),
                f[1].toInt().coerceIn(0, Game.RARITY_NAMES.size - 1),
                f[2].toInt().coerceIn(1, 9999), f[3].toInt().coerceIn(0, 100),
                (f[4].toInt() / 100f).coerceIn(0.2f, 5f),
                (f[5].toInt() / 100f).coerceIn(0.2f, 5f),
                f[6].toInt() == 1)
            // v3.11：第 9 字段 = 进化标志（旧编码无此字段 = 未进化）
            w.evolved = (f.getOrNull(8)?.toIntOrNull() ?: 0).coerceIn(0, 2)   // v4.4：0/1/2 三态（旧档 1 = A 形态）
            // v3.14：第 10 字段 = 词条 id（旧编码无此字段 = 无词条；越界 coerce 回 -1 兜底）
            w.affix = (f.getOrNull(9)?.toIntOrNull() ?: -1).let {
                if (it in Game.WAFF_NAMES.indices || it == -1) it else -1
            }
            // v4.61：第 11 字段耐久（旧编码缺省满；越界 clamp 入界不判死整档——
            // 未来调品质表时旧档耐久超新上限只夹取，评审团清单轮定案）
            w.durability = (f.getOrNull(10)?.toIntOrNull() ?: w.durabilityMax())
                .coerceIn(0, w.durabilityMax())
            // v4.61：第 12 字段每件强化（旧编码缺省 0；clamp 0..ENHANCE_MAX）
            w.enhanceLv = (f.getOrNull(11)?.toIntOrNull() ?: 0).coerceIn(0, Game.ENHANCE_MAX)
            // v4.84：第 13 字段升华分支（旧编码缺省 0；未进化武器恒 0，防非存档路径白嫖）
            w.evo2 = if (w.evolved > 0) (f.getOrNull(12)?.toIntOrNull() ?: 0).coerceIn(0, 2) else 0
            w.durWarnTier = w.bluntTier()
            // v1.15：第 8 字段 = 已装改装件（旧编码无此字段 = 无改装）；
            // coerce 进合法范围、去重、截到槽数上限（主存档原始校验在 deserialize 另做）
            val mf = f.getOrNull(7)
            if (mf != null && mf != "-") {
                for (tok in mf.split(".")) {
                    val id = tok.toInt()
                    if (id in Game.MOD_NAMES.indices && !w.mods.contains(id) &&
                        w.mods.size < w.slotCount()) w.mods.add(id)
                }
            }
            w
        } catch (e: Exception) { null }
    }
}

/**
 * v2.7：防具单件（四槽：头盔 / 胸甲 / 护腿 / 战靴）。属性 = 槽位 + 品质 + 防御 + 生成层
 * + 0~2 条副词条（affix id + 数值，-1 = 无）。编码沿用武器的 "|" 分隔——它会嵌进
 * 逗号分隔的玩家/商人段与冒号分隔的物品段、"/" 分隔的存档尾段，绝不能用 "," ":" ";" "/"。
 * 名字由槽位/品质/防御/生成层确定性派生（不入存档，读档按同字段重算、恒一致）。
 * v2.8：尾加套装 id（-1 = 无套装）与强化等级（0..3，跟件走）；编码 10 字段，8 字段旧件兼容。
 */
class ArmorPiece(var slot: Int, var rarity: Int, var def: Int, var genFloor: Int,
                 var affix1: Int = -1, var affix1Val: Int = 0,
                 var affix2: Int = -1, var affix2Val: Int = 0,
                 var setId: Int = -1, var forgeLv: Int = 0) {
    fun affixCount(): Int = (if (affix1 >= 0) 1 else 0) + (if (affix2 >= 0) 1 else 0)
    fun affixVal(id: Int): Int {
        if (id < 0) return 0
        return when (id) { affix1 -> affix1Val; affix2 -> affix2Val; else -> 0 }
    }
    /** v2.8：强化加成——每级 +基础防御的 12%（取整、每级至少 +1），强化跟件走、不随换装转移。 */
    fun forgeDefBonus(): Int = forgeLv * max(1, (def * Game.ARMOR_FORGE_DEF_FRAC).roundToInt())
    /** 有效防御 = 基础 + 强化加成；总防御与减伤、对比卡都按它算，def 本身只作生成/定价锚。 */
    fun effDef(): Int = def + forgeDefBonus()
    fun displayName(): String = "${Game.RARITY_NAMES[rarity]}·${Game.armorBaseName(slot, rarity, def, genFloor, setId)}"
    fun describe(): String {
        val sb = StringBuilder()
        sb.append(Game.SLOT_NAMES[slot]).append(" · 防御 ").append(effDef())
        if (forgeLv > 0) sb.append("（强化 +$forgeLv · 含加成 +${forgeDefBonus()}）")
        if (setId >= 0) sb.append(" · 套装：").append(Game.SET_NAMES[setId])
        if (affix1 >= 0) sb.append(" · ").append(Game.armorAffixText(affix1, affix1Val))
        if (affix2 >= 0) sb.append(" · ").append(Game.armorAffixText(affix2, affix2Val))
        return sb.toString()
    }
    // v2.8：尾加第 9/10 字段 setId / forgeLv；v2.7 的 8 字段编码读入时默认无套装 / 未强化
    fun encode(): String = "$slot|$rarity|$def|$genFloor|$affix1|$affix1Val|$affix2|$affix2Val|$setId|$forgeLv"
    companion object {
        /** 宽松解码（一般调用点兜底，与 Weapon.decode 同口径：coerce 进合法范围）。 */
        fun decode(s: String): ArmorPiece? = try {
            val f = s.split("|")
            if (f.size < 8) null else {
                val p = ArmorPiece(
                    f[0].toInt().coerceIn(0, Game.SLOT_NAMES.size - 1),
                    f[1].toInt().coerceIn(0, Game.RARITY_NAMES.size - 1),
                    f[2].toInt().coerceIn(0, 999), f[3].toInt().coerceIn(1, 9999),
                    f[4].toInt().coerceIn(-1, Game.ARMOR_AFF_NAMES.size - 1), f[5].toInt().coerceIn(0, 999),
                    f[6].toInt().coerceIn(-1, Game.ARMOR_AFF_NAMES.size - 1), f[7].toInt().coerceIn(0, 999),
                    // v2.8：第 9/10 字段（套装 / 强化）——8 字段旧编码无此二字段，默认 -1 / 0
                    if (f.size >= 9) f[8].toInt().coerceIn(-1, Game.SET_NAMES.size - 1) else -1,
                    if (f.size >= 10) f[9].toInt().coerceIn(0, Game.ARMOR_FORGE_MAX) else 0)
                if (p.affix1 >= 0 && p.affix1 == p.affix2) { p.affix2 = -1; p.affix2Val = 0 }
                p
            }
        } catch (e: Exception) { null }

        /** 存档原始校验（deserialize 两段式用）：任一字段越界 = 档损坏，返回 false。 */
        fun rawValid(s: String): Boolean = try {
            val f = s.split("|")
            if (f.size < 8) false else {
                val slot = f[0].toInt(); val rarity = f[1].toInt()
                val def = f[2].toInt(); val genFloor = f[3].toInt()
                val a1 = f[4].toInt(); val a1v = f[5].toInt()
                val a2 = f[6].toInt(); val a2v = f[7].toInt()
                // v2.8：第 9/10 字段在场时一并验范围（8 字段旧编码跳过 = 无套装 / 未强化）
                val setOk = f.size < 9 || f[8].toInt() in -1 until Game.SET_NAMES.size
                val forgeOk = f.size < 10 || f[9].toInt() in 0..Game.ARMOR_FORGE_MAX
                slot in Game.SLOT_NAMES.indices && rarity in Game.RARITY_NAMES.indices &&
                    def in 0..999 && genFloor in 1..9999 &&
                    a1 in -1 until Game.ARMOR_AFF_NAMES.size && a1v in 0..999 &&
                    a2 in -1 until Game.ARMOR_AFF_NAMES.size && a2v in 0..999 &&
                    (a1 < 0 || a2 < 0 || a1 != a2) && setOk && forgeOk
            }
        } catch (e: Exception) { false }
    }
}

/**
 * v3.9：背包格子——一件武器或一件防具（二选一，另一字段为 null）。只存武器与防具：
 * 药水/改装件各有自己的计数（potions / modBag），不进背包。编码入存档时以一位前缀
 * 定种类（"W"+武器编码 / "A"+防具编码），编码本体不含 "/" 与 ";"，可安全嵌进尾段。
 */
class BackpackEntry(val weapon: Weapon?, val armor: ArmorPiece?) {
    fun displayName(): String = weapon?.displayName() ?: armor?.displayName() ?: "？"
    companion object {
        fun ofWeapon(w: Weapon) = BackpackEntry(w, null)
        fun ofArmor(a: ArmorPiece) = BackpackEntry(null, a)
    }
}

/**
 * v2.2 自有 PRNG（SplitMix64 on Long，序列自己掌控）：每日挑战要求同一种子在任何
 * 设备/版本上逐层复现，而 kotlin.random.Random(seed) 的序列不跨版本保证稳定，故不用。
 * state 就是一个 Long，可直接入存档——读档时把双流的 state 原样恢复，
 * 下一层的生成序列与不中断游玩时逐位一致。nextLong 的混合函数即 SplitMix64 本体，
 * 已在 JVM 测试里钉住种子 0 的前三个输出做回归锚点。
 */
class SplitMixRandom(seed: Long) : Random() {
    var state: Long = seed

    override fun nextBits(bitCount: Int): Int {
        if (bitCount == 0) return 0
        return (nextLong() ushr (64 - bitCount)).toInt()
    }

    override fun nextLong(): Long {
        state += GAMMA
        var z = state
        z = (z xor (z ushr 30)) * MUL_A
        z = (z xor (z ushr 27)) * MUL_B
        return z xor (z ushr 31)
    }

    companion object {
        val GAMMA: Long = 0x9E3779B97F4A7C15uL.toLong()
        val MUL_A: Long = 0xBF58476D1CE4E5B9uL.toLong()
        val MUL_B: Long = 0x94D049BB133111EBuL.toLong()

        /** 一步混合：由任意种子派生一个良分布的子流种子（生成流由本局种子这样派生）。 */
        fun mix(seed: Long): Long {
            var z = seed + GAMMA
            z = (z xor (z ushr 30)) * MUL_A
            z = (z xor (z ushr 27)) * MUL_B
            return z xor (z ushr 31)
        }

        /** 按存档里保存的 state 原样恢复一个流（读档续玩时生成序列不断点）。 */
        fun fromState(savedState: Long): SplitMixRandom {
            val r = SplitMixRandom(0L)
            r.state = savedState
            return r
        }
    }
}

class Game(seed: Long = System.nanoTime()) {

    // ---- v2.2：本局种子与双流 PRNG（生成流 / 战斗流互不污染）----
    // 生成流只喂楼层生成与布局类随机（generateFloor 及其专属帮手、生成期的
    // makeMonster/rollWeapon/rollMod 经参数显式传入）；战斗流喂战斗/AI/抽取/表现。
    // 这样玩家在第 1 层怎么打，都不会改变第 3 层的布局——每日挑战同种子同局的根基。
    // 全仓战斗侧调用点仍写作 rnd（属性转发到 combatRnd），生成侧显式写 genRnd。
    var runSeed: Long = seed
        private set
    private var combatRnd = SplitMixRandom(seed)
    private var genRnd = SplitMixRandom(SplitMixRandom.mix(seed xor GEN_STREAM_SALT))
    private val rnd: Random get() = combatRnd

    /** 开局/读档时按种子重建双流（读档走 fromState 恢复存档 state，不经此函数）。 */
    private fun resetStreams(newSeed: Long) {
        runSeed = newSeed
        combatRnd = SplitMixRandom(newSeed)
        genRnd = SplitMixRandom(SplitMixRandom.mix(newSeed xor GEN_STREAM_SALT))
    }

    /** v3.22：种子局标志（整局量，入存档尾段 parts[32]）——经种子码开的局为 true。
     *  只影响纪录口径（不写各模式纪录键、不推进通关成就/NG 解锁，只进名人堂且标注
     *  来源），不参与任何生成与结算数值。普通局（含菜单每日）恒 false。 */
    var seededRun: Boolean = false
        private set

    /** v3.26：本局挑战契约 id（整局量，入存档尾段 parts[33]；CONTRACT_NONE = 无契约）。
     *  在 newRun 漏斗处落定（仅主线/无尽可签，每日/连战强制 NONE），第一层生成前
     *  已生效——负面/奖励全走现行漏斗的 contract*Mul 收口，无契约时逐值不变。
     *  种子码不含契约：种子局重开同图、契约由玩家临场重选（见 MainActivity 种子局入口）。 */
    var contractId: Int = CONTRACT_NONE
        private set

    /** 契约·怪生命乘区（血税 1.15 / 狂徒 1.25，其余 1.0）。 */
    fun contractHpMul(): Float = when (contractId) {
        CT_BLOODTAX -> CONTRACT_HP_MUL_BLOOD
        CT_FRENZY -> CONTRACT_HP_MUL_FRENZY
        else -> 1f
    }

    /** v3.26：契约怪生命放大——与诅咒同构的链尾函数：对已取整的中间值再乘，
     *  makeMonster 生成/读档复现共用同一函数同一中间值（诅咒在其后再乘一层，
     *  两层互不嵌套进连乘式，见 makeMonster 链尾）。无契约恒等。 */
    fun contractScaledHp(v: Int): Int =
        if (contractId == CT_BLOODTAX || contractId == CT_FRENZY)
            (v * contractHpMul()).roundToInt().coerceAtLeast(1) else v

    /** 契约·回复乘区（苦行 0.75，其余 1.0）——挂 potionHeal 与泉水畅饮两处现算点。 */
    fun contractHealMul(): Float = if (contractId == CT_ASCETIC) CONTRACT_HEAL_MUL else 1f

    /** 契约·金币乘区（苦行 1.3 / 市侩 1.5，其余 1.0）——挂 addGold 漏斗。 */
    fun contractGoldMul(): Float = when (contractId) {
        CT_ASCETIC -> CONTRACT_GOLD_MUL_ASCETIC
        CT_MARKET -> CONTRACT_GOLD_MUL_MARKET
        else -> 1f
    }

    /** 契约·经验乘区（紧箍 1.3，其余 1.0）——挂 gainXp 漏斗。 */
    fun contractXpMul(): Float = if (contractId == CT_TIGHTCAP) CONTRACT_XP_MUL else 1f

    /** 契约·掉落乘区（喧嚣 1.5，其余 1.0）与概率收口（封顶 1.0；无契约逐值不变、
     *  掷点次数不变）——挂 killMonster 各掉落判定。 */
    fun contractDropMul(): Float = if (contractId == CT_CACOPHONY) CONTRACT_DROP_MUL else 1f
    fun dropChance(base: Float): Float = (base * contractDropMul()).coerceAtMost(1f)

    /** 契约·精英率乘区（喧嚣 1.5，其余 1.0）——挂 generateFloor 的 eliteP（阈值变、
     *  生成流抽取次数不变）。 */
    fun contractEliteMul(): Float = if (contractId == CT_CACOPHONY) CONTRACT_ELITE_MUL else 1f

    /** 契约·武器伤害乘区（狂徒 1.10，其余 1.0）——挂 weaponHitDamage 独立乘区。 */
    fun contractDmgMul(): Float = if (contractId == CT_FRENZY) CONTRACT_DMG_MUL else 1f

    /** v4.55 契约·怪移速乘区（疾猎 1.10，其余 1.0）——挂 updateMonsters 的
     *  speedMul 链，与难度移速 diffSpeedMul 同链叠乘（普通档疾猎实际 ×1.08×1.10
     *  ≈×1.19，契约文案已明示叠乘）；只改移动速度，不改攻速/Boss 招式 CD。 */
    fun contractMonSpeedMul(): Float = if (contractId == CT_SWIFT_HUNT) CONTRACT_MON_SPEED_MUL else 1f

    /** v4.55 契约·技能冷却乘区（疾猎 0.85，其余 1.0）——挂 startSkillCd 施放
     *  收口，与疾风羁绊/奥术回路并列连乘，现算不入存档。 */
    fun contractSkillCdMul(): Float = if (contractId == CT_SWIFT_HUNT) CONTRACT_SKILL_CD_MUL else 1f

    /** v4.55 契约·承伤乘区（脆甲 1.12，其余 1.0）——挂 damagePlayer 定值抵扣
     *  之后的独立乘区段；hurtDirectly 直伤（地形/反弹/爆炸）不经此漏斗、不吃
     *  脆甲，与护甲/套装同口径，文案「怪物造成的伤害」与此一致。 */
    fun contractTakenMul(): Float = if (contractId == CT_BRITTLE) CONTRACT_TAKEN_MUL else 1f

    /** v4.55 契约·暴击率加项（脆甲 +8 个百分点，其余 0）——挂 effCritChance
     *  加项列，与鹰眼镜片 +8pt 同口径直接相加；暴击率沿用现行无硬顶口径
     *  （掷点 nextFloat()*100 < effCrit，超 100 即必暴，本版不新增封顶）。 */
    fun contractCritAdd(): Float = if (contractId == CT_BRITTLE) CONTRACT_CRIT_ADD else 0f

    /** 商店实价收口（市侩 ×1.25，其余原价）——buyFromShop 的扣款/门槛与商店弹窗
     *  展示价共用；存档里的 shopWeaponPrice/shopArmorPrice 恒存原价、读档不漂移。
     *  只管商店房货架：铁匠锻造/洗点/进化与连战轮间商店不走此处、不受契约影响。 */
    fun shopPrice(base: Int): Int {
        // v4.67：涨价因子 x1.15 与市侩契约 x1.25 并列叠乘；都无时原价逐值不变
        val mul = (if (contractId == CT_MARKET) CONTRACT_SHOP_MUL else 1f) *
            (if (hasFactor(FC_PRICEY)) 1.15f else 1f)
        return if (mul == 1f) base else (base * mul).roundToInt()
    }

    /** 契约展示行（暂停菜单/结算页共用）：无契约返回空串。 */
    fun contractSummary(): String =
        if (contractId in CONTRACT_NAMES.indices)
            "📜 ${CONTRACT_NAMES[contractId]}：${CONTRACT_COST[contractId]} ⇄ ${CONTRACT_GAIN[contractId]}"
        else ""

    /** v4.67：本局因子掩码（整局量，入存档尾段 parts[47]；0 = 无因子）。
     *  newRun 漏斗落定（仅主线/无尽/远征，每日/每周/连战强制 0），第一层
     *  生成前已生效——负面/奖励全走现行漏斗 factor*Mul 收口，无因子逐值不变。
     *  种子码不含因子：种子局重开同图、因子临场重选（同契约口径）。 */
    var factorMask: Int = 0
        private set
    fun hasFactor(id: Int): Boolean = factorMask and (1 shl id) != 0
    /** v4.69：因子点数快照（开局按当时点数表落定、入存档 parts[47] 第二值；
     *  -1 = 无快照旧档/未开局，按当前表回算。防日后调点数表漂移已开局奖励）。 */
    var factorPointsSnap: Int = -1
        private set
    fun factorRewardMul(): Float =
        if (factorPointsSnap >= 0) 1f + factorPointsSnap / 100f else factorRewardMulOf(factorMask)
    /** 因子·承伤乘区（裂甲 1.10）——挂 damagePlayer 护甲抵扣后段。 */
    fun factorTakenMul(): Float = if (hasFactor(FC_CRACKED)) 1.10f else 1f
    /** 因子·玩家移速乘区（重靴 0.92）——挂 playerSpeed。 */
    fun factorSpeedMul(): Float = if (hasFactor(FC_HEAVY)) 0.92f else 1f
    /** 因子·回复乘区（贫瘠 0.85）——挂 potionHeal/泉水/裂隙回复。 */
    fun factorHealMul(): Float = if (hasFactor(FC_BARREN)) 0.85f else 1f
    /** 因子·精英率乘区（喧闹 1.15）——挂 eliteP，只改阈值不耗生成流。 */
    fun factorEliteMul(): Float = if (hasFactor(FC_NOISY)) 1.15f else 1f
    /** 因子·怪生命放大（厚皮 1.10）——makeMonster 链尾（契约层之后、诅咒层
     *  之前），生成/读档复现共用同一中间值；无因子恒等。 */
    fun factorScaledHp(v: Int): Int =
        if (hasFactor(FC_THICK)) (v * 1.10f).roundToInt().coerceAtLeast(1) else v
    /** 因子·怪移速乘区（疾群 1.08）——挂 updateMonsters speedMul 链。 */
    fun factorMonSpeedMul(): Float = if (hasFactor(FC_SWIFT)) 1.08f else 1f
    /** 因子·武器伤害乘区（钝锋 0.92）——挂 weaponHitDamage 独立乘区。 */
    fun factorDmgMul(): Float = if (hasFactor(FC_DULL)) 0.92f else 1f
    /** 因子·技能冷却乘区（迟滞 1.15）——挂 startSkillCd 收口。 */
    fun factorSkillCdMul(): Float = if (hasFactor(FC_LAG)) 1.15f else 1f
    /** 因子展示行（暂停/结算共用）：无因子返回空串。 */
    fun factorSummary(): String =
        if (factorMask == 0) ""
        else "🧬 因子：" + FACTOR_NAMES.indices
            .filter { hasFactor(it) }.joinToString("·") { FACTOR_NAMES[it] } +
            " · 奖励 x" + String.format(java.util.Locale.US, "%.2f", factorRewardMul()) +
            "（与契约/地貌乘区叠乘）"   // v4.68：组合倍率披露（无硬封顶，最高因子x1.34）

    /** v3.22：本局种子码——由本局种子 + 生效后的模式/难度/角色/周目现算（取 newRun
     *  强制口径落定后的字段，编码值即重开参数），任何局都有码可分享。 */
    fun seedCode(): String = encodeSeedCode(runSeed, mode, difficulty, character, ngLevel)

    /** v3.22：种子码解码产物——开局所需的全套参数（种子/模式/难度/角色/周目）。
     *  声明在类本体层级（不放 companion），外部以 Game.SeedParams 引用。 */
    data class SeedParams(val seed: Long, val mode: Int, val diff: Int, val char: Int, val ng: Int)

    /** v3.22：名人堂一条——数值 + 达成角色下标 + 日期（yyyy-MM-dd）+ 是否种子局。
     *  声明在类本体层级（不放 companion），外部以 Game.HofEntry 引用。 */
    data class HofEntry(val value: Int, val char: Int, val date: String, val seeded: Boolean,
                        val contract: Int = -1)   // v3.26：达成时的挑战契约 id（-1 = 无契约；旧条目缺省）

    companion object {
        /** v2.2：生成流派生盐（与战斗流种子做 xor 后再 mix，保证两条流序列无关）。 */
        val GEN_STREAM_SALT: Long = 0xA0761D6478BD642FuL.toLong()
        const val CW = 11
        const val CH = 9
        const val W = 33
        const val H = 27
        const val MAX_FLOOR = 20        // v1.11：总层数 10 → 20（v2.0 起仅主线模式的通关层数；无尽模式层数无上限，本常量在无尽下只作 rollWeapon 品质倾斜封顶与主线存档校验上界）
        // v2.0：游戏模式（选人界面与难度并列切换，记 prefs；入存档 v9 尾段）
        // v2.2：加第三档 MODE_DAILY 每日挑战（种子=当地日期，难度固定普通、20 层主线结构）
        const val MODE_STORY = 0
        const val MODE_ENDLESS = 1
        const val MODE_DAILY = 2
        const val MODE_RUSH = 3   // v2.9：Boss 连战（单层竞技场，轮轮见 Boss）
        const val MODE_ABYSS = 4   // v4.0：深渊远征（无尽下潜 + 远征残响存入/深入抉择）
        const val MODE_WEEKLY = 5  // v4.9：每周挑战（ISO 周种子 + 周规则，20 层、难度固定普通）
        const val MODE_WORLD = 6   // v4.79：大地图探索（开放原野/地标/采集/营地传送/地窟双向，独立存档槽）
        const val MODE_ARENA = 7   // v4.88：竞技场模式（波次生存：怪群/精英/每5波Boss，独立存档槽+本地榜）
        val MODE_NAMES = arrayOf("主线", "无尽", "每日挑战", "Boss 连战", "深渊远征", "每周挑战", "大地图探索", "竞技场")
        // v4.18：显式断行——旧版单行长串在 3 列卡里中途折行（「无限下潜 · 拼最/深层」），
        // 改两行均衡排布（仅开始页模式卡消费此表）
        val MODE_DESC = arrayOf("20 层\n通关结局", "无限下潜\n拼最深层", "今日种子\n全员同局", "单层竞技场\n连战 Boss", "存入撤离\n或深入翻倍", "本周规则\n同周同局", "开放原野\n采集地窟", "波次生存\n拼最高波")

        /** v2.2：每日挑战种子 = 当地日期 yyyyMMdd 的数值（如 2026-11-30 → 20261130）。 */
        fun dailySeedFor(year: Int, month: Int, day: Int): Long =
            year * 10000L + month * 100L + day

        // ---- v4.9：每周挑战 ----
        // 种子 = ISO week-based-year × 100 + ISO 周序（MainActivity 以当地日期取
        // WeekFields.ISO，与每日挑战同为当地时区口径）；规则 id = 周序 mod 6，
        // 故规则可由 runSeed 现算，存档/种子局/读档都不必另存规则字段。
        const val WEEKLY_RULE_FRENZY = 0    // 怪物狂暴：怪攻 +20%
        const val WEEKLY_RULE_GOLD = 1      // 金币盛宴：金币 +50%
        const val WEEKLY_RULE_TALENT = 2    // 天赋丰收：升级所需经验 −25%
        const val WEEKLY_RULE_FRAGILE = 3   // 脆皮英雄：开局生命上限 −30%、残响结算 +50%
        const val WEEKLY_RULE_ELITE = 4     // 精英横行：普通房精英率翻倍
        const val WEEKLY_RULE_SCARCE = 5    // 药剂稀缺：概率药水/药剂掉率减半、金币 +30%
        val WEEKLY_RULE_NAMES = arrayOf("怪物狂暴", "金币盛宴", "天赋丰收", "脆皮英雄", "精英横行", "药剂稀缺")
        val WEEKLY_RULE_DESC = arrayOf(
            "怪物攻击 +20%",
            "金币入账 +50%",
            "升级所需经验 −25%",
            "开局生命上限 −30% · 残响结算 +50%",
            "普通房精英出现率翻倍",
            "概率药水/药剂掉率减半 · 金币入账 +30%")

        /** 每周挑战种子（纯函数）：ISO 周所属年 × 100 + 周序，如 2026 年第 51 周 → 202651。 */
        fun weeklySeedFor(weekBasedYear: Int, week: Int): Long =
            weekBasedYear * 100L + week

        /** 每周种子形态校验：四位年 + 周序 1..53（种子码与存档共用）。 */
        fun weeklySeedValid(seed: Long): Boolean =
            seed in 100001L..999953L && (seed % 100).toInt() in 1..53

        /** 由周种子现算规则 id（纯函数）：周序 mod 6；非法种子返回 -1。 */
        fun weeklyRuleOfSeed(seed: Long): Int =
            if (weeklySeedValid(seed)) ((seed % 100).toInt() % WEEKLY_RULE_NAMES.size) else -1

        /** 本周最佳 prefs 键（纯函数）：按周种子分键——跨周读新键即自动重置。 */
        fun weeklyBestKey(kind: String, seed: Long): String = "weekly_best_${kind}_$seed"

        /** 脆皮英雄的残响乘区（纯函数）：shardsForRun 内收口、结算展示差额同源。 */
        fun weeklyShardsMul(rule: Int): Float =
            if (rule == WEEKLY_RULE_FRAGILE) 1.5f else 1f

        // ---- v3.22：种子码（种子分享）----
        private const val SEED_CODE_VER = 1
        // v4.0：种子码 v2——v1 的打包字节只剩模式 2bit（0..3 已满），装不下 MODE_ABYSS=4；
        // v2 把同一字节重打包为 模式 3bit + 难度 2bit + 角色 3bit（恰满 8bit）。
        // 编码端仅远征/每周模式发 v2（v4.9 起每周 MODE_WEEKLY=5 同走 3bit），其余模式
        // 仍发 v1（输出与旧版逐字一致）；解码端按版本字节分流，v1 路径逐字保留——
        // 旧码在新版照常可解，新码的兼容不受影响。
        private const val SEED_CODE_VER2 = 2
        // Crockford Base32 字母表（无 I/L/O/U，防抄写混淆）
        private const val SEED_CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        /** 种子码编码：[版本 1B | 打包 1B | 周目 1B | 种子 8B | 校验 1B]——打包字节
         *  v1 = 模式2+难度2+角色3（尾 1 位填充）、v2 = 模式3+难度2+角色3（恰满）。
         *  共 12 字节 = 96 bit → 20 个 Base32 字符（尾 4 位填充 0）。校验字节 = 前 11 字节
         *  加权和 mod 256，抄错一位大概率检出，解码端再叠版本/参数范围/填充位校验。 */
        fun encodeSeedCode(seed: Long, mode: Int, diff: Int, char: Int, ng: Int): String {
            val b = ByteArray(12)
            if (mode == MODE_ABYSS || mode == MODE_WEEKLY || mode == MODE_WORLD || mode == MODE_ARENA) {
                b[0] = SEED_CODE_VER2.toByte()
                b[1] = ((mode and 7) or ((diff and 3) shl 3) or ((char and 7) shl 5)).toByte()
            } else {
                b[0] = SEED_CODE_VER.toByte()
                b[1] = ((mode and 3) or ((diff and 3) shl 2) or ((char and 7) shl 4)).toByte()
            }
            b[2] = ng.toByte()
            for (i in 0..7) b[3 + i] = (seed ushr (56 - 8 * i)).toByte()
            b[11] = seedCodeChecksum(b)
            val sb = StringBuilder(20)
            for (g in 0 until 20) {
                var v = 0
                for (k in 0 until 5) {
                    val p = g * 5 + k
                    v = (v shl 1) or (if (p < 96) (b[p / 8].toInt() ushr (7 - p % 8)) and 1 else 0)
                }
                sb.append(SEED_CODE_ALPHABET[v])
            }
            return sb.toString()
        }

        private fun seedCodeChecksum(b: ByteArray): Byte {
            var s = 0
            for (i in 0 until 11) s += (b[i].toInt() and 0xFF) * (i + 3)
            return (s and 0xFF).toByte()
        }

        /** 种子码解码：忽略空格/连字符、大小写不敏感、O→0 与 I/L→1 容错；长度/字符集/
         *  填充位/版本/校验和/参数范围任一不过返回 null（调用方提示「种子码无效」，不崩）。
         *  周目仅主线合法（与 newRun 强制口径一致，码里给非主线带周目视为篡改）；
         *  每日模式的种子须为日期形（与存档种子段校验同款）。 */
        fun decodeSeedCode(raw: String): SeedParams? {
            val s = raw.uppercase().filter { it != '-' && it != ' ' && it != '\n' && it != '\t' }
                .replace('O', '0').replace('I', '1').replace('L', '1')
            if (s.length != 20) return null
            val b = ByteArray(12)
            for (g in 0 until 20) {
                val v = SEED_CODE_ALPHABET.indexOf(s[g]); if (v < 0) return null
                for (k in 0 until 5) {
                    val p = g * 5 + k
                    val bit = (v ushr (4 - k)) and 1
                    if (p < 96) {
                        if (bit == 1) b[p / 8] = (b[p / 8].toInt() or (1 shl (7 - p % 8))).toByte()
                    } else if (bit != 0) return null   // 尾部填充位须全 0（多一层检错）
                }
            }
            if (b[0].toInt() != SEED_CODE_VER && b[0].toInt() != SEED_CODE_VER2) return null
            if (seedCodeChecksum(b) != b[11]) return null
            // v4.0：按版本分流解包（v1 = 模式2+难度2+角色3；v2 = 模式3+难度2+角色3）
            val mode: Int; val diff: Int; val char: Int
            if (b[0].toInt() == SEED_CODE_VER2) {
                mode = b[1].toInt() and 7
                diff = (b[1].toInt() ushr 3) and 3
                char = (b[1].toInt() ushr 5) and 7
            } else {
                mode = b[1].toInt() and 3
                diff = (b[1].toInt() ushr 2) and 3
                char = (b[1].toInt() ushr 4) and 7
            }
            val ng = b[2].toInt() and 0xFF
            if (mode !in MODE_NAMES.indices || diff !in DIFF_NAMES.indices ||
                char !in CHAR_NAMES.indices || ng !in 0..NG_MAX_LEVEL) return null
            if (mode != MODE_STORY && ng != 0) return null
            var seed = 0L
            for (i in 0..7) seed = (seed shl 8) or (b[3 + i].toLong() and 0xFF)
            if (mode == MODE_DAILY) {
                val mo = (seed / 100 % 100).toInt(); val dy = (seed % 100).toInt()
                if (seed !in 10000101L..99991231L || mo !in 1..12 || dy !in 1..31) return null
            }
            // v4.9：每周种子须为 YYYYWW 形态（规则由周序派生，任意种子无从谈起）
            if (mode == MODE_WEEKLY && !weeklySeedValid(seed)) return null
            return SeedParams(seed, mode, diff, char, ng)
        }

        /** 种子码展示格式：每 5 字符一组以「-」分隔（解码端忽略分隔符）。 */
        fun formatSeedCode(code: String): String = code.chunked(5).joinToString("-")

        // ---- v3.22：本地名人堂（最佳单局，全存 prefs、不进游戏存档）----
        /** 七榜 prefs 键与榜名（下标同序）：主线最深层（总榜、不分难度）/ 无尽最深层 /
         *  连战最高轮 / 单局击杀最高（全模式）/ 单局残响最高（全模式，取结算实发量）/
         *  远征最深层 / 周挑战最深层（v4.9 追加第七榜，不并入每日——每日无专属榜）。 */
        val HOF_KEYS = arrayOf("hof_story_floor", "hof_endless_floor", "hof_rush_round", "hof_kills", "hof_shards", "hof_abyss_floor", "hof_weekly_floor", "hof_arena_wave")
        val HOF_LABELS = arrayOf("主线最深层", "无尽最深层", "连战最高轮", "单局击杀最高", "单局残响最高", "远征最深层", "周挑战最深层", "竞技场最高波")

        /** 名人堂条目编码："值|角色|日期|种子局0/1"（单键一条，读写收口在此）。
         *  v3.26：尾加第 5 字段 = 契约 id——仅带契约的条目才写（无契约条目与旧版
         *  逐字一致），解码按字段数兼容。 */
        fun hofEncode(e: HofEntry): String =
            "${e.value}|${e.char}|${e.date}|${if (e.seeded) 1 else 0}" +
                (if (e.contract in CONTRACT_NAMES.indices) "|${e.contract}" else "")

        /** 名人堂条目解码：格式/范围任一不过返回 null（当作空榜，不崩）。 */
        fun hofDecode(s: String?): HofEntry? {
            if (s.isNullOrEmpty()) return null
            val f = s.split("|"); if (f.size != 4 && f.size != 5) return null
            val v = f[0].toIntOrNull() ?: return null
            val c = f[1].toIntOrNull() ?: return null
            if (v <= 0 || c !in CHAR_NAMES.indices) return null
            var contract = -1
            if (f.size == 5) {
                contract = f[4].toIntOrNull() ?: return null
                if (contract !in CONTRACT_NAMES.indices) return null
            }
            return HofEntry(v, c, f[2], f[3] == "1", contract)
        }

        /** 是否刷新榜单：无旧条、或新值严格大于旧值（同值不换——保留先达者的日期/角色）。 */
        fun hofBeats(newValue: Int, old: HofEntry?): Boolean =
            newValue > 0 && (old == null || newValue > old.value)

        // ---- v3.26：挑战契约（开局前自愿加码换奖励，与 v3.18 精英房抉择同为「先报价
        // 后开打」一脉，但作用域是整局；与 v3.6 血之契约（事件房内的整局减益）区分：
        // 本系统在开局漏斗处选定、效果全走现行结算漏斗，见下方各 contract*Mul 收口）----
        /** 无契约（缺省/每日/连战/再来一局）。 */
        const val CONTRACT_NONE = -1
        const val CT_BLOODTAX = 0    // 血税：怪生命 +15% ⇄ 结算残响 ×1.5
        const val CT_ASCETIC = 1     // 苦行：回复 −25% ⇄ 金币 +30%
        const val CT_CACOPHONY = 2   // 喧嚣：精英率 ×1.5 ⇄ 装备掉落率 ×1.5
        const val CT_TIGHTCAP = 3    // 紧箍：药水上限各 −1 ⇄ 经验 +30%
        const val CT_MARKET = 4      // 市侩：商店价 +25% ⇄ 金币 +50%
        const val CT_FRENZY = 5      // 狂徒：怪生命 +25% ⇄ 武器伤害 +10%
        const val CT_SWIFT_HUNT = 6 // v4.55 疾猎：怪移速 +10% ⇄ 技能冷却 −15%
        const val CT_BRITTLE = 7    // v4.55 脆甲：承伤 +12% ⇄ 暴击率 +8 个百分点
        val CONTRACT_NAMES = arrayOf("血税契约", "苦行契约", "喧嚣契约", "紧箍契约", "市侩契约", "狂徒契约",
            "疾猎契约", "脆甲契约")
        /** 负面条件文案（与效果收口逐项对应，UI 与结算页共用）。 */
        val CONTRACT_COST = arrayOf(
            "全程怪物生命 +15%",
            "药水与泉水的回复 −25%",
            "普通房精英出现率 ×1.5",
            "四种药水上限各 −1",
            "商店价格 +25%",
            "全程怪物生命 +25%",
            "全程怪物移速 +10%（与难度移速叠乘）",
            "怪物造成的伤害 +12%（护甲抵扣后结算）")
        /** 奖励文案（与效果收口逐项对应）。 */
        val CONTRACT_GAIN = arrayOf(
            "结算残响 ×1.5",
            "金币 +30%",
            "装备掉落率 ×1.5",
            "经验 +30%",
            "金币 +50%",
            "武器伤害 +10%",
            "技能冷却 −15%",
            "暴击率 +8 个百分点（无硬顶，超 100 必暴）")
        /** 风味文案（回声/团长世界观，契约选择框逐份展示）。 */
        val CONTRACT_FLAVOR = arrayOf(
            "回声说：血流得越欢，回响就越响。",
            "团长的旧规矩：药要省着喝，路要自己走。",
            "动静闹大些——裂隙喜欢热闹，你喜欢战利品。",
            "包里少装一瓶，心里多装一分本事。",
            "商人眯起眼：这一层，东西可不便宜——可你挣得也多。",
            "霍恩当年签过这一份。他说：疼，才记得回家的路。",
            "猎手不怕猎物跑得快，怕的是自己的手跟不上。",
            "甲越薄，眼睛越亮——回声如是说。")
        const val CONTRACT_HP_MUL_BLOOD = 1.15f
        const val CONTRACT_HP_MUL_FRENZY = 1.25f
        const val CONTRACT_HEAL_MUL = 0.75f
        const val CONTRACT_GOLD_MUL_ASCETIC = 1.3f
        const val CONTRACT_GOLD_MUL_MARKET = 1.5f
        const val CONTRACT_ELITE_MUL = 1.5f
        const val CONTRACT_DROP_MUL = 1.5f
        const val CONTRACT_CAP_CUT = 1
        const val CONTRACT_XP_MUL = 1.3f
        const val CONTRACT_SHOP_MUL = 1.25f
        const val CONTRACT_DMG_MUL = 1.10f
        const val CONTRACT_SHARDS_MUL = 1.5f
        const val CONTRACT_MON_SPEED_MUL = 1.10f   // v4.55 疾猎：怪移速乘区（speedMul 链）
        const val CONTRACT_SKILL_CD_MUL = 0.85f    // v4.55 疾猎：技能冷却乘区（startSkillCd 收口）
        const val CONTRACT_TAKEN_MUL = 1.12f       // v4.55 脆甲：承伤乘区（damagePlayer 护甲抵扣后）
        const val CONTRACT_CRIT_ADD = 8f           // v4.55 脆甲：暴击率加项（百分点，effCritChance）

        /** 残响的契约乘区（纯函数：shardsForRun 内收口、结算展示差额同源）——
         *  只有血税契约给残响加成，其余契约恒 1.0。 */
        fun contractShardsMul(id: Int): Float =
            if (id == CT_BLOODTAX) CONTRACT_SHARDS_MUL else 1f

        /** 每局供选的契约抽取：从全池洗牌取 3 份不重复。rng 由调用方注入
         *  （MainActivity 用独立 Random、JVM 自测用固定种子）——绝不碰生成流/战斗流，
         *  抽取发生在 newRun 之前、第一层生成之后果零影响（指纹口径见 ROADMAP）。 */
        fun contractOffers(rng: Random): List<Int> {
            val idx = CONTRACT_NAMES.indices.toMutableList()
            idx.shuffle(rng)
            return idx.take(3)
        }

        // ---- v4.67：因子系统（元气骑士借鉴批）——开局自选 0~3 个因子叠加，
        // 每因子一条负面（单项 ≤15%）+ 奖励点；统一奖励倍率 = 1 + 点数和/100，
        // 挂金币/XP/残响（含远征带回）三漏斗。评审团清单轮定案：点数按真实
        // 威胁重赋值（承伤/移速类真威胁点数高，精英率/怪血/钝锋等可规避项
        // 点数低），防「安逸三选白送高倍率」；最高 12+11+11=+34%。
        // 与契约并存叠乘（面板/结算分列披露）；每日/每周/连战禁用；
        // 种子局临场自选不入种子码（同契约口径）；入存档 parts[47] 掩码。
        const val FC_CRACKED = 0   // 裂甲：承伤 +10%
        const val FC_HEAVY = 1     // 重靴：玩家移速 -8%
        const val FC_BARREN = 2    // 贫瘠：回复 -15%
        const val FC_NOISY = 3     // 喧闹：精英率 x1.15
        const val FC_THICK = 4     // 厚皮：怪生命 +10%
        const val FC_SWIFT = 5     // 疾群：怪移速 +8%
        const val FC_DULL = 6      // 钝锋：武器伤害 -8%
        const val FC_LAG = 7       // 迟滞：技能冷却 +15%
        const val FC_PRICEY = 8    // 涨价：商店价 +15%
        val FACTOR_NAMES = arrayOf("裂甲", "重靴", "贫瘠", "喧闹", "厚皮",
            "疾群", "钝锋", "迟滞", "涨价")
        val FACTOR_COST = arrayOf(
            "怪物造成的伤害 +10%（护甲抵扣后结算）",
            "你的移动速度 -8%",
            "药水与泉水的回复 -15%",
            "普通房精英出现率 x1.15",
            "全程怪物生命 +10%",
            "全程怪物移速 +8%",
            "武器伤害 -8%（技能/持续伤害不受影响）",
            "技能冷却 +15%",
            "商店价格 +15%")
        /** 每因子奖励点（百分点）：倍率 = 1 + 所选点数和/100。 */
        val FACTOR_POINTS = intArrayOf(12, 11, 9, 7, 7, 11, 7, 8, 5)
        const val FACTOR_MAX_PICK = 3
        const val FACTOR_MASK_ALL = 0x1FF
        /** 掩码合法性（纯函数）：只许低 9 位且选数 ≤3。 */
        fun factorMaskValid(mask: Int): Boolean =
            mask >= 0 && mask and FACTOR_MASK_ALL.inv() == 0 &&
                Integer.bitCount(mask) <= FACTOR_MAX_PICK
        /** v4.68 前向兼容降级：未知位清掉、超选数从高位削到上限——新版存档回旧版
         *  或未来扩池后，读档不判损坏（模式不一致仍判损坏，保每日/每周公平）。 */
        fun factorMaskDowngrade(mask: Int): Int {
            var m = mask and FACTOR_MASK_ALL
            while (Integer.bitCount(m) > FACTOR_MAX_PICK) m = m and (m - 1)
            return m
        }
        /** 奖励点数和（纯函数，非法掩码按 0 计——结算展示同源）。 */
        fun factorPointsOf(mask: Int): Int =
            if (!factorMaskValid(mask)) 0
            else FACTOR_POINTS.indices.sumOf { if (mask and (1 shl it) != 0) FACTOR_POINTS[it] else 0 }
        /** 统一奖励倍率（纯函数）：无因子恒 1.0 逐值不变。 */
        fun factorRewardMulOf(mask: Int): Float = 1f + factorPointsOf(mask) / 100f
        /** v4.69：带点数快照的奖励倍率（points<0 按掩码回算，旧调用逐值不变）。 */
        fun factorRewardMulOf(mask: Int, points: Int): Float =
            if (points >= 0) 1f + points / 100f else factorRewardMulOf(mask)

        // ---- v2.2：打击停顿（hit stop）参数（秒，模拟层时间缩放为 0 的时长）----
        const val HIT_STOP_CRIT = 0.05f    // 暴击命中
        const val HIT_STOP_ELITE = 0.07f   // 击杀精英
        const val HIT_STOP_BOSS = 0.12f    // 击杀 Boss（上限口径内，<0.15s）
        const val HIT_STOP_KILL = 0.03f    // v4.36 评审团：普通击杀短顿帧（原仅精英/Boss）
        const val HIT_STOP_HEAVY = 0.04f   // v4.7：重击档命中（非暴击，单发 ≥ 目标 25% 血）
        const val HIT_STOP_CAP_MS = 120L   // v4.37 评审团：顿帧总长封顶（=Boss 档）
        const val ATTACK_BUFFER_S = 0.16f  // v4.37 评审团：攻击预输入 120→160ms，移动端点按容错

        /** v4.37 评审团：顿帧截止时刻纯函数——同帧多次登记取最长者（旧版后到
         *  短顿帧会把先到的长顿帧截短，如精英 0.07 后跟普通击杀 0.03 只剩 0.03），
         *  且总长封顶 HIT_STOP_CAP_MS 防群战连环冻结。 */
        fun hitStopDeadlineMsOf(nowMs: Long, curDeadlineMs: Long, seconds: Float): Long =
            minOf(nowMs + HIT_STOP_CAP_MS, maxOf(curDeadlineMs, nowMs + (seconds * 1000f).toLong()))

        // ---- v4.7：伤害构成来源（damageMonster 的 src 参数；-1 = 按 fromTalent 推导）----
        const val SRC_WEAPON = 0   // 武器直击（含投射物/近战/激光/雷电链/溅射等武器衍生）
        const val SRC_SKILL = 1    // 角色技能（影袭/陨星/炼金瓶引爆）
        const val SRC_TALENT = 2   // 天赋触发（连锁闪电/荆棘反甲等 fromTalent 衍生）
        const val SRC_PET = 3      // 宠物团子泡泡
        const val SRC_ALLY = 4     // 唤魂盟友
        const val SRC_OTHER = 5    // 持续伤害（毒/燃 tick，来源混合不硬拆）与地形
        val SRC_NAMES = arrayOf("武器", "技能", "天赋", "宠物", "盟友", "持续/地形")

        /** v4.7：玩家受伤震屏分级（纯函数）：按实际掉血占最大生命比例分四档；
         *  护盾全额吸收（dmg=0）给最小档。feelFxOn 关闭时调用方回退旧固定值。 */
        fun hurtShakeOf(dmg: Int, maxHp: Int): Float {
            if (maxHp <= 0) return 0.32f
            val frac = dmg.toFloat() / maxHp
            return when {
                frac < 0.05f -> 0.20f
                frac < 0.12f -> 0.32f
                frac < 0.25f -> 0.45f
                else -> 0.60f
            }
        }

        // ---- v4.7：角色皮肤染色（每角色 2 套，残响解锁；纯外观不改数值）----
        // 绘制时以 LightingColorFilter(mul, add) 叠在现行帧上（刺客/唤魂者/炼金术士的
        // 基础染色帧之上再叠一层，观感仍成立）；镜像怪走独立 mirror 帧、恒银青口径不跟随。
        const val SKIN_COST = 150
        // v4.72 收官：每角色新增第 3 套「华彩」染色（300 残响，纯外观零数值；
        // prefs 掩码 bit2 / sel=3，旧 prefs 零迁移；降级回旧版 sel 钳回原色、
        // 解锁位保留不丢，再升级自动恢复）。全收集 7 角色 × 3 套 = 21 套。
        const val SKIN_COST3 = 300
        const val SKIN_PER_CHAR = 3
        /** 第 skin 套（1 起）解锁价：前两套 150、第三套华彩 300。纯函数供 JVM 直测。 */
        fun skinCost(skin: Int): Int = if (skin >= 3) SKIN_COST3 else SKIN_COST
        val SKIN_NAMES = arrayOf(
            arrayOf("绯红骑士", "玄铁骑士", "煌金骑士"), arrayOf("翠影游侠", "霜语游侠", "逐星游侠"),
            arrayOf("星辉法师", "暮色法师", "虚空法师"), arrayOf("血影刺客", "苍白刺客", "冥鸦刺客"),
            arrayOf("幽冥唤魂者", "圣洁唤魂者", "磷火唤魂者"), arrayOf("熔金炼金术士", "深海炼金术士", "源质炼金术士"),
            arrayOf("铜锈机械师", "夜幕机械师", "熔核机械师"))
        // [角色][皮肤] = (mul, add) ARGB；mul 压色道、add 提色道（与 tintBmp 同语义）
        val SKIN_TINT = arrayOf(
            arrayOf(intArrayOf(0xFFFF9A8A.toInt(), 0xFF2A0800.toInt()), intArrayOf(0xFF8A93A6.toInt(), 0xFF0A0C14.toInt())),
            arrayOf(intArrayOf(0xFF9AE8A0.toInt(), 0xFF062A08.toInt()), intArrayOf(0xFFA8D8FF.toInt(), 0xFF0A1A2A.toInt())),
            arrayOf(intArrayOf(0xFFFFE29A.toInt(), 0xFF2A2000.toInt()), intArrayOf(0xFFB49AE8.toInt(), 0xFF14082A.toInt())),
            arrayOf(intArrayOf(0xFFFF8A9A.toInt(), 0xFF2A0008.toInt()), intArrayOf(0xFFE8E8F0.toInt(), 0xFF14141C.toInt())),
            arrayOf(intArrayOf(0xFF9AE8D8.toInt(), 0xFF002A20.toInt()), intArrayOf(0xFFFFF2C8.toInt(), 0xFF2A2408.toInt())),
            arrayOf(intArrayOf(0xFFFFC86E.toInt(), 0xFF2A1600.toInt()), intArrayOf(0xFF6EB8E8.toInt(), 0xFF00182A.toInt())),
            arrayOf(intArrayOf(0xFFD89A6E.toInt(), 0xFF2A1408.toInt()), intArrayOf(0xFF7A86C8.toInt(), 0xFF0A0E2A.toInt())))
        // v4.72：第三套华彩染色（与上表前两套同序追加，[角色] 第三项）——
        // 单独成表避免改动既有两套的下标语义，skinTintOf 统一取用。
        val SKIN_TINT3 = arrayOf(
            intArrayOf(0xFFFFD76E.toInt(), 0xFF2A1C00.toInt()),  // 煌金骑士
            intArrayOf(0xFF9AD8FF.toInt(), 0xFF0A142A.toInt()),  // 逐星游侠
            intArrayOf(0xFF8A6EE8.toInt(), 0xFF12002A.toInt()),  // 虚空法师
            intArrayOf(0xFF8A8AB8.toInt(), 0xFF0A0A18.toInt()),  // 冥鸦刺客
            intArrayOf(0xFF5EE8A8.toInt(), 0xFF002A14.toInt()),  // 磷火唤魂者
            intArrayOf(0xFFF2E8B0.toInt(), 0xFF1A2A0A.toInt()),  // 源质炼金术士
            intArrayOf(0xFFFFA06E.toInt(), 0xFF2A0E00.toInt()))  // 熔核机械师
        /** 皮肤染色 (mul, add)：skin 1/2 走 SKIN_TINT、3 走 SKIN_TINT3；非法返回 null。 */
        fun skinTintOf(ch: Int, skin: Int): IntArray? = when {
            ch !in SKIN_NAMES.indices -> null
            skin in 1..2 -> SKIN_TINT[ch][skin - 1]
            skin == 3 -> SKIN_TINT3[ch]
            else -> null
        }
        // v4.72：皮肤主色（脚下光环/技能光圈呼应，纯渲染不参与判定；下标 [角色][套-1]）
        val SKIN_ACCENT = arrayOf(
            intArrayOf(0xFFFF6E5E.toInt(), 0xFF8A93A6.toInt(), 0xFFFFC83C.toInt()),
            intArrayOf(0xFF5EE87A.toInt(), 0xFF6EB8FF.toInt(), 0xFF4FC8FF.toInt()),
            intArrayOf(0xFFFFD76E.toInt(), 0xFF9A6EE8.toInt(), 0xFF7A4FE0.toInt()),
            intArrayOf(0xFFFF4F6E.toInt(), 0xFFE8E8F0.toInt(), 0xFF6E6EA8.toInt()),
            intArrayOf(0xFF4FE8C8.toInt(), 0xFFFFE8A8.toInt(), 0xFF2FE89A.toInt()),
            intArrayOf(0xFFFFB84F.toInt(), 0xFF4FA8E8.toInt(), 0xFFE8D86E.toInt()),
            intArrayOf(0xFFD89A6E.toInt(), 0xFF6E7AC8.toInt(), 0xFFFF7A3C.toInt()))
        /** 当前皮肤主色 ARGB；原色/非法返回 0（不画光环）。纯函数供 JVM 直测。 */
        fun skinAccentOf(ch: Int, skin: Int): Int =
            if (ch in SKIN_ACCENT.indices && skin in 1..SKIN_PER_CHAR) SKIN_ACCENT[ch][skin - 1] else 0
        // ---- v2.2：怪物卡死检测（AI 卫生条）----
        const val STUCK_WINDOW = 2f        // 观察窗口（秒）
        const val STUCK_MIN_MOVE = 0.5f    // 窗口内位移小于此值（格）判卡死
        const val REPATH_TIME = 1.2f       // 卡死后径向型怪无视距离带直追绕障的时长
        // v1.13：地图主题按层分四段（只按层号现算，不入存档）：0 石砌 / 1 熔火 / 2 寒冰 / 3 虚空
        // v2.0：改为每 5 层一段、四段循环——1–20 层结果与旧 when 写法逐值一致，21 层起循环（21–25 石砌 / 26–30 熔火……）供无尽模式
        val THEME_NAMES = arrayOf("石砌地牢", "熔火深层", "寒冰裂隙", "虚空裂隙", "深渊回廊")
        const val THEME_ABYSS = 4   // v4.0：深渊回廊的主题号（远征模式全程恒此主题）
        // v3.24：第五段主题「深渊回廊」只覆盖深渊 Boss 层（15 的倍数且非 10 的倍数，
        // 与 bossTypeAt 的深渊判定同口径）；其余层公式逐值不变——一周目 1–14、16–20
        // 层主题归属零改动，无尽 45/75… 层同规则。主题只按层号现算、不入存档，且
        // 生成代码不读 themeOf（唯一调用点在 GameView 渲染层），故纯渲染零指纹影响。
        fun themeOf(floor: Int): Int =
            if (floor % 15 == 0 && floor % 10 != 0) THEME_ABYSS else ((floor - 1).coerceAtLeast(0) / 5) % 4
        // v1.13 支线任务（每局同时最多 1 条，进行中进度入存档 v7 尾段）
        const val QUEST_NONE = 0
        const val QUEST_VETERAN = 1   // 罗安：本层击杀 12 只怪 → 药水 ×2（满则折金币）
        const val QUEST_SMITH = 2     // 崔三娘：任意一层清掉精英房 → 下一次锻造免费
        const val QUEST_IMP = 3       // 咪噜：本层再开 2 个宝箱 → 当前祝福延长整局（无祝福则金币 60）
        // v3.27：岑望的两条委托——均为整局累计（下楼不清零，与罗安/咪噜的本层口径分开，
        // descend 的进度清零名单不含这两条）；新挂钩 onQuestEliteKill / onQuestEvent。
        const val QUEST_WATCHER_HUNT = 4   // 岑望·猎手：本局击杀精英怪 2 只 → 随机改装件 ×1
        const val QUEST_WATCHER_TIDE = 5   // 岑望·听潮：本局完成事件抉择 2 次 → 金币 120
        // v4.63：新 NPC 两条委托——均为整局累计（下楼不清零，同岑望口径）
        const val QUEST_HERBALIST = 6      // 白芷·采药：本局累计获得药草 7 株 → 大药水 ×1 + 药草返还 1
        const val QUEST_STORYTELLER = 7    // 陆九章·续章：本局清房 5 间 → 金币 80
        val QUEST_NAMES = arrayOf("", "罗安的委托", "崔三娘的委托", "咪噜的委托", "岑望的委托·猎手", "岑望的委托·听潮",
            "白芷的委托·采药", "陆九章的委托·续章")
        val QUEST_GOALS = intArrayOf(0, 12, 1, 2, 2, 2, 7, 5)
        // 补充（v1.13 并入）：走近触发统一半径——原宝箱 0.72 格实测北侧贴近不开箱，
        // 与 NPC/商人/咪噜的 0.85 一并放宽到 1.05 格（约与箱体相邻一格内必触发）
        const val INTERACT_RANGE = 1.05f
        const val MID_BOSS_FLOOR = 10   // v1.11：食人魔中途 Boss 层（原第 5 层顺移至此）
        // v1.14：Boss 按层缩放的锚点层——两个 Boss 在旧 10 层布局中的所在层。
        // v1.11 扩层后 Boss 随总层数顺移（食人魔 5→10、魔王 10→20），但血量/攻击原是固定值，
        // 相对强度被玩家成长稀释；缩放以锚点层为 1.0 基准、按现层与锚点的差补回（见 bossHpScale）。
        const val OGRE_ANCHOR_FLOOR = 5
        const val DEMON_ANCHOR_FLOOR = 10
        const val STATE_PLAYING = 0
        const val STATE_DEAD = 1
        const val STATE_VICTORY = 2

        // 瓦片
        const val T_WALL = 0
        const val T_FLOOR = 1
        const val T_DOOR = 2
        const val T_SPIKES = 3
        const val T_POISON = 4
        const val T_PILLAR = 5   // v1.7.6：石柱障碍（布局模板落版，实体/子弹/视线均按墙处理）
        const val T_FAKE_WALL = 6   // v2.6：伪装墙（密室入口，外观≈普通墙带细微裂纹，实体/子弹/视线按墙处理，攻击命中碎开变通道）
        // v4.68：主题地貌格——单一瓦片号，效果/渲染按 currentTheme() 分化（远征恒深渊）；
        // 瓦片存档为单数字字符，7 是最后一个安全号位段的起点，8/9 留给未来功能瓦片。
        const val T_TERRAIN = 7
        val TERRAIN_NAMES = arrayOf("碎石带", "熔岩", "冰面", "虚空裂隙", "幽光苔")
        val TERRAIN_DESC = arrayOf("双方移速-10%", "站上每0.7秒受4伤（翻滚免疫，怪同吃）",
            "双方移速+12%", "站上能量回复+5/秒（能量上限100，溢出不存）、怪移速-10%", "站上武器伤害+10%")
        const val TERRAIN_SLOW_MUL = 0.90f    // 碎石带（双方）/ 裂隙（仅怪）
        const val TERRAIN_ICE_MUL = 1.12f     // 冰面（双方）
        const val TERRAIN_LAVA_DMG = 4        // 熔岩 tick（与地刺同档、怪同吃）
        const val TERRAIN_RIFT_REGEN = 5f     // 裂隙能量回复/秒（清单轮由+8下调，防站桩无限蓝）
        const val TERRAIN_MOSS_DMG_MUL = 1.10f // 幽光苔武器伤害独立乘区（与契约/因子叠乘，暂停页披露）
        const val TERRAIN_PER_ROOM_MIN = 2
        const val TERRAIN_PER_ROOM_MAX = 3
        const val TERRAIN_PER_FLOOR_CAP = 9
        // v4.68：密室变体（hash(runSeed,floor)%4，零 genRnd 消耗）
        val SECRET_VARIANT_NAMES = arrayOf("宝藏密室", "药剂密室", "材料密室", "防具密室")
        const val SECRET_HINT_DIST = 2.5f     // 空响提示半径（每层一次，入存档 parts[48]）

        // 房间类型
        const val RT_START = 1
        const val RT_COMBAT = 2
        const val RT_ELITE = 3
        const val RT_TREASURE = 4
        const val RT_SHOP = 5
        const val RT_EXIT = 6
        const val RT_NPC = 7   // v1.8：NPC 房（铁匠 / 罗安）
        const val RT_EVENT = 8   // v3.0：事件房（祭坛 / 泉水 / 赌徒，房中央一件可交互物件）
        const val RT_CHALLENGE = 9   // v4.5：计时挑战房（踏入锁门刷两波，45 秒内清完按剩余时间分档发奖）

        // ---- v4.5：计时挑战房 + 冠军怪小队 ----
        const val CHALLENGE_CHANCE = 0.35f      // 第 3 层起非 Boss 层、配额有空位时出挑战房的概率
        const val CHALLENGE_TIME = 45f          // 倒计时总时长（秒，局内时间；暂停不计）
        const val CHALLENGE_STATE_IDLE = 0      // 未触发
        const val CHALLENGE_STATE_ACTIVE = 1    // 进行中（存档读回按失败结算，见 deserialize）
        const val CHALLENGE_STATE_DONE = 2      // 已结算（成功发奖 / 超时 / 读档失败，三者同终态）
        const val CHAMPION_CHANCE = 0.12f       // 第 4 层起普通战斗房整房改冠军小队的概率
        const val CHAMPION_AURA_SPEED_MUL = 1.20f   // 光环：同房随从移速 +20%（现算，不存状态）
        const val CHAMPION_AURA_ATK_MUL = 1.15f     // 光环：同房随从攻击 +15%（damagePlayer 入参侧乘区）

        /** 挑战房每波怪数（纯函数）：第 1 波 3 + 层/5（封顶 6），第 2 波 +1（封顶 7）。 */
        fun challengeWaveCount(floor: Int, wave: Int): Int =
            if (wave <= 1) min(6, 3 + floor / 5) else min(7, 4 + floor / 5)

        /** 挑战奖励档（纯函数）：剩余 ≥20 秒 = 2（武器箱+改装），≥10 秒 = 1（改装+金币），余下 = 0（金币）。 */
        fun challengeRewardTier(remainSec: Float): Int = when {
            remainSec >= 20f -> 2
            remainSec >= 10f -> 1
            else -> 0
        }

        // ---- v4.9：黑市商人「影商·无面」----
        // 第 4 层起、非 Boss 层，每层 25% 概率出现在一间普通战斗房（清房后可交互）。
        // 掷点走生成流且只在合格层掷——第 1–3 层/Boss 层/连战零消耗（指纹旁证）；
        // 命中时在房间配额里预留一间 would-be 战斗房，保证 25% 不被特殊房配额吃掉。
        const val BLACK_MARKET_CHANCE = 0.25f
        const val BLACK_MARKET_MIN_FLOOR = 4
        const val BLACK_PRICE_MUL = 1.8f    // 定价 = 商店同类原价 ×1.8（不吃市侩契约 shopPrice）
        const val BM_WEAPON = 0    // 传说武器（rollWeapon minRarity=4）
        const val BM_ARMOR = 1     // 史诗防具（rollArmor minRarity=3，可出传说）
        const val BM_MODS = 2      // 改装件 ×2（生成时定下两件）
        const val BM_ELIXIR = 3    // 大药剂 = 大药水 ELIX_BIG（商店药剂价锚）
        val BM_KIND_NAMES = arrayOf("传说武器", "史诗防具", "改装件×2", "大药水")

        /** 黑市实价（纯函数）：商店同类原价 ×1.8 取整。 */
        fun blackPriceOf(base: Int): Int = (base * BLACK_PRICE_MUL).roundToInt()

        // ---- v4.10：狙击怪（距离带游走 + 蓄力瞄准线 + 高速穿透弹）----
        const val SNIPER_BAND_MIN = 5f        // 游走距离带（格）：近了退、远了追、带内环绕
        const val SNIPER_BAND_MAX = 7f
        const val SNIPER_AIM_TIME = 1.2f      // 蓄力瞄准时长（秒，红线预警）
        const val SNIPER_AIM_TURN = 1.6f      // 瞄准线转速上限（弧度/秒，玩家横移可甩开）
        const val SNIPER_AIM_MIN_DIST = 3.5f  // 进蓄力的距离带：太近先拉开再架弩
        const val SNIPER_AIM_MAX_DIST = 9f
        const val SNIPER_SHOT_MUL = 1.6f      // 狙击弹伤害 = 本体攻击 ×1.6（同层接触伤锚点）
        const val SNIPER_SHOT_SPEED = 11f     // 弹速（格/秒，约为骨箭 5.5 的两倍）
        const val SNIPER_REPOS_TIME = 2f      // 射后换位冷却（秒，期间只走位不蓄力）
        const val SNIPER_FIRST_CD = 1.5f      // 生成后首次蓄力延迟（给玩家读名签的时间）
        // ---- v4.10：潜行怪（隐身接近 + 扑击显形）----
        const val STALKER_REVEAL_DIST = 2.5f  // 显形距离（格）：进入即现形
        const val STALKER_LUNGE_MIN = 1.1f    // 扑击触发距离带（格）
        const val STALKER_LUNGE_MAX = 2.2f
        const val STALKER_LUNGE_TIME = 0.22f  // 扑击突进时长（秒，移速 ×3.4 约冲 2 格）
        const val STALKER_LUNGE_SPEED_MUL = 3.4f
        const val STALKER_LUNGE_CD = 2.2f     // 扑击冷却（秒）
        const val STALKER_REVEAL_AFTER_LUNGE = 1.5f  // 扑击后显形时长（秒）
        const val STALKER_REVEAL_ON_HIT = 1f         // 受击显形时长（秒，damageMonster 挂钩）
        // ---- v4.10：移动激光机关（旋转扫射光束，房间中央发射器）----
        // 第 5 层起、非 Boss 层 20% 概率在一间预留的普通战斗房中央放发射器
        // （配额预留口径同黑市，见 tryGenerateFloor 掷点处注释）。连战走竞技场
        // 生成器不出。指纹基线随之更新，旁证见 v410test（1–3 层/连战不变）。
        const val LASER_CHANCE = 0.20f
        const val LASER_MIN_FLOOR = 5
        const val LASER_PERIOD = 6f           // 光束旋转周期（秒/圈，匀速）
        const val LASER_DMG = 4               // 每跳伤害（锚地刺 4 点/0.7 秒，激光 4 点/0.5 秒略密）
        const val LASER_TICK = 0.5f           // 触碰伤害节拍（秒）
        const val LASER_BEAM_HALF = 0.14f     // 光束半宽（格，判定 = 点到光束线段距离）

        // UI 事件（Game 置位，MainActivity 消费）
        const val EV_NONE = 0
        const val EV_WEAPON_CHEST = 1
        const val EV_WEAPON_DROP = 2
        const val EV_MERCHANT = 3
        const val EV_TALENT_DRAFT = 4
        // v1.8：NPC 事件（对话面板走同一 pendingEvent 通道）
        const val EV_NPC_SMITH = 5
        const val EV_NPC_VETERAN = 6
        const val EV_NPC_IMP = 7
        const val EV_ARMOR_DROP = 8   // v2.7：地面防具对比换装（空槽直穿不走事件）
        // v3.0：事件房物件（走 NPC 的 pendingEvent + NpcTalk 对话管线，不另起交互系统）
        const val EV_EVENT_ALTAR = 9
        const val EV_EVENT_SPRING = 10
        const val EV_EVENT_GAMBLER = 11
        // v3.6：事件房第二批（走同一 pendingEvent 管线，追加在现有事件之后）
        const val EV_EVENT_WELL = 12
        const val EV_EVENT_PACT = 13
        // v3.16：事件房第三批（同管线顺延）
        const val EV_EVENT_CURSE = 14
        // v3.18：精英房抉择（首次踏入精英房弹出；不走 NPC/事件房物件管线，
        // 由 visited 翻转记待抬格、checkTriggers 抬成独立 pending 态，见 eliteChoices）
        const val EV_ELITE_CHOICE = 15
        const val EV_NPC_WATCHER = 16   // v3.27：守望者岑望（NPC 房第三位，走同一 pendingEvent 管线）
        // v3.29：事件房第四批（同管线顺延；EV 编号 16 已被岑望占用，故自 17 起）
        const val EV_EVENT_REMNANT = 17
        const val EV_EVENT_FOUNDRY = 18
        const val EV_EVENT_SCRIBE = 19
        const val EV_BLACK_MARKET = 20   // v4.9：黑市商人「影商·无面」（走商人 pendingEvent 管线）
        // v4.14：事件房第五批（同管线顺延）
        const val EV_EVENT_RIFT = 21
        const val EV_EVENT_SACRIFICE = 22
        const val EV_EVENT_CURSED_CHEST = 23
        const val EV_NPC_HERBALIST = 24   // v4.63：药剂师白芷（NPC 房第四位，走同一 pendingEvent 管线）
        const val EV_NPC_STORYTELLER = 25 // v4.63：说书人陆九章（NPC 房第五位，同管线）
        const val EV_WORLD_CAMP = 26      // v4.79：大地图营地（休息/传送地标，走 NpcTalk 管线）
        const val EV_WORLD_CAVE = 27      // v4.79：大地图地窟入口（进地牢层，通关楼梯返回原野）
        const val EV_WORLD_EVENT = 28     // v4.82：大地图野外事件（商队/遗迹/兽潮）
        const val EV_WORLD_GATE = 29      // v4.82：大地图界门（一区↔二区霜烬荒原）

        // ---- v3.0：事件房 ----
        const val EVK_NONE = -1
        const val EVK_ALTAR = 0    // 祭坛：献祭当前生命 25% 换随机赐福
        const val EVK_SPRING = 1   // 泉水：畅饮回血 / 汲水得药水，二选一
        const val EVK_GAMBLER = 2  // 赌徒：50 金币一注，每遇 3 注
        // v3.6：新类型追加在枚举末尾（存档事件段类型校验范围随之放宽到 EVK_PACT）
        const val EVK_WELL = 3     // 许愿井：投币抽加权结果，每井 2 次
        const val EVK_PACT = 4     // 血之契约：本局生命上限 -8% 换天赋三选一
        // v3.16：新类型继续追加在枚举末尾（存档事件段类型校验范围随之放宽到 EVK_CURSE）
        const val EVK_CURSE = 5    // 诅咒祭坛：自愿接受本层诅咒（全怪更强）换双倍回报，下楼消散
        // v3.29：新类型继续追加在枚举末尾（存档事件段类型校验范围随之放宽到 EVK_SCRIBE）
        const val EVK_REMNANT = 6  // 守望者残影：聆听得看透本层 / 接受试炼先赏后战（唤守卫）
        const val EVK_FOUNDRY = 7  // 残火熔炉：药水×2 换开刃 +1 / 药剂×1 换随机改装件（资源转换）
        const val EVK_SCRIBE = 8   // 无名书记：局内改约（换约/撕毁/无约补签），与 v3.26 契约系统互动
        // v4.14：新类型继续追加在枚举末尾（存档事件段类型校验范围随之放宽到 EVK_CURSED_CHEST）
        const val EVK_RIFT = 9          // 时空裂隙：踏入传送本层另一房 + 改装件 / 稳住心神回血
        const val EVK_SACRIFICE = 10    // 献祭祭坛：献祭背包一件装备换残响（结算加发）或天赋 draft
        const val EVK_CURSED_CHEST = 11 // 诅咒宝箱：传说武器/史诗防具二选一 + 两名精英守卫锁门
        val EVENT_NAMES = arrayOf("祭坛", "泉水", "赌徒", "许愿井", "血之契约", "诅咒祭坛", "守望者残影", "残火熔炉", "无名书记", "时空裂隙", "献祭祭坛", "诅咒宝箱")
        val EVENT_GLYPH = arrayOf("祭", "泉", "赌", "井", "契", "咒", "望", "炉", "书", "裂", "献", "箱")
        // ---- v4.14：事件房第五批（时空裂隙 / 献祭祭坛 / 诅咒宝箱）----
        const val RIFT_HEAL_FRAC = 0.20f     // 裂隙·稳住心神：回复 20% 最大生命（吃苦行契约乘区，同泉水口径）
        val SACRIFICE_SHARDS = intArrayOf(4, 8, 16, 28, 45)  // 献祭换残响：按装备稀有度 0..4，结算时加发（bonusShards）
        const val EVENT_CHANCE = 0.45f        // 第 2 层起非 Boss 层出事件房的概率
        const val ALTAR_HP_FRAC = 0.25f       // 献祭支付 = 当前生命 ×25%（支付后至少剩 1 点，否则被拒）
        const val ALTAR_GOLD_BASE = 80        // 祭坛赐福②金币 = 80 + 10×层
        const val ALTAR_GOLD_PER_FLOOR = 10
        const val ALTAR_BLESS_MUL = 1.15f     // 祭坛赐福④本层祝福：伤害 ×1.15（独立乘区，下层失效）
        const val SPRING_HEAL_FRAC = 0.5f     // 泉水畅饮：回复 50% 最大生命
        const val GAMBLE_COST = 50            // 赌徒每注注金
        const val GAMBLE_WIN_PAY = 110        // 赌徒赢注返还（走 addGold 漏斗）
        const val GAMBLE_BETS = 3             // 赌徒每遇可押注数
        const val GAMBLE_WIN_CHANCE = 0.45f   // 赢注概率（另有 10% 大奖，余下为输）
        const val GAMBLE_JACKPOT_CHANCE = 0.10f
        // ---- v3.6：许愿井 / 血之契约 ----
        const val WELL_COST_BASE = 30         // 许愿井投币价 = 30 + 5×当前层
        const val WELL_COST_PER_FLOOR = 5
        const val WELL_COINS = 2              // 每口井可投币次数（投满井干）
        const val WELL_HEAL_FRAC = 0.30f      // 结果·治疗 = 回复 30% 最大生命
        const val WELL_HEAL_CHANCE = 0.35f    // 结果权重（战斗流）：治疗 35 / 药水 20 / 返金 20 / 无事 15 / 改装件 10
        const val WELL_POTION_CHANCE = 0.20f
        const val WELL_GOLD_CHANCE = 0.20f
        const val WELL_EMPTY_CHANCE = 0.15f   // 余下 0.10 即改装件（四档累计 0.90）
        const val PACT_HP_FRAC = 0.08f        // 血契代价：本局生命上限 -8%（整局有效，下楼不消）
        const val PACT_MIN_MAXHP = 12         // 血契护栏：签约后生命上限不得低于 12，否则拒绝
        // ---- v3.16：诅咒祭坛（本层量，下楼消散；难度乘区在 makeMonster 链尾与接受瞬间
        // 原地放大共用同一组 curseScaled* 函数，保证读档复现逐值一致、绝不二次放大） ----
        const val CURSE_HP_MUL = 1.25f        // 普通怪生命 ×1.25
        const val CURSE_ATK_MUL = 1.15f       // 普通怪攻击 ×1.15
        const val CURSE_BOSS_HP_MUL = 1.12f   // Boss 减半口径：生命 ×1.12
        const val CURSE_BOSS_ATK_MUL = 1.08f  // Boss 减半口径：攻击 ×1.08
        const val CURSE_GOLD_MUL = 2.0f       // 回报：本层金币 ×2（addGold 层乘区，与富饶 ×1.5 叠乘 = ×3）
        const val CURSE_XP_MUL = 1.3f         // 回报：本层经验 ×1.3（gainXp 层乘区）
        const val CURSE_RARITY_MUL = 1.25f    // 回报：rollRarity 稀有+权重 ×1.25（与试炼保底是两套机制、可叠加）
        // ---- v3.29：事件房第四批（守望者残影 / 残火熔炉 / 无名书记）----
        const val REMNANT_GOLD_BASE = 60      // 残影试炼馈赠金币 = 60 + 10×层（走 addGold 漏斗）
        const val REMNANT_GOLD_PER_FLOOR = 10
        const val FOUNDRY_POTION_COST = 2     // 熔炉·以药淬火：普通药水 ×2 → 开刃 +1
        const val SCRIBE_SWAP_COST = 80       // 书记·换约手续费（金币）
        const val SCRIBE_TEAR_COST = 150      // 书记·撕毁手续费（金币）

        // 怪物类型下标
        const val M_SLIME = 0
        const val M_GOBLIN = 1
        const val M_SKELETON = 2
        const val M_ORC = 3
        const val M_OGRE = 4
        const val M_DEMON = 5
        const val M_CHARGER = 6
        const val M_SHIELD = 7
        const val M_SUMMONER = 8
        const val M_BOMBER = 9
        // v2.4：治疗祭司追加在枚举末尾（下标 10）——存档怪物校验走 MON_NAMES.indices，自动放宽
        const val M_PRIEST = 10
        // v3.21：盗贼怪/镜像正式接线——名册六表扩到 13 种（下标 11/12 追加在表尾，
        // 旧下标逐值不动）；图鉴总数随 MON_NAMES.size 动态变 35、「博学者」口径同步
        // 集满 13 种（判定全走 size 动态计算，见 MainActivity.codexTotals/onMonsterSeen）；
        // 存档怪物校验走 MON_NAMES.indices 自动放宽，旧档（只有 0..10）天然合法。
        const val M_THIEF = 11
        const val M_MIRROR = 12
        // v3.24：深渊守望者（第 15 层中 Boss）追加表尾下标 13——旧下标逐值不动；
        // 图鉴总数随 MON_NAMES.size 动态变 36、「博学者」口径同步；存档怪物校验走
        // MON_NAMES.indices 自动放宽到 13，旧档天然合法（口径同 v3.21 两新怪先例）。
        const val M_ABYSS = 13
        // v4.10：狙击怪/潜行怪追加表尾下标 14/15——旧下标逐值不动；图鉴总数随
        // MON_NAMES.size 动态变 16 种（总条目 74→76）、「博学者」口径同步；存档
        // 怪物校验走 MON_NAMES.indices 自动放宽，旧档天然合法（同 v3.21 先例）。
        const val M_SNIPER = 14
        const val M_STALKER = 15

        val MON_NAMES = arrayOf("史莱姆", "哥布林", "骷髅兵", "兽人战士", "食人魔", "地牢魔王",
            "冲锋兽", "盾卫", "召唤师", "自爆怪", "治疗祭司", "盗贼", "镜像", "深渊守望者", "狙击怪", "潜行怪")
        val MON_GLYPH = arrayOf("史", "哥", "骷", "兽", "食", "王", "冲", "盾", "召", "爆", "祭", "盗", "镜", "渊", "狙", "潜")
        val MON_BASE = arrayOf(
            intArrayOf(8, 3, 0, 6, 4),
            intArrayOf(12, 4, 1, 9, 7),
            intArrayOf(16, 6, 1, 13, 9),
            intArrayOf(24, 8, 2, 20, 14),
            intArrayOf(55, 11, 3, 60, 60),
            intArrayOf(120, 15, 4, 300, 500),
            intArrayOf(18, 7, 1, 14, 8),
            intArrayOf(30, 6, 3, 18, 10),
            intArrayOf(16, 3, 0, 20, 12),
            intArrayOf(10, 5, 0, 10, 5),
            intArrayOf(18, 4, 0, 22, 13),   // v2.4 治疗祭司：HP 介于骷髅/召唤师与兽人之间，攻击弱（远程低频），经验偏高（优先击杀的价值）
            intArrayOf(14, 5, 0, 16, 10),   // v3.21 盗贼：快（移速 2.9 全怪最快）而脆，价值在偷金博弈不在掉落
            intArrayOf(22, 7, 1, 18, 12),   // v3.21 镜像：中坚数值，本体攻击是模仿招式（扇射/法阵）的伤害基数
            intArrayOf(110, 13, 3, 150, 220), // v3.24 深渊守望者：Boss 锚点数值（锚层 10、rate 0.40；15 层 HP 330/攻击 17，介于食人魔 f10 与魔王 f20 之间）
            intArrayOf(18, 9, 1, 22, 14),   // v4.10 狙击怪：血介于骷髅/兽人之间，攻击基数高（狙击弹 ×1.6），价值在逼走位
            intArrayOf(16, 8, 0, 20, 12)    // v4.10 潜行怪：脆而快，扑击+接触同吃本体攻击
        )
        val MON_COLORS = intArrayOf(
            0xFF58B368.toInt(), 0xFFC77B3B.toInt(), 0xFFD8D8E0.toInt(),
            0xFF7A9A3B.toInt(), 0xFF9B59C9.toInt(), 0xFFE03B3B.toInt(),
            0xFFE07B39.toInt(), 0xFF7FA8C9.toInt(), 0xFFB45EE0.toInt(), 0xFFC9D13B.toInt(),
            0xFF9FE8B0.toInt(), 0xFFE8B13B.toInt(), 0xFF7FE3FF.toInt(), 0xFF2EC4B6.toInt(),
            0xFFE0483B.toInt(), 0xFF8A6FE8.toInt()
        )
        val MON_SPEED = floatArrayOf(1.7f, 2.3f, 1.9f, 2.1f, 2.0f, 2.4f, 2.0f, 1.7f, 1.8f, 2.6f, 1.8f, 2.9f, 2.1f, 2.2f, 2.0f, 2.7f)
        val MON_RADIUS = floatArrayOf(0.34f, 0.34f, 0.34f, 0.38f, 0.52f, 0.58f, 0.36f, 0.40f, 0.34f, 0.30f, 0.34f, 0.32f, 0.34f, 0.55f, 0.34f, 0.32f)

        // ---- v3.19：盗贼怪（快、脆、贪——贴身偷金后逃窜，追杀夺回双倍）----
        const val THIEF_STEAL_BASE = 15        // 单次偷取额 = min(玩家金币, 15 + 3×层号)
        const val THIEF_STEAL_PER_FLOOR = 3
        const val THIEF_FLEE_TIME = 4f         // 偷完逃窜时长（秒）：逃满未被杀则赃款没收
        const val THIEF_FLEE_SPEED_MUL = 1.6f  // 逃窜移速倍率（本体 2.9 ×1.6 ≈ 4.6，与玩家基础移速同档，追得上但要追）
        const val THIEF_STEAL_CD = 8f          // 逃脱没收后的再偷冷却（秒）
        const val THIEF_RECOVER_MUL = 2        // 赃款在身时被击杀：赃款 ×2 奉还（走 addGold 漏斗）
        // ---- v3.19：镜像（按生成瞬间玩家武器类型锁定模仿型，中途换武器不跟随）----
        const val MIRROR_KIND_MELEE = 0        // 近战型（大剑/战矛）：突进挥砍
        const val MIRROR_KIND_RANGED = 1       // 远程型（弩/弓/回旋镖/月刃/爆裂等）：三发扇射
        const val MIRROR_KIND_MAGIC = 2        // 法术型（激光/冰/雷电法杖）：玩家脚下延迟法阵
        const val MIRROR_ATK_CD = 3.5f         // 模仿攻击间隔（秒）
        const val MIRROR_FIRST_CD = 2f         // 生成后首次模仿攻击延迟（给玩家读名签的时间，与疾影首闪同口径）
        const val MIRROR_BAND_MIN = 2.5f       // 游走距离带（格）：近了退、远了追、带内环绕
        const val MIRROR_BAND_MAX = 4f
        const val MIRROR_RANGED_MUL = 0.6f     // 扇射单发伤害 = 本体攻击 ×0.6（3 发扇形）
        const val MIRROR_CIRCLE_DELAY = 0.7f   // 法阵预警延迟（秒，红圈口径同陨星/旋风）
        const val MIRROR_CIRCLE_RADIUS = 1.3f  // 法阵爆发半径（格）
        const val MIRROR_CIRCLE_MUL = 1.1f     // 法阵伤害 = 本体攻击 ×1.1
        const val MIRROR_DASH_TIME = 0.18f     // 近战突进时长（移速 ×3.2 约冲 1.2 格）
        const val MIRROR_DASH_SPEED_MUL = 3.2f
        /** 武器类型 → 镜像模仿型（生成瞬间按玩家当前武器定死）：近战武器（大剑/战矛）→ 近战，
         *  法杖系（激光/冰/雷电）→ 法术，其余发弹武器 → 远程。 */
        fun mirrorKindOfWeapon(weaponType: Int): Int = when (weaponType) {
            WP_GREATSWORD, WP_SPEAR -> MIRROR_KIND_MELEE
            WP_LASER, WP_ICE, WP_THUNDER -> MIRROR_KIND_MAGIC
            else -> MIRROR_KIND_RANGED
        }

        // ---- v3.24：深渊守望者（第 15 层中 Boss：裂渊冲锋 + 深渊法阵；半血狂暴沿现行二阶段）----
        // 血量/攻击锚点：ABYSS_ANCHOR_FLOOR=10、rate 0.40（bossHpScale/bossAtkBonus 三分支）——
        // 15 层 HP = 110×(1+0.40×5) = 330、攻击 = 13 + (15−10)×0.8 取整 = 17，
        // 介于食人魔 f10（214/15）与魔王 f20（528/23）之间，曲线单调自洽。
        const val ABYSS_ANCHOR_FLOOR = 10
        const val ABYSS_HP_RATE = 0.44f
        const val ABYSS_CHARGE_CD = 5f          // 裂渊冲锋冷却（秒；狂暴后 ABYSS_CHARGE_CD_ENRAGED）
        const val ABYSS_CHARGE_CD_ENRAGED = 3.2f
        const val ABYSS_CHARGE_WARN = 0.7f      // 冲锋蓄力预警时长（秒，青色预警线口径同冲锋兽）
        const val ABYSS_CHARGE_TIME = 0.55f     // 冲锋持续上限（秒）
        const val ABYSS_CHARGE_SPEED = 10f      // 冲锋速度（格/秒）
        const val ABYSS_CHARGE_MUL = 1.4f       // 冲锋命中伤害 = 本体攻击 ×1.4
        const val ABYSS_CHARGE_MIN = 2f         // 触发冲锋的距离带（格）：太近不冲（走接触）、太远不冲
        const val ABYSS_CHARGE_MAX = 7f
        const val ABYSS_STUN_TIME = 0.9f        // 撞墙眩晕时长（秒；眩晕期受伤 +50%，同冲锋兽口径）
        const val ABYSS_CIRCLE_CD = 6.5f        // 深渊法阵冷却（秒；狂暴后 ABYSS_CIRCLE_CD_ENRAGED）
        const val ABYSS_CIRCLE_CD_ENRAGED = 4.5f
        const val ABYSS_CIRCLE_FIRST = 3.5f     // 生成后首次法阵延迟（秒）
        const val ABYSS_CIRCLE_COUNT = 3        // 单次法阵圈数（狂暴后 ABYSS_CIRCLE_COUNT_ENRAGED）
        const val ABYSS_CIRCLE_COUNT_ENRAGED = 4
        const val ABYSS_CIRCLE_DELAY = 1.0f     // 法阵预警时长（秒，青圈口径同陨星/镜像法阵）
        const val ABYSS_CIRCLE_RADIUS = 1.25f   // 法阵爆发半径（格）
        const val ABYSS_CIRCLE_RING = 1.7f      // 环绕圈距玩家距离（格）
        const val ABYSS_CIRCLE_MUL = 1.1f       // 法阵伤害 = 本体攻击 ×1.1（同镜像法阵口径）
        const val ABYSS_CIRCLE_RANGE = 9f       // 法阵触发距离上限（格）

        // ---- v3.21：智商强化（转火盟友 / 残血行为 / 包抄站位）----
        /** 可转火盟友的近战怪种：远程与 Boss 永远压玩家（火力/弹幕/招式都按玩家位置
         *  结算，转火会让预警失真）；冲锋兽冲锋是玩家锁定的直线预警、自爆怪引信爆炸
         *  本就无差别——两者也不转火。转火优先级：被盟友打过（allyAggroT 在场）或
         *  盟友比玩家近 1 格以上时才转，防贴身玩家被无视。 */
        val ALLY_TARGET_TYPES = intArrayOf(M_SLIME, M_GOBLIN, M_ORC, M_SHIELD, M_THIEF)
        const val ALLY_AGGRO_TIME = 3f         // 被盟友命中后的转火保持（秒）
        const val ALLY_DESTAB_HIT = 1f         // 转火怪贴身命中盟友一次：盟友存续 −1 秒（驱散——盟友无血条，代价记在存续上）
        const val ALLY_HIT_CD = 0.8f           // 单怪对盟友的驱散节拍（秒，复用 Monster.contactCd）
        // 残血行为（分怪种）：哥布林逃跑 / 召唤师与祭司呼救 / 骷髅拉开距离带
        const val FLEE_HP_FRAC = 0.3f          // 哥布林残血逃跑阈值（≤30% 最大生命）
        const val GOBLIN_FLEE_TIME = 2.5f      // 单次逃跑时长（秒）
        const val GOBLIN_FLEE_CD = 8f          // 逃跑冷却（秒；冷却内照常战斗，不连逃）
        const val SHOUT_HP_FRAC = 0.35f        // 呼救阈值（≤35% 最大生命，一生一次）
        const val HELP_BUFF_TIME = 4f          // 呼救给同房怪的加速时长（秒）
        const val HELP_SPEED_MUL = 1.25f       // 加速倍率（呼救与祭司加速术共用 helpBuffT 一条状态）
        const val SKELETON_LOW_HP_FRAC = 0.3f  // 骷髅残血阈值：距离带外扩（退带 3.6→5.2 / 进带 4.8→6.4）
        // 包抄站位：近战怪贴近时改奔向按 id 黄金角错开的包围槽位（半径 0.55 格，仍在接触
        // 距离内），不再全挤玩家正前方一点；距离 <0.75 格恢复直追保证摸得到人
        const val ENCIRCLE_RANGE = 2.2f        // 进入包抄站位的距离（格）
        const val ENCIRCLE_MIN_DIST = 0.75f    // 近于此距离恢复直追（格）
        const val ENCIRCLE_SLOT_R = 0.55f      // 包围槽位半径（格）
        const val ENCIRCLE_GOLDEN = 2.399963f  // 槽位角 = 怪 id × 黄金角（弧度），天然错开不重叠

        // ---- v3.21：第二招补强（审计后只有一招的四只：盾卫/祭司/自爆怪/冲锋兽）----
        // 盾卫·举盾冲锋：预警后沿锁定方向短冲，冲锋期间正面格挡照常（格挡在 damageMonster 按角度结算）
        const val SHIELD_CHARGE_MIN = 2.5f     // 触发距离带（格，须 LOS）
        const val SHIELD_CHARGE_MAX = 5.5f
        const val SHIELD_CHARGE_WARN = 0.5f    // 预警（秒，闪烁 + 「！」浮字，与冲锋兽同口径）
        const val SHIELD_CHARGE_SPEED = 7.5f   // 冲锋速度（格/秒，约冲 2.5 格即力竭）
        const val SHIELD_CHARGE_TIME = 0.55f   // 冲锋最长时长（秒）
        const val SHIELD_CHARGE_MUL = 1.2f     // 命中伤害 = 本体攻击 ×1.2
        const val SHIELD_CHARGE_CD = 5f        // 冷却（秒；出生初值 2 秒给读名签时间，同 dashCd 口径）
        // 祭司·加速术：给同房非 Boss 同伴上加速（与呼救共用 helpBuffT/同倍率，时长更短）
        const val PRIEST_HASTE_CD = 7f         // 加速术间隔（秒；出生初值 5 秒）
        const val PRIEST_HASTE_TIME = 3f       // 加速时长（秒）
        const val PRIEST_HASTE_RANGE = 7f      // 施法范围（格，与治疗同口径，须 LOS）
        // 自爆怪·残血冲刺：残血后移速 ×1.5 直扑玩家（引信规则不变）
        const val BOMBER_RUSH_HP_FRAC = 0.35f  // 冲刺阈值（≤35% 最大生命）
        const val BOMBER_RUSH_MUL = 1.5f       // 冲刺移速倍率
        // 冲锋兽·二段连冲：首冲以超时力竭结束（没撞墙、没命中）时概率立刻再蓄力一冲（预警更短）
        const val CHARGER_SECOND_CHANCE = 0.6f // 二段触发概率
        const val CHARGER_SECOND_WARN_MUL = 0.7f // 二段预警 = 常规预警 ×0.7

        // ---- v3.21：精英深层系数（与普通深层系数分档：精英在 ×2.2 本体乘区之外再吃一层浅斜率）----
        const val ELITE_DEEP_RATE = 0.02f      // 10 层后每深一层 +2%（15 层 ×1.10 / 20 层 ×1.20 / 30 层 ×1.40）
        /** 精英深层系数：只作用于非 Boss 精英怪的生命，makeMonster 按 effFloor 现算、不入存档。 */
        fun eliteDeepMulAt(fl: Int): Float = BalanceLogic.eliteDeepMul(fl)   // v4.44: 20层后斜率0.02->0.01, f<=20逐值不变

        // ---- v2.4：试炼分岔（普通层出口房第二扇门「试炼门」→ 下一层为试炼层）----
        const val TRIAL_STAT_MUL = 1.3f        // 试炼层怪物 HP/攻击独立乘区（在难度乘区之后再乘）
        const val TRIAL_ELITE_BONUS = 0.13f    // 试炼层普通房混精英概率固定增量（与难度倍率相加后封顶 diffEliteCap：噩梦 60% / 其余 45%）
        const val TRIAL_GOLD_BASE = 30         // 试炼层通关（离层）金币犒赏 = 30 + 10×层号（走 addGold 漏斗，另受难度/贪婪倍率）
        const val TRIAL_GOLD_PER_FLOOR = 10
        const val TRIAL_CHEST_MIN_RARITY = 2   // 试炼层宝箱房武器保底稀有（rarity≥2）
        // ---- v2.4：冲锋兽规格化（现存怪升级，非新增）----
        const val CHARGE_WARN_TIME = 0.6f      // 蓄力预警时长（旧 0.55）
        const val CHARGE_ALIGN_TOL = 0.65f     // 触发冲锋的同行/同列对齐容差（格）
        const val CHARGE_HIT_MUL = 1.6f        // 冲锋命中玩家的单次伤害倍率（× 本体攻击）
        // ---- v2.4：治疗祭司 ----
        const val PRIEST_HEAL_CD = 3.5f        // 治疗间隔（秒）
        const val PRIEST_FIRE_CD = 3.0f        // 弱远程弹间隔（秒，另加 0–0.5 随机）
        /** 治疗量公式：6 + 2×层号（7 层 20 / 15 层 36 / 20 层 46），不超过目标缺失血量。 */
        fun priestHealAmount(floor: Int): Int = 6 + floor * 2
        // ---- v2.4：Boss 狂暴（血量首次 ≤50% 一次性触发）----
        const val ENRAGE_FIRE_MUL = 0.7f       // 狂暴后扇形弹间隔 ×0.7
        const val ENRAGE_SPEED_MUL = 1.2f      // 狂暴后移速 ×1.2
        const val ENRAGE_SUMMONS = 2           // 狂暴一次性召唤小怪数

        // ---- v4.69：Boss 弹幕阶段化（元气骑士借鉴批；清单轮 4/4 选 A）----
        // 三阶段按血量百分比：>70% 一阶段（现行扇形逐值不变）/ 70~40% 二阶段
        // （扇形与环形交替，深渊新增环射）/ ≤40% 三阶段（扇→环→螺旋三循环，
        // 魔王扇形中央弹追踪，深渊环射加密）。简单档门槛 60/30 晚进阶、环形/
        // 螺旋发数 -2、螺旋更慢、追踪更钝，保持新手友好。半血狂暴（召唤/移速/
        // 射速/专属招）原样保留与阶段轴并存；阶段结算以血量推导为准，存档
        // 第 15 字段只作「预警已播+循环位」标记（清单轮 GLM 限定职责）。
        const val BOSS_PHASE2_PCT = 70         // 二阶段门槛（血量 ≤70%）
        const val BOSS_PHASE3_PCT = 40         // 三阶段门槛（血量 ≤40%）
        const val BOSS_PHASE2_PCT_EASY = 60    // 简单档门槛（晚进阶）
        const val BOSS_PHASE3_PCT_EASY = 30
        val BOSS_PHASE_NAMES = arrayOf("一阶段", "二阶段", "三阶段")
        const val BOSS_PHASE_SHIFT_TIME = 0.8f // 转换蓄势停顿（不移动不开火、玩家可打不无敌）
        const val BOSS_PHASE_CLEAR_R = 6f      // 转换清弹半径（格，只清敌弹给喘息）
        const val BOSS_RING_OGRE = 8           // 环形发数：食人魔
        const val BOSS_RING_DEMON = 10         // 环形发数：魔王
        const val BOSS_RING_ABYSS2 = 8         // 深渊环射二阶段发数
        const val BOSS_RING_ABYSS3 = 10        // 深渊环射三阶段发数
        const val BOSS_RING_SPEED = 3.6f       // 环形弹速（< 扇形 5.0，密度换可读）
        const val BOSS_SPIRAL_OGRE = 12        // 螺旋发数：食人魔
        const val BOSS_SPIRAL_DEMON = 16       // 螺旋发数：魔王
        const val BOSS_SPIRAL_GAP = 0.07f      // 螺旋出弹间隔（秒/发）
        const val BOSS_SPIRAL_GAP_EASY = 0.10f // 简单档螺旋更慢（清单轮 GLM/MiMo，复评 Kimi 再放宽）
        const val BOSS_SPIRAL_STEP = 0.45f     // 螺旋角步长（rad/发，清单轮 GLM 补定）
        const val BOSS_SPIRAL_STEP_EASY = 0.75f
        const val BOSS_SPIRAL_SPEED = 4.0f     // 螺旋弹速
        const val BOSS_BARRAGE_DMG_MUL = 0.8f  // 环形/螺旋单发伤 = 攻击 ×0.8（密度换单发）
        const val BOSS_HOMING_SPEED = 3.4f     // 魔王三阶段追踪弹弹速（扇形中央弹替换）
        const val BOSS_HOMING_TURN = 1.4f      // 追踪限速转向 rad/s（清单轮 MiMo 由 1.6 下调）
        const val BOSS_HOMING_TURN_EASY = 1.0f
        const val BOSS_HOMING_LIFE = 2.2f      // 追踪弹寿命（秒）
        const val BOSS_HOMING_LIFE_EASY = 1.8f
        const val BOSS_HOMING_DMG_MUL = 0.9f  // 追踪弹伤 = 攻击 ×0.9（复评修复轮：全伤唯一弹公平化）
        const val ABYSS_RING_CD2 = 5.0f        // 深渊环射间隔：二阶段
        const val ABYSS_RING_CD3 = 4.2f        // 深渊环射间隔：三阶段
        const val BOSS_FIRE_FLOOR = 0.9f       // 招式间隔地板（狂暴×难度乘区后取 max，清单轮 GLM）
        /** v4.69：阶段门槛（百分比，简单档晚进阶）；血条刻度与阶段推导共用。 */
        fun bossPhasePcts(diff: Int): IntArray =
            if (diff == DIFF_EASY) intArrayOf(BOSS_PHASE2_PCT_EASY, BOSS_PHASE3_PCT_EASY)
            else intArrayOf(BOSS_PHASE2_PCT, BOSS_PHASE3_PCT)
        /** v4.69：由血量推导阶段 0/1/2（纯函数；临界含等号：恰 70% 进二阶段）。 */
        fun bossPhaseOf(hp: Int, maxHp: Int, diff: Int): Int {
            if (maxHp <= 0 || hp <= 0) return 0
            val pcts = bossPhasePcts(diff)
            return when {
                hp * 100 <= maxHp * pcts[1] -> 2
                hp * 100 <= maxHp * pcts[0] -> 1
                else -> 0
            }
        }

        // ---- v3.17：Boss 二阶段专属招式（都挂 enraged 之后解锁，未狂暴绝不触发；
        // 二阶段不是数值变大，是多一招要学的动作——哈迪斯/空洞骑士口径）----
        // 食人魔·跳劈：锁定玩家当前格 → 预警 → 腾空 → 落地 AoE → 硬直
        const val LEAP_MIN_DIST = 3f           // 触发距离窗（格）：太近直接贴身打、太远跳不到
        const val LEAP_MAX_DIST = 8f
        const val LEAP_FIRST_DELAY = 2f        // 狂暴后首跳延迟（秒，给玩家读狂暴的时间）
        const val LEAP_CD = 6f                 // 跳劈冷却（秒）
        const val LEAP_WARN_TIME = 0.8f        // 落点红圈预警时长（秒）
        const val LEAP_AIR_TIME = 0.45f        // 腾空时长（秒；位置沿弧线真实插值，远程/近战都可命中）
        const val LEAP_STUN_TIME = 0.6f        // 落地硬直（秒：不移动不攻击、可被打）
        const val LEAP_RADIUS = 1.8f           // 落地伤害半径（格，与预警圈同值）
        const val LEAP_DMG_MUL = 1.5f          // 落地伤害 = 本体攻击 ×1.5（走 damagePlayer，死因「跳劈」）
        // 魔王·回声分身：狂暴召唤的弱化同模型分身
        const val ECHO_HP_FRAC = 0.25f         // 分身生命 = 本体上限 ×0.25
        const val ECHO_ATK_MUL = 0.6f          // 分身攻击 = 本体攻击 ×0.6
        const val ECHO_FAN_COUNT = 3           // 分身扇形弹发数（本体 5）
        const val ECHO_FAN_CD = 4.6f           // 分身扇形弹间隔（本体 BOSS_FAN_CD 3.2，更疏）
        const val ECHO_RESUMMON_CD = 12f       // 分身死亡后的再召冷却（秒，狂暴期间循环）

        // ---- v3.10：普通怪深层血量系数（前缓后陡，学哈迪斯梯度）----
        const val DEEP_HP_FLOOR = 10           // 10 层（含）以内系数恒 1.0——浅层数值逐值不变
        const val DEEP_HP_RATE = 0.062f   // v4.39 数值: 深层斜率上调 f20普通怪均血149->约156修一发秒(Boss不吃)         // v3.21：斜率 0.03→0.05 加陡（15 层 ×1.25 / 20 层 ×1.50 / 无尽 30 层 ×2.00；v3.10 时为 0.03：20 层 ×1.30 / 30 层 ×1.60）
        /** 深层系数：只作用于非 Boss 怪的生命（精英 ×2.2 等乘区本身不动），makeMonster 按 effFloor 现算，读档自动复现、不入存档。 */
        fun deepHpMulAt(fl: Int): Float = BalanceLogic.deepHpMul(fl)   // v4.44: 20层后斜率0.062->0.04收敛二次膨胀, f<=20逐值不变

        // ---- v3.10：招牌技补齐（审计后只有史莱姆/哥布林/兽人没招牌技、骷髅只有基础远程；
        // 冲锋/召唤/自爆/治疗/正面格挡/狂暴都已有，不重做）----
        const val SLIME_MINI_HP_FRAC = 0.25f   // 史莱姆分裂：小只生命 = 本体 25%
        const val SLIME_MINI_ATK_MUL = 0.5f    // 小只伤害减半；体型 0.7（与精英分裂同值，靠 sizeMul 判不再分裂）
        const val GOBLIN_DASH_MIN = 3f         // 哥布林疾跑触发距离带（格，须 LOS）
        const val GOBLIN_DASH_MAX = 6f
        const val GOBLIN_DASH_WARN = 0.3f      // 疾跑前摇（秒，方向锁定玩家当时位置、浮字「！」预警）
        const val GOBLIN_DASH_TIME = 0.9f      // 疾跑持续（秒）
        const val GOBLIN_DASH_MUL = 2.2f       // 疾跑移速倍率（走 chaseMove，不穿墙）
        const val GOBLIN_DASH_CD = 4f          // 疾跑冷却（秒）
        const val ORC_SPIN_RANGE = 1.6f        // 兽人旋风斩触发/命中半径（格）
        const val ORC_SPIN_WARN = 0.5f         // 旋风斩蓄力（秒，GameView 画地面红圈预警；蓄力中被击杀则不放）
        const val ORC_SPIN_MUL = 1.3f          // 旋风斩伤害 = 本体攻击 ×1.3
        const val ORC_SPIN_CD = 4f             // 旋风斩冷却（秒）
        const val SKELETON_BURST_EVERY = 3     // 骷髅每第 3 轮射击改连发
        const val SKELETON_BURST_COUNT = 3     // 连发支数
        const val SKELETON_BURST_GAP = 0.12f   // 连发间隔（秒）
        const val SKELETON_BURST_MUL = 0.7f    // 连发单支伤害倍率

        // ---- v3.10：掉落治理（定时消失 / 同点散布 / 背包分解）----
        const val DROP_LIFE_LOW = 90f          // 地面装备寿命：普通/优秀 90 秒
        const val DROP_LIFE_MID = 180f         // 稀有/史诗 180 秒
        const val DROP_LIFE_HIGH = 300f        // 传说 300 秒
        // v3.19：地面装备（武器+防具）总量上限——连战单竞技场里 Boss 每轮必掉装备、
        // 寿命又长（最高 300 秒），43 轮实测积压 60+ 件糊满战场（用户真机截图）。
        // 超限时在掉落收口处淘汰最旧的低品质件（见 enforceGroundGearCap）。
        const val GROUND_GEAR_CAP = 24
        const val DROP_BLINK_WINDOW = 15f      // 到期前 15 秒图标 alpha 脉冲闪烁
        /** 地面装备寿命（秒）按品质分档；消耗品不消失、不走这里。 */
        fun dropLifeForRarity(rarity: Int): Float = when {
            rarity >= 4 -> DROP_LIFE_HIGH
            rarity >= 2 -> DROP_LIFE_MID
            else -> DROP_LIFE_LOW
        }
        const val DECOMP_ARMOR_GOLD = 15       // 背包一键分解：每件低品质防具折 15 金币（走 addGold 漏斗）
        /** 同点散布的候选偏移（小螺旋：先环 1 后环 2），收口在 scatterGroundItem。 */
        val SCATTER_OFFSETS = listOf(
            1 to 0, 1 to 1, 0 to 1, -1 to 1, -1 to 0, -1 to -1, 0 to -1, 1 to -1,
            2 to 0, 2 to 1, 2 to 2, 1 to 2, 0 to 2, -1 to 2, -2 to 2, -2 to 1,
            -2 to 0, -2 to -1, -2 to -2, -1 to -2, 0 to -2, 1 to -2, 2 to -2, 2 to -1)

        // ---- v2.5：楼层变异（每层生成时由生成流掷点，约 30% 概率带一个；Boss 层与第 1 层不变异）----
        // 变异是「本层」状态：生成期定下、整层恒定（makeMonster / addGold / gainXp 漏斗与
        // 渲染层都读它），入存档 v12 尾段；与试炼层可叠加（乘区各自独立、连乘）。
        const val MUT_NONE = 0
        const val MUT_RICH = 1     // 富饶：本层金币入账 ×1.5（addGold 层级乘区）
        const val MUT_FURY = 2     // 狂怒：本层怪物攻击 ×1.15、经验 ×1.3（makeMonster 乘区）
        const val MUT_FOG = 3      // 迷雾：纯视觉——光照半径缩小约 35%，小地图旧地图出口提示失效
        const val MUT_CALM = 4     // 宁静：本层怪物数量约 −30%（生成时按房掷减），下楼回复 15% 最大生命
        val MUT_NAMES = arrayOf("", "富饶", "狂怒", "迷雾", "宁静")
        val MUT_BADGE = arrayOf("", "🌟富饶", "🔥狂怒", "🌫迷雾", "🍃宁静")
        /** 进层过场提示句（接在楼层文案之后播，HUD 层数旁另有常驻变异小标）。 */
        val MUT_INTRO = arrayOf("",
            "这一层弥漫着金光——富饶：所有金币入账 +50%。",
            "空气里有血腥气——狂怒：怪物攻击更凶，经验也更丰厚。",
            "雾气漫过脚踝——迷雾：视野收紧，旧地图也指不了路。",
            "这一层静得反常——宁静：怪物稀少，下楼时能喘口气回复生命。")
        const val MUT_CHANCE = 0.30f           // 非 Boss 层（≥2 层）带变异的概率，四种等权
        // v2.6：地图优化参数（密室 / 环路）
        const val SECRET_CHANCE = 0.65f        // 非首层非 Boss 层生成密室的概率（放不下则跳过，不挤主图）
        const val SECRET_MIN_RARITY = 2        // 密室武器箱品质下限（稀有）
        const val LOOP_BIAS_CHANCE = 0.55f     // 选房扩张时优先挑「能成环」格子的概率（见 tryGenerateFloor 第 1 步）
        const val LOOP_DOOR_CHANCE = 0.35f     // 每对相邻房间在共享墙上再开第二道门的概率（见第 4 步）
        const val MUT_RICH_GOLD_MUL = 1.5f
        const val MUT_FURY_ATK_MUL = 1.15f
        const val MUT_FURY_XP_MUL = 1.3f
        const val MUT_CALM_DROP_CHANCE = 0.30f // 宁静：按房掷减时每只怪被减掉的概率（期望 −30%）
        const val MUT_CALM_HEAL_FRAC = 0.15f   // 宁静：离开本层时回复的最大生命比例
        /** 迷雾的光照清晰半径（格）：常态参照 4.5 格 ×0.65 ≈ 2.9 格（缩小约 35%），向外渐暗至 FOG_FADE_TILES。 */
        const val FOG_CLEAR_TILES = 2.9f
        const val FOG_FADE_TILES = 5.2f

        // ---- v2.5：成就（定义在此供面板与判定共用；解锁状态/累计计数存 prefs 的 ach_* 键，归 MainActivity 管，不进游戏存档）----
        const val ACH_FIRST_RUN = 0    // 初入地牢：完成第 1 局
        const val ACH_FLOOR10 = 1      // 深入十层：任意一局到达第 10 层
        const val ACH_FLOOR20 = 2      // 直面魔王：任意一局到达第 20 层
        const val ACH_VICTORY = 3      // 霍恩回家：主线通关 1 次
        const val ACH_VETERAN = 4      // 老兵：主线累计通关 3 次
        const val ACH_ENDLESS30 = 5    // 无尽行者：无尽模式到达第 30 层
        const val ACH_ENDLESS50 = 6    // 深渊漫步：无尽模式到达第 50 层
        const val ACH_TRIAL1 = 7       // 试炼者：完成 1 层试炼层
        const val ACH_TRIAL5 = 8       // 试炼大师：累计完成 5 层试炼层
        const val ACH_DAILY3 = 9       // 每日三连：每日挑战连续通关 3 天
        const val ACH_KILLS1000 = 10   // 千人斩：累计击杀 1000
        const val ACH_RICH = 11        // 富甲一方：单局累计获得金币 ≥800
        const val ACH_FULLMOD = 12     // 全副武装：任意武器装满改装件（按该武器槽数）
        const val ACH_ALLCHAR = 13     // 四面手：用全部角色各完成 1 局（角色数随 CHAR 表扩，v3.5 起 5 个）
        const val ACH_GROWTH = 14      // 成长之路：局外成长任意一系满级，或六系总等级 ≥15
        const val ACH_IRONWALL = 15    // v2.7：铁壁——四个防具槽位全部穿戴（判定点在每次穿戴后，钩子在 MainActivity）
        const val ACH_RUSH3 = 16       // v2.9：连战者——Boss 连战单局击杀 3 只 Boss
        const val ACH_FATE_WHEEL = 17  // v3.0：命运之轮——累计完成事件房抉择 10 次（赌徒按注计）
        const val ACH_CODEX = 18       // v3.1：博学者——怪物图鉴集满（遭遇全部怪物，v3.21 起 13 种，判定走 MON_NAMES.size 动态口径）
        const val ACH_NG1 = 19         // v3.3：轮回者——NG+1 通关主线（判定点在通关结算，与 NG 解锁同点）
        const val ACH_NG3 = 20         // v3.3：不朽——NG+3 通关主线（同上）
        const val ACH_EVOLVE = 21      // v3.11：进化者——在铁匠处首次进化任意武器（判定点在 tryEvolve 成功钩子）
        const val ACH_CONTRACT = 22    // v3.26：契约者——签下任意一份挑战契约并完成该局（判定点在 recordRunEnd 的 freshRun 块）
        const val ACH_NPC_ALL = 23     // v3.27：四海故交——与四位 NPC 全部相遇（判定点在四个对话打开时，MainActivity 以 prefs npc_met_* 标记集齐判定）
        const val ACH_ABYSS_FIRST = 24   // v4.0：初入深渊——完成第一趟深渊远征（存入撤离或战死结算均算，判定点在 recordRunEnd 远征分支）
        const val ACH_ABYSS_DEEP = 25    // v4.0：深潜者——深渊远征单趟到达第 30 层（里程碑档 50 残响，同判定点）
        const val ACH_NPC_ALL6 = 26     // v4.63：故人满座——与六位 NPC 全部相遇（旧「四海故交」保留不回收，新成就另立）
        const val ACH_GACHA10 = 27      // v4.71：扭蛋狂热——单局扭蛋累计 10 抽（结算点判定，走 gachaPulls 整局计数）
        const val ACH_MERC_CROSS = 28   // v4.71：佣兵同袍——携存活雇佣兵跨入下一层并完成该局（mercCrossed 标记+结算判定）
        const val ACH_FACTOR3 = 29      // v4.71：因子驾驭者——带满 3 个因子到达第 10 层或通关（结算点判定）
        // v4.72 收官冻结：成就表封顶 30 个（id 0..29）。achMask/ach_reward_mask
        // 均为 Int 位掩码，id 30 是符号位（1 shl 30 尚正、1 shl 31 变负），再加
        // 成就必须先把掩码升 Long 并迁移 prefs 类型——收官版不做，护栏断言在
        // 自测（ACH_NAMES.size <= ACH_ID_MAX + 1）。新里程碑只做纯展示文案。
        const val ACH_ID_MAX = 29
        val ACH_NAMES = arrayOf("初入地牢", "深入十层", "直面魔王", "霍恩回家", "老兵",
            "无尽行者", "深渊漫步", "试炼者", "试炼大师", "每日三连",
            "千人斩", "富甲一方", "全副武装", "四面手", "成长之路", "铁壁", "连战者", "命运之轮", "博学者",
            "轮回者", "不朽", "进化者", "契约者", "四海故交", "初入深渊", "深潜者", "故人满座",
            "扭蛋狂热", "佣兵同袍", "因子驾驭者")
        val ACH_DESC = arrayOf("完成第 1 局", "任意一局到达第 10 层", "任意一局到达第 20 层",
            "主线通关 1 次", "主线累计通关 3 次", "无尽模式到达第 30 层", "无尽模式到达第 50 层",
            "完成 1 层试炼层", "累计完成 5 层试炼层", "每日挑战连续通关 3 天",
            "累计击杀 1000 只怪物", "单局累计获得金币 ≥800", "任意武器装满改装件",
            "用全部角色各完成 1 局", "局外成长任意一系满级，或六系总等级 ≥15",
            "四个防具槽位全部穿戴", "Boss 连战单局击杀 3 只 Boss",
            "累计使用事件房 10 次（祭坛献祭 / 泉水取用各 1 次，赌徒每注 1 次）",
            "怪物图鉴集满（遭遇全部 16 种怪物）",
            "在 NG+1 通关主线", "在 NG+3 通关主线", "在铁匠处进化任意一把武器（改装装满后 400 金币）",
            "签下一份挑战契约并完成该局（主线/无尽开局可选）",
            "与铁匠崔三娘、前辈罗安、小妖精咪噜、守望者岑望四位故人全部相遇",
            "完成第一趟深渊远征（存入撤离或战死带回）",
            "深渊远征单趟到达第 30 层",
            "与铁匠崔三娘、前辈罗安、小妖精咪噜、守望者岑望、药剂师白芷、说书人陆九章六位故人全部相遇",
            "单局在神秘商人处扭蛋累计 10 抽（v4.71 起计，结算时判定）",
            "雇佣一名雇佣兵，带他活着跨入下一层并完成该局（v4.71 起计，跨层后阵亡仍计）",
            "开局带满 3 个因子，到达第 10 层或通关（v4.71 起计，结算时判定）")

        // ---- v3.11：武器进化（吸血鬼幸存者式合成进化——满改装武器在铁匠处质变）----
        // 条件：当前手持武器改装槽装满（普通 1 槽 / 传说 2 槽）且未进化；费用 EVO_PRICE 金币，
        // 委托 forgeFree 不适用于进化（与洗点同口径：进化是质变服务、不是锻造，见 tryEvolve）。
        // 通用增益走结算漏斗独立乘区：伤害 ×EVO_DMG_MUL（weaponHitDamage）、
        // 攻速按「攻击间隔 ×EVO_INTERVAL_MUL」落地（effRateMul 里取倒数，与疾射机簧 ÷0.85 同口径）。
        // 专属效果按武器类型挂在现行发射/命中路径（见 fireProjectiles / damageMonster / staffChain / explodeAt）。
        const val EVO_PRICE = 450   // v4.38 数值: 进化400->450(+12.5%)后期金币出口
        const val EVO_DMG_MUL = 1.25f
        const val EVO_INTERVAL_MUL = 0.92f
        /** 专属进化效果简述（下标同 WP_NAMES；Weapon.describe 与图鉴武器页共用）。 */
        val EVO_DESC = arrayOf(
            "连发两弹（第二弹 70% 伤害）", "弹丸 +2", "双箭齐发", "双镖齐飞",
            "光束跳伤频率 +30%", "命中 25% 冻结 0.8 秒", "剧毒可叠 2 层", "挥砍发出剑气",
            "突刺命中前冲", "双轮环绕", "爆炸半径 +50%", "电弧连锁 +1 段",
            "满蓄力并列三发（侧弹 60%）", "双刺齐发（第二刺 70% 伤害）")
        /** v4.4：B 形态「狂怒」专属效果简述（下标同 WP_NAMES；与 A 形态对照设计——
         *  A 多发/扩散/控制，B 集中/单发/爆发；通用增益两形态相同，B 的同等条件 DPS
         *  均 ≤ A 的 110%，逐把对照见 ROADMAP v4.4 落地说明）。 */
        val EVO_B_DESC = arrayOf(
            "集中射击：单发伤害 +55%、穿透 +1", "束流喷射：扇面收窄、每丸伤害 +30%",
            "巨箭：单箭伤害 +80%、弹速 +30%", "巨镖：单镖伤害 +70%、飞行更久",
            "重光束：每跳伤害 +40%", "极寒：减速更久，对减速中的敌人伤害 +30%",
            "猛毒：单层毒伤 +90%、毒效延长", "旋风斩：挥砍弧宽 +60%、伤害 +35%（无剑气）",
            "横扫：突刺弧宽 +80%、伤害 +10%（不前冲）", "巨轮：单轮伤害 +80%",
            "聚爆：主目标伤害 +10%、溅射伤害升至 95%", "集束雷：连锁 2 段但衰减更缓（65% / 30%）",
            "贯通炮：满蓄单发伤害 +90%，任意蓄力都穿透全场", "猎杀刺：单刺伤害 +55%、弹速 +25%")
        // ---- v4.84：二段进化「升华分支」（一阶二选一已在 v4.4 落地，本版补二段成长）----
        // 门槛：已进化（觉醒/狂怒任一）+ 本件强化 ≥EVO2_ENHANCE_REQ，费用 EVO2_PRICE，
        // 二选一不可逆、跟武器本体走（编码第 13 字段，旧编码缺省 0 零迁移）。
        // 专精：该武器伤害 ×1.10（weaponHitDamage 漏斗，只认该件；手持时经漏斗流入
        // 技能/宠物/炮台/盟友等以 weaponHitDamage 为基准的结算，单项 +10% 披露）。
        // 共鸣：手持时攻速 ×1.06 + 暴击 +4pt（effRateMul/effCritChance 漏斗）。
        // 两支均不掷随机、不耗生成流/战斗流；作副武器时不生效（副被动口径不变），
        // 快切到手即生效。委托 forgeFree 不适用（与进化同口径）。
        const val EVO2_PRICE = 600
        const val EVO2_ENHANCE_REQ = 3
        const val EVO2_DMG_MUL = 1.10f
        const val EVO2_RATE_MUL = 1.06f
        const val EVO2_CRIT_ADD = 4
        val EVO2_NAMES = arrayOf("", "专精", "共鸣")
        /** 升华分支文案（数值与结算常量同源，describe/铁匠/图鉴共用）。 */
        fun evo2Desc(branch: Int): String = when (branch) {
            1 -> "该武器伤害 +${((EVO2_DMG_MUL - 1f) * 100).roundToInt()}%（手持时经伤害漏斗流入技能/宠物等）"
            2 -> "手持时攻速 +${((EVO2_RATE_MUL - 1f) * 100).roundToInt()}%、暴击 +${EVO2_CRIT_ADD} 个百分点"
            else -> ""
        }
        // ---- v3.14：武器词条（暗黑式随机词缀——同一把武器掉出不同的味）----
        // 每把武器至多一条，跟武器本体走（编码第 10 字段，只存 id；数值按品质分档现算，
        // 品质不变故现算与存值等价）。分档系数 WAFF_TIER_MUL（下标 = rarity）：
        // 优秀 ×0.7 / 稀有 ×1.0 / 史诗 ×1.3 / 传说 ×1.6（普通无词条、占位 1.0 永不生效）。
        // 生成收口在 rollWeapon（普通无 / 优秀 50% / 稀有+ 必带一条，八条等权、沉重正常入池）；
        // 铁匠 REFORGE_PRICE 金币洗练重掷（必出一条、可与原相同；forgeFree 不适用，见 tryReforgeAffix）。
        // 效果照改装件的路子接：武器属独立乘区/加项（effAffix* 助手群），与改装、进化并列不互斥。
        const val WAFF_SHARP = 0    // 锋利：伤害 +8%（weaponHitDamage 武器属乘区）
        const val WAFF_SWIFT = 1    // 疾风：攻速 +8%（effRateMul 武器属乘区）
        const val WAFF_EAGLE = 2    // 鹰眼：暴击 +5pt（effCritChance 武器属加项）
        const val WAFF_HEAVY = 3    // 沉重：伤害 +16% / 攻速 −8%（双面，两头都接）
        const val WAFF_LEECH = 4    // 汲血：吸血 +1.2%（走 leechPool 同路，与吸血核心相加）
        const val WAFF_LIGHT = 5    // 轻盈：移速 +4%（playerSpeed 武器属乘区）
        const val WAFF_SLAYER = 6   // 屠戮：对精英/Boss 直击伤害 +12%（damageMonster 内按目标结算）
        const val WAFF_ECHO = 7     // 回响：击杀 10% 概率返还技能冷却 2 秒（killMonster 内结算，走战斗流）
        val WAFF_NAMES = arrayOf("锋利", "疾风", "鹰眼", "沉重", "汲血", "轻盈", "屠戮", "回响")
        /** 词条数值分档系数（下标 = 武器品质 rarity；0 = 普通占位，普通武器恒无词条）。 */
        val WAFF_TIER_MUL = floatArrayOf(1f, 0.7f, 1f, 1.3f, 1.6f)
        const val WAFF_SHARP_DMG = 0.08f
        const val WAFF_SWIFT_RATE = 0.08f
        const val WAFF_EAGLE_CRIT = 5f
        const val WAFF_HEAVY_DMG = 0.16f
        const val WAFF_HEAVY_RATE = 0.08f
        const val WAFF_LEECH_RATE = 0.012f
        const val WAFF_LIGHT_SPEED = 0.04f
        const val WAFF_SLAYER_DMG = 0.12f
        const val WAFF_ECHO_CHANCE = 0.10f
        const val WAFF_ECHO_REFUND = 2f
        const val WAFF_FINE_CHANCE = 0.5f   // 优秀品质带词条的概率
        const val REFORGE_PRICE = 120       // 铁匠洗练词条价格
        const val ARMOR_REFORGE_PRICE = 100 // v4.2：铁匠洗练防具价格

        const val ACH_RICH_GOLD = 800          // 富甲一方的单局累计金币门槛（走 goldEarned 计数）

        // ---- v3.20：成就残响奖励（解锁即发，发放收口在 MainActivity.achUnlock；回溯
        // 补发只认 prefs 的 ach_reward_mask 位掩码防重复，与残响结算 run_id 防重同口径）----
        const val ACH_REWARD_NORMAL = 15       // 普通成就
        const val ACH_REWARD_MILESTONE = 50    // 里程碑成就（通关/深渊/千人斩/集图鉴/不朽等）
        val ACH_REWARD_MILESTONES = setOf(ACH_FLOOR20, ACH_VICTORY, ACH_VETERAN,
            ACH_ENDLESS50, ACH_KILLS1000, ACH_CODEX, ACH_NG3, ACH_ABYSS_DEEP)
        fun achReward(id: Int): Int =
            if (id in ACH_REWARD_MILESTONES) ACH_REWARD_MILESTONE else ACH_REWARD_NORMAL

        // ---- v4.71：成就称号墙（称号纯展示零数值——评审团清单轮共识：带数值会
        // 变成必刷增益、与成就残响奖励双重发放；解锁现读成就状态，不另存不发奖，
        // 完全不碰 ach_reward_mask。佩戴 id 存 prefs title_worn，非法/未解锁降级无称号）----
        const val TITLE_TIER_NAMES = "铜,银,金,传说"
        val TITLE_TIER_LABEL = arrayOf("铜", "银", "金", "传说")
        /** 称号表：名称 / 档位(0铜1银2金3传说) / 绑定成就 id（-1 = 总量称号）/ 总量门槛。 */
        val TITLE_NAMES = arrayOf("新晋冒险者", "磨砺者", "勤行者", "试炼学徒",
            "逐层勇者", "屠戮者", "聚金客", "守御者",
            "讨伐者", "试炼宗师", "武装大师", "深渊探者",
            "不朽之身", "深渊行者", "小有成就", "功勋卓著", "全能传奇")
        val TITLE_TIER = intArrayOf(0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 0, 2, 3)
        val TITLE_ACH = intArrayOf(ACH_FIRST_RUN, ACH_GROWTH, ACH_DAILY3, ACH_TRIAL1,
            ACH_FLOOR10, ACH_KILLS1000, ACH_RICH, ACH_IRONWALL,
            ACH_FLOOR20, ACH_TRIAL5, ACH_FULLMOD, ACH_ABYSS_DEEP,
            ACH_NG3, ACH_ENDLESS50, -1, -1, -1)
        val TITLE_NEED_COUNT = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 10, 20, 30)
        /** 成就分类（下标 = 成就 id）：0 征程 / 1 战斗 / 2 收集 / 3 挑战。 */
        val ACH_CAT_NAMES = arrayOf("征程", "战斗", "收集", "挑战")
        val ACH_CAT = intArrayOf(
            0, 0, 0, 0, 0, 3, 3, 3, 3, 3,   // 0-9
            1, 2, 2, 2, 2, 1, 1, 3, 2, 3,   // 10-19
            3, 2, 3, 2, 0, 0, 2, 2, 1, 3)   // 20-29
        /** 称号是否解锁：achMask = 已解锁成就位掩码（bit i = 成就 i），achCount = 已解锁总数。纯函数供 JVM 直测。 */
        fun titleUnlocked(titleId: Int, achMask: Int, achCount: Int): Boolean {
            if (titleId !in TITLE_NAMES.indices) return false
            val ach = TITLE_ACH[titleId]
            return if (ach >= 0) achMask and (1 shl ach) != 0
            else achCount >= TITLE_NEED_COUNT[titleId]
        }
        /** 佩戴校验：非法 id / 未解锁一律降级为 -1（无称号），不判存档损坏。 */
        fun wornTitleValid(worn: Int, achMask: Int, achCount: Int): Int =
            if (titleUnlocked(worn, achMask, achCount)) worn else -1
        /** 称号来源文案（墙面展示）：绑定成就名或总量门槛。 */
        fun titleSourceText(titleId: Int): String {
            if (titleId !in TITLE_NAMES.indices) return ""
            val ach = TITLE_ACH[titleId]
            return if (ach >= 0) "成就「${ACH_NAMES[ach]}」"
            else "累计解锁 ${TITLE_NEED_COUNT[titleId]} 个成就"
        }

        // ---- v3.20：伤害飘字分档（纯表现分档，绝不参与伤害结算）----
        // 按单次实际伤害占目标最大生命的比例分：<25% 普通 / ≥25% 重击 / 暴击单列一档。
        // GameView 按 tier 定字号，damageMonster 按 tier 分 hit/hitheavy/crit 三档音效。
        const val DMG_TIER_NORMAL = 0
        const val DMG_TIER_HEAVY = 1
        const val DMG_TIER_CRIT = 2
        fun dmgTierOf(dmg: Int, maxHp: Int, crit: Boolean): Int =
            if (crit) DMG_TIER_CRIT
            else if (maxHp > 0 && dmg * 4 >= maxHp) DMG_TIER_HEAVY
            else DMG_TIER_NORMAL

        /** v4.81：伤害飘字文案（纯函数）：致命一击加 ☠ 前缀与普通/暴击区分，
         *  扫一眼知道这发收了头；非致命与旧版逐字一致。 */
        fun damageFloaterText(dmg: Int, crit: Boolean, killed: Boolean): String = when {
            crit && killed -> "暴击☠$dmg"
            crit -> "暴击 $dmg"
            killed -> "☠$dmg"
            else -> dmg.toString()
        }

        // ---- v4.28：打击感反馈层 + 像素密度统一（纯表现，绝不参与结算/RNG）----
        // 审计结论：顿帧/震屏/闪白/击退/飘字分档/Fx 命中帧本就有，但闪白仅
        // 0.09s 圆罩、飘字匀速上飘无弹跳、击杀无爆散方向感、金币无飞入、
        // 受击只有方向红弧无全屏红闪、技能无释放光圈——静态截图里全不可见。
        const val HIT_FLASH_TIME = 0.14f        // 普通命中闪白（旧 0.09）
        const val HIT_FLASH_CRIT = 0.20f        // 暴击/重击闪白更久
        const val HURT_FLASH_TIME = 0.22f  // v4.32 红闪收敛       // 玩家受击全屏红闪时长
        const val SKILL_CAST_TIME = 0.45f       // 技能释放光圈（前摇蓄势+后摇扩散）
        const val BOSS_PHASE_TIME = 0.9f        // Boss 半血/狂暴阶段脉冲环
        const val COIN_FLY_TIME = 0.55f         // 金币飞向 HUD 单枚时长

        /** 飘字弹跳缩放：出生瞬间放大（暴击 1.55/重击 1.35/普通 1.18），
         *  前 22% 寿命内回落到 1.0，之后恒定。ageFrac=已活比例 0..1。 */
        fun floaterPopScale(ageFrac: Float, tier: Int, big: Boolean): Float {
            val peak = when {
                tier == DMG_TIER_CRIT -> 1.55f
                tier == DMG_TIER_HEAVY -> 1.35f
                big -> 1.22f
                else -> 1.15f
            }
            val k = (ageFrac / 0.22f).coerceIn(0f, 1f)
            // easeOutBack 近似：先冲过头再回落，k=0→peak，k=1→1
            return 1f + (peak - 1f) * (1f - k) * (1f - k)
        }

        /** 受击红闪 alpha（0..255）：起手最强、线性衰减；无红闪时 0。
         *  上限 110（约 43%），不遮挡战斗信息，闪烁频率受 HURT_INVULN 节流。 */
        fun hurtFlashAlpha(hurtFlashT: Float, reduceFlash: Boolean = false): Int =
            if (hurtFlashT <= 0f) 0
            else (A11yLogic.flashAlphaCap(reduceFlash) *
                (hurtFlashT / HURT_FLASH_TIME).coerceIn(0f, 1f)).toInt()  // v4.32 上限72；v4.47 减少闪烁26

        /** 像素密度统一①：tile 吸附到 16 的整数倍——地面/墙 16px 源图
         *  以整数倍放大，每源像素等宽，消除任意浮点缩放的大小像素混杂。
         *  raw 约 width/10.4，吸附后可见格数仍在 9–12 规格内。 */
        fun pixelSnapTile(rawTile: Float): Float {
            if (rawTile <= 0f) return 64f
            val snapped = (rawTile / 16f).roundToInt() * 16f
            return snapped.coerceAtLeast(48f)
        }

        /** 像素密度统一②：精灵绘制宽度取理性倍率——普通怪 = 帧宽/16 格
         *  （与地面同粒度），Boss ×0.75（32px 帧→1.5 格），精英 ×1.25，
         *  主角在 GameView 取 1.25 格（5/4，图案每 4 源像素重复一次）。 */
        fun spriteDrawW(tile: Float, frameW: Int, isBoss: Boolean,
                        elite: Boolean, sizeMul: Float): Float {
            var w = tile * (frameW / 16f)
            if (isBoss) w *= 0.75f
            if (elite && !isBoss) w *= 1.25f
            return w * sizeMul
        }

        /** 金币飞入轨迹：progress 0..1 → (x,y) 插值系数（easeInQuad 加速
         *  飞向 HUD + 正弦弧高），纯函数供 GameView 绘制与自测。 */
        fun coinFlyK(progress: Float): Float {
            val p = progress.coerceIn(0f, 1f)
            return p * p
        }
        fun coinFlyArc(progress: Float): Float =
            kotlin.math.sin(progress.coerceIn(0f, 1f) * Math.PI).toFloat()

        /** v3.20：武器开火音名（Sfx 侧同名资源，scripts/gen_audio.py 程序合成）；
         *  未知武器回退通用挥击音。近战挥砍仅大剑/战矛用本表，其余武器贴身挥砍仍走 swing。 */
        fun weaponFireSfx(type: Int): String = when (type) {
            WP_PISTOL -> "wpn_pistol"
            WP_SCATTER -> "wpn_scatter"
            WP_BOW -> "wpn_bow"
            WP_BOOMERANG -> "wpn_boomerang"
            WP_LASER -> "wpn_laser"
            WP_ICE -> "wpn_ice"
            WP_POISON -> "wpn_poison"
            WP_GREATSWORD -> "wpn_greatsword"
            WP_SPEAR -> "wpn_spear"
            WP_MOONBLADE -> "wpn_moonblade"
            WP_BLAST -> "wpn_blast"
            WP_THUNDER -> "wpn_thunder"
            WP_CHARGE -> "wpn_charge"
            WP_HOMING -> "wpn_homing"
            else -> "swing"
        }

        // ---- v3.1：图鉴文案（收集状态存 prefs 的 codex_* 位掩码，归 MainActivity 管，不进游戏存档）----
        // 怪物名册实数：9 种普通怪 + 食人魔/魔王 2 只 Boss = 11 种（下标同 MON_NAMES）。
        /** 怪物图鉴文（习性 + 打法提示，下标同 MON_NAMES；数值摘要由面板按 MON_BASE 第 1 层基准生成）。 */
        val MON_CODEX = arrayOf(
            "地牢里最常见的软体怪，黏液能蚀穿皮革。血少攻弱，落单时不足为惧；但它死后会裂成两只小史莱姆（小只不会再裂），残血贴脸补刀容易被围——拉开距离再收尾。",
            "贪婪又机灵的小个子，一见金币就两眼放光，脚程比看上去快得多。三到六格外它会压低身子、猛地疾跑扑近：看见它闪烁预警就横向躲开，别往后直退。",
            "被裂隙回声唤起的旧战场亡骨，生前的箭术还留在骨头里。动作迟缓但箭口硬；每第三轮射击会连珠三箭（单支略弱），数着轮次、把翻滚留给连发。绕柱走位或近身点杀都稳妥。",
            "地牢中层的蛮力打手，血厚攻高，一斧子能去半管血。贴身一格半它会举斧蓄力旋风斩——地面红圈亮起就立刻退出圈外；拉开距离放风筝，它的脚步追不上子弹。",
            "镇守第 10 层的巨怪，三十年前是骑士团的伙夫，如今只剩蛮力与食欲。血量过半会狂暴、还会唤来小怪，进门前先把药水备好。弹幕分三阶段：七成血起扇形与环形交替、四成血起卷起螺旋弹幕——阶段转换它会蓄势停顿，那是白打的窗口。",
            "三十年前以身为锁的骑士团长霍恩，被裂隙回声同化成的魔王。扇形弹幕压迫感极强，半血狂暴后更甚——带满药水，去接他回家。七成血起扇环交替、四成血起螺旋弹幕加一发追踪弹（绕柱可甩），阶段转换蓄势停顿是输出窗口。",
            "同行或同列对上眼就会后仰蓄力、直线冲锋，撞击一下伤害极高。看它预警时横向躲开；它撞墙眩晕的工夫，是白打的好机会。",
            "正面举着塔盾的重装怪，正面攻击大半被盾面挡下。绕到侧后输出，或者用穿透、爆炸绕开那面盾。",
            "躲在后排不断唤起亡骨的邪术师，自身脆得像纸。优先突进点掉它，不然怪会越打越多。",
            "抱着火药桶的疯子，跑得飞快，贴近就点火自爆。远远点掉它——运气好，它的爆炸还能帮你清掉身边的怪。",
            "为同伴疗伤的萨满祭司，从不给自己和 Boss 回血。开打先点掉它，否则前排的怪会越打越精神。",
            "地牢里手脚最快的窃贼，贴身瞬间摸走你一笔金币、顶着赃款袋撒腿就跑。追！它逃窜只有 4 秒，追上击杀赃款双倍奉还；让它跑掉，赃款就被没收了。",
            "一面会走路的魔镜，生成瞬间照下你当前的武器并学去打法：近战它突进挥砍，远程它三连扇射，法杖它在你脚下布延迟法阵。按它学的武器打：扇射贴脸躲、法阵看红圈走位、突进侧闪；它永远只盯你本人。",
            "镇守第 15 层的深渊守望者——裂隙在冰层之下睁开的第一只眼，深渊回廊的看门人。它会压低身形直线冲锋：青色预警线亮起就横向躲开，它撞墙眩晕的片刻是集火窗口；它还会在你脚下与四周布深渊法阵，青圈亮起就立刻离开圈心。半血狂暴后冲锋会二段连冲、法阵变四圈——留好翻滚，别贪刀。七成血起它还会环射裂渊弹幕、四成血加密，转换蓄势时抓紧输出。",
            "躲在房角架弩的冷血射手，红线瞄准时它在算你的走位。蓄力 1.2 秒的瞄准线转速有限——横向变速或绕柱断它的视线，线停稳前别站在原地；贴身逼它后撤，它就没空架弩。狙击弹穿透成线，别和队友（怪）站成一列。",
            "披着暗影的猎手，远看只有一层微光轮廓，贴到两格半内才现形扑击。留意地面那团不对劲的影子，听见扑击就侧闪；打中它能逼它显形一秒，集火窗口就在那一秒。"
        )
        /** 武器图鉴文（机制说明，下标同 WP_NAMES；威力量级由面板按 WP_DMG_MUL 生成）。 */
        val WP_CODEX = arrayOf(
            "可靠的半自动手枪，射速快、耗能低。新人下地牢的老伙计，胜在一个稳字。",
            "一次扇形喷出多发弩箭，贴脸爆发极高，离远了就散成烟花——用它要敢贴身。",
            "箭矢能穿透一整条直线上的敌人。把怪引成一列再松手，一箭串到底，收益翻倍。",
            "掷出后会自己飞回来的回旋镖，去程回程各打一次。边跑边扔，用走位拉出双段命中是它的精髓。",
            "持续照射的激光束，射速极快、按秒烧能量。单体点射之王，课题是能量管理。",
            "命中给敌人挂上寒意，移速减半。手感温和，胜在让冲锋和贴身都慢下来。",
            "弩箭淬毒，命中后持续掉血三秒。打血厚的怪先挂毒，再慢慢磨，时间站在你这边。",
            "近战重剑，一挥一片，单发伤害冠绝全场——代价是必须贴身，攻速也慢。",
            "超长近战，长矛沿窄弧直刺、穿透一线。隔着柱子在怪堆边缘捅人，安全又高效。",
            "月刃绕身旋转、持续切割，不用瞄准。扎进怪群里转起来，被围住时尤其解压。",
            "弩箭命中或撞墙都会爆炸，溅射一小片。往怪堆中间招呼，记得别贴脸开火。",
            "命中时电弧向附近敌人跳跃两段（50% / 25%）。怪越扎堆它越强，是清群的法器。",
            "按住攻击蓄力、松手开火的重炮：蓄满 0.9 秒伤害涨到 3 倍且炮弹穿透全场。贴身也不挥砍、没目标也能朝面前开火，木桶和伪装墙都靠炮弹砸开——耐心换爆发。",
            "射出的蜂刺会自己拐弯追最近的敌人（限速转向，绕不开石柱）。不用精准瞄准，边跑边射、刺刺入肉，胜在一个黏字。"
        )
        /** 套装图鉴文（2 件 / 4 件效果全文，下标同 SET_NAMES；数值与 SET_* 常量同口径）。 */
        val SET_CODEX = arrayOf(
            "2 件：生命上限 +10。4 件：受击减伤 +8%，脱战后每秒回复 0.5% 最大生命。" +
                "\n共鸣（与另一套各穿 2 件）：×疾风「巡风壁垒」受击减伤 +4%；×熔火「熔心守望」伤害 +4%；×霜语「霜心守望」药水回复 +15%。\n宠物羁绊（2 件激活、4 件不叠加）：主动技量 +10%（治愈 22%/护罩 1.65 秒/风暴 165%）；任一共鸣激活另有驯兽共鸣拾取半径 +0.3 格。",
            "2 件：移速 +5%。4 件：翻滚冷却 −25%，移速再 +4%。" +
                "\n共鸣（与另一套各穿 2 件）：×守望者「巡风壁垒」受击减伤 +4%；×熔火「疾火」暴击率 +4%；×霜语「霜风」移速 +3%。\n宠物羁绊（2 件激活、4 件不叠加）：泡泡间隔 −7.5%（1.85 秒/进化 1.48 秒）；任一共鸣激活另有驯兽共鸣拾取半径 +0.3 格。",
            "2 件：伤害 +6%。4 件：暴击率 +6%，暴击伤害倍率 +0.25。" +
                "\n共鸣（与另一套各穿 2 件）：×守望者「熔心守望」伤害 +4%；×疾风「疾火」暴击率 +4%；×霜语「霜火」金币 +10%。\n宠物羁绊（2 件激活、4 件不叠加）：泡泡伤害 +7%（叠熔火伤害+6%后总伤约+13.4%）；任一共鸣激活另有驯兽共鸣拾取半径 +0.3 格。",
            "2 件：经验 +10%。4 件：金币 +15%，药水回复效果 +25%。" +
                "\n共鸣（与另一套各穿 2 件）：×守望者「霜心守望」药水回复 +15%；×疾风「霜风」移速 +3%；×熔火「霜火」金币 +10%。\n宠物羁绊（2 件激活、4 件不叠加）：主动技冷却 45→40 秒；任一共鸣激活另有驯兽共鸣拾取半径 +0.3 格。"
        )

        // ---- 精英词缀（位掩码） ----
        const val AFX_SPEED = 0
        const val AFX_SPLIT = 1
        const val AFX_BLAST = 2
        const val AFX_THORNS = 3
        const val AFX_SHIELD = 4
        // v3.2 新增 2 词缀（id 追加在池尾，存档位掩码校验按 AFX_NAMES.size 放宽）：
        // 吸血——命中玩家时按实际所受伤害 50% 回自己的血（damagePlayer 结算点挂钩）；
        // 疾影——移速与疾行同为 ×1.4（同怪双持不叠乘，见 speedMul），外加每 BLINK_CD 秒
        // 向玩家方向短距闪现（分步 moveCircle 不穿墙）。任务书原案的第二个新词缀是「爆裂」，
        // 但 AFX_BLAST 自 v1.7 起已存在（死亡爆炸伤玩家），实质重复，故按任务书备选换疾影。
        const val AFX_LEECH = 5
        const val AFX_BLINK = 6
        val AFX_NAMES = arrayOf("疾行", "分裂", "爆裂", "荆棘", "护盾", "吸血", "疾影",
            "狂怒", "再生", "复生", "传送", "汲能", "重甲")
        // v4.54 新增 2 词缀（id 11..12，追加池尾）：汲能——命中玩家时偷取最大能量
        // 6%（玩家侧全局冷却 1.5 秒防多精英叠抽，下限 0，不回血不增伤）；重甲——
        // 正面受击减伤 15%（与盾卫同锥角 1.0rad 判定，背/侧全额，鼓励绕后）。
        // 入池借洗牌末位 pool[6] 替换（见 makeMonster），生成流零扰动；简单档不入池。
        const val AFX_DRAIN = 11
        const val AFX_ARMOR = 12
        const val DRAIN_FRAC = 0.06f        // 汲能：偷取最大能量比例（MAX_ENERGY=100 即 6 点）
        const val DRAIN_CD = 1.5f           // 汲能：玩家侧全局冷却（秒，多精英不叠抽）
        const val ARMOR_FRONT_MUL = 0.85f   // 重甲：正面受击伤害倍率（减伤 15%，单项帽顶）
        // v4.54：词缀图鉴说明（与实现逐值一致，图鉴第 6 页签唯一文案源；此前 11 条
        // 只有头顶名签、无任何效果说明）。应对提示并入句尾。
        val AFX_DESC = arrayOf(
            "移动速度 ×1.4。拉开距离、用控制技能拖住它。",
            "死亡时分裂成 2 只小体（生命 40%、攻击 70%）。先清小体再收尾。",
            "死亡时爆炸：1.6 格内玩家受 10+层数伤害（也波及友军）。击杀后立刻走开。",
            "你打它时反弹 20% 伤害（0.5 秒节流，圣盾可挡）。高攻低血时慎用直击。",
            "带一层等于最大生命 35% 的护盾，先扣盾再扣血。爆发技能留给破盾后。",
            "命中你时按实际伤害的 50% 回复自身生命。别站着和它换血。",
            "移速 ×1.4，且每 4 秒向你短距闪现。贴身后它不再闪，近身速杀。",
            "生命 ≤35% 时攻击 ×1.30、移速 ×1.20。残血阶段留爆发一口气带走。",
            "脱战 3 秒后每秒回复 1.5% 最大生命。别打一半转头跑。",
            "死亡时以 30% 生命复活一次（只一次）。复活后立刻补刀。",
            "受击时 25% 概率闪现到你身后（冷却 3 秒）。留意背后，别把后背留给它。",
            "命中你时偷取最大能量 6%（全局冷却 1.5 秒；护盾吸收也算命中，护盾挡不住）。技能留到它近身前放。",
            "正面受击减伤 15%，背/侧面全额。绕到它背后打。")
        // v4.14 新增 2 词缀（id 9..10，追加在池尾）：复生——死亡时以 30% 生命复活一次
        // （killMonster 入口拦截、词缀位随即清除，击杀计数/掉落/熟练只在真死结算）；
        // 传送——受击实际扣血时 25% 概率闪现到玩家身后 1.5 格（CD 3 秒，落点校验
        // 不进墙/不跨房，潜行精英闪后显形 0.8 秒与疾影同口径）。生成期入池走
        // makeMonster 的零生成扰动替换口径（借洗牌余位 pool[4]/pool[5]，见该处注释）。
        // v3.25 新增 2 词缀（id 7..8，追加在池尾）：任务书候选疾影/荆棘/汲取均已被占
        // （疾影 = AFX_BLINK、荆棘 = AFX_THORNS、汲取 ≈ AFX_LEECH 吸血），故换空白机制——
        // 狂怒：残血（≤35%）攻击 ×1.30（damagePlayer 攻击侧乘区）+ 移速 ×1.20（speedMul 同链）；
        // 再生：脱战（距上次受击 ≥3 秒）后每秒回 1.5% 最大生命（updateMonsters 计时结算）。
        const val AFX_FURY = 7
        const val AFX_REGEN = 8
        const val AFX_REVIVE = 9
        const val AFX_TELEPORT = 10
        const val REVIVE_HP_FRAC = 0.30f   // 复生：复活生命 = 最大生命 ×30%（保底 1）
        const val TELEPORT_CHANCE = 0.25f  // 传送：受击实际扣血时触发概率（战斗流掷点）
        const val TELEPORT_CD = 3f         // 传送：触发后冷却（秒）
        const val TELEPORT_FIRST_DELAY = 1.5f  // 传送：出生/补词缀后首次可触发延迟（给读名签时间，同疾影口径）
        const val TELEPORT_DIST = 1.5f     // 传送：落点 = 玩家身后此距离（格）
        const val FURY_HP_FRAC = 0.35f      // 狂怒触发血线（≤35% 最大生命）
        const val FURY_ATK_MUL = 1.30f      // 狂怒：攻击乘区
        const val FURY_SPEED_MUL = 1.20f    // 狂怒：移速乘区
        const val REGEN_DELAY = 3f          // 再生：脱战判定（距上次受击秒数）
        const val REGEN_RATE = 0.015f       // 再生：每秒回复最大生命比例
        const val LEECH_FRACTION = 0.5f        // 吸血回复 = 实际伤害 ×50%（向下取整）
        const val BLINK_CD = 4f                // 疾影闪现间隔（秒）
        const val BLINK_FIRST_DELAY = 2f       // 疾影出生后首次闪现的延迟
        const val BLINK_DIST = 2.2f            // 单次闪现最大距离（格）
        const val BLINK_MIN_DIST = 1.8f        // 与玩家近于此距离不闪（已贴身）
        const val BLINK_MAX_DIST = 7.5f        // 远于此距离不闪（与怪物感知范围同量级）

        // ---- 角色 ----
        const val CHAR_KNIGHT = 0
        const val CHAR_RANGER = 1
        const val CHAR_MAGE = 2
        // v2.3：第 4 角色刺客（高暴击/高移速/低血）。存档 character 字段原校验是
        // coerceIn(0,2)，本版放宽到 CHAR_NAMES.indices——纯放宽属向后兼容，存档不升版（仍 v10）。
        const val CHAR_ASSASSIN = 3
        // v3.5：第 5 角色唤魂者（召唤运营型：中庸本体 + 骷髅盟友分担输出）。存档 character
        // 字段校验与开局钳制都走 CHAR_NAMES.indices / size-1，扩表即自动放宽，存档不升版（仍 v14）。
        const val CHAR_SUMMONER = 4
        // v3.23：第 6 角色炼金术士（药水运营型：本体中上 + 药水被动放大/扩容 + 炼金瓶
        // 随机元素 AoE）。存档 character 字段校验与开局钳制都走 CHAR_NAMES.indices /
        // size-1，扩表即自动放宽，存档不升版（仍 v14），旧档 0..4 不受影响。
        const val CHAR_ALCHEMIST = 5
        // v4.15：第 7 角色机械师（阵地运营型：本体中档 + 改装被动放大 + 部署炮台）。
        // 存档 character 校验走 CHAR_NAMES.indices 自动放宽，存档不升版（仍 v14）。
        const val CHAR_MECHANIC = 6
        val CHAR_NAMES = arrayOf("骑士", "游侠", "法师", "刺客", "唤魂者", "炼金术士", "机械师")
        val CHAR_GLYPH = arrayOf("⚔️", "🏹", "🧙", "🗡️", "💀", "⚗️", "🔧")
        val CHAR_HP = intArrayOf(39, 30, 29, 28, 30, 32, 32)   // v4.38 数值: 骑士42->39/法师26->29缩坦度断层
        val CHAR_HP_GROWTH = intArrayOf(9, 7, 7, 7, 8, 8, 8)   // v4.39 数值: 升级血成长差异化(原全+8稀释坦度差)
        val CHAR_TRAIT = arrayOf(
            "生命高·成长+9血/级·技能：圣盾（无敌2秒）·专属武器：大剑/战矛",
            "移速快·暴击+15%·成长+7血/级·技能：疾风爆发·专属武器：穿透长弓/散射弩",
            "能量回复+28%·成长+7血/级·技能：陨星（范围轰击）·专属武器：激光法杖/雷电法杖",
            "暴击+20%·移速最快·成长+7血/级·技能：影袭（突进重击）·专属武器：回旋镖/月刃轮",
            "暴击+5%·技能：唤魂（召唤骷髅盟友）·专属武器：冰杖/追踪蜂刺",
            "药水+30%·上限+1·技能：炼金瓶（随机元素）·专属武器：毒弩/爆裂弩",
            "改装+25%·技能：部署炮台（自动射击）·专属武器：手枪/蓄能重炮"
        )
        val SKILL_NAMES = arrayOf("圣盾", "疾风爆发", "陨星", "影袭", "唤魂", "炼金瓶", "部署炮台")
        val SKILL_CD = floatArrayOf(13f, 14f, 10f, 11f, 14f, 10.5f, 18f)   // v4.39 数值: 炼金瓶CD12->10.5偿技能最弱
        // v4.15 机械师被动「工匠」：改装件效果量 ×MECH_MOD_BOOST，走 modBoost()
        // 统一收口与天赋「改装大师」连乘（双持时增量 ×1.5625）；无改装件不生效，
        // 与改装大师同口径。炮台：部署后 TURRET_DURATION 秒内每 TURRET_INTERVAL 秒
        // 对同房 TURRET_RANGE 格内最近怪射一发（kind=6），伤害为当前武器基准
        // TURRET_DMG_FRAC 现算（同宠物泡泡口径，换武器即刻跟随；与盟友快照不同）。
        const val MECH_MOD_BOOST = 1.25f
        const val TURRET_DURATION = 12f
        const val TURRET_RANGE = 6f
        const val TURRET_INTERVAL = 0.6f
        const val TURRET_DMG_FRAC = 0.4f
        const val TURRET_BULLET_SPEED = 11f
        // v3.23 炼金术士被动「炼金亲和」（全走现算口径、不入存档）：
        // 回复量/护盾量 ×ALCH_EFFECT_MUL（potionHeal/shieldAmount 收口内与药剂精通、
        // 霜语并列相乘）；狂暴时长 ×ALCH_RAGE_MUL（drinkRagePotion 落定瞬间现算）；
        // 四种药水库存上限各 +ALCH_CAP_BONUS（potionCap/elixirCap 收口现算——存档
        // 校验同口径按存档内角色现算，见 deserialize 药水改造段）。
        const val ALCH_EFFECT_MUL = 1.30f
        const val ALCH_RAGE_MUL = 1.5f
        const val ALCH_CAP_BONUS = 1
        // v3.23 炼金瓶：朝朝向投掷、落点 FLASK_RADIUS 内 AoE；效果掷点三选一等权
        // （战斗流 rnd）：火焰=直伤 ×1.6 + 燃烧（burnT/burnDps 与天赋烈焰同式）/
        // 寒冰=直伤 ×0.9 + 减速 2.5 秒（slowT 与寒霜同字段）/ 剧毒=直伤 ×0.7 +
        // 中毒 3 秒（poisonT/poisonDps 与毒弩同式）。全走现行元素字段与 damageMonster
        // 结算，不新起伤害管线；飞行 FLASK_FLY_TIME 秒（GameView 按进度画抛物线瓶身）。
        const val FLASK_FIRE = 0
        const val FLASK_FROST = 1
        const val FLASK_VENOM = 2
        val FLASK_NAMES = arrayOf("火焰", "寒冰", "剧毒")
        val FLASK_COLORS = intArrayOf(0xFFFF8A3B.toInt(), 0xFF9ED8FF.toInt(), 0xFF7BE382.toInt())
        const val FLASK_RANGE = 3.0f
        const val FLASK_RADIUS = 1.4f
        const val FLASK_FLY_TIME = 0.4f
        const val FLASK_FIRE_MUL = 1.6f
        const val FLASK_FROST_MUL = 0.9f
        const val FLASK_VENOM_MUL = 0.7f
        const val FLASK_BURN_FRAC = 0.35f     // 燃烧 dps = 本次直伤 ×此（与天赋烈焰 0.35 同值）
        const val FLASK_BURN_T = 2.5f
        const val FLASK_SLOW_T = 2.5f
        const val FLASK_POISON_T = 3f
        const val FLASK_POISON_FRAC = 0.45f   // 毒 dps 基准 = weaponHitDamage ×此（与毒弩 0.45 同值）
        // v3.5 唤魂参数：盟友持续 SUMMON_DURATION 秒、场上最多 1 只（单字段持有，不进
        // monsters 列表）；伤害为召唤瞬间 weaponHitDamage 的 SUMMON_DMG_FRAC 快照，
        // 换武器不影响已召盟友；索敌 SUMMON_RANGE 格（限玩家当前房，与怪物激活口径一致），
        // 攻速 SUMMON_ATK_CD 秒/次；离玩家超过 SUMMON_FOLLOW_DIST 格时跟随靠近。
        const val SUMMON_DURATION = 20f
        const val SUMMON_DMG_FRAC = 0.48f   // v4.39 数值: 盟友0.6->0.48常驻0.75->0.60(首评修一轮再收)
        const val SUMMON_ATK_CD = 0.8f
        const val SUMMON_RANGE = 4f
        const val SUMMON_FOLLOW_DIST = 2.5f
        const val SUMMON_STOP_DIST = 1.2f   // 跟随停步距离（迟滞：>2.5 起跟、≤1.2 停，防贴身抖动）
        const val ALLY_ID = 900001          // 盟友 Monster 占位 id（正数：精灵帧偏移取模须非负；与真实怪 id 段不重叠）
        // v2.3 刺客影袭参数：锁定同房最近敌人（≤DASH_LOCK_RANGE 格），突进到其身前；
        // 无目标时朝当前朝向突进 DASH_DIST 格。落点重击倍率对标法师陨星（单发 ×2.5 AoE）：
        // 影袭是单体且要贴身进场，取 ×2.6。
        const val DASH_LOCK_RANGE = 5.0f
        const val DASH_DIST = 3.0f
        const val SHADOWSTRIKE_MUL = 2.6f
        const val SHADOW_COLOR = 0xFF6E4FA3.toInt()   // 影袭拖影深紫（WindStreak 色字段）

        // ---- v1.8.2：难度（选人界面，开局定死、入存档；普通 = 现行平衡原样） ----
        // v3.2：扩为四档，新增 DIFF_NIGHTMARE=3「噩梦」（乘区全走 diff*Mul 漏斗，见下方）。
        const val DIFF_EASY = 0
        const val DIFF_NORMAL = 1
        const val DIFF_HARD = 2
        const val DIFF_NIGHTMARE = 3
        val DIFF_NAMES = arrayOf("简单", "普通", "困难", "噩梦")
        // v4.18：显式断行（同 MODE_DESC，4 列难度卡每卡内宽约 60dp，微字一行至多 5 字）
        val DIFF_DESC = arrayOf(
            "怪更弱\n收益略低",
            "标准挑战\n怪更强",
            "怪很强\n收益更高",
            "怪大幅强化\n收益最高"
        )   // v4.53 难度提升: 普通档同步加难, 文案明示不再是旧「标准体验」

        // ---- v3.3：新周目 NG+（仅主线；解锁与选档归 MainActivity 的 prefs ng_max_unlocked） ----
        // 本局周目数 ngLevel 是开局定死、入存档（v14 尾部 parts[26]）的局参数；所有乘区
        // 都从 ngLevel 现算（ngHpMul/ngAtkMul/ngRarityMul/effEliteCap + shardsForRun 的
        // ngShardsMul），与难度/试炼/变异正交叠乘，非主线模式恒 0、一切旧行为逐值不变。
        const val NG_MAX_LEVEL = 10           // 实际上限 NG+10（怪 HP ×3.5 / 攻击 ×2.5，再高纯堆数值无新体验）
        const val NG_HP_PER_LV = 0.25f        // 怪物 HP 每级 +25%
        const val NG_ATK_PER_LV = 0.15f       // 怪物攻击每级 +15%
        const val NG_ELITE_ADD_PER_LV = 0.05f // 普通房混精英概率每级 +5pt（加项，在难度倍率之后）
        const val NG_ELITE_CAP_PER_LV = 0.10f // 精英概率封顶每级 +10pt
        const val NG_ELITE_CAP_HARD = 0.75f   // 精英封顶硬顶（噩梦 NG+3：60%+30pt → 触顶 75%）
        const val NG_RARITY_PER_LV = 0.10f    // 品质倾斜每级 ×1.10（稀有+方向）
        const val NG_SHARDS_PER_LV = 0.25f    // 残响每级 +25%
        const val ECHO_DMG_PER_NG = 0.03f     // 专属天赋「回响之力」：每级周目 +3% 武器伤害
        /** 通关 NG+clearedNg 后能解锁到的最高周目：clearedNg+1，封顶 NG_MAX_LEVEL，只升不降。
         *  纯函数放公式侧供 JVM 直测；prefs 读写与成就判定归 MainActivity 的结算点。 */
        fun ngUnlockAfter(clearedNg: Int, curMax: Int): Int =
            max(curMax, min(clearedNg + 1, NG_MAX_LEVEL))

        // ---- 天赋池（id 顺序固定，存档按 id 存） ----
        const val T_PIERCE = 0
        const val T_BOUNCE = 1
        const val T_SPLIT = 2
        const val T_RATE = 3
        const val T_POWER = 4
        const val T_CRIT = 5
        const val T_CRITDMG = 6
        const val T_FIRE = 7
        const val T_FROST = 8
        const val T_VENOM = 9
        const val T_THUNDER = 10
        const val T_SHATTER = 11
        const val T_HP = 12
        const val T_SPEED = 13
        const val T_ENERGY = 14
        const val T_POTION = 15
        // v2.3 新增 4 天赋（id 16..19，追加在池尾，存档按 id 存、校验走 TALENT_NAMES.indices 自动放宽）
        const val T_MODMASTER = 16   // 改装大师：已装改装件效果 +25%（改装结算乘区，无件不生效）
        const val T_RESONANCE = 17   // 残响共鸣：局外成长总等级每级 +0.6% 伤害，封顶 +18%
        // 注：任务原名「疾风步」已被 T_SPEED(13) 占用（移速 +8%/层），同名两卡会让玩家
        // 在三选一里分不清，故新天赋命名「踏风步」（移速 +10% + 翻滚冷却 −20%，单选）。
        const val T_WINDSTEP = 18    // 踏风步：移速 +10%，翻滚冷却 −20%
        const val T_THORNMAIL = 19   // 荆棘反甲：受接触伤害时反弹所受伤害 30% 给攻击者
        // v3.3 新增专属天赋（id 20，追加在池尾）：回响之力——仅 NG+ 局入池（rollDraft
        // 过滤，普通局永远抽不到）；存档 talents 校验走 TALENT_NAMES.indices 自动放宽
        //（同 v2.3 口径），旧档不含它天然兼容
        const val T_ECHO = 20        // 回响之力：武器伤害 +3% × 本局周目数（weaponHitDamage 独立乘区）
        // v3.25 新增 3 天赋（id 21..23，追加在池尾）：与近版新系统联动——药水运营（v3.15
        // 药剂四件 + v3.23 炼金术士）/ 召唤盟友（v3.5 唤魂者）/ Boss 战（v3.24 第三只 Boss 后
        // Boss 密度上升）；存档校验走 TALENT_NAMES.indices 自动放宽、旧档天然兼容
        const val T_RECYCLE = 21     // 回瓶术：喝下任意药水时 25% 概率不消耗（四处 drink* 漏斗同点判定）
        const val T_SOULPACT = 22    // 魂契：召唤盟友存续 +50%、伤害 +30%（召唤瞬间现算快照）
        const val T_BOSSHUNTER = 23  // 弑君者：对 Boss 伤害 +15%（damageMonster 内与词条·屠戮并列的独立乘区）
        // v4.8 角色专属天赋（id 24..35，追加池尾）：6 角色各 2 个，仅本局角色匹配时
        // 入 draft 池（rollDraft 按 TALENT_CHAR 过滤，与回响之力 NG 门控同法）。
        // 流派中性（TALENT_TREE=3「专属」，不吃同流派 ×2 加权）、不计羁绊
        // （TALENT_BOND=-1，bondCountOf 只数 0..2 系别天然不计），不动既有三羁绊平衡。
        // 存档 talents 按 id 列表存、校验走 TALENT_NAMES.indices 自动放宽，旧档天然兼容。
        const val T_KNIGHT_SHIELD = 24   // 骑士·盾墙圣辉：圣盾持续 +0.6 秒/层
        const val T_KNIGHT_WALL = 25     // 骑士·坚壁：受到伤害 −6%/层
        const val T_RANGER_BURST = 26    // 游侠·疾风延绵：疾风爆发持续 +1 秒/层
        const val T_RANGER_EYE = 27      // 游侠·鹰眼：暴击伤害 +25%/层
        const val T_MAGE_METEOR = 28     // 法师·星陨强化：陨星伤害 +30%/层
        const val T_MAGE_CIRCUIT = 29    // 法师·奥术回路：技能冷却 −12%/层
        const val T_ASSA_SHADOW = 30     // 刺客·影杀：影袭伤害 +35%/层
        const val T_ASSA_FIRST = 31      // 刺客·先手：对满血敌人伤害 +15%/层
        const val T_SUMM_SOUL = 32       // 唤魂者·魂火旺盛：盟友伤害 +20%/层
        const val T_SUMM_HASTE = 33      // 唤魂者·亡者疾行：盟友攻击间隔 −20%/层（除法口径）
        const val T_ALCH_CATALYST = 34   // 炼金术士·药性催化：药水/药剂效果 +15%/层
        const val T_ALCH_FLASK = 35      // 炼金术士·瓶中乾坤：炼金瓶伤害 +30%/层
        // v4.15 机械师专属（id 36..37，口径同 v4.8：仅本角色入池、流派中性、不计羁绊）
        const val T_MECH_TURRET = 36     // 机械师·炮台强化：炮台持续 +3 秒/层
        const val T_MECH_OVERLOAD = 37   // 机械师·过载模块：炮台伤害 +30%/层
        /** 天赋所属角色（-1 = 通用；24..35 为对应角色专属）。 */
        val TALENT_CHAR = intArrayOf(
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6)
        val TALENT_NAMES = arrayOf(
            "穿透弹", "反弹弹", "分裂弹", "疾射", "强力弹药", "致命一击", "暴击强化",
            "烈焰附魔", "寒冰附魔", "剧毒附魔", "雷电附魔", "碎冰者",
            "体魄", "疾风步", "能量涌泉", "药剂精通",
            "改装大师", "残响共鸣", "踏风步", "荆棘反甲", "回响之力",
            "回瓶术", "魂契", "弑君者",
            "盾墙圣辉", "坚壁", "疾风延绵", "鹰眼", "星陨强化", "奥术回路",
            "影杀", "先手", "魂火旺盛", "亡者疾行", "药性催化", "瓶中乾坤",
            "炮台强化", "过载模块"
        )
        val TALENT_DESC = arrayOf(
            "子弹可多穿透 1 名敌人",
            "子弹可在墙上反弹 1 次",
            "子弹命中时分裂出两发小弹",
            "射速 +15%",
            "子弹伤害 +12%，弹速 +8%",
            "暴击率 +10%",
            "暴击伤害 +40%",
            "命中 40% 点燃敌人，持续灼烧",
            "命中减速并累积寒霜，3 层冻结",
            "命中叠加剧毒，层数越高毒伤越高",
            "命中 30% 引发闪电链，跳向附近敌人",
            "对冻结敌人伤害大增，冻结更久（碎冰）",
            "生命上限 +14，并立刻恢复 14",
            "移动速度 +8%",
            "能量回复 +25%",
            "药水治疗效果 +20%",
            "已装改装件的效果 +25%（未装改装件时不生效）",
            "按局外成长总等级加成伤害：每级 +0.6%，最高 +18%",
            "移动速度 +10%，翻滚冷却 −20%",
            "受到接触伤害时，反弹所受伤害的 30% 给攻击者",
            "武器伤害 +3% × 当前周目数（仅新周目局可抽到）",
            "喝下任意药水时，25% 概率不消耗（药瓶完好回收）",
            "召唤的骷髅盟友存续 +50%，盟友伤害 +30%",
            "对 Boss 的伤害 +15%",
            "骑士专属：圣盾持续时间 +0.6 秒",
            "骑士专属：受到的伤害 −6%",
            "游侠专属：疾风爆发持续时间 +1 秒",
            "游侠专属：暴击伤害 +25%",
            "法师专属：陨星伤害 +30%",
            "法师专属：技能冷却 −12%",
            "刺客专属：影袭伤害 +35%",
            "刺客专属：对满血敌人伤害 +15%",
            "唤魂者专属：骷髅盟友伤害 +20%",
            "唤魂者专属：骷髅盟友攻击间隔 −20%",
            "炼金术士专属：药水与药剂效果 +15%",
            "炼金术士专属：炼金瓶伤害 +30%",
            "机械师专属：炮台持续时间 +3 秒",
            "机械师专属：炮台伤害 +30%"
        )
        // 流派：0 子弹 1 元素 2 通用 3 专属（v4.8 角色专属天赋，流派中性不吃同流加权）
        val TALENT_TREE = intArrayOf(0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3)
        val TALENT_TREE_NAMES = arrayOf("子弹流", "元素流", "通用", "专属")
        // v3.13：天赋羁绊——语义系别，与 TALENT_TREE 流派是两个维度（流派管 draft 同流加权，
        // 羁绊管「同系集齐」凑套加成，互不影响，故另建表不动流派表）。按效果主要语义划分：
        // 0 狂战（输出）/ 1 坚韧（生存）/ 2 疾风（机动）。逐个归属：
        //  子弹 7 + 元素 5 全是纯输出 → 狂战；寒冰附魔带减速控制，但主语义是元素输出，同归狂战。
        //  体魄（生命）/药剂精通（治疗）/荆棘反甲（防御反伤）→ 坚韧；
        //  疾风步/踏风步（移速·翻滚）/能量涌泉（技能资源回复）→ 疾风。
        //  系统型三者：改装大师（放大对象以伤害/射速/暴击/穿透等武器输出件为主，6 件中 4 件输出向）、
        //  残响共鸣（纯伤害乘区）、回响之力（纯伤害乘区）→ 狂战。
        // 系池大小：狂战 15 / 坚韧 3 / 疾风 3——坚韧与疾风池小，集齐 = 全收，是长线凑套目标。
        // v3.25：回瓶术（药水回收，生存语义同药剂精通）→ 坚韧；魂契（盟友输出）/弑君者
        // （纯伤害乘区）→ 狂战。系池大小变为：狂战 17 / 坚韧 4 / 疾风 3。
        const val BOND_RAGE = 0
        const val BOND_WARD = 1
        const val BOND_SWIFT = 2
        // v4.8：专属天赋（24..35）羁绊系别 = -1（不计羁绊 distinct；bondCountOf 只数
        // 0..2 系别天然不计，卡面/汇总/选卡三处对 -1 另行守卫，见 bondCardLine 等）
        val TALENT_BOND = intArrayOf(
            0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0,
            1, 2, 2, 1,
            0, 0, 2, 1, 0, 1, 0, 0,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1)
        val BOND_NAMES = arrayOf("狂战", "坚韧", "疾风")
        val BOND_DESC = arrayOf("暴击伤害 +30%", "受到的伤害 -8%", "移动速度 +6%，技能冷却 -15%")
        val BOND_BADGES = arrayOf("✦狂战", "✦坚韧", "✦疾风")   // HUD 标记排用（✦ 前缀与试炼/增益芯片区分）
        const val BOND_NEED = 3                 // 同系 distinct 天赋 ≥3 激活（叠层不计，只数种类）
        const val BOND_CRITDMG_ADD = 0.30f      // 狂战：暴伤倍率加项（与熔火 4 件 +0.25 并列）
        const val BOND_WARD_DR = 0.08f          // 坚韧：受伤 ×(1−0.08)（定值抵扣后独立乘区）
        const val BOND_SPEED_MUL = 1.06f        // 疾风：移速独立乘区
        const val BOND_SKILL_CD_MUL = 0.85f     // 疾风：技能冷却独立乘区（施放时现算）
        val TALENT_MAX = intArrayOf(3, 2, 1, 3, 3, 3, 2, 2, 2, 2, 2, 1, 3, 2, 3, 2, 1, 1, 1, 1, 1, 1, 1, 1,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2)   // v4.8 专属天赋统一上限 2 层（与同类通用同档）
        // v4.8 专属天赋参数（单层收益锚点：同类通用天赋同档，价值在贴合不在更强）
        const val KNIGHT_SHIELD_ADD = 0.6f      // 盾墙圣辉：圣盾 +0.6 秒/层（基 2 秒、CD 12 秒）
        const val KNIGHT_WALL_DR = 0.06f        // 坚壁：受伤 −6%/层（锚坚韧羁绊 −8% 单选）
        const val RANGER_BURST_ADD = 1.0f       // 疾风延绵：爆发 +1 秒/层（基 3 秒、CD 14 秒）
        const val RANGER_EYE_CRITDMG = 0.25f    // 鹰眼：暴伤倍率加项 +0.25/层（锚暴击强化 +0.40/层）
        const val MAGE_METEOR_MUL = 0.30f       // 星陨强化：陨星伤害 +30%/层（基 ×2.5 AoE）
        const val MAGE_CIRCUIT_CD = 0.12f       // 奥术回路：技能 CD −12%/层（锚疾风羁绊 −15%）
        const val ASSA_SHADOW_MUL = 0.35f       // 影杀：影袭伤害 +35%/层（基 ×2.6 单体）
        const val ASSA_FIRST_MUL = 0.15f        // 先手：对满血 +15%/层（锚弑君者对 Boss +15%）
        const val SUMM_SOUL_MUL = 0.20f         // 魂火旺盛：盟友伤害 +20%/层（锚魂契 +30% 单选）
        const val SUMM_HASTE_MUL = 0.25f        // 亡者疾行：盟友攻速分母 +25%/层（间隔 0.8→0.64→0.53 秒）
        const val ALCH_CATALYST_MUL = 0.15f     // 药性催化：药效 +15%/层（锚药剂精通 +20%/层、亲和 +30%）
        const val ALCH_FLASK_MUL = 0.30f        // 瓶中乾坤：炼金瓶伤害 +30%/层（与星陨强化同档）
        const val MECH_TURRET_ADD = 3f          // 炮台强化：持续 +3 秒/层（基 12 秒、CD 18 秒）
        const val MECH_OVERLOAD_MUL = 0.30f     // 过载模块：炮台伤害 +30%/层（与瓶中乾坤同档）
        // v3.25 天赋参数
        const val RECYCLE_CHANCE = 0.25f        // 回瓶术：不消耗概率（喝下瞬间战斗流掷点）
        const val SOULPACT_DURATION_MUL = 1.5f  // 魂契：盟友存续 ×1.5（召唤瞬间现算）
        const val SOULPACT_DMG_MUL = 1.3f       // 魂契：盟友伤害快照 ×1.3（召唤瞬间现算）
        const val BOSSHUNTER_DMG = 0.15f        // 弑君者：对 Boss 直击伤害 +15%
        // v2.3 天赋参数
        const val MOD_MASTER_BOOST = 1.25f      // 改装大师：改装件效果量 ×1.25
        const val RESONANCE_PER_LV = 0.006f     // 残响共鸣：每级局外总等级 +0.6% 伤害
        const val RESONANCE_CAP = 0.18f         // 残响共鸣封顶 +18%（总等级满 30 级恰好触顶）
        const val WINDSTEP_SPEED_MUL = 1.10f    // 踏风步：移速 ×1.10
        const val WINDSTEP_ROLL_CD_MUL = 0.8f   // 踏风步：翻滚冷却 ×0.8
        const val THORNMAIL_REFLECT = 0.3f      // 荆棘反甲：反弹比例 30%
        val ELEM_ENCHANTS = intArrayOf(T_FIRE, T_FROST, T_VENOM, T_THUNDER)

        // ---- 武器系统 ----
        const val WP_PISTOL = 0
        const val WP_SCATTER = 1
        const val WP_BOW = 2
        const val WP_BOOMERANG = 3
        const val WP_LASER = 4
        const val WP_ICE = 5
        const val WP_POISON = 6
        const val WP_GREATSWORD = 7
        // v1.12 新增 4 种（8..11）。注：任务原案的「回旋镖/散射弩」在原 8 种里已存在
        // （回旋镖 kind=1 往返机制、散射弩 5 发扇形均已实现），故两个名额改为缺位类型
        // 月刃轮（环绕切割）与爆裂弩（爆炸溅射），详见 ROADMAP v1.12 落地说明。
        const val WP_SPEAR = 8        // 战矛：近战，长距窄弧（直线穿透感）
        const val WP_MOONBLADE = 9    // 月刃轮：投射物环绕玩家持续切割（kind=2）
        const val WP_BLAST = 10       // 爆裂弩：投射物命中/撞墙爆炸溅射（kind=3）
        const val WP_THUNDER = 11     // 雷电法杖：命中电弧跳跃 2 段（50%/25%）
        // v3.25 新增 2 种（12..13，追加池尾）：机制空白带审计——回旋（WP_BOOMERANG kind=1）
        // 与链式（WP_THUNDER 电弧跳跃）均已被占，故取剩余两个空白：蓄力与追踪。
        const val WP_CHARGE = 12      // 蓄能重炮：按住攻击蓄力、松手开火（handleChargeAttack 专属路径，不走通用近战/发弹）
        const val WP_HOMING = 13      // 追踪蜂刺：投射物 kind=4，飞行中限速转向最近怪
        val WP_NAMES = arrayOf("手枪", "散射弩", "穿透长弓", "回旋镖", "激光法杖", "冰杖", "毒弩", "大剑",
            "战矛", "月刃轮", "爆裂弩", "雷电法杖", "蓄能重炮", "追踪蜂刺")
        val WP_GLYPH = arrayOf("🔫", "🎯", "🏹", "🪃", "🔮", "❄️", "☠️", "🗡️",
            "🔱", "🌙", "💥", "⚡", "💣", "🐝")
        val WP_DMG_MUL = floatArrayOf(1.0f, 0.45f, 1.55f, 1.02f, 0.32f, 0.8f, 0.78f, 1.75f,
            1.45f, 0.38f, 1.02f, 0.92f, 1.05f, 0.8f)   // v4.39 数值: 回旋1.15->1.02/雷电1.0->0.92压顶部, 毒0.7->0.78/爆裂0.9->1.02抬垫底
        val WP_INTERVAL = floatArrayOf(0.22f, 0.55f, 0.48f, 0.58f, 0.09f, 0.30f, 0.34f, 0.55f,
            0.52f, 0.85f, 0.62f, 0.40f, 0.35f, 0.30f)
        val WP_COST = floatArrayOf(6f, 12f, 9f, 8f, 0f, 6f, 7f, 0f,
            0f, 9f, 11f, 8f, 9f, 7f)   // v4.39 数值: 蓄能耗能10->9   // 激光单独按秒扣能；战矛近战不耗能；蓄能重炮松手开火时扣
        val WP_SPEED = floatArrayOf(11f, 10f, 14.5f, 9f, 0f, 11f, 11.5f, 0f,
            0f, 0f, 10.5f, 12f, 13f, 10.5f)
        // ---- v4.80：角色专属武器池（用户 14:30-14:31 指定）----
        // 7 角色 × 2 把 = 14 把恰好分完，每把武器只归一个角色；掉落/商店/黑市/
        // 宝箱/扭蛋/赌徒/诅咒箱全走 rollWeapon 收口按本表过滤，合成走 craftWeapon
        // 同表校验，装备入口（背包/地面/宝箱/商店/黑市/设副/快切）逐个校验。
        // 顺序即开局主武器在前、副手向在后。
        val CHAR_WEAPONS = arrayOf(
            intArrayOf(WP_GREATSWORD, WP_SPEAR),      // 骑士：大剑/战矛
            intArrayOf(WP_BOW, WP_SCATTER),           // 游侠：穿透长弓/散射弩
            intArrayOf(WP_LASER, WP_THUNDER),         // 法师：激光法杖/雷电法杖
            intArrayOf(WP_BOOMERANG, WP_MOONBLADE),   // 刺客：回旋镖/月刃轮
            intArrayOf(WP_ICE, WP_HOMING),            // 唤魂者：冰杖/追踪蜂刺（魂刺）
            intArrayOf(WP_POISON, WP_BLAST),          // 炼金术士：毒弩/爆裂弩
            intArrayOf(WP_PISTOL, WP_CHARGE))         // 机械师：手枪/蓄能重炮
        /** 武器归属角色（下标同 WP_NAMES，与 CHAR_WEAPONS 互为逆表，自测逐格核对）。 */
        val WP_OWNER = intArrayOf(6, 1, 1, 3, 2, 4, 5, 0, 0, 3, 5, 2, 6, 4)
        /** 开局主武器 power（按各武器伤害倍率/间隔粗配平到旧手枪 6 的 DPS 量级，
         *  披露：骑士 8/游侠 8/法师 8/刺客 7/唤魂 7/炼金 7/机械 6）。 */
        val CHAR_STARTER_POWER = intArrayOf(8, 8, 8, 7, 7, 7, 6)
        // 专属机制：确定性命中计数触发（不掷随机、不碰生成流），只认本角色武器
        // 直击（衍生/技能/盟友/炮台不计数不触发）。等效增益 = (SIG_MUL-1)/SIG_EVERY
        // 约 +5%~+8%，与副武器被动 +4% 合计 ≤+12%（单项与合计均 ≤15% 披露）。
        val SIG_NAMES = arrayOf("圣辉震击", "疾风贯穿", "奥术连锁", "影刃出血",
            "魂火冻结", "催化爆燃", "过载电涌")
        val SIG_EVERY = intArrayOf(5, 6, 5, 4, 6, 5, 6)
        val SIG_MUL = floatArrayOf(1.30f, 1.36f, 1.25f, 1.32f, 1.30f, 1.30f, 1.36f)
        val SIG_DESC = arrayOf(
            "重击并击退、得 2 点护盾", "重击并减速目标", "重击并电弧跳向另一敌",
            "重击并令目标流血", "重击并冻结目标、盟友存续 +1 秒",
            "重击并点燃目标", "重击并回复能量")
        fun weaponAllowedFor(char: Int, type: Int): Boolean =
            char in CHAR_WEAPONS.indices && type in CHAR_WEAPONS[char]
        /** 旧档不合规武器自动转换：类型映射到本角色池（旧类型奇偶定第几把），
         *  品质/power/词条/进化/改装/耐久/强化全部保留——不丢档不贬值。 */
        fun convertWeaponTypeFor(char: Int, oldType: Int): Int =
            if (weaponAllowedFor(char, oldType)) oldType
            else CHAR_WEAPONS[char.coerceIn(0, CHAR_WEAPONS.size - 1)][oldType.coerceAtLeast(0) % 2]
        /** 副武器被动文案（按副武器类型，+4% 一档，见 sub*Mul 漏斗）。 */
        fun subPassiveText(type: Int): String = when (type) {
            WP_GREATSWORD, WP_ICE -> "承伤 -4%"
            WP_SCATTER, WP_THUNDER -> "暴击 +4%"
            WP_BOOMERANG, WP_MOONBLADE -> "移速 +4%"
            WP_PISTOL, WP_LASER, WP_HOMING -> "攻速 +4%"
            else -> "伤害 +4%"
        }
        // ---- v4.83：角色技能树（每角色 3 层、每层二选一，承接 v4.80 专属武器/技能限定）----
        // 与天赋 draft（升级随机三选一）、四维属性（升级点数）、专属天赋（draft 过滤）互补不替代：
        // 技能树是确定性分支选择——等级门槛（Lv3/6/9）+ 金币（40/90/160，全选 290）解锁，
        // 本局不可逆、不可重置（面板明示），新局清零。效果全走既有漏斗现算（treeMul/treeCritAdd），
        // 不掷随机、不耗生成流/战斗流。单项 ≤15%（暴击为百分点）；同向两层连乘上限披露：
        // 武器伤害 ×1.1448、承伤 ×0.8648、技能冷却 ×0.828、暴击 +14pt；技能伤害支本身
        // 连乘 ×1.288（唤魂/炼金/机械），且技能伤害以 weaponHitDamage 为基准、武器伤害支
        // 会流入——含该流入的技能实际封顶：盟友/炼金瓶/炮台 ×1.391（1.288×1.08）、
        // 法师陨星 ×1.317（1.15×1.1448）、刺客影袭 ×1.242（1.15×1.08）。均为整局投入
        // 290 金币的封顶收益（审查 P1 修正披露口径）。
        const val TREE_TIERS = 3
        val TREE_LEVELS = intArrayOf(3, 6, 9)
        val TREE_COSTS = intArrayOf(40, 90, 160)
        const val TK_DMG = 0       // 武器伤害乘区（weaponHitDamage）
        const val TK_RATE = 1      // 攻速乘区（effRateMul）
        const val TK_CRIT = 2      // 暴击加项（百分点，effCritChance）
        const val TK_SPEED = 3     // 移速乘区（playerSpeed）
        const val TK_TAKEN = 4     // 承伤乘区（damagePlayer，负值）
        const val TK_SKCD = 5      // 技能冷却乘区（startSkillCd，负值）
        const val TK_SKDMG = 6     // 技能伤害乘区（影袭/陨星/盟友/炼金瓶/炮台）
        const val TK_SKDUR = 7     // 技能持续乘区（圣盾/疾风/盟友存续/炮台存续）
        const val TK_POTION = 8    // 药水回复乘区（potionHeal）
        // [角色][层][分支] 效果种类/数值（数值 = 增量，暴击为百分点）
        val TREE_KIND = arrayOf(
            arrayOf(intArrayOf(TK_TAKEN, TK_DMG), intArrayOf(TK_SKDUR, TK_SKCD), intArrayOf(TK_TAKEN, TK_DMG)),      // 骑士
            arrayOf(intArrayOf(TK_CRIT, TK_SPEED), intArrayOf(TK_SKDUR, TK_RATE), intArrayOf(TK_CRIT, TK_DMG)),       // 游侠
            arrayOf(intArrayOf(TK_SKCD, TK_DMG), intArrayOf(TK_SKDMG, TK_RATE), intArrayOf(TK_SKCD, TK_DMG)),        // 法师
            arrayOf(intArrayOf(TK_SPEED, TK_CRIT), intArrayOf(TK_SKDMG, TK_SKCD), intArrayOf(TK_DMG, TK_CRIT)),      // 刺客
            arrayOf(intArrayOf(TK_SKDMG, TK_TAKEN), intArrayOf(TK_SKDUR, TK_SKCD), intArrayOf(TK_SKDMG, TK_DMG)),    // 唤魂者
            arrayOf(intArrayOf(TK_SKDMG, TK_SPEED), intArrayOf(TK_POTION, TK_SKCD), intArrayOf(TK_SKDMG, TK_DMG)),   // 炼金术士
            arrayOf(intArrayOf(TK_SKDUR, TK_RATE), intArrayOf(TK_SKDMG, TK_SKCD), intArrayOf(TK_SKDMG, TK_DMG)))     // 机械师
        val TREE_VAL = arrayOf(
            arrayOf(floatArrayOf(-0.06f, 0.06f), floatArrayOf(0.15f, -0.10f), floatArrayOf(-0.08f, 0.08f)),
            arrayOf(floatArrayOf(6f, 0.06f), floatArrayOf(0.15f, 0.08f), floatArrayOf(8f, 0.08f)),
            arrayOf(floatArrayOf(-0.08f, 0.06f), floatArrayOf(0.15f, 0.08f), floatArrayOf(-0.10f, 0.08f)),
            arrayOf(floatArrayOf(0.06f, 6f), floatArrayOf(0.15f, -0.10f), floatArrayOf(0.08f, 8f)),
            arrayOf(floatArrayOf(0.12f, -0.06f), floatArrayOf(0.15f, -0.10f), floatArrayOf(0.15f, 0.08f)),
            arrayOf(floatArrayOf(0.12f, 0.06f), floatArrayOf(0.12f, -0.10f), floatArrayOf(0.15f, 0.08f)),
            arrayOf(floatArrayOf(0.15f, 0.08f), floatArrayOf(0.12f, -0.10f), floatArrayOf(0.15f, 0.08f)))
        val TREE_NAMES = arrayOf(
            arrayOf(arrayOf("磐石甲胄", "破阵重剑"), arrayOf("圣辉绵延", "号令迅捷"), arrayOf("不朽壁垒", "裁决之锋")),
            arrayOf(arrayOf("鹰眼锁定", "林间疾行"), arrayOf("疾风不息", "连珠快射"), arrayOf("致命瞄准", "猎手重矢")),
            arrayOf(arrayOf("奥术回路·树", "秘法增幅"), arrayOf("星陨加冕", "咏唱加速"), arrayOf("时空编织", "大法师之怒")),
            arrayOf(arrayOf("影步无踪", "弱点洞悉"), arrayOf("影杀绝技", "影遁迅捷"), arrayOf("暗影锋刃", "必杀之心")),
            arrayOf(arrayOf("魂火炽盛", "冥府庇护"), arrayOf("亡者久驻", "唤魂迅捷"), arrayOf("骸骨君王", "生者之刃")),
            arrayOf(arrayOf("浓缩药剂", "采药疾行"), arrayOf("生命原液", "投瓶迅捷"), arrayOf("贤者之石", "爆裂专精")),
            arrayOf(arrayOf("长效电池", "扳机改造"), arrayOf("高爆弹药", "快速部署"), arrayOf("战争机器", "枪匠之手")))
        /** 节点效果文案（由种类+数值生成，与结算逐值同源，防文案漂移）。 */
        fun treeDesc(char: Int, tier: Int, branch: Int): String {
            val kind = TREE_KIND[char][tier][branch]; val v = TREE_VAL[char][tier][branch]
            val pct = kotlin.math.round(kotlin.math.abs(v) * 100).toInt()
            return when (kind) {
                TK_DMG -> "武器伤害 +$pct%"
                TK_RATE -> "攻速 +$pct%"
                TK_CRIT -> "暴击 +${v.toInt()} 个百分点"
                TK_SPEED -> "移速 +$pct%"
                TK_TAKEN -> "承伤 −$pct%"
                TK_SKCD -> "${SKILL_NAMES[char]}冷却 −$pct%"
                TK_SKDMG -> when (char) {
                    CHAR_ASSASSIN -> "影袭伤害 +$pct%"; CHAR_MAGE -> "陨星伤害 +$pct%"
                    CHAR_SUMMONER -> "骷髅盟友伤害 +$pct%"; CHAR_ALCHEMIST -> "炼金瓶伤害 +$pct%"
                    else -> "炮台伤害 +$pct%"
                }
                TK_SKDUR -> when (char) {
                    CHAR_KNIGHT -> "圣盾持续 +$pct%"; CHAR_RANGER -> "疾风爆发持续 +$pct%"
                    CHAR_SUMMONER -> "骷髅盟友存续 +$pct%"; else -> "炮台存续 +$pct%"
                }
                else -> "药水回复 +$pct%"
            }
        }
        // v4.13：武器熟练度——每把武器独立累计击杀（prefs wp_mastery_<type>），
        // 5 级门槛、每级该武器伤害 +2%（满级 +10%），乘区落 weaponHitDamage 漏斗。
        val MASTERY_THRESHOLDS = intArrayOf(100, 300, 700, 1500, 3000)
        const val MASTERY_DMG_PER_LV = 0.02f
        const val MASTERY_FLUSH_EVERY = 20   // 落盘节流：每累计 20 杀或升级/结算/存档时写 prefs
        fun masteryLvOf(kills: Int): Int = MASTERY_THRESHOLDS.count { kills >= it }
        // v3.25 蓄能重炮蓄力参数：满蓄 CHARGE_TIME 秒，伤害倍率由 1.0 线性涨到 CHARGE_DMG_MAX；
        // 满蓄力弹穿透全场（pierce=99），未满按天赋/改装穿透口径
        const val CHARGE_TIME = 0.9f
        const val CHARGE_DMG_MAX = 3f
        // v3.25 追踪蜂刺参数：转向寻敌半径与最大转向角速度（rad/s）
        const val HOMING_SEEK = 4.5f
        const val HOMING_TURN = 5.5f
        // v1.12 战矛近战参数（MELEE_RANGE=1.65 / 大剑 2.3 对照：矛更长、弧更窄）
        const val SPEAR_RANGE = 3.05f
        const val SPEAR_ARC = 0.62f
        // v1.12 月刃轮环绕参数 / 爆裂弩溅射参数 / 雷电法杖跳跃参数
        const val MOON_ORBIT_R = 1.5f
        const val MOON_ORBIT_TIME = 2.4f
        const val MOON_HIT_RESET = 0.35f
        const val MOON_ORBIT_SPEED = 6.4f   // 环绕角速度 rad/s（约 1 秒 1 圈，静止靶每刃约擦中 2–3 次）
        const val BLAST_RADIUS = 1.35f
        const val CHAIN_RANGE = 2.3f
        const val LASER_RANGE = 6.2f
        const val LASER_DRAIN = 26f        // 每秒耗能
        // ---- v1.15：武器改装件（mods）----
        // 开源研读结论 3「武器深度靠可组合零件」的落地：6 种改装件装在武器插槽里
        // （普通武器 1 槽、传说 2 槽，同种不可叠装），效果全部走现有结算漏斗，
        // 不另起系统；锻造乘区在武器 power 上，改装在结算漏斗上，互不重复计算。
        const val MOD_DMG = 0      // 增幅线圈：伤害 +18%（weaponHitDamage 漏斗）
        const val MOD_RATE = 1     // 疾射机簧：攻击间隔 −15%（effRateMul 漏斗，÷0.85）
        const val MOD_CRIT = 2     // 鹰眼镜片：暴击率 +8 个百分点（effCritChance 漏斗）
        const val MOD_PIERCE = 3   // 穿透芯：投射物穿透 +1；近战挥砍弧宽 +40%
        const val MOD_LEECH = 4    // 吸血核心：命中回血 = 实际伤害 ×1.5%（0.1s 节流结算）
        const val MOD_SPEED = 5    // 疾行配重：持此武器移速 +6%（playerSpeed 漏斗）
        val MOD_NAMES = arrayOf("增幅线圈", "疾射机簧", "鹰眼镜片", "穿透芯", "吸血核心", "疾行配重")
        val MOD_DESC = arrayOf("伤害 +18%", "攻击间隔 −15%", "暴击率 +8%",
            "穿透 +1 / 近战弧宽 +40%", "命中回血 伤害的 1.5%", "移速 +6%")
        const val MOD_DMG_MUL = 1.18f
        const val MOD_RATE_MUL = 0.85f
        const val MOD_CRIT_ADD = 8
        const val MOD_LEECH_RATE = 0.015f
        const val MOD_SPEED_MUL = 1.06f
        const val MOD_SHOP_PRICE = 90     // 商店价（药水 25 / 复活币 120 / 武器约 100–200 之间取中）
        const val MOD_CHEST_BONUS_CHANCE = 0.15f   // 武器宝箱附赠改装件概率

        // ---- v2.7：防具装备（四槽）----
        const val SLOT_HELM = 0; const val SLOT_CHEST = 1; const val SLOT_LEGS = 2; const val SLOT_BOOTS = 3
        val SLOT_NAMES = arrayOf("头盔", "胸甲", "护腿", "战靴")
        // v4.60：防具文字字形已删除，图标一律 DropIcons 图形（用户指定）
        /** 各槽防御权重（合计 1.0）：胸甲最高、头盔次之、护腿再次、战靴最低。 */
        val SLOT_WEIGHT = floatArrayOf(0.24f, 0.38f, 0.23f, 0.15f)
        const val ARMOR_DEF_BASE = 2.2f        // 一套防具的防御预算 = BASE + PER_FLOOR × 生成层
        const val ARMOR_DEF_PER_FLOOR = 0.5f
        val ARMOR_RARITY_DEF_MUL = floatArrayOf(0.7f, 0.85f, 1.0f, 1.2f, 1.45f)
        /** 减伤封顶：单次实际抵扣不超过来袭伤害的 35%——定值减伤对高攻仍有效（封顶随攻击涨），
         *  又不会把低攻小怪打成恒 1 点（旧单件公式在深层凑高防后的失效点）。 */
        const val ARMOR_DEF_CAP_FRAC = 0.35f
        const val ARMOR_DROP_NORMAL = 0.06f    // 普通怪掉防具概率
        const val ARMOR_DROP_ELITE = 0.30f     // 精英掉防具概率（品质下限优秀；Boss 必掉、下限稀有）
        // ---- v3.18：精英房抉择（首次踏入报价：直接 / 血战 / 祈福，每房一次）----
        const val ELITE_CHOICE_DIRECT = 1      // 直接挑战：无加码无加奖
        const val ELITE_CHOICE_BLOOD = 2       // 血战：房内怪生命 ×1.25、精英补词缀（见下），换必掉与经验
        const val ELITE_CHOICE_BLESS = 3       // 祈福：付 ELITE_BLESS_COST，本房内伤害 ×ELITE_BLESS_MUL
        const val ELITE_BLOOD_HP_MUL = 1.25f   // 血战生命放大（对房内全部怪，原地等比、保血比例）
        const val ELITE_BLOOD_ATK_MUL = 1.1f   // 血战：精英已有 ≥2 条词缀时不再补词缀，改走攻击放大
        const val ELITE_BLOOD_XP_MUL = 1.5f    // 血战回报：本房击杀经验倍率（killMonster 结算点按 roomCell 判定）
        const val ELITE_BLESS_COST = 50        // 祈福价格（金币）
        const val ELITE_BLESS_MUL = 1.12f      // 祈福：玩家身处该房且未清空时 weaponHitDamage 的独立乘区
        const val ARMOR_CHEST_CHANCE = 0.25f   // 武器箱三选一一格换成防具的概率
        // ---- v2.8：防具套装（4 套；穿同套 2 件 / 4 件两档，效果全走现有漏斗的独立乘区/加项，
        // 量级压在天赋/改装一档以下：伤害 +6% < 增幅线圈 +18%、暴击 +6pt ≤ 鹰眼镜片 +8pt、
        // 移速 +5% < 疾行配重 +6%、翻滚 −25% ≈ 踏风步 −20% 同档）----
        const val SET_WATCHER = 0   // 守望者（坦）：2 件生命 +10；4 件受击减伤 +8% + 脱战回血
        const val SET_GALE = 1      // 疾风（速度）：2 件移速 +5%；4 件翻滚冷却 −25% + 移速再 +4%
        const val SET_EMBER = 2     // 熔火（输出）：2 件伤害 +6%；4 件暴击 +6pt + 暴伤倍率 +0.25
        const val SET_FROST = 3     // 霜语（经济）：2 件经验 +10%；4 件金币 +15% + 药水效果 +25%
        val SET_NAMES = arrayOf("守望者", "疾风", "熔火", "霜语")
        /** v3.8：套装代表色（地面掉落图标的套装描边、装备页套装名着色共用同一口径）：
         *  守望者=钢蓝、疾风=翠绿、熔火=橙红、霜语=冰青。下标同 SET_NAMES。 */
        val SET_COLORS = intArrayOf(
            0xFF6EA9FF.toInt(), 0xFF78E68C.toInt(), 0xFFFF783C.toInt(), 0xFF96DCFF.toInt()
        )
        const val SET_CHANCE_GOOD = 0.5f       // 优秀品质带套装的概率（稀有及以上必带、普通不带）
        const val SET_WATCHER_HP = 10          // 守望者 2 件：生命上限 +10（与防具生命词条同烘入口径）
        const val SET_WATCHER_DR = 0.08f       // 守望者 4 件：受击减伤 +8%（定值抵扣之后的独立乘区，见 damagePlayer）
        const val SET_WATCHER_REGEN = 0.005f   // 守望者 4 件：脱战（calmT ≥ CALM_DELAY）每秒回最大生命的 0.5%
        const val SET_GALE_SPEED2 = 1.05f      // 疾风 2 件：移速 ×1.05
        const val SET_GALE_SPEED4 = 1.04f      // 疾风 4 件：移速再 ×1.04
        const val SET_GALE_ROLL_MUL = 0.75f    // 疾风 4 件：翻滚冷却 ×0.75（与踏风步 ×0.8 连乘）
        const val SET_EMBER_DMG = 1.06f        // 熔火 2 件：伤害 ×1.06
        const val SET_EMBER_CRIT = 6f          // 熔火 4 件：暴击 +6pt
        const val SET_EMBER_CRITDMG = 0.25f    // 熔火 4 件：暴击伤害倍率 +0.25（接 damageMonster 的倍率加项）
        const val SET_FROST_XP = 1.10f         // 霜语 2 件：经验 ×1.10
        const val SET_FROST_GOLD = 1.15f       // 霜语 4 件：金币 ×1.15
        const val SET_FROST_POTION = 1.25f     // 霜语 4 件：药水回复量 ×1.25
        // ---- v4.16：套装共鸣（双套各 ≥2 件同穿触发配对效果，与单套 4 件互斥取舍）----
        // 强度锚点 ≈ 一个 2 件档量级、弱于 4 件档：减伤 +4%（守望 4 件 +8% 的一半）、
        // 伤害 +4%（熔火 2 件 +6% 之下）、药水 +15%（霜语 4 件 +25% 之下）、
        // 暴击 +4pt（熔火 4 件 +6pt 之下）、移速 +3%（疾风 2 件 +5% 之下）、
        // 金币 +10%（霜语 4 件 +15% 之下）。全部并入既有 set* 漏斗独立乘区/加项。
        /** 共鸣配对表（下标 = 共鸣 id；两套装 id 升序）。 */
        val RESONANCE_PAIRS = arrayOf(
            intArrayOf(SET_WATCHER, SET_GALE), intArrayOf(SET_WATCHER, SET_EMBER),
            intArrayOf(SET_WATCHER, SET_FROST), intArrayOf(SET_GALE, SET_EMBER),
            intArrayOf(SET_GALE, SET_FROST), intArrayOf(SET_EMBER, SET_FROST))
        val RESONANCE_NAMES = arrayOf("巡风壁垒", "熔心守望", "霜心守望", "疾火", "霜风", "霜火")
        val RESONANCE_DESC = arrayOf(
            "受击减伤 +4%", "伤害 +4%", "药水回复效果 +15%",
            "暴击率 +4%", "移速 +3%", "金币 +10%")
        const val RES_WATCHER_GALE_DR = 0.04f      // 巡风壁垒：受击减伤 +4%（定值抵扣后独立乘区）
        const val RES_WATCHER_EMBER_DMG = 1.04f    // 熔心守望：伤害 ×1.04
        const val RES_WATCHER_FROST_POTION = 1.15f // 霜心守望：药水回复 ×1.15
        const val RES_GALE_EMBER_CRIT = 4f         // 疾火：暴击 +4pt
        const val RES_GALE_FROST_SPEED = 1.03f     // 霜风：移速 ×1.03
        const val RES_EMBER_FROST_GOLD = 1.10f     // 霜火：金币 ×1.10
        // ---- v2.8：防具锻造（崔三娘「强化防具」，与武器开刃分开计级计价、共用 forgeFree）----
        const val ARMOR_FORGE_MAX = 3          // 每件最高强化 +3
        const val ARMOR_FORGE_DEF_FRAC = 0.12f // 每级 +基础防御的 12%（取整、每级至少 +1；见 ArmorPiece.forgeDefBonus）
        /** 防具强化价带（下标 = 当前强化等级 → 下一级价）：基价 + 品质 ×20。
         *  稀有件三级共 75+100+140 = 315，与武器开刃 50/90/150（共 290）同带、四件分开计价。 */
        val ARMOR_FORGE_PRICES = intArrayOf(35, 60, 100)
        // 副词条池（量级锚点：单件不得盖过天赋/改装件——传说伤害 +8% < 增幅线圈 +18%，
        // 暴击 +6pt < 鹰眼镜片 +8pt，移速 +5% < 疾行配重 +6%，生命 +16 ≈ 局外体魄 4 级）
        const val AFF_ARMOR_HP = 0; const val AFF_ARMOR_SPEED = 1; const val AFF_ARMOR_CRIT = 2
        const val AFF_ARMOR_DMG = 3; const val AFF_ARMOR_GOLD = 4; const val AFF_ARMOR_XP = 5
        val ARMOR_AFF_NAMES = arrayOf("生命", "疾行", "鹰眼", "蛮力", "贪婪", "博学")
        /** 副词条数值表 [词条][品质]（0/1 档占位：普通无词条、优秀按稀有档 ×0.75 取值）。 */
        val ARMOR_AFF_VAL = arrayOf(
            intArrayOf(0, 0, 8, 12, 16),    // 生命上限 +
            intArrayOf(0, 0, 3, 4, 5),      // 移速 +%
            intArrayOf(0, 0, 3, 4, 6),      // 暴击 +pt
            intArrayOf(0, 0, 4, 6, 8),      // 伤害 +%
            intArrayOf(0, 0, 8, 12, 16),    // 金币 +%
            intArrayOf(0, 0, 8, 12, 16)     // 经验 +%
        )
        val ARMOR_NAME_PREFIX = arrayOf(
            arrayOf("锈铁", "粗布", "旧皮", "补丁"),
            arrayOf("精铁", "硬皮", "守备", "巡夜"),
            arrayOf("望哨", "精钢", "夜巡", "沉岩"),   // v2.8：「守望者」已是套装名，无套装件不再借它作普通前缀，防与真套装件混淆
            arrayOf("龙鳞", "秘银", "破晓", "焰心"),
            arrayOf("圣光", "不朽", "天穹", "龙王")
        )
        val ARMOR_NAME_NOUN = arrayOf(
            arrayOf("盔", "面甲", "头环", "兜帽"),
            arrayOf("胸甲", "铠甲", "护心甲", "战袍"),
            arrayOf("护腿", "腿甲", "胫甲", "战裙"),
            arrayOf("战靴", "长靴", "步靴", "铁履")
        )
        /** 单件防御公式：整套预算按层线性长，乘槽位权重与品质倍率，四舍五入、下限 1。
         *  稀有一套：5 层 = 1/2/1/1 共 5；10 层 = 2/3/2/1 共 8；15 层 = 2/4/2/1 共 9；20 层 = 3/5/3/2 共 13。 */
        fun armorPieceDef(slot: Int, rarity: Int, genFloor: Int): Int =
            max(1, ((ARMOR_DEF_BASE + ARMOR_DEF_PER_FLOOR * genFloor) *
                SLOT_WEIGHT[slot] * ARMOR_RARITY_DEF_MUL[rarity]).roundToInt())
        /** 名字由字段确定性派生（同件在存档往返/商店/地面各处显示恒一致，不另存名字）。
         *  v2.8：有套装的件由套装名承担主题词（「稀有·守望者胸甲」），名词仍走同哈希派生；
         *  无套装件沿用 v2.7 的品质前缀 × 槽位名词规则，逐名不变。 */
        fun armorBaseName(slot: Int, rarity: Int, def: Int, genFloor: Int, setId: Int = -1): String {
            val prefixes = ARMOR_NAME_PREFIX[rarity]
            val nouns = ARMOR_NAME_NOUN[slot]
            val h = def * 31 + genFloor * 7 + slot * 13
            val noun = nouns[(h / prefixes.size) % nouns.size]
            return if (setId >= 0) SET_NAMES[setId] + noun else prefixes[h % prefixes.size] + noun
        }
        fun armorAffixText(id: Int, v: Int): String = when (id) {
            AFF_ARMOR_HP -> "生命上限 +$v"
            AFF_ARMOR_SPEED -> "移速 +$v%"
            AFF_ARMOR_CRIT -> "暴击 +$v"
            AFF_ARMOR_DMG -> "伤害 +$v%"
            AFF_ARMOR_GOLD -> "金币 +$v%"
            else -> "经验 +$v%"
        }
        /** v3.14：百分比文案（入参已是百分数值，如 12.8 表示 12.8%）：整数不带小数，
         *  否则最多两位小数（5.6 / 8 / 12.8 / 0.84）。 */
        fun pctText(p: Float): String {
            val r = (p * 100f).roundToInt() / 100f
            return if (r == r.toInt().toFloat()) r.toInt().toString()
            else String.format(java.util.Locale.US, "%.2f", r).trimEnd('0').trimEnd('.')
        }
        /** v3.14：武器词条效果文案（带本武器品质档的实际数值，与 effAffix* 结算同源；
         *  Weapon.describe 与铁匠洗练节点共用）。无词条返回空串。 */
        fun weaponAffixText(w: Weapon): String {
            if (w.affix !in WAFF_NAMES.indices) return ""
            val t = WAFF_TIER_MUL[w.rarity]
            return when (w.affix) {
                WAFF_SHARP -> "伤害 +${pctText(WAFF_SHARP_DMG * t * 100f)}%"
                WAFF_SWIFT -> "攻速 +${pctText(WAFF_SWIFT_RATE * t * 100f)}%"
                WAFF_EAGLE -> "暴击率 +${pctText(WAFF_EAGLE_CRIT * t)}%"
                WAFF_HEAVY -> "伤害 +${pctText(WAFF_HEAVY_DMG * t * 100f)}% · 攻速 −${pctText(WAFF_HEAVY_RATE * t * 100f)}%"
                WAFF_LEECH -> "吸血 +${pctText(WAFF_LEECH_RATE * t * 100f)}%"
                WAFF_LIGHT -> "移速 +${pctText(WAFF_LIGHT_SPEED * t * 100f)}%"
                WAFF_SLAYER -> "对精英/Boss 伤害 +${pctText(WAFF_SLAYER_DMG * t * 100f)}%"
                WAFF_ECHO -> "击杀 ${pctText(WAFF_ECHO_CHANCE * t * 100f)}% 概率返还技能冷却 ${WAFF_ECHO_REFUND.toInt()} 秒"
                else -> ""
            }
        }
        // ---- v2.1：局外成长（残响 + 六系永久强化）----
        // 定位「温和的长期积累」：每局结算发局外货币「残响」，在开始画面花残响升六系永久强化。
        // 强化等级与残响余额存 SharedPreferences（键 meta_shards / meta_lv_0..5，归 MainActivity 管），
        // 不进游戏存档（存档仍 v9）；开局/读档时 MainActivity 把等级快照写进 Game.metaLv，
        // 各效果走既有结算漏斗作独立乘区/加项，与难度/天赋/锻造/改装件互不重复计算。
        // 全 0 级时所有漏斗倍率 =1、加项 =0，与 v2.0.0 行为逐值一致。
        const val META_HP = 0        // 体魄：生命上限 +4/级（满 +20）——newRun 时烘入 maxHp
        const val META_DMG = 1       // 锋刃：伤害 +3%/级（满 +15%，weaponHitDamage 独立乘区）
        const val META_SPEED = 2     // 疾步：移速 +2%/级（满 +10%，playerSpeed 独立乘区）
        const val META_GREED = 3     // 贪婪：金币 +5%/级（满 +25%，addGold 漏斗）
        const val META_XP = 4        // 底蕴：经验 +5%/级（满 +25%，gainXp 漏斗）
        const val META_CRIT = 5      // 慧眼：暴击率 +1.5pt/级（满 +7.5pt，effCritChance 加项，与鹰眼镜片 +8pt 直接相加）
        val META_NAMES = arrayOf("体魄", "锋刃", "疾步", "贪婪", "底蕴", "慧眼")
        val META_MAX_LV = 5
        /** 升级成本：下标 = 当前等级（升到下一级的价），六系同表；六系全满总耗 6×525=3150 残响（v4.64 加难）。升第4/5级另有层数门槛（MainActivity 残响页判定，已解锁不回收）。 */
        val META_COSTS = intArrayOf(30, 55, 90, 140, 210)   // v4.64 天赋加难（用户指定）：20/35/55/80/110→30/55/90/140/210（+50%/+57%/+64%/+75%/+91%，一系300→525、六系1800→3150 +75%）；已解锁不回收
        // ---- v3.9：四维属性（暗黑式，本局内成长，与天赋/局外成长三条线分开）----
        // 升级每级 +3 点，暂停菜单「属性」面板随时分配；各维走既有结算漏斗作独立
        // 乘区/加项（力量→weaponHitDamage、体魄→maxHp delta 烘焙、敏捷→effCritChance
        // 加项 + playerSpeed 乘区、灵巧→effRateMul 乘区 + rollCdMul 乘区），全 0 点时
        // 所有漏斗逐值不变。整局量，入存档 v14 尾部 parts[28]（四维点数 + 未分配点数）。
        const val ATTR_STR = 0   // 力量：武器伤害 +2%/点
        const val ATTR_VIT = 1   // 体魄：生命上限 +5/点（delta 烘焙，口径同防具生命词条）
        const val ATTR_AGI = 2   // 敏捷：暴击 +0.8pt/点 + 移速 +0.5%/点
        const val ATTR_DEX = 3   // 灵巧：攻速 +1.5%/点 + 翻滚冷却 −1%/点
        val ATTR_NAMES = arrayOf("力量", "体魄", "敏捷", "灵巧")
        val ATTR_PER_TEXT = arrayOf("武器伤害 +2%", "生命上限 +5", "暴击 +0.8 · 移速 +0.5%", "攻速 +1.5% · 翻滚冷却 −1%")
        const val ATTR_POINTS_PER_LEVEL = 3
        const val ATTR_STR_PER = 0.02f
        const val ATTR_VIT_HP = 5
        const val ATTR_AGI_CRIT_PER = 0.8f
        const val ATTR_AGI_SPEED_PER = 0.005f
        const val ATTR_DEX_RATE_PER = 0.015f
        const val ATTR_DEX_ROLL_PER = 0.01f
        /** 翻滚冷却总下限：rollCdMul 的最终值不低于原值的 60%（灵巧/踏风步/疾风套装叠满时兜底）。 */
        const val ATTR_ROLL_CD_FLOOR = 0.6f
        /** 铁匠洗点价格（金币）：已分配点数全退回未分配池；委托 forgeFree 不适用于洗点。 */
        const val RESPEC_PRICE = 100
        // ---- v3.9：背包（槽位式，学元气骑士/死亡细胞）----
        /** 背包容量（格）：只存武器与防具，整局量，入存档 v14 尾部 parts[29]。 */
        const val BACKPACK_CAP = 12
        // ---- v4.3：天赋重抽 + 封印（学吸血鬼幸存者）----
        /** 重抽首抽价格（金币）：同一 draft 内每次 +DRAFT_REROLL_STEP，换一张新 draft 重置计价。 */
        const val DRAFT_REROLL_BASE = 30
        const val DRAFT_REROLL_STEP = 20
        /** 封印额度：每局 3 次、免费；封印集入存档尾部 parts[36]，新局清零。 */
        const val SEAL_LIMIT = 3
        /** 重抽价格纯函数：第 count 次重抽（count 从 0 起）= 30/50/70… */
        fun draftRerollPrice(count: Int): Int = DRAFT_REROLL_BASE + DRAFT_REROLL_STEP * count
        // ---- v4.3：副武器快速切换（学死亡细胞双武器）----
        /** 快切冷却（秒）：切换瞬间起算，局内时间（暂停不计，与翻滚 CD 同口径）。 */
        const val SUB_SWAP_CD = 0.85f   // v4.66：1.0→0.85（-15%，双持轮换披露）
        // ---- v4.66：双持轮换「切入一击」+ 近战挡弹幕（元气骑士借鉴批，评审团清单轮 A+C2）----
        /** 切入一击窗口（秒）：快切后此窗口内首个攻击动作伤害 ×SWAP_STRIKE_MUL，只吃一次。 */
        const val SWAP_STRIKE_WINDOW = 2.0f
        /** 切入一击伤害乘区（+12%，单项披露；与切清攻击间隔叠加为操作收益非常驻）。 */
        const val SWAP_STRIKE_MUL = 1.12f
        /** 切入一击内冷却（秒，MiMo 清单轮防旋转吃满）：触发后此期间再切不刷新窗口，
         *  把 +12% 压成节奏爆发而非常驻（组合披露：CD-15%×首击+12%×清间隔，内冷 3 秒封顶）。 */
        const val SWAP_STRIKE_ICD = 4.0f   // v4.66 复评修复轮：3→4 秒，压慢武器准常驻
        /** 挡弹回能：每击落一发敌弹 +2 能量（能量上限 100），每秒共享封顶 +6
         *  （复评修复轮：原单次挥砍封顶被快武器刷成 +60% 能量收入，改每秒封顶）。 */
        const val PARRY_ENERGY_PER = 2f
        const val PARRY_ENERGY_CAP = 6f
        /** 单次挥砍击落上限（复评修复轮 MiniMax/DeepSeek：只封回能不封击落数，
         *  密集弹幕会被整片清空；取最近 4 发，其余穿过）。 */
        const val PARRY_MAX_PER_SWING = 4
        const val META_VICTORY_BONUS = 50   // 主线通关的残响奖励
        /** 本局残响结算公式：最深层 ×2 + 击杀 ÷5（向下取整）+ 主线通关 50。
         *  v3.2：噩梦难度在总公式后乘 ×1.5（+50%）——diff 由 MainActivity 结算点传入
         *  game.difficulty（每日强制普通、天然不吃加成），无尽/主线同口径。 */
        fun shardsForRun(floor: Int, kills: Int, victory: Boolean, diff: Int = DIFF_NORMAL, ng: Int = 0,
                         contract: Int = CONTRACT_NONE, weeklyRule: Int = -1,
                         factorMask: Int = 0, factorPoints: Int = -1): Int {
            val base = floor * 2 + kills / 5 + if (victory) META_VICTORY_BONUS else 0
            // v3.3：NG 乘区与难度乘区并列相乘（ng 由 MainActivity 结算点传入 game.ngLevel；
            // 非主线局 ngLevel 恒 0、天然不吃，无尽同口径）
            // v3.26：契约乘区再并列（contract 由结算点传入 game.contractId；只有血税
            // 契约 ×1.5，其余契约与无契约恒 1.0、逐值不变，见 contractShardsMul）
            // v4.9：每周脆皮英雄乘区再并列（weeklyRule 由结算点传入 game.weeklyRuleId()；
            // 只有脆皮周 ×1.5，其余周与非每周局恒 1.0、逐值不变，见 weeklyShardsMul）
            // v4.67：因子奖励倍率再并列（无因子恒 1.0 逐值不变）
            return (base * diffShardsMul(diff) * ngShardsMul(ng) * contractShardsMul(contract) *
                weeklyShardsMul(weeklyRule) * factorRewardMulOf(factorMask, factorPoints)).roundToInt()
        }
        /** v3.3：残响的 NG 乘区——每级 +25%（ng=0 时 ×1.0，旧口径逐值不变）。 */
        fun ngShardsMul(ng: Int): Float = 1f + NG_SHARDS_PER_LV * ng
        /** v2.9：连战残响公式——已击杀 Boss 数 ×15 + 击杀 ÷5（与 shardsForRun 同口径的击杀项）。
         *  v3.2：噩梦乘区与 shardsForRun 共用 diffShardsMul，连战同口径。 */
        fun shardsForRush(bosses: Int, kills: Int, diff: Int = DIFF_NORMAL): Int =
            ((bosses * RUSH_SHARDS_PER_BOSS + kills / 5) * diffShardsMul(diff)).roundToInt()
        /** v4.88：竞技场残响公式——到达波次 ×2 + 击杀 ÷5（击杀项与连战/通用
         *  同口径；波次项低于连战 Boss×15，波间另有金币/回血/天赋回报）。 */
        fun shardsForArena(wave: Int, kills: Int, diff: Int = DIFF_NORMAL): Int =
            ((wave.coerceAtLeast(0) * ArenaLogic.SHARDS_PER_WAVE + kills / 5) * diffShardsMul(diff)).roundToInt()
        /** v4.53：残响难度乘区收口 DifficultyLogic（困难 1.0→1.15 / 噩梦 1.5→1.7，
         *  简单/普通逐值不变；连战同口径）。 */
        fun diffShardsMul(diff: Int): Float = DifficultyLogic.shards(diff)

        // ---- v4.0：深渊远征（MODE_ABYSS）规则定版 ----
        // 远征残响与普通残响分开计：局内靠击杀/开箱累积（挂 killMonster 与 openChest
        // 两个现行收口，只在远征模式生效），不直接进 meta_shards；只在「存入撤离」或
        // 「战死结算」时经 expeditionPayout 一次性换成普通残响（recordRunEnd 发放）。
        const val EXP_SHARDS_KILL = 1      // 普通怪击杀
        const val EXP_SHARDS_ELITE = 3     // 精英击杀（整额，不与普通击杀叠加）
        const val EXP_SHARDS_BOSS = 15     // Boss 击杀（整额）
        const val EXP_SHARDS_CHEST = 4     // 开任意宝箱
        const val EXP_CHOICE_EVERY = 5     // 每潜 5 层（到达 5/10/15…层）弹一次抉择
        const val EXP_TIER_PER = 0.25f     // 每选一次「继续深入」，未存部分结算倍率 +25%
        const val EXP_MULT_CAP = 3.0f      // 倍率上限 ×3.0（第 45 层抉择后触顶）
        const val EXP_DEATH_KEEP = 0.30f   // 战死时未存远征残响只带回 30%（不吃倍率，风险不随深度稀释）
        /** 未存残响的当前结算倍率（纯函数）：1 + 0.25×已深入档数，封顶 ×3.0。 */
        fun expeditionMultOf(tier: Int): Float =
            min(EXP_MULT_CAP, 1f + EXP_TIER_PER * tier.coerceAtLeast(0))
        /** 倍率展示文案（纯函数）：整数倍显整数，其余两位小数去尾零（×1.25 / ×1.5 / ×2.75）。 */
        fun expeditionMultLabelOf(tier: Int): String {
            val m = expeditionMultOf(tier)
            if (m == m.toInt().toFloat()) return m.toInt().toString()
            val cents = (m * 100).roundToInt()
            return "${cents / 100}.${(cents % 100).toString().padStart(2, '0')}".trimEnd('0')
        }
        /** 存入撤离的带回量（纯函数）：未存 × 倍率，再并列契约残响乘区（血税 ×1.5，
         *  与 shardsForRun 同口径——远征结算即本局的残响结算）。 */
        fun expeditionWithdrawOf(unbanked: Int, tier: Int, contract: Int = CONTRACT_NONE,
                                 factorMask: Int = 0, factorPoints: Int = -1): Int =
            (unbanked * expeditionMultOf(tier) * contractShardsMul(contract) *
                factorRewardMulOf(factorMask, factorPoints)).roundToInt()
        /** 战死带回量（纯函数）：未存 × 30% 向下取整，再并列契约残响乘区（同上）。 */
        fun expeditionDeathOf(unbanked: Int, contract: Int = CONTRACT_NONE,
                              factorMask: Int = 0, factorPoints: Int = -1): Int =
            (unbanked * EXP_DEATH_KEEP * contractShardsMul(contract) *
                factorRewardMulOf(factorMask, factorPoints)).toInt()

        // ---- v3.4：战绩统计（纯函数层；计数存 prefs 的 stats_* 键归 MainActivity，不进游戏存档） ----
        /** 战绩数字格式：千分位（如 12,345）。 */
        fun fmtNum(n: Int): String {
            val neg = n < 0
            val digits = kotlin.math.abs(n.toLong()).toString()
            val sb = StringBuilder()
            for (i in digits.indices) {
                if (i > 0 && (digits.length - i) % 3 == 0) sb.append(',')
                sb.append(digits[i])
            }
            return if (neg) "-$sb" else sb.toString()
        }

        /** v3.4：单局结算累加（纯函数）——MainActivity 只在 recordRunEnd 的 freshRun 防重
         *  口径下调用一次；victory 时死亡不计。残响传本局实际发放量（与残响防重同口径）。 */
        fun accumulateRunTotals(cur: RunTotals, goldEarned: Int, shardsEarned: Int, victory: Boolean): RunTotals =
            RunTotals(cur.runs + 1, cur.gold + goldEarned, cur.shards + shardsEarned,
                cur.deaths + if (victory) 0 else 1)

        /** v3.4：每日终身最佳播种（纯函数）——旧版只有 daily_best_floor_<日期> /
         *  daily_best_kills_<日期> 按日期键，扫全部键取最大值与现值合并。MainActivity 的
         *  seedStatsIfNeeded 把 prefs.all 传入；重复调用结果不变（幂等，配标记双保险）。 */
        fun dailyBestSeed(scan: Map<String, Any?>, curFloor: Int, curKills: Int): Pair<Int, Int> {
            var f = curFloor
            var k = curKills
            for ((key, v) in scan) {
                if (v !is Int) continue
                if (key.startsWith("daily_best_floor_")) f = maxOf(f, v)
                if (key.startsWith("daily_best_kills_")) k = maxOf(k, v)
            }
            return f to k
        }

        /** v3.4：已通关的最高 NG 周目——ng_max_unlocked = k 蕴含已通关 NG+(k-1)
         *  （通关 NG+n 才解锁 NG+(n+1)），故最高通关 = k-1（0 = 只通过普通周目）；
         *  k = 0（从未通关主线）返回 -1。 */
        fun highestNgCleared(maxUnlocked: Int): Int = maxUnlocked - 1

        /** v3.4：战绩页组装（纯函数）——入参 CareerInput 由 MainActivity 从 prefs 各权威键
         *  现读后传入（击杀/通关/试炼/事件读 ach_* 累计键 = v2.5 起的真实历史，模式最佳读
         *  现行纪录键，runs/floors/gold/shards/deaths 读 stats_* = v3.4 起算，dailyBestFloor
         *  读 stats_daily_best_floor = 播种对齐 + 逐局维护）。结果 CareerView：overview =
         *  生涯总览（标签→已格式化值），modeLines = 各模式最佳（标签→一行文案）；无记录的
         *  模式显「—」而非 0（防误导），总览的 0 是真 0、直显——口径分离在此一处收口。 */
        fun assembleCareer(inp: CareerInput): CareerView {
            val overview = listOf(
                "总对局" to fmtNum(inp.runs),
                "总击杀" to fmtNum(inp.killsTotal),
                "总下楼层" to fmtNum(inp.floors),
                "总赚金" to fmtNum(inp.gold),
                "总获得残响" to fmtNum(inp.shards),
                "主线通关" to fmtNum(inp.winsTotal),
                "死亡次数" to fmtNum(inp.deaths),
                "试炼层通关" to fmtNum(inp.trialsTotal),
                "事件抉择" to fmtNum(inp.eventsTotal),
                "成就" to "${inp.achUnlocked}/${inp.achTotal}",
                "图鉴" to "${inp.codexGot}/${inp.codexTotal}"
            )
            val lines = ArrayList<Pair<String, String>>()
            for (d in DIFF_NAMES.indices) {
                val deepest = inp.storyDeepest.getOrElse(d) { 0 }
                val kills = inp.storyKills.getOrElse(d) { 0 }
                val wins = inp.storyWins.getOrElse(d) { 0 }
                lines.add(DIFF_NAMES[d] to if (deepest <= 0) "—"
                    else "到达第 $deepest 层 · 单局击杀 ${fmtNum(kills)}" +
                        if (wins > 0) " · 通关 $wins 次" else "")
            }
            lines.add("无尽模式" to if (inp.endlessDeepest <= 0) "—"
                else "到达第 ${inp.endlessDeepest} 层 · 单局击杀 ${fmtNum(inp.endlessKills)}")
            lines.add("Boss 连战" to if (inp.rushRound <= 0) "—"
                else "撑到第 ${inp.rushRound} 轮 · 单局击杀 ${fmtNum(inp.rushKills)}")
            val dailyParts = ArrayList<String>()
            if (inp.dailyBestFloor > 0) dailyParts.add("最佳第 ${inp.dailyBestFloor} 层")
            if (inp.dailyStreak > 0) dailyParts.add("连签 ${inp.dailyStreak} 天")
            if (inp.dailyClears > 0) dailyParts.add("累计通关 ${inp.dailyClears} 次")
            lines.add("每日挑战" to if (dailyParts.isEmpty()) "—" else dailyParts.joinToString(" · "))
            lines.add("深渊远征" to if (inp.abyssDeepest <= 0) "—"
                else "到达第 ${inp.abyssDeepest} 层 · 远征 ${inp.abyssRuns} 趟 · 累计带回 ${fmtNum(inp.abyssShards)} 残响")
            val hc = highestNgCleared(inp.ngMaxUnlocked)
            lines.add("新周目" to if (inp.ngMaxUnlocked <= 0) "—"
                else "已解锁 NG+${inp.ngMaxUnlocked} · 最高通关 " +
                    if (hc >= 1) "NG+$hc" else "普通周目")
            return CareerView(overview, lines)
        }

        // ---- v3.7：结算页升级（死因与本局高光；纯函数层，计数与字段在 Game 实例侧，
        // 全是瞬时量、不入存档；MainActivity 的 showEndDialog 消费） ----
        /** 死因来源里怪物的主显标签：怪名 +（精英·首词缀）；Boss 与普通怪只给名字。
         *  「主显」= AFX_NAMES 顺序里的第一个词缀（与 Monster.name 的全词缀罗列区分，
         *  死因行只报最要紧的那个）。 */
        fun monsterLabel(m: Monster): String {
            if (m.isEcho) return "魔王回声"   // v3.17：分身的扇射致死归属写「魔王回声」
            val base = (if (m.champion) "冠军·" else "") + MON_NAMES[m.type]   // v4.5：冠军名签
            if (m.isBoss || !m.elite) return base
            val first = AFX_NAMES.indices.firstOrNull { m.affixes and (1 shl it) != 0 }
            return if (first != null) "$base（精英·${AFX_NAMES[first]}）" else "$base（精英）"
        }

        /** 死因行组装（结算页死亡分支顶部）：「死因：第 N 层 · <来源描述>」。 */
        fun deathCauseLine(cause: String, floor: Int): String = "死因：第 $floor 层 · $cause"

        // ---- v4.41：死亡复盘（承伤账本分类/建议，纯函数；评审团清单轮3/5共识）----
        val TAKEN_CAT_NAMES = arrayOf("近战", "冲锋跳劈", "远程弹幕", "法阵", "爆炸反弹", "陷阱地形", "其他")
        /** 受击描述 -> 承伤类别（顺序即优先级：法阵/远程先于近战词，避免「镜像法阵」误归近战）。 */
        fun takenCatOf(desc: String): Int {
            // 只看动作后缀（「冲锋兽的重击」是近战，不能被怪名带偏）；无「的」时整串即动作
            val act = desc.substringAfterLast("的", desc)
            return when {
                "法阵" in act -> 3
                "远程" in act || "流弹" in act || "追踪" in act -> 2 // v4.70 追踪弹单列死因、承伤仍归远程弹幕
                "爆炸" in act || "爆裂" in act || "反弹" in act -> 4
                "陷阱" in act || "地刺" in act || "毒池" in act || "激光" in act -> 5
                "冲锋" in act || "跳劈" in act || "突进" in act -> 1
                "重击" in act || "挥砍" in act || "旋风" in act -> 0
                else -> 6
            }
        }
        /** 复盘建议（纯函数）：未用药水优先，其次按承伤占比最高类给一句克制提示。 */
        fun recapAdvice(topCat: Int, topPct: Int, unusedPotions: Int): String = when {
            unusedPotions >= 1 -> "建议：倒下时还剩 $unusedPotions 瓶药水没喝——血线过半就喝，别把药水带进坟墓。"
            topCat == 2 && topPct >= 30 -> "建议：远程弹幕是主要承伤——贴墙走位、优先点杀远程怪，翻滚穿弹幕。"
            topCat == 1 && topPct >= 30 -> "建议：冲锋跳劈占比高——预警线亮起横向翻滚，别贪刀站桩。"
            topCat == 3 && topPct >= 25 -> "建议：法阵承伤高——圈亮立刻离开圈心，别在圈里开箱喝药。"
            topCat == 4 && topPct >= 25 -> "建议：爆炸反弹占比高——自爆怪残血先拉开，荆棘精英改用远程收尾。"
            topCat == 5 && topPct >= 20 -> "建议：陷阱地形磨血多——毒池地刺翻滚通过，别站着打。"
            topCat == 0 && topPct >= 40 -> "建议：近战围殴是主要承伤——拉怪到门口逐个打，别被包围。"
            else -> "建议：承伤来源分散——保持走位、药水血线过半就喝。"
        }

        // ---- v3.8：HUD 表现层纯函数（只决定「显示什么/多透明」，不碰任何玩法与生成） ----
        /** Boss 大血条的目标选择：连战模式下场上存活的 Boss 即目标（与房间无关）；
         *  其余模式只认与玩家同房的存活 Boss。无符合者返回 null（血条不显示/走淡出）。 */
        fun bossForBar(monsters: List<Monster>, playerCell: Int, rush: Boolean): Monster? =
            monsters.firstOrNull { it.isBoss && !it.isEcho && it.hp > 0 && (rush || it.roomCell == playerCell) }   // v3.17：回声分身不占大血条（只认本体）

        /** 顶栏状态标记（图标化）：试炼/层变异/祭坛祝福/血契 → 血条右侧小图标的文字。
         *  顺序固定：试炼 → 变异 → 祭坛 → 血契 → 诅咒（v3.16）；无状态返回空表（整排不占位）。
         *  v3.12：尾加连战轮间增益（rushBuff = 本轮生效中的增益 id，0 = 无）——增益只活一轮、
         *  轮内常显提醒；待生效增益不在此显示（间歇对话框商店页里已明示）。 */
        fun hudBadgeTexts(trial: Boolean, mutation: Int, altar: Boolean, pact: Boolean,
                          rushBuff: Int = RUSH_BUFF_NONE,
                          bonds: List<Int> = emptyList(),
                          rageSec: Int = 0, shieldHp: Int = 0,
                          curse: Boolean = false,
                          challengeSec: Int = 0, challengeWave: Int = 0): List<String> {
            val out = ArrayList<String>(8)
            if (trial) out.add("⚔试炼")
            if (mutation in 1 until MUT_BADGE.size) out.add(MUT_BADGE[mutation])
            if (altar) out.add("✨祭坛")
            if (pact) out.add("🩸血契")
            if (curse) out.add("💀诅咒")   // v3.16：本层诅咒生效中（本层量，现算传入）
            // v4.5：挑战房倒计时（进行中才传正秒数；排在诅咒后、连战增益前——限时信息优先读）
            if (challengeSec > 0) out.add("⏳挑战 ${challengeSec}s·第${challengeWave}波")
            if (rushBuff in RUSH_BUFF_RAGE..RUSH_BUFF_TOUGH) out.add(RUSH_BUFF_BADGES[rushBuff])
            // v3.15：药剂增益——狂暴带剩余秒数、护盾带当前护盾量（均为瞬时量，现算传入）
            if (rageSec > 0) out.add("🔥狂暴 ${rageSec}s")
            if (shieldHp > 0) out.add("🛡护盾 $shieldHp")
            for (b in bonds) if (b in BOND_BADGES.indices) out.add(BOND_BADGES[b])   // v3.13：已激活羁绊
            return out
        }

        // ---- v3.13：天赋羁绊纯函数（talents 列表进、结果出；羁绊是现算量，不存档不掷随机） ----
        /** 某系已持 distinct 天赋数（同天赋叠层只计 1）。 */
        fun bondCountOf(talents: List<Int>, bond: Int): Int =
            talents.distinct().count { it in TALENT_BOND.indices && TALENT_BOND[it] == bond }

        fun bondActiveOf(talents: List<Int>, bond: Int): Boolean = bondCountOf(talents, bond) >= BOND_NEED

        /** 选这张卡是否正好集齐其系羁绊（未持有过该天赋且该系已持 NEED−1 种）。
         *  v4.8：专属天赋系别 -1 不计羁绊，恒不触发临界（守卫防 -1 计数误判）。 */
        fun bondWouldActivate(talents: List<Int>, talentId: Int): Boolean =
            talentId in TALENT_BOND.indices && TALENT_BOND[talentId] >= 0 && talentId !in talents &&
                bondCountOf(talents, TALENT_BOND[talentId]) == BOND_NEED - 1

        /** draft 卡羁绊行：「狂战系 · 已持 2/3」；临界时追加提示；已激活显示激活态。
         *  v4.8：专属天赋（系别 -1）显示角色专属行，不进羁绊口径。 */
        fun bondCardLine(talents: List<Int>, talentId: Int): String {
            if (talentId !in TALENT_BOND.indices) return ""
            val bond = TALENT_BOND[talentId]
            if (bond < 0) return "${CHAR_NAMES[TALENT_CHAR[talentId]]}专属 · 不计羁绊"
            val n = bondCountOf(talents, bond)
            return when {
                n >= BOND_NEED -> "${BOND_NAMES[bond]}系 · 羁绊已激活"
                bondWouldActivate(talents, talentId) ->
                    "${BOND_NAMES[bond]}系 · 已持 $n/$BOND_NEED · 选它激活羁绊！"
                else -> "${BOND_NAMES[bond]}系 · 已持 $n/$BOND_NEED"
            }
        }

        /** 三系进度汇总（暂停菜单天赋面板/结算用）：「狂战 3✓ · 坚韧 1 · 疾风 2」。 */
        fun bondProgressLine(talents: List<Int>): String =
            BOND_NAMES.indices.joinToString(" · ") { b ->
                val n = bondCountOf(talents, b)
                "${BOND_NAMES[b]} $n" + if (n >= BOND_NEED) "✓" else ""
            }

        /** 顶栏闲置淡出目标系数：无操作/无受伤达到 3 秒后降到 0.55，否则 1.0。
         *  （血条/蓝条本体的 ≥0.85 下限在 MainActivity 应用 alpha 时另行钳制。） */
        fun hudFadeTarget(idleMs: Long): Float = if (idleMs >= 3000L) 0.55f else 1f

        /** 委托浮现提示的可见窗口：出现后 4 秒内可见（进度变化会重新计时）。 */
        fun questToastVisible(elapsedMs: Long): Boolean = elapsedMs in 0L until 4000L

        /** 本局用时格式：毫秒 → m:ss（分钟不封顶，如 75:20）。 */
        fun fmtRunTime(ms: Long): String {
            val sec = (ms / 1000).coerceAtLeast(0)
            return "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
        }

        /** 本局高光组装（纯函数）：到达层/击杀/金币结算页既有行已展示，此处不重复。 */
        fun runHighlightLines(eliteKills: Int, bossKills: Int, chestsOpened: Int,
                              potionsDrunk: Int, eventsUsed: Int, elapsedMs: Long,
                              talentNames: List<String>,
                              bondNames: List<String> = emptyList(),
                              maxCombo: Int = 0, perfectDodges: Int = 0): List<String> {
            val lines = ArrayList<String>()
            lines.add("精英击杀 $eliteKills · Boss 击杀 $bossKills" +
                (if (maxCombo > 0) " · 最高连击 $maxCombo" else "") +
                (if (perfectDodges > 0) " · 完美闪避 $perfectDodges" else ""))
            lines.add("开箱 $chestsOpened · 喝药 $potionsDrunk · 事件 $eventsUsed")
            lines.add("本局用时 ${fmtRunTime(elapsedMs)}")
            if (talentNames.isNotEmpty()) lines.add("天赋：${talentNames.joinToString("、")}" +
                if (bondNames.isNotEmpty()) " · 羁绊：${bondNames.joinToString("、")}" else "")
            return lines
        }

        // ---- v4.2：连击 + 结算评级 ----
        const val COMBO_WINDOW = 4.0f        // v4.35 评审团：3.0→4.0 断连更宽容        // 连击窗口（秒）：每次击杀刷新，耗尽清零
        const val COMBO_SHOW_AT = 5          // HUD 连击数显示门槛
        val COMBO_MILESTONES = intArrayOf(10, 25, 50)
        /** v4.59：距下一连击里程碑还差几杀（已过 50 档返回 -1，HUD 不再提示）。 */
        fun comboToNextMilestone(combo: Int): Int {
            for (m in COMBO_MILESTONES) if (combo < m) return m - combo
            return -1
        }
        /** v4.59：里程碑飘字（满能量不误报「+6」，部分封顶报实际到账）。 */
        fun comboMilestoneText(combo: Int, energyBefore: Float): String {
            val gained = min(6f, MAX_ENERGY - energyBefore)
            return if (gained <= 0f) "🔥 $combo 连击！（能量已满）"
            else "🔥 $combo 连击！能量+" + if (gained == gained.toInt().toFloat())
                gained.toInt().toString() else String.format("%.1f", gained)
        }
        /** 结算评级分（纯函数，0..100）：深度 55 + 通关/撤离 20 + 连击上限 12
         *  （maxCombo×0.4）+ 击杀上限 8（kills×0.04）+ 通关速度上限 5（每 10 分钟扣 1）。
         *  深度口径：主线/每日 floor/20、无尽/远征 floor/30 封顶、连战 round/15 封顶
         *  （floorOrRound 由调用方按模式传层或轮）。 */
        fun runGradeScore(victory: Boolean, mode: Int, floorOrRound: Int,
                          maxCombo: Int, kills: Int, elapsedMs: Long): Int {
            val depthFrac = when (mode) {
                MODE_RUSH -> (floorOrRound / 15f).coerceIn(0f, 1f)
                MODE_ARENA -> (floorOrRound / 12f).coerceIn(0f, 1f)   // v4.88：竞技场波次/12 封顶
                MODE_ENDLESS, MODE_ABYSS -> (floorOrRound / 30f).coerceIn(0f, 1f)
                else -> (floorOrRound / 20f).coerceIn(0f, 1f)
            }
            val timeBonus = if (victory) max(0f, 5f - elapsedMs / 600000f) else 0f
            val raw = depthFrac * 55f + (if (victory) 20f else 0f) +
                min(12f, maxCombo * 0.4f) + min(8f, kills * 0.04f) + timeBonus
            return raw.roundToInt().coerceIn(0, 100)
        }
        /** 评级档：S ≥85 / A ≥70 / B ≥50 / 其余 C。 */
        fun runGrade(victory: Boolean, mode: Int, floorOrRound: Int,
                     maxCombo: Int, kills: Int, elapsedMs: Long): String =
            when (runGradeScore(victory, mode, floorOrRound, maxCombo, kills, elapsedMs)) {
                in 85..100 -> "S"; in 70..84 -> "A"; in 50..69 -> "B"; else -> "C"
            }

        // ---- v2.9：Boss 连战参数 ----
        // 等效层 = 8 + 轮次×2（轮 1 = 10 层强度起步）：直接喂 v1.14 的 Boss 锚点缩放
        // （bossHpScale/bossAtkBonus 改读 effFloor()），不另起一套缩放公式。
        const val RUSH_EFF_FLOOR_BASE = 8
        const val RUSH_EFF_FLOOR_PER_ROUND = 2
        const val RUSH_HEAL_FRAC = 0.30f        // 轮间回血 = 30% 最大生命（另加药水 +1）
        const val RUSH_ADD_FROM_ROUND = 3       // 精英随从自第 3 轮起有概率随 Boss 登场
        const val RUSH_ADD_CHANCE_BASE = 0.30f  // 第 3 轮 30%，每轮 +10%，封顶 80%
        const val RUSH_ADD_CHANCE_STEP = 0.10f
        const val RUSH_ADD_CHANCE_CAP = 0.80f
        const val RUSH_SHARDS_PER_BOSS = 15
        /** 精英随从出现概率（轮次函数）：3 轮前恒 0，之后线性递增封顶。 */
        fun rushAddChance(round: Int): Float =
            if (round < RUSH_ADD_FROM_ROUND) 0f
            else min(RUSH_ADD_CHANCE_CAP, RUSH_ADD_CHANCE_BASE + (round - RUSH_ADD_FROM_ROUND) * RUSH_ADD_CHANCE_STEP)
        // 兜底奖励卡：天赋池抽空时连战间歇改发这三张（伪 id，不进 talents 列表、
        // 不走 TALENT_* 表，resolveTalent 按 id 分流结算，MainActivity 弹窗按 id 分流渲染）
        const val RUSH_CARD_GOLD = 90
        const val RUSH_CARD_POTION = 91
        const val RUSH_CARD_HEAL = 92
        val RUSH_CARD_NAMES = arrayOf("金币袋", "药水箱", "圣光沐浴")
        val RUSH_CARD_DESC = arrayOf("金币 +150", "药水 +2", "生命全回复")
        const val RUSH_CARD_GOLD_AMOUNT = 150
        const val RUSH_CARD_POTION_AMOUNT = 2
        // ---- v3.12：连战轮间商店（间歇 draft 对话框内嵌商店页，选完最后一张卡才开下一轮） ----
        // 单轮增益：间歇购买时记在「待生效」，开轮瞬间转入「生效中」，只活一轮
        // （再下一轮开轮时被新待生效值覆盖、无新购即清零）。三项各走独立漏斗乘区。
        const val RUSH_BUFF_NONE = 0
        const val RUSH_BUFF_RAGE = 1    // 狂怒：武器伤害 +15%（weaponHitDamage 独立乘区）
        const val RUSH_BUFF_SWIFT = 2   // 疾风：移速 +10%（playerSpeed 独立乘区）
        const val RUSH_BUFF_TOUGH = 3   // 坚韧：受伤 ×0.90（damagePlayer 独立乘区；hurtDirectly 直伤不经此漏斗、不吃坚韧，与护甲定值抵扣同口径）
        val RUSH_BUFF_NAMES = arrayOf("", "狂怒", "疾风", "坚韧")
        val RUSH_BUFF_BADGES = arrayOf("", "🔥狂怒", "💨疾风", "🛡坚韧")   // HUD 标记排用（下标 = 增益 id）
        const val RUSH_BUFF_RAGE_MUL = 1.15f
        const val RUSH_BUFF_SWIFT_MUL = 1.10f
        const val RUSH_BUFF_TOUGH_MUL = 0.90f
        // 货架基础价（实价按轮次涨，见 rushShopPrice）；限购：沐浴每间歇 1 次、改装每间歇 2 件、增益每间歇 1 种
        const val RUSH_SHOP_POTION_BASE = 50
        const val RUSH_SHOP_BATH_BASE = 200
        const val RUSH_SHOP_REVIVE_BASE = 800
        const val RUSH_SHOP_MOD_BASE = 250
        const val RUSH_SHOP_BUFF_BASE = 150
        const val RUSH_SHOP_MOD_LIMIT = 2
        const val RUSH_SHOP_PRICE_STEP = 0.04f   // 每轮 +4%
        /** 轮间商店实价 = 基础价 ×(1 + 4%×(轮次−1))，取整到 5、下限 5。纯公式、不掷随机。 */
        fun rushShopPrice(base: Int, round: Int): Int {
            val raw = base * (1f + RUSH_SHOP_PRICE_STEP * (round - 1).coerceAtLeast(0))
            return (kotlin.math.round(raw / 5f) * 5).toInt().coerceAtLeast(5)
        }
        fun metaHpBonus(lv: Int): Int = 4 * lv
        fun metaDmgMul(lv: Int): Float = 1f + 0.03f * lv
        fun metaSpeedMul(lv: Int): Float = 1f + 0.02f * lv
        fun metaGoldMul(lv: Int): Float = 1f + 0.05f * lv
        fun metaXpMul(lv: Int): Float = 1f + 0.05f * lv
        fun metaCritAdd(lv: Int): Float = 1.5f * lv
        /** 面板用：某系升到第 lv 级的累计效果文案（lv=0 为「—」）。 */
        fun metaEffectText(sys: Int, lv: Int): String = when (sys) {
            META_HP -> if (lv == 0) "生命上限 +0" else "生命上限 +${metaHpBonus(lv)}"
            META_DMG -> "伤害 +${3 * lv}%"
            META_SPEED -> "移速 +${2 * lv}%"
            META_GREED -> "金币获取 +${5 * lv}%"
            META_XP -> "经验获取 +${5 * lv}%"
            else -> "暴击率 +${(1.5f * lv).let { if (it % 1f == 0f) it.toInt().toString() else it.toString() }}%"
        }
        val RARITY_NAMES = arrayOf("普通", "优秀", "稀有", "史诗", "传说")
        val RARITY_COLORS = intArrayOf(
            0xFFCCCCCC.toInt(), 0xFF6FE382.toInt(), 0xFF5EA9FF.toInt(),
            0xFFC07BFF.toInt(), 0xFFFF9E3B.toInt()
        )
        // v3.20：色盲友好备用色板（Okabe-Ito 取向：天蓝/橙/粉/亮黄，避开标准板的绿蓝紫
        // 对撞）；applyRarityPalette 把选中表逐项写回 RARITY_COLORS——全仓读点都读该
        // 数组，一处切换全局生效，不逐点改读法。
        private val RARITY_COLORS_STD = intArrayOf(
            0xFFCCCCCC.toInt(), 0xFF6FE382.toInt(), 0xFF5EA9FF.toInt(),
            0xFFC07BFF.toInt(), 0xFFFF9E3B.toInt()
        )
        private val RARITY_COLORS_CB = intArrayOf(
            0xFFCCCCCC.toInt(), 0xFF56B4E9.toInt(), 0xFFE69F00.toInt(),
            0xFFCC79A7.toInt(), 0xFFF0E442.toInt()
        )
        fun applyRarityPalette(colorblind: Boolean) {
            val src = if (colorblind) RARITY_COLORS_CB else RARITY_COLORS_STD
            for (i in src.indices) RARITY_COLORS[i] = src[i]
        }
        val RARITY_MUL = floatArrayOf(1.0f, 1.15f, 1.35f, 1.6f, 1.95f)

        val ARMOR_NAMES = arrayOf("皮甲", "锁子甲", "板甲", "龙鳞甲", "神圣铠甲")

        // 物品种类
        const val I_POTION = 0
        const val I_ARMOR = 1
        const val I_GOLD = 2
        const val I_ENERGY = 3
        const val I_HEART = 4
        const val I_WEAPON = 5
        const val I_ELIXIR = 6   // v3.15：药剂掉落物（Item.value = 药剂种类 ELIX_*；消耗品不消失，与药水同口径）
        const val MAGNET_RANGE = 1.6f   // v4.2：消耗品磁铁吸附半径（格）
        // ---- v4.6：宠物「团子」（小史莱姆，直接拥有、残响页可关；升级走残响）----
        const val PET_PICK_BASE = 2.2f      // 基础拾取半径（格）
        const val PET_PICK_PER_LV = 0.8f    // 「拾取范围」每级 +0.8 格
        const val PET_PICK_MAX_LV = 3
        const val PET_PICK_COST = 80        // 每级残响价
        const val PET_ATK_COST = 300        // 「攻击型」解锁残响价（1 级）
        const val PET_ATK_CD = 2.0f         // 吐泡泡间隔（秒）
        const val PET_ATK_RANGE = 5f        // 索敌半径（格，同房）
        const val PET_DMG_FRAC = 0.30f      // 泡泡伤害 = 当前武器单发基准 weaponHitDamage ×此
        const val PET_FOLLOW_DIST = 0.9f    // 跟随保持距离（格）
        const val PET_TELEPORT_DIST = 8f    // 超距/换层/读档瞬移回玩家身边
        // ---- v4.11：宠物进化「团团」（二段形态；前置攻击型，残响页解锁后可免费切形态）----
        // 形态即数值开关：进化形态生效时下列强化全开，切回团子形态全关（解锁本身不锁数值）。
        const val PET_EVO_COST = 400            // 「团子进化」解锁残响价（前置：攻击型已解锁）
        const val PET_EVO_PICK_BONUS = 1.0f     // 进化形态拾取半径 +1.0 格（叠加拾取范围等级）
        const val PET_EVO_DMG_FRAC = 0.45f      // 进化形态泡泡伤害 = 武器单发基准 ×45%
        const val PET_EVO_ATK_CD = 1.6f         // 进化形态吐泡泡间隔（秒）
        const val PET_EVO_SPEED_MUL = 1.15f     // 进化形态跟随速度上限 +15%
        const val PET_NAME = "团子"
        const val PET_EVO_NAME = "团团"
        // ---- v4.85：宠物二段进化分支（团团深化；前置进化解锁，600 残响二选一
        // 不可逆，局外量存 prefs pet_branch；仅进化形态生效，切回团子全关）----
        // 数值单项 ≤15%：拾光拾取半径 ×1.12 + 可吸能量/爱心；战泡泡泡伤害
        // ×1.12、间隔 ×0.94（DPS 合计约 +19.1%，披露）。不掷随机、不耗双流。
        const val PET_BRANCH_COST = 600
        const val PET_BRANCH_PICK_MUL = 1.12f    // 拾光：拾取半径乘区
        const val PET_BRANCH_DMG_MUL = 1.12f     // 战泡：泡泡伤害乘区
        const val PET_BRANCH_CD_MUL = 0.94f      // 战泡：吐泡泡间隔乘区
        val PET_BRANCH_NAMES = arrayOf("", "拾光", "战泡")
        /** v4.85：分支文案（与结算常量同源现算，百分比由常量派生不写死）。 */
        fun petBranchDesc(branch: Int): String = when (branch) {
            1 -> "拾取半径 +${((PET_BRANCH_PICK_MUL - 1f) * 100).toInt()}%，且能吸来能量/爱心"
            2 -> "泡泡伤害 +${((PET_BRANCH_DMG_MUL - 1f) * 100).toInt()}%、" +
                "间隔 −${((1f - PET_BRANCH_CD_MUL) * 100).toInt()}%"
            else -> ""
        }
        /** v4.85：分支购买判定（纯函数，残响页与自测共用）：0 可买 /
         *  1 残响不足 / 2 未进化解锁 / 3 已选分支不可改 / 4 分支非法。 */
        fun petBranchBuyCode(evoUnlocked: Boolean, current: Int, shards: Int, branch: Int): Int = when {
            branch !in 1..2 -> 4
            !evoUnlocked -> 2
            current in 1..2 -> 3
            shards < PET_BRANCH_COST -> 1
            else -> 0
        }
        // ---- v4.16：宠物主动技（携带即有，攻击型未解锁也可放；形态即技能、CD 共享）----
        const val PET_SKILL_CD = 45f            // 主动技冷却（秒，局内时间暂停不计）
        const val PET_HEAL_FRAC = 0.20f         // 团子「治愈泡泡」：回复生命上限 20%
        const val PET_HEAL_SHIELD_T = 1.5f      // 治愈泡泡附带净化护罩（无敌秒数，复用 shieldT）
        const val PET_STORM_FRAC = 1.50f        // 团团「泡泡风暴」：同房全怪 150% 武器基准伤害
        // ---- v4.50：宠物×套装羁绊（清单轮3/5共识；套装2件档激活、4件不叠加，
        // 双套2+2可同时激活两条羁绊+驯兽共鸣，与单套4件档构成取舍；全部现算
        // 读 armorPieces、零新随机、存档格式不变，脱装即回退。单项均≤15%披露）----
        const val PET_BOND_WATCHER_MUL = 1.10f  // 守望2件：主动技量×1.10（治愈20%→22%/护罩1.5→1.65s/风暴150%→165%）
        const val PET_BOND_GALE_MUL = 0.925f    // 疾风2件：泡泡间隔×0.925（2.0→1.85s/1.6→1.48s，-7.5%）
        const val PET_BOND_EMBER_MUL = 1.07f    // 熔火2件：泡泡伤害×1.07（叠熔火2件本体伤害×1.06后宠物总伤约+13.4%，留缓冲防叠乘越线）
        const val PET_BOND_FROST_CD = 40f       // 霜语2件：主动技CD 45→40s（-11.1%）
        const val PET_RESONANCE_PICK = 0.3f     // 驯兽共鸣（任一双套共鸣激活）：拾取半径+0.3格（基础2.2时+13.6%、满配5.6时+5.4%）
        val PET_BOND_DESC = arrayOf(
            "守望羁绊：宠物主动技量 +10%（治愈 22%/护罩 1.65 秒/风暴 165%）",
            "疾风羁绊：宠物泡泡间隔 −7.5%（1.85 秒/进化 1.48 秒）",
            "熔火羁绊：宠物泡泡伤害 +7%（叠熔火伤害+6%后总伤约+13.4%）",
            "霜语羁绊：宠物主动技冷却 45→40 秒")

        // ---- v3.15：药水改造（三种新药水，各自独立计数；参考元气骑士售货机式多样化） ----
        const val ELIX_BIG = 0      // 大药水：回复 70% 生命上限
        const val ELIX_RAGE = 1     // 狂暴药剂：20 秒伤害 +25% / 移速 +10%
        const val ELIX_SHIELD = 2   // 护盾药剂：得 30% 生命上限的护盾
        val ELIX_NAMES = arrayOf("大药水", "狂暴药剂", "护盾药剂")
        val ELIX_DESC = arrayOf(
            "回复 70% 生命上限（吃药剂精通/霜语加成）",
            "20 秒内武器伤害 +25%、移速 +10%（重复喝只刷新时长）",
            "获得相当于 30% 生命上限的护盾，吸收攻击伤害直到打掉（重复喝取大刷新）")
        val ELIX_CAPS = intArrayOf(4, 3, 3)   // 各自库存上限（普通药水另有 POTION_CAP_BASE 的既有口径）
        const val POTION_CAP_BASE = 9         // v3.23：普通药水基础上限（此前硬编码 9 散落各处，现收口 potionCap 现算）
        const val BIG_POTION_HEAL_FRAC = 0.70f
        const val RAGE_DURATION = 20f
        const val RAGE_DMG_MUL = 1.25f
        const val RAGE_SPEED_MUL = 1.10f
        /** 护盾量 = 生命上限 ×30%，四舍五入取整、下限 1。 */
        const val SHIELD_FRAC = 0.30f
        const val SHOP_ELIXIR_PRICE = 90 // 商店房「随机药剂」货位价（刷出时已定种类）
        // ---- v4.70：扭蛋机 + 雇佣兵随从（元气骑士借鉴批；清单轮 5/5 选 A 商店房内嵌）----
        // 扭蛋数值全披露：80 金/抽（吃 shopPrice 修正）；概率 武器25%/防具15%/随机药剂15%/
        // 材料包30%/药水+返金15%（返 24 金）；保底连续 4 抽未出武器/防具→第 5 抽必出装备
        // （武器/防具各半）；品质封顶稀有（史诗/传说不入池，守高级武器获取门槛）；落地拾取
        // 不强制换装；不限抽数。随机全走战斗流 rnd，不耗生成流。
        const val GACHA_PRICE = 80
        const val GACHA_PITY_AT = 4 // 连续未出装备达此数，下一抽必出装备
        const val GACHA_REFUND = 24 // 药水档返金（固定值防折扣循环）
        const val GACHA_RARITY_CAP = 2 // 品质封顶稀有
        // 雇佣兵数值全披露：价 120+6×等效层（吃 shopPrice）；职业按 (层-1)%3 轮换展示一种；
        // 血量=雇佣时玩家生命上限 60% 快照（下限 50），跨层不回满不成长；伤害=雇佣时武器
        // 结算快照×职业占比（剑30%/弓22%/法18%范围），不继承暴击/词条/增益、换武器不更新；
        // 唤魂盟友在场时雇佣兵伤害×0.7（防三随从叠加）；同时最多 1 名，跨层保留至阵亡/整局
        // 结束，阵亡不可复活（同层可再雇）；商人处 40 金回满、解雇免费不返金。
        val MERC_NAMES = arrayOf("剑士·卡恩", "弓手·莉娅", "法师·奥姆")
        val MERC_TYPES = intArrayOf(M_ORC, M_SKELETON, M_SUMMONER) // 外观借怪种精灵（金圈+名牌区分）
        val MERC_DMG_FRAC = floatArrayOf(0.30f, 0.22f, 0.24f)   // v4.70 复评修复：法师 18%->24%（DPS 期望过低）
        val MERC_ATK_CD = floatArrayOf(1.0f, 1.2f, 1.6f)
        const val MERC_PRICE_BASE = 120
        const val MERC_PRICE_PER_FLOOR = 6
        const val MERC_HP_FRAC = 0.60f
        const val MERC_HEAL_PRICE = 40
        const val MERC_ALLY_DECAY = 0.7f // 盟友在场时雇佣兵伤害衰减
        const val MERC_ID = 900002
        const val MERC_RANGE = 6f // 索敌半径（同房）
        const val MERC_ARCHER_RANGE = 4.5f // 弓手/法师出手距离
        const val MERC_MAGE_RADIUS = 1.5f // 法师范围半径
        // v4.70 顺手：Boss 二三阶段弹幕密度回退旋钮（默认 1.0 逐值不变；真机手感
        // 反馈密度过高时改此常量回退环/螺旋发数，不动伤害/间隔/阶段门槛）
        const val BOSS_DENSITY_MUL = 1.0f
        const val ELITE_ELIXIR_DROP = 0.12f     // 精英怪掉随机药剂概率（Boss 必掉一瓶）

        // 宝箱种类
        const val C_WEAPON = 0
        const val C_GOLD = 1
        const val C_SUPPLY = 2

        // ---- v1.8：NPC 与故事 ----
        const val NPC_SMITH = 0
        const val NPC_VETERAN = 1
        const val NPC_WATCHER = 2   // v3.27：守望者遗裔岑望（深渊守望者的后人，世代守裂隙、记回声）
        const val NPC_HERBALIST = 3    // v4.63：药剂师白芷（定向药剂 + 材料回收 + 采药委托）
        const val NPC_STORYTELLER = 4  // v4.63：说书人陆九章（听书经验 + 故人志残卷 + 续章委托）
        // v4.63 白芷数值（逐项披露）：定向药剂 80 金（商店随机 90 金、定向+限购每层各 1 瓶；
        // 合成狂暴成本药草3+精华1、护盾药草3+皮革1，回收价下折算 50/20 金，无套利环）；
        // 每层狂暴/护盾各限购 1 瓶（库存掩码入 parts[45]）。材料回收：药草/皮革 5 金、精华 35 金。
        const val HERBALIST_ELIXIR_PRICE = 80
        const val SELL_HERB_PRICE = 5
        const val SELL_LEATHER_PRICE = 5
        const val SELL_ESSENCE_PRICE = 35
        // v4.63 陆九章听书经验基数 = 15 + 2×min(层,20)（20 层封顶 55，走 gainXp 漏斗吃乘区）
        const val STORY_XP_BASE = 15
        const val STORY_XP_PER_FLOOR = 2
        val FORGE_PRICES = intArrayOf(50, 90, 150)
        const val FORGE_PER_LEVEL = 0.12f
        // ---- v4.61：武器耐久 + 每件锻造强化 + 铁矿石/磨刀石（用户指定；评审团清单轮裁决）----
        /** 耐久上限按品质（普通..传说）：新武器满耐久，旧档武器缺省满。 */
        val DURABILITY_MAX = intArrayOf(120, 150, 180, 220, 260)
        /** 钝化乘区[档]：全额 / 轻钝<=30% / 重钝<=10% / 破损=0（不销毁不缴械，破损仍可攻击）。 */
        val BLUNT_MUL = floatArrayOf(1f, 0.90f, 0.80f, 0.65f)
        const val ENHANCE_MAX = 5               // 每件强化上限 +5（跟件走，与全局开刃分开）
        const val ENHANCE_PER_LEVEL = 0.04f     // 每级伤害 +4%（满 +20%，与开刃 +36% 叠乘披露）
        val ENHANCE_GOLD = intArrayOf(40, 70, 110, 160, 220)  // 下标=当前等级；另加品质×10/级
        val ENHANCE_ORE = intArrayOf(1, 1, 2, 2, 3)           // 铁矿石成本（满级共 9 颗）
        const val WHETSTONE_PRICE = 28          // 磨刀石价（对齐药水价带，铁匠出售）
        const val WHETSTONE_RESTORE = 40        // 磨刀石回复耐久（不超上限）
        const val ORE_ELITE_CHANCE = 0.35f      // 精英掉铁矿石概率（Boss 必掉 2、补给箱必给 1）
        const val ORE_BOSS = 2
        // ---- v4.62：合成系统（用户指定药品/武器/防具合成；评审团清单轮裁决）----
        // 新材料药草/皮革/精华与铁矿石同池（整局计数，存档尾段 parts[44]，旧档缺省 0）。
        // 掉落全走战斗流独立掷点，不碰生成流；精华是高级合成门槛材料（精英/Boss 才掉）。
        const val HERB_NORMAL_CHANCE = 0.08f    // 药草：普通怪 8%（清单轮由拟案 10% 降）
        const val HERB_ELITE_CHANCE = 0.25f     // 药草：精英 25%
        const val HERB_BOSS = 2                 // 药草：Boss 必掉 2（补给箱必给 1）
        const val LEATHER_NORMAL_CHANCE = 0.08f // 皮革：普通怪 8%（清单轮砍兽类限定，全怪统一）
        const val LEATHER_ELITE_CHANCE = 0.20f  // 皮革：精英 20%
        const val LEATHER_BOSS = 2              // 皮革：Boss 必掉 2
        const val ESSENCE_ELITE_CHANCE = 0.12f  // 精华：精英 12%
        const val ESSENCE_BOSS = 1              // 精华：Boss 必掉 1
        const val MATERIAL_CAP = 999
        const val ORE_CAP = 9999              // v4.64：铁矿石上限（读写共用，满仓入账钳取/分解保留装备）
        const val WHETSTONE_CAP = 999         // v4.64：磨刀石上限（读写共用，满仓购买不扣钱）            // 单种新材料硬上限（防 farm 溢出/脏数据）
        /** 合成层锁（与 v4.60 高级武器入池同口径，防具合成同锁）：史诗等效层≥6、传说≥11。 */
        fun craftFloorReq(rarity: Int): Int = when (rarity) { 3 -> 6; 4 -> 11; else -> 0 }
        // 药品配方（下标 0 药水/1 大药水/2 狂暴/3 护盾）：药草 + 附加料，100% 成功
        val CRAFT_POTION_HERB = intArrayOf(2, 4, 3, 3)
        // 武器配方（下标=目标品质 1..4，0 不合）：矿石/皮革/精华
        val CRAFT_WEAPON_ORE = intArrayOf(0, 3, 5, 8, 12)
        val CRAFT_WEAPON_LEATHER = intArrayOf(0, 1, 0, 0, 0)
        val CRAFT_WEAPON_ESSENCE = intArrayOf(0, 0, 1, 2, 4)
        // 防具配方（下标=目标品质 1..4）：矿石成本≥分解回收（品质+1），无套利环
        val CRAFT_ARMOR_ORE = intArrayOf(0, 2, 3, 4, 6)
        val CRAFT_ARMOR_LEATHER = intArrayOf(0, 1, 2, 4, 6)
        val CRAFT_ARMOR_ESSENCE = intArrayOf(0, 0, 1, 2, 3)
        // 咪噜祝福（本层有效，单选不可叠）
        const val BLESS_NONE = 0
        const val BLESS_SPEED = 1
        const val BLESS_POWER = 2
        const val BLESS_VITALITY = 3
        val BLESS_NAMES = arrayOf("", "疾风", "蛮力", "活力")
        val BLESS_DESC = arrayOf("", "移速 +8%", "伤害 +10%", "生命上限 +10 并立即回复 10")

        // ---- 战斗手感参数 ----
        const val PLAYER_RADIUS = 0.34f
        const val PLAYER_SPEED = 4.5f
        const val AIM_RANGE = 7.0f
        const val MELEE_RANGE = 1.65f
        const val MELEE_ARC = 1.35f
        const val MAX_ENERGY = 100f
        const val LEVEL_DMG_RATE = 0.09f   // v4.56：等级伤害成长唯一常量（dmgScale 结算与 Weapon.approxDamage 显示共用，防漂移）
        const val SAVE_VER_MAX = 14        // v4.56：存档版本上限（deserialize 数字解析 4..此值）
        const val REGEN_COMBAT = 18f   // v4.38 数值: 战斗回能16->18远程占空提升
        const val REGEN_CALM = 42f
        const val CALM_DELAY = 3f
        const val ROLL_TIME = 0.22f
        const val ROLL_SPEED = 10.5f
        const val ROLL_INVULN = 0.35f
        const val ROLL_CD = 1.4f          // v4.35 评审团：1.5→1.4 翻滚更跟手（无敌帧 0.35s 不变）
        const val PERFECT_DODGE_ENERGY = 8f   // v4.58：完美闪避回报能量（池上限100的8%，单项≤15%披露）
        const val HURT_INVULN = 0.8f
        const val HURT_DIR_TIME = 0.9f   // v3.20：受击方向指示的显示时长（秒，GameView 按剩余比例淡出）
        const val CONTACT_CD = 0.9f
        const val SKELETON_RANGE = 7f
        const val SKELETON_FIRE_CD = 2.3f
        const val BONE_SPEED = 5.5f
        const val BOSS_FAN_CD = 3.2f
        const val HAZARD_TICK = 0.7f
    }

    class Monster(val id: Int, var type: Int, var fx: Float, var fy: Float, var hp: Int, var maxHp: Int,
                  var atk: Int, var def: Int, var xp: Int, var gold: Int,
                  var roomCell: Int, var elite: Boolean) {
        val isBoss: Boolean get() = type == M_OGRE || type == M_DEMON || type == M_ABYSS   // v3.24：深渊守望者追加表尾后不能再用区间判定，改枚举三值
        val name: String get() {
            if (isEcho) return "魔王回声"   // v3.17：回声分身名签（type 仍为魔王，靠标志区分）
            // v4.5：冠军名签「冠军·X」取代「精英·X」（冠军本身 elite=true，数值/词缀走精英口径）
            val base = (if (champion) "冠军·" else if (elite) "精英·" else "") + MON_NAMES[type]
            if (!elite || affixes == 0) return base
            val tags = AFX_NAMES.indices.filter { affixes and (1 shl it) != 0 }.joinToString("·") { AFX_NAMES[it] }
            return "$base（$tags）"
        }
        val radius: Float get() = MON_RADIUS[type] * (if (elite) 1.25f else 1f) * sizeMul
        var kbx = 0f; var kby = 0f
        var flashT = 0f
        var halfLineShown = false   // v1.8：Boss 半血台词已播（一次性）
        var enraged = false         // v2.4：Boss 狂暴已触发（一次性；入存档怪物段第 12 字段，读档不重复召唤）
        // v4.69：Boss 弹幕阶段标记（入存档怪物段第 15 字段：低 2 bit 阶段 + 高位循环位；
        // 只作预警已播/循环位标记，阶段结算以 bossPhaseOf 血量推导为准，旧档缺省推导）
        var bossPhase = 0           // 已播报到的阶段 0/1/2
        var bossPattern = 0         // 弹幕循环位（二阶段扇/环交替、三阶段扇/环/螺旋）
        var phaseShiftT = 0f        // 阶段转换蓄势剩余（瞬时量不入档；>0 不移动不开火）
        var spiralLeft = 0          // 螺旋剩余发数（瞬时量；>0 引导站桩）
        var spiralT = 0f            // 螺旋出弹计时
        var spiralA = 0f            // 螺旋当前角度
        var ringCd = 2.5f           // 深渊环射冷却（瞬时量；进二阶段时压到 1.5）
        var champion = false        // v4.5：冠军怪标志（elite=true 的小队领袖；入存档怪段第 14 字段，旧档默认 false；光环现算不入档）
        // v3.17：Boss 二阶段招式状态（全为瞬时量、不入存档，读档后从初始态开始——与眩晕/引信同口径）
        var isEcho = false          // 魔王回声分身标志（type 仍 M_DEMON；存档时不写入怪段，见 serialize）
        var leapPhase = 0           // 食人魔跳劈状态机：0 无 / 1 预警蓄势 / 2 腾空 / 3 落地硬直
        var leapT = 0f              // 跳劈当前阶段剩余时间
        var leapCd = 0f             // 跳劈冷却（狂暴触发时置 LEAP_FIRST_DELAY；非狂暴不递减不触发）
        var leapFromX = 0f; var leapFromY = 0f   // 起跳点（腾空插值起点）
        var leapX = 0f; var leapY = 0f           // 锁定落点（预警圈与落地结算同点）
        var echoCd = 0f             // 魔王分身再召冷却（分身存活时恒置满，死亡后递减到 0 再召）
        var healCd = 2f             // v2.4：治疗祭司治疗计时（初值 2s，进房后先站位再奶）
        var contactCd = 0f
        // v2.0 随机数收编：初值改由 makeMonster 用 Game 的可注入 rnd 掷（原 Math.random() 绕开种子、同种子不可复现）；此处仅占位默认
        var fireCd = 1f
        var strafeDir = 1f
        var strafeT = 0f
        var slowT = 0f
        var poisonT = 0f; var poisonDps = 0f; var poisonTick = 0f
        var hazardT = 0f
        // v1.7：精英词缀与行为状态
        var affixes = 0
        var blinkCd = 0f             // v3.2：疾影词缀闪现计时（瞬时状态不入存档，读档按 0 起算，与 healCd 同类）
        var teleportCd = 0f          // v4.14：传送词缀冷却（瞬时状态不入存档，同 blinkCd 口径）
        // v3.25：再生/狂怒词缀的瞬时状态（不入存档，同 blinkCd 口径，读档归初始值重计）
        var hurtAgoT = 99f           // 距上次受击秒数（damageMonster 入口置 0；再生脱战判定读它）
        var regenAcc = 0f            // 再生回复小数累加器（满 1 点才落 hp）
        var regenFxT = 0f            // 再生绿粒子节流计时
        var furyShown = false        // 狂怒触发浮字已播（一生一次）
        var dashCd = 1.5f            // v3.10：哥布林疾跑冷却（瞬时状态不入存档，与 blinkCd 同类；初值给进房读名签的时间）
        var spinCd = 1.2f            // v3.10：兽人旋风斩冷却（同上）
        // v3.21：新怪与智商/第二招状态——stolenGold 与 mirrorKind 是整局量、入存档怪段
        // 第 13 字段（按 type 分用同一字段位）；其余全为瞬时量不入档（同 dashCd 口径）
        var stolenGold = 0           // 盗贼：当前赃款（在身被杀 ×2 奉还；逃满没收清零）
        var stealCd = 0f             // 盗贼：没收后的再偷冷却
        var mirrorKind = 0           // 镜像：模仿型（生成瞬间按玩家武器锁定，MIRROR_KIND_*）
        // v3.24：深渊守望者技能冷却——瞬时量不入档（同 leapCd 口径，读档归零重计）；
        // 冲锋状态机复用 mode/stateT/chargeDx/chargeDy（0 接近 / 1 蓄力 / 2 冲锋 / 3 眩晕）
        var abyssChargeCd = 1.2f     // 裂渊冲锋冷却（生成后首次 1.2 秒即可用）
        var abyssCircleCd = ABYSS_CIRCLE_FIRST  // 深渊法阵冷却
        var mirrorAtkCd = 0f         // 镜像：模仿攻击计时（makeMonster 对镜像置 MIRROR_FIRST_CD）
        // v4.10：新怪瞬时状态（不入档，读档归初始值重计，同 dashCd 口径）；
        // 狙击状态机复用 mode/stateT（0 游走 / 1 蓄力瞄准 / 2 射后换位）
        var aimAngle = 0f            // 狙击怪：瞄准线当前角度（蓄力期以 SNIPER_AIM_TURN 限速追玩家）
        var revealedT = 0f           // 潜行怪：显形剩余（>0 或贴近玩家时现形，否则隐身）
        var lungeCd = 0f             // 潜行怪：扑击冷却（扑击突进复用 mode=1/stateT/chargeDx/chargeDy）
        var circleT = 0f             // 镜像法术型：法阵待爆剩余（>0 时 GameView 在 circleX/Y 画红圈预警）
        var circleX = 0f; var circleY = 0f
        var allyAggroT = 0f // 被盟友命中后的转火保持计时（updateAlly 命中时置 ALLY_AGGRO_TIME）
        var mercAggroT = 0f // v4.70：被雇佣兵命中后的转火保持（同 allyAggroT 口径，独立字段防双随从串扰）
        var helpBuffT = 0f           // 加速状态剩余（呼救/祭司加速术共用；speedMul 挂 HELP_SPEED_MUL）
        var shoutDone = false        // 呼救已触发（一生一次）
        var fleeT = 0f; var fleeCd = 0f   // 哥布林残血逃跑：逃跑剩余 / 冷却
        var shieldChargeCd = 2f      // 盾卫举盾冲锋冷却（初值 2 秒给读名签时间）
        var hasteCd = 5f             // 祭司加速术冷却（初值 5 秒，先奶人再加速）
        var secondCharge = false     // 冲锋兽：二段连冲已用（本轮冲锋序列内）
        var desperate = false        // 自爆怪：已进入残血冲刺（转入瞬间播一次浮字）
        var shotRound = 0            // v3.10：骷髅射击轮次计数（每第 3 轮连发；同上）
        var burstLeft = 0            // v3.10：骷髅连发剩余支数（同上）
        var burstT = 0f              // v3.10：骷髅连发间隔计时（同上）
        var shieldHp = 0; var maxShieldHp = 0
        var dead = false   // v4.56：已移除标志（killMonster/explodeBomber 置位，复生拦截不置位；瞬时量不入档，updateMonsters 存活判定读它替代 O(n) contains）
        var sizeMul = 1f
        var summonerId = -1
        var faceAngle = 0f
        var mode = 0                 // 冲锋兽：0 接近 1 蓄力 2 冲锋 3 眩晕；自爆怪：1 引信已点燃
        var stateT = 0f              // 行为计时（蓄力/冲锋/眩晕/冲锋冷却）
        var chargeDx = 0f; var chargeDy = 0f
        var summonCd = 3f
        var fuseT = 0f
        // v1.7.6：绕障状态（直线追击被石柱/木桶挡住时短暂沿垂直方向绕行）
        var detourT = 0f
        var detourDir = 1f
        // v2.2：卡死检测——anchor 为窗口起点位置，anchorT 累计窗口时间；
        // 窗口内位移 <0.5 格判卡死，触发 detour 绕行并置 repathT（径向型怪临时无视距离带直追）
        var anchorX = 0f; var anchorY = 0f; var anchorT = 0f
        var repathT = 0f
        // v1.7：天赋元素状态
        var burnT = 0f; var burnDps = 0f; var burnTick = 0f
        var poisonStacks = 0
        var poisonLayers = 0   // v3.11：武器毒弩的毒层（与天赋叠毒 poisonStacks 分开计：普通毒弩封顶 1 层、觉醒毒弩 2 层；毒到期与 poisonStacks 一同清零）
        var frostStacks = 0; var frostStackCd = 0f
        var freezeT = 0f
        var thornsCd = 0f; var blockFxCd = 0f
    }

    class FloorRoom(val cell: Int, var type: Int) {
        var cleared = false
        var visited = false
        val cx: Int get() = cell % 3
        val cy: Int get() = cell / 3
        val x0: Int get() = cx * CW
        val y0: Int get() = cy * CH
        val centerX: Int get() = x0 + CW / 2
        val centerY: Int get() = y0 + CH / 2
    }

    class Door(val x: Int, val y: Int, val roomA: Int, val roomB: Int)

    /** v4.9：黑市一件货（生成期定下、入存档尾段 parts[39]，读档不重掷防刷传说）。
     *  kind = BM_*；weapon/armor/mod1/mod2 按 kind 取用，其余保持缺省。 */
    class BlackGood(val kind: Int, val price: Int, var sold: Boolean = false,
                    var weapon: Weapon? = null, var armor: ArmorPiece? = null,
                    var mod1: Int = -1, var mod2: Int = -1)

    class Chest(val kind: Int, var x: Int, var y: Int, var roomCell: Int, var opened: Boolean = false,
                var minRarity: Int = 0)   // v2.6：武器箱品质下限（密室箱 =2 稀有保底；存档第 6 字段，旧档默认 0）

    class Barrel(var x: Int, var y: Int, var alive: Boolean = true)

    class Item(var kind: Int, var x: Int, var y: Int, var value: Int, var nameIdx: Int,
               var weapon: Weapon? = null, var prompted: Boolean = false,
               var armor: ArmorPiece? = null) {   // v2.7：防具掉落物（kind=I_ARMOR 时非空；旧档由 deserialize 按 value/nameIdx 迁移合成一件胸甲）
        /** v3.10：地面装备剩余寿命（秒，局内时间推进）；-1 = 不消失（消耗品）。
         *  不入存档——读档时由 deserialize 按品质重置为满寿命（口径见 ROADMAP v3.10）。 */
        var lifeT = -1f
        /** v4.2：磁铁吸附的运行时浮点位置（格坐标，-1 = 未吸附、按格中心 x+0.5 算）。
         *  只改运行时坐标、不入存档（存档仍写 x/y 格坐标，读档回格中心）。 */
        var mfx = -1f; var mfy = -1f
        /** v4.6：磁铁锁定目标（0 未锁定 / 1 玩家 / 2 宠物团子）。一旦锁定只飞向该方，
         *  另一方不再吸附——防玩家磁铁与宠物拾取双吸同一件、重复入账。运行时量不入档。 */
        var magnetTarget = 0
        fun cx(): Float = if (mfx >= 0f) mfx else x + 0.5f
        fun cy(): Float = if (mfy >= 0f) mfy else y + 0.5f
    }

    class Projectile(var fx: Float, var fy: Float, var vx: Float, var vy: Float,
                     var dmg: Int, var fromPlayer: Boolean, var life: Float = 1.6f,
                     var pierce: Int = 0, var effect: Int = -1, var crit: Int = 0,
                     var split: Boolean = false, var kind: Int = 0) {
        // kind: 0 普通弹， 1 回旋镖， 2 月刃轮（环绕，v1.12）， 3 爆裂弩（爆炸，v1.12），
        // 4 追踪蜂刺（限速转向，v3.25），5 宠物泡泡（v4.6，命中走 fromTalent 口径），
        // 6 炮台弹（v4.15，命中走 fromTalent 口径、归技能），7 敌方追踪弹（v4.69 魔王三阶段，限速转向玩家），
        // 8 雇佣兵弹（v4.70 弓手/法师，命中走 fromTalent 口径、归盟友 SRC_ALLY）
        var phase = 0
        var outT = 0f
        var ownerId = -1             // v3.2：敌方弹的发射怪 id（供吸血词缀归属；玩家弹不用，-1 = 无来源）
        var bounce = 0               // 天赋：剩余墙体反弹次数
        var orbitA = 0f              // v1.12 月刃轮：当前环绕角
        var blastMul = 1f            // v3.11：爆裂弩爆炸半径倍率（觉醒爆裂弩发射时置 1.5，其余恒 1）
        var blastSplash = 0.68f       // v4.39 数值: 爆裂溅射0.6->0.68抬垫底（狂怒爆裂弩发射时置 0.95）
        // v4.64：发射瞬间来源武器快照（快切不改在途子弹）：类型/进化/屠戮乘区/吸血率。
        // srcType=-1 = 无来源（敌弹/宠物/炮台），命中结算只读快照不读当前武器。
        var srcType = -1; var srcEvolved = 0; var srcSlayerMul = 1f; var srcLeechRate = 0f
        // v4.71：雇佣兵弹发射瞬间职业快照（kind=8 时 0剑/1弓/2法，其余 -1）——
        // 溅射判定读快照不读当前 mercKind，弹飞行中换佣兵/解雇不串味（v4.70 diff 审查 P1）
        var mercKindSnap = -1
        val hitIds = HashSet<Int>()
    }

    /** v1.12 雷电法杖电弧折线（纯表现：GameView 按 t 淡出绘制，坐标为世界格）。 */
    class ZapFx(val x1: Float, val y1: Float, val x2: Float, val y2: Float, var t: Float)

    /**
     * v1.14 游侠疾风程序化风线（纯表现，补 v1.9.1 欠账——pixelfx 的 haste 本体是蓝色
     * 演员残影、无无演员版）：疾风期间按玩家实际位移在身后生成的金色短流线，
     * 世界锚定、向身后缓慢回漂，GameView 按 life 淡入淡出绘制。不新增任何素材。
     */
    class WindStreak(var fx: Float, var fy: Float, val vx: Float, val vy: Float,
                     val angle: Float, val len: Float, var life: Float, val maxLife: Float,
                     val color: Int = 0xFFF5C542.toInt())   // v2.3：加色字段（默认疾风金；影袭传深紫 SHADOW_COLOR）

    /** 法师陨星：落点 + 倒计时（渲染预警圈，归零时轰击）。 */
    class Meteor(var fx: Float, var fy: Float, var t: Float)
    /** v3.24：深渊法阵（预警圈）：落点 (fx,fy)，t 倒计时（总时长 ABYSS_CIRCLE_DELAY），atk = 布圈瞬间快照。 */
    class AbyssCircle(var fx: Float, var fy: Float, var t: Float, var atk: Int)
    /** v3.23：炼金瓶（飞行中）：起点 (sx,sy) → 落点 (fx,fy)，t 倒计时（总时长 FLASK_FLY_TIME），kind = FLASK_*。 */
    class Flask(var sx: Float, var sy: Float, var fx: Float, var fy: Float, var t: Float, var kind: Int)

    class Particle(var fx: Float, var fy: Float, var vx: Float, var vy: Float,
                   var life: Float, var maxLife: Float, var color: Int, var size: Float)

    class FloatText(var fx: Float, var fy: Float, var life: Float,
                    var text: String, var color: Int, var big: Boolean = false,
                    var tier: Int = 0, var mergeId: Int = -1) {
        var maxLife: Float = life   // v4.28：弹跳缩放按已活比例算（合并刷新时重置）
    }

    /** v4.28：金币飞向 HUD 的单枚飞行体（纯表现；金币入账仍在击杀/拾取
     *  收口即时完成，飞行只是视觉回执，不延迟、不重复入账）。 */
    class CoinFly(var fx: Float, var fy: Float, var t: Float, var delay: Float)

    /**
     * v1.9 序列帧特效实例（pixelfx 导出素材，纯表现层，不参与任何判定）：
     * id 查 FxSpecs 规格；follow=true 时绘制位置跟随玩家；maxT>0 时到点截断
     * （循环型 buff 特效按 buff 时长收尾）；worldW>0 覆盖规格默认世界宽度（Boss 死亡放大用）。
     */
    class FxAnim(val id: Int, var x: Float, var y: Float, val flip: Boolean = false,
                 val worldW: Float = 0f, val follow: Boolean = false,
                 val maxT: Float = 0f, val fadeOut: Boolean = false) {
        var t = 0f
    }

    // ---- 玩家状态 ----
    var fx = 1.5f; var fy = 1.5f
    var faceAngle = 0f
    var maxHp = 30; var hp = 30
    var level = 1; var xp = 0
    var gold = 0; var potions = 1
    // v4.61：铁矿石（材料计数，整局量入存档尾段 parts[43]；v4.62 合成共用同一池）+ 磨刀石
    var ironOre = 0
    var whetstones = 1
    // v4.62：合成材料（整局计数，存档尾段 parts[44]；旧档缺省 0）
    var herbs = 0
    var leather = 0
    var essence = 0
    // ---- v3.15：药水改造——三种新药水独立计数（整局量，入存档 v14 尾部 parts[30]）；
    // 狂暴计时与护盾量是瞬时量，不入档（读档清零，与掉落计时同口径） ----
    var bigPotions = 0
    var ragePotions = 0
    var shieldPotions = 0
    var rageT = 0f        // 狂暴药剂剩余秒（>0 时伤害/移速乘区生效；重复喝只刷新到 RAGE_DURATION）
    var shieldHp = 0      // 护盾药剂的当前护盾量（damagePlayer 减伤结算后、扣血前吸收；重复喝取大刷新）
    var weapon: Weapon = Weapon(WP_PISTOL, 0, 6)
    // v4.3：副武器（整局量，完整 Weapon 实例，入存档尾部 parts[37]）——不占背包格，
    // 从背包指定后移出；快切与主武器整件交换、**不剥改装**（两把各带各的改装件/
    // 进化/词条，与背包换装 stripModsToBag 的口径不同，见 swapWeapons 注释）
    var subWeapon: Weapon? = null
    /** v4.3：快切冷却剩余秒（瞬时量不入档，读档清零）。 */
    var swapCdT = 0f
    /** v4.66：切入一击剩余窗口秒（瞬时量不入档，读档/新局清零；>0 时首个攻击动作吃 +12%）。 */
    var swapStrikeT = 0f
    var swapStrikeCdT = 0f   // v4.66：切入一击内冷却剩余（瞬时量不入档）
    /** v4.66：本局挡弹击落总数（瞬时统计不入档；v4.67 diff审查核实：不进残响/成就公式，只作统计，读档归零无奖励损失）。 */
    var parryCountRun = 0
    /** v4.3：快切钮显隐判定（无副武器不画不命中，ControlsView 与自测共用）。 */
    fun swapButtonVisible(): Boolean = subWeapon != null
    /** v4.80：专属机制命中计数（整局量，入存档尾段 parts[52]；触发后归零）。 */
    var sigHitCount = 0
    /** v4.80：本角色能否装备该武器（专属池校验，装备入口统一收口）。 */
    fun canUseWeapon(w: Weapon): Boolean = weaponAllowedFor(character, w.type)
    fun weaponLockText(w: Weapon): String =
        "${w.displayName()} 是${CHAR_NAMES[WP_OWNER[w.type]]}专属武器，${CHAR_NAMES[character]}不能装备。"
    // v4.80：副武器被动（主副双槽的副槽收益：不切出也生效，快切后按新副武器现算；
    // 只认合规副武器，+4% 一档与专属机制合计 ≤+12% 披露）
    private fun subTypeOrNull(): Int = subWeapon?.takeIf { canUseWeapon(it) }?.type ?: -1
    fun subDmgMul(): Float = if (subTypeOrNull() in intArrayOf(WP_BOW, WP_SPEAR, WP_POISON, WP_BLAST, WP_CHARGE)) 1.04f else 1f
    fun subRateMul(): Float = if (subTypeOrNull() in intArrayOf(WP_PISTOL, WP_LASER, WP_HOMING)) 1.04f else 1f
    fun subCritAdd(): Int = if (subTypeOrNull() in intArrayOf(WP_SCATTER, WP_THUNDER)) 4 else 0
    fun subSpeedMul(): Float = if (subTypeOrNull() in intArrayOf(WP_BOOMERANG, WP_MOONBLADE)) 1.04f else 1f
    fun subTakenMul(): Float = if (subTypeOrNull() in intArrayOf(WP_GREATSWORD, WP_ICE)) 0.96f else 1f
    // v4.83：角色技能树选择（整局量，入存档尾段 parts[53]；每层 0=未选/1=左支/2=右支）
    val treePicks = IntArray(TREE_TIERS)
    /** 已选节点对某效果种类的连乘乘区（无已选恒 1.0，旧行为逐值不变）。 */
    fun treeMul(kind: Int): Float {
        var r = 1f
        for (tier in 0 until TREE_TIERS) {
            val pick = treePicks[tier]
            if (pick in 1..2 && TREE_KIND[character][tier][pick - 1] == kind)
                r *= 1f + TREE_VAL[character][tier][pick - 1]
        }
        return r
    }
    /** 已选节点的暴击加项（百分点，无已选恒 0）。 */
    fun treeCritAdd(): Float {
        var r = 0f
        for (tier in 0 until TREE_TIERS) {
            val pick = treePicks[tier]
            if (pick in 1..2 && TREE_KIND[character][tier][pick - 1] == TK_CRIT)
                r += TREE_VAL[character][tier][pick - 1]
        }
        return r
    }
    /** 当前可解锁层数（未选 + 等级达标 + 金币足够），暂停菜单角标用。 */
    fun treeAvailableCount(): Int {
        var rest = gold; var n = 0
        for (tier in 0 until TREE_TIERS) {
            if (treePicks[tier] == 0 && level >= TREE_LEVELS[tier] && rest >= TREE_COSTS[tier]) {
                n++; rest -= TREE_COSTS[tier]
            }
        }
        return n
    }
    /**
     * 解锁技能树节点（branch 1=左/2=右）：0=成功 1=本层已选 2=等级不足 3=金币不足 4=参数非法。
     * 成功扣金币并落定选择，本局不可逆；不掷随机。落盘走现行存档时机（同属性面板口径）。
     */
    fun unlockTreeNode(tier: Int, branch: Int): Int {
        if (tier !in 0 until TREE_TIERS || branch !in 1..2) return 4
        if (treePicks[tier] != 0) return 1
        if (level < TREE_LEVELS[tier]) return 2
        if (gold < TREE_COSTS[tier]) return 3
        gold -= TREE_COSTS[tier]
        treePicks[tier] = branch
        say("技能树·${TREE_NAMES[character][tier][branch - 1]} 已解锁：${treeDesc(character, tier, branch - 1)}（本局不可更改）")
        sfx("levelup")
        return 0
    }
    // v2.7：armorDef 语义改为「保底防御」——旧单件护甲机制的迁移落点：老存档读入时原
    // armorDef 原值转入此处（armorName 保留为那件旧甲的名字），新四槽总防御 = 保底 + 四槽
    // 之和，老玩家的防御数值一分不丢（减伤公式本身另加了百分比封顶，见 effArmorDef）。
    var armorDef = 0; var armorName = "布衣"
    /** v2.7：四槽已穿戴防具（下标 SLOT_*），null = 空槽。 */
    val armorPieces = arrayOfNulls<ArmorPiece>(4)
    private var armorHpApplied = 0   // 已烘入 maxHp 的防具生命总量（词条 + v2.8 守望者 2 件加成；换装按差值调整；不入存档，读档按存档 maxHp 口径落定）
    // ---- v3.9：四维属性（整局量，入存档 v14 尾部 parts[28]）----
    val attrs = IntArray(ATTR_NAMES.size)   // 已分配点数（下标 ATTR_STR/VIT/AGI/DEX）
    var attrPoints = 0                      // 未分配点数（升级 +3/级，洗点退回的点数也回这里）
    private var attrHpApplied = 0           // 已烘入 maxHp 的体魄生命量（= attrs[ATTR_VIT]×5；与 armorHpApplied 并列、互不干扰；读档按存档点数落定、不重烘）
    // ---- v3.9：背包（整局量，入存档 v14 尾部 parts[29]；格序即列表序）----
    val backpack = ArrayList<BackpackEntry>()
    var kills = 0
    var reviveCoin = false
    /** 总防御 = 保底 + 四槽「有效防御」（基础 + 强化加成）之和。v2.8 前为基础之和，未强化件 effDef = def 逐值不变。 */
    val def: Int get() = armorDef + armorPieces.sumOf { it?.effDef() ?: 0 }
    /** v4.76 升级所需经验走 XpLogic：简单档冻结旧曲线 20×等级（天赋丰收周 15×）；
     *  非简单档 20×等级^1.35 陡曲线（用户「升级太容易了」），天赋丰收周再 ×0.75。 */
    fun xpNext(): Int = XpLogic.xpNext(level, difficulty, weeklyRuleId() == WEEKLY_RULE_TALENT)
    fun dmgScale(): Float = 1f + (level - 1) * LEVEL_DMG_RATE   // v4.38 数值: 等级伤害成长0.10->0.09配合怪血上调修TTK; v4.56 常量收口与 approxDamage 共用

    // ---- v1.7：角色 / 天赋 / 技能 ----
    var mode = MODE_STORY   // v2.0：本局模式（MODE_STORY 主线 / MODE_ENDLESS 无尽），newRun 传入、入存档 v9 尾段；v2.2 加 MODE_DAILY 每日挑战、存档升 v10
    fun isEndless(): Boolean = mode == MODE_ENDLESS
    fun isDaily(): Boolean = mode == MODE_DAILY
    fun isRush(): Boolean = mode == MODE_RUSH
    fun isExpedition(): Boolean = mode == MODE_ABYSS
    fun isWeekly(): Boolean = mode == MODE_WEEKLY
    fun isWorld(): Boolean = mode == MODE_WORLD   // v4.79：大地图探索
    fun isArena(): Boolean = mode == MODE_ARENA   // v4.88：竞技场波次生存

    /** v4.9：本局每周规则 id（非每周局恒 -1）——由 runSeed 的周序现算，
     *  生成/读档复现/结算共用同一口径，不另存字段。 */
    fun weeklyRuleId(): Int = if (isWeekly()) weeklyRuleOfSeed(runSeed) else -1

    /** 每周规则展示行（入口/暂停/结算共用）：非每周局返回空串。 */
    fun weeklySummary(): String {
        val r = weeklyRuleId()
        return if (r in WEEKLY_RULE_NAMES.indices)
            "📅 本周规则【${WEEKLY_RULE_NAMES[r]}】：${WEEKLY_RULE_DESC[r]}" else ""
    }

    /** 每周·怪攻乘区（怪物狂暴 ×1.2，其余 1.0）——挂 makeMonster 连乘式。 */
    fun weeklyAtkMul(): Float = if (weeklyRuleId() == WEEKLY_RULE_FRENZY) 1.2f else 1f

    /** 每周·金币乘区（金币盛宴 ×1.5 / 药剂稀缺 ×1.3，其余 1.0）——挂 addGold 漏斗。 */
    fun weeklyGoldMul(): Float = when (weeklyRuleId()) {
        WEEKLY_RULE_GOLD -> 1.5f
        WEEKLY_RULE_SCARCE -> 1.3f
        else -> 1f
    }

    /** 每周·精英率乘区（精英横行 ×2，其余 1.0）——挂生成期 eliteP（仍受 effEliteCap 封顶）。 */
    fun weeklyEliteMul(): Float = if (weeklyRuleId() == WEEKLY_RULE_ELITE) 2f else 1f

    /** 每周·概率药水/药剂掉率乘区（药剂稀缺 ×0.5，其余 1.0）——只挂概率掉落
     *  （木桶药水、精英药剂）；宝箱/商店/任务等确定性发放不吃此乘区。 */
    fun weeklyPotionDropMul(): Float = if (weeklyRuleId() == WEEKLY_RULE_SCARCE) 0.5f else 1f

    /** v4.0：当前层生效主题——远征模式全程深渊回廊（渲染/BGM 的唯一模式维度收口；
     *  其余模式逐值 = themeOf(floor)，生成代码仍不读主题、指纹零影响）。 */
    fun currentTheme(): Int = if (isExpedition()) THEME_ABYSS else themeOf(floor)

    // ---- v4.68：主题地貌效果漏斗（站位现算、不存状态；无地貌格恒 1.0 逐值不变）----
    fun onTerrain(x: Float, y: Float): Boolean = tile(x.toInt(), y.toInt()) == T_TERRAIN
    /** 玩家移速地貌乘区：碎石 x0.90 / 冰面 x1.12，其余主题恒 1.0。 */
    fun terrainPlayerSpeedMul(): Float = if (!onTerrain(fx, fy)) 1f else when (currentTheme()) {
        0 -> TERRAIN_SLOW_MUL; 2 -> TERRAIN_ICE_MUL; else -> 1f
    }
    /** 怪移速地貌乘区：碎石 x0.90 / 冰面 x1.12 / 裂隙 x0.90。 */
    fun terrainMonSpeedMul(m: Monster): Float = if (!onTerrain(m.fx, m.fy)) 1f else when (currentTheme()) {
        0, 3 -> TERRAIN_SLOW_MUL; 2 -> TERRAIN_ICE_MUL; else -> 1f
    }
    /** 幽光苔武器伤害乘区（深渊主题站上地貌格 x1.10）。 */
    fun terrainDmgMul(): Float =
        if (currentTheme() == THEME_ABYSS && onTerrain(fx, fy)) TERRAIN_MOSS_DMG_MUL else 1f
    /** 熔岩判定（熔火主题的地貌格；玩家/怪 hazard tick 与击退即时触发共用）。 */
    fun isLavaTile(t: Int): Boolean = t == T_TERRAIN && currentTheme() == 1
    /** v4.68：密室变体号（纯函数，hash 零随机流消耗；同种子同层恒定）。 */
    fun secretVariant(): Int =
        ((SplitMixRandom.mix(runSeed xor (floor.toLong() * 0x9E3779B97F4A7C15uL.toLong()) xor 0x5EC7E7L) ushr 8) % 4).toInt()

    // ---- v4.0：深渊远征本局状态（入存档 v14 尾部 parts[35]；非远征局恒为默认值） ----
    var expShards = 0              // 未存远征残响（击杀/开箱累积，结算时才换成普通残响）
    var expTier = 0                // 已选「继续深入」的次数（倍率档，见 expeditionMultOf）
    var expLastChoiceFloor = 0     // 最近一次已落定抉择的层号（抉择待弹判定靠它防重弹）
    var expWithdrawn = false       // 本局以「存入撤离」收场（结算走撤离公式；战死恒 false）
    /** 抉择待弹（现算量、不入存档）：身处远征、游戏进行中、层号是抉择点且本层还没落定过。
     *  读档后同条件自动复现——抉择点强杀重进会重新弹（未落定就不算数），落定后同层不重弹。 */
    val expeditionChoicePending: Boolean
        get() = isExpedition() && state == STATE_PLAYING && floor >= EXP_CHOICE_EVERY &&
            floor % EXP_CHOICE_EVERY == 0 && floor > expLastChoiceFloor
    /** 本局远征结算带回量（recordRunEnd 唯一发放口径）：撤离走倍率公式、战死走三成公式。 */
    fun expeditionPayout(): Int =
        if (expWithdrawn) expeditionWithdrawOf(expShards, expTier, contractId, factorMask, factorPointsSnap)
        else expeditionDeathOf(expShards, contractId, factorMask, factorPointsSnap)
    /** 存入撤离（抉择落定）：整局以 VICTORY 收场（回主线结局页由 MainActivity 按模式门控、
     *  不会误播）；结算仍走 recordRunEnd 的 run_id 防重，重复调用/重复进结算不双发。 */
    fun withdrawExpedition(): Boolean {
        if (!isExpedition() || state != STATE_PLAYING) return false
        expWithdrawn = true
        state = STATE_VICTORY
        paused = false
        say("你抱着 ${expShards} 点远征残响转身向上——这一趟，深渊没能留住你。")
        return true
    }
    /** 继续深入（抉择落定）：倍率档 +1、本层标记已落定（同层不重弹），游戏解冻。 */
    fun continueExpedition(): Boolean {
        if (!expeditionChoicePending) return false
        expTier++
        expLastChoiceFloor = floor
        paused = false
        say("你把残响又往怀里按了按，继续向下——倍率涨到 ×${expeditionMultLabel()}。")
        return true
    }
    /** 倍率展示文案（HUD/抉择框/暂停共用）。 */
    fun expeditionMultLabel(): String = expeditionMultLabelOf(expTier)

    // ---- v2.9：Boss 连战本局状态（入存档 v14 尾部 parts[24]；非连战局恒为默认值） ----
    var rushRound = 1              // 当前轮次（正在打的这一轮，1 起）
    var rushBosses = 0             // 本局已击杀 Boss 数（残响/成就「连战者」口径）
    var rushIntermission = false   // 间歇中：Boss 已倒、奖励 draft 未结清、下一轮未开
    // ---- v3.12：轮间商店状态（入存档 parts[24] 尾加字段 4..7；非连战局恒为默认值） ----
    var rushBuffActive = RUSH_BUFF_NONE    // 本轮生效中的增益（开轮时由待生效转入；只活一轮）
    var rushBuffPending = RUSH_BUFF_NONE   // 间歇已购、待下一轮生效的增益（非间歇恒 NONE，存档一致性据此校验）
    var rushShopBathUsed = false           // 本间歇圣光沐浴已购（限 1 次）
    var rushShopModsBought = 0             // 本间歇已购改装件数（限 RUSH_SHOP_MOD_LIMIT 件）
    // ---- v4.88：竞技场状态（入存档尾段 parts[55]；非竞技场局恒 wave=1/非间歇） ----
    var arenaWave = 1                      // 当前波次（正在打的这一波，1 起）
    var arenaIntermission = false          // 波间间歇：本波已清、奖励 draft 未结清、下一波未刷
    // ---- v4.79：大地图探索状态（floor 复用为区域等级 tier；入存档尾段 parts[51]）----
    var worldInCave = false                // true=在地窟地牢层，false=在开放原野
    var worldLandmarkMask = 0              // 本 tier 已首访地标掩码（bit=地标下标，换 tier 清零）
    var worldGatherMask = 0                // 本 tier 已采集掩码（bit=采集点下标，换 tier 清零）
    var worldCampRested = false            // 本 tier 营地休息已用（换 tier 清零）
    var worldCavesCleared = 0              // 整局地窟通关次数（纪录/结算展示）
    // v4.82：第二区+野外事件状态（入 parts[51] 尾加字段，旧 5 字段档缺省全零）
    var worldRegion = 0                    // 当前区域 0=临渊原野 1=霜烬荒原
    var worldEventMask = 0                 // 本 tier 当前区已结算事件掩码（换 tier 清零）
    var worldAltLandmarkMask = 0           // 另一区地标掩码（切区时与当前互换）
    var worldAltGatherMask = 0             // 另一区采集掩码
    var worldAltEventMask = 0              // 另一区事件掩码
    var worldEventIdx = -1                 // 待结算事件下标（瞬时，不入档）
    var worldLayout: WorldLogic.Layout? = null  // 当前原野布局（确定性重算，不入存档）
    private var worldCampAway = true
    private var worldCaveAway = true
    private var worldGateAway = true
    private var worldEventAway = true
    // ---- v3.3：新周目（本局周目数，入存档 v14 尾部 parts[26]；非主线局恒 0） ----
    var ngLevel = 0
    /**
     * 缩放用的「等效层」：普通模式恒 = floor（一切既有数值逐值不变）；
     * 连战模式 = 8 + 轮次×2。makeMonster / Boss 锚点缩放 / 掉落掷点改读此值，
     * 让竞技场里 floor 恒 1 的局也能按轮次长强度，且不另起第二套缩放公式。
     */
    fun effFloor(): Int = when {
        isRush() -> RUSH_EFF_FLOOR_BASE + rushRound * RUSH_EFF_FLOOR_PER_ROUND
        isArena() -> ArenaLogic.effFloor(arenaWave)   // v4.88：波次即等效层
        else -> floor
    }
    /** 连战 Boss 轮换：奇数轮食人魔、偶数轮魔王（与 bossTypeAt 的 10/20 层轮换同口径）。 */
    // v3.24：连战轮换三 Boss——每 3 轮深渊守望者，其余奇数轮食人魔/偶数轮魔王；
    // 旧锚点轮（1 食人魔/2 魔王/5 食人魔/10 魔王）逐值不变，新 Boss 首登轮 3（等效层 14）
    fun rushBossType(round: Int): Int = when {
        round % 3 == 0 -> M_ABYSS
        round % 2 == 1 -> M_OGRE
        else -> M_DEMON
    }

    /**
     * v2.0：某层应出现的 Boss 类型（-1 = 非 Boss 层）。
     * 主线：10 层食人魔（中途）/ 20 层魔王（终局）；无尽：每 10 层一只、奇数个十层食人魔 / 偶数个十层魔王轮换
     * （10 食人魔、20 魔王、30 食人魔、40 魔王……），与主线 10/20 层口径完全一致，故两模式共用。
     * v3.24：15 的倍数且非 10 的倍数层（15/45/75…）为深渊守望者（中 Boss）——30/60 等
     * 10 的倍数层仍归食人魔/魔王轮换，主线与无尽口径一致；15 层自此与 10/20 层同为
     * Boss 层（事件房/试炼门/密室/变异的 Boss 层门控经本函数自动同步）。
     */
    fun bossTypeAt(f: Int): Int = when {
        f % 10 == 0 && (f / 10) % 2 == 1 -> M_OGRE
        f % 10 == 0 -> M_DEMON
        f % 15 == 0 -> M_ABYSS
        else -> -1
    }

    /** v2.0：本层是否有下楼楼梯——主线终局层（20）无；无尽永远有。 */
    fun hasStairs(): Boolean = isEndless() || isExpedition() || isWorld() || floor < MAX_FLOOR   // v4.79：地窟层楼梯=返回原野

    var character = CHAR_KNIGHT
    // ---- v1.8.2：本局难度（0 简单 / 1 普通 / 2 困难）与缩放倍率收口 ----
    var difficulty = DIFF_NORMAL
    // v3.2：噩梦档数值——怪 HP ×1.7 / 攻击 ×1.45 / Boss HP ×1.6 / 精英概率 ×2（封顶 60%）/
    // 金币 ×1.6 / 经验 ×1.5 / 品质倾斜 ×1.3（rollRarity 用 diffRarityMul）/ 残响 ×1.5（公式侧）。
    // Boss HP 现行口径是同字段「替换式」单值（简单 0.75 / 困难 1.3），噩梦同口径取 1.6、不与困难叠乘。
    // v4.53 难度提升（用户「游戏太简单了」）：系数表收口 DifficultyLogic 纯逻辑，
    // 本组漏斗只委托——makeMonster/eliteP/收益结算调用点零改动。简单档全表逐值
    // 不变（新手友好）；普通/困难/噩梦单项 ≤15% 多项叠加，逐项披露见
    // DifficultyLogic 表注。生成随机流零消耗/零移位（精英只改阈值、怪量公式不动）。
    fun diffMonHpMul(): Float = DifficultyLogic.monHp(difficulty)
    fun diffBossHpMul(): Float = DifficultyLogic.bossHp(difficulty)
    fun diffAtkMul(): Float = DifficultyLogic.atk(difficulty)
    fun diffGoldMul(): Float = DifficultyLogic.gold(difficulty)
    fun diffXpMul(): Float = DifficultyLogic.xp(difficulty)
    fun diffEliteMul(): Float = DifficultyLogic.eliteMul(difficulty)
    /** v4.76：精英个体血/攻难度乘区（简单恒 1 冻结；makeMonster 单点）。 */
    fun diffEliteStatMul(): Float = DifficultyLogic.eliteStat(difficulty)
    /** v4.53：普通房混精英封顶按难度分档——简单/普通 45% 不变、困难 51%、噩梦 68%。 */
    fun diffEliteCap(): Float = DifficultyLogic.eliteCap(difficulty)
    /** v4.53 新漏斗：怪基础追击移速难度乘区（speedMul 链单点，冲锋/疾跑等技能速度不吃）。 */
    fun diffSpeedMul(): Float = DifficultyLogic.speed(difficulty)
    /** v4.53 新漏斗：Boss 招式冷却难度乘区（扇射/跳劈/裂渊冲锋/深渊法阵/分身再召
     *  五处 CD 赋值点同乘，预警时长不变——只加密度不缩反应窗）。 */
    fun diffBossCdMul(): Float = DifficultyLogic.bossCd(difficulty)
    /** v3.2：rollRarity 的难度品质倾斜（稀有+权重倍率）——困难 ×1.15（v1.8.2 原值）/ 噩梦 ×1.3。 */
    fun diffRarityMul(): Float = when (difficulty) { DIFF_HARD -> 1.15f; DIFF_NIGHTMARE -> 1.3f; else -> 1f }
    // ---- v3.3：新周目乘区（全部从借用/落定的 ngLevel 现算，与难度/试炼/变异正交叠乘） ----
    /** 本局有效周目数：非主线恒 0（newRun 漏斗与 deserialize 一致性校验已保证非主线
     *  ngLevel=0，这里再设一道双保险；deserialize 借用期 mode 已先落位，口径自洽）。 */
    fun effNgLevel(): Int = if (mode == MODE_STORY) ngLevel else 0
    fun ngHpMul(): Float = 1f + NG_HP_PER_LV * effNgLevel()
    fun ngAtkMul(): Float = 1f + NG_ATK_PER_LV * effNgLevel()
    /** rollRarity 的 NG 品质倾斜（稀有+方向，难度倾斜旁的独立乘区）。 */
    fun ngRarityMul(): Float = 1f + NG_RARITY_PER_LV * effNgLevel()
    /** 本局精英概率封顶：难度封顶 + NG 每级 +10pt，硬顶 75%（噩梦 NG+3 触顶）。 */
    fun effEliteCap(): Float = min(diffEliteCap() + NG_ELITE_CAP_PER_LV * effNgLevel(), NG_ELITE_CAP_HARD)
    // ---- v2.1：局外成长快照（六系等级，下标 META_*）----
    // MainActivity 在 newRun / deserialize 之前从 prefs 写入；局外面板只在开始画面可达、
    // 局内改不了等级，故快照与实时读等价。默认全 0 = 无加成（新玩家与旧行为一致）。
    var metaLv = IntArray(META_NAMES.size)
    // v4.64：每局独立身份（入存档尾段 parts[46]，随主/备恢复；旧档缺省空由
    // MainActivity 首次读档分配独立编号并持久化）。runSnapshot = 开局定格的
    // 六系+宠物五字段（11 值），null = 旧档无快照（读档按当前 prefs 兜底一次后落档）。
    var runId: String = ""
    var runSnapshot: IntArray? = null
    var codexRunStart: Int = -1
    var supplyRun: Boolean = false
    // v4.64：累计用时（秒，入 parts[46]）：elapsedBaseSec = 此前各段累计，
    // runStartMs = 本段起点；elapsedKnown=false = 旧档无历史时长（不以不完整时长判胜）。
    var elapsedBaseSec: Long = 0
    var elapsedKnown: Boolean = true
    /** v4.64：本局身份落定（MainActivity 开局/旧档迁移调用；快照与宠物同点定格）。 */
    fun bindRunIdentity(id: String, snapshot: IntArray?, codexStart: Int) {
        runId = id; runSnapshot = snapshot?.copyOf(); codexRunStart = codexStart
        if (snapshot != null && snapshot.size >= META_NAMES.size + 5) {
            metaLv = IntArray(META_NAMES.size) { snapshot[it].coerceIn(0, META_MAX_LV) }
            petOn = snapshot[META_NAMES.size] == 1
            petPickLv = snapshot[META_NAMES.size + 1].coerceIn(0, PET_PICK_MAX_LV)
            petAtkLv = snapshot[META_NAMES.size + 2].coerceIn(0, 1)
            petEvoUnlocked = snapshot[META_NAMES.size + 3] == 1
            petEvoForm = snapshot[META_NAMES.size + 4] == 1
        }
    }
    /** v4.64：当前快照（六系+宠物五字段）现算，供开局定格/旧档迁移落档。 */
    fun currentSnapshot(): IntArray = metaLv.copyOf() + intArrayOf(
        if (petOn) 1 else 0, petPickLv, petAtkLv,
        if (petEvoUnlocked) 1 else 0, if (petEvoForm) 1 else 0)
    val talents = ArrayList<Int>()
    var pendingDrafts = 0                      // 还欠几次天赋三选一
    var eventTalents: ArrayList<Int>? = null   // 当前 draft 的 3 张牌
    // v4.3：封印集（整局量，入存档尾部 parts[36]）——被封印天赋本局不再进 draft 池，
    // 已持有层数保留；额度 = SEAL_LIMIT − 集合大小（每封一个 distinct id，天然不重复计数）
    val sealedTalents = LinkedHashSet<Int>()
    /** v4.3：当前 draft 已重抽次数（瞬时量不入档——draft 本体不入档，读档重开 draft 时归零）。 */
    var draftRerollCount = 0
    /** v4.3：封印剩余次数（UI 置灰与结算守卫同读此值）。 */
    fun sealsLeft(): Int = SEAL_LIMIT - sealedTalents.size
    var skillCdT = 0f; var skillCdMax = SKILL_CD[CHAR_KNIGHT]
    var shieldT = 0f                           // 骑士圣盾剩余
    var burstT = 0f                            // 游侠疾风爆发剩余
    private var charCrit = 0
    private var charRegenMul = 1f
    private var charSpeedMul = 1f
    val meteors = ArrayList<Meteor>()
    /** v3.24：深渊法阵预警圈（与 meteors 同口径：开局/读档清零、不入存档）。 */
    val abyssCircles = ArrayList<AbyssCircle>()
    val flasks = ArrayList<Flask>()   // v3.23：飞行中的炼金瓶（不入存档，读档/开局清零——与 meteors 同口径）
    // ---- v3.5：唤魂者骷髅盟友（瞬时实体，不入存档）----
    // 结构选型：复用 Monster 本体（chaseMove/半径/精灵绘制都以 Monster 为入参，另造实体类
    // 就得复制一套移动与绘制），但**独立单字段持有、绝不进 monsters 列表**——玩家武器、
    // 敌方 AI（只认玩家坐标）、房间结算、试炼统计全都只遍历 monsters，盟友天然不被误伤、
    // 不被索敌、不计入清房。盟友无 HP 概念（hp 字段占位 1，从不被扣），怪不攻击盟友。
    // 伤害快照 allyDmg 在召唤瞬间按 weaponHitDamage × SUMMON_DMG_FRAC 定死，换武器不变。
    var ally: Monster? = null
    var allyT = 0f                             // 盟友剩余存续时间（秒）
    var allyMaxT = SUMMON_DURATION             // v3.25：本只盟友的总存续（魂契放大后与 allyT 同步；GameView 存续环按此现算）
    var allyDmg = 0                            // 盟友单次命中伤害快照
    private var allyAtkCd = 0f                 // 盟友攻击节拍
    private var allyFollowing = false // 跟随迟滞状态（>2.5 格起跟、≤1.2 格停）
    // ---- v4.70：扭蛋机 + 雇佣兵（整局量，入存档尾段 parts[49]；旧档缺省 pity=0/无佣兵）----
    // 雇佣兵同盟友口径复用 Monster 本体独立持有、绝不进 monsters；区别：有真实血量
    // （mercHp/mercMaxHp，怪转火/敌弹可打）、跨层保留（generateFloor 只瞬移回玩家身边）、
    // 伤害快照 mercDmg 雇佣瞬间定死。位置不入档（读档/换层瞬移到玩家身边，同宠物口径）。
    var gachaPity = 0 // 连续未出武器/防具抽数（0..GACHA_PITY_AT）
    var gachaPulls = 0 // 本局扭蛋总抽数（结算/观察用）
    var merc: Monster? = null
    var mercKind = -1 // 0 剑士 / 1 弓手 / 2 法师，-1 = 未雇佣
    var mercCrossed = false // v4.71：本局雇佣兵曾活着跨入下一层（成就「佣兵同袍」判定，入 parts[49] 第 7 值）
    var mercHp = 0; var mercMaxHp = 0
    var mercDmg = 0 // 单次命中伤害快照
    private var mercAtkCd = 0f
    private var mercFollowing = false
    fun mercAlive(): Boolean = merc!= null && mercKind in MERC_NAMES.indices && mercHp > 0
    /** 本层商人展示的雇佣兵职业（层轮换，纯函数不掷随机）。 */
    fun mercOfferKind(): Int = (effFloor() - 1).mod(MERC_NAMES.size)
    fun mercPrice(): Int = shopPrice(MERC_PRICE_BASE + MERC_PRICE_PER_FLOOR * effFloor())
    fun gachaPrice(): Int = shopPrice(GACHA_PRICE)
    // ---- v4.15：机械师炮台（瞬时实体，不入存档、不进 monsters，与 ally 同口径）----
    // 固定部署、不可被怪攻击（地形物口径，怪不索敌它）；同时只存在一座，
    // 再部署顶替；换层/连战换轮/真死/读档消散（dismissAlly 同批收口点）。
    var turretFx = -99f; var turretFy = -99f  // 位置（格坐标；-99 = 未部署）
    var turretT = 0f                          // 剩余存续（秒）
    var turretMaxT = TURRET_DURATION          // 本座总存续（GameView 存续环现算）
    var turretAngle = 0f                      // 炮管朝向（渲染用，索敌时更新）
    private var turretCd = 0f
    fun turretActive(): Boolean = turretT > 0f && turretFx > -50f
    /** v4.15：炮台单发伤害——当前武器基准 ×40%（过载模块 +30%/层），现算口径同宠物。 */
    fun turretDamage(): Int = max(1, (weaponHitDamage(weapon) * TURRET_DMG_FRAC *
        (1f + MECH_OVERLOAD_MUL * talentCount(T_MECH_OVERLOAD)) * treeMul(TK_SKDMG)).roundToInt())   // v4.83 高爆弹药/战争机器
    // ---- v4.6：宠物团子（瞬时实体，不入存档、不进 monsters 列表，与 ally 同口径）----
    // 携带开关与升级等级是局外量：MainActivity 开局/读档时随 metaLv 一并快照写入
    // （meta_run_snapshot 尾部五字段，v4.11 追加进化解锁/形态两字段），局内改不了；
    // 位置/攻击 CD/蹦跳相位全瞬时。
    var petOn = true            // 携带开关快照（默认开：直接拥有）
    var petPickLv = 0           // 拾取范围等级快照（0..PET_PICK_MAX_LV）
    var petAtkLv = 0            // 攻击型解锁快照（0/1）
    var petEvoUnlocked = false  // v4.11：进化「团团」解锁快照（前置攻击型，残响页 400 解锁）
    var petEvoForm = false      // v4.11：当前形态快照（true=团团；未解锁时恒不生效，防改 prefs 白嫖）
    var petBranch = 0           // v4.85：二段分支快照（0 未选/1 拾光/2 战泡；入 parts[54]）
    var petFx = -99f; var petFy = -99f   // 位置（格坐标；-99 = 未就位，首帧瞬移到玩家身边）
    var petFace = 1             // 朝向（1 右 / -1 左，GameView 翻转精灵用）
    var petMoving = false       // 本帧是否在跟随移动（蹦跳频率/帧选择用）
    var petHopT = 0f            // 蹦跳相位（秒，GameView 正弦取高/压扁）
    private var petAtkCd = 0f
    var petSkillCdT = 0f            // v4.16：主动技冷却剩余（瞬时量不入档，读档归零同技能口径）
    private var petFloorSeen = -1   // 上次就位层号：换层/读档（置 -1）触发瞬移
    /** v4.11：进化形态是否生效（已解锁且当前形态选团团；形态即数值开关）。 */
    fun petEvolved(): Boolean = petEvoUnlocked && petEvoForm
    /** v4.85：二段分支是否生效（已选且当前为进化形态；切回团子全关）。 */
    fun petBranchActive(branch: Int): Boolean = petEvolved() && petBranch == branch
    /** v4.11：宠物当前名字（残响页/播报随形态变化；v4.85 分支生效带前缀）。 */
    fun petName(): String = when {
        petBranchActive(1) || petBranchActive(2) -> PET_BRANCH_NAMES[petBranch] + PET_EVO_NAME
        petEvolved() -> PET_EVO_NAME
        else -> PET_NAME
    }
    /** v4.6：宠物当前拾取半径（基础 + 升级；v4.11 进化形态再 +1.0 格）。 */
    fun petPickRange(): Float = (PET_PICK_BASE + PET_PICK_PER_LV * petPickLv +
        (if (petEvolved()) PET_EVO_PICK_BONUS else 0f) +
        (if (petOn && resonanceId() >= 0) PET_RESONANCE_PICK else 0f)) *   // v4.50 驯兽共鸣
        (if (petBranchActive(1)) PET_BRANCH_PICK_MUL else 1f)   // v4.85 拾光
    /** v4.50：宠物羁绊是否激活（携带宠物+该套装达2件档；4件不叠加、脱装回退）。 */
    fun petBondActive(setId: Int): Boolean = petOn && setTier(setId) >= 1
    /** v4.50：当前激活的宠物羁绊文案（背包/图鉴披露；无激活返回空表）。 */
    fun petBondLines(): List<String> =
        SET_NAMES.indices.filter { petBondActive(it) }.map { "🐾 " + PET_BOND_DESC[it] }
    /** v4.50：主动技冷却现算（霜语羁绊 45→40 秒）。 */
    fun petSkillCd(): Float = if (petBondActive(SET_FROST)) PET_BOND_FROST_CD else PET_SKILL_CD
    /** v4.50：主动技量乘区（守望羁绊 ×1.10，治愈/护罩/风暴同口径）。 */
    fun petSkillMul(): Float = if (petBondActive(SET_WATCHER)) PET_BOND_WATCHER_MUL else 1f
    /** v4.6：泡泡单发伤害——当前武器单发基准的 30%（v4.11 进化形态 45%；
     *  weaponHitDamage 漏斗现算，换武器/吃增益即刻跟随；与盟友召唤瞬间快照不同，
     *  宠物是常驻伙伴）。 */
    fun petDamage(): Int = max(1, (weaponHitDamage(weapon) *
        (if (petEvolved()) PET_EVO_DMG_FRAC else PET_DMG_FRAC) *
        (if (petBondActive(SET_EMBER)) PET_BOND_EMBER_MUL else 1f) *
        (if (petBranchActive(2)) PET_BRANCH_DMG_MUL else 1f)).roundToInt())   // v4.50 熔火羁绊 / v4.85 战泡
    /** v4.11：吐泡泡间隔（团子 2.0 秒 / 团团 1.6 秒）。 */
    fun petAtkInterval(): Float = (if (petEvolved()) PET_EVO_ATK_CD else PET_ATK_CD) *
        (if (petBondActive(SET_GALE)) PET_BOND_GALE_MUL else 1f) *   // v4.50 疾风羁绊
        (if (petBranchActive(2)) PET_BRANCH_CD_MUL else 1f)   // v4.85 战泡
    // ---- v4.13：武器熟练度（局外养成量，prefs wp_mastery_<type>）----
    // 与残响轨不同：本局内累计即时生效（升级当场涨伤），MainActivity 开局/读档时
    // 把 prefs 计数灌入本数组，局内增量经 masteryPersistHook 节流落盘（每 20 杀/
    // 升级/结算/存档/导出时 flush；进程被杀最多丢未 flush 的 ≤19 杀）。不进游戏
    // 存档、不碰双流 RNG——每日/每周同种子布局确定性不变，伤害差属养成差异
    // （与残响轨同口径）。归属：击杀致死来源为武器（SRC_WEAPON，含雷电链/溅射
    // 等武器衍生）记当时主武器；毒 tick 致死且带武器毒层（poisonLayers>0）记毒弩
    // 本型；技能/天赋/宠物/盟友/燃/地形/爆裂波及不记；回声分身不计（killMonster
    // 拦截段在记数之前 return）。
    val wpMasteryKills = IntArray(WP_NAMES.size)
    private val masteryDirty = BooleanArray(WP_NAMES.size)
    private var masteryUnsaved = 0
    var masteryPersistHook: ((Int, Int) -> Unit)? = null
    fun masteryLv(type: Int): Int =
        if (type in WP_NAMES.indices) masteryLvOf(wpMasteryKills[type]) else 0
    /** 熟练乘区（weaponHitDamage 漏斗独立乘区，与进化/词条并列连乘；0 级恒 1.0）。 */
    fun masteryMul(type: Int): Float = 1f + MASTERY_DMG_PER_LV * masteryLv(type)
    /** 图鉴/背包共用的熟练行文案（等级 + 累计击杀 + 距下一级/满级 + 伤害加成）。 */
    fun masteryLine(type: Int): String {
        if (type !in WP_NAMES.indices) return ""
        val kills = wpMasteryKills[type]; val lv = masteryLvOf(kills)
        val bonus = if (lv > 0) " · 伤害 +${lv * 2}%" else ""
        return if (lv >= MASTERY_THRESHOLDS.size)
            "🎖 熟练 Lv.$lv（满级）· 累计击杀 $kills$bonus"
        else "🎖 熟练 Lv.$lv · 累计击杀 $kills（距 Lv.${lv + 1} 还差 ${MASTERY_THRESHOLDS[lv] - kills}）$bonus"
    }
    /** 记一杀到某武器型：升级即时飘字+落盘，平时攒满 MASTERY_FLUSH_EVERY 杀落盘。 */
    private fun creditMastery(type: Int) {
        if (type !in WP_NAMES.indices) return
        val before = masteryLvOf(wpMasteryKills[type])
        wpMasteryKills[type]++
        masteryDirty[type] = true
        masteryUnsaved++
        val after = masteryLvOf(wpMasteryKills[type])
        if (after > before) {
            floaters.add(FloatText(fx, fy - 1.45f, 1.1f,
                "🎖 ${WP_NAMES[type]}熟练 Lv.$after！伤害 +${after * 2}%", 0xFFF5C542.toInt(), true))
            sfx("levelup")
            say("${WP_NAMES[type]}熟练度升到 Lv.$after，伤害 +${after * 2}%。")
            flushMastery()
        } else if (masteryUnsaved >= MASTERY_FLUSH_EVERY) flushMastery()
    }
    /** 把未落盘的熟练增量经钩子写回 prefs（结算/存档/导出/切后台前由 Activity 调）。 */
    fun flushMastery() {
        if (masteryUnsaved == 0) return
        for (t in WP_NAMES.indices) if (masteryDirty[t]) {
            masteryPersistHook?.invoke(t, wpMasteryKills[t])
            masteryDirty[t] = false
        }
        masteryUnsaved = 0
    }
    private var contactTickT = 0f              // 接触伤害全局节拍（任意怪贴身共用）
    private var watcherRegenAcc = 0f           // v2.8：守望者 4 件脱战回血的小数累加器（整点才落 hp）

    fun talentCount(id: Int): Int = talents.count { it == id }
    fun hasTalent(id: Int): Boolean = talents.contains(id)

    // ---- v3.13：天赋羁绊（现算量：只读 talents 实时算，不入存档、不消耗随机流，读档自动复现） ----
    fun bondHeld(bond: Int): Int = bondCountOf(talents, bond)
    fun bondOn(bond: Int): Boolean = bondActiveOf(talents, bond)
    fun activeBonds(): List<Int> = BOND_NAMES.indices.filter { bondOn(it) }
    /** 狂战羁绊：暴伤倍率加项（与熔火 4 件 setCritDmgAdd 并列相加）。 */
    private fun bondCritDmgAdd(): Float = if (bondOn(BOND_RAGE)) BOND_CRITDMG_ADD else 0f
    /** 疾风羁绊：移速独立乘区。 */
    private fun bondSpeedMul(): Float = if (bondOn(BOND_SWIFT)) BOND_SPEED_MUL else 1f
    /** 疾风羁绊：技能冷却独立乘区（施放瞬间现算——羁绊可能在本局中途激活，不能在 applyCharacter 定死）。 */
    private fun bondSkillCdMul(): Float = if (bondOn(BOND_SWIFT)) BOND_SKILL_CD_MUL else 1f
    // v4.8：法师专属·奥术回路并入技能 CD 收口（−12%/层，与疾风羁绊乘区并列连乘；
    // 只有法师能持有该天赋，其余角色 talentCount 恒 0、数值不变）
    private fun startSkillCd() {
        skillCdT = skillCdMax * bondSkillCdMul() * contractSkillCdMul() * factorSkillCdMul() *   // v4.67 迟滞
            (1f - MAGE_CIRCUIT_CD * talentCount(T_MAGE_CIRCUIT)) * treeMul(TK_SKCD)   // v4.83 技能树
    }

    private fun applyCharacter() {
        // v2.3：刺客 charCrit=20（全角色最高）、charSpeedMul=1.15（全角色最快），与低血（28）对冲
        charCrit = when (character) {
            CHAR_RANGER -> 15
            CHAR_ASSASSIN -> 20
            CHAR_SUMMONER -> 5   // v3.5：唤魂者暴击 +5pt（本体中庸，输出靠盟友分担）
            else -> 0
        }
        charRegenMul = if (character == CHAR_MAGE) 1.28f else 1f   // v4.39 数值: 法师回能x1.5->x1.28手枪占空89%->84%(首评修一轮)
        charSpeedMul = when (character) {
            CHAR_KNIGHT -> 0.97f
            CHAR_RANGER -> 1.12f
            CHAR_ASSASSIN -> 1.15f
            CHAR_SUMMONER -> 1.02f   // v3.5：唤魂者移速 ×1.02
            CHAR_ALCHEMIST -> 1.05f   // v3.23：炼金术士移速 ×1.05（跑图囤药/投瓶走位）
            else -> 1f
        }
        skillCdMax = SKILL_CD[character]
    }

    // ---- v2.3：改装件有效值（天赋「改装大师」在此统一放大，各结算点只调这里） ----
    // 放大口径：效果的「增量部分」×MOD_MASTER_BOOST（无天赋时 ×1.0 与旧版逐值一致）；
    // 穿透芯的穿透次数是整数 +1 不缩放（只放大近战弧宽增量），在挥砍处单独处理。
    fun modBoost(): Float = (if (hasTalent(T_MODMASTER)) MOD_MASTER_BOOST else 1f) *
        (if (character == CHAR_MECHANIC) MECH_MOD_BOOST else 1f)   // v4.15：工匠被动并入收口连乘
    fun effModDmgMul(w: Weapon): Float =
        if (w.hasMod(MOD_DMG)) 1f + (MOD_DMG_MUL - 1f) * modBoost() else 1f
    /** 疾射机簧的有效速率倍率：间隔系数先按增量放大，再取倒数（旧口径 ÷0.85）。 */
    fun effModRateMul(w: Weapon): Float =
        if (w.hasMod(MOD_RATE)) 1f / (1f - (1f - MOD_RATE_MUL) * modBoost()) else 1f
    fun effModCritAdd(w: Weapon): Float =
        if (w.hasMod(MOD_CRIT)) MOD_CRIT_ADD * modBoost() else 0f
    fun effModSpeedMul(w: Weapon): Float =
        if (w.hasMod(MOD_SPEED)) 1f + (MOD_SPEED_MUL - 1f) * modBoost() else 1f
    fun effModLeechRate(w: Weapon): Float =
        if (w.hasMod(MOD_LEECH)) MOD_LEECH_RATE * modBoost() else 0f

    // ================= v3.14：武器词条效果（照 effMod* 路子：只认传入武器本体） =================
    /** 词条档位系数（下标 = 武器品质；普通武器恒无词条、不会查到 0 档）。 */
    fun affixTierMul(w: Weapon): Float = WAFF_TIER_MUL[w.rarity]
    /** 锋利/沉重：伤害乘区（weaponHitDamage 武器属乘区，与增幅线圈、进化乘区并列）。 */
    fun effAffixDmgMul(w: Weapon): Float = when (w.affix) {
        WAFF_SHARP -> 1f + WAFF_SHARP_DMG * affixTierMul(w)
        WAFF_HEAVY -> 1f + WAFF_HEAVY_DMG * affixTierMul(w)
        else -> 1f
    }
    /** 疾风/沉重：攻速乘区（effRateMul 武器属乘区，与疾射机簧同路；沉重是负面那头）。 */
    fun effAffixRateMul(w: Weapon): Float = when (w.affix) {
        WAFF_SWIFT -> 1f + WAFF_SWIFT_RATE * affixTierMul(w)
        WAFF_HEAVY -> 1f - WAFF_HEAVY_RATE * affixTierMul(w)
        else -> 1f
    }
    /** 鹰眼：暴击加项（pt，Float 口径，与鹰眼镜片同列相加）。 */
    fun effAffixCritAdd(w: Weapon): Float =
        if (w.affix == WAFF_EAGLE) WAFF_EAGLE_CRIT * affixTierMul(w) else 0f
    /** 汲血：吸血率（与吸血核心相加后同走 leechPool 收口）。 */
    fun effAffixLeechRate(w: Weapon): Float =
        if (w.affix == WAFF_LEECH) WAFF_LEECH_RATE * affixTierMul(w) else 0f
    /** 轻盈：移速乘区（playerSpeed 武器属乘区，与疾行配重并列）。 */
    fun effAffixSpeedMul(w: Weapon): Float =
        if (w.affix == WAFF_LIGHT) 1f + WAFF_LIGHT_SPEED * affixTierMul(w) else 1f
    /** 屠戮：对精英/Boss 的伤害乘区（damageMonster 内按目标类型结算，不进 weaponHitDamage）。 */
    fun affixSlayerMul(w: Weapon): Float =
        if (w.affix == WAFF_SLAYER) 1f + WAFF_SLAYER_DMG * affixTierMul(w) else 1f
    /** 回响：击杀返还冷却的触发概率（killMonster 内结算）。 */
    fun affixEchoChance(w: Weapon): Float =
        if (w.affix == WAFF_ECHO) WAFF_ECHO_CHANCE * affixTierMul(w) else 0f

    /** v2.3：残响共鸣——局外成长总等级（metaLv 六系之和，满 30）×0.6%，封顶 +18%。 */
    fun metaResonanceMul(): Float =
        if (hasTalent(T_RESONANCE)) 1f + min(RESONANCE_CAP, RESONANCE_PER_LV * metaLv.sum()) else 1f

    /** v3.3：回响之力（专属天赋）——武器伤害 +3% × 本局周目数（无天赋或非 NG 局 =1.0 不变）。 */
    fun echoDmgMul(): Float =
        if (hasTalent(T_ECHO)) 1f + ECHO_DMG_PER_NG * effNgLevel() else 1f

    /** v2.3：踏风步——翻滚冷却系数（无天赋 =1.0，旧行为不变）。
     *  v2.8：疾风 4 件再连乘 SET_GALE_ROLL_MUL（两路独立乘区，可叠至 ×0.6）。
     *  v3.9：灵巧作第三路独立乘区连乘，最终值统一钳下限 ATTR_ROLL_CD_FLOOR（0.6）——
     *  旧两路叠满恰为 0.8×0.75=0.6，下限不改变既有数值，只防三路叠乘穿底。 */
    fun rollCdMul(): Float = max(ATTR_ROLL_CD_FLOOR,
        (if (hasTalent(T_WINDSTEP)) WINDSTEP_ROLL_CD_MUL else 1f) *
            (if (setTier(SET_GALE) >= 2) SET_GALE_ROLL_MUL else 1f) *
            attrRollMul())

    // ---- v2.7：防具词条汇总与漏斗接入（各结算漏斗只在此取乘区/加项，不散落） ----
    /** 穿戴事件钩子（与 trialClearHook 同模式：Game 只报事件，成就「铁壁」判定归 MainActivity）。 */
    var armorEquipHook: (() -> Unit)? = null

    /** v3.1：图鉴遭遇钩子——房间首次被标记 visited 时，对该房在场怪物逐类触发（Boss 在 Boss 房同点触发）。图鉴收集与成就「博学者」判定归 MainActivity（存 prefs codex_mon）。 */
    var monsterSeenHook: ((Int) -> Unit)? = null

    /** v3.1：图鉴武器钩子——武器易主收口点触发（开局初始武器 / 宝箱选取 / 地面换装 / 商店购买 / 赌徒兜底直给），参数为武器类型。图鉴收集归 MainActivity（存 prefs codex_wp）。 */
    var weaponGainHook: ((Int) -> Unit)? = null
    /** v3.11：武器进化钩子——tryEvolve 成功时触发一次（参数为武器类型）。成就「进化者」与图鉴觉醒标记归 MainActivity（存 prefs codex_evo_wp）。 */
    var evolveHook: ((Int) -> Unit)? = null

    /** v3.1：图鉴改装钩子——改装件进背包时触发（gainMod 收口 + 商店购买直加背包一处），参数为改装件 id。图鉴收集归 MainActivity（存 prefs codex_mod）。 */
    var modGainHook: ((Int) -> Unit)? = null

    /** v4.8：图鉴天赋钩子——resolveTalent 领悟成功时触发，参数为天赋 id。图鉴收集归 MainActivity（存 prefs codex_talent，Long 位掩码）。 */
    var talentGainHook: ((Int) -> Unit)? = null
    fun armorAffixSum(id: Int): Int = armorPieces.sumOf { it?.affixVal(id) ?: 0 }
    fun armorSpeedMul(): Float = 1f + armorAffixSum(AFF_ARMOR_SPEED) / 100f
    fun armorDmgMul(): Float = 1f + armorAffixSum(AFF_ARMOR_DMG) / 100f
    fun armorGoldMul(): Float = 1f + armorAffixSum(AFF_ARMOR_GOLD) / 100f
    fun armorXpMul(): Float = 1f + armorAffixSum(AFF_ARMOR_XP) / 100f

    // ---- v2.8：套装汇总（件数实时数 armorPieces，换装即重算、无缓存状态可漂移） ----
    fun setCount(setId: Int): Int = armorPieces.count { it?.setId == setId }
    /** 套装档位：0 未激活 / 1 = 2 件档 / 2 = 4 件档。2+2 双套各拿 1 档是预期搭配。 */
    fun setTier(setId: Int): Int = when { setCount(setId) >= 4 -> 2; setCount(setId) >= 2 -> 1; else -> 0 }
    /** 守望者 2 件的生命加成（与防具生命词条共用 refreshArmorHp 的差值烘入口径）。 */
    fun watcherHpBonus(): Int = if (setTier(SET_WATCHER) >= 1) SET_WATCHER_HP else 0
    fun setSpeedMul(): Float {
        var m = 1f
        if (setTier(SET_GALE) >= 1) m *= SET_GALE_SPEED2
        if (setTier(SET_GALE) >= 2) m *= SET_GALE_SPEED4
        if (resonanceId() == 4) m *= RES_GALE_FROST_SPEED   // v4.16：霜风共鸣
        return m
    }
    fun setDmgMul(): Float = (if (setTier(SET_EMBER) >= 1) SET_EMBER_DMG else 1f) *
        (if (resonanceId() == 1) RES_WATCHER_EMBER_DMG else 1f)   // v4.16：熔心守望共鸣
    fun setCritAdd(): Float = (if (setTier(SET_EMBER) >= 2) SET_EMBER_CRIT else 0f) +
        (if (resonanceId() == 3) RES_GALE_EMBER_CRIT else 0f)     // v4.16：疾火共鸣
    fun setCritDmgAdd(): Float = if (setTier(SET_EMBER) >= 2) SET_EMBER_CRITDMG else 0f
    fun setGoldMul(): Float = (if (setTier(SET_FROST) >= 2) SET_FROST_GOLD else 1f) *
        (if (resonanceId() == 5) RES_EMBER_FROST_GOLD else 1f)    // v4.16：霜火共鸣
    fun setXpMul(): Float = if (setTier(SET_FROST) >= 1) SET_FROST_XP else 1f
    fun setPotionMul(): Float = (if (setTier(SET_FROST) >= 2) SET_FROST_POTION else 1f) *
        (if (resonanceId() == 2) RES_WATCHER_FROST_POTION else 1f) // v4.16：霜心守望共鸣

    /** v4.16：当前共鸣 id（-1 无）。恰好两套各 ≥2 件（4 槽 2+2）才触发；
     *  单套 4 件时只有一套 ≥2 件、天然不触发——共鸣与 4 件档互斥取舍。
     *  实时数 armorPieces、换装即重算，无缓存状态可漂移（同套装汇总口径）。 */
    fun resonanceId(): Int {
        val active = SET_NAMES.indices.filter { setCount(it) >= 2 }
        if (active.size != 2) return -1
        return RESONANCE_PAIRS.indexOfFirst { it[0] == active[0] && it[1] == active[1] }
    }

    /** v4.16：共鸣展示行（背包套装进度区/图鉴共用文案口径；无共鸣返回空串）。 */
    fun resonanceLine(): String {
        val r = resonanceId()
        if (r < 0) return ""
        val (a, b) = RESONANCE_PAIRS[r][0] to RESONANCE_PAIRS[r][1]
        return "✨ 共鸣「${RESONANCE_NAMES[r]}」（${SET_NAMES[a]}×${SET_NAMES[b]}）：${RESONANCE_DESC[r]}" +
            (if (petOn) "\n🐾 驯兽共鸣：宠物拾取半径 +0.3 格" else "")   // v4.50
    }

    // ---- v3.15：药水改造收口（计数读写只走这三个函数，商店/掉落/拾取/UI 共用） ----
    fun elixirCount(kind: Int): Int = when (kind) {
        ELIX_BIG -> bigPotions
        ELIX_RAGE -> ragePotions
        ELIX_SHIELD -> shieldPotions
        else -> 0
    }

    /** 药剂库存上限现算（v3.23：炼金术士 +ALCH_CAP_BONUS；deserialize 校验按存档角色同口径现算）。
     *  v3.26：紧箍契约 −CONTRACT_CAP_CUT（下限 1）——「四种药水上限」含三种药剂，与
     *  CONTRACT_COST 文案一致；无契约逐值不变。注意：deserialize 的药剂数量校验按
     *  角色口径（不含契约）——契约只降上限、局内存量永不超过基础上限，校验仍成立。 */
    fun elixirCap(kind: Int): Int =
        ((if (kind in ELIX_CAPS.indices) ELIX_CAPS[kind] else 0) + (if (isAlchemist()) ALCH_CAP_BONUS else 0) -
            (if (contractId == CT_TIGHTCAP) CONTRACT_CAP_CUT else 0)).coerceAtLeast(1)

    /** 入库一瓶：未满则计数 +1 返回 true；已满/种类非法返回 false（调用方按各自满包口径处理）。 */
    fun gainElixir(kind: Int): Boolean {
        if (kind !in ELIX_NAMES.indices || elixirCount(kind) >= elixirCap(kind)) return false
        when (kind) {
            ELIX_BIG -> bigPotions++
            ELIX_RAGE -> ragePotions++
            ELIX_SHIELD -> shieldPotions++
        }
        return true
    }

    /** v3.23：当前角色是否为炼金术士（被动「炼金亲和」的全部判定只走这里）。 */
    fun isAlchemist(): Boolean = character == CHAR_ALCHEMIST

    /** 炼金亲和·效果乘区（回复/护盾）：非炼金术士恒 1.0，与旧版逐值一致。 */
    // v4.8：炼金术士专属·药性催化并入药效收口（+15%/层，与亲和 +30% 并列连乘）
    private fun alchEffectMul(): Float =
        if (isAlchemist()) ALCH_EFFECT_MUL * (1f + ALCH_CATALYST_MUL * talentCount(T_ALCH_CATALYST)) else 1f

    /** 护盾药剂的护盾量 = 当前生命上限 ×30%（四舍五入、下限 1；喝下瞬间按当时上限定值，之后上限变化不追溯）。
     *  v3.23：炼金术士 ×ALCH_EFFECT_MUL（收口在此一处）。 */
    fun shieldAmount(): Int = max(1, (maxHp * SHIELD_FRAC * alchEffectMul()).roundToInt())

    /** 回复药共用回复量：上限 ×frac ×药剂精通天赋 ×霜语 4 件（普通药水 frac=2/5、大药水 0.70 同口径）。
     *  v3.23：炼金术士再乘炼金亲和 ×ALCH_EFFECT_MUL（独立乘区、并列相乘）。
     *  v3.26：苦行契约再乘回复乘区 ×0.75（独立乘区；无契约恒 1.0 逐值不变）。 */
    private fun potionHeal(frac: Float): Int =
        // v4.53：难度回复乘区（非简单 ×0.875，普通药水 40%→35%；简单逐值不变）
        max(1, (maxHp * frac * DifficultyLogic.potionHealMul(difficulty) * (1f + 0.2f * talentCount(T_POTION)) * setPotionMul() * alchEffectMul() * contractHealMul() * factorHealMul() * treeMul(TK_POTION)).roundToInt())   // v4.83 技能树·生命原液   // v4.67 贫瘠

    /** 普通药水库存上限现算（v3.23 收口：此前 9 瓶硬编码散落 8 处；炼金术士 +ALCH_CAP_BONUS）。
     *  v3.26：紧箍契约 −CONTRACT_CAP_CUT（下限 1；无契约逐值不变）。 */
    fun potionCap(): Int = (POTION_CAP_BASE + (if (isAlchemist()) ALCH_CAP_BONUS else 0) -
        (if (contractId == CT_TIGHTCAP) CONTRACT_CAP_CUT else 0)).coerceAtLeast(1)

    /** 单次减伤的实际抵扣：定值防御，但封顶为来袭伤害的 ARMOR_DEF_CAP_FRAC（见常数注释）。 */
    fun effArmorDef(rawAtk: Int): Int = min(def, (rawAtk * ARMOR_DEF_CAP_FRAC).toInt())

    /**
     * 装备页减伤估算口径：本层普通怪（非 Boss 的 9 种）平均攻击下的期望减伤率——
     * 攻击取 makeMonster 同公式（基础 + 层/3，再乘难度/试炼/狂怒乘区），减伤取
     * effArmorDef ÷（攻击 + 0.5）（0.5 = damagePlayer 随机项 rnd.nextInt(0,2) 的期望）。
     */
    fun armorReductionEstimate(): Float {
        var sum = 0f; var n = 0
        for (t in MON_BASE.indices) {
            if (t == M_OGRE || t == M_DEMON || t == M_ABYSS) continue
            val atk = ((MON_BASE[t][1] + floor / 3) * diffAtkMul() *
                (if (trialActive) TRIAL_STAT_MUL else 1f) *
                (if (floorMutation == MUT_FURY) MUT_FURY_ATK_MUL else 1f)).roundToInt().coerceAtLeast(1)
            sum += effArmorDef(atk).toFloat() / (atk + 0.5f); n++
        }
        return if (n == 0) 0f else sum / n
    }

    /**
     * 穿上一件防具（地面拾取/宝箱/商店三路共用收口）：返回被换下的旧件（空槽 = null，
     * 落地与否由调用方按各自路径处理）。生命词条经 refreshArmorHp 差值结算；
     * 穿戴后触发 armorEquipHook（成就「铁壁」在钩子侧判定）。
     */
    fun equipArmor(piece: ArmorPiece): ArmorPiece? {
        val old = armorPieces[piece.slot]
        armorPieces[piece.slot] = piece
        refreshArmorHp()
        armorEquipHook?.invoke()
        return old
    }

    /** 生命差值结算：maxHp 只按「当前防具生命总量 − 已烘入量」增减（涨上限不白送当前血，
     *  降上限时 hp 随之夹取），与升级 +8、咪噜活力 ±10 等其他 maxHp 来源互不干扰。
     *  v2.8：「防具生命总量」= 生命词条之和 + 守望者 2 件加成（watcherHpBonus），同口径烘入。 */
    private fun refreshArmorHp() {
        val now = armorAffixSum(AFF_ARMOR_HP) + watcherHpBonus()
        val delta = now - armorHpApplied
        if (delta != 0) {
            maxHp = max(1, maxHp + delta)
            hp = min(hp, maxHp)
            armorHpApplied = now
        }
    }

    // ---- v3.9：四维属性漏斗（各结算漏斗只在此取乘区/加项；全 0 点时逐值 = 无加成） ----
    /** 力量：武器伤害乘区（weaponHitDamage 独立乘区）。 */
    fun attrStrMul(): Float = 1f + ATTR_STR_PER * attrs[ATTR_STR]
    /** 敏捷：暴击加项（pt，Float 口径，与慧眼/鹰眼镜片同列相加）。 */
    fun attrCritAdd(): Float = ATTR_AGI_CRIT_PER * attrs[ATTR_AGI]
    /** 敏捷：移速乘区（playerSpeed 独立乘区）。 */
    fun attrSpeedMul(): Float = 1f + ATTR_AGI_SPEED_PER * attrs[ATTR_AGI]
    /** 灵巧：攻速乘区（effRateMul 独立乘区）。 */
    fun attrRateMul(): Float = 1f + ATTR_DEX_RATE_PER * attrs[ATTR_DEX]
    /** 灵巧：翻滚冷却原始乘区（可低于 0.6，总下限在 rollCdMul 统一钳）。 */
    fun attrRollMul(): Float = 1f - ATTR_DEX_ROLL_PER * attrs[ATTR_DEX]

    /** 体魄生命差值结算：与 refreshArmorHp 并列的第二条烘焙线，口径完全一致——
     *  maxHp 只按「当前体魄总量 − 已烘入量」增减（加点只抬上限不白送当前血，
     *  洗点扣回时 hp 随之夹取），与防具词条/升级 +8/血契等其他 maxHp 来源互不干扰。 */
    private fun refreshAttrHp() {
        val now = attrs[ATTR_VIT] * ATTR_VIT_HP
        val delta = now - attrHpApplied
        if (delta != 0) {
            maxHp = max(1, maxHp + delta)
            hp = min(hp, maxHp)
            attrHpApplied = now
        }
    }

    /** 分配 1 点属性：0=成功 1=无可用点数 2=属性 id 越界。体魄即时经 refreshAttrHp 生效。 */
    fun allocateAttr(id: Int): Int {
        if (id !in ATTR_NAMES.indices) return 2
        if (attrPoints <= 0) return 1
        attrPoints--
        attrs[id]++
        if (id == ATTR_VIT) refreshAttrHp()
        return 0
    }

    /**
     * 铁匠洗点：RESPEC_PRICE 金币，已分配点数全部退回未分配池（体魄烘焙同步扣回）。
     * 0=成功 1=金币不够 2=无点可洗。委托奖励 forgeFree 只认开刃/防具强化，
     * 不适用于洗点（洗点是属性服务、不是锻造）——此处绝不读 forgeFree。
     */
    fun tryRespec(): Int {
        val spent = attrs.sum()
        if (spent <= 0) return 2
        if (gold < RESPEC_PRICE) return 1
        gold -= RESPEC_PRICE
        attrs.fill(0)
        attrPoints += spent
        refreshAttrHp()
        sfx("levelup")
        return 0
    }

    /**
     * v3.11：铁匠武器进化——当前手持武器改装槽装满（weapon.mods.size == slotCount）
     * 且未进化时，花 EVO_PRICE 金币质变为觉醒形态（标志写回武器本体、随编码走）。
     * 0=成功 1=金币不够 2=改装未装满 3=已进化。委托奖励 forgeFree 只认开刃/防具强化，
     * 不适用于进化（进化是质变服务、不是锻造，与洗点同口径）——此处绝不读 forgeFree。
     */
    fun tryEvolve(form: Int = 1): Int {
        if (form !in 1..2) return 4
        if (weapon.evolved > 0) return 3
        if (weapon.mods.size < weapon.slotCount()) return 2
        if (gold < EVO_PRICE) return 1
        gold -= EVO_PRICE
        weapon.evolved = form
        sfx("levelup")
        say("【${weapon.displayName()}】完成了进化！${if (form == 1) EVO_DESC[weapon.type] else EVO_B_DESC[weapon.type]}。")
        evolveHook?.invoke(weapon.type)   // v3.11：成就「进化者」+ 图鉴觉醒标记（MainActivity）
        return 0
    }

    /**
     * v4.84：铁匠二段进化「升华」——当前手持武器已进化且强化 ≥EVO2_ENHANCE_REQ 时，
     * 花 EVO2_PRICE 金币二选一（1 专精 / 2 共鸣），不可逆、标志写回武器本体随编码走。
     * 0=成功 1=金币不够 2=强化未达门槛 3=已升华 4=分支非法 5=尚未进化。
     * forgeFree 不适用（与 tryEvolve 同口径，绝不读 forgeFree）。
     */
    fun tryEvolve2(branch: Int): Int {
        if (branch !in 1..2) return 4
        if (weapon.evo2 > 0) return 3
        if (weapon.evolved <= 0) return 5
        if (weapon.enhanceLv < EVO2_ENHANCE_REQ) return 2
        if (gold < EVO2_PRICE) return 1
        gold -= EVO2_PRICE
        weapon.evo2 = branch
        sfx("levelup")
        say("【${weapon.displayName()}】完成了升华·${EVO2_NAMES[branch]}！${evo2Desc(branch)}。")
        return 0
    }

    /**
     * v3.14：铁匠洗练词条——REFORGE_PRICE 金币重掷当前手持武器的词条：必出一条、八条等权，
     * 可能与原词条相同（手气口径，文案如实告知）；无词条武器洗练 = 补一条。
     * 重掷走战斗流 rnd（局内消费行为，不进生成流、不扰动每日/生成指纹的生成段）。
     * 0=成功 1=金币不够（无「无武器」态：玩家恒持有一把武器）。
     * 委托奖励 forgeFree 只认开刃/防具强化，不适用于洗练——此处绝不读 forgeFree。
     */
    fun tryReforgeAffix(): Int {
        if (gold < REFORGE_PRICE) return 1
        gold -= REFORGE_PRICE
        weapon.affix = rnd.nextInt(WAFF_NAMES.size)
        sfx("levelup")
        say("【${weapon.displayName()}】洗练完成——新词条：${weaponAffixText(weapon)}。")
        return 0
    }

    /** v3.11：进化伤害乘区（独立乘区，只认传入武器的 evolved 标志；未进化恒 1.0 不变）。 */
    private fun evoDmgMul(w: Weapon): Float =
        (if (w.evolved > 0) EVO_DMG_MUL else 1f) * (if (w.evo2 == 1) EVO2_DMG_MUL else 1f)   // v4.84 专精

    /** v3.11：进化攻速乘区——按「攻击间隔 ×0.92」落地：effRateMul 是速率乘区（越大越快），
     *  故取 1/0.92 ≈ ×1.087，与疾射机簧「间隔 ×0.85 ⇔ 速率 ÷0.85」同口径。未进化恒 1.0。 */
    private fun evoRateMul(): Float = if (weapon.evolved > 0) 1f / EVO_INTERVAL_MUL else 1f

    /** v3.11：当前手持武器是否为某类型的觉醒形态（命中特效判定用；投射物在飞行中
     *  无法换武器——换武器必经暂停弹窗，与既有 leech 读 weapon 的口径一致）。 */
    private fun evoOn(type: Int): Boolean = weapon.evolved == 1 && weapon.type == type
    /** v4.4：当前手持武器是否为某类型的 B 形态「狂怒」（与 evoOn 同口径）。 */
    private fun evoBOn(type: Int): Boolean = weapon.evolved == 2 && weapon.type == type

    fun playerSpeed(): Float =
        PLAYER_SPEED * charSpeedMul * (1f + 0.08f * talentCount(T_SPEED)) *
            (if (hasTalent(T_WINDSTEP)) WINDSTEP_SPEED_MUL else 1f) *   // v2.3：踏风步
            (if (burstT > 0f) 1.25f else 1f) *
            effModSpeedMul(weapon) *   // v1.15：疾行配重（v2.3 起经 effMod* 助手，含改装大师放大）
            effAffixSpeedMul(weapon) *   // v3.14：词条·轻盈（武器属移速乘区；无词条恒 1.0）
            armorSpeedMul() *   // v2.7：防具疾行词条
            attrSpeedMul() *   // v3.9：敏捷（每点 +0.5%，独立乘区）
            setSpeedMul() *   // v2.8：疾风套装（2 件 ×1.05、4 件再 ×1.04，独立乘区）
            (if (rushBuffActive == RUSH_BUFF_SWIFT) RUSH_BUFF_SWIFT_MUL else 1f) *   // v3.12：轮间增益·疾风（连战单轮，独立乘区）
            (if (rageT > 0f) RAGE_SPEED_MUL else 1f) *   // v3.15：狂暴药剂移速（独立乘区）
            bondSpeedMul() *   // v3.13：疾风羁绊（移速 +6%，独立乘区）
            (if (impBlessing == BLESS_SPEED) 1.08f else 1f) *   // v1.8：咪噜祝福·疾风
            metaSpeedMul(metaLv[META_SPEED]) * factorSpeedMul() *   // v2.1 疾步；v4.67 重靴 x0.92
            subSpeedMul() *   // v4.80：副武器被动（移速向）
            treeMul(TK_SPEED) *   // v4.83：技能树（移速向）
            terrainPlayerSpeedMul()   // v4.68：碎石/冰面站位现算

    private fun effRateMul(): Float = weapon.rateMul * (1f + 0.15f * talentCount(T_RATE)) *
        effModRateMul(weapon) *   // v1.15：疾射机簧（间隔 ×0.85 ⇔ 速率 ÷0.85；v2.3 起经 effMod* 助手）
        effAffixRateMul(weapon) *   // v3.14：词条·疾风/沉重（武器属攻速乘区；无词条恒 1.0）
        attrRateMul() *   // v3.9：灵巧（每点攻速 +1.5%，独立乘区）
        subRateMul() *   // v4.80：副武器被动（攻速向）
        treeMul(TK_RATE) *   // v4.83：技能树（攻速向）
        (if (weapon.evo2 == 2) EVO2_RATE_MUL else 1f) *   // v4.84 共鸣（手持）
        evoRateMul()   // v3.11：武器进化（间隔 ×0.92 ⇔ 速率 ÷0.92，独立乘区）
    // v2.1：慧眼是 +1.5pt/级的小数加项，故返回值改 Float（与鹰眼镜片的整数 +8pt 直接相加）；
    // 全 0 级时数值与旧 Int 版逐值相同（掷点改 nextFloat()*100，与 nextInt(100) 分布等价）。
    private fun effCritChance(base: Int): Float =
        base + charCrit + 10 * talentCount(T_CRIT) + (if (burstT > 0f) 30 else 0) +
            effModCritAdd(weapon) +   // v1.15：鹰眼镜片（v2.3 起经 effMod* 助手，改装大师时 +8→+10pt）
            effAffixCritAdd(weapon) +   // v3.14：词条·鹰眼（武器属暴击加项；无词条恒 0）
            armorAffixSum(AFF_ARMOR_CRIT) +   // v2.7：防具鹰眼词条（pt 直接相加）
            attrCritAdd() +   // v3.9：敏捷（每点 +0.8pt，Float 加项）
            setCritAdd() +   // v2.8：熔火 4 件暴击 +6pt（加项）
            metaCritAdd(metaLv[META_CRIT]) +   // v2.1：慧眼
            subCritAdd() +   // v4.80：副武器被动（暴击向）
            treeCritAdd() +   // v4.83：技能树（暴击向）
            (if (weapon.evo2 == 2) EVO2_CRIT_ADD else 0) +   // v4.84 共鸣（手持）
            contractCritAdd()   // v4.55：脆甲契约 +8 个百分点（无契约恒 0）

    // ---- 实时战斗状态 ----
    var energy = MAX_ENERGY
    private var lowEnergyHintT = 0f   // v4.38 玩法: 能量不足提示节流(瞬时量不入档)
    var invulnT = 0f
    var drainCdT = 0f   // v4.54 汲能玩家侧全局冷却（瞬时状态不入存档，读档归 0）
    var rollT = 0f; var rollCdT = 0f
    private var rollDx = 1f; private var rollDy = 0f
    private var fireCd = 0f; private var swingCd = 0f
    // v3.25：蓄能重炮蓄力状态（瞬时量不入存档）——chargeT 为已蓄秒数（GameView 读它画
    // 蓄力环）；shotChargeMul/shotChargeFrac 是松手开火瞬间传给 fireProjectiles 的一次性
    // 参数（发完即复位 1f/0f，其余武器恒走默认值、数值不变）
    var chargeT = 0f
    private var shotChargeMul = 1f
    private var shotChargeFrac = 0f
    var swingT = 0f; var swingAngle = 0f
    // v4.66：本次挥砍的挡弹判定几何（挥砍瞬间按武器射程/弧宽快照，swingT 窗口内有效）
    var swingRangeF = 0f; var swingArcF = 0f
    private var parryEnergyThisSwing = 0f   // v4.66：本秒窗口已回能量（每秒封顶 PARRY_ENERGY_CAP）
    private var parryEnergyResetT = 0f      // v4.66：回能封顶窗口剩余秒
    private var parryThisSwing = 0          // v4.66：本次挥砍已击落数（封顶 PARRY_MAX_PER_SWING）
    private var calmT = 0f
    var shake = 0f
    // v4.12：性能档位（0 流畅 / 1 均衡 / 2 省电）——GameView 帧率监测或设置手动档写入，
    // 只压表现层上限（粒子/飘字/Fx 并发、震幅），不碰数值与 RNG 抽取次数（见 Perf）
    var perfTier = Perf.TIER_SMOOTH
    var paused = true
    var beamT = 0f; var beamX = 0f; var beamY = 0f   // 激光渲染
    private var hazardT = 0f                        // 玩家地形伤害计时
    private var stairsHintT = 0f

    // ---- 输入 ----
    var joyX = 0f; var joyY = 0f
    var attackHeld = false
    var attackBufferT = 0f   // v4.36 评审团：攻击预输入缓冲（点按松手后保留 120ms，翻滚中点按不被吞）
    fun attackActive(): Boolean = attackHeld || attackBufferT > 0f
    // v4.78 输入缓冲：翻滚/技能/快切在 CD 尾段提前按键保留短窗，就绪即执行，
    // 窗口过期照常失效（旧版翻滚排队下一帧即被消费丢弃、技能/快切 CD 中按键全吞）
    private var rollBufferT = 0f
    private var skillBufferT = 0f
    private var swapBufferT = 0f
    var counterT = 0f   // v4.78 完美闪避反击窗剩余秒（瞬时量不入档，读档清零）
    fun queueRoll() { rollBufferT = PlayLogic.ROLL_BUFFER_S }

    // ---- 本层状态 ----
    var floor = 1
    var tiles = IntArray(W * H)
    var stairsX = -1; var stairsY = -1
    // ---- v2.4：试炼分岔状态（入存档 v11 尾段）----
    // trialNext：下楼瞬间由走哪扇门置位，generateFloor 开头消费为 trialActive 后清零；
    // trialActive：本层是否为试炼层（生成时应用 ×1.3 乘区/精英增量/奖励保底，HUD 与过场标识）。
    var trialActive = false
    var trialNext = false
    var trialStairsX = -1; var trialStairsY = -1   // 本层试炼门位置（出口房内，-1 = 本层无试炼门）
    // ---- v2.6：密室（隐藏房）状态（入存档 v13 尾段）----
    // secretWallX/Y：伪装墙坐标（-1 = 本层无密室）；secretRect：密室内部矩形（渲染小地图用）；
    // secretFound：墙已碎开（未发现时小地图完全不画、瓦片本体已在 tiles 里但渲染伪装成墙）。
    // 密室瓦片全量入 tiles 段随档往返，尾段只存「在哪/发现没」这组元数据。
    var secretFound = false
    var secretHintShown = false   // v4.68：空响提示每层一次（入存档 parts[48] bit0）
    var terrainHintShown = false  // v4.68：本层首次踏上地貌格播报一次（入存档 parts[48] bit1）
    var secretWallX = -1; var secretWallY = -1
    var secretX0 = -1; var secretY0 = -1; var secretW = 0; var secretH = 0
    // v2.6：本层第二道门（环路门）的瓦片坐标（y*W+x）——仅生成期记录供测试统计，不入存档。
    val genLoopDoorTiles = ArrayList<Int>()
    // ---- v2.5：楼层变异与本局统计 ----
    // floorMutation：本层变异（MUT_*），generateFloor 开头由生成流掷定、整层恒定，入存档 v12 尾段。
    var floorMutation = MUT_NONE
    // goldEarned：本局经 addGold 漏斗累计获得的金币（只加不减，消费不冲减）——成就「富甲一方」
    // 的判定量。不入存档：读档时以读入的金币余额为底继续累加（余额 ≤ 真实累计，只少报不多报）。
    var goldEarned = 0
    // 试炼层完成钩子（与 sfxHook 同模式：Game 只报事件、计数与成就判定归 MainActivity）。
    // descend 结算试炼犒赏时触发一次；为空时静默（JVM 测试可注入计数）。
    var trialClearHook: (() -> Unit)? = null
    // v3.4：下楼钩子（与 trialClearHook 同模式）——descend 成功生成下一层后触发一次，
    // MainActivity 经它累计终身「总下楼层」；为空时静默（JVM 测试可注入计数）。
    var descendHook: (() -> Unit)? = null

    // ---- v3.4：战绩数据类型（类本体嵌套，外部按 Game.X 引用；组装函数在 companion） ----
    /** 终身计数中只能逐局累加的四项（对局/赚金/残响/死亡），无历史数据、v3.4 起算。 */
    data class RunTotals(val runs: Int, val gold: Int, val shards: Int, val deaths: Int)

    /** 战绩页组装入参（字段口径见 companion 的 assembleCareer 注释）。 */
    data class CareerInput(
        val runs: Int, val floors: Int, val gold: Int, val shards: Int, val deaths: Int,
        val killsTotal: Int, val winsTotal: Int, val trialsTotal: Int, val eventsTotal: Int,
        val achUnlocked: Int, val achTotal: Int, val codexGot: Int, val codexTotal: Int,
        val storyDeepest: IntArray, val storyKills: IntArray, val storyWins: IntArray,
        val endlessDeepest: Int, val endlessKills: Int,
        val rushRound: Int, val rushKills: Int,
        val dailyBestFloor: Int, val dailyStreak: Int, val dailyClears: Int,
        val ngMaxUnlocked: Int,
        // v4.0：深渊远征战绩（最深读 abyss_deepest 纪录键、局数/带回读 stats_abyss_* 逐局累计）
        val abyssDeepest: Int = 0, val abyssRuns: Int = 0, val abyssShards: Int = 0
    )

    /** 战绩页组装结果：overview = 生涯总览（标签→已格式化值），modeLines = 各模式最佳（标签→一行文案）。 */
    data class CareerView(
        val overview: List<Pair<String, String>>,
        val modeLines: List<Pair<String, String>>
    )
    val rooms = ArrayList<FloorRoom>()
    val doors = ArrayList<Door>()
    val monsters = ArrayList<Monster>()
    val items = ArrayList<Item>()
    val chests = ArrayList<Chest>()
    val barrels = ArrayList<Barrel>()
    val projectiles = ArrayList<Projectile>()
    // v1.7.8 卡退修复（P0）：updateProjectiles 迭代期间伤害结算链（分裂生弹/荆棘反伤→
    // 复活清弹）会增删 projectiles 本体 → ConcurrentModificationException 闪退。
    // 改为：迭代中生弹进暂存、清弹只置标志，循环结束后统一执行。
    private val pendingProjectiles = ArrayList<Projectile>()
    private var inProjectileLoop = false
    private var clearEnemyProjectilesPending = false
    val particles = ArrayList<Particle>()
    val floaters = ArrayList<FloatText>()
    // v4.28 打击感状态（全瞬时量不入存档）：受击红闪/技能光圈/Boss 阶段脉冲/金币飞行
    val coinFlies = ArrayList<CoinFly>()
    var hurtFlashT = 0f
    // v4.47 无障碍震动事件：kind/seq 瞬时量不入档，MainActivity 帧回调消费
    var hapticKind = 0
    var hapticSeq = 0
    fun pulseHaptic(kind: Int) { hapticKind = kind; hapticSeq++ }
    var skillCastT = 0f
    var skillCastColor = 0xFF9FD8FF.toInt()
    var bossPhaseT = 0f
    var bossPhaseX = 0f; var bossPhaseY = 0f
    var heartbeatT = 0f   // v4.81 低血心跳计时（瞬时量不入档）

    // v3.20：本局战斗统计（结算页「本局战斗」数据行）——总输出/总承伤/最高单次，
    // 只在 damageMonster / damagePlayer / hurtDirectly 三个结算漏斗里累加。瞬时量，
    // 不入存档：newRun 归零、读档后从 0 续计（与 goldEarned 的读档口径同为近似）。
    /** v4.64：对局输出统计统一重置（新局/读档共用，防热切换串档）。 */
    fun resetRunStats() {
        statDmgDealt = 0; envKills = 0; petHealTotal = 0; blastHintShown = false
        statDmgTaken = 0; statMaxHit = 0; lastHurtT = 0f; dmgBySrc.fill(0)
    }
    var statDmgDealt = 0
    var envKills = 0   // v4.45：借地形击杀（陷阱/爆裂桶致死，瞬时量不入档）
    var petHealTotal = 0   // v4.50：宠物治愈泡泡实际回复累计（瞬时量不入档，结算宠物贡献行）
    var blastHintShown = false   // v4.45：爆裂桶首破提示（每局一次）
    var statDmgTaken = 0
    var statMaxHit = 0
    // v4.7：伤害构成（按 SRC_* 来源累计，与 statDmgDealt 同漏斗同口径：护盾吸收后
    // 实际伤害、溢出计入；持续/地形 tick 同计入 statDmgDealt 与 SRC_OTHER）。
    // 瞬时量不入存档，newRun 归零、读档从 0 续计（与 statDmgDealt 同口径）。
    val dmgBySrc = IntArray(SRC_NAMES.size)
    // v4.7：皮肤选择快照（下标=角色，0 原色 / 1..2 皮肤；MainActivity 开局/读档时
    // 从 prefs 灌入，局内不变；纯外观不入存档）与打击感开关（顿帧+受伤震屏分级，
    // 设置面板切换、MainActivity 同步；关 = 无顿帧、受伤震屏回旧固定 0.32）。
    var skinSelByChar = IntArray(CHAR_NAMES.size)
    var feelFxOn = true
    // v3.20：最近一次带来源受击的方向（世界角弧度，指向攻击者）与剩余显示时间；
    // GameView 据此画受击方向红弧。瞬时表现量，不入存档。
    var lastHurtAngle = 0f
    var lastHurtT = 0f
    // v1.9 序列帧特效：生成先进暂存队列，updateFx 开头统一并入——与 v1.7.8 子弹
    // 暂存同一纪律（命中/死亡都发生在其它列表的迭代里，直接改活动表会重蹈 CME 覆辙）。
    val fxAnims = ArrayList<FxAnim>()
    val zapFx = ArrayList<ZapFx>()   // v1.12：雷电法杖电弧折线（纯表现）
    val windStreaks = ArrayList<WindStreak>()   // v1.14：疾风风线（纯表现；生成在主循环、推进在 updateFx，与 zapFx 同纪律）
    private var windSpawnT = 0f                 // v1.14：风线生成节流计时
    private val fxPending = ArrayList<FxAnim>()
    // v4.12：Fx 并发上限随性能档位走（原固定 24 = 流畅档口径不变）
    private val maxFxAnims: Int get() = Perf.fxCap(perfTier)

    fun spawnFx(id: Int, x: Float, y: Float, flip: Boolean = false, worldW: Float = 0f,
                follow: Boolean = false, maxT: Float = 0f, fadeOut: Boolean = false) {
        if (fxPending.size < 16) fxPending.add(FxAnim(id, x, y, flip, worldW, follow, maxT, fadeOut))
    }
    var state = STATE_PLAYING
    var floorChanged = false
    private var nextMonsterId = 1
    private var lockCell = -1                        // 当前锁门的房间 cell（-1 无）
    /** v4.35：当前锁门房残敌数（-1=未锁门）；分裂/召唤同步计入 monsters 表。 */
    fun lockedRemaining(): Int =
        if (lockCell < 0) -1 else monsters.count { it.roomCell == lockCell }

    /** v4.37 评审团：锁门房最近残敌的方向/距离（格）——残敌签下微箭头指路，
     *  防「残敌 N 却视野内无怪」转圈找。未锁门/无残敌返回 null；纯读不改状态。 */
    fun lockedNearest(): FloatArray? {
        if (lockCell < 0) return null
        var best: Monster? = null; var bestD = Float.MAX_VALUE
        for (m in monsters) {
            if (m.roomCell != lockCell) continue
            val dx = m.fx - fx; val dy = m.fy - fy
            val d = dx * dx + dy * dy
            if (d < bestD) { bestD = d; best = m }
        }
        val b = best ?: return null
        return floatArrayOf(kotlin.math.atan2(b.fy - fy, b.fx - fx), kotlin.math.sqrt(bestD))
    }

    // ---- 商人 ----
    var hasMerchant = false
    var merchantX = -1; var merchantY = -1; var merchantCell = -1
    var shopWeapon: Weapon? = null
    var shopWeaponPrice = 0
    var shopWeaponSold = false
    var shopPotionLeft = 3
    var shopReviveSold = false
    // v1.15：商店改装件货位（shopMod = MOD_* 下标，-1 = 本层商店没刷出）
    var shopMod = -1
    var shopModSold = false
    // v2.7：商店防具货位（每店必刷一件；shopArmor = null 表示无货/已买走/无商店）
    var shopArmor: ArmorPiece? = null
    var shopArmorPrice = 0
    var shopArmorSold = false
    // v3.15：商店药剂货位（每店必刷一种，生成时以 genRnd 定种类；shopElixir = ELIX_* 下标，-1 = 无商店）
    var shopElixir = -1
    var shopElixirSold = false
    private var merchantAway = true

    // ---- v4.9：黑市商人「影商·无面」（本层量，入存档尾段 parts[39]）----
    // 与商店房字段完全分开（不污染六货位/自动钉的商店口径）；买空后 hasBlackMarket
    // 置 false、商人消失（对话面板留一句收摊台词）。货品生成期以 genRnd 定下。
    var hasBlackMarket = false
    var blackX = -1; var blackY = -1; var blackCell = -1
    val blackGoods = ArrayList<BlackGood>()
    private var blackAway = true

    // ---- v4.10：移动激光机关（本层量，入存档尾段 parts[40]）----
    // 发射器不可破坏、非实体（可站上，但光束源点恒触碰）；光束不伤怪（定案：
    // 防玩家引怪进光束刷房，与地刺伤怪口径不同——机关是走位题不是清房工具）。
    // 相位入档保读档连续；推进走局内 dt（暂停/顿帧不转，与挑战倒计时同口径）。
    var hasLaser = false
    var laserX = -1; var laserY = -1; var laserCell = -1
    var laserDir = 1              // 旋转方向：1 顺时针 / -1 逆时针（生成时定）
    var laserPhase = 0f           // 光束当前角度（弧度）
    private var laserTickT = 0f   // 触碰伤害节拍计时（瞬时量不入档）

    // ---- v1.15：改装件背包与吸血结算 ----
    /** 背包里的改装件计数（MOD_* 下标）；装在武器上的不计在这里。 */
    val modBag = IntArray(MOD_NAMES.size)
    private var leechPool = 0f      // 吸血待结算池（分数累积，update 里每 0.1s 最多结算一次）
    private var leechFlushT = 0f
    val SHOP_POTION_PRICE = 22   // v4.38 数值: 药水25->22前期可负担
    /** v4.44: 商店药水现价（20层内22不变，深层缓涨封顶37，BalanceLogic.potionPrice）。 */
    fun shopPotionPriceNow(): Int = BalanceLogic.potionPrice(floor) + DifficultyLogic.potionPriceAdd(difficulty)   // v4.53: 非简单 +3 金(22→25)
    val SHOP_REVIVE_PRICE = 135   // v4.38 数值: 复活币120->135(+12.5%)匹配后期金币水位

    // ---- v1.8：NPC 整局状态 ----
    var forgeLevel = 0               // 铁匠开刃等级（伤害 +12%/级，独立乘区，换武器不失效）
    var smithMet = false             // 是否已与铁匠初见（决定对话走首次/重复版）
    var veteranMet = false           // 是否已与罗安初见
    var veteranMeetings = 0          // 与罗安相遇次数（整局，第 3 次给旧地图）
    var watcherMet = false           // v3.27：是否已与岑望初见（整局，入存档尾段 parts[34]）
    var watcherMeetings = 0          // v3.27：与岑望相遇次数（整局，同 parts[34]）
    var herbalistMet = false         // v4.63：是否已与白芷初见（整局，入存档尾段 parts[45]）
    var herbalistMeetings = 0        // v4.63：与白芷相遇次数（整局，同 parts[45]）
    var storytellerMet = false       // v4.63：是否已与陆九章初见（整局，同 parts[45]）
    var storytellerMeetings = 0      // v4.63：与陆九章相遇次数（整局，同 parts[45]）
    var herbalistStockMask = 0       // v4.63：白芷本层定向药剂库存掩码（bit0 狂暴已售/bit1 护盾已售，本层量换层清零，同 parts[45]）
    var veteranMapOwned = false      // 旧地图：小地图常显出口房
    var impRescued = false           // 本局是否已救出咪噜（救后不再生成笼子）
    var impReMeetsUsed = 0           // 咪噜再遇次数（整局上限 2）
    // ---- v1.8：本层 NPC 实体 ----
    var npcKind = -1                 // NPC_SMITH / NPC_VETERAN，-1 = 本层无 NPC 房
    var npcX = -1; var npcY = -1; var npcCell = -1
    var npcServiceUsed = false       // 罗安本层的帮助是否已领取
    private var npcCountedThisFloor = false   // 罗安相遇计数本层只记一次（入存档防读档重复计）
    private var npcAway = true
    // ---- v1.8：咪噜（本层） ----
    var impCageX = -1; var impCageY = -1; var impCageCell = -1
    var impCageOpened = false
    private var impAway = true
    var impReX = -1; var impReY = -1; var impReCell = -1   // 再遇咪噜（宝箱房），cell -1 = 本层无
    private var impReAway = true
    var impEventMode = 0             // EV_NPC_IMP 触发形态：0=笼子 1=再遇
    var impBlessing = BLESS_NONE     // 当前祝福（本层有效）
    // v1.13 支线任务状态（入存档 v7 尾段；旧档默认无任务/无奖励标记）
    var questId = QUEST_NONE         // 进行中的委托（QUEST_*），同时最多 1 条
    var questProgress = 0            // 当前委托进度（罗安=本层击杀数 / 咪噜=本层开箱数 / 铁匠=0-1）
    var questDeliveryFor = 0         // 已完成待交付台词的委托 id（回 NPC 对话时播一次）
    var forgeFree = false            // 崔三娘委托奖励：下一次锻造免费（tryForge 消费）
    var impBlessingRun = BLESS_NONE  // 咪噜委托奖励：延长至整局的祝福（下楼时自动续上）
    var impBlessingRolled = BLESS_NONE   // 笼子生成时预掷的祝福（对话里明示）
    var floorRevealed = false        // 咪噜「看透本层」：小地图点亮全部房间（本层）
    // ---- v3.0：事件房（本层） ----
    var eventKind = EVK_NONE         // EVK_ALTAR / EVK_SPRING / EVK_GAMBLER，EVK_NONE = 本层无事件房
    var eventX = -1; var eventY = -1; var eventCell = -1
    var eventUsed = false            // 一次性：祭坛已献祭 / 泉水已取用 / 赌徒已离场（注数耗尽时置位）
    var gamblerBetsLeft = 0          // 赌徒剩余可押注数（仅 EVK_GAMBLER 有意义）
    var gamblerStage = 0             // 赌徒对话阶段：0=押注 1=大奖二选一待选（不入存档，关对话复位）
    var altarBlessing = false        // 祭坛赐福④：本层伤害 +15%（本层有效，下层失效，入存档）
    // ---- v3.6：事件房第二批 ----
    var wellCoinsLeft = 0            // 许愿井剩余可投币次数（仅 EVK_WELL 有意义；入存档事件段第 8 字段）
    var bloodPact = false            // 血之契约减益生效中（整局量：签约时已直接扣减 maxHp 本体，
                                     // 此标记只记「契约在身」供 HUD 显示；入存档尾段 parts[27]，
                                     // 不进 resetNpcFloorState 的每层重置、generateFloor 不动它）
    // ---- v3.16：诅咒祭坛 ----
    var floorCurse = false           // 本层诅咒生效中（本层量：resetNpcFloorState 每层清零、下楼消散；
                                     // 入存档事件段第 9 字段，读档时须在怪物解析前借用落位——
                                     // makeMonster 的诅咒乘区靠它复现已放大怪的 maxHp/atk）
    // ---- v3.18：精英房抉择（本层量：resetNpcFloorState 每层清零；入存档尾段 parts[31]）----
    val eliteChoices = HashMap<Int, Int>()       // 房 cell → 抉择（ELITE_CHOICE_*）；无记录 = 未抉择
    val eliteBloodAtkCells = HashSet<Int>()      // 血战时精英已有 ≥2 词缀、改走攻击放大的房 cell
                                                 // （词缀本体走怪段存档天然保留，唯攻击放大靠 makeMonster
                                                 // 复现会丢，故另记一册、读档在怪物解析时重演，见 deserialize）
    var eliteChoiceCell = -1                     // 抉择对话框正对着的房（pendingEvent == EV_ELITE_CHOICE 时有效）
    private var eliteChoicePendingCell = -1      // visited 翻转已记下、待 checkTriggers 抬升的房
    // ---- v4.5：计时挑战房（本层量：resetNpcFloorState 每层清零；状态入存档尾段 parts[38]）----
    var challengeCell = -1                       // 本层挑战房 cell（-1 = 本层无挑战房）
    var manualPinMask = 0                        // v4.59：手动图钉掩码（bit=房 cell 0..8，本层量换层清零，入存档尾段 parts[42]）
    var challengeState = CHALLENGE_STATE_IDLE    // 未触发 / 进行中 / 已结算（进行中存档读回按失败结算）
    var challengeWave = 0                        // 当前波次 0 未触发 / 1 / 2（瞬时量不入档）
    var challengeTimeLeft = 0f                   // 倒计时剩余秒（瞬时量不入档——读档失败结算不需要它）
    // v4.14：献祭祭坛换得的局内残响加发量（整局量，入存档尾段 parts[41]；
    // 结算时由 MainActivity.recordRunEnd 并入 lastShardsEarned 同道防重发放，
    // 与远征残响分开计——远征模式献祭同样走此加发、不进 expShards 倍率池）
    var bonusShards = 0
    // v4.14：诅咒宝箱二选一预掷（瞬时量不入档：首次开对话时掷定、选定或离场保留
    // 至本层结束防反复进出对话刷货；读档后重开对话重掷，与商店货品入档口径不同、
    // 属可接受的存档表面，回报如实说明）
    var cursedWeapon: Weapon? = null
    var cursedArmor: ArmorPiece? = null
    private var eventAway = true
    /** 事件抉择完成钩子（与 trialClearHook 同模式：成就「命运之轮」计数归 MainActivity）。 */
    var eventUseHook: (() -> Unit)? = null

    // ---- v3.7：死因与本局高光（全是瞬时量，不入存档；newRun 重置，读档按续玩口径清零重计） ----
    var deathCause = ""              // 致死一击的来源描述（onPlayerDeath 真死亡分支定格；复活不写）
    var deathFloor = 0               // 死亡所在层（与 deathCause 同时定格）
    private var lethalSource = ""    // 本次致死伤害的来源描述（伤害入口在调用 onPlayerDeath 前写入）
    // v4.41：承伤账本（瞬时量不入存档，与 statDmgTaken 同口径：实际掉血计、护盾吸收不计）
    val takenByCat = IntArray(TAKEN_CAT_NAMES.size)
    val recentHits = ArrayList<String>()   // 最近5次受击「来源 -N」（新在前）
    var deathDmg = 0                       // 致死一击实际掉血（真死亡定格，复活不写）
    private var lethalDmg = 0
    /** 承伤记账收口：damagePlayer/hurtDirectly 两漏斗共用，dmg<=0 不记。 */
    private fun recordTaken(desc: String, dmg: Int) {
        if (dmg <= 0) return
        takenByCat[takenCatOf(desc)] += dmg
        recentHits.add(0, "$desc -$dmg")
        while (recentHits.size > 5) recentHits.removeAt(recentHits.size - 1)
    }
    /** 死亡复盘行（结算页）：致死值/承伤TOP占比/最近受击/未用资源/建议。 */
    fun deathRecapLines(): List<String> {
        val out = ArrayList<String>()
        if (deathDmg > 0) out.add("致死一击：$deathDmg 点（$deathCause）")
        val total = takenByCat.sum()
        if (total > 0) {
            val top = TAKEN_CAT_NAMES.indices.filter { takenByCat[it] > 0 }
                .sortedByDescending { takenByCat[it] }.take(3)
            if (recentHits.size <= 3 && top.size == 1)
                out.add("承伤来源：全部来自${TAKEN_CAT_NAMES[top[0]]}（共 $total 点）")
            else out.add("承伤来源：" + top.joinToString(" · ") {
                "${TAKEN_CAT_NAMES[it]} ${takenByCat[it] * 100 / total}%"
            } + "（总承伤 $total）")
            if (recentHits.isNotEmpty())
                out.add("最近受击：" + recentHits.joinToString("；"))
            val unused = potions + bigPotions
            out.add("未用：药水$potions 大药水$bigPotions 狂暴$ragePotions 护盾$shieldPotions")
            val tc = top.first()
            out.add(recapAdvice(tc, takenByCat[tc] * 100 / total, unused))
        }
        return out
    }
    var eliteKills = 0               // 本局精英击杀（killMonster 精英分支计；Boss 不计精英）
    var bossKills = 0                // 本局 Boss 击杀（killMonster Boss 分支计；连战另有 rushBosses 同步增长）
    var chestsOpened = 0             // 本局开箱（openChest 收口计）
    var potionsDrunk = 0             // 本局喝药（drinkPotion 成功喝下计）
    var eventsUsed = 0               // 本局事件使用（与 eventUseHook 同点计，Game 侧自计一份供结算页）
    var combo = 0                    // v4.2：当前连击（killMonster 计、窗口耗尽清零；瞬时量不入档）
    var comboT = 0f                  // v4.2：连击窗口剩余秒（每次击杀刷新 COMBO_WINDOW）
    var maxCombo = 0                 // v4.2：本局最高连击（与高光计数同口径：不入档、读档重置）
    var perfectDodges = 0            // v4.58：本局完美闪避次数（瞬时量不入档、读档重置，与maxCombo同口径）
    var perfectDodgeThisRoll = false // v4.58：本滚已触发完美闪避（每滚至多一次，翻滚起手重置，防接触连tick刷取）
    var comboMilestoneMask = 0       // v4.78：连击里程碑已付掩码（衰减重爬不重复发，瞬时量不入档）
    var runStartMs = 0L              // 本局起始墙钟（newRun 定格；读档续玩在 deserialize 落定时重新定格）
    /** 本局已用时（毫秒）：墙钟差，暂停不扣除——结算页「本局用时」的口径就是真实流逝时间。 */
    fun runElapsedMs(nowMs: Long = System.currentTimeMillis()): Long =
        elapsedBaseSec * 1000 + if (runStartMs > 0L) max(0L, nowMs - runStartMs) else 0L
    /** 本局高光行（结算页用；天赋名按已选顺序去重拼，连战兜底卡伪 id 不在 talents 内、天然不入列）。 */
    fun highlightLines(nowMs: Long = System.currentTimeMillis()): List<String> =
        runHighlightLines(eliteKills, bossKills, chestsOpened, potionsDrunk, eventsUsed,
            runElapsedMs(nowMs),
            talents.distinct().filter { it in TALENT_NAMES.indices }.map { TALENT_NAMES[it] },
            activeBonds().map { BOND_NAMES[it] }, maxCombo, perfectDodges)   // v3.13 羁绊名；v4.2 最高连击；v4.58 完美闪避

    /**
     * v4.12：结算战绩海报数据组装（纯函数，MainActivity 只管 Canvas 绘制）。
     * 返回 (标题, 正文行)：标题口径与结算页一致（远征撤离按通关、评级走 runGrade）；
     * 正文含角色/模式难度/深度或轮次/击杀连击/武器形态/宠物形态/用时/种子码。
     */
    fun posterData(nowMs: Long = System.currentTimeMillis()): Pair<String, List<String>> {
        val victory = state == STATE_VICTORY
        val grade = runGrade(victory || (isExpedition() && expWithdrawn), mode,
            when { isRush() -> rushRound; isArena() -> arenaWave; else -> floor },
            maxCombo, kills, runElapsedMs(nowMs))
        val title = (when {
            isExpedition() && expWithdrawn -> "🌑 远征归来"
            isExpedition() -> "🌑 远征终结"
            victory -> "🎉 通关！"
            else -> "💀 你倒下了"
        }) + " · $grade 级"
        val depth = when {
            isRush() -> "撑到第 $rushRound 轮 · 击杀 Boss $rushBosses 只"
            isArena() -> "撑到第 $arenaWave 波 · 击杀 $kills 只"
            else -> "到达第 $floor 层" + if (victory && !isExpedition()) " · 击杀魔王" else ""
        }
        val sec = runElapsedMs(nowMs) / 1000
        val lines = ArrayList<String>()
        lines += "${CHAR_NAMES[character]} · ${MODE_NAMES[mode]} · ${DIFF_NAMES[difficulty]}" +
            if (ngLevel > 0) " · NG+$ngLevel" else ""
        lines += depth
        lines += "击杀 $kills · 最高连击 $maxCombo · 金币 $gold"
        lines += "武器：${weapon.displayName()}"
        if (petOn) lines += "宠物：${petName()}" + when {
            petBranchActive(1) || petBranchActive(2) -> "（二段进化·${PET_BRANCH_NAMES[petBranch]}）"
            petEvolved() -> "（进化形态）"
            else -> ""
        }
        lines += "用时 ${sec / 60} 分 ${sec % 60} 秒"
        lines += "种子码：${formatSeedCode(seedCode())}"
        return title to lines
    }
    /** 事件使用统一收口：本局计数 +1 并触发成就钩子（六个 resolve* 事件结算点共用）。
     *  v3.27：岑望·听潮委托同点计数（与「命运之轮」共用这一收口，不另找触发点）。 */
    private fun fireEventUse() { eventsUsed++; eventUseHook?.invoke(); onQuestEvent() }

    // ---- UI 事件 ----
    var pendingEvent = EV_NONE
    var eventWeapons: ArrayList<Weapon>? = null
    var eventItem: Item? = null
    // v2.7：武器箱三选一中的防具卡（eventArmorSlot = 它占的格下标，-1/ null = 本箱无防具卡）
    var eventArmor: ArmorPiece? = null
    var eventArmorSlot = -1

    val log = ArrayList<String>()
    /** v4.20：与 log 等长的合并计数（同模板连续播报合并，见 LogMerge）。 */
    val logCounts = ArrayList<Int>()

    // ---- 音效事件（v1.7.8）：Game 只报事件名，播放由 MainActivity 注入 Sfx；
    // Game 不依赖任何 Android 音频类，钩子为空时静默。节流在 Sfx 侧统一做。 ----
    var sfxHook: ((String, Float) -> Unit)? = null
    /** v4.81：rate 为定向变调（1=原口径）；纯表现，不进存档/不碰 RNG。 */
    fun sfx(name: String, rate: Float = 1f) { sfxHook?.invoke(name, rate) }
    private var lastLockCell = -1   // Boss 房锁门瞬间播登场音效用

    fun tile(x: Int, y: Int): Int = if (x in 0 until W && y in 0 until H) tiles[y * W + x] else 0
    private fun setTile(x: Int, y: Int, v: Int) { tiles[y * W + x] = v }

    fun doorAt(x: Int, y: Int): Door? = doors.firstOrNull { it.x == x && it.y == y }
    fun doorLocked(d: Door): Boolean {
        if (lockCell < 0 || (d.roomA != lockCell && d.roomB != lockCell)) return false
        // 有实体正站在门洞上时不落锁：否则门砖变实心会把玩家/怪物封死在门里（软锁）
        if (circleOverlapsTile(fx, fy, PLAYER_RADIUS, d.x, d.y)) return false
        for (m in monsters) if (circleOverlapsTile(m.fx, m.fy, m.radius, d.x, d.y)) return false
        return true
    }

    /** 圆（实体）是否压在某块砖上。 */
    private fun circleOverlapsTile(cx: Float, cy: Float, r: Float, tx: Int, ty: Int): Boolean {
        val nx = cx.coerceIn(tx.toFloat(), tx + 1f)
        val ny = cy.coerceIn(ty.toFloat(), ty + 1f)
        val dx = cx - nx; val dy = cy - ny
        return dx * dx + dy * dy < r * r
    }

    /** 实体碰撞意义上的实心：墙、石柱、伪装墙，或当前被锁住的门。 */
    fun solidAt(x: Int, y: Int): Boolean {
        val t = tile(x, y)
        if (t == T_WALL || t == T_PILLAR || t == T_FAKE_WALL) return true
        if (t == T_DOOR) {
            val d = doorAt(x, y)
            if (d != null && doorLocked(d)) return true
        }
        return false
    }

    fun roomByCell(cell: Int): FloorRoom? = rooms.firstOrNull { it.cell == cell }
    fun playerCell(): Int = (fy.toInt() / CH).coerceIn(0, 2) * 3 + (fx.toInt() / CW).coerceIn(0, 2)

    private fun say(msg: String) {
        LogMerge.push(log, logCounts, msg)   // v4.20：同类合并防刷屏（只留最新 2 条口径不变）
    }

    // ================= 开局 / 楼层生成 =================

    fun newRun(char: Int = CHAR_KNIGHT, diff: Int = DIFF_NORMAL, runMode: Int = MODE_STORY,
               seed: Long? = null, ng: Int = 0, seeded: Boolean = false,
               contract: Int = CONTRACT_NONE, factors: Int = 0) {
        character = char.coerceIn(0, CHAR_NAMES.size - 1)   // v2.3：角色扩到 4（刺客）
        mode = runMode.coerceIn(0, MODE_NAMES.size - 1)   // v2.0：模式与角色/难度一样在开局定下，整局不变；v2.2 加每日、v2.9 加连战（放行至 3）
        // v3.26：挑战契约仅主线/无尽可签——与 NG 仅主线同口径，在开局漏斗处强制：
        // 每日/连战无论传入什么都落 NONE（连战已有轮间增益、每日要全员同局，都不叠契约）；
        // 必须在 generateFloor 之前落定，第一层怪物/精英率即刻吃契约口径。
        // v4.0：远征与无尽同口径可签（书记局内改约的 canAmendContract 同步放行）。
        contractId = if (mode == MODE_STORY || mode == MODE_ENDLESS || mode == MODE_ABYSS)
            contract.coerceIn(CONTRACT_NONE, CONTRACT_NAMES.size - 1) else CONTRACT_NONE
        // v4.67：因子同契约白名单（主线/无尽/远征）；非法掩码（未知位/选数>3）
        // 一律落 0 不带病开局；须在 generateFloor 前落定（精英率/怪血即刻生效）
        factorMask = if ((mode == MODE_STORY || mode == MODE_ENDLESS || mode == MODE_ABYSS) &&
            factorMaskValid(factors)) factors else 0
        factorPointsSnap = factorPointsOf(factorMask)   // v4.69：点数快照随开局落定
        mode = runMode.coerceIn(0, MODE_NAMES.size - 1)   // v2.0：模式与角色/难度一样在开局定下，整局不变；v2.2 加每日、v2.9 加连战（放行至 3）
        // v2.2：每日挑战难度固定普通（全员同局的前提之一），在开局漏斗处强制，不靠 UI 自觉
        // v4.9：每周挑战同口径强制普通（契约/NG 已由上方名单天然排除，不叠加）
        difficulty = if (mode == MODE_DAILY || mode == MODE_WEEKLY) DIFF_NORMAL else diff.coerceIn(0, 3)   // v3.2：难度扩到 4 档（噩梦=3）；每日/每周强制普通不变
        // v3.3：新周目仅主线生效——与每日强制普通同口径，在开局漏斗处强制：
        // 无尽/每日/连战无论传入什么都落 0，NG 乘区只认 effNgLevel
        ngLevel = if (mode == MODE_STORY) ng.coerceIn(0, NG_MAX_LEVEL) else 0
        // v2.2：本局种子在此定下并重建双流（每日由 Activity 传日期种子，其余模式传 null 取随机种子）；
        // 局外成长加成（metaLv 快照）对每日同样生效——同局的口径是「同种子布局」，加成是各自的养成
        resetStreams(seed ?: System.nanoTime())
        seededRun = seeded   // v3.22：种子局标志随开局定下（纪录隔离口径见字段注释）
        applyCharacter()
        floor = 1
        // v2.1：体魄（局外成长）在开局烘入生命上限——存档里存的 maxHp 已含本局快照的加成，
        // 读档直接还原、不重复叠加；其余五系走漏斗读 metaLv 快照，全 0 级时与旧版逐值一致
        maxHp = CHAR_HP[character] + metaHpBonus(metaLv[META_HP])
        // v4.9：脆皮英雄周开局生命上限 −30%（烘入 maxHp 本体，与血契同口径；
        // 后续升级/防具/属性增减照常叠加，存档存本体、读档不重算）
        if (weeklyRuleId() == WEEKLY_RULE_FRAGILE)
            maxHp = (maxHp * 0.7f).roundToInt().coerceAtLeast(1)
        hp = maxHp; level = 1; xp = 0
        gold = 0; potions = 1; kills = 0
        ironOre = 0; whetstones = 1   // v4.61：新局矿石清零、带 1 块磨刀石应急
        herbs = 0; leather = 0; essence = 0   // v4.62：合成材料新局清零
        // v3.15：药水改造整局重置（三种新药水零库存、狂暴/护盾瞬时量清零）
        bigPotions = 0; ragePotions = 0; shieldPotions = 0
        rageT = 0f; shieldHp = 0
        // v4.80：开局主武器 = 本角色专属池第一把（power 按 CHAR_STARTER_POWER 配平）
        weapon = Weapon(CHAR_WEAPONS[character][0], 0, CHAR_STARTER_POWER[character])
        sigHitCount = 0
        treePicks.fill(0)   // v4.83：技能树整局重置
        subWeapon = null; swapCdT = 0f; swapStrikeT = 0f; swapStrikeCdT = 0f; parryCountRun = 0   // v4.3/v4.66：副武器整局重置
        swingT = 0f; swingRangeF = 0f; swingArcF = 0f; parryThisSwing = 0; parryEnergyThisSwing = 0f; parryEnergyResetT = 0f   // v4.67：挥砍几何/挡弹回能封顶残值新局清零（diff审查遗留）
        weaponGainHook?.invoke(weapon.type)   // v3.1：开局初始武器也算「曾装备」
        armorDef = 0; armorName = "布衣"
        // v2.7：防具整局重置（四槽清空、生命词条烘入量归零；maxHp 已在上方按角色+局外重算、不含词条）
        armorPieces.fill(null); armorHpApplied = 0; watcherRegenAcc = 0f
        reviveCoin = false
        energy = MAX_ENERGY
        state = STATE_PLAYING
        pendingEvent = EV_NONE; eventWeapons = null; eventItem = null
        talents.clear(); pendingDrafts = 0; eventTalents = null
        sealedTalents.clear(); draftRerollCount = 0   // v4.3：封印集整局重置（额度回满、重抽计价归零）
        skillCdT = 0f; shieldT = 0f; burstT = 0f; contactTickT = 0f; petSkillCdT = 0f   // v4.16：宠物主动技 CD 开局/读档归零（同技能口径）
        meteors.clear(); flasks.clear(); abyssCircles.clear()   // v3.23：炼金瓶与陨星同口径（开局/读档清零）；v3.24 深渊法阵同口径
        // v1.8：NPC 整局状态重置
        forgeLevel = 0; smithMet = false; veteranMet = false; veteranMeetings = 0
        veteranMapOwned = false; impRescued = false; impReMeetsUsed = 0; impBlessing = BLESS_NONE
        watcherMet = false; watcherMeetings = 0   // v3.27：岑望整局状态同点重置
        herbalistMet = false; herbalistMeetings = 0   // v4.63：白芷/陆九章整局状态同点重置
        storytellerMet = false; storytellerMeetings = 0; herbalistStockMask = 0
        // v1.13：支线任务整局状态重置
        questId = QUEST_NONE; questProgress = 0; questDeliveryFor = 0
        forgeFree = false; impBlessingRun = BLESS_NONE
        // v2.4：试炼状态整局重置（第 1 层恒非试炼、无试炼门）
        trialActive = false; trialNext = false; trialStairsX = -1; trialStairsY = -1
        // v2.5：变异与本局金币累计重置（第 1 层由 generateFloor 掷定为不变异）
        floorMutation = MUT_NONE; goldEarned = 0
        // v3.6：血之契约整局重置（新局恒未签约；maxHp 已在上方按角色+局外重算，不含契约扣减）
        bloodPact = false
        // v3.9：属性与背包整局重置（新局零属性、零点数、空背包；maxHp 已按角色+局外重算、
        // 不含体魄烘焙，attrHpApplied 同步归零）
        attrs.fill(0); attrPoints = 0; attrHpApplied = 0
        backpack.clear()
        // v3.7：死因与本局高光整局重置；用时从开局墙钟起算
        deathCause = ""; deathFloor = 0; lethalSource = ""; deathDmg = 0; lethalDmg = 0; takenByCat.fill(0); recentHits.clear()
        // v3.20：战斗统计与受击方向整局重置（瞬时量，不入存档）
        resetRunStats()   // v4.64：统一重置（原 v4.7 构成同步归零并入）
        eliteKills = 0; bossKills = 0; chestsOpened = 0; potionsDrunk = 0; eventsUsed = 0
        combo = 0; comboT = 0f; maxCombo = 0   // v4.2：连击与高光计数同口径重置
        perfectDodges = 0; perfectDodgeThisRoll = false   // v4.58：完美闪避同口径重置
        comboMilestoneMask = 0; counterT = 0f   // v4.78 瞬时量同口径重置
        rollBufferT = 0f; skillBufferT = 0f; swapBufferT = 0f
        elapsedBaseSec = 0; elapsedKnown = true   // v4.64：新局计时从零且完整
        supplyRun = false   // v4.64：补给标记随局走（MainActivity 发放后置位入档）
        runStartMs = System.currentTimeMillis()
        // v2.9：连战状态整局重置（第 1 轮、未杀 Boss、非间歇）；竞技场 floor 恒 1，
        // 试炼/变异/密室在本模式天然关闭（不走 generateFloor，相关字段保持上面的重置值）
        rushRound = 1; rushBosses = 0; rushIntermission = false
        // v3.12：轮间商店整局重置（增益/限购计数不跨局）
        rushBuffActive = RUSH_BUFF_NONE; rushBuffPending = RUSH_BUFF_NONE
        rushShopBathUsed = false; rushShopModsBought = 0
        arenaWave = 1; arenaIntermission = false   // v4.88：竞技场整局重置
        // v4.0：远征状态整局重置（未存残响/倍率档/抉择落定层/撤离标志全归零）
        expShards = 0; expTier = 0; expLastChoiceFloor = 0; expWithdrawn = false
        // v4.79：大地图状态整局重置（原野/地标/采集/营地/地窟计数全归零）
        worldInCave = false; worldLandmarkMask = 0; worldGatherMask = 0
        worldCampRested = false; worldCavesCleared = 0; worldLayout = null
        worldRegion = 0; worldEventMask = 0; worldEventIdx = -1
        worldAltLandmarkMask = 0; worldAltGatherMask = 0; worldAltEventMask = 0
        worldCampAway = true; worldCaveAway = true
        worldGateAway = true; worldEventAway = true
        bonusShards = 0 // v4.14：献祭残响加发整局重置
        gachaPity = 0; gachaPulls = 0; mercCrossed = false // v4.70：扭蛋保底整局重置；v4.71 佣兵跨层标记同重置
        dismissMerc() // v4.70：雇佣兵不跨局
        // v1.15：改装件背包与吸血池整局重置（武器已换回初始手枪、空槽）
        modBag.fill(0)
        leechPool = 0f; leechFlushT = 0f
        paused = false
        log.clear(); logCounts.clear()
        if (isRush()) {
            // v2.9：连战开局——生成竞技场并直接刷第 1 轮 Boss，不走楼层生成/过场文案
            generateRushArena()
            spawnRushBoss()
            say("Boss 连战：第 1 轮！击溃一只只 Boss，看看你能撑到第几轮。")
        } else if (isArena()) {
            // v4.88：竞技场开局——复用连战竞技场生成，刷第 1 波怪群
            generateRushArena()
            spawnArenaWave()
            say("竞技场：第 1 波！清完一波选一份奖励，每 ${ArenaLogic.BOSS_EVERY} 波有 Boss——看看你能撑到第几波。")
        } else if (isWorld()) {
            // v4.79：大地图开局——落在原野营地旁，不走地牢层生成
            generateWorldMap()
            say("大地图探索：临渊原野。采集材料、探访地标与野外事件，北边的地窟通向更深处；区域等级 3 后东侧界门通往霜烬荒原。")
        } else {
            generateFloor()
            say(StoryText.FLOOR_LINES[0])
        }
        say(StoryText.CHAR_OPENING_LINES[character])
        if (ngLevel > 0) say(StoryText.NG_OPENING_LINE)   // v4.63：NG+ 开局变体一句
        // v3.26：签约播报（契约效果全在各漏斗现算、无开局一次性动作，此处只报一行）
        if (contractId in CONTRACT_NAMES.indices)
            say("📜 签下${CONTRACT_NAMES[contractId]}——${CONTRACT_FLAVOR[contractId]}")
        if (factorMask != 0) say(factorSummary() + "（负面整局生效，奖励倍率挂金币/经验/残响）")   // v4.67
        // v4.9：每周规则播报（效果全在各漏斗现算，此处只报一行）
        if (isWeekly()) say(weeklySummary())
        // v4.11：宠物陪伴播报（名字随形态；关携带不报，避免刷屏只此一行）
        if (petOn) say("🐾 ${petName()}蹦蹦跳跳地跟在你身边。")
    }

    // ================= 天赋三选一 =================

    /**
     * 抽 3 张牌。权重规则（让构筑能成型）：
     * 基础权重 10；与已拥有天赋同流派 ×2（构筑重力）；
     * 元素附魔互斥倾向：已拥有一种元素附魔时，其它元素附魔 ×0.4（鼓励专精）；
     * 已满叠加层数的天赋直接剔除。
     */
    /**
     * v4.3：exclude = 本次抽取额外剔除的 id（封印补抽时剔除同组其余卡，保证补进来的
     * 是新卡、不与在场卡重复）；封印集恒剔除。抽取走战斗流 rnd，与原 rollDraft 同口径
     * ——重抽/补抽同理（生成流 genRnd 一概不碰，指纹不受影响）。
     */
    private fun rollDraft(exclude: Set<Int> = emptySet()): ArrayList<Int> {
        val ownedTrees = talents.map { TALENT_TREE[it] }.toSet()
        val ownedEnchant = ELEM_ENCHANTS.firstOrNull { hasTalent(it) } ?: -1
        val pool = ArrayList<Pair<Int, Float>>()
        for (id in TALENT_NAMES.indices) {
            if (talentCount(id) >= TALENT_MAX[id]) continue
            if (id in sealedTalents || id in exclude) continue   // v4.3：封印/补抽剔除
            // v3.3：回响之力是新周目专属——仅本局 ng ≥ 1 时入池，普通局永远抽不到
            if (id == T_ECHO && effNgLevel() < 1) continue
            // v4.8：角色专属天赋仅本局角色匹配时入池（换角色新局池子自动切换）
            if (TALENT_CHAR[id] >= 0 && TALENT_CHAR[id] != character) continue
            var w = 10f
            // v4.8：专属流派（3）中性——不吃同流派 ×2 加权（持有专属也不抬另一专属）
            if (TALENT_TREE[id] in 0..2 && ownedTrees.contains(TALENT_TREE[id])) w *= 2f
            if (id in ELEM_ENCHANTS && ownedEnchant >= 0 && id != ownedEnchant) w *= 0.4f
            pool.add(id to w)
        }
        val picks = ArrayList<Int>()
        val work = pool.toMutableList()
        while (picks.size < 3 && work.isNotEmpty()) {
            val total = work.sumOf { it.second.toDouble() }.toFloat()
            var roll = rnd.nextFloat() * total
            var idx = 0
            for (i in work.indices) {
                roll -= work[i].second
                if (roll <= 0f) { idx = i; break }
                idx = i
            }
            picks.add(work.removeAt(idx).first)
        }
        // v4.78 流派保底：已持 ≥2 天赋且三张全与已持流派(0..2)无关时，末位换剩余池中
        // 首张已持流派卡（不额外掷随机数、生成/战斗流序列不变；专属流派3不算保底目标）
        val ownedMainTrees = ownedTrees.filter { it in 0..2 }.toSet()
        if (picks.size == 3 && PlayLogic.draftNeedsPity(talents.size,
                picks.map { TALENT_TREE[it] }, ownedMainTrees)) {
            val cand = work.firstOrNull { TALENT_TREE[it.first] in ownedMainTrees }
            if (cand != null) picks[2] = cand.first
        }
        return picks
    }

    private fun startDraftIfNeeded() {
        if (pendingDrafts <= 0 || pendingEvent != EV_NONE || state != STATE_PLAYING) return
        val picks = rollDraft()
        if (picks.isEmpty()) {
            // v2.9：连战间歇奖励不许凭空消失——天赋池抽空时改发兜底三选一
            // （金币袋/药水箱/圣光沐浴，伪 id 由 resolveTalent 分流结算）；
            // 其它情况（普通升级 draft 抽空）维持旧口径：欠账直接清零。
            if ((isRush() && rushIntermission) || (isArena() && arenaIntermission)) {
                eventTalents = arrayListOf(RUSH_CARD_GOLD, RUSH_CARD_POTION, RUSH_CARD_HEAL)
                draftRerollCount = 0   // v4.3：新一张 draft 重抽计价重置（兜底卡本身不可重抽/封印）
                pendingEvent = EV_TALENT_DRAFT
                paused = true
            } else pendingDrafts = 0
            return
        }
        eventTalents = picks
        draftRerollCount = 0   // v4.3：新一张 draft（升级/祭坛/血契/连战间歇同入口）重抽计价重置
        pendingEvent = EV_TALENT_DRAFT
        paused = true
    }

    /** v4.3：当前 draft 是否为连战兜底奖励卡（伪 id）——兜底卡不可重抽/封印。 */
    fun draftIsRushCards(): Boolean =
        eventTalents?.any { it >= RUSH_CARD_GOLD } == true

    /**
     * v4.3：重抽整组三张——花 draftRerollPrice(draftRerollCount) 金币（30/50/70…，
     * 同一 draft 内递增、换新 draft 由 startDraftIfNeeded 重置）。支出不走 addGold
     * 漏斗（那是入账漏斗），与商店/铁匠支出同口径直接扣 gold。金币不足/非 draft/
     * 兜底卡一律返回 false 且不动任何状态。重抽池含当前三张（未持有、未封印），
     * 故新组恒非空；封印集照常剔除。
     */
    fun rerollDraft(): Boolean {
        if (pendingEvent != EV_TALENT_DRAFT || eventTalents.isNullOrEmpty()) return false
        if (draftIsRushCards()) return false
        val price = draftRerollPrice(draftRerollCount)
        if (gold < price) return false
        gold -= price
        draftRerollCount++
        eventTalents = rollDraft()
        sfx("click")
        return true
    }

    /**
     * v4.3：封印当前 draft 第 idx 张卡——每局 SEAL_LIMIT 次、免费。封印后该天赋
     * 本局不再进池（已持有层数保留），该卡位立即补抽一张新卡（剔除同组其余卡，
     * 不消耗重抽计价）。池中无可补（封印+满层把池抽干）时该卡位直接消失、少出一张；
     * 若封掉的是最后一张：连战间歇改发兜底奖励卡（与池抽空口径对齐、奖励不消失），
     * 其余入口按「放弃本次选择」消费这一次 draft 并衔接下一欠账（玩家主动封掉
     * 唯一选项的代价，对话框文案明示剩余额度）。额度用完/非 draft/兜底卡返回 false。
     */
    fun sealTalentCard(idx: Int): Boolean {
        if (pendingEvent != EV_TALENT_DRAFT) return false
        val picks = eventTalents ?: return false
        if (idx !in picks.indices || draftIsRushCards()) return false
        if (sealsLeft() <= 0) return false
        val id = picks[idx]
        if (id in sealedTalents) return false
        sealedTalents.add(id)
        val others = picks.filterIndexed { i, _ -> i != idx }.toSet()
        val repl = rollDraft(exclude = others).firstOrNull()
        if (repl != null) picks[idx] = repl else picks.removeAt(idx)
        say("🚫 封印天赋【${TALENT_NAMES[id]}】——本局不再出现（剩 ${sealsLeft()} 次）")
        sfx("click")
        if (picks.isEmpty()) {
            if ((isRush() && rushIntermission) || (isArena() && arenaIntermission)) {
                eventTalents = arrayListOf(RUSH_CARD_GOLD, RUSH_CARD_POTION, RUSH_CARD_HEAL)
            } else {
                pendingDrafts = max(0, pendingDrafts - 1)
                eventTalents = null
                pendingEvent = EV_NONE
                paused = false
                startDraftIfNeeded()
                startNextRushRoundIfReady(); startNextArenaWaveIfReady()
            }
        }
        return true
    }

    /** 玩家选定一张天赋牌。 */
    fun resolveTalent(id: Int) {
        if (pendingEvent != EV_TALENT_DRAFT) return
        // v2.9：连战兜底卡（伪 id）不进天赋列表，按卡面直接结算，随后同普通 draft 一样
        // 续开下一欠账 draft / 衔接下一轮
        if (id == RUSH_CARD_GOLD || id == RUSH_CARD_POTION || id == RUSH_CARD_HEAL) {
            when (id) {
                RUSH_CARD_GOLD -> { val g = addGold(RUSH_CARD_GOLD_AMOUNT); say("奖励：金币袋，+$g 金币！") }
                RUSH_CARD_POTION -> {
                    potions = min(9, potions + RUSH_CARD_POTION_AMOUNT)
                    say("奖励：药水箱，药水 +$RUSH_CARD_POTION_AMOUNT！")
                }
                else -> { hp = maxHp; say("奖励：圣光沐浴，生命全回复！") }
            }
            pendingDrafts = max(0, pendingDrafts - 1)
            spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.4f)
            eventTalents = null
            pendingEvent = EV_NONE
            paused = false
            startDraftIfNeeded()
            startNextRushRoundIfReady(); startNextArenaWaveIfReady()
            return
        }
        val bondIdx = TALENT_BOND[id]              // v3.13：入表前先记该系羁绊状态（判「刚好集齐」）；v4.8 专属为 -1
        val bondWasOn = bondIdx >= 0 && bondOn(bondIdx)
        talents.add(id)
        talentGainHook?.invoke(id)                 // v4.8：图鉴天赋收集钩子
        pendingDrafts = max(0, pendingDrafts - 1)
        if (id == T_HP) {
            maxHp += 14
            hp = min(maxHp, hp + 14)
        }
        say("领悟天赋【${TALENT_NAMES[id]}】（${TALENT_TREE_NAMES[TALENT_TREE[id]]}）！")
        if (bondIdx >= 0 && !bondWasOn && bondOn(bondIdx)) {   // v3.13：这一选让该系集齐第 3 种 → 羁绊激活反馈
            say("✨ 羁绊激活：${BOND_NAMES[bondIdx]}！${BOND_DESC[bondIdx]}")
            sfx("levelup")
        }
        spawnParticle(fx, fy, 0xFFB45EE0.toInt(), 12, 2.4f)
        eventTalents = null
        pendingEvent = EV_NONE
        paused = false
        // 连升多级时接着开下一轮 draft
        startDraftIfNeeded()
        // v2.9：连战间歇的奖励 draft 全部结清 → 开下一轮（普通模式此调用恒为空转）
        startNextRushRoundIfReady(); startNextArenaWaveIfReady()
    }

    /**
     * v4.7：伤害构成文案（暂停菜单/结算页共用）——按来源占比降序，只列 >0 的来源，
     * 文本条 10 格。分母 = dmgBySrc 总和（与 statDmgDealt 同漏斗、恒相等）。
     */
    fun dmgCompositionText(): String {
        val total = dmgBySrc.sum()
        if (total <= 0) return "伤害构成：（本局尚未造成伤害）"
        val sb = StringBuilder("伤害构成（总输出 ${fmtNum(total)}）：")
        for (i in SRC_NAMES.indices.filter { dmgBySrc[it] > 0 }.sortedByDescending { dmgBySrc[it] }) {
            val pct = dmgBySrc[i] * 100 / total
            val bars = (pct / 10).coerceIn(0, 10)
            sb.append("\n${SRC_NAMES[i]} ${fmtNum(dmgBySrc[i])} · $pct% ")
            repeat(bars) { sb.append("▓") }
            repeat(10 - bars) { sb.append("░") }
        }
        if (envKills > 0) sb.append("\n借地形击杀 ×$envKills（陷阱/爆裂桶）")   // v4.45
        if (petHealTotal > 0) sb.append("\n🐾 宠物治愈累计 +$petHealTotal（本局，读档后从 0 续计）")   // v4.50 宠物贡献（输出见构成「宠物」行）
        return sb.toString()
    }

    /** 已拥有天赋的汇总文案（暂停菜单查看用）。v3.13：顶部加羁绊进度行与已激活效果，
     *  每条天赋名后带羁绊系别〔X系〕（与【流派】是两个维度）。 */
    fun talentSummary(): String {
        if (talents.isEmpty()) return "尚未获得天赋（升级时三选一）"
        val head = StringBuilder("羁绊进度：${bondProgressLine(talents)}（同系集齐 $BOND_NEED 种激活）")
        val act = activeBonds()
        if (act.isNotEmpty()) head.append("\n已激活羁绊：")
            .append(act.joinToString("；") { "${BOND_NAMES[it]}（${BOND_DESC[it]}）" })
        return head.toString() + "\n" + talents.groupingBy { it }.eachCount().entries
            .sortedBy { it.key }
            .joinToString("\n") { (id, n) ->
                // v4.8：专属天赋（系别 -1）标〔X专属〕，通用标〔X系〕
                val tag = if (TALENT_BOND[id] >= 0) "〔${BOND_NAMES[TALENT_BOND[id]]}系〕"
                    else "〔${CHAR_NAMES[TALENT_CHAR[id]]}专属〕"
                "【${TALENT_TREE_NAMES[TALENT_TREE[id]]}】${TALENT_NAMES[id]}$tag" +
                    (if (n > 1) " ×$n" else "") + " — ${TALENT_DESC[id]}"
            }
    }

    /**
     * v2.5：掷本层变异（生成流）。第 1 层与 Boss 层恒不变异（新手层与 Boss 战保持纯粹）；
     * 其余层约 30% 概率带一个变异，四种等权。每日挑战同种子 → 同层同变异（掷点只走生成流）。
     */
    private fun rollFloorMutation(): Int {
        if (floor <= 1 || bossTypeAt(floor) >= 0) return MUT_NONE
        if (genRnd.nextFloat() >= MUT_CHANCE) return MUT_NONE
        return 1 + genRnd.nextInt(4)
    }

    fun generateFloor() {
        dismissAlly(withFx = false) // v3.5：盟友不跨层——下楼/新局生成新层时消散（瞬时实体不入存档的同口径）
        clearTurret() // v4.15：炮台同口径不跨层
        // v4.70：雇佣兵跨层保留——位置由 updateMerc 超距瞬移回收；复评修复：上限随玩家
        // 当前上限重算（保已损比例）+ 跨层回复 15% 上限，防长局快照贬值/治疗税过高
        if (mercAlive()) {
            val newMax = max(50, (maxHp * MERC_HP_FRAC).roundToInt())
            if (newMax > mercMaxHp) {
                mercHp = max(1, (mercHp.toFloat() * newMax / mercMaxHp).roundToInt())
                mercMaxHp = newMax
            }
            mercHp = min(mercMaxHp, mercHp + max(1, (mercMaxHp * 0.15f).roundToInt()))
            syncMercEntity() // v4.72：跨层缩放/回复后实体同步
        }
        // v2.4：试炼标志在此消费——下楼时置位的 trialNext 决定本层是否为试炼层，
        // 消费后清零（重试/兜底路径都走同一口径，trialActive 在整层生成期间恒定，
        // 因为 makeMonster 在生成与战斗期都会读它）；试炼门位置每层重掷、先清 -1。
        trialActive = trialNext
        trialNext = false
        trialStairsX = -1; trialStairsY = -1
        // v2.5：本层变异在此掷定（生成流，与试炼标志同点消费）——必须在 tryGenerateFloor
        // 之前且重试间恒定：makeMonster 的狂怒乘区、宁静减怪都读它，重掷会让同层数值漂移。
        floorMutation = rollFloorMutation()
        // v1.7.8 保险（P3）：重试加上限，极端情况下兜底生成一层最简楼层，绝不死循环
        var tries = 0
        while (tries++ < 50) {
            if (tryGenerateFloor()) return
        }
        fallbackFloor()
    }

    /** generateFloor 连续失败时的兜底：单间起始房 + 出口房，保证游戏能继续。 */
    private fun fallbackFloor() {
        tiles = IntArray(W * H)
        secretFound = false; secretWallX = -1; secretWallY = -1
        secretX0 = -1; secretY0 = -1; secretW = 0; secretH = 0
        genLoopDoorTiles.clear()
        rooms.clear(); doors.clear(); monsters.clear(); items.clear()
        chests.clear(); barrels.clear()
        projectiles.clear(); particles.clear(); floaters.clear(); coinFlies.clear()
        fxAnims.clear(); fxPending.clear(); zapFx.clear(); windStreaks.clear()
        pendingProjectiles.clear(); clearEnemyProjectilesPending = false
        hasMerchant = false; merchantX = -1; merchantY = -1; merchantCell = -1
        shopWeapon = null; shopWeaponSold = false; shopPotionLeft = 3; shopReviveSold = false
        shopMod = -1; shopModSold = false   // v1.15：兜底层无商店
        shopArmor = null; shopArmorPrice = 0; shopArmorSold = false   // v2.7：兜底层无防具货位
        shopElixir = -1; shopElixirSold = false   // v3.15：兜底层无药剂货位
        lockCell = -1
        resetNpcFloorState()
        // 起始房（中心格 4）与出口房（右中格 5）各铺一间房，共享墙两侧开门连通
        // （写法与 tryGenerateFloor 第 3/4/5/6 步保持一致）
        val startRoom = FloorRoom(4, RT_START).apply { visited = true; cleared = true }
        val exitRoom = FloorRoom(5, RT_EXIT).apply { cleared = true }
        rooms.add(startRoom); rooms.add(exitRoom)
        for (r in rooms) {
            for (yy in r.y0 + 1 until r.y0 + CH - 1) for (xx in r.x0 + 1 until r.x0 + CW - 1) setTile(xx, yy, T_FLOOR)
        }
        val dy = startRoom.y0 + CH / 2
        setTile(startRoom.x0 + CW - 1, dy, T_DOOR); setTile(startRoom.x0 + CW, dy, T_DOOR)
        doors.add(Door(startRoom.x0 + CW - 1, dy, 4, 5))
        doors.add(Door(startRoom.x0 + CW, dy, 4, 5))
        fx = startRoom.centerX + 0.5f; fy = startRoom.centerY + 0.5f
        if (hasStairs()) { stairsX = exitRoom.centerX; stairsY = exitRoom.centerY }
        else { stairsX = -1; stairsY = -1 }
    }

    // ================= v2.9：Boss 连战（竞技场 / 轮次 / 间歇） =================

    /** 连战 Boss 出生点（竞技场北侧中央）与玩家出生点（南侧中央），柱子落版时两处留空。 */
    private fun rushBossSpawnX(): Float = W / 2 + 0.5f
    private fun rushBossSpawnY(): Float = 5.5f
    private fun rushPlayerSpawnX(): Float = W / 2 + 0.5f
    private fun rushPlayerSpawnY(): Float = H - 6 + 0.5f

    /**
     * 竞技场生成：整图一间大房——外圈一格墙、内部全地板；无楼梯/门/NPC/商店/宝箱/
     * 密室/机关（试炼/变异/密室在本模式关闭，相关字段在 newRun 已重置、此处再清一遍
     * 保证读档重建路径外的一切入口都干净）。rooms 仍登记 9 格 RT_START：小地图与
     * playerCell 口径和普通层一致；RT_START 非战斗房，不触发锁门与清房掉箱，
     * 怪物 roomCell 统一记中心格 4。
     */
    // ================= v4.79：大地图探索（开放原野 / 地窟双向） =================

    /**
     * 生成当前 tier 的开放原野：整图开放（外圈墙、内部地板、树石柱障碍），
     * rooms 仍登记 9 格 RT_START（小地图/playerCell 口径与普通层一致，
     * RT_START 非战斗房不锁门、不清房掉箱）；野怪/地标/采集/营地/地窟
     * 位置全由 WorldLogic 确定性布局给出（不耗生成流/战斗流）。
     * 每次进入原野（开局/地窟返回）野怪与采集刷新，地标/营地掩码由
     * 调用方按 tier 决定是否清零（返回新 tier 时清，读档恢复不清）。
     */
    fun generateWorldMap() {
        dismissAlly(withFx = false)
        clearTurret()
        tiles = IntArray(W * H)
        secretFound = false; secretWallX = -1; secretWallY = -1
        secretX0 = -1; secretY0 = -1; secretW = 0; secretH = 0
        genLoopDoorTiles.clear()
        rooms.clear(); doors.clear(); monsters.clear(); items.clear()
        chests.clear(); barrels.clear()
        projectiles.clear(); particles.clear(); floaters.clear(); coinFlies.clear()
        fxAnims.clear(); fxPending.clear(); zapFx.clear(); windStreaks.clear()
        pendingProjectiles.clear(); clearEnemyProjectilesPending = false
        hasMerchant = false; merchantX = -1; merchantY = -1; merchantCell = -1
        shopWeapon = null; shopWeaponSold = false; shopPotionLeft = 3; shopReviveSold = false
        shopMod = -1; shopModSold = false
        shopArmor = null; shopArmorPrice = 0; shopArmorSold = false
        shopElixir = -1; shopElixirSold = false
        lockCell = -1
        resetNpcFloorState()   // 事件房/NPC 本层状态清零（审查 P1-3 核对：同 generateFloor 口径）
        pendingEvent = EV_NONE; eventWeapons = null; eventItem = null
        floorMutation = MUT_NONE; trialActive = false; trialNext = false
        trialStairsX = -1; trialStairsY = -1
        for (cell in 0..8) {
            val room = FloorRoom(cell, RT_START)
            room.cleared = true
            if (cell == 7) room.visited = true   // 出生点在南中格
            rooms.add(room)
        }
        for (yy in 1 until H - 1) for (xx in 1 until W - 1) setTile(xx, yy, T_FLOOR)
        val lay = WorldLogic.layout(runSeed, floor, worldRegion)
        worldLayout = lay
        for (o in lay.obstacles) setTile(o % W, o / W, T_PILLAR)
        fx = lay.spawn % W + 0.5f; fy = lay.spawn / W + 0.5f
        stairsX = -1; stairsY = -1
        worldCampAway = true; worldCaveAway = true
        worldGateAway = true; worldEventAway = true; worldEventIdx = -1
        for ((type, c, elite) in lay.monsters) {
            val m = makeMonster(type, c % W + 0.5f, c / W + 0.5f, elite)
            if (worldRegion == 1) scaleRegion2Monster(m)
            m.roomCell = (c / W / CH).coerceIn(0, 2) * 3 + (c % W / CW).coerceIn(0, 2)
            monsters.add(m)
        }
    }

    /** 地窟入口确认进入：生成一层地牢（floor=tier 缩放），楼梯通关后返回原野。 */
    fun resolveWorldCaveEnter(): Boolean {
        if (pendingEvent != EV_WORLD_CAVE || !isWorld() || worldInCave) return false
        pendingEvent = EV_NONE; paused = false
        worldInCave = true
        generateFloor()
        floorChanged = true
        sfx("door")
        say("你钻进地窟——清掉出口房的守卫，楼梯会带你回到原野（区域等级 +1）。")
        say(StoryText.floorLine(floor))
        return true
    }

    /** 地窟通关返回原野（descend 收口拦截）：奖励 + tier+1 + 原野刷新。 */
    private fun returnFromCave() {
        worldInCave = false
        worldCavesCleared++
        val g = addGold(WorldLogic.caveClearGold(floor))
        say("地窟通关！带着战利品回到原野（金币 +$g），野外变得更危险了。")
        floor++
        worldLandmarkMask = 0; worldGatherMask = 0; worldCampRested = false
        worldEventMask = 0
        worldAltLandmarkMask = 0; worldAltGatherMask = 0; worldAltEventMask = 0
        generateWorldMap()
        floorChanged = true
        sfx("door")
        say("${WorldLogic.REGION_NAMES[worldRegion]} · 区域等级 $floor：地标、采集与野外事件已刷新，地窟入口在北边。")
    }

    /** 营地休息：回复 25% 最大生命，每 tier 一次。返回实际回复，-1=不可用。 */
    fun resolveWorldCampRest(): Int {
        if (pendingEvent != EV_WORLD_CAMP || !isWorld() || worldInCave || worldCampRested) return -1
        worldCampRested = true
        val heal = (maxHp * WorldLogic.CAMP_HEAL_FRAC).roundToInt().coerceAtLeast(1)
        val real = min(maxHp, hp + heal) - hp
        hp += real
        say("在营地歇了口气：恢复 $real 点生命。")
        spawnParticle(fx, fy, 0xFF7FD08A.toInt(), 12, 2.4f)
        return real
    }

    /** 营地传送：到已首访地标旁（免费）。成功返回 true。 */
    fun resolveWorldTeleport(landmarkIdx: Int): Boolean {
        val lay = worldLayout ?: return false
        if (pendingEvent != EV_WORLD_CAMP || !isWorld() || worldInCave) return false
        if (landmarkIdx !in WorldLogic.LANDMARK_NAMES.indices) return false
        if (worldLandmarkMask and (1 shl landmarkIdx) == 0) return false
        val c = lay.landmarks[landmarkIdx]
        fx = c % W + 0.5f; fy = c / W + 1.5f
        if (tile(fx.toInt(), fy.toInt()) == T_PILLAR || tile(fx.toInt(), fy.toInt()) == T_WALL) {
            fx = c % W + 0.5f; fy = c / W + 0.5f
        }
        worldCampAway = true; worldCaveAway = true
        worldGateAway = true; worldEventAway = true
        sfx("door")
        say("营地传送阵亮起——你来到${WorldLogic.landmarkName(worldRegion, landmarkIdx)}旁。")
        return true
    }

    /** v4.82：第二区野怪缩放（血/攻/经验/金币 ×1.12，披露见 WorldLogic）。 */
    private fun scaleRegion2Monster(m: Monster) {
        m.maxHp = (m.maxHp * WorldLogic.REGION2_STAT_MUL).roundToInt().coerceAtLeast(1)
        m.hp = m.maxHp
        m.atk = (m.atk * WorldLogic.REGION2_STAT_MUL).roundToInt().coerceAtLeast(1)
        m.xp = (m.xp * WorldLogic.REGION2_STAT_MUL).roundToInt()
        m.gold = (m.gold * WorldLogic.REGION2_STAT_MUL).roundToInt()
    }

    /** v4.82：界门通行——一区→二区须区域等级≥3，返回一区恒可；切区互换两区掩码。 */
    fun resolveWorldGate(): Boolean {
        if (pendingEvent != EV_WORLD_GATE || !isWorld() || worldInCave) return false
        if (worldRegion == 0 && floor < WorldLogic.REGION2_UNLOCK_TIER) return false
        pendingEvent = EV_NONE; paused = false
        val lm = worldLandmarkMask; worldLandmarkMask = worldAltLandmarkMask; worldAltLandmarkMask = lm
        val gm = worldGatherMask; worldGatherMask = worldAltGatherMask; worldAltGatherMask = gm
        val em = worldEventMask; worldEventMask = worldAltEventMask; worldAltEventMask = em
        worldRegion = 1 - worldRegion
        generateWorldMap()
        // 落点：新区域界门旁（generateWorldMap 已把玩家放出生点，此处改放界门侧）
        val lay = worldLayout
        if (lay != null && lay.gate >= 0) {
            fx = lay.gate % W + 0.5f; fy = lay.gate / W + 1.5f
            if (tile(fx.toInt(), fy.toInt()) == T_PILLAR || tile(fx.toInt(), fy.toInt()) == T_WALL ||
                monsters.any { hypot(it.fx - fx, it.fy - fy) < 0.9f }) {
                fx = lay.gate % W + 0.5f; fy = lay.gate / W + 0.5f
            }
        }
        worldGateAway = true
        floorChanged = true
        sfx("door")
        say("穿过界门——${WorldLogic.REGION_NAMES[worldRegion]} · 区域等级 $floor。" +
            if (worldRegion == 1) "霜与烬同路，野怪更强，地标与采集也更丰厚。" else "回到临渊原野。")
        return true
    }

    /**
     * v4.82：野外事件结算（accept=false 只离开不结算、不标记）。
     * 返回码：0=未结算/离开，1=商队成交，-1=金币不足，2=遗迹得宝，
     * 3=遗迹机关，4=兽潮迎战。结算后事件掩码标记，本 tier 本区不重演。
     */
    fun resolveWorldEvent(accept: Boolean): Int {
        val lay = worldLayout ?: return 0
        if (pendingEvent != EV_WORLD_EVENT || !isWorld() || worldInCave) return 0
        val idx = worldEventIdx
        if (idx !in 0 until WorldLogic.EVENT_COUNT) return 0
        if (worldEventMask and (1 shl idx) != 0) return 0
        if (!accept) { worldEventAway = true; return 0 }
        val kind = lay.eventKinds.getOrElse(idx) { WorldLogic.EVK_CARAVAN }
        when (kind) {
            WorldLogic.EVK_CARAVAN -> {
                val cost = WorldLogic.caravanCost(floor)
                if (gold < cost) { say("商队补给要 $cost 金币，你的金币不够。"); return -1 }
                gold -= cost
                if (potions < potionCap()) potions++ else addGold(15)
                worldEventMask = worldEventMask or (1 shl idx)
                say("商队补给成交：药水 ×1、药草 ×${WorldLogic.CARAVAN_HERB}（花 $cost 金币）。")
                gainHerb(WorldLogic.CARAVAN_HERB, "商队补给")
                sfx("chest")
                return 1
            }
            WorldLogic.EVK_RUIN -> {
                worldEventMask = worldEventMask or (1 shl idx)
                if (WorldLogic.ruinSuccess(runSeed, floor, worldRegion, idx)) {
                    val g = addGold(WorldLogic.ruinGold(floor))
                    say("古代遗迹深处藏着前人的宝箱——金币 +$g！")
                    sfx("chest")
                    spawnParticle(fx, fy, 0xFFF5C542.toInt(), 14, 2.6f)
                    return 2
                }
                val dmg = (maxHp * WorldLogic.RUIN_TRAP_FRAC).roundToInt().coerceAtLeast(1)
                hp = max(1, hp - dmg)
                say("遗迹机关触发！落石擦过肩头，损失 $dmg 点生命（机关已耗尽）。")
                sfx("hurt")
                spawnParticle(fx, fy, 0xFFFF6B5E.toInt(), 12, 2.4f)
                return 3
            }
            else -> { // 兽潮迎战：先刷怪、确有怪才付悬赏并标记（审查 P2 防 0 刷白嫖）
                val c = lay.events[idx]
                val types = if (worldRegion == 1)
                    intArrayOf(M_ORC, M_OGRE, M_DEMON) else intArrayOf(M_GOBLIN, M_ORC, M_CHARGER)
                var spawned = 0
                for (k in 0 until WorldLogic.BEAST_COUNT) {
                    val mx = (c % W + (k - 1) * 2).coerceIn(1, W - 2)
                    val my = (c / W + if (k == 1) -2 else 1).coerceIn(1, H - 2)
                    if (tile(mx, my) == T_PILLAR || tile(mx, my) == T_WALL) continue
                    val m = makeMonster(types[k % types.size], mx + 0.5f, my + 0.5f,
                        floor >= 2 && k == 0)
                    if (worldRegion == 1) scaleRegion2Monster(m)
                    m.roomCell = (my / CH).coerceIn(0, 2) * 3 + (mx / CW).coerceIn(0, 2)
                    monsters.add(m); spawned++
                }
                if (spawned == 0) { say("兽潮踪迹已散，野兽没有现身。"); return 0 }
                worldEventMask = worldEventMask or (1 shl idx)
                val g = addGold(WorldLogic.beastBounty(floor))
                say("兽潮逼近！迎战悬赏预付金币 +$g——$spawned 只野兽扑了过来！")
                sfx("boss")
                return 4
            }
        }
    }

    private fun generateRushArena() {
        dismissAlly(withFx = false)   // v3.5：连战每轮重建竞技场，盟友同样不跨轮（与不跨层同口径）
        clearTurret()                 // v4.15：炮台不跨轮
        tiles = IntArray(W * H)
        secretFound = false; secretWallX = -1; secretWallY = -1
        secretX0 = -1; secretY0 = -1; secretW = 0; secretH = 0
        genLoopDoorTiles.clear()
        rooms.clear(); doors.clear(); monsters.clear(); items.clear()
        chests.clear(); barrels.clear()
        projectiles.clear(); particles.clear(); floaters.clear(); coinFlies.clear()
        fxAnims.clear(); fxPending.clear(); zapFx.clear(); windStreaks.clear()
        pendingProjectiles.clear(); clearEnemyProjectilesPending = false
        hasMerchant = false; merchantX = -1; merchantY = -1; merchantCell = -1
        shopWeapon = null; shopWeaponSold = false; shopPotionLeft = 3; shopReviveSold = false
        shopMod = -1; shopModSold = false
        shopArmor = null; shopArmorPrice = 0; shopArmorSold = false
        shopElixir = -1; shopElixirSold = false
        lockCell = -1
        resetNpcFloorState()
        for (cell in 0..8) {
            val room = FloorRoom(cell, RT_START)
            room.cleared = true
            if (cell == 4) room.visited = true
            rooms.add(room)
        }
        for (yy in 1 until H - 1) for (xx in 1 until W - 1) setTile(xx, yy, T_FLOOR)
        fx = rushPlayerSpawnX(); fy = rushPlayerSpawnY()
        stairsX = -1; stairsY = -1
        stampRushPillars()
    }

    /**
     * 竞技场柱子：从 v1.7.6/v2.6 的布局模板池里抽 3 个不重复模板，落到四个象限锚点
     * （随机取 3 个），出生点与 Boss 点周围 3 格留空。落版后做整场 BFS 连通复检：
     * 任一地板不可达就整批撤柱——竞技场绝不允许被柱子切成孤岛。
     */
    private fun stampRushPillars() {
        val pool = listOf(LAYOUT_FOUR_PILLARS, LAYOUT_DIAMOND, LAYOUT_CORNERS, LAYOUT_RING,
            LAYOUT_SPLIT_V, LAYOUT_SPLIT_H, LAYOUT_DOUBLE, LAYOUT_PILLAR_GRID, LAYOUT_TWIN_PONDS)
        val anchors = arrayOf(
            intArrayOf(3, 3), intArrayOf(21, 3), intArrayOf(3, 15), intArrayOf(21, 15))
        val order = anchors.toMutableList()
        order.shuffle(genRnd)
        val used = HashSet<Int>()
        val placed = ArrayList<Int>()
        for (a in order.take(3)) {
            var t = genRnd.nextInt(pool.size)
            var guard = 0
            while (t in used && guard++ < 20) t = genRnd.nextInt(pool.size)
            used.add(t)
            val flipX = genRnd.nextBoolean(); val flipY = genRnd.nextBoolean()
            for (c in pool[t]) {
                val lx = if (flipX) (CW - 3) - c[0] else c[0]
                val ly = if (flipY) (CH - 3) - c[1] else c[1]
                val gx = a[0] + lx; val gy = a[1] + ly
                if (gx !in 1 until W - 1 || gy !in 1 until H - 1) continue
                if (abs(gx + 0.5f - fx) < 3f && abs(gy + 0.5f - fy) < 3f) continue
                if (abs(gx + 0.5f - rushBossSpawnX()) < 3f && abs(gy + 0.5f - rushBossSpawnY()) < 3f) continue
                if (tile(gx, gy) != T_FLOOR) continue
                setTile(gx, gy, T_PILLAR)
                placed.add(gy * W + gx)
            }
        }
        if (placed.isNotEmpty() && !arenaConnected()) {
            for (p in placed) setTile(p % W, p / W, T_FLOOR)
        }
    }

    /** 竞技场连通复检：从玩家出生点 BFS，所有非墙非柱格必须可达。 */
    private fun arenaConnected(): Boolean {
        var free = 0
        for (t in tiles) if (t != T_WALL && t != T_PILLAR) free++
        val seen = HashSet<Int>()
        val stack = ArrayList<Int>()
        val start = fy.toInt() * W + fx.toInt()
        stack.add(start); seen.add(start)
        while (stack.isNotEmpty()) {
            val cur = stack.removeAt(stack.size - 1)
            val cx = cur % W; val cy = cur / W
            for ((dx, dy) in arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))) {
                val nx = cx + dx; val ny = cy + dy
                if (nx !in 0 until W || ny !in 0 until H) continue
                val t = tile(nx, ny)
                if (t == T_WALL || t == T_PILLAR) continue
                val np = ny * W + nx
                if (seen.add(np)) stack.add(np)
            }
        }
        return seen.size == free
    }

    /**
     * 刷当前轮 Boss（+ 概率精英随从）。Boss 强度由 makeMonster 读 effFloor() 自动按
     * 等效层缩放；狂暴（v2.4）在 damageMonster/帧检里照常生效，本函数不特殊处理。
     * 随从落点在 Boss 周围找干净地板（避柱/避重叠），找不到就贴身偏移兜底。
     */
    private fun spawnRushBoss() {
        val type = rushBossType(rushRound)
        val boss = makeMonster(type, rushBossSpawnX(), rushBossSpawnY(), false)
        boss.roomCell = 4
        monsters.add(boss)
        sfx("boss")
        spawnFx(FxSpecs.FX_SLAM, boss.fx, boss.fy)
        say(StoryText.bossLine(type, 0))
        if (rnd.nextFloat() < rushAddChance(rushRound)) {
            val addType = pickEliteType()
            var ax = boss.fx - 3f; var ay = boss.fy + 1f
            for ((ox, oy) in arrayOf(
                intArrayOf(-3, 1), intArrayOf(3, 1), intArrayOf(-3, 3),
                intArrayOf(3, 3), intArrayOf(0, 4))) {
                val cx = (boss.fx + ox).toInt(); val cy = (boss.fy + oy).toInt()
                if (cx in 1 until W - 1 && cy in 1 until H - 1 && tile(cx, cy) == T_FLOOR &&
                    monsters.none { it.fx.toInt() == cx && it.fy.toInt() == cy }) {
                    ax = cx + 0.5f; ay = cy + 0.5f; break
                }
            }
            val add = makeMonster(addType, ax, ay, true)
            add.roomCell = 4
            monsters.add(add)
            say("精英随从现身了——先清随从还是直取 Boss？")
        }
    }

    /**
     * 连战 Boss 被击杀（killMonster 收口）：进间歇——
     * 清场（场上随从直接消散，不计击杀/掉落；敌方弹道走待清标记，在安全点统一清掉，
     * 保证间歇与选卡期间玩家不会被残弹打死）；
     * 回血 30% 最大生命 + 药水 1 瓶；欠一次奖励三选一（pendingDrafts++，
     * 走既有天赋 draft 通道，天赋池抽空时 startDraftIfNeeded 改发兜底卡）。
     */
    private fun onRushBossDown(m: Monster) {
        rushBosses++
        for (o in monsters.toList()) {
            spawnFx(FxSpecs.FX_POOF, o.fx, o.fy)
            spawnParticle(o.fx, o.fy, MON_COLORS[o.type], 8, 2.6f)
        }
        monsters.clear()
        clearEnemyProjectilesPending = true
        val heal = (maxHp * RUSH_HEAL_FRAC).roundToInt().coerceAtLeast(1)
        val realHeal = min(maxHp, hp + heal) - hp
        hp += realHeal
        if (potions < potionCap()) potions++
        rushIntermission = true
        // v3.12：新间歇——轮间商店限购计数清零（待生效增益已在开轮时转入生效位、
        // 生效位在本轮战斗中保持不动，都不在此清）
        rushShopBathUsed = false; rushShopModsBought = 0
        pendingDrafts++
        say("第 $rushRound 轮——${m.name}倒下了！恢复 $realHeal 点生命、药水 +1。")
        say("喘口气，选一份奖励，迎战下一轮！")
    }

    /**
     * 奖励 draft 全部结清后开下一轮（resolveTalent 链尾调用）。
     * 条件缺一不可：连战模式、间歇中、无待处理事件、无未结 draft——
     * 中途存档读档回到间歇态时 pendingDrafts ≥1（见 deserialize 保险），draft 会先重开，
     * 不会跳过奖励直接刷 Boss。
     */
    private fun startNextRushRoundIfReady() {
        if (!isRush() || !rushIntermission || pendingEvent != EV_NONE || pendingDrafts > 0) return
        rushIntermission = false
        // v3.12：增益转正——间歇所购增益在本轮生效、待生效位清空；上一轮的生效增益
        // 在此处被新值覆盖（无新购即 NONE），故增益严格只活一轮。限购计数同步清零
        // （间歇内的计数使命到开轮即结束；间歇中途读档时计数由存档原样恢复、不在此清）
        rushBuffActive = rushBuffPending; rushBuffPending = RUSH_BUFF_NONE
        rushShopBathUsed = false; rushShopModsBought = 0
        rushRound++
        spawnRushBoss()
        say("第 $rushRound 轮——${MON_NAMES[rushBossType(rushRound)]}来了！")   // v3.24：播报改按名册通用（三 Boss 轮换）
    }

    /**
     * v4.88：刷当前竞技场波次。普通波怪群（精英数按 ArenaLogic，种类走
     * pickMonsterType/pickEliteType 战斗流、强度走 effFloor=波次现行漏斗）；
     * Boss 波 = Boss（轮换同连战 rushBossType(波/5)）+ 随从。落点取竞技场
     * 固定环位（避柱/避重叠/离玩家 >3 格），全失败时扫描兜底——绝不刷 0 只
     * 卡死波次（同挑战房落位兜底口径）。
     */
    private fun spawnArenaWave() {
        val spots = arrayOf(
            intArrayOf(8, 6), intArrayOf(24, 6), intArrayOf(8, 13), intArrayOf(24, 13),
            intArrayOf(16, 8), intArrayOf(6, 9), intArrayOf(26, 9), intArrayOf(12, 5),
            intArrayOf(20, 5), intArrayOf(16, 16), intArrayOf(10, 18), intArrayOf(22, 18))
        var spotIdx = 0
        fun nextSpot(): Pair<Float, Float> {
            while (spotIdx < spots.size) {
                val (sx, sy) = spots[spotIdx++]
                if (tile(sx, sy) == T_FLOOR &&
                    monsters.none { it.fx.toInt() == sx && it.fy.toInt() == sy } &&
                    hypot(sx + 0.5f - fx, sy + 0.5f - fy) > 3f)
                    return (sx + 0.5f) to (sy + 0.5f)
            }
            for (yy in 2 until H - 2) for (xx in 2 until W - 2) {
                if (tile(xx, yy) == T_FLOOR &&
                    monsters.none { it.fx.toInt() == xx && it.fy.toInt() == yy } &&
                    hypot(xx + 0.5f - fx, yy + 0.5f - fy) > 3f)
                    return (xx + 0.5f) to (yy + 0.5f)
            }
            // v4.88 审查P2：兜底落点错开 Boss 本体格，防随从叠格
            return (rushBossSpawnX() + 2f) to (rushBossSpawnY() + 2f)
        }
        if (ArenaLogic.isBossWave(arenaWave)) {
            val type = rushBossType(arenaWave / ArenaLogic.BOSS_EVERY)
            val boss = makeMonster(type, rushBossSpawnX(), rushBossSpawnY(), false)
            boss.roomCell = 4
            monsters.add(boss)
            monsterSeenHook?.invoke(boss.type)
            sfx("boss")
            spawnFx(FxSpecs.FX_SLAM, boss.fx, boss.fy)
            say(StoryText.bossLine(type, 0))
            repeat(ArenaLogic.bossMinionCount(arenaWave)) {
                val (mx, my) = nextSpot()
                val m = makeMonster(pickMonsterType(rnd), mx, my, false, rnd)
                m.roomCell = 4
                monsters.add(m)
                monsterSeenHook?.invoke(m.type)
                spawnFx(FxSpecs.FX_POOF, m.fx, m.fy)
            }
            say("第 $arenaWave 波——Boss 波！${monsters.size} 只怪，撑住！")
        } else {
            val count = ArenaLogic.monsterCount(arenaWave)
            val elites = ArenaLogic.eliteCount(arenaWave)
            repeat(count) { i ->
                val elite = i < elites
                val type = if (elite) pickEliteType(rnd) else pickMonsterType(rnd)
                val (mx, my) = nextSpot()
                val m = makeMonster(type, mx, my, elite, rnd)
                m.roomCell = 4
                monsters.add(m)
                monsterSeenHook?.invoke(m.type)
                spawnFx(FxSpecs.FX_POOF, m.fx, m.fy)
            }
            say("第 $arenaWave 波——${monsters.size} 只怪现身" +
                (if (elites > 0) "（精英 $elites 只）" else "") + "！")
        }
    }

    /**
     * v4.88：竞技场波清判定（killMonster/explodeBomber/回声消散尾部统一调用）：
     * 场上无怪且非间歇 → 进间歇：回血 15% + 金币犒赏（addGold 漏斗）+
     * Boss 波药水 +1，欠一次奖励三选一（同连战间歇 draft 通道，池抽空改发
     * 兜底卡）。敌方残弹走待清标记，间歇选卡不被残弹打死（同连战口径）。
     */
    private fun checkArenaWaveCleared() {
        if (!isArena() || arenaIntermission || state != STATE_PLAYING) return
        if (monsters.isNotEmpty()) return
        arenaIntermission = true
        clearEnemyProjectilesPending = true
        val heal = (maxHp * ArenaLogic.HEAL_FRAC).roundToInt().coerceAtLeast(1)
        val realHeal = min(maxHp, hp + heal) - hp
        hp += realHeal
        val g = addGold(ArenaLogic.rewardGold(arenaWave))
        var potionNote = ""
        if (ArenaLogic.isBossWave(arenaWave) && potions < potionCap()) {
            potions++; potionNote = "、药水 +1"
        }
        pendingDrafts++
        say("第 $arenaWave 波清完！恢复 $realHeal 点生命、金币 +$g$potionNote。")
        say("喘口气，选一份奖励，迎战第 ${arenaWave + 1} 波！")
    }

    /** v4.88：奖励 draft 结清后刷下一波（resolveTalent/seal 链尾调用，同连战）。 */
    private fun startNextArenaWaveIfReady() {
        if (!isArena() || !arenaIntermission || pendingEvent != EV_NONE || pendingDrafts > 0) return
        arenaIntermission = false
        arenaWave++
        spawnArenaWave()
    }

    /** v1.8：本层 NPC / 咪噜状态重置（每层生成开头调用；整局字段不在此动）。 */
    private fun resetNpcFloorState() {
        npcKind = -1; npcX = -1; npcY = -1; npcCell = -1
        npcServiceUsed = false; npcCountedThisFloor = false; npcAway = true
        herbalistStockMask = 0   // v4.63：白芷库存是本层量，换层补货
        impCageX = -1; impCageY = -1; impCageCell = -1; impCageOpened = false; impAway = true
        impReX = -1; impReY = -1; impReCell = -1; impReAway = true
        impEventMode = 0; impBlessingRolled = BLESS_NONE
        floorRevealed = false
        // v3.0：事件房本层状态重置（祭坛祝福随层失效也在此收口：每层生成开头清零）
        // v3.6：许愿井剩余次数同为本层量、随层清零；bloodPact 是整局量，不在此动
        eventKind = EVK_NONE; eventX = -1; eventY = -1; eventCell = -1
        cursedWeapon = null; cursedArmor = null   // v4.14：诅咒宝箱预掷每层清零
        eventUsed = false; gamblerBetsLeft = 0; gamblerStage = 0; altarBlessing = false
        wellCoinsLeft = 0
        floorCurse = false   // v3.16：诅咒是本层量——每层生成开头清零（下楼消散的收口在此）
        // v3.18：精英房抉择同为本层量——每层生成开头清零（抉择/血战放大/祈福都只管本层）
        eliteChoices.clear(); eliteBloodAtkCells.clear()
        eliteChoiceCell = -1; eliteChoicePendingCell = -1
        // v4.5：挑战房同为本层量——每层生成开头清零（连战竞技场/兜底层同走此处、天然无挑战房）
        challengeCell = -1; challengeState = CHALLENGE_STATE_IDLE
        manualPinMask = 0   // v4.59：手动图钉是本层量，换层清零（resetNpcFloorState 为每层生成唯一入口）
        challengeWave = 0; challengeTimeLeft = 0f
        // v4.9：黑市同为本层量——每层生成开头清零（连战/兜底同走此处、天然无黑市）
        hasBlackMarket = false; blackX = -1; blackY = -1; blackCell = -1
        blackGoods.clear(); blackAway = true
        // v4.10：激光机关同为本层量——每层生成开头清零（连战/兜底同走此处、天然无激光）
        hasLaser = false; laserX = -1; laserY = -1; laserCell = -1
        laserDir = 1; laserPhase = 0f; laserTickT = 0f
        eventAway = true
    }

    private fun tryGenerateFloor(): Boolean {
        tiles = IntArray(W * H)
        secretFound = false; secretWallX = -1; secretWallY = -1
        secretX0 = -1; secretY0 = -1; secretW = 0; secretH = 0
        rooms.clear(); doors.clear(); monsters.clear(); items.clear()
        chests.clear(); barrels.clear()
        projectiles.clear(); particles.clear(); floaters.clear(); coinFlies.clear()
        fxAnims.clear(); fxPending.clear(); zapFx.clear(); windStreaks.clear()
        pendingProjectiles.clear(); clearEnemyProjectilesPending = false
        hasMerchant = false; merchantX = -1; merchantY = -1; merchantCell = -1
        shopWeapon = null; shopWeaponSold = false; shopPotionLeft = 3; shopReviveSold = false
        shopMod = -1; shopModSold = false   // v1.15：每层生成先清商店改装件货位，RT_SHOP 生成时再刷
        shopArmor = null; shopArmorPrice = 0; shopArmorSold = false   // v2.7：防具货位同口径，RT_SHOP 生成时再刷
        shopElixir = -1; shopElixirSold = false   // v3.15：药剂货位同口径，RT_SHOP 生成时再刷
        lockCell = -1
        resetNpcFloorState()

        // 1) 选房间格：从中心格随机扩张出连通集合
        val count = 5 + min(2, (floor - 1) / 3)
        val chosen = LinkedHashSet<Int>()
        chosen.add(4)
        var guard = 0
        while (chosen.size < count && guard++ < 500) {
            // v2.6：环路偏好——以 LOOP_BIAS_CHANCE 概率优先挑「与已选格 ≥2 边相邻」的新格：
            // 这种格子一加入就在房间图里多出一个环（E−V+1 增大），死胡同与回头路随之变少；
            // 房间总数与关键房配额口径不变，连通性仍由「只从已选格向外扩」保证。
            if (genRnd.nextFloat() < LOOP_BIAS_CHANCE) {
                val loopCands = ArrayList<Int>()
                for (c in 0..8) {
                    if (c in chosen) continue
                    val cx = c % 3; val cy = c / 3
                    var adj = 0
                    if (cx > 0 && (c - 1) in chosen) adj++
                    if (cx < 2 && (c + 1) in chosen) adj++
                    if (cy > 0 && (c - 3) in chosen) adj++
                    if (cy < 2 && (c + 3) in chosen) adj++
                    if (adj >= 2) loopCands.add(c)
                }
                if (loopCands.isNotEmpty()) {
                    chosen.add(loopCands[genRnd.nextInt(loopCands.size)])
                    continue
                }
            }
            val from = chosen.elementAt(genRnd.nextInt(chosen.size))
            val fx0 = from % 3; val fy0 = from / 3
            val dir = genRnd.nextInt(4)
            val nx = fx0 + intArrayOf(1, -1, 0, 0)[dir]
            val ny = fy0 + intArrayOf(0, 0, 1, -1)[dir]
            if (nx in 0..2 && ny in 0..2) chosen.add(ny * 3 + nx)
        }
        if (chosen.size < 5) return false

        // 2) BFS 距离（决定出口房）
        val dist = HashMap<Int, Int>()
        val queue = ArrayList<Int>()
        dist[4] = 0; queue.add(4)
        var qi = 0
        while (qi < queue.size) {
            val cur = queue[qi++]
            val cx = cur % 3; val cy = cur / 3
            for ((dx, dy) in arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))) {
                val nx = cx + dx; val ny = cy + dy
                if (nx in 0..2 && ny in 0..2) {
                    val nc = ny * 3 + nx
                    if (chosen.contains(nc) && !dist.containsKey(nc)) {
                        dist[nc] = dist[cur]!! + 1; queue.add(nc)
                    }
                }
            }
        }
        if (dist.size < chosen.size) return false
        val maxD = dist.values.maxOrNull() ?: 0
        val farCells = chosen.filter { it != 4 && dist[it] == maxD }
        val exitCell = farCells[genRnd.nextInt(farCells.size)]
        val rest = chosen.filter { it != 4 && it != exitCell }.toMutableList()
        rest.shuffle(genRnd)   // v2.2：房间类型洗牌走生成流（把 rnd 当参数传的调用点，无点号易漏）
        var ri = 0
        val treasureCell = if (ri < rest.size) rest[ri++] else -1
        val shopCell = if (ri < rest.size) rest[ri++] else -1
        val eliteCell = if (chosen.size >= 6 && ri < rest.size) rest[ri++] else -1
        // v4.9：黑市掷点——第 4 层起、非 Boss 层 25%（生成流；不合格层不掷、
        // 第 1–3 层与连战零消耗）。命中时预留一间普通战斗房（占 would-be 战斗房
        // 名额、排在 NPC/事件/挑战之前）：普通战斗房本就只是配额剩房，不预留则
        // 25% 会被特殊房配额吃掉大半；宝箱/商店/精英三个核心配额不动。
        var blackCellSel = -1
        if (floor >= BLACK_MARKET_MIN_FLOOR && bossTypeAt(floor) < 0 && ri < rest.size &&
            genRnd.nextFloat() < BLACK_MARKET_CHANCE) {
            blackCellSel = rest[ri++]
        }
        // v4.10：激光机关掷点——第 5 层起、非 Boss 层 20%（生成流；不合格层不掷、
        // 第 1–4 层与连战零消耗）。与黑市同理预留一间普通战斗房（排在黑市之后、
        // NPC/事件/挑战之前，房型仍 RT_COMBAT）：普通战斗房只是配额剩房、经常为
        // 0，不预留则 20% 会被特殊房配额吃掉一半（实测无预留仅 10.5%）。宝箱/
        // 商店/精英/黑市四个既有配额不动，末位配额可能被占一间。
        var laserCellSel = -1
        if (floor >= LASER_MIN_FLOOR && bossTypeAt(floor) < 0 && ri < rest.size &&
            genRnd.nextFloat() < LASER_CHANCE) {
            laserCellSel = rest[ri++]
        }
        // v1.8：NPC 房取第 4 个名额（宝箱→商店→精英之后，占一间原本的战斗房，不挤现有特殊房）。
        // 第 2 层保底罗安、第 3 层保底铁匠；其余层 70% 概率，种类铁匠 55% / 罗安 45%。
        // v3.27：种类映射扩为三位——铁匠 40% / 罗安 30% / 岑望 30%，仍是同一次
        // genRnd.nextFloat 掷点（消耗次数与顺序逐位不变）；且四种指纹摘要均不含
        // npcKind（只含瓦片/房型/怪物/箱/物），故映射扩带对生成指纹零影响（自测旁证）。
        // v4.63：映射再扩为五位——铁匠 40% 不变（服务可达性）/ 罗安 22% / 岑望 16% /
        // 白芷 11% / 陆九章 11%，同一次掷点、指纹零影响；同种子跨版 NPC 身份可变（明示）。
        // v1.11：出现范围由 2..9 换算为 2 until MAX_FLOOR（2..19）——旧口径是「终局层不出 NPC」，
        // 20 层口径下终局层为 20，中途 Boss 层（10）旧版第 5 层本就出 NPC，故不排除。
        // v2.0：无尽模式没有终局层，范围改为 floor >= 2 自然出现（2/3 层保底逻辑不变，21+ 层走 70% 概率分支）。
        var npcCellSel = -1
        var npcKindSel = -1
        if (floor >= 2 && (isEndless() || isExpedition() || isWorld() || floor < MAX_FLOOR) && ri < rest.size) {
            when (floor) {
                2 -> { npcCellSel = rest[ri++]; npcKindSel = NPC_VETERAN }
                3 -> { npcCellSel = rest[ri++]; npcKindSel = NPC_SMITH }
                else -> if (genRnd.nextFloat() < 0.7f) {
                    npcCellSel = rest[ri++]
                    val kindRoll = genRnd.nextFloat()
                    npcKindSel = when {
                        kindRoll < 0.40f -> NPC_SMITH
                        kindRoll < 0.62f -> NPC_VETERAN
                        kindRoll < 0.78f -> NPC_WATCHER
                        kindRoll < 0.89f -> NPC_HERBALIST
                        else -> NPC_STORYTELLER
                    }
                }
            }
        }
        // v3.0：事件房取第 5 个名额（宝箱→商店→精英→NPC 之后，占一间原本的战斗房，
        // 既有特殊房配额一个不动）。第 2 层起、非 Boss 层（bossTypeAt 判定，主线 10/20、
        // 无尽每 10 层），EVENT_CHANCE 概率出一间，种类等权；连战走竞技场生成器、
        // 不经本函数，天然不出。掷点全走生成流——每日挑战同种子同事件房。
        // v3.6：种类池 3→5（nextInt 上限 3→5；nextInt 恒消耗一次底层抽取，
        // 下游生成序列与旧版逐位一致，只有事件种类取值域变宽）。
        // v3.16：种类池 5→6（诅咒祭坛），同口径——nextInt 恒消耗一次底层抽取，
        // 生成条件/配额槽/概率全不变，下游序列不移位（指纹自测旁证）。
        // v3.29：种类池 6→9（残影/熔炉/书记），同口径续扩——nextInt 恒消耗一次
        // 底层抽取，下游生成序列不移位（指纹自测旁证：五链与 v3.28 基线逐值一致）。
        // v4.14：种类池 9→12（裂隙/献祭/诅咒宝箱），同口径——配额槽/概率/抽取次数
        // 全不变，TERRAIN/NOAFFIX 指纹逐值不变（自测旁证）。
        var eventCellSel = -1
        var eventKindSel = EVK_NONE
        if (floor >= 2 && bossTypeAt(floor) < 0 && ri < rest.size &&
            genRnd.nextFloat() < EVENT_CHANCE) {
            eventCellSel = rest[ri++]
            eventKindSel = genRnd.nextInt(12)
        }
        // v4.5：挑战房取第 6 个名额（宝箱→商店→精英→NPC→事件之后，只占一间原本的
        // 战斗房，既有配额一个不动）。第 3 层起、非 Boss 层、CHALLENGE_CHANCE 概率；
        // 掷点走生成流（每日同种子同布局）；连战走竞技场生成器、不经本函数，天然不出；
        // 无尽/远征/每日的正常层同口径可出。注意房间总数 5–7、rest 只有 3–5 格——
        // 名额被前五槽占满时本槽无房可占（与事件房末位配额饥饿同理，实际出现率低于
        // 35% 条件概率，属既有配额结构的必然，回报如实说明）。
        var challengeCellSel = -1
        if (floor >= 3 && bossTypeAt(floor) < 0 && ri < rest.size &&
            genRnd.nextFloat() < CHALLENGE_CHANCE) {
            challengeCellSel = rest[ri++]
        }

        for (cell in chosen) {
            val type = when (cell) {
                4 -> RT_START
                exitCell -> RT_EXIT
                treasureCell -> RT_TREASURE
                shopCell -> RT_SHOP
                eliteCell -> RT_ELITE
                npcCellSel -> RT_NPC
                eventCellSel -> RT_EVENT
                challengeCellSel -> RT_CHALLENGE
                else -> RT_COMBAT
            }
            val room = FloorRoom(cell, type)
            if (type == RT_START) room.visited = true
            // v4.5：挑战房与战斗/精英/出口房同为「未清」起步——锁门与清房结算都靠 cleared 判定
            if (type != RT_COMBAT && type != RT_ELITE && type != RT_EXIT && type != RT_CHALLENGE) room.cleared = true
            rooms.add(room)
        }

        // 3) 挖房间内部
        for (r in rooms) {
            for (yy in r.y0 + 1 until r.y0 + CH - 1) for (xx in r.x0 + 1 until r.x0 + CW - 1) setTile(xx, yy, T_FLOOR)
        }
        // 4) 相邻房间之间开门（共享墙两侧各一格）
        // v2.6：每对相邻房间再以 LOOP_DOOR_CHANCE 在同一面共享墙的偏置行/列开第二道门——
        // 两房之间有了两条不重合的过墙点，瓦片级路线成环，绕柱/拉怪/回撤都不必挤同一门洞。
        // 第二道门与主门同 roomA/roomB，锁门判定（doorLocked 按房间对）天然同口径。
        genLoopDoorTiles.clear()
        for (r in rooms) {
            val right = roomByCell(r.cell + 1)
            if (right != null && r.cx < 2) {
                val dy = r.y0 + CH / 2
                setTile(r.x0 + CW - 1, dy, T_DOOR); setTile(r.x0 + CW, dy, T_DOOR)
                doors.add(Door(r.x0 + CW - 1, dy, r.cell, right.cell))
                doors.add(Door(r.x0 + CW, dy, r.cell, right.cell))
                if (genRnd.nextFloat() < LOOP_DOOR_CHANCE) {
                    val dy2 = if (genRnd.nextBoolean()) r.y0 + 2 else r.y0 + CH - 3
                    if (tile(r.x0 + CW - 1, dy2) == T_WALL && tile(r.x0 + CW, dy2) == T_WALL) {
                        setTile(r.x0 + CW - 1, dy2, T_DOOR); setTile(r.x0 + CW, dy2, T_DOOR)
                        doors.add(Door(r.x0 + CW - 1, dy2, r.cell, right.cell))
                        doors.add(Door(r.x0 + CW, dy2, r.cell, right.cell))
                        genLoopDoorTiles.add(dy2 * W + r.x0 + CW - 1)
                        genLoopDoorTiles.add(dy2 * W + r.x0 + CW)
                    }
                }
            }
            val down = roomByCell(r.cell + 3)
            if (down != null && r.cy < 2) {
                val dx = r.x0 + CW / 2
                setTile(dx, r.y0 + CH - 1, T_DOOR); setTile(dx, r.y0 + CH, T_DOOR)
                doors.add(Door(dx, r.y0 + CH - 1, r.cell, down.cell))
                doors.add(Door(dx, r.y0 + CH, r.cell, down.cell))
                if (genRnd.nextFloat() < LOOP_DOOR_CHANCE) {
                    val dx2 = if (genRnd.nextBoolean()) r.x0 + 2 else r.x0 + CW - 3
                    if (tile(dx2, r.y0 + CH - 1) == T_WALL && tile(dx2, r.y0 + CH) == T_WALL) {
                        setTile(dx2, r.y0 + CH - 1, T_DOOR); setTile(dx2, r.y0 + CH, T_DOOR)
                        doors.add(Door(dx2, r.y0 + CH - 1, r.cell, down.cell))
                        doors.add(Door(dx2, r.y0 + CH, r.cell, down.cell))
                        genLoopDoorTiles.add((r.y0 + CH - 1) * W + dx2)
                        genLoopDoorTiles.add((r.y0 + CH) * W + dx2)
                    }
                }
            }
        }

        // 5) 玩家出生（起始房中心）
        val startRoom = roomByCell(4)!!
        fx = startRoom.centerX + 0.5f; fy = startRoom.centerY + 0.5f

        // 6) 楼梯（出口房中心；v2.0：无尽模式每层都有楼梯）
        val exitRoom = roomByCell(exitCell)!!
        if (hasStairs()) { stairsX = exitRoom.centerX; stairsY = exitRoom.centerY } else { stairsX = -1; stairsY = -1 }

        // 6.5) v1.7.6：房间内部布局模板（石柱障碍落版，BFS 连通校验不过则回退空房）
        for (r in rooms) applyRoomLayout(r)

        // 7) 地形机关（先于怪物/木桶放置，占位后 tile 不再是 T_FLOOR）
        for (r in rooms) {
            when (r.type) {
                RT_COMBAT -> if (genRnd.nextBoolean()) placeHazards(r, T_SPIKES, 2 + genRnd.nextInt(2))
                RT_ELITE -> { placeHazards(r, T_SPIKES, 2); placeHazards(r, T_POISON, 2) }
                RT_CHALLENGE -> placeHazards(r, T_SPIKES, 2)   // v4.5：挑战房地刺（与精英房同档、少毒池）
                RT_EXIT -> if (bossTypeAt(floor) >= 0) placeHazards(r, T_POISON, 3) else placeHazards(r, T_SPIKES, 2)   // v2.0：Boss 层判定统一走 bossTypeAt（主线 10/20、无尽每 10 层）
            }
        }

        // 7.5) v2.4：试炼门——普通层（非第 1 层、非 Boss 层、本层不是试炼层、有楼梯时）
        // 在出口房再开一扇「试炼门」：走它下楼，下一层变试炼层。位置走生成流
        // （每日挑战同种子同布局，试炼门位置天然一致）；放在布局模板与地形机关之后挑，
        // 保证落点是干净的 T_FLOOR（不被石柱/地刺占位）。试炼层不再生试炼门（不连环）。
        if (hasStairs() && floor != 1 && bossTypeAt(floor) < 0 && !trialActive) {
            val spot = randomFreeTileInRoom(exitRoom, genRnd)
            if (spot != null) { trialStairsX = spot % W; trialStairsY = spot / W }
        }

        // 8) 怪物
        for (r in rooms) {
            when (r.type) {
                RT_COMBAT -> {
                    // v4.5：冠军怪小队——第 4 层起 12% 整房替换为 1 冠军 + 3–4 同类型随从
                    //（暗黑冠军包）。掷点走生成流（每日同种子可复现）；冠军类型走
                    // pickEliteType（与精英同池：自爆/召唤/祭司/盗贼/镜像等支援型回避，
                    // 词缀叠加可读），elite=true 故数值/词缀/掉落全走精英口径，只多
                    // champion 标志与光环。宁静变异只减随从（保底 2、冠军本体不减，
                    // 与精英房口径一致）。精英房/Boss 房/挑战房不走本分支、天然不出。
                    if (floor >= 4 && genRnd.nextFloat() < CHAMPION_CHANCE) {
                        val champType = pickEliteType(forChampion = true)
                        spawnMonsterInRoom(r, champType, true)?.champion = true
                        var adds = 3 + genRnd.nextInt(2)
                        if (floorMutation == MUT_CALM) adds = calmReduced(adds, minKeep = 2)
                        repeat(adds) { spawnMonsterInRoom(r, champType, false) }
                    } else {
                    // v2.5：宁静变异按房掷减（每只 30% 被减，期望 −30%），保底 1 只防空房
                    var n = min(6, 3 + genRnd.nextInt(3) + floor / 4)
                    if (floorMutation == MUT_CALM) n = calmReduced(n, minKeep = 1)
                    // 深层（≥4 层）普通房有 12% 概率混一只精英（v1.8.2：困难 ×1.5；
                    // v3.2：噩梦 ×2、封顶按难度分档——噩梦 60% / 其余 45%，见 diffEliteCap）
                    // v2.4：试炼层在难度倍率之后再加固定增量 +0.13，合计仍封顶（同 diffEliteCap 口径）
                    // v3.3：NG 每级再加固定增量 +0.05，封顶改走 effEliteCap（难度封顶 + NG 每级
                    // +0.10、硬顶 75%）；ng=0 时概率与封顶逐值不变
                    // v3.26：喧嚣契约在合计后乘精英率乘区（仍受 effEliteCap 封顶）——只改
                    // 阈值、genRnd 抽取次数不变，无契约时逐值不变、不扰动生成指纹
                    // v4.9：精英横行周再乘每周精英率乘区 ×2（仍受 effEliteCap 封顶、
                    // genRnd 抽取次数不变，非该周恒 1.0 逐值不变）
                    val eliteP = (0.12f * diffEliteMul() +
                        (if (trialActive) TRIAL_ELITE_BONUS else 0f) +
                        NG_ELITE_ADD_PER_LV * effNgLevel()) * contractEliteMul() * weeklyEliteMul() *
                        factorEliteMul()   // v4.67 喧闹 x1.15 只改阈值
                    val eliteFirst = floor >= 4 && genRnd.nextFloat() < eliteP.coerceAtMost(effEliteCap())
                    repeat(n) { i ->
                        if (i == 0 && eliteFirst) spawnMonsterInRoom(r, pickEliteType(), true)
                        else spawnMonsterInRoom(r, pickMonsterType(), false)
                    }
                    }
                }
                RT_ELITE -> {
                    spawnMonsterInRoom(r, pickEliteType(), true)
                    // v2.5：宁静只减精英房的随从（精英本体不减，保底 0 只随从也可——精英在房就不空）
                    val adds = if (floorMutation == MUT_CALM) calmReduced(2, minKeep = 0) else 2
                    repeat(adds) { spawnMonsterInRoom(r, pickMonsterType(), false) }
                }
                RT_EXIT -> {
                    // v2.0：Boss 生成统一走 bossTypeAt——主线与旧判定逐值一致（10 食人魔 / 20 魔王），无尽 30/40/50… 轮换
                    val bossType = bossTypeAt(floor)
                    if (bossType == M_OGRE) spawnMonsterInRoom(r, M_OGRE, false, center = true)
                    if (bossType == M_DEMON) spawnMonsterInRoom(r, M_DEMON, false, center = false)
                    if (bossType == M_ABYSS) spawnMonsterInRoom(r, M_ABYSS, false, center = true)   // v3.24：深渊守望者居中落位（同食人魔口径）
                    var guards = if (bossType >= 0) 2 else min(4, 2 + floor / 5)
                    // v2.5：宁静减守卫——有 Boss 时可减到 0（Boss 本人守房）；无 Boss 时保底 1 只，
                    // 否则出口房无怪可清、cleared 永不置位会把楼梯软锁死
                    if (floorMutation == MUT_CALM) {
                        guards = calmReduced(guards, minKeep = if (bossType >= 0) 0 else 1)
                    }
                    repeat(guards) { spawnMonsterInRoom(r, pickMonsterType(), false) }
                }
            }
        }

        // 9) 宝箱 / 商人 / 木桶 / 零散物品
        for (r in rooms) {
            when (r.type) {
                RT_TREASURE -> {
                    chests.add(Chest(C_WEAPON, r.centerX, r.centerY, r.cell))
                    val spot = randomFreeTileInRoom(r, genRnd)
                    if (spot != null) items.add(Item(I_POTION, spot % W, spot / W, 0, 0))
                }
                RT_SHOP -> {
                    hasMerchant = true; merchantX = r.centerX; merchantY = r.centerY; merchantCell = r.cell
                    shopWeapon = rollWeapon(minRarity = 1, rng = genRnd)
                    shopWeaponPrice = weaponShopPrice(shopWeapon!!.power, shopWeapon!!.rarity)   // v4.60: 定价收口
                    // v1.15：商店 75% 概率刷出一件改装件（定价 MOD_SHOP_PRICE）
                    shopMod = if (genRnd.nextFloat() < 0.75f) rollMod(genRnd) else -1
                    shopModSold = false
                    // v2.7：商店防具货位（每店必刷一件，定价见 armorPrice）
                    shopArmor = rollArmor(rng = genRnd)
                    shopArmorPrice = armorPrice(shopArmor!!)
                    shopArmorSold = false
                    // v3.15：商店药剂货位（每店必刷一种，三种等权、生成时定种类——商店页
                    // 按名展示，玩家买前就知道是哪种；掷点走 genRnd 与其余货位同口径）
                    shopElixir = genRnd.nextInt(ELIX_NAMES.size)
                    shopElixirSold = false
                }
            }
            val barrelCount = when (r.type) {
                RT_COMBAT, RT_ELITE, RT_EXIT, RT_CHALLENGE -> 1 + genRnd.nextInt(3)
                RT_TREASURE -> 2
                else -> 1
            }
            repeat(barrelCount) {
                val spot = randomFreeTileInRoom(r, genRnd) ?: return@repeat
                if (barrels.none { it.x == spot % W && it.y == spot / W }) barrels.add(Barrel(spot % W, spot / W))
            }
        }
        // 每层 45% 概率在某个战斗房放一件防具（v2.7：改为四槽防具，槽位/品质/词条走 rollArmor）
        if (genRnd.nextFloat() < 0.45f) {
            val combatRooms = rooms.filter { it.type == RT_COMBAT || it.type == RT_ELITE }
            if (combatRooms.isNotEmpty()) {
                val r = combatRooms[genRnd.nextInt(combatRooms.size)]
                val spot = randomFreeTileInRoom(r, genRnd)
                if (spot != null) {
                    dropGroundItem(armorItem(spot % W, spot / W, rollArmor(rng = genRnd)))   // v3.10：走掉落收口
                }
            }
        }

        // v1.8：NPC 房实体（房中心，与商人同位法）
        if (npcCellSel >= 0) {
            val nr = roomByCell(npcCellSel)!!
            npcKind = npcKindSel; npcX = nr.centerX; npcY = nr.centerY; npcCell = npcCellSel
        }

        // v3.0：事件房实体（房中心一件物件，与 NPC 同位法；事件房无怪——
        // 房间类型不在第 8 步的怪物生成 when 里，cleared 已在建房时按非战斗房置真）
        if (eventCellSel >= 0) {
            val er = roomByCell(eventCellSel)!!
            eventKind = eventKindSel; eventX = er.centerX; eventY = er.centerY; eventCell = eventCellSel
            eventUsed = false
            gamblerBetsLeft = if (eventKindSel == EVK_GAMBLER) GAMBLE_BETS else 0
            wellCoinsLeft = if (eventKindSel == EVK_WELL) WELL_COINS else 0   // v3.6：许愿井初始可投次数
        }

        // v4.5：挑战房实体落定——生成期无怪（第 8 步怪物生成 when 不含 RT_CHALLENGE），
        // 怪在玩家首次踏入时由 startChallenge 按波刷出；状态机字段在此归位未触发。
        if (challengeCellSel >= 0) {
            challengeCell = challengeCellSel
            challengeState = CHALLENGE_STATE_IDLE
            challengeWave = 0; challengeTimeLeft = 0f
        }

        // v1.8：咪噜——不占房配额。未救出时 35% 在战斗/宝箱房角落放笼子（预掷祝福）；
        // 已救出且再遇未满 2 次时，宝箱房 20% 概率再遇。
        if (!impRescued && genRnd.nextFloat() < 0.35f) {
            val cand = rooms.filter { it.type == RT_COMBAT || it.type == RT_TREASURE }
            if (cand.isNotEmpty()) {
                val r = cand[genRnd.nextInt(cand.size)]
                var bestSpot: Int? = null; var bestCorner = Int.MAX_VALUE
                repeat(6) {
                    val s = randomFreeTileInRoom(r, genRnd) ?: return@repeat
                    val lx = s % W - r.x0; val ly = s / W - r.y0
                    val corner = min(lx, CW - 1 - lx) + min(ly, CH - 1 - ly)
                    if (corner < bestCorner) { bestCorner = corner; bestSpot = s }
                }
                val s = bestSpot
                if (s != null) {
                    impCageX = s % W; impCageY = s / W; impCageCell = r.cell
                    impCageOpened = false
                    impBlessingRolled = 1 + genRnd.nextInt(3)
                }
            }
        } else if (impRescued && impReMeetsUsed < 2) {
            val tr = rooms.firstOrNull { it.type == RT_TREASURE }
            if (tr != null && genRnd.nextFloat() < 0.2f) {
                val s = randomFreeTileInRoom(tr, genRnd)
                if (s != null) { impReX = s % W; impReY = s / W; impReCell = tr.cell }
            }
        }

        // v4.9：黑市落位——全部房间内容（怪/桶/物/咪噜）落定后，在预留的普通
        // 战斗房挑干净空地并定下三件货（全走 genRnd，每日/每周同种子同出现同货）
        if (blackCellSel >= 0) placeBlackMarket(blackCellSel)

        // v2.6：密室——全部房间内容落定后才挖（只动未选格的实心墙区与主房外墙一格，
        // 不碰任何已放置内容）；失败即无密室，不影响本层成立
        placeSecretRoom()

        // v4.10：激光落位——预留房（laserCellSel，配额段掷定）在全部内容与密室
        // 落定后放发射器：房中央干净地板（避柱/机关螺旋找空地），方向/初相走
        // genRnd（每日/每周同种子同机关）。无干净空地则本层无激光（极罕见）。
        if (laserCellSel >= 0) {
            val lr = roomByCell(laserCellSel)
            if (lr != null && lr.type == RT_COMBAT) {
                // 落点 = 房中央干净地板；中央被柱/机关占时按螺旋序找最近空地（纯查表不掷 RNG）
                var spot = -1
                outer@ for (rad in 0..3) {
                    for (dy in -rad..rad) for (dx in -rad..rad) {
                        if (max(abs(dx), abs(dy)) != rad) continue
                        val xx = lr.centerX + dx; val yy = lr.centerY + dy
                        if (xx !in lr.x0 + 1 until lr.x0 + CW - 1 || yy !in lr.y0 + 1 until lr.y0 + CH - 1) continue
                        if (tile(xx, yy) != T_FLOOR) continue
                        spot = yy * W + xx; break@outer
                    }
                }
                if (spot >= 0) {
                    hasLaser = true
                    laserX = spot % W; laserY = spot / W; laserCell = lr.cell
                    laserDir = if (genRnd.nextBoolean()) 1 else -1
                    laserPhase = genRnd.nextFloat() * 6.2832f
                    laserTickT = 0f
                }
            }
        }

        // v4.68：主题地貌格——全部内容落定后尾部落位，独立子流零 genRnd 消耗
        placeThemeTerrain()

        // 切层后短暂无敌 + 清除残留战斗状态
        invulnT = max(invulnT, 0.6f)
        rollT = 0f; rollCdT = 0f; fireCd = 0f; swingCd = 0f
        joyX = 0f; joyY = 0f; attackHeld = false; rollBufferT = 0f; skillBufferT = 0f; swapBufferT = 0f; counterT = 0f   // v4.78 缓冲/反击窗换层清零
        pendingEvent = EV_NONE; eventWeapons = null; eventItem = null
        return true
    }

    /**
     * v4.9：黑市落位与刷货（生成期，genRnd）。落点 = 预留战斗房内干净地板
     * （避中心/门边/怪/桶/箱/地面物/咪噜笼）；无干净空地则本层无黑市（极罕见）。
     * 货品：四类（传说武器/史诗防具/改装件×2/大药水）洗牌取三类不重复，
     * 保底品质走 rollWeapon/rollArmor 的 minRarity，定价 = 商店同类原价 ×1.8。
     */
    private fun placeBlackMarket(cell: Int) {
        val room = roomByCell(cell) ?: return
        if (room.type != RT_COMBAT) return
        val candidates = ArrayList<Int>()
        for (yy in room.y0 + 1 until room.y0 + CH - 1) for (xx in room.x0 + 1 until room.x0 + CW - 1) {
            if (tile(xx, yy) != T_FLOOR) continue
            if (xx == room.centerX && yy == room.centerY) continue
            if (isDoorAdjacent(xx, yy)) continue
            if (monsters.any { it.fx.toInt() == xx && it.fy.toInt() == yy }) continue
            if (barrels.any { it.x == xx && it.y == yy }) continue
            if (chests.any { it.x == xx && it.y == yy }) continue
            if (items.any { it.x == xx && it.y == yy }) continue
            if (xx == impCageX && yy == impCageY) continue
            candidates.add(yy * W + xx)
        }
        if (candidates.isEmpty()) return
        val spot = candidates[genRnd.nextInt(candidates.size)]
        hasBlackMarket = true
        blackX = spot % W; blackY = spot / W; blackCell = cell; blackAway = true
        blackGoods.clear()
        val kinds = arrayListOf(BM_WEAPON, BM_ARMOR, BM_MODS, BM_ELIXIR)
        kinds.shuffle(genRnd)
        for (kind in kinds.take(3)) {
            blackGoods.add(when (kind) {
                BM_WEAPON -> {
                    val w = rollWeapon(minRarity = 4, rng = genRnd)
                    BlackGood(kind, blackPriceOf(weaponShopPrice(w.power, w.rarity)), weapon = w)   // v4.60: 同商店式再×1.8
                }
                BM_ARMOR -> {
                    val ap = rollArmor(minRarity = 3, rng = genRnd)
                    BlackGood(kind, blackPriceOf(armorPrice(ap)), armor = ap)
                }
                BM_MODS -> BlackGood(kind, blackPriceOf(MOD_SHOP_PRICE * 2),
                    mod1 = rollMod(genRnd), mod2 = rollMod(genRnd))
                else -> BlackGood(kind, blackPriceOf(SHOP_ELIXIR_PRICE))
            })
        }
    }

    /**
     * v4.68：主题地貌格落位。独立子流 SplitMix(mix(runSeed xor floor 盐))——
     * 零 genRnd 消耗，后续层生成逐值不变；每日/每周同种子同地貌。
     * 仅战斗/精英/挑战房，每房 2~3 格、整层上限 9；只占干净地板
     * （避中心/门边/怪/桶/箱/地面物/激光/咪噜笼），地貌格可通行不堵路。
     */
    private fun placeThemeTerrain() {
        terrainHintShown = false
        val rng = SplitMixRandom(SplitMixRandom.mix(runSeed xor (floor.toLong() * 0x2545F4914F6CDD1DL) xor 0x7E44A1L))
        var placed = 0
        for (r in rooms.shuffled(rng)) {   // v4.68 清单轮：洗房序防上限把地貌堆在前几房
            if (placed >= TERRAIN_PER_FLOOR_CAP) break
            if (r.type != RT_COMBAT && r.type != RT_ELITE && r.type != RT_CHALLENGE) continue
            val want = min(TERRAIN_PER_FLOOR_CAP - placed,
                TERRAIN_PER_ROOM_MIN + rng.nextInt(TERRAIN_PER_ROOM_MAX - TERRAIN_PER_ROOM_MIN + 1))
            val cands = ArrayList<Int>()
            for (yy in r.y0 + 1 until r.y0 + CH - 1) for (xx in r.x0 + 1 until r.x0 + CW - 1) {
                if (tile(xx, yy) != T_FLOOR) continue
                if (xx == r.centerX && yy == r.centerY) continue
                if (isDoorAdjacent(xx, yy)) continue
                if (monsters.any { it.fx.toInt() == xx && it.fy.toInt() == yy }) continue
                if (barrels.any { it.x == xx && it.y == yy }) continue
                if (chests.any { it.x == xx && it.y == yy }) continue
                if (items.any { it.x == xx && it.y == yy }) continue
                if (hasLaser && laserX == xx && laserY == yy) continue
                if (xx == impCageX && yy == impCageY) continue
                cands.add(yy * W + xx)
            }
            cands.shuffle(rng)
            for (spot in cands.take(want)) { setTile(spot % W, spot / W, T_TERRAIN); placed++ }
        }
    }

    private fun placeHazards(r: FloorRoom, kind: Int, n: Int) {
        var placed = 0; var tries = 0
        while (placed < n && tries++ < 40) {
            val x = r.x0 + 1 + genRnd.nextInt(CW - 2)
            val y = r.y0 + 1 + genRnd.nextInt(CH - 2)
            if (tile(x, y) != T_FLOOR) continue
            if (x == r.centerX && y == r.centerY) continue
            if (isDoorAdjacent(x, y)) continue
            setTile(x, y, kind); placed++
        }
    }

    private fun isDoorAdjacent(x: Int, y: Int): Boolean {
        for (dy in -1..1) for (dx in -1..1) if (tile(x + dx, y + dy) == T_DOOR) return true
        return false
    }

    // ================= v1.7.6：房间内部布局模板 =================
    // 局部坐标：房间内部 9×7（lx 0..8, ly 0..6），原点=内部左上角。
    // 门道相邻格为 (0,3)/(8,3)/(4,0)/(4,6)，所有模板都避开这四格；
    // 中心 (4,3) 是楼梯/宝箱/商人/Boss 点，占中心的模板只进战斗/精英池。
    // 落版后用 roomInteriorConnected 做全连通校验，不过就整房回退空房，双保险。
    private val LAYOUT_FOUR_PILLARS = arrayOf(
        intArrayOf(2, 1), intArrayOf(6, 1), intArrayOf(2, 5), intArrayOf(6, 5))
    private val LAYOUT_CENTER_CROSS = arrayOf(
        intArrayOf(4, 3), intArrayOf(4, 2), intArrayOf(4, 4), intArrayOf(3, 3), intArrayOf(5, 3))
    private val LAYOUT_DIAMOND = arrayOf(
        intArrayOf(4, 1), intArrayOf(4, 5), intArrayOf(2, 3), intArrayOf(6, 3))
    private val LAYOUT_CORNERS = arrayOf(
        intArrayOf(0, 0), intArrayOf(1, 0), intArrayOf(0, 1),
        intArrayOf(8, 0), intArrayOf(7, 0), intArrayOf(8, 1),
        intArrayOf(0, 6), intArrayOf(0, 5), intArrayOf(1, 6),
        intArrayOf(8, 6), intArrayOf(8, 5), intArrayOf(7, 6))
    private val LAYOUT_RING = arrayOf(
        intArrayOf(3, 2), intArrayOf(5, 2), intArrayOf(3, 4), intArrayOf(5, 4))
    private val LAYOUT_SPLIT_V = arrayOf(
        intArrayOf(4, 1), intArrayOf(4, 2), intArrayOf(4, 4), intArrayOf(4, 5))
    private val LAYOUT_SPLIT_H = arrayOf(
        intArrayOf(1, 3), intArrayOf(2, 3), intArrayOf(6, 3), intArrayOf(7, 3))
    private val LAYOUT_DOUBLE = arrayOf(intArrayOf(3, 3), intArrayOf(5, 3))
    // v2.6 新增 4 个模板（8 → 12）：同样避开门道相邻格 (0,3)/(8,3)/(4,0)/(4,6)；
    // PILLAR_GRID / TWIN_PONDS 不占中心，进全部池；U_CORRIDOR 围住中心、DIAGONAL 占中心，只进战斗/精英池。
    // 构图都留多向缺口，与 chaseMove 绕障兼容（无单入口死袋，roomInteriorConnected 落版校验兜底）。
    private val LAYOUT_PILLAR_GRID = arrayOf(
        intArrayOf(1, 2), intArrayOf(3, 2), intArrayOf(5, 2), intArrayOf(7, 2),
        intArrayOf(1, 4), intArrayOf(3, 4), intArrayOf(5, 4), intArrayOf(7, 4))
    private val LAYOUT_U_CORRIDOR = arrayOf(
        intArrayOf(2, 2), intArrayOf(2, 3), intArrayOf(2, 4),
        intArrayOf(3, 4), intArrayOf(4, 4), intArrayOf(5, 4),
        intArrayOf(6, 4), intArrayOf(6, 3), intArrayOf(6, 2))
    private val LAYOUT_TWIN_PONDS = arrayOf(
        intArrayOf(1, 2), intArrayOf(2, 2), intArrayOf(1, 3), intArrayOf(2, 3),
        intArrayOf(6, 2), intArrayOf(7, 2), intArrayOf(6, 3), intArrayOf(7, 3))
    private val LAYOUT_DIAGONAL = arrayOf(
        intArrayOf(2, 1), intArrayOf(3, 2), intArrayOf(4, 3), intArrayOf(5, 4), intArrayOf(6, 5))

    private fun applyRoomLayout(r: FloorRoom) {
        val pool: List<Array<IntArray>> = when (r.type) {
            RT_COMBAT -> listOf(LAYOUT_FOUR_PILLARS, LAYOUT_CENTER_CROSS, LAYOUT_DIAMOND,
                LAYOUT_CORNERS, LAYOUT_RING, LAYOUT_SPLIT_V, LAYOUT_SPLIT_H, LAYOUT_DOUBLE,
                LAYOUT_PILLAR_GRID, LAYOUT_U_CORRIDOR, LAYOUT_TWIN_PONDS, LAYOUT_DIAGONAL)
            RT_ELITE -> listOf(LAYOUT_FOUR_PILLARS, LAYOUT_CENTER_CROSS, LAYOUT_DIAMOND,
                LAYOUT_RING, LAYOUT_SPLIT_V, LAYOUT_SPLIT_H,
                LAYOUT_PILLAR_GRID, LAYOUT_U_CORRIDOR, LAYOUT_TWIN_PONDS, LAYOUT_DIAGONAL)
            // v4.5：挑战房中心是挑战旗——只用不占中心的模板（同出口房池）
            RT_CHALLENGE -> listOf(LAYOUT_FOUR_PILLARS, LAYOUT_DIAMOND, LAYOUT_CORNERS,
                LAYOUT_RING, LAYOUT_SPLIT_V, LAYOUT_SPLIT_H, LAYOUT_DOUBLE,
                LAYOUT_PILLAR_GRID, LAYOUT_TWIN_PONDS)
            RT_EXIT -> {
                // 出口房中心是楼梯/Boss 点（中途/终局 Boss 层）：只用不占中心的模板，且 30% 保持空房
                if (genRnd.nextFloat() < 0.3f) return
                listOf(LAYOUT_FOUR_PILLARS, LAYOUT_DIAMOND, LAYOUT_CORNERS,
                    LAYOUT_RING, LAYOUT_SPLIT_V, LAYOUT_SPLIT_H, LAYOUT_DOUBLE,
                    LAYOUT_PILLAR_GRID, LAYOUT_TWIN_PONDS)
            }
            RT_TREASURE, RT_SHOP -> {
                // 中心是宝箱/商人：只用角落模板
                if (genRnd.nextFloat() < 0.4f) return
                listOf(LAYOUT_CORNERS)
            }
            else -> return // 起始房保持空，玩家出生点不添堵
        }
        // 战斗房留 15% 纯空房作节奏变化
        if (r.type == RT_COMBAT && genRnd.nextFloat() < 0.15f) return
        val cells = pool[genRnd.nextInt(pool.size)]
        val flipX = genRnd.nextBoolean(); val flipY = genRnd.nextBoolean()
        val placed = ArrayList<Int>()
        for (c in cells) {
            val lx = if (flipX) (CW - 3) - c[0] else c[0]
            val ly = if (flipY) (CH - 3) - c[1] else c[1]
            val gx = r.x0 + 1 + lx; val gy = r.y0 + 1 + ly
            if (gx == stairsX && gy == stairsY) continue
            if (tile(gx, gy) != T_FLOOR) continue
            setTile(gx, gy, T_PILLAR)
            placed.add(gy * W + gx)
        }
        if (placed.isNotEmpty() && !roomInteriorConnected(r)) {
            for (pos in placed) setTile(pos % W, pos / W, T_FLOOR)
        }
    }

    /** 房间内部所有非障碍格必须连通成一片（等价于每个门到各区域可达）；否则模板作废。 */
    private fun roomInteriorConnected(r: FloorRoom): Boolean {
        var free = 0; var start = -1
        for (yy in r.y0 + 1 until r.y0 + CH - 1) for (xx in r.x0 + 1 until r.x0 + CW - 1) {
            val t = tile(xx, yy)
            if (t != T_WALL && t != T_PILLAR) { free++; if (start < 0) start = yy * W + xx }
        }
        if (start < 0) return true
        val seen = HashSet<Int>()
        val stack = ArrayList<Int>()
        stack.add(start); seen.add(start)
        while (stack.isNotEmpty()) {
            val cur = stack.removeAt(stack.size - 1)
            val cx = cur % W; val cy = cur / W
            for ((dx, dy) in arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))) {
                val nx = cx + dx; val ny = cy + dy
                if (nx <= r.x0 || nx >= r.x0 + CW - 1 || ny <= r.y0 || ny >= r.y0 + CH - 1) continue
                val t = tile(nx, ny)
                if (t == T_WALL || t == T_PILLAR) continue
                val np = ny * W + nx
                if (seen.add(np)) stack.add(np)
            }
        }
        return seen.size == free
    }

    // ================= v2.6：密室（隐藏房） =================
    // 选一间普通房，朝其相邻的「未选格」方向，在墙体里凿出一间 3×3～4×4 的小房：
    // 主房外墙上的一格改成伪装墙（T_FAKE_WALL），墙后即密室。密室不在关键路径上——
    // 只往未选格的实心墙区里挖，不动任何已选房间的内部瓦片，主线连通由构造保证
    // （生成后 JVM 测试另有 BFS 复检）。放不下就跳过本层，不许挤坏主图。
    // 宿主范围：除起始房（出生点保持干净）与出口房（楼梯/Boss/试炼门已密集）外的任意房——
    // 只动其外墙一格、不碰房内功能；实测战斗房太稀缺（5~6 层平均 0.3 间、2 层为 0，
    // 名额被宝箱/商店/精英/NPC 占满），只许战斗房时实际生成率仅约 22%，达不到约 60% 的设计口径。
    private fun placeSecretRoom() {
        secretHintShown = false   // v4.68：空响提示每层重置
        if (floor <= 1 || bossTypeAt(floor) >= 0) return
        if (genRnd.nextFloat() >= SECRET_CHANCE) return
        val dirs = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
        val cands = ArrayList<Pair<FloorRoom, Int>>()
        for (r in rooms) {
            if (r.type == RT_START || r.type == RT_EXIT) continue
            for (d in dirs.indices) {
                val nx = r.cx + dirs[d][0]; val ny = r.cy + dirs[d][1]
                if (nx in 0..2 && ny in 0..2 && roomByCell(ny * 3 + nx) == null) cands.add(r to d)
            }
        }
        if (cands.isEmpty()) return
        cands.shuffle(genRnd)   // 生成流洗牌（与房间类型洗牌同口径，每日同种子同结果）
        for ((r, d) in cands) if (tryCarveSecret(r, dirs[d][0], dirs[d][1])) return
    }

    /** 在 host 房朝 (dx,dy) 方向的未选格里凿密室；成功返回 true 并落定 secret* 字段。 */
    private fun tryCarveSecret(host: FloorRoom, dx: Int, dy: Int): Boolean {
        val ncx0 = (host.cx + dx) * CW; val ncy0 = (host.cy + dy) * CH
        val depth = 3 + genRnd.nextInt(2)   // 自墙向未选格纵深（含入口列/行）
        val span = 3 + genRnd.nextInt(2)    // 沿墙方向宽度
        val wx: Int; val wy: Int; val rx0: Int; val ry0: Int
        if (dx != 0) {
            wx = if (dx > 0) host.x0 + CW - 1 else host.x0
            // 伪装墙候选行：墙格本身是素墙、且主房内侧一格是干净地板（不压柱/机关）
            val rows = (host.y0 + 2..host.y0 + CH - 3).filter {
                tile(wx, it) == T_WALL && tile(wx - dx, it) == T_FLOOR
            }
            if (rows.isEmpty()) return false
            wy = rows[genRnd.nextInt(rows.size)]
            // 密室沿墙方向的起点：含 wy、且在未选格内上下各留 ≥1 格墙
            val lo = max(ncy0 + 1, wy - span + 1); val hi = min(wy, ncy0 + CH - 1 - span)
            if (lo > hi) return false
            ry0 = lo + genRnd.nextInt(hi - lo + 1)
            val ex = wx + dx
            rx0 = if (dx > 0) ex else ex - depth + 1
            if (dx > 0 && rx0 + depth - 1 > ncx0 + CW - 2) return false
            if (dx < 0 && rx0 < ncx0 + 1) return false
        } else {
            wy = if (dy > 0) host.y0 + CH - 1 else host.y0
            val cols = (host.x0 + 2..host.x0 + CW - 3).filter {
                tile(it, wy) == T_WALL && tile(it, wy - dy) == T_FLOOR
            }
            if (cols.isEmpty()) return false
            wx = cols[genRnd.nextInt(cols.size)]
            val lo = max(ncx0 + 1, wx - span + 1); val hi = min(wx, ncx0 + CW - 1 - span)
            if (lo > hi) return false
            rx0 = lo + genRnd.nextInt(hi - lo + 1)
            val ey = wy + dy
            ry0 = if (dy > 0) ey else ey - depth + 1
            if (dy > 0 && ry0 + depth - 1 > ncy0 + CH - 2) return false
            if (dy < 0 && ry0 < ncy0 + 1) return false
        }
        val rw = if (dx != 0) depth else span
        val rh = if (dx != 0) span else depth
        // 挖前复检：矩形全域必须是实心墙（不许挖穿进别的房间或已有空间）
        for (yy in ry0 until ry0 + rh) for (xx in rx0 until rx0 + rw) {
            if (tile(xx, yy) != T_WALL) return false
        }
        for (yy in ry0 until ry0 + rh) for (xx in rx0 until rx0 + rw) setTile(xx, yy, T_FLOOR)
        setTile(wx, wy, T_FAKE_WALL)
        secretWallX = wx; secretWallY = wy
        secretX0 = rx0; secretY0 = ry0; secretW = rw; secretH = rh
        secretFound = false
        // 内容：中心武器箱（品质下限稀有，走现有开箱三选一路径）+ 2~3 堆金币；密室无怪
        val cxp = rx0 + rw / 2; val cyp = ry0 + rh / 2
        chests.add(Chest(C_WEAPON, cxp, cyp, host.cell, minRarity = SECRET_MIN_RARITY))
        var piles = 2 + genRnd.nextInt(2); var guard = 0
        while (piles > 0 && guard++ < 20) {
            val gx = rx0 + genRnd.nextInt(rw); val gy = ry0 + genRnd.nextInt(rh)
            if (gx == cxp && gy == cyp) continue
            if (items.any { it.x == gx && it.y == gy }) continue
            items.add(Item(I_GOLD, gx, gy, 10 + floor * 2 + genRnd.nextInt(0, 10), 0))
            piles--
        }
        // v4.68：密室变体追加内容（独立子流选空位/掷防具，零 genRnd 消耗；
        // 空位不足自动缩减不叠格；材料变体在发现时直接入账，见 breakSecretWall）
        val vrng = SplitMixRandom(SplitMixRandom.mix(runSeed xor (floor.toLong() * 0x9E3779B97F4A7C15uL.toLong()) xor 0x5EC7E7L))
        val free = ArrayList<Int>()
        for (yy in ry0 until ry0 + rh) for (xx in rx0 until rx0 + rw) {
            if (xx == cxp && yy == cyp) continue
            if (items.any { it.x == xx && it.y == yy }) continue
            free.add(yy * W + xx)
        }
        free.shuffle(vrng)
        when (secretVariant()) {
            1 -> {   // 药剂密室：药水 + 药剂（种类子流掷定）
                if (free.isNotEmpty()) { val sp = free.removeAt(0); items.add(Item(I_POTION, sp % W, sp / W, 0, 0)) }
                if (free.isNotEmpty()) { val sp = free.removeAt(0)
                    items.add(Item(I_ELIXIR, sp % W, sp / W, vrng.nextInt(ELIX_NAMES.size), 0)) }
            }
            3 -> {   // 防具密室：地面防具（6 层起稀有下限，清单轮防装备通胀）
                if (free.isNotEmpty()) { val sp = free.removeAt(0)
                    val piece = rollArmor(minRarity = if (floor >= 6) SECRET_MIN_RARITY else 1, rng = vrng)
                    val it = armorItem(sp % W, sp / W, piece); it.lifeT = dropLifeFor(it); items.add(it) }
            }
            else -> Unit   // 0 宝藏（现行不变）/ 2 材料（发现时入账）
        }
        return true
    }

    /** 攻击命中伪装墙：碎开变通道 + 发现浮字。调用方：投射物撞墙 / 近战挥砍 / 爆炸波及。 */
    fun breakSecretWall(x: Int, y: Int) {
        if (tile(x, y) != T_FAKE_WALL) return
        setTile(x, y, T_FLOOR)
        secretFound = true
        sfx("hit")
        spawnParticle(x + 0.5f, y + 0.5f, 0xFF9A94A8.toInt(), 12, 2.6f)
        val variant = secretVariant()
        floaters.add(FloatText(x + 0.5f, y + 0.2f, 1.2f, "发现${SECRET_VARIANT_NAMES[variant]}！", 0xFFF5C542.toInt(), true))
        say("墙后别有洞天——发现${SECRET_VARIANT_NAMES[variant]}！")
        if (variant == 2) {   // v4.68 材料密室：发现即入账（无地面材料物口径）
            gainOre(2, "材料密室"); gainHerb(1, "材料密室"); gainLeather(1, "材料密室")
        }
    }

    /** 伪装墙是否在近战弧内（与 breakBarrelsInArc 同口径：距离+角度）。 */
    private fun fakeWallInArc(range: Float, arc: Float): Boolean {
        if (secretWallX < 0 || secretFound) return false
        val bx = secretWallX + 0.5f; val by = secretWallY + 0.5f
        return hypot(bx - fx, by - fy) <= range + 0.4f &&
            angleDiff(atan2(by - fy, bx - fx), faceAngle) <= arc
    }

    /** 近战挥砍顺带砸伪装墙。 */
    private fun breakFakeWallsInArc(range: Float, arc: Float) {
        if (fakeWallInArc(range, arc)) breakSecretWall(secretWallX, secretWallY)
    }

    /**
     * 房间内随机一个空地板格（避开中心、门边、已有实体），返回 y*W+x 或 null。
     * v2.2：随机源由调用方显式传入——楼层生成传 genRnd（布局可复现），
     * 召唤师召唤等战斗期调用走默认战斗流，两条流互不污染。
     */
    private fun randomFreeTileInRoom(r: FloorRoom, rng: Random = rnd): Int? {
        val candidates = ArrayList<Int>()
        for (yy in r.y0 + 1 until r.y0 + CH - 1) for (xx in r.x0 + 1 until r.x0 + CW - 1) {
            if (tile(xx, yy) != T_FLOOR) continue
            if (xx == r.centerX && yy == r.centerY) continue
            if (isDoorAdjacent(xx, yy)) continue
            if (monsters.any { it.fx.toInt() == xx && it.fy.toInt() == yy }) continue
            if (barrels.any { it.x == xx && it.y == yy }) continue
            if (chests.any { it.x == xx && it.y == yy }) continue
            if (items.any { it.x == xx && it.y == yy }) continue
            candidates.add(yy * W + xx)
        }
        if (candidates.isEmpty()) return null
        return candidates[rng.nextInt(candidates.size)]
    }

    /**
     * v2.5：宁静变异的按房掷减——count 只怪逐只以 MUT_CALM_DROP_CHANCE 掷「被减掉」，
     * 结果不低于 minKeep（保底由调用方按房型定：战斗房/无 Boss 出口房 ≥1，防空房软锁）。
     * 掷点全走生成流，同种子同结果。
     */
    private fun calmReduced(count: Int, minKeep: Int): Int {
        var drops = 0
        repeat(count) { if (genRnd.nextFloat() < MUT_CALM_DROP_CHANCE) drops++ }
        return max(minKeep, count - drops)
    }

    private fun spawnMonsterInRoom(r: FloorRoom, type: Int, elite: Boolean, center: Boolean = false): Monster? {
        val spot: Int = if (center) r.centerY * W + r.centerX else (randomFreeTileInRoom(r, genRnd) ?: return null)
        val m = makeMonster(type, spot % W + 0.5f, spot / W + 0.5f, elite, genRnd)
        m.roomCell = r.cell
        monsters.add(m)
        return m
    }

    private fun pickMonsterType(rng: Random = genRnd): Int {
        val r = rng.nextInt(100)
        return when (effFloor()) {   // v2.9：改读等效层（连战精英随从按轮次强度选种；非连战逐值不变）
            1 -> if (r < 70) M_SLIME else M_GOBLIN
            2 -> when { r < 45 -> M_SLIME; r < 85 -> M_GOBLIN; else -> M_BOMBER }
            // v2.4：冲锋兽自第 4 层起（第 3 层原 15% 名额改自爆怪）；治疗祭司自第 7 层起中等权重（7–9 层 8% / 10+ 层 7%）
            3 -> when { r < 25 -> M_SLIME; r < 60 -> M_GOBLIN; r < 85 -> M_SKELETON; else -> M_BOMBER }
            4 -> when { r < 15 -> M_SLIME; r < 45 -> M_GOBLIN; r < 70 -> M_SKELETON; r < 82 -> M_CHARGER; r < 92 -> M_SHIELD; else -> M_SUMMONER }
            // v3.21：盗贼自第 5 层起（5–6 层 4% / 10+ 层 6%）；镜像自第 8 层起（8–9 层 5% / 10+ 层 6%）——
            // 镜像要等玩家武器成型才有模仿意义，盗贼要等玩家攒下金币才有得偷；两者权重都压在尾部小档
            5 -> when { r < 22 -> M_GOBLIN; r < 50 -> M_SKELETON; r < 70 -> M_ORC; r < 80 -> M_CHARGER; r < 88 -> M_SHIELD; r < 93 -> M_SUMMONER; r < 97 -> M_THIEF; else -> M_BOMBER }
            6 -> when { r < 26 -> M_SKELETON; r < 54 -> M_ORC; r < 67 -> M_GOBLIN; r < 77 -> M_CHARGER; r < 85 -> M_SHIELD; r < 88 -> M_SUMMONER; r < 92 -> M_THIEF; else -> M_SNIPER }   // v4.10：狙击怪 6 层起 8%
            7 -> when { r < 20 -> M_SKELETON; r < 50 -> M_ORC; r < 59 -> M_GOBLIN; r < 69 -> M_CHARGER; r < 78 -> M_SHIELD; r < 83 -> M_SUMMONER; r < 91 -> M_PRIEST; else -> M_SNIPER }   // v4.10：狙击怪 9%
            in 8..9 -> when { r < 17 -> M_SKELETON; r < 45 -> M_ORC; r < 54 -> M_GOBLIN; r < 64 -> M_CHARGER; r < 72 -> M_SHIELD; r < 76 -> M_SUMMONER; r < 81 -> M_MIRROR; r < 87 -> M_PRIEST; r < 95 -> M_SNIPER; else -> M_STALKER }   // v4.10：狙击 8% / 潜行 8 层起 5%
            else -> when { r < 29 -> M_ORC; r < 49 -> M_SKELETON; r < 58 -> M_SHIELD; r < 65 -> M_CHARGER; r < 70 -> M_THIEF; r < 74 -> M_SUMMONER; r < 80 -> M_MIRROR; r < 86 -> M_PRIEST; r < 94 -> M_SNIPER; else -> M_STALKER }   // v4.10：狙击 8% / 潜行 6%
        }
    }

    private fun pickEliteType(rng: Random = genRnd, forChampion: Boolean = false): Int {
        val t = pickMonsterType(rng)
        // 精英不选自爆/召唤（行为与词缀叠加会不可读），回退到近战型；
        // v2.4：治疗祭司同召唤师口径（支援型不带词缀——词缀系统本身经 makeMonster 通用路径与祭司行为无冲突，仅生成侧回避，防分裂祭司互奶拖局）
        // v3.21：盗贼/镜像同口径回避——精英盗贼逃速（疾行 ×1.4 × 逃窜 ×1.6）玩家追不上、赃款博弈失效；
        // 镜像的模仿招式与词缀叠加不可读。两者只以普通怪身份出场。
        // v4.10：狙击怪可精英可冠军（词缀与瞄准线叠加仍可读，疾影闪现后照常蓄力）；
        // 潜行怪可精英（疾影闪现强制显形、见 updateMonsters 闪现钩子），但冠军池
        // 回避——冠军小队同类型随从，整队隐身+光环不可读（forChampion 区分）。
        return when {
            t == M_STALKER && forChampion -> M_GOBLIN
            t == M_SLIME || t == M_BOMBER || t == M_SUMMONER || t == M_PRIEST ||
                t == M_THIEF || t == M_MIRROR -> M_GOBLIN
            else -> t
        }
    }

    /**
     * v1.14：Boss 血量按层缩放倍率（普通难度口径；难度 Boss 倍率在 makeMonster 另行乘算，不重复计）。
     * 推导（JVM 实测 60 种子经验经济 + 当层 rollWeapon 典型 DPS，骑士/普通难度）：
     * 典型 DPS = 武器期望 power × 等级 dmgScale × 天赋/锻造积累。
     * 食人魔 5→10 层：DPS ×3.9（power 22.1→35.6 即 ×1.61、dmgScale 1.40→2.00 即 ×1.43、
     * 天赋+锻造 ×1.7），折合每越锚点一层 +0.58；魔王 10→20 层：DPS ×4.4（power ×1.79、
     * dmgScale ×1.45、天赋+锻造 ×1.7），折合每层 +0.34。锚点层及以内为 1.0（旧层位手感原样）。
     * 落地值：食人魔 @10 层 55→214、魔王 @20 层 120→528，击杀时长与旧锚点对照误差 <5%。
     */
    private fun bossHpScale(type: Int): Double {
        // v3.24：三分支——深渊守望者锚层 10、rate 0.40（15 层 = 110×3.0 = 330）
        val anchor = when (type) { M_OGRE -> OGRE_ANCHOR_FLOOR; M_ABYSS -> ABYSS_ANCHOR_FLOOR; else -> DEMON_ANCHOR_FLOOR }
        val rate = when (type) { M_OGRE -> BalanceLogic.BOSS_HP_RATE_OGRE; M_ABYSS -> ABYSS_HP_RATE.toDouble(); else -> BalanceLogic.BOSS_HP_RATE_DEMON }   // v4.38 数值: Boss血+约8%(食人魔214->232/魔王528->563)拉长决战; v4.56 常量收口 BalanceLogic
        return 1.0 + max(0, effFloor() - anchor) * rate   // v2.9：改读等效层（非连战 = floor 逐值不变）
    }

    /**
     * v1.14：Boss 攻击按层小幅补正（每越锚点一层 +0.8，四舍五入）。
     * 旧锚点口径下玩家约挨 9–12 击倒地；不补正则扩层后要挨 19–26 击（Boss 变无害），
     * 补正后食人魔 @10 层 11→15（约 12 击）、魔王 @20 层 15→23（约 13 击），量级远低于血量倍率、无秒人风险。
     * 接触与扇形弹共用 m.atk，一处补正两处生效。
     */
    private fun bossAtkBonus(type: Int): Int {
        val anchor = when (type) { M_OGRE -> OGRE_ANCHOR_FLOOR; M_ABYSS -> ABYSS_ANCHOR_FLOOR; else -> DEMON_ANCHOR_FLOOR }   // v3.24：深渊锚层 10（15 层 = 13+4 = 17）
        return BalanceLogic.bossAtkBonus(effFloor(), anchor)   // v4.44: 20层后0.8->0.5/层, f<=20逐值不变; v2.9改读等效层
    }

    /**
     * 怪物工厂（全仓唯一创建点：楼层生成/精英分裂/召唤/读档重建都收口于此）。
     * v2.2：随机源由调用方显式传入——楼层生成传 genRnd（布局可复现），
     * 战斗期分裂/召唤与读档重建走默认战斗流；卡死检测锚点在此初始化为出生点。
     */
    /** v3.16：诅咒放大（生命）——未诅咒时恒等；诅咒中对「已取整的终值」乘普通/Boss 两档倍率。
     *  makeMonster 链尾与 resolveCurseAccept 的原地放大共用此函数：两处吃的都是同一个
     *  已取整中间值，故读档经 makeMonster 复现与接受瞬间原地放大逐值一致、绝不二次放大。 */
    fun curseScaledHp(v: Int, boss: Boolean): Int =
        if (!floorCurse) v else (v * (if (boss) CURSE_BOSS_HP_MUL else CURSE_HP_MUL)).roundToInt().coerceAtLeast(1)

    /** v3.16：诅咒放大（攻击），口径同 curseScaledHp。 */
    fun curseScaledAtk(v: Int, boss: Boolean): Int =
        if (!floorCurse) v else (v * (if (boss) CURSE_BOSS_ATK_MUL else CURSE_ATK_MUL)).roundToInt().coerceAtLeast(1)

    private fun makeMonster(type: Int, x: Float, y: Float, elite: Boolean, rng: Random = rnd): Monster {
        val b = MON_BASE[type]
        val boss = type == M_OGRE || type == M_DEMON || type == M_ABYSS   // v3.24：深渊守望者同走 Boss 缩放/难度口径
        val hpMul = (if (boss) bossHpScale(type) else BalanceLogic.monHpFloorMul(effFloor())) * (if (elite) BalanceLogic.eliteHpMul(effFloor()) else 1.0)   // v4.56：魔法数收口 BalanceLogic 逐值等价（层成长0.17/精英1.7+0.05f钳1.87..2.2，见 BalanceLogic 注释）; v2.9层数项读等效层
        // v1.8.2：难度在生成时写进个体数值（Boss 生命用单独倍率、Boss 伤害走怪物伤害倍率），不每帧重算
        // v2.4：试炼层独立乘区在难度之后再乘（HP/攻击同 ×1.3，与难度连乘叠加，如困难试炼 = ×1.35×1.3）；
        // 生成/分裂/召唤/狂暴召唤/读档重建都收口于此，试炼层内一切新怪自动带乘区
        val trialMul = if (trialActive) TRIAL_STAT_MUL else 1f
        // v3.3：新周目独立乘区在难度/试炼之后再乘（HP/攻击同口径；生成/分裂/召唤/读档重建同此复现）
        // v3.10：深层系数是非 Boss 怪生命的又一独立乘区（10 层内恒 1.0、浅层逐值不变；
        // 20 层 ×1.50、无尽更深继续涨；精英 ×2.2 在 hpMul 内、本身不动）
        // v3.21：精英再叠一层精英深层系数（eliteDeepMulAt，斜率更浅：20 层 ×1.20）——
        // 普通/精英/Boss 三档分开：Boss 走 bossHpScale 自己的曲线、恒不吃深层系数。
        val mHp = (b[0] * hpMul * (if (boss) diffBossHpMul() else diffMonHpMul()) * (if (elite && !boss) diffEliteStatMul() else 1f) * trialMul * ngHpMul() *
            (if (boss) 1f else deepHpMulAt(effFloor()) * (if (elite) eliteDeepMulAt(effFloor()) else 1f))).toInt().coerceAtLeast(1)
        // v2.5：狂怒变异独立乘区（攻击 ×1.15，与难度/试炼连乘；生成/分裂/召唤/读档重建同口径）
        val furyAtkMul = if (floorMutation == MUT_FURY) MUT_FURY_ATK_MUL else 1f
        val mAtk = ((b[1] + if (boss) bossAtkBonus(type) else BalanceLogic.monAtkFloorBonus(effFloor())) * (if (elite) BalanceLogic.ELITE_ATK_MUL else 1f) * (if (elite && !boss) diffEliteStatMul() else 1f) * diffAtkMul() * trialMul * furyAtkMul * ngAtkMul() * weeklyAtkMul()).toInt().coerceAtLeast(1)   // v2.9：层数项改读等效层；v4.9：怪物狂暴周 ×1.2（读档靠借用 mode+runSeed 复现）
        // v3.16：诅咒乘区——链尾对已取整的终值再乘一层（Boss 减半），刻意不并进上面的连乘式：
        // 接受诅咒瞬间对场上已生成怪的原地放大走同一组 curseScaled*、吃同一个已取整中间值，
        // 读档复现与原地放大逐值一致（见 curseScaledHp 注释）；生成/分裂/召唤/读档重建同此复现
        // v3.26：契约怪生命乘区是链尾的第一层（整局量、newRun 已落定）：同构地对已取整
        // 中间值再乘（contractScaledHp），诅咒在其后再乘——两层都只认各自标志、互不
        // 嵌套进连乘式；无契约时 contractScaledHp 恒等、与旧版逐值一致。
        val mHpC = factorScaledHp(contractScaledHp(mHp))   // v4.67 厚皮链尾层（契约后、诅咒前）
        val mHpF = curseScaledHp(mHpC, boss)
        val mAtkF = curseScaledAtk(mAtk, boss)
        val mDef = b[2] + if (!boss && effFloor() >= 6) 1 else 0   // v2.9：同上
        // 精英倍率口径（v1.7 定版，此处为唯一出处）：生命 ×2.2（hpMul 内）/ 攻击 ×1.3 / 金币 ×2 / 经验 ×2。
        // v2.5 注释对齐：早期记录里曾出现「精英经验 3 倍」的说法，与实现不符——以此处实现 ×2 为准，本次只对齐注释、不改数值。
        val mGold = ((b[4] + rng.nextInt(0, b[4] / 2 + 1)) * (if (elite) 2 else 1) * BalanceLogic.deepRewardMul(effFloor())).roundToInt()   // v4.44: 深层金币+1%/层(20层后), 随机消耗不变
        // v2.5：狂怒变异经验 ×1.3 在此烘入个体（与精英 ×2 连乘；m.xp 不入存档、读档靠借用
        // floorMutation 经本函数复现，故必须在生成点乘、不能挪去 gainXp 漏斗）
        val mXp = (b[3] * (if (elite) 2 else 1) *
            (if (floorMutation == MUT_FURY) MUT_FURY_XP_MUL else 1f) *
            BalanceLogic.deepRewardMul(effFloor())).roundToInt()   // v4.44: 深层经验+1%/层(20层后)
        val m = Monster(nextMonsterId++, type, x, y, mHpF, mHpF, mAtkF, mDef, mXp, mGold, -1, elite)
        m.fireCd = 1f + rng.nextFloat() * 0.8f   // v2.0 收编走可注入随机源；v2.2 改走调用方传入的流
        m.anchorX = x; m.anchorY = y   // v2.2：卡死检测锚点 = 出生点
        // v3.21：镜像模仿型在生成瞬间按玩家当前武器锁定（中途换武器不跟随；读档由怪段
        // 第 13 字段恢复、不经此处重掷——deserialize 在 makeMonster 后按存档值覆盖）
        if (type == M_MIRROR) {
            m.mirrorKind = mirrorKindOfWeapon(weapon.type)
            m.mirrorAtkCd = MIRROR_FIRST_CD
        }
        // v4.10：狙击怪首次蓄力延迟（fireCd 复用为蓄力冷却；读档重建同口径）
        if (type == M_SNIPER) m.fireCd = SNIPER_FIRST_CD
        if (elite) {
            // 1 个词缀打底，40% 再来一个
            // v3.25：生成流零扰动口径——洗牌池仍只含旧 7 词缀（洗牌与掷点的随机消耗
            // 与旧版逐位一致，TERRAIN/落位指纹不变）；新词缀（狂怒/再生）借洗牌已掷出
            // 的余位 pool[2]/pool[3] 判定替换第一词缀：pool[2] 恰为护盾且第一词缀不是
            // 护盾时（概率约 1/7），按 pool[3] 奇偶换成狂怒或再生。精英房血战补词缀走
            // 战斗流全池（见 resolveEliteChoice），不受此限。
            val pool = (0..AFX_BLINK).toMutableList()
            pool.shuffle(rng)
            m.affixes = 1 shl pool[0]
            if (rng.nextFloat() < 0.4f) m.affixes = m.affixes or (1 shl pool[1])
            if (pool[2] == AFX_SHIELD && pool[0] != AFX_SHIELD) {
                val newAffix = if (pool[3] % 2 == 0) AFX_FURY else AFX_REGEN
                m.affixes = (m.affixes and (1 shl pool[0]).inv()) or (1 shl newAffix)
            } else if (pool[4] == AFX_LEECH && pool[0] != AFX_LEECH) {
                // v4.14：复生/传送同口径借下一对余位 pool[4]/pool[5]（与狂怒/再生互斥
                // 分支、洗牌与掷点消耗逐位不变，生成流零扰动；出现率约 5/42 再对半分）
                // pool[5] 奇偶实测约 2:1 偏偶——强词缀复生取少数派（约 3.7%）、传送约 8.3%
                val newAffix = if (pool[5] % 2 == 0) AFX_TELEPORT else AFX_REVIVE
                m.affixes = (m.affixes and (1 shl pool[0]).inv()) or (1 shl newAffix)
            } else if (difficulty != DIFF_EASY && pool[6] == AFX_SPEED && pool[1] % 2 == 0) {
                // v4.54：汲能借洗牌末位 pool[6]（排在狂怒/再生与复生/传送两分支之后，
                // 既有新词缀出现率逐值不变；pool[1] 奇偶再对半，目标约 5%。简单档
                // 不入新池、新手友好。实测分布见 v454test）
                m.affixes = (m.affixes and (1 shl pool[0]).inv()) or (1 shl AFX_DRAIN)
            } else if (difficulty != DIFF_EASY && pool[6] == AFX_BLAST && pool[1] % 2 == 1) {
                // v4.54：重甲同口径借 pool[6]（恰为爆裂且 pool[1] 奇数时替换，约 5%）
                m.affixes = (m.affixes and (1 shl pool[0]).inv()) or (1 shl AFX_ARMOR)
            }
            if (m.affixes and (1 shl AFX_SHIELD) != 0) {
                m.maxShieldHp = (mHpF * 0.35f).toInt()   // v3.16：护盾基数跟诅咒放大后的终值走
                m.shieldHp = m.maxShieldHp
            }
            // v3.2：疾影首次闪现延迟（出生不立刻闪，给玩家读名签的时间）
            if (m.affixes and (1 shl AFX_BLINK) != 0) m.blinkCd = BLINK_FIRST_DELAY
            if (m.affixes and (1 shl AFX_TELEPORT) != 0) m.teleportCd = TELEPORT_FIRST_DELAY
        }
        return m
    }

    // ================= 武器生成 =================

    /** v2.2：随机源可注入——商店刷货（楼层生成期）传 genRnd，掉落/开箱等战斗期走默认战斗流。 */
    /**
     * v2.7：品质掷点（武器 / 防具共用同一张权重表：随层倾斜 + 困难补偿 + 下限保底）。
     * 从 rollWeapon 原地抽出，随机消耗序列逐位不变（权重计算不耗随机、只耗一次 nextInt）。
     */
    /** v4.60：rollRarity 的影子品质（旧权重同掷点结果），rollWeapon 用它
     *  补偿词条随机消耗，使生成流与 v4.59 逐调用对齐（地形指纹不变）。 */
    private var lastShadowRarity = 0

    fun rollRarity(minRarity: Int = 0, rng: Random = rnd, weapon: Boolean = false): Int {
        // 品质权重随层数向高品质倾斜
        // v4.60 高级武器门槛（用户指定）：武器专属史诗权重 8→6、传说 3→2
        // （f1 史诗+传说占比 11.1%→8.3%、f20 28.1%→25.8%）；防具权重不变。
        // 保序掷法：bound 仍用旧权重总和、同一次 nextInt，缩减的尾部区间
        // 落到稀有——随机消耗与 v4.59 逐调用一致，生成流不移位。
        val oldW = intArrayOf(46, 28, 15, 8, 3)
        val newW = if (weapon) intArrayOf(46, 28, 15, 6, 2) else oldW.copyOf()
        val shift = min(MAX_FLOOR, effFloor())
        for (w in arrayOf(oldW, newW)) {
            w[0] = max(20, w[0] - shift)
            w[3] += shift / 2
            w[4] += shift / 3
        }
        val rarityMul = diffRarityMul() * ngRarityMul() * (if (floorCurse) CURSE_RARITY_MUL else 1f)
        if (rarityMul != 1f) for (w in arrayOf(oldW, newW))
            for (i in 2..4) w[i] = (w[i] * rarityMul).roundToInt()
        var roll = rng.nextInt(oldW.sum())
        var shadow = 0
        var r = roll
        for (i in oldW.indices) {
            if (r < oldW[i]) { shadow = i; break }
            r -= oldW[i]
        }
        // 新区间映射：[普通][优秀][稀有][史诗新][史诗缩减尾→稀有][传说新][传说缩减尾→稀有]
        val bounds = intArrayOf(newW[0], newW[1], newW[2], newW[3],
            max(0, oldW[3] - newW[3]), newW[4], max(0, oldW[4] - newW[4]))
        val mapped = intArrayOf(0, 1, 2, 3, 2, 4, 2)
        var rarity = 0
        r = roll
        for (i in bounds.indices) {
            if (r < bounds[i]) { rarity = mapped[i]; break }
            r -= bounds[i]
        }
        lastShadowRarity = max(shadow, minRarity).coerceIn(0, 4)
        // v4.60 高级武器层锁（清单轮 MiMo 建议采纳）：武器史诗第 6 层起、
        // 传说第 11 层起才入池（等效层口径，连战随轮次）；保底 minRarity
        // （黑市传说/诅咒宝箱等明示回报）不受层锁。只改阈值不加随机调用。
        if (weapon && minRarity < rarity) {
            val ef = effFloor()
            if (rarity >= 4 && ef < 11) rarity = 3
            if (rarity >= 3 && ef < 6) rarity = 2
        }
        return max(rarity, minRarity).coerceIn(0, 4)
    }

    /** v4.60 高级武器门槛·定价：史诗/传说 rarity 项 25→45（史诗 +60 金、
     *  传说 +80 金，黑市同式 ×1.8 即 +108/+144 金）；普通~稀有逐值不变。
     *  商店与黑市共用此式，存档存原价读档不漂移。 */
    fun weaponShopPrice(power: Int, rarity: Int): Int =
        40 + power * 4 + rarity * (if (rarity >= 3) 45 else 25)

    fun rollWeapon(minRarity: Int = 0, rng: Random = rnd): Weapon {
        // v4.80：专属池过滤——仍抽 nextInt(14) 保生成流消耗序列与 v4.79 逐位一致，
        // 再按奇偶映射到本角色两把专属武器（商店/掉落/宝箱/黑市/扭蛋全走此收口）
        val type = CHAR_WEAPONS[character][rng.nextInt(WP_NAMES.size) % 2]
        val rarity = rollRarity(minRarity, rng, weapon = true)
        val powerBase = 5 + effFloor() * 2 + rng.nextInt(0, 4)   // v2.9：改读等效层（连战 Boss 掉落武器随轮次长强度，非连战逐值不变）
        val power = (powerBase * RARITY_MUL[rarity]).roundToInt() + rarity * 2
        var crit = 0; var rateMul = 1f; var energyMul = 1f
        val affixCount = when (rarity) { 2 -> 1; 3, 4 -> 2; else -> 0 }
        val pool = arrayListOf(0, 1, 2)
        repeat(affixCount) {
            if (pool.isEmpty()) return@repeat
            when (pool.removeAt(rng.nextInt(pool.size))) {
                0 -> crit = 12 + rng.nextInt(7)
                1 -> rateMul = 1.15f
                2 -> energyMul = 0.8f
            }
        }
        val w = Weapon(type, rarity, power, crit, rateMul, energyMul, rarity == 4)
        // v3.14：词条掷定——与防具副词条同口径，骑传入的 rng（生成期调用走 genRnd、
        // 掉落/宝箱走战斗流），不新开流。普通无词条 / 优秀 50% / 稀有+ 必带一条，
        // 八条等权（沉重是双面词条、正常入池不规避）。
        w.affix = when {
            rarity <= 0 -> -1
            rarity == 1 -> if (rng.nextFloat() < WAFF_FINE_CHANCE) rng.nextInt(WAFF_NAMES.size) else -1
            else -> rng.nextInt(WAFF_NAMES.size)
        }
        // v4.60 生成流保序：品质被门槛降档时，词条池抽取次数少于影子品质，
        // 补 dummy 抽取对齐 v4.59 的随机消耗（bound 同影子抽取序 3,2）。
        val shadowPicks = when (lastShadowRarity) { 2 -> 1; 3, 4 -> 2; else -> 0 }
        for (i in affixCount until shadowPicks) rng.nextInt(3 - i)
        return w
    }

    /** v1.8：铁匠开刃乘区（独立乘区，与天赋 T_POWER 分开，换武器不失效）。 */
    fun forgeDamageMul(): Float = 1f + FORGE_PER_LEVEL * forgeLevel

    // ================= v1.15：改装件装配 =================

    /** 随机一件改装件（6 种等权）。v2.2：随机源可注入（商店刷货传 genRnd，其余走战斗流）。 */
    fun rollMod(rng: Random = rnd): Int = rng.nextInt(MOD_NAMES.size)

    /** 发一件改装件进背包（掉落/宝箱附赠/任务奖励共用），带日志播报。 */
    fun gainMod(id: Int) {
        if (id !in MOD_NAMES.indices) return
        modBag[id]++
        modGainHook?.invoke(id)   // v3.1：图鉴改装收集
        say("获得改装件【${MOD_NAMES[id]}】！暂停菜单「改装」里装到武器上。")
    }

    // ================= v2.7：防具生成 =================

    /**
     * 随机一件防具：槽位等权、品质走 rollRarity 共用权重表、防御走 armorPieceDef 公式、
     * 生成层 = 当前层。副词条条数按品质：普通 0 / 优秀 50% 出 1 / 稀有 1 / 史诗 1 / 传说 2
     * （两条不重复）；数值查 ARMOR_AFF_VAL（优秀按稀有档 ×0.75，生命另有 ±2 浮动）。
     * v2.8：套装在词条后掷定（稀有+ 必带 / 优秀 50% / 普通不带），四套等权。
     */
    fun rollArmor(minRarity: Int = 0, rng: Random = rnd): ArmorPiece {
        val slot = rng.nextInt(SLOT_NAMES.size)
        val rarity = rollRarity(minRarity, rng)
        val piece = ArmorPiece(slot, rarity, armorPieceDef(slot, rarity, effFloor()), effFloor())   // v2.9：生成层改读等效层（连战 Boss 掉落防具随轮次长防御，非连战逐值不变）
        rollArmorAffixes(piece, rng)   // v4.2：抽成共用函数（铁匠洗练防具同口径）；rng 消费序与抽前逐值一致
        // v2.8：套装掷定——稀有及以上必带（四套等权）、优秀 50% 带、普通不带。
        // 在词条掷定之后消费 rng：生成确定性不变（同种子同序列），只是序列自此与 v2.7 分叉
        piece.setId = when {
            rarity >= 2 -> rng.nextInt(SET_NAMES.size)
            rarity == 1 -> if (rng.nextFloat() < SET_CHANCE_GOOD) rng.nextInt(SET_NAMES.size) else -1
            else -> -1
        }
        return piece
    }

    /** 防具词条掷定（生成与 v4.2 铁匠洗练共用）：条数按品质——普通 0 / 优秀 50% 出 1 /
     *  稀有·史诗 1 / 传说 2（不重复）；数值查 ARMOR_AFF_VAL（优秀按稀有档 ×0.75，
     *  生命另有 ±2 浮动）。先清旧词条再掷，洗练与生成同结果分布。 */
    fun rollArmorAffixes(piece: ArmorPiece, rng: Random) {
        piece.affix1 = -1; piece.affix1Val = 0; piece.affix2 = -1; piece.affix2Val = 0
        val rarity = piece.rarity
        val affixCount = when (rarity) {
            1 -> if (rng.nextFloat() < 0.5f) 1 else 0
            2, 3 -> 1
            4 -> 2
            else -> 0
        }
        if (affixCount > 0) {
            val pool = (0 until ARMOR_AFF_NAMES.size).toMutableList()
            pool.shuffle(rng)
            val tier = if (rarity == 1) 2 else rarity
            for (k in 0 until affixCount) {
                val id = pool[k]
                var v = ARMOR_AFF_VAL[id][tier]
                if (rarity == 1) v = max(1, (v * 0.75f).roundToInt())
                if (id == AFF_ARMOR_HP) v = max(1, v + rng.nextInt(-2, 3))
                if (k == 0) { piece.affix1 = id; piece.affix1Val = v }
                else { piece.affix2 = id; piece.affix2Val = v }
            }
        }
    }

    /** v4.2：铁匠洗练防具——ARMOR_REFORGE_PRICE 金币重掷一件已穿防具的词条
     *  （条数/数值按生成时稀有度规则 rollArmorAffixes，战斗流掷点）。
     *  0=成功 1=金币不够 2=空槽/普通防具（无词条可洗，拒绝且不扣钱）。
     *  优秀件可能洗后仍无词条（生成规则 50% 出 1，文案如实告知）。
     *  委托 forgeFree 不适用（与武器洗练同口径）——此处绝不读 forgeFree。
     *  生命词条变化走 refreshArmorHp 差额结算（涨上限不白送当前血、降上限夹取）。 */
    fun tryReforgeArmor(slot: Int): Int {
        val piece = armorPieces.getOrNull(slot) ?: return 2
        if (piece.rarity <= 0) return 2
        if (gold < ARMOR_REFORGE_PRICE) return 1
        gold -= ARMOR_REFORGE_PRICE
        rollArmorAffixes(piece, rnd)
        refreshArmorHp()
        sfx("levelup")
        say("【${piece.displayName()}】洗练完成——${piece.describe()}。")
        return 0
    }

    /** 商店防具定价：防御与品质为主、词条加价（与武器价带同量级，略低）。 */
    fun armorPrice(p: ArmorPiece): Int = 30 + p.def * 6 + p.rarity * 30 + p.affixCount() * 18

    /** 防具落地物：value/nameIdx 同步写 def/rarity——物品段旧校验（nameIdx ∈ ARMOR_NAMES）与旧渲染兜底继续成立。 */
    private fun armorItem(x: Int, y: Int, piece: ArmorPiece): Item =
        Item(I_ARMOR, x, y, piece.def, piece.rarity, null, false, piece)

    // ================= v3.10：掉落治理 =================

    /** 地面装备（武器/防具）的统一落点收口：设寿命（按品质分档）+ 同点散布防重叠，再入表。
     *  全仓武器/防具落地都走这里（怪掉落/Boss 掉落组/换装丢弃/背包丢弃/商店换购/宝箱与
     *  地面生成）；消耗品（金币/药水/能量/爱心）不走这里——不消失、可同点叠放。 */
    private fun dropGroundItem(item: Item) {
        if (item.kind == I_WEAPON || item.kind == I_ARMOR) {
            item.lifeT = dropLifeFor(item)
            scatterGroundItem(item)
        }
        items.add(item)
        if (item.kind == I_WEAPON || item.kind == I_ARMOR) enforceGroundGearCap(item)
    }

    /** v3.19：地面装备总量治理——超过 GROUND_GEAR_CAP 时淘汰一件：候选排除刚落地的
     *  本件、玩家脚下 1 格内的（换装回头路）与 prompted 的（背包刚丢下）；在其余装备里
     *  取品质最低、同品质取最旧（列表序最靠前）。无候选时容忍超限（不丢玩家眼前的东西）。
     *  淘汰只移除地面物 + 一团消散粒子，不折金币（防刷钱口子）。 */
    private fun enforceGroundGearCap(justAdded: Item) {
        while (items.count { it.kind == I_WEAPON || it.kind == I_ARMOR } > GROUND_GEAR_CAP) {
            val px = fx.toInt(); val py = fy.toInt()
            val victim = items.filter {
                (it.kind == I_WEAPON || it.kind == I_ARMOR) && it !== justAdded && !it.prompted &&
                    (abs(it.x - px) > 2 || abs(it.y - py) > 2) // v4.72：环2散落范围内不淘汰，十连满格不丢物
            }.minWithOrNull(compareBy(
                { it.weapon?.rarity ?: it.armor?.rarity ?: 0 },
                { items.indexOf(it) }
            )) ?: return
            items.remove(victim)
            spawnParticle(victim.x + 0.5f, victim.y + 0.5f, 0xFF9A93A8.toInt(), 6, 1.6f)
        }
    }

    private fun dropLifeFor(item: Item): Float =
        dropLifeForRarity(item.weapon?.rarity ?: item.armor?.rarity ?: 0)

    /** v3.19：药剂落地收口——地面已有同种药剂时叠放到同一格（视觉合并为一瓶，
     *  拾取时 checkTriggers 逐件消费、满瓶自动折金币，数量不丢）。连战里 Boss 每轮
     *  必掉一瓶、三类药剂 43 轮能散出几十瓶占满地面（用户真机截图），故在此合并。 */
    private fun dropElixir(x: Int, y: Int, ek: Int) {
        val stack = items.firstOrNull { it.kind == I_ELIXIR && it.value == ek }
        if (stack != null) items.add(Item(I_ELIXIR, stack.x, stack.y, ek, 0))
        else items.add(Item(I_ELIXIR, x, y, ek, 0))
    }

    /** 某格是否已有地面装备（散布判定只看武器/防具，消耗品不占位）。 */
    private fun groundGearAt(x: Int, y: Int): Boolean =
        items.any { (it.kind == I_WEAPON || it.kind == I_ARMOR) && it.x == x && it.y == y }

    /** 瓦片坐标 → 房间格（与 playerCell 同公式的瓦片版）。 */
    private fun cellOfTile(x: Int, y: Int): Int = (y / CH).coerceIn(0, 2) * 3 + (x / CW).coerceIn(0, 2)

    /** 同点已有装备时，按小螺旋偏移到相邻可站立格（不进墙/柱、仍在同房）；单件掉落位置
     *  不变，环 2 内找不到空位就留在原地（极端拥挤时容忍重叠，不丢物）。 */
    private fun scatterGroundItem(item: Item) {
        if (!groundGearAt(item.x, item.y)) return
        val cell0 = cellOfTile(item.x, item.y)
        for ((ox, oy) in SCATTER_OFFSETS) {
            val nx = item.x + ox; val ny = item.y + oy
            if (nx !in 0 until W || ny !in 0 until H) continue
            if (solidAt(nx, ny)) continue
            if (cellOfTile(nx, ny) != cell0) continue
            if (groundGearAt(nx, ny)) continue
            item.x = nx; item.y = ny
            return
        }
    }

    /** 地面装备寿命推进（update 的局内时间调用：暂停/停顿不计）。到期移除 + 一小团
     *  消散粒子。正在取舍对话中的装备不耗——对话期间 paused、update 不进来，天然成立。 */
    private fun updateDropLifetimes(dt: Float) {
        val it = items.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.lifeT < 0f) continue
            item.lifeT -= dt
            if (item.lifeT <= 0f) {
                it.remove()
                spawnParticle(item.x + 0.5f, item.y + 0.5f, 0xFF9A93A8.toInt(), 6, 1.6f)
            }
        }
    }

    /** 背包中可分解的低品质（普通/优秀）防具件数。武器不分解——可能带着改装件，风险大。 */
    fun backpackLowArmorCount(): Int = backpack.count { it.armor != null && it.armor!!.rarity <= 1 }

    /** 一键分解背包内全部低品质防具：每件走 addGold 漏斗折 DECOMP_ARMOR_GOLD 金币。
     *  返回 (分解件数, 实际入账金币)。 */
    fun backpackDecomposeLowArmor(): Pair<Int, Int> {
        var count = 0; var gained = 0
        val it = backpack.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.armor != null && e.armor!!.rarity <= 1) {
                it.remove(); count++; gained += addGold(DECOMP_ARMOR_GOLD)
            }
        }
        if (count > 0) say("分解了 $count 件低品质防具，换得 $gained 金币。")
        return count to gained
    }

    /** 背包 → 当前武器插槽。槽满 / 已装同种 / 背包没有 → false。 */
    fun installMod(id: Int): Boolean {
        if (id !in MOD_NAMES.indices || modBag[id] <= 0) return false
        if (weapon.hasMod(id)) return false              // 同种不可在一把武器上叠装
        if (weapon.mods.size >= weapon.slotCount()) return false
        modBag[id]--
        weapon.mods.add(id)
        return true
    }

    /** 当前武器 → 背包。 */
    fun uninstallMod(id: Int): Boolean {
        if (!weapon.mods.remove(id)) return false
        modBag[id]++
        return true
    }

    /**
     * 换武器统一收口：旧武器上的改装件自动卸下回背包（不丢失、不惩罚），
     * 旧武器以空槽离手（掉地/换回/商店买入三条换武器路径都先过这里），
     * 因此地面武器与商店武器恒不带改装件，新武器空槽待装。
     */
    fun stripModsToBag(w: Weapon) {
        for (id in w.mods) modBag[id]++
        w.mods.clear()
    }

    /** v4.39 UI: 当前武器单发伤害估计, 供怪血条发数刻度。 */
    fun shotDamageEstimate(): Int = weaponHitDamage(weapon)

    /** v4.66：显示伤害统一口径 = 结算漏斗 weaponHitDamage（HUD/对比当前武器共用，
     *  含全部乘区；武器卡面 describe 的 approxDamage 是基础口径、已标注「基础伤害」）。 */
    fun displayDamage(w: Weapon): Int = weaponHitDamage(w)

    private fun weaponHitDamage(w: Weapon): Int =
        (w.power * WP_DMG_MUL[w.type] * dmgScale() * (1f + 0.12f * talentCount(T_POWER)) *
            forgeDamageMul() *
            w.enhanceMul() *   // v4.61：每件强化（+4%/级跟件走，漏斗单点）
            w.bluntMul() *     // v4.61：耐久钝化（轻钝×0.90/重钝×0.80/破损×0.65，满耐久恒1.0）
            effModDmgMul(w) *   // v1.15：增幅线圈（结算漏斗乘区，与锻造的 power 乘区分开；v2.3 起经 effMod* 助手）
            effAffixDmgMul(w) *   // v3.14：词条·锋利/沉重（武器属独立乘区，与进化乘区并列；无词条恒 1.0）
            armorDmgMul() *   // v2.7：防具蛮力词条
            setDmgMul() *   // v2.8：熔火 2 件伤害 ×1.06（独立乘区）
            metaDmgMul(metaLv[META_DMG]) *   // v2.1：锋刃（局外独立乘区，全 0 级 =1.0 不变）
            metaResonanceMul() *   // v2.3：残响共鸣（天赋 × 局外总等级，无天赋 =1.0 不变）
            attrStrMul() *   // v3.9：力量（每点 +2%，独立乘区）
            evoDmgMul(w) *   // v3.11：武器进化（×1.25，独立乘区，只认该武器 evolved 标志）
            masteryMul(w.type) *   // v4.13：武器熟练度（每级 +2%、满级 +10%，独立乘区与进化/词条并列连乘；只认武器型不认单件）
            echoDmgMul() *   // v3.3：回响之力（专属天赋 × 本局周目数，无天赋/非 NG 局 =1.0 不变）
            (if (rushBuffActive == RUSH_BUFF_RAGE) RUSH_BUFF_RAGE_MUL else 1f) *   // v3.12：轮间增益·狂怒（连战单轮，独立乘区；非连战恒 NONE 不触发）
            (if (rageT > 0f) RAGE_DMG_MUL else 1f) *   // v3.15：狂暴药剂（20 秒，独立乘区；与轮间狂怒并列不互斥）
            (if (altarBlessing) ALTAR_BLESS_MUL else 1f) *   // v3.0：祭坛本层祝福（独立乘区，下层失效）
            (if (eliteBlessActive()) ELITE_BLESS_MUL else 1f) *   // v3.18：精英房祈福（现算判定：身处祈福房且未清空，独立乘区）
            contractDmgMul() * factorDmgMul() * terrainDmgMul() *   // v3.26 狂徒契约；v4.67 钝锋 x0.92；v4.68 幽光苔 x1.10
            subDmgMul() *   // v4.80：副武器被动（伤害向）
            treeMul(TK_DMG) *   // v4.83：技能树（伤害向）
            (if (impBlessing == BLESS_POWER) 1.10f else 1f)).roundToInt()   // v1.8：咪噜祝福·蛮力

    // ================= 碰撞 =================

    private fun circleHitsWall(cx: Float, cy: Float, r: Float): Boolean {
        val x0 = (cx - r).toInt(); val x1 = (cx + r).toInt()
        val y0 = (cy - r).toInt(); val y1 = (cy + r).toInt()
        for (ty in y0..y1) for (tx in x0..x1) {
            // v1.7.6：存活木桶也挡实体（可打碎，打碎后通行；子弹/近战砸桶走各自原有路径）
            if (!solidAt(tx, ty) && barrels.none { it.alive && it.x == tx && it.y == ty }) continue
            val nx = cx.coerceIn(tx.toFloat(), tx + 1f)
            val ny = cy.coerceIn(ty.toFloat(), ty + 1f)
            val dx = cx - nx; val dy = cy - ny
            if (dx * dx + dy * dy < r * r) return true
        }
        return false
    }

    /**
     * 轴分离移动 + 转角修正（v3.23）：某轴被挡时，试着把该轴落点沿垂直方向小幅
     * 挪移（≤CORNER_ASSIST 步长梯度）后重试——挪移后的站位与落点都必须无碰撞才采纳，
     * 绝不许穿墙。修的是「贴墙角双轴楔住」：门洞高 1 格、玩家直径 0.68，中心自由带
     * 仅 0.32 格，斜推到门洞远角时 X/Y 两轴同时被同一角砖裁住、恒定输入下永不脱困
     * （v3.21 云机冒烟「一扇门未穿过」的代码层根因之一；另一半是斜向接近时纵向过冲
     * 滑过门洞，属输入精度、无代码缺陷）。收口只此一处：玩家/怪物/击退共用，
     * 不动实心判定、半径与生成。
     */
    private fun moveCircle(x: Float, y: Float, dx: Float, dy: Float, r: Float): FloatArray {
        var nx = x + dx
        var ny = y
        if (circleHitsWall(nx, y, r)) {
            nx = x
            // X 被挡：沿 Y 小幅挪移找转角（先顺 dy 方向、再反向，各试三档）
            if (dx != 0f) {
                val sgn = if (dy != 0f) (if (dy > 0f) 1f else -1f) else 1f
                var done = false
                for (mag in floatArrayOf(0.04f, 0.08f, 0.12f)) {
                    for (s in floatArrayOf(sgn, -sgn)) {
                        val oy = y + mag * s
                        if (!circleHitsWall(x, oy, r) && !circleHitsWall(x + dx, oy, r)) {
                            nx = x + dx; ny = oy; done = true; break
                        }
                    }
                    if (done) break
                }
            }
        }
        var fy2 = ny + dy
        if (circleHitsWall(nx, fy2, r)) {
            fy2 = ny
            // Y 被挡：沿 X 小幅挪移找转角（口径同上）
            if (dy != 0f) {
                val sgn = if (dx != 0f) (if (dx > 0f) 1f else -1f) else 1f
                var done = false
                for (mag in floatArrayOf(0.04f, 0.08f, 0.12f)) {
                    for (s in floatArrayOf(sgn, -sgn)) {
                        val ox = nx + mag * s
                        if (!circleHitsWall(ox, ny, r) && !circleHitsWall(ox, ny + dy, r)) {
                            nx = ox; fy2 = ny + dy; done = true; break
                        }
                    }
                    if (done) break
                }
            }
        }
        return floatArrayOf(nx, fy2)
    }

    /**
     * v1.7.6：追击移动——直线被障碍（石柱/木桶/墙）挡住且位移明显不足时，
     * 沿垂直方向短暂绕行（带一点前进分量，防贴墙原地蹭），绕行方向每次触发翻转。
     * 没有这层时，怪与玩家恰好隔着一根石柱对齐会永久卡死（实测复现）。
     */
    private fun chaseMove(m: Monster, ux: Float, uy: Float, speed: Float, dt: Float) {
        val step = speed * dt
        if (step <= 0f) return
        if (m.detourT > 0f) {
            m.detourT -= dt
            val px = -uy * m.detourDir; val py = ux * m.detourDir
            val ox = m.fx; val oy = m.fy
            val np = moveCircle(m.fx, m.fy, (px + ux * 0.35f) * step, (py + uy * 0.35f) * step, m.radius)
            m.fx = np[0]; m.fy = np[1]
            // v2.2：绕行本身也被挡（位移明显不足）才翻向；绕行有效时保持同方向续绕。
            // 旧版每次触发必翻向——怪恰与石柱居中对齐时，下绕一段又被翻向上绕，
            // 进度互相抵消、表现为永久卡死；保持方向后连绕两三段即可绕出柱端。
            if (hypot(m.fx - ox, m.fy - oy) < step * 0.35f) m.detourDir = -m.detourDir
            return
        }
        val ox = m.fx; val oy = m.fy
        // v3.21：包抄站位——近战怪（ALLY_TARGET_TYPES + 自爆怪）在贴身距离外、
        // ENCIRCLE_RANGE 内直追玩家时，改奔向按自身 id 黄金角错开的包围槽位
        // （玩家身周 ENCIRCLE_SLOT_R 格），多怪不再全挤在玩家正前方同一点；
        // 判定「直追」= 入参方向与指向玩家方向点积 >0.7（后退/横移/背离都不弯），
        // 绕障段（detourT>0 在上方已 return）不弯、哥布林疾跑（mode 2 锁定直线）不弯、
        // 距离 <ENCIRCLE_MIN_DIST 不弯（恢复直追保证摸得到人；槽位半径本身也在
        // 接触距离内，弯与不弯都能贴身）。盟友（骷髅型）与远程怪不在名单内。
        var bux = ux; var buy = uy
        if ((m.type in ALLY_TARGET_TYPES || m.type == M_BOMBER) &&
            !(m.type == M_GOBLIN && m.mode == 2)) {
            val pdx = fx - m.fx; val pdy = fy - m.fy
            val pd = hypot(pdx, pdy)
            if (pd in ENCIRCLE_MIN_DIST..ENCIRCLE_RANGE && (ux * pdx + uy * pdy) / pd > 0.7f) {
                val sa = m.id * ENCIRCLE_GOLDEN
                val sx = fx + cos(sa) * ENCIRCLE_SLOT_R - m.fx
                val sy = fy + sin(sa) * ENCIRCLE_SLOT_R - m.fy
                val sd = hypot(sx, sy)
                if (sd > 0.05f) { bux = sx / sd; buy = sy / sd }
            }
        }
        val np = moveCircle(m.fx, m.fy, bux * step, buy * step, m.radius)
        m.fx = np[0]; m.fy = np[1]
        if (hypot(m.fx - ox, m.fy - oy) < step * 0.35f) {
            m.detourT = 0.45f
            // v2.2：触发时不再翻向——沿用当前 detourDir（初值或上次有效方向），被挡才在绕行段内翻
        }
    }

    private fun lineOfSight(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val dist = hypot(x2 - x1, y2 - y1)
        val steps = max(1, (dist / 0.25f).toInt())
        for (i in 1 until steps) {
            val t = i.toFloat() / steps
            if (solidAt((x1 + (x2 - x1) * t).toInt(), (y1 + (y2 - y1) * t).toInt())) return false
        }
        return true
    }

    // ---- v2.2：打击停顿（hit stop）----
    // 时间缩放收口于此一处：hitStop 只登记一个墙钟截止时刻（单调时钟 nanoTime，
    // 不受系统改时影响），currentTimeScale 按「最近一次调用」的截止时刻判恢复——
    // 没有逐次定时器，故先来的调用永远不可能提前结束后来者的停顿（技能文件卫生条）。
    // 停顿中模拟层 dt=0 整段跳过；表现层（updateFx：浮条/粒子/序列特效/震屏衰减）
    // 在 update 开头已用未缩放的真实 dt 推进，UI 与浮条动画不受停顿影响。
    // 输入由 ControlsView 每帧持续采样（摇杆方向/按键状态是电平量不是事件量），
    // 停顿结束下一帧照常生效，天然满足「输入缓冲穿过停顿」。
    private var hitStopDeadlineMs = 0L
    private var hitStopCalls = 0L   // 调用序号（只增；恢复只认最新一次写下的截止时刻）

    private fun wallNowMs(): Long = System.nanoTime() / 1_000_000L

    /** 登记一次打击停顿：从现在起 seconds 秒内模拟层时间缩放为 0。 */
    fun hitStop(seconds: Float) {
        if (seconds <= 0f || !feelFxOn) return   // v4.7：打击感开关关 → 全顿帧停用
        hitStopCalls++
        // v4.37：取最长者+封顶（见 hitStopDeadlineMsOf），短顿帧不再截短长顿帧
        hitStopDeadlineMs = hitStopDeadlineMsOf(wallNowMs(), hitStopDeadlineMs, seconds)
    }

    /** 当前模拟层时间缩放：停顿窗口内 0，其余 1（只有 0/1 两档，停顿=整段冻结）。 */
    fun currentTimeScale(): Float = if (wallNowMs() < hitStopDeadlineMs) 0f else 1f

    // ================= 主循环 =================

    fun update(rawDt: Float) {
        if (paused) return
        updateFx(rawDt)
        if (state != STATE_PLAYING) return
        // v2.2：模拟层走缩放后的 dt（停顿中为 0 → 整段跳过本帧模拟）
        val dt = rawDt * currentTimeScale()
        if (dt <= 0f) return

        // 升级欠账的天赋 draft（等其它弹窗都关了再开）
        startDraftIfNeeded()
        if (paused) return

        if (invulnT > 0) invulnT -= dt
        if (drainCdT > 0) drainCdT -= dt   // v4.54 汲能全局冷却（局内时间）
        if (rollCdT > 0) rollCdT -= dt
        if (fireCd > 0) fireCd -= dt
        if (attackBufferT > 0) attackBufferT -= dt // v4.36 预输入窗口
        if (swingCd > 0) swingCd -= dt
        if (swapCdT > 0) swapCdT -= dt   // v4.3：快切冷却（局内时间，暂停不计）
        if (swapStrikeT > 0) swapStrikeT -= dt   // v4.66：切入一击窗口（局内时间）
        if (swapStrikeCdT > 0) swapStrikeCdT -= dt   // v4.66：切入内冷却
        if (parryEnergyResetT > 0) { parryEnergyResetT -= dt
            if (parryEnergyResetT <= 0f) parryEnergyThisSwing = 0f }   // v4.66：挡弹回能秒窗重置
        if (petSkillCdT > 0) petSkillCdT -= dt   // v4.16：宠物主动技冷却（局内时间，暂停不计）
        if (swingT > 0) swingT -= dt
        if (beamT > 0) beamT -= dt
        if (stairsHintT > 0) stairsHintT -= dt
        if (skillCdT > 0) skillCdT -= dt
        if (shieldT > 0) shieldT -= dt
        // v4.78 连击衰减：窗口耗尽 ≥10 连减半+半窗续命逐级衰减，<10 清零（旧断崖口径）
        if (comboT > 0f) { comboT -= dt; if (comboT <= 0f) {
            combo = PlayLogic.comboAfterExpiry(combo)
            comboT = if (combo > 0) PlayLogic.COMBO_DECAY_WINDOW else 0f
        } }
        if (counterT > 0f) counterT -= dt   // v4.78 反击窗（局内时间）
        // v4.78 输入缓冲递减与就绪执行（技能/快切；翻滚在 handleRollAndMove 内消费）
        rollBufferT = PlayLogic.tickBuffer(rollBufferT, dt)
        skillBufferT = PlayLogic.tickBuffer(skillBufferT, dt)
        swapBufferT = PlayLogic.tickBuffer(swapBufferT, dt)
        if (PlayLogic.shouldFire(skillBufferT, skillCdT <= 0f && pendingEvent == EV_NONE)) { skillBufferT = 0f; useSkill() }   // v4.78 审查P1：弹窗期间不串触发，与快切同口径
        if (PlayLogic.shouldFire(swapBufferT, swapCdT <= 0f && subWeapon != null && pendingEvent == EV_NONE)) {
            swapBufferT = 0f; swapWeapons()
        }
        if (rageT > 0) rageT = max(0f, rageT - dt)   // v3.15：狂暴药剂计时（钳零；局内时间，暂停不计——update 在 paused 时已整体返回）
        if (burstT > 0) burstT -= dt
        if (contactTickT > 0) contactTickT -= dt
        // v1.15：吸血结算（节流 0.1s 一次；走与喝药/补给相同的回血写法 hp=min(maxHp, hp+heal)）
        if (leechFlushT > 0) leechFlushT -= dt
        if (leechPool >= 1f && leechFlushT <= 0f && hp > 0) {
            leechFlushT = 0.1f
            val heal = leechPool.toInt()
            leechPool -= heal
            val real = min(maxHp, hp + heal) - hp
            hp += real
            if (real >= 2) floaters.add(FloatText(fx, fy - 0.75f, 0.6f, "+$real", 0xFF7BE382.toInt(), false))
        }
        calmT += dt
        // v4.81：低血心跳（≤25% 血，间隔随血量分档；只响音不改任何数值，
        // 暂停/非 PLAYING 不走此处、死亡 hp<=0 间隔为 0 自动停）
        val hbMs = AudioLogic.heartbeatIntervalMs(if (maxHp > 0) hp.toFloat() / maxHp else 1f)
        if (hbMs > 0L) {
            heartbeatT += dt
            if (heartbeatT * 1000f >= hbMs) {
                heartbeatT = 0f
                sfx(AudioLogic.HEARTBEAT_SFX, AudioLogic.HEARTBEAT_RATE)
            }
        } else heartbeatT = 0f
        updateMeteors(dt)
        updateFlasks(dt)   // v3.23：炼金瓶推进/引爆
        updateAbyssCircles(dt)   // v3.24：深渊法阵推进/爆发

        // 房间状态：到访标记 + 锁门判定
        val pc = playerCell()
        val pRoom = roomByCell(pc)
        if (pRoom != null && !pRoom.visited) {
            pRoom.visited = true
            // v3.1：图鉴遭遇标记——首次进房时把该房在场怪物类型逐个报给钩子
            //（此刻 updateMonsters 尚未跑、怪物表未被迭代修改，遍历安全）
            if (monsterSeenHook != null) {
                for (m in monsters) if (m.roomCell == pc) monsterSeenHook?.invoke(m.type)
            }
            // v3.18：精英房首次踏入 → 记下待抬格；真正的对话框抬升在 checkTriggers
            //（与拾取/宝箱等事件同点、pendingEvent 空闲才抬），不在此处直接置 pendingEvent——
            // 此处位于 update 中段（updateMonsters 尚未跑），直接弹窗会多出一帧怪物行动。
            if (pRoom.type == RT_ELITE && !eliteChoices.containsKey(pc)) eliteChoicePendingCell = pc
        }
        // v4.5：挑战房首次踏入即触发（不只认 visited 翻转帧——读档落在房内/传送进房
        // 时 visited 已为真，靠状态机 idle 判定补触发；触发后刷怪、本帧下方 lockCell
        // 立刻按「战斗房未清 + 房内有怪」落锁，玩家来不及在锁门前溜出去）
        if (pRoom != null && pRoom.type == RT_CHALLENGE && pc == challengeCell &&
            challengeState == CHALLENGE_STATE_IDLE) startChallenge()
        lockCell = if (pRoom != null && isCombatRoom(pRoom) && !pRoom.cleared &&
            monsters.any { it.roomCell == pc }) pc else -1
        // v4.35 评审团：锁门清怪进度——残敌计数供 HUD，最后一杀开门给破门反馈
        if (lockCell < 0 && lastLockCell >= 0 && roomByCell(lastLockCell)?.cleared == true) {
            floaters.add(FloatText(fx, fy - 1.6f, 1.1f, "🚪 破门！", 0xFFFFD84A.toInt(), true))
            sfx("door")
        }
        // Boss 登场：锁门目标切到含 Boss 的房间那一瞬播一次
        if (lockCell != lastLockCell) {
            if (lockCell >= 0) {
                val boss = monsters.firstOrNull { it.roomCell == lockCell && it.isBoss }
                if (boss != null) {
                    sfx("boss")
                    spawnFx(FxSpecs.FX_SLAM, boss.fx, boss.fy)
                    say(StoryText.bossLine(boss.type, 0))   // v1.8：Boss 登场台词（日志浮条，不打断战斗）
                }
            }
            lastLockCell = lockCell
        }

        val prevFx = fx; val prevFy = fy
        handleRollAndMove(dt)
        spawnWindStreaks(dt, prevFx, prevFy)
        handleAttack(dt)
        updateMonsters(dt)
        updateAlly(dt)   // v3.5：盟友在怪物迭代全部结束后的安全段行动（其攻击调 damageMonster 可能杀怪/触发召唤，此时无任何集合迭代在栈上，守 CME 纪律）
        updatePet(dt)    // v4.6：宠物团子跟随/吐泡泡（同安全段；泡泡只入 projectiles 列表，命中结算在 updateProjectiles）
        updateTurret(dt) // v4.15：机械师炮台索敌射击（同安全段；炮台弹只入 projectiles）
        updateMerc(dt) // v4.70：雇佣兵跟随/助战（同安全段；攻击调 damageMonster 无迭代在栈）
        updateProjectiles(dt)
        updateMagnet(dt)   // v4.2：消耗品磁铁吸附（checkTriggers 拾取判定之前推进浮点位置）
        checkTriggers(dt)
        updateDropLifetimes(dt)   // v3.10：地面装备寿命（局内时间；checkTriggers 之后，本帧刚落地的装备从下一帧起计）
        // v4.5：挑战倒计时在战斗结算之后推进——本帧击杀清房先走成功结算，倒计时
        // 只对仍在进行中的挑战扣减（同帧压线清房算成功，不被超时抢先）；dt 为缩放后
        // 局内时间，暂停/停顿不计（update 在 paused 时已整体返回）
        if (challengeState == CHALLENGE_STATE_ACTIVE) {
            challengeTimeLeft -= dt
            if (challengeTimeLeft <= 0f) settleChallengeTimeout()
        }
        updateLaser(dt)   // v4.10：激光机关旋转/触碰结算（局内 dt，暂停/顿帧不转）

        val rate = (if (calmT >= CALM_DELAY) REGEN_CALM else REGEN_COMBAT) *
            charRegenMul * (1f + 0.25f * talentCount(T_ENERGY)) +
            (if (currentTheme() == 3 && onTerrain(fx, fy)) TERRAIN_RIFT_REGEN else 0f)   // v4.68 裂隙站位回能
        if (lowEnergyHintT > 0f) lowEnergyHintT -= dt
        energy = min(MAX_ENERGY, energy + rate * dt)

        // v2.8：守望者 4 件脱战回血——「脱战」与能量回复共用同一现成信号 calmT（受击/攻击/
        // 放技能都会清零，静止 CALM_DELAY 秒后视为脱战）；每秒回最大生命 0.5%，小数累加、
        // 整点落 hp，不溢出、不复活（hp ≥ 1 才走 update 到这里）
        if (setTier(SET_WATCHER) >= 2 && calmT >= CALM_DELAY && hp in 1 until maxHp) {
            watcherRegenAcc += maxHp * SET_WATCHER_REGEN * dt
            val whole = watcherRegenAcc.toInt()
            if (whole > 0) {
                watcherRegenAcc -= whole
                hp = min(maxHp, hp + whole)
            }
        }
    }

    // ================= v3.5：骷髅盟友 =================

    /** 盟友消散/清场：到期、下楼、玩家死亡、读档、新局共用同一收口（带不带粒子由场景定）。 */
    private fun dismissAlly(withFx: Boolean) {
        val a = ally ?: return
        if (withFx) spawnParticle(a.fx, a.fy, 0xFF9FD8C8.toInt(), 10, 2.2f)
        ally = null; allyT = 0f; allyDmg = 0; allyAtkCd = 0f; allyFollowing = false
    }

    /** v4.15：炮台消散收口（换层/连战换轮/真死/读档，与 dismissAlly 同批调用点）。 */
    private fun clearTurret() {
        turretFx = -99f; turretFy = -99f; turretT = 0f; turretCd = 0f
    }

    /**
     * v4.15：炮台单帧行为（updatePet 之后的安全段）：存续倒计时；同房
     * TURRET_RANGE 格内最近怪为目标，炮管转向并每 TURRET_INTERVAL 秒射一发
     * kind=6 炮台弹（命中走 fromTalent 归技能：计击杀/连击/掉落，不记武器
     * 熟练、无暴击无状态、不掷 RNG）。无目标不射、CD 不空转。
     */
    private fun updateTurret(dt: Float) {
        if (!turretActive()) return
        turretT -= dt
        if (turretT <= 0f) {
            spawnParticle(turretFx, turretFy, 0xFFFFC86E.toInt(), 10, 2.0f)
            clearTurret(); return
        }
        if (turretCd > 0f) turretCd -= dt
        val pc = playerCell()
        var target: Monster? = null; var bestD = TURRET_RANGE
        for (m in monsters) {
            if (m.roomCell != pc) continue
            val d = hypot(m.fx - turretFx, m.fy - turretFy)
            if (d < bestD) { bestD = d; target = m }
        }
        val t = target ?: return
        turretAngle = atan2(t.fy - turretFy, t.fx - turretFx)
        if (turretCd > 0f) return
        projectiles.add(Projectile(turretFx, turretFy - 0.18f,
            cos(turretAngle) * TURRET_BULLET_SPEED, sin(turretAngle) * TURRET_BULLET_SPEED,
            turretDamage(), true, life = 0.8f, kind = 6))
        turretCd = TURRET_INTERVAL
        sfx("shoot")
    }

    /**
     * 盟友单帧行为（在 updateMonsters 之后调用，栈上无集合迭代）：
     * 优先打人——SUMMON_RANGE 内、与玩家同房的最近怪：够得着就按 SUMMON_ATK_CD 出手
     * （damageMonster 走 fromTalent 口径：不触发荆棘反弹到玩家、不叠天赋元素附魔，
     * 伤害就是召唤快照；击杀收益——经验/金币/击杀数/掉落——照常归玩家），
     * 够不着就 chaseMove 靠近；无目标且离玩家 > SUMMON_FOLLOW_DIST 时 chaseMove 跟随
     * （停步迟滞 SUMMON_STOP_DIST）。移动速度用 playerSpeed()——与玩家同速才跟得上，
     * 且随角色/天赋口径自然缩放。盟友朝向只供精灵翻转，不参与任何判定。
     */
    private fun updateAlly(dt: Float) {
        val a = ally ?: return
        allyT -= dt
        if (allyT <= 0f) { dismissAlly(withFx = true); return }
        if (allyAtkCd > 0f) allyAtkCd -= dt
        if (a.flashT > 0) a.flashT -= dt
        val pc = playerCell()
        a.roomCell = pc
        var target: Monster? = null; var bestD = SUMMON_RANGE
        for (m in monsters) {
            if (m.roomCell != pc) continue
            val d = hypot(m.fx - a.fx, m.fy - a.fy)
            if (d < bestD) { bestD = d; target = m }
        }
        val t = target
        if (t != null) {
            val dx = t.fx - a.fx; val dy = t.fy - a.fy
            val dist = hypot(dx, dy)
            if (dist > 0.001f) a.faceAngle = atan2(dy, dx)
            val reach = a.radius + t.radius + 0.15f
            if (dist <= reach) {
                if (allyAtkCd <= 0f) {
                    // v4.8：唤魂者专属·亡者疾行——攻击间隔除法口径（0.8→0.64→0.53 秒）
                    allyAtkCd = SUMMON_ATK_CD / (1f + SUMM_HASTE_MUL * talentCount(T_SUMM_HASTE))
                    // v3.21：盟友命中给近战怪挂转火标记（怪物转火的仇恨口径之一，见 updateMonsters）
                    t.allyAggroT = ALLY_AGGRO_TIME
                    damageMonster(t, allyDmg, a.faceAngle, 1.5f, fromTalent = true, src = SRC_ALLY)
                }
            } else {
                chaseMove(a, dx / dist, dy / dist, playerSpeed(), dt)
            }
        } else {
            val dx = fx - a.fx; val dy = fy - a.fy
            val dist = hypot(dx, dy)
            if (dist > SUMMON_FOLLOW_DIST) allyFollowing = true
            if (dist <= SUMMON_STOP_DIST) allyFollowing = false
            if (allyFollowing && dist > 0.001f) {
                a.faceAngle = atan2(dy, dx)
                chaseMove(a, dx / dist, dy / dist, playerSpeed(), dt)
            }
        }
    }

    /**
     * v4.6：宠物团子。弹簧跟随（保持约 PET_FOLLOW_DIST 格、速度上限随距离放大，
     * 不做墙体碰撞——蹦跳穿行、永不卡墙，与元气骑士宠物同口径）；超距/换层/读档
     * 瞬移到玩家身边。不挡路、不吃伤害、不进 monsters（怪不索敌它、清房不计它）。
     * 攻击型解锁后每 petAtkInterval() 秒对同房 PET_ATK_RANGE 格内最近怪吐一颗泡泡
     * （kind=5 投射物）：伤害 petDamage()、无暴击无状态、不掷 RNG（每日同种子
     * 确定性）；命中走 damageMonster 的 fromTalent 口径（同盟友：计击杀/连击/掉落，
     * 不吃屠戮/弑君者直击乘区）。无怪不吐、CD 不空转（怪一进范围立刻吐）。
     */
    private fun updatePet(dt: Float) {
        if (!petOn) { petMoving = false; return }
        petHopT += dt * if (petMoving) 1.7f else 1f
        val dx = fx - petFx; val dy = fy - petFy
        val dist = hypot(dx, dy)
        if (petFx < -50f || petFloorSeen != floor || dist > PET_TELEPORT_DIST) {
            petFx = fx - 0.7f; petFy = fy + 0.35f
            petFloorSeen = floor; petMoving = false
        } else if (dist > PET_FOLLOW_DIST) {
            // v4.11：进化形态跟随速度上限 +15%
            val speed = max(playerSpeed() * 1.3f, dist * 2.5f) *
                if (petEvolved()) PET_EVO_SPEED_MUL else 1f
            val step = min(speed * dt, dist - PET_FOLLOW_DIST * 0.75f)
            petFx += dx / dist * step; petFy += dy / dist * step
            if (dx != 0f) petFace = if (dx > 0f) 1 else -1
            petMoving = true
        } else petMoving = false
        if (petAtkLv <= 0) return
        if (petAtkCd > 0f) petAtkCd -= dt
        if (petAtkCd > 0f) return
        val pc = playerCell()
        var target: Monster? = null; var bestD = PET_ATK_RANGE
        for (m in monsters) {
            if (m.roomCell != pc) continue
            val d = hypot(m.fx - petFx, m.fy - petFy)
            if (d < bestD) { bestD = d; target = m }
        }
        val t = target ?: return
        val ang = atan2(t.fy - petFy, t.fx - petFx)
        petFace = if (cos(ang) >= 0f) 1 else -1
        projectiles.add(Projectile(petFx, petFy - 0.15f, cos(ang) * 7f, sin(ang) * 7f,
            petDamage(), true, life = 0.9f, kind = 5))
        petAtkCd = petAtkInterval()   // v4.11：团团间隔 1.6 秒
        sfx("shoot")
    }

    /** v4.16：宠物主动技按钮是否显示（携带宠物才显示；攻击型未解锁也可放，携带即有）。 */
    fun petSkillButtonVisible(): Boolean = petOn

    /** v4.16：宠物主动技名（形态即技能：团子治愈泡泡 / 团团泡泡风暴，CD 共享）。 */
    fun petSkillName(): String = if (petEvolved()) "泡泡风暴" else "治愈泡泡"

    /**
     * v4.16：宠物主动技（CD 45 秒，局内时间暂停不计；读档归零同技能口径）。
     * 团子「治愈泡泡」：回复 20% 生命上限 + 净化护罩 1.5 秒无敌（复用 shieldT）。
     * 审计结论：玩家身上没有限时负面状态字段（只有狂暴/圣盾/爆发等增益计时，
     * 诅咒是本层怪侧放大、清掉会与读档复现口径脱节），故「清除负面」落为
     * 净化护罩——回血同时给一小段无敌脱困，不动诅咒/契约等整局口径。
     * 团团「泡泡风暴」：同房全部怪吃 150% 武器基准伤害（归属宠物 SRC_PET：
     * 计击杀/连击/掉落、不记武器熟练、无暴击无状态不掷 RNG，同泡泡口径）+
     * 全场金币/药水/药剂锁定宠物吸附拾取（magnetTarget=2 恒定追赶必达，
     * 入账仍只在 checkTriggers 一处，防重复入账口径不变）。
     * 返回是否成功释放（未携带/CD 中/非进行态/暂停返回 false 且不动 CD）。
     */
    fun usePetSkill(): Boolean {
        if (!petOn || state != STATE_PLAYING || paused || petSkillCdT > 0f) return false
        if (petFx < -50f) { petFx = fx - 0.7f; petFy = fy + 0.35f; petFloorSeen = floor }
        petSkillCdT = petSkillCd()   // v4.50 霜语羁绊现算
        skillCastT = SKILL_CAST_TIME; skillCastColor = 0xFF7FD4FF.toInt()   // v4.28 宠物技同光圈
        calmT = 0f
        if (petEvolved()) {
            val pc = playerCell()
            val dmg = max(1, (weaponHitDamage(weapon) * PET_STORM_FRAC * petSkillMul()).roundToInt())   // v4.50 守望羁绊
            // CME 纪律：先快照同房怪表再逐只结算（击杀可能分裂/召唤改 monsters）
            val targets = monsters.filter { it.roomCell == pc && it.hp > 0 }
            for (m in targets) {
                val ang = atan2(m.fy - petFy, m.fx - petFx)
                damageMonster(m, dmg, ang, 2.5f, fromTalent = true, src = SRC_PET)
            }
            var pulled = 0
            for (item in items) {
                if (item.kind == I_GOLD || item.kind == I_POTION || item.kind == I_ELIXIR) {
                    if (item.magnetTarget != 2) { item.magnetTarget = 2; pulled++ }
                }
            }
            spawnParticle(petFx, petFy, 0xFF7FD4FF.toInt(), 26, 3.4f)
            floaters.add(FloatText(petFx, petFy - 0.9f, 1.1f, "泡泡风暴！", 0xFF7FD4FF.toInt(), true))
            say("🐾 ${petName()}掀起泡泡风暴：同房敌人受创，掉落物全数吸来！")
            sfx("skill")
        } else {
            val heal = max(1, (maxHp * PET_HEAL_FRAC * petSkillMul()).roundToInt())   // v4.50 守望羁绊
            val real = min(maxHp, hp + heal) - hp
            hp += real; petHealTotal += real   // v4.50 宠物贡献累计
            shieldT = max(shieldT, PET_HEAL_SHIELD_T * petSkillMul())
            spawnParticle(fx, fy, 0xFF7BE382.toInt(), 18, 2.4f)
            floaters.add(FloatText(fx, fy - 0.9f, 1f, "治愈泡泡 +$real", 0xFF7BE382.toInt(), true))
            say("🐾 ${petName()}吹出治愈泡泡：回复 $real 点生命，净化护罩 ${"%.2f".format(PET_HEAL_SHIELD_T * petSkillMul()).trimEnd('0').trimEnd('.')} 秒！")
            sfx("potion")
        }
        return true
    }

    // ================= 主动技能 =================

    fun useSkill() {
        if (state != STATE_PLAYING || paused) return
        if (skillCdT > 0f) { skillBufferT = PlayLogic.SKILL_BUFFER_S; return }   // v4.78 缓冲
        // v4.28：技能释放光圈（脚下扩散环，颜色随角色；前摇蓄势感+后摇收尾）
        skillCastT = SKILL_CAST_TIME
        skillCastColor = when (character) {
            CHAR_KNIGHT -> 0xFF9FD8FF.toInt(); CHAR_RANGER -> 0xFFF5C542.toInt()
            CHAR_ASSASSIN -> 0xFFB18CFF.toInt(); CHAR_SUMMONER -> 0xFF9FD8C8.toInt()
            CHAR_MECHANIC -> 0xFFFFC86E.toInt(); CHAR_MAGE -> 0xFFFF9E5E.toInt()
            else -> 0xFF7BE382.toInt()
        }
        when (character) {
            CHAR_KNIGHT -> {
                // v4.8：骑士专属·盾墙圣辉——圣盾持续 +0.6 秒/层（播报/Fx 时长同值）
                shieldT = (2f + KNIGHT_SHIELD_ADD * talentCount(T_KNIGHT_SHIELD)) * treeMul(TK_SKDUR)   // v4.83 圣辉绵延
                startSkillCd()  // v3.13：技能 CD 收口（疾风羁绊乘区在此现算）
                calmT = 0f
                spawnParticle(fx, fy, 0xFF9FD8FF.toInt(), 16, 2.6f)
                floaters.add(FloatText(fx, fy - 0.9f, 0.9f, "圣盾！", 0xFF9FD8FF.toInt(), true))
                say("圣盾展开：${"%.1f".format(shieldT)} 秒内无敌！")
                sfx("skill")
                spawnFx(FxSpecs.FX_SHIELD, fx, fy, follow = true, maxT = shieldT, fadeOut = true)
            }
            CHAR_RANGER -> {
                // v4.8：游侠专属·疾风延绵——疾风爆发持续 +1 秒/层
                burstT = (3f + RANGER_BURST_ADD * talentCount(T_RANGER_BURST)) * treeMul(TK_SKDUR)   // v4.83 疾风不息
                rollCdT = 0f   // 爆发同时刷新翻滚
                startSkillCd()  // v3.13：技能 CD 收口（疾风羁绊乘区在此现算）
                calmT = 0f
                spawnParticle(fx, fy, 0xFFF5C542.toInt(), 14, 2.6f)
                floaters.add(FloatText(fx, fy - 0.9f, 0.9f, "疾风爆发！", 0xFFF5C542.toInt(), true))
                say("疾风爆发：${burstT.toInt()} 秒内暴击与移速大增！")
                sfx("skill")
            }
            CHAR_ASSASSIN -> {
                // v2.3：影袭——锁定同房最近敌人（≤DASH_LOCK_RANGE）突进到其身前，无目标时
                // 朝当前朝向突进 DASH_DIST。位移按 0.1 格小步 moveCircle 推进（撞墙即停，
                // 不穿墙），无敌帧与翻滚同口径（ROLL_INVULN）。落点重击单体
                // weaponHitDamage × SHADOWSTRIKE_MUL（对标陨星 ×2.5 AoE 的单体版）。
                val pc = playerCell()
                var target: Monster? = null
                var bestD = DASH_LOCK_RANGE
                for (m in monsters) {
                    if (m.roomCell != pc) continue
                    val d = hypot(m.fx - fx, m.fy - fy)
                    if (d < bestD) { bestD = d; target = m }
                }
                val t = target
                val ang = if (t != null) atan2(t.fy - fy, t.fx - fx) else faceAngle
                val startX = fx; val startY = fy
                val want = if (t != null) max(0f, bestD - (t.radius + PLAYER_RADIUS + 0.05f)) else DASH_DIST
                var moved = 0f
                while (moved < want) {
                    val s = min(0.1f, want - moved)
                    val np = moveCircle(fx, fy, cos(ang) * s, sin(ang) * s, PLAYER_RADIUS)
                    val stepMoved = hypot(np[0] - fx, np[1] - fy)
                    fx = np[0]; fy = np[1]
                    if (stepMoved < s * 0.5f) break   // 撞墙：停在墙前
                    moved += s
                }
                faceAngle = ang
                invulnT = max(invulnT, ROLL_INVULN)
                calmT = 0f
                startSkillCd()  // v3.13：技能 CD 收口（疾风羁绊乘区在此现算）
                // 暗色拖影：复用风线列表（生成在主循环外、推进在 updateFx，同 v1.14 纪律），沿路径留 5 条深紫短线
                for (i in 1..5) {
                    val f = i / 6f
                    windStreaks.add(WindStreak(
                        startX + (fx - startX) * f, startY + (fy - startY) * f,
                        -cos(ang) * 0.6f, -sin(ang) * 0.6f, ang, 0.3f, 0.28f, 0.28f, SHADOW_COLOR))
                }
                if (windStreaks.size > 60) repeat(windStreaks.size - 60) { windStreaks.removeAt(0) }
                spawnParticle(fx, fy, 0xFF8E6CC9.toInt(), 10, 2.2f)
                // 落点重击：优先锁定目标（仍在 1.35 格内），否则落点最近的同房敌人
                val victim = if (t != null && monsters.contains(t) &&
                    hypot(t.fx - fx, t.fy - fy) <= t.radius + 1.35f) t
                else monsters.filter { it.roomCell == pc &&
                    hypot(it.fx - fx, it.fy - fy) <= it.radius + 1.35f }
                    .minByOrNull { hypot(it.fx - fx, it.fy - fy) }
                if (victim != null) {
                    // v4.8：刺客专属·影杀——影袭伤害 +35%/层
                    val dmg = (weaponHitDamage(weapon) * SHADOWSTRIKE_MUL *
                        (1f + ASSA_SHADOW_MUL * talentCount(T_ASSA_SHADOW)) * treeMul(TK_SKDMG)).toInt() + level   // v4.83 影杀绝技
                    floaters.add(FloatText(victim.fx, victim.fy - victim.radius - 0.6f, 0.9f,
                        "影袭！", 0xFFB18CFF.toInt(), true))
                    damageMonster(victim, dmg, ang, 4f, weapon.crit, src = SRC_SKILL)   // v4.7：影袭归技能
                } else {
                    floaters.add(FloatText(fx, fy - 0.9f, 0.7f, "影袭", 0xFFB18CFF.toInt(), false))
                }
                say("影袭！")
                sfx("skill")
            }
            CHAR_SUMMONER -> {
                // v3.5：唤魂——在玩家身侧空位召出骷髅盟友（候选点按身侧/身后/身前顺序
                // 用 circleHitsWall 验位，全被墙占则落在玩家脚下重叠站位、跟随逻辑会自行散开）。
                // 场上已有盟友时按「重召」处理：换位到玩家身侧、时长刷新、伤害按当前武器重快照。
                val res = ally != null
                var sx = fx; var sy = fy
                val cand = floatArrayOf(
                    fx - sin(faceAngle) * 1.1f, fy + cos(faceAngle) * 1.1f,
                    fx + sin(faceAngle) * 1.1f, fy - cos(faceAngle) * 1.1f,
                    fx - cos(faceAngle) * 1.1f, fy - sin(faceAngle) * 1.1f,
                    fx + cos(faceAngle) * 1.1f, fy + sin(faceAngle) * 1.1f)
                var ci = 0
                while (ci < cand.size) {
                    if (!circleHitsWall(cand[ci], cand[ci + 1], MON_RADIUS[M_SKELETON])) {
                        sx = cand[ci]; sy = cand[ci + 1]; break
                    }
                    ci += 2
                }
                val a = ally ?: Monster(ALLY_ID, M_SKELETON, sx, sy, 1, 1, 0, 0, 0, 0, playerCell(), false)
                a.fx = sx; a.fy = sy; a.roomCell = playerCell(); a.faceAngle = faceAngle
                ally = a
                // v3.25：天赋·魂契——存续与伤害快照在召唤瞬间现算放大（重召刷新同口径）
                // v4.8：唤魂者专属·魂火旺盛——盟友伤害 +20%/层，同在召唤瞬间快照、与魂契连乘
                val soulMul = (if (hasTalent(T_SOULPACT)) SOULPACT_DMG_MUL else 1f) *
                    (1f + SUMM_SOUL_MUL * talentCount(T_SUMM_SOUL))
                allyT = SUMMON_DURATION * (if (hasTalent(T_SOULPACT)) SOULPACT_DURATION_MUL else 1f) * treeMul(TK_SKDUR)   // v4.83 亡者久驻
                allyMaxT = allyT
                allyDmg = max(1, (weaponHitDamage(weapon) * SUMMON_DMG_FRAC * soulMul * treeMul(TK_SKDMG)).roundToInt())   // v4.83 魂火炽盛/骸骨君王
                allyAtkCd = 0.3f   // 出场稍顿即能出手（不是 0：避免召唤同帧连打两下观感）
                allyFollowing = false
                startSkillCd()  // v3.13：技能 CD 收口（疾风羁绊乘区在此现算）
                calmT = 0f
                spawnParticle(sx, sy, 0xFF9FD8C8.toInt(), 16, 2.6f)
                floaters.add(FloatText(sx, sy - 0.9f, 0.9f, "唤魂！", 0xFF9FD8C8.toInt(), true))
                say(if (res) "骷髅盟友重整旗鼓：再战 ${allyT.toInt()} 秒！" else "唤魂：逝者起身，为你而战 ${allyT.toInt()} 秒！")
                sfx("skill")
            }
            CHAR_MECHANIC -> {
                // v4.15：部署炮台——身前 1.0 格空位部署（候选点验位同唤魂口径，
                // 全被墙占则落脚下）；同时只存在一座，再部署顶替旧座并刷新存续。
                val redeploy = turretActive()
                var tx = fx; var ty = fy
                val cand = floatArrayOf(
                    fx + cos(faceAngle) * 1.0f, fy + sin(faceAngle) * 1.0f,
                    fx - sin(faceAngle) * 1.0f, fy + cos(faceAngle) * 1.0f,
                    fx + sin(faceAngle) * 1.0f, fy - cos(faceAngle) * 1.0f,
                    fx - cos(faceAngle) * 1.0f, fy - sin(faceAngle) * 1.0f)
                var ci = 0
                while (ci < cand.size) {
                    if (!circleHitsWall(cand[ci], cand[ci + 1], 0.32f)) {
                        tx = cand[ci]; ty = cand[ci + 1]; break
                    }
                    ci += 2
                }
                turretFx = tx; turretFy = ty; turretAngle = faceAngle
                turretT = (TURRET_DURATION + MECH_TURRET_ADD * talentCount(T_MECH_TURRET)) * treeMul(TK_SKDUR)   // v4.83 长效电池
                turretMaxT = turretT
                turretCd = 0.25f   // 出场稍顿即能开火（同盟友口径）
                startSkillCd()
                calmT = 0f
                spawnParticle(tx, ty, 0xFFFFC86E.toInt(), 14, 2.4f)
                floaters.add(FloatText(tx, ty - 0.9f, 0.9f, "炮台部署！", 0xFFFFC86E.toInt(), true))
                say(if (redeploy) "炮台重新部署：再战 ${turretT.toInt()} 秒！" else "炮台部署：自动射击 ${turretT.toInt()} 秒！")
                sfx("skill")
            }
            CHAR_ALCHEMIST -> {
                // v3.23：炼金瓶——朝朝向投掷一瓶随机元素药剂（战斗流掷点三选一等权），
                // 沿朝向步进找最后一个不撞墙的落点（上限 FLASK_RANGE 格；贴脸掷脚下亦可），
                // FLASK_FLY_TIME 秒后在落点引爆（updateFlasks→detonateFlask）。无目标要求、
                // 不落空（与法师「无怪不放」不同：瓶子是实体投掷，空掷也进 CD）。
                val kind = rnd.nextInt(3)
                val ca = cos(faceAngle); val sa = sin(faceAngle)
                var lx = fx; var ly = fy
                var d = 0.5f
                while (d <= FLASK_RANGE) {
                    val tx = fx + ca * d; val ty = fy + sa * d
                    if (circleHitsWall(tx, ty, 0.2f)) break
                    lx = tx; ly = ty
                    d += 0.25f
                }
                flasks.add(Flask(fx, fy, lx, ly, FLASK_FLY_TIME, kind))
                startSkillCd()  // v3.13：技能 CD 收口（疾风羁绊乘区在此现算）
                calmT = 0f
                floaters.add(FloatText(fx, fy - 0.9f, 0.9f, "${FLASK_NAMES[kind]}瓶！", FLASK_COLORS[kind], true))
                say("炼金瓶出手——${FLASK_NAMES[kind]}！")
                sfx("skill")
            }
            else -> { // 法师：陨星砸向最密集的怪群
                val pc = playerCell()
                var best: Monster? = null; var bestScore = -1
                for (m in monsters) {
                    if (m.roomCell != pc) continue
                    val c = monsters.count { it.roomCell == pc && hypot(it.fx - m.fx, it.fy - m.fy) <= 1.8f }
                    if (c > bestScore) { bestScore = c; best = m }
                }
                val target = best
                if (target == null) { say("附近没有敌人，陨星留着吧。"); return }
                meteors.add(Meteor(target.fx, target.fy, 0.45f))
                startSkillCd()  // v3.13：技能 CD 收口（疾风羁绊乘区在此现算）
                calmT = 0f
                say("陨星坠落！")
                sfx("skill")
            }
        }
    }

    /**
     * v1.14：疾风爆发期间，按玩家本帧实际位移在其身后生成程序化风线（静止/撞墙不生成）。
     * 生成只发生在此处（主循环移动之后），生命周期推进在 updateFx 的迭代里——与 zapFx
     * 同纪律：增删不与任何迭代同栈，无 CME 风险。技能结束（burstT<=0）即停发，
     * 已生成的风线在 updateFx 里自然消散。密度：每 0.045s 一条、存活 0.35–0.5s，
     * 同屏约十条，与既有金圈同色系（0xFFF5C542 在 GameView 绘制），不抢眼。
     */
    private fun spawnWindStreaks(dt: Float, prevFx: Float, prevFy: Float) {
        if (burstT <= 0f) { windSpawnT = 0f; return }
        val dx = fx - prevFx; val dy = fy - prevFy
        val dist = hypot(dx, dy)
        if (dist < 0.02f) return
        windSpawnT -= dt
        if (windSpawnT > 0f) return
        windSpawnT = 0.045f
        val mx = dx / dist; val my = dy / dist
        val back = 0.30f + rnd.nextFloat() * 0.25f       // 出生点在身后 0.30–0.55 格
        val side = (rnd.nextFloat() - 0.5f) * 0.55f      // 横向散布，避免一条直线太刻板
        val life = 0.35f + rnd.nextFloat() * 0.15f
        windStreaks.add(WindStreak(
            fx - mx * back - my * side, fy - my * back + mx * side,
            -mx * 1.1f, -my * 1.1f,                       // 向身后缓慢回漂
            atan2(my, mx) + (rnd.nextFloat() - 0.5f) * 0.5f,
            0.35f + rnd.nextFloat() * 0.25f, life, life))
        if (windStreaks.size > 60) windStreaks.removeAt(0)
    }

    private fun updateMeteors(dt: Float) {
        if (meteors.isEmpty()) return
        val done = ArrayList<Meteor>()
        for (mt in meteors) {
            mt.t -= dt
            if (mt.t <= 0f) {
                done.add(mt)
                // v4.8：法师专属·星陨强化——陨星伤害 +30%/层（落点瞬间现算）
                val dmg = (weaponHitDamage(weapon) * 2.5f *
                    (1f + MAGE_METEOR_MUL * talentCount(T_MAGE_METEOR)) * treeMul(TK_SKDMG)).toInt() + level * 2   // v4.83 星陨加冕
                shake = max(shake, 0.4f)
                spawnParticle(mt.fx, mt.fy, 0xFFFF8A3B.toInt(), 22, 4f)
                spawnParticle(mt.fx, mt.fy, 0xFFF5C542.toInt(), 12, 3f)
                spawnFx(FxSpecs.FX_METEOR, mt.fx, mt.fy)
                val victims = monsters.filter {
                    it.roomCell == playerCell() && hypot(it.fx - mt.fx, it.fy - mt.fy) <= 1.8f + it.radius
                }
                for (v in victims) damageMonster(v, dmg, atan2(v.fy - mt.fy, v.fx - mt.fx), 6f, weapon.crit, src = SRC_SKILL)   // v4.7：陨星归技能
            }
        }
        meteors.removeAll(done)
    }

    /**
     * v3.24：深渊法阵推进——与 updateMeteors 同构（遍历中只收集不改列表，CME 纪律）。
     * 圈只在布圈的守望者存活期间有效：Boss 被击杀/离场后残圈即刻消散（不跨房不跨层
     * 误伤）；爆发时玩家在圈内（半径 + 玩家半径）按布圈快照 atk×ABYSS_CIRCLE_MUL 结算，
     * damagePlayer 自带无敌帧/翻滚/圣盾口径，多圈重叠同帧只吃一发（无敌帧兜底）。
     */
    private fun updateAbyssCircles(dt: Float) {
        if (abyssCircles.isEmpty()) return
        if (monsters.none { it.type == M_ABYSS && it.hp > 0 }) { abyssCircles.clear(); return }
        val done = ArrayList<AbyssCircle>()
        for (c in abyssCircles) {
            c.t -= dt
            if (c.t <= 0f) {
                done.add(c)
                shake = max(shake, 0.25f)
                spawnParticle(c.fx, c.fy, 0xFF2EC4B6.toInt(), 16, 3.4f)
                spawnParticle(c.fx, c.fy, 0xFF0B3B4D.toInt(), 10, 2.6f)
                spawnFx(FxSpecs.FX_METEOR, c.fx, c.fy)
                if (hypot(fx - c.fx, fy - c.fy) <= ABYSS_CIRCLE_RADIUS + PLAYER_RADIUS) {
                    damagePlayer(max(1, (c.atk * ABYSS_CIRCLE_MUL).roundToInt()), null, "深渊法阵")
                }
            }
        }
        abyssCircles.removeAll(done)
    }

    /** v3.23：炼金瓶推进——计时到点在落点引爆（与 updateMeteors 同构；遍历中只收集不改列表）。 */
    private fun updateFlasks(dt: Float) {
        if (flasks.isEmpty()) return
        val done = ArrayList<Flask>()
        for (f in flasks) {
            f.t -= dt
            if (f.t <= 0f) { done.add(f); detonateFlask(f) }
        }
        flasks.removeAll(done)
    }

    /** v3.23：炼金瓶引爆——落点 FLASK_RADIUS 内（同房）AoE，全走现行元素结算：
     *  直伤经 damageMonster（击杀归玩家）；火焰附燃烧（burnT/burnDps 与天赋烈焰同式）、
     *  寒冰附减速（slowT 与寒霜同字段）、剧毒附中毒（poisonT/poisonDps 与毒弩同式，
     *  层数 1）。元素字段取 max 不叠乘（与武器附魔同口径）。 */
    private fun detonateFlask(f: Flask) {
        val base = weaponHitDamage(weapon)
        val mul = when (f.kind) { FLASK_FIRE -> FLASK_FIRE_MUL; FLASK_FROST -> FLASK_FROST_MUL; else -> FLASK_VENOM_MUL }
        // v4.8：炼金术士专属·瓶中乾坤——炼金瓶直伤 +30%/层（元素字段基准同式跟随 dmg）
        val dmg = max(1, (base * mul * (1f + ALCH_FLASK_MUL * talentCount(T_ALCH_FLASK)) * treeMul(TK_SKDMG)).toInt())   // v4.83 浓缩药剂/贤者之石
        shake = max(shake, 0.25f)
        spawnParticle(f.fx, f.fy, FLASK_COLORS[f.kind], 18, 3.2f)
        spawnFx(FxSpecs.FX_METEOR, f.fx, f.fy)
        val pc = playerCell()
        val victims = monsters.filter {
            it.roomCell == pc && hypot(it.fx - f.fx, it.fy - f.fy) <= FLASK_RADIUS + it.radius
        }
        for (v in victims) {
            when (f.kind) {
                FLASK_FIRE -> { v.burnT = max(v.burnT, FLASK_BURN_T); v.burnDps = max(v.burnDps, dmg * FLASK_BURN_FRAC) }
                FLASK_FROST -> v.slowT = max(v.slowT, FLASK_SLOW_T)
                else -> { v.poisonT = max(v.poisonT, FLASK_POISON_T); v.poisonDps = max(v.poisonDps, base * FLASK_POISON_FRAC) }
            }
            damageMonster(v, dmg, atan2(v.fy - f.fy, v.fx - f.fx), 5f, weapon.crit, src = SRC_SKILL)   // v4.7：炼金瓶归技能
        }
        if (victims.isNotEmpty()) sfx("hit")
    }

    private fun isCombatRoom(r: FloorRoom): Boolean =
        r.type == RT_COMBAT || r.type == RT_ELITE || r.type == RT_EXIT || r.type == RT_CHALLENGE ||
            r.type == RT_EVENT   // v4.5：挑战房进锁门/清房体系；v4.14：事件房同进——仅诅咒宝箱
                                 // 开箱后 cleared 置假 + 守卫在场才落锁，其余事件房 cleared 恒真不锁；
                                 // 残影试炼守卫在 cleared 房内，锁门/清房判定天然不触发（旧口径不变）

    private fun handleRollAndMove(dt: Float) {
        if (rollBufferT > 0f) {
            if (rollCdT <= 0f && rollT <= 0f && pendingEvent == EV_NONE) {   // v4.78 审查P1：弹窗期间缓冲翻滚不串触发，过期失效
                rollBufferT = 0f   // v4.78 就绪执行才消费，未就绪保留至缓冲过期
                val jm = hypot(joyX, joyY)
                if (jm > 0.25f) { rollDx = joyX / jm; rollDy = joyY / jm }
                else { rollDx = cos(faceAngle); rollDy = sin(faceAngle) }
                rollT = ROLL_TIME
                perfectDodgeThisRoll = false   // v4.58：新一滚重新武装完美闪避
                rollCdT = ROLL_CD * rollCdMul()   // v2.3：踏风步 −20%
                sfx("roll")
                faceAngle = atan2(rollDy, rollDx)
                spawnParticle(fx, fy, 0xFF9FD8FF.toInt(), 5, 1.6f)
            }
        }
        if (rollT > 0f) {
            rollT -= dt
            val step = ROLL_SPEED * dt
            val np = moveCircle(fx, fy, rollDx * step, rollDy * step, PLAYER_RADIUS)
            fx = np[0]; fy = np[1]
            spawnParticle(fx, fy, 0xFF6FB7FF.toInt(), 1, 0.9f)
            return
        }
        val jm = hypot(joyX, joyY)
        // v1.8.1：死区由 ControlsView 统一处理（14% + 死区外重缩放），这里只挡浮点噪声，
        // 不再叠加第二道 0.12 门槛（那会在重缩放后的向量上形成新的隐形死区）
        if (jm > 0.02f) {
            val cl = min(1f, jm)
            val vx = joyX / max(jm, 0.0001f) * playerSpeed() * cl
            val vy = joyY / max(jm, 0.0001f) * playerSpeed() * cl
            val np = moveCircle(fx, fy, vx * dt, vy * dt, PLAYER_RADIUS)
            fx = np[0]; fy = np[1]
            if (!attackHeld) faceAngle = atan2(joyY, joyX)
        }
        // 玩家地形伤害（翻滚中免疫；v4.68 熔岩同口径）
        val standing = tile(fx.toInt(), fy.toInt())
        if (standing == T_TERRAIN && !terrainHintShown) {
            terrainHintShown = true
            val th = currentTheme()
            say("🌋 ${TERRAIN_NAMES[th]}：${TERRAIN_DESC[th]}。")   // v4.68：首次踏上播报一次
        }
        // v4.68：密室空响提示（距未发现伪装墙 ≤2.5 格、每层一次；不标墙位）
        if (!secretFound && !secretHintShown && secretWallX >= 0 &&
            hypot(secretWallX + 0.5f - fx, secretWallY + 0.5f - fy) <= SECRET_HINT_DIST) {
            secretHintShown = true
            floaters.add(FloatText(fx, fy - 1.1f, 1.2f, "墙后有空响…", 0xFFF5C542.toInt(), true))
            say("附近墙壁有空响——也许能打碎。")
        }
        if ((standing == T_SPIKES || standing == T_POISON || isLavaTile(standing)) && rollT <= 0f) {
            hazardT += dt
            if (hazardT >= HAZARD_TICK) {
                hazardT = 0f
                hurtDirectly(when { standing == T_SPIKES -> 4; standing == T_POISON -> 3; else -> TERRAIN_LAVA_DMG },
                    when { standing == T_SPIKES -> "地刺陷阱"; standing == T_POISON -> "毒池"; else -> "熔岩" })
            }
        } else hazardT = 0f
    }

    /** v4.10：潜行怪当前是否隐身（显形计时耗尽且离玩家 >2.5 格）。GameView 绘制
     *  alpha 与血条/名签隐藏共用此判定，与 AI 显形口径同源。 */
    fun isCloaked(m: Monster): Boolean =
        m.type == M_STALKER && m.revealedT <= 0f && hypot(fx - m.fx, fy - m.fy) > STALKER_REVEAL_DIST

    /** v4.10：激光光束当前长度（格）：自发射器中心沿 laserPhase 步进至撞墙为止
     *  （柱子/墙能挡光束，躲柱后是预期战术；上限 9 格防穿门洞扫邻房）。 */
    fun laserBeamLen(): Float {
        if (!hasLaser) return 0f
        val ox = laserX + 0.5f; val oy = laserY + 0.5f
        val ux = cos(laserPhase); val uy = sin(laserPhase)
        var len = 0.3f
        while (len < 9f) {
            if (solidAt((ox + ux * (len + 0.2f)).toInt(), (oy + uy * (len + 0.2f)).toInt())) break
            len += 0.2f
        }
        return min(len, 9f)
    }

    /** v4.10：激光机关推进——相位匀速旋转；玩家同房且点到光束线段距离在半宽+
     *  玩家半径内时按 LASER_TICK 节拍走 hurtDirectly（不吃护甲/护盾药剂、圣盾
     *  免疫、翻滚免疫，与地刺同口径）。怪不吃激光（定案见字段注释）。 */
    private fun updateLaser(dt: Float) {
        if (!hasLaser) return
        laserPhase += laserDir * (6.2832f / LASER_PERIOD) * dt
        if (laserPhase > 6.2832f) laserPhase -= 6.2832f
        if (laserPhase < 0f) laserPhase += 6.2832f
        if (playerCell() != laserCell || rollT > 0f) { laserTickT = 0f; return }
        val ox = laserX + 0.5f; val oy = laserY + 0.5f
        val ux = cos(laserPhase); val uy = sin(laserPhase)
        val len = laserBeamLen()
        val t = ((fx - ox) * ux + (fy - oy) * uy).coerceIn(0f, len)
        val px = ox + ux * t; val py = oy + uy * t
        if (hypot(fx - px, fy - py) <= LASER_BEAM_HALF + PLAYER_RADIUS) {
            laserTickT += dt
            if (laserTickT >= LASER_TICK) {
                laserTickT = 0f
                hurtDirectly(LASER_DMG, "激光机关")
            }
        } else laserTickT = 0f
    }

    /** 不经无敌帧的地形伤害（仍可致死/触发复活币）。骑士圣盾期间同样免疫。
     *  v3.7：source 即死因描述（调用方拼好，如「地刺陷阱」「兽人战士（精英·荆棘）的荆棘反弹」），
     *  致死时写入 lethalSource 供 onPlayerDeath 定格死因。 */
    private fun hurtDirectly(dmg: Int, source: String) {
        if (state != STATE_PLAYING) return
        if (shieldT > 0f) return
        // v3.15 口径：护盾药剂（shieldHp）不吸收直伤——与护甲定值抵扣同口径（护甲同样
        // 只在 damagePlayer 里结算）；护盾只吸收经 damagePlayer 的攻击伤害。
        hp -= dmg
        statDmgTaken += dmg   // v3.20：直伤同样计入总承伤（无来源，不给受击方向）
        recordTaken(source, dmg)   // v4.41：承伤账本
        calmT = 0f
        if (feelFxOn) shake = max(shake, hurtShakeOf(dmg, maxHp))   // v4.7：直伤同分级震屏（旧版无震）
        if (dmg > 0) hurtFlashT = HURT_FLASH_TIME   // v4.28：直伤同给红闪（无方向、只有闪）
        sfx("hurt")
        floaters.add(FloatText(fx, fy - 0.75f, 0.7f, "-$dmg", 0xFFFF9E5E.toInt(), false))
        if (hp <= 0) { lethalSource = source; lethalDmg = dmg; onPlayerDeath() }
    }

    /** 复活清弹：子弹迭代中调用时只置标志，迭代结束后统一清（直接 removeAll 会 CME）。 */
    private fun clearEnemyProjectiles() {
        if (inProjectileLoop) clearEnemyProjectilesPending = true
        else projectiles.removeAll { !it.fromPlayer }
    }

    private fun onPlayerDeath() {
        if (reviveCoin) {
            reviveCoin = false
            hp = maxHp / 2
            invulnT = 2f
            clearEnemyProjectiles()
            shake = max(shake, 0.6f)
            floaters.add(FloatText(fx, fy - 1f, 1.2f, "复活币生效！", 0xFFF5C542.toInt(), true))
            spawnParticle(fx, fy, 0xFFF5C542.toInt(), 18, 3f)
            say("复活币碎裂，你以半血重新站了起来！")
            return
        }
        hp = 0
        state = STATE_DEAD
        // v3.7：死因定格——只在真死亡分支写（复活分支已在上方 return，复活不覆盖死因）
        deathCause = lethalSource
        deathDmg = lethalDmg
        deathFloor = floor
        dismissAlly(withFx = false) // v3.5：玩家真正死亡时盟友随契约消散（复活币复活不算死亡，盟友保留）
        dismissMerc() // v4.70：真死亡雇佣合同终止（复活不算死亡，雇佣兵保留）
        clearTurret()                 // v4.15：炮台随真死消散（复活币保留同盟友）
        shake = max(shake, 0.7f)
        say("你在地牢第 $floor 层倒下了……")
    }

    private fun nearestMonster(maxDist: Float): Monster? {
        var best: Monster? = null; var bestD = maxDist
        for (m in monsters) {
            if (m.roomCell != playerCell()) continue
            val d = hypot(m.fx - fx, m.fy - fy)
            if (d < bestD && lineOfSight(fx, fy, m.fx, m.fy)) { bestD = d; best = m }
        }
        return best
    }

    /** v4.66：武器近战射程（挥砍伤害与挡弹判定共用同一口径，防漂移）。 */
    fun meleeRangeOf(w: Weapon): Float = when (w.type) {
        WP_GREATSWORD -> 2.3f
        WP_SPEAR -> SPEAR_RANGE
        else -> MELEE_RANGE
    }

    /** v4.66：武器挥砍弧宽（含穿透芯/狂怒进化放大；挥砍与挡弹共用）。 */
    fun meleeArcOf(w: Weapon): Float {
        val arcBase = when (w.type) {
            WP_GREATSWORD -> 1.7f
            WP_SPEAR -> SPEAR_ARC
            else -> MELEE_ARC
        }
        var arc = if (w.hasMod(MOD_PIERCE)) arcBase * (1f + 0.4f * modBoost()) else arcBase
        if (w.evolved == 2 && w.type == WP_GREATSWORD) arc *= 1.6f
        if (w.evolved == 2 && w.type == WP_SPEAR) arc *= 1.8f
        return arc
    }

    private fun handleAttack(dt: Float) {
        val w = weapon
        if (w.type != WP_CHARGE) chargeT = 0f   // v3.25：换下蓄能重炮即清蓄力（防换武器后残蓄误发）
        // 激光法杖：持续光束，不走发弹逻辑
        if (w.type == WP_LASER) {
            if (attackActive() && energy > 0.5f) { // v4.36 预输入
                val target = nearestMonster(LASER_RANGE)
                if (target != null) {
                    faceAngle = atan2(target.fy - fy, target.fx - fx)
                    energy = max(0f, energy - LASER_DRAIN * w.energyMul * dt)
                    calmT = 0f
                    fireCd -= dt
                    beamT = 0.06f; beamX = target.fx; beamY = target.fy
                    if (fireCd <= 0f) {
                        // v3.11：觉醒激光跳伤间隔再 ×(1/1.3)（等效跳伤频率 +30%，与进化攻速乘区叠乘）
                        fireCd = WP_INTERVAL[WP_LASER] / effRateMul() * (if (w.evolved == 1) 1f / 1.3f else 1f)
                        sfx(weaponFireSfx(WP_LASER))   // v3.20：激光跳伤节拍即光束滋滋声（与命中音同点）
                        wearWeapon(w, 0.5f)   // v4.61：激光每 2 跳磨损 1（定值）
                        damageMonster(target, (weaponHitDamage(w) * (if (w.evolved == 2) 1.4f else 1f) * consumeSwapStrikeMul()).toInt(), faceAngle, 0.5f, w.crit)   // v4.66：切入一击吃激光首跳   // v4.4 狂怒激光：每跳 +40%（A 形态是频率 +30%）
                        if (w.split) {
                            val second = monsters.filter { it !== target && it.roomCell == playerCell() }
                                .minByOrNull { hypot(it.fx - fx, it.fy - fy) }
                            if (second != null && hypot(second.fx - fx, second.fy - fy) <= LASER_RANGE)
                                damageMonster(second, (weaponHitDamage(w) * 0.5f).toInt(), faceAngle, 0.3f, w.crit)
                        }
                    }
                }
            }
            return
        }
        // v3.25：蓄能重炮——按住蓄力、松手开火，专属路径（不走通用近战挥砍/自动发弹）
        if (w.type == WP_CHARGE) { handleChargeAttack(dt, w); return }
        if (!attackActive()) return // v4.36 预输入
        val target = nearestMonster(AIM_RANGE)
        if (target == null) {
            // v2.6：无目标空挥——面前有木桶/伪装墙时允许挥砍砸开（伪装墙的主动发现方式：
            // 贴墙按攻击即可，不必等战斗乱弹命中）。冷却/弧口径与实战近战挥砍一致；
            // 无可砸物时保持旧行为（不挥、不耗冷却、不耗能量）。
            val barrelInArc = barrels.any { it.alive &&
                hypot(it.x + 0.5f - fx, it.y + 0.5f - fy) <= meleeRangeOf(w) + 0.4f &&
                angleDiff(atan2(it.y + 0.5f - fy, it.x + 0.5f - fx), faceAngle) <= meleeArcOf(w) }   // v4.67 武器几何口径
            // v4.66：无目标空挥扩展挡弹——敌弹进入挥砍射程时按攻击空挥击落，
            // 自动面向最近来弹（评审团必测项：多方向来弹取最近一发定朝向）；
            // 木桶/伪装墙空挥优先旧口径不转向。空挥不消费切入一击。
            val parryTarget = if (canParryWith(w.type)) projectiles
                .filter { !it.fromPlayer &&
                    hypot(it.fx - fx, it.fy - fy) <= meleeRangeOf(w) + 0.14f }
                .minByOrNull { hypot(it.fx - fx, it.fy - fy) } else null
            if (swingCd <= 0f && (barrelInArc || fakeWallInArc(meleeRangeOf(w), meleeArcOf(w)) ||
                    parryTarget != null)) {
                wearWeapon(w)   // v4.61：空挥砸桶/伪装墙同样磨损
                swingCd = 0.36f / effRateMul()
                // v4.67 diff审查：挡弹转向只改 swingAngle 不改 faceAngle
                // （不劫持下一发远程方向/镜头）；砸桶/伪装墙走武器几何
                // swingRangeF/swingArcF 与挡弹/伤害同源（大剑/战矛不再缩水）
                swingT = 0.18f; parryThisSwing = 0
                swingAngle = if (!barrelInArc && parryTarget != null)
                    atan2(parryTarget.fy - fy, parryTarget.fx - fx) else faceAngle
                swingRangeF = meleeRangeOf(w); swingArcF = meleeArcOf(w)
                sfx("swing")
                breakBarrelsInArc(swingRangeF, swingArcF)
                breakFakeWallsInArc(swingRangeF, swingArcF)
                parryEnemyProjectiles()   // v4.66：挥砍瞬间即时判定
            }
            return
        }
        val dx = target.fx - fx; val dy = target.fy - fy
        val dist = hypot(dx, dy)
        faceAngle = atan2(dy, dx)
        // v1.12：战矛专属近战参数（长距窄弧）；月刃轮不走通用近战（必须发弹环绕，贴身也发）
        val meleeRange = meleeRangeOf(w)   // v4.66：收口助手（与挡弹同口径）
        // v4.66：大剑/战矛目标在射程外时原本无动作——敌弹贴身则改空挥挡弹
        if ((w.type == WP_GREATSWORD || w.type == WP_SPEAR) &&
            dist > meleeRange + target.radius && swingCd <= 0f) {
            val pt = projectiles.filter { !it.fromPlayer &&
                hypot(it.fx - fx, it.fy - fy) <= meleeRange + 0.14f }
                .minByOrNull { hypot(it.fx - fx, it.fy - fy) }
            if (pt != null) {
                wearWeapon(w)
                swingCd = WP_INTERVAL[w.type] / effRateMul()
                // v4.67：同上只改 swingAngle，不改 faceAngle
                swingT = 0.18f; swingAngle = atan2(pt.fy - fy, pt.fx - fx); parryThisSwing = 0
                swingRangeF = meleeRange; swingArcF = meleeArcOf(w)
                sfx(weaponFireSfx(w.type))
                parryEnemyProjectiles()
                return
            }
        }
        if (w.type != WP_MOONBLADE && dist <= meleeRange + target.radius) {
            val cd = (when (w.type) {
                WP_GREATSWORD -> WP_INTERVAL[WP_GREATSWORD]
                WP_SPEAR -> WP_INTERVAL[WP_SPEAR]
                else -> 0.36f
            }) / effRateMul()
            if (swingCd <= 0f) {
                wearWeapon(w)   // v4.61：近战挥砍磨损 1（多目标只计一次）
                swingCd = cd
                swingT = 0.18f; swingAngle = faceAngle; parryThisSwing = 0
                swingRangeF = meleeRange; swingArcF = meleeArcOf(w)   // v4.66：挡弹几何快照
                // v3.20：大剑/战矛挥砍用各自的武器音，其余武器贴身挥砍仍是通用挥击音
                if (w.type == WP_GREATSWORD || w.type == WP_SPEAR) sfx(weaponFireSfx(w.type))
                else sfx("swing")
                calmT = 0f
                val arc = meleeArcOf(w)   // v4.66：收口助手（穿透芯/狂怒放大口径不变）
                val mul = (if (w.type == WP_GREATSWORD || w.type == WP_SPEAR) 1f else 0.9f) *
                    (if (w.evolved == 2 && w.type == WP_GREATSWORD) 1.35f else 1f) *
                    (if (w.evolved == 2 && w.type == WP_SPEAR) 1.1f else 1f)
                val dmg = (weaponHitDamage(w) * mul * consumeSwapStrikeMul()).toInt() + 2   // v4.66：切入一击
                val kb = when (w.type) {
                    WP_GREATSWORD -> 13f
                    WP_SPEAR -> 9f
                    else -> 7f
                }
                val victims = ArrayList(monsters.filter {
                    it.roomCell == playerCell() &&
                        hypot(it.fx - fx, it.fy - fy) <= meleeRange + it.radius &&
                        angleDiff(atan2(it.fy - fy, it.fx - fx), faceAngle) <= arc
                })
                for (v in victims) damageMonster(v, dmg, faceAngle, kb, w.crit, w.type, weaponHitDamage(w))
                // v3.11：觉醒大剑——每次挥砍额外放出一道剑气（直线投射物，穿透飞行，
                // 伤害 = 本次武器伤害 ×0.6，无元素附带效果；handleAttack 不在投射物迭代内，直加安全）
                if (w.type == WP_GREATSWORD && w.evolved == 1) {
                    projectiles.add(Projectile(fx + cos(faceAngle) * 0.6f, fy + sin(faceAngle) * 0.6f,
                        cos(faceAngle) * WP_SPEED[WP_PISTOL], sin(faceAngle) * WP_SPEED[WP_PISTOL],
                        max(1, (weaponHitDamage(w) * 0.6f).toInt()), true, life = 1.1f,
                        pierce = 99, effect = -1, crit = w.crit))
                    spawnParticle(fx + cos(faceAngle) * 0.8f, fy + sin(faceAngle) * 0.8f, 0xFFBDEBFF.toInt(), 4, 2f)
                }
                // v3.11：觉醒战矛——突刺命中（victims 非空）时沿朝向小幅前冲 0.6 格，
                // 走 moveCircle 撞墙判定（不穿墙/不穿柱），冲完不改变朝向与冷却
                if (w.type == WP_SPEAR && w.evolved == 1 && victims.isNotEmpty()) {
                    val np = moveCircle(fx, fy, cos(faceAngle) * 0.6f, sin(faceAngle) * 0.6f, PLAYER_RADIUS)
                    fx = np[0]; fy = np[1]
                }
                // 挥砍也能砸木桶
                breakBarrelsInArc(meleeRange, arc)
                // v2.6：挥砍顺带砸伪装墙（战斗中流弹式发现）
                breakFakeWallsInArc(meleeRange, arc)
                parryEnemyProjectiles()   // v4.66：挥砍瞬间挡弹判定
            }
        } else if (w.type != WP_GREATSWORD && w.type != WP_SPEAR && fireCd <= 0f) {
            val cost = WP_COST[w.type] * w.energyMul
            if (energy < cost) { hintLowEnergy(); return }
            fireCd = WP_INTERVAL[w.type] / effRateMul()
            energy -= cost
            calmT = 0f
            wearWeapon(w, if (WP_INTERVAL[w.type] < 0.34f) 0.5f else 1f)   // v4.61：远程每发磨损，高速武器半耗
            fireProjectiles(w, target)
        }
    }

    /**
     * v3.25：蓄能重炮的蓄力/开火——按住 attackHeld 期间只蓄力（有目标时朝向跟随目标、
     * 无目标时用当前朝向，所以没怪也能朝面前开火砸桶/砸伪装墙，与其余远程武器「无目标
     * 不开火」的差异是本武器的定义性手感，图鉴已注明）；松手瞬间结算：能量在开火时才扣，
     * 能量不足或开火冷却中则本次蓄力作废。伤害倍率与穿透经 shotCharge* 一次性参数传给
     * fireProjectiles（其 WP_CHARGE 分支消费），发完由本函数复位。
     */
    /** v4.38 玩法: 能量不足哑火反馈——节流1.2s飘字+音效, 消除按住突然停火的失控感。 */
    private fun hintLowEnergy() {
        if (lowEnergyHintT > 0f) return
        lowEnergyHintT = 1.2f
        floaters.add(FloatText(fx, fy - 1.1f, 0.8f, "⚡ 能量不足", 0xFF9ED8FF.toInt(), true))
        sfx("click")
    }

    private fun handleChargeAttack(dt: Float, w: Weapon) {
        val target = nearestMonster(AIM_RANGE)
        if (attackHeld) {
            if (target != null) faceAngle = atan2(target.fy - fy, target.fx - fx)
            chargeT = min(CHARGE_TIME, chargeT + dt)
            return
        }
        if (chargeT <= 0f) return
        val frac = chargeT / CHARGE_TIME
        chargeT = 0f
        if (fireCd > 0f) return
        val cost = WP_COST[w.type] * w.energyMul
        if (energy < cost) { hintLowEnergy(); return }
        if (target != null) faceAngle = atan2(target.fy - fy, target.fx - fx)
        fireCd = WP_INTERVAL[w.type] / effRateMul()
        energy -= cost
        calmT = 0f
        wearWeapon(w)   // v4.61：蓄能松手开火磨损 1
        shotChargeFrac = frac
        shotChargeMul = 1f + frac * (CHARGE_DMG_MAX - 1f)
        fireProjectiles(w, target)
        shotChargeMul = 1f
        shotChargeFrac = 0f
    }

    private fun fireProjectiles(w: Weapon, target: Monster?) {
        sfx(weaponFireSfx(w.type))   // v3.20：每把武器自己的开火音（原全武器共用 swing）
        // v3.25：蓄力倍率只对蓄能重炮的松手开火非 1（其余武器恒 1.0、逐值不变）
        val baseDmg = (weaponHitDamage(w) * shotChargeMul * consumeSwapStrikeMul()).roundToInt()   // v4.66：切入一击进发射快照
        val ox = fx + cos(faceAngle) * 0.45f
        val oy = fy + sin(faceAngle) * 0.45f
        val spdMul = 1f + 0.08f * talentCount(T_POWER)
        val pierceT = talentCount(T_PIERCE) + (if (w.hasMod(MOD_PIERCE)) 1 else 0)   // v1.15：穿透芯
        val splitAll = w.split || hasTalent(T_SPLIT)
        val bounceT = talentCount(T_BOUNCE)
        fun mk(px: Float, py: Float, vx: Float, vy: Float, life: Float, pierce: Int, kind: Int = 0): Projectile {
            val pr = Projectile(px, py, vx, vy, baseDmg, true, life = life,
                pierce = pierce, effect = w.type, crit = w.crit, split = splitAll, kind = kind)
            pr.bounce = bounceT
            pr.srcType = w.type; pr.srcEvolved = w.evolved
            pr.srcSlayerMul = affixSlayerMul(w)
            pr.srcLeechRate = effModLeechRate(w) + effAffixLeechRate(w)
            return pr
        }
        when (w.type) {
            WP_SCATTER -> {
                // v3.11：觉醒散射弩弹丸 5 → 7（扇角步距略收，保持贴脸覆盖密度）
                val n = if (w.evolved == 1) 7 else 5
                repeat(n) { i ->
                    // v4.4 狂怒散射：束流——扇面步距收窄到 0.05、每丸 +30%（A 形态是弹丸 +2）
                    val a = faceAngle + (i - (n - 1) / 2f) * (when (w.evolved) { 1 -> 0.115f; 2 -> 0.05f; else -> 0.13f }) +
                        (rnd.nextFloat() - 0.5f) * 0.05f
                    val pr = mk(ox, oy, cos(a) * WP_SPEED[w.type] * spdMul,
                        sin(a) * WP_SPEED[w.type] * spdMul, 0.55f, pierceT)
                    if (w.evolved == 2) pr.dmg = max(1, (baseDmg * 1.3f).toInt())
                    projectiles.add(pr)
                }
            }
            WP_BOW -> {
                // v3.11：觉醒长弓双箭齐发——现行长弓穿透已是 99（实质无限穿透，「穿透 +2」
                // 无从叠加），专属效果改双箭：两箭沿垂直于朝向错开 ±0.22 格平行射出，各自全额伤害
                if (w.evolved == 2) {
                    // v4.4 狂怒长弓：巨箭单发 +80% 伤、弹速 +30%（A 形态是双箭齐发）
                    val pr = mk(ox, oy, cos(faceAngle) * WP_SPEED[w.type] * spdMul * 1.3f,
                        sin(faceAngle) * WP_SPEED[w.type] * spdMul * 1.3f, 1.6f, 99)
                    pr.dmg = max(1, (baseDmg * 1.8f).toInt())
                    projectiles.add(pr)
                } else if (w.evolved == 1) {
                    val px = -sin(faceAngle) * 0.22f; val py = cos(faceAngle) * 0.22f
                    for (s in intArrayOf(-1, 1)) {
                        projectiles.add(mk(ox + px * s, oy + py * s, cos(faceAngle) * WP_SPEED[w.type] * spdMul,
                            sin(faceAngle) * WP_SPEED[w.type] * spdMul, 1.6f, 99))
                    }
                } else {
                    projectiles.add(mk(ox, oy, cos(faceAngle) * WP_SPEED[w.type] * spdMul,
                        sin(faceAngle) * WP_SPEED[w.type] * spdMul, 1.6f, 99))
                }
            }
            WP_BOOMERANG -> {
                // v3.11：觉醒回旋镖双镖齐飞——两镖以 ±0.16 rad 错角同向掷出，各自走现行
                // kind=1 往返机制（去程 0.42s 后调头追玩家、hitIds 独立），不改环绕推进式
                if (w.evolved == 2) {
                    // v4.4 狂怒回旋镖：巨镖单镖 +70% 伤、飞行 2.2s（A 形态是双镖齐飞）
                    val pr = mk(ox, oy, cos(faceAngle) * WP_SPEED[w.type] * spdMul,
                        sin(faceAngle) * WP_SPEED[w.type] * spdMul, 2.2f, pierceT, kind = 1)
                    pr.dmg = max(1, (baseDmg * 1.7f).toInt())
                    projectiles.add(pr)
                } else if (w.evolved == 1) {
                    for (s in intArrayOf(-1, 1)) {
                        val a = faceAngle + s * 0.16f
                        projectiles.add(mk(ox, oy, cos(a) * WP_SPEED[w.type] * spdMul,
                            sin(a) * WP_SPEED[w.type] * spdMul, 1.6f, pierceT, kind = 1))
                    }
                } else {
                    projectiles.add(mk(ox, oy, cos(faceAngle) * WP_SPEED[w.type] * spdMul,
                        sin(faceAngle) * WP_SPEED[w.type] * spdMul, 1.6f, pierceT, kind = 1))
                }
            }
            WP_MOONBLADE -> {
                // v1.12 月刃轮：kind=2，速度不用（updateProjectiles 每帧按环绕角定位到玩家身边）
                val pr = mk(fx, fy, 0f, 0f, MOON_ORBIT_TIME, 99, kind = 2)
                pr.orbitA = faceAngle
                if (w.evolved == 2) pr.dmg = max(1, (baseDmg * 1.8f).toInt())   // v4.4 狂怒月刃：巨轮单轮 +80%（A 形态是双轮）
                projectiles.add(pr)
                // v3.11：觉醒月刃轮双轮——第二轮 orbitA 错相半圈（+π）同向环绕；
                // updateProjectiles 的环绕角速度是全局常量，反向环绕需改推进式，故取错相口径
                if (w.evolved == 1) {
                    val pr2 = mk(fx, fy, 0f, 0f, MOON_ORBIT_TIME, 99, kind = 2)
                    pr2.orbitA = faceAngle + Math.PI.toFloat()
                    projectiles.add(pr2)
                }
            }
            WP_BLAST -> {
                // v1.12 爆裂弩：kind=3，命中/撞墙/砸桶时在落点爆炸溅射
                val pr = mk(ox, oy, cos(faceAngle) * WP_SPEED[w.type] * spdMul,
                    sin(faceAngle) * WP_SPEED[w.type] * spdMul, 1.6f, pierceT, kind = 3)
                if (w.evolved == 1) pr.blastMul = 1.5f   // v3.11：觉醒爆裂弩爆炸半径 +50%（explodeAt 读此倍率）
                if (w.evolved == 2) {   // v4.4 狂怒爆裂：聚爆——半径不变，主目标 +10%、溅射升至 95%
                    pr.dmg = max(1, (baseDmg * 1.1f).toInt()); pr.blastSplash = 0.95f
                }
                projectiles.add(pr)
            }
            WP_PISTOL -> {
                val a = faceAngle + (rnd.nextFloat() - 0.5f) * 0.04f
                val pr0 = mk(ox, oy, cos(a) * WP_SPEED[w.type] * spdMul,
                    sin(a) * WP_SPEED[w.type] * spdMul, 1.6f, pierceT + if (w.evolved == 2) 1 else 0)
                if (w.evolved == 2) pr0.dmg = max(1, (baseDmg * 1.55f).toInt())   // v4.4 狂怒手枪：集中单发 +55%、穿透 +1（A 形态是连发）
                projectiles.add(pr0)
                // v3.11：觉醒手枪连发——同帧第二弹（角度微偏 +0.05，伤害 ×0.7）
                if (w.evolved == 1) {
                    val a2 = a + 0.05f
                    val p2 = mk(ox, oy, cos(a2) * WP_SPEED[w.type] * spdMul,
                        sin(a2) * WP_SPEED[w.type] * spdMul, 1.6f, pierceT)
                    p2.dmg = max(1, (baseDmg * 0.7f).toInt())
                    projectiles.add(p2)
                }
            }
            WP_CHARGE -> {
                // v3.25：蓄能重炮——单发重弹；满蓄力（frac ≥ 0.99）穿透全场，
                // 未满按天赋/改装穿透口径；觉醒 + 满蓄力 = 并列三发（中弹全额、侧弹 60%）
                val pierce = if (shotChargeFrac >= 0.99f || w.evolved == 2) 99 else pierceT   // v4.4 狂怒重炮：任意蓄力穿透全场
                if (w.evolved == 1 && shotChargeFrac >= 0.99f) {
                    val px = -sin(faceAngle) * 0.3f; val py = cos(faceAngle) * 0.3f
                    for ((s, mul) in listOf(0f to 1f, -1f to 0.6f, 1f to 0.6f)) {
                        val pr = mk(ox + px * s, oy + py * s, cos(faceAngle) * WP_SPEED[w.type] * spdMul,
                            sin(faceAngle) * WP_SPEED[w.type] * spdMul, 1.6f, pierce)
                        if (mul != 1f) pr.dmg = max(1, (baseDmg * mul).toInt())
                        projectiles.add(pr)
                    }
                } else {
                    val pr = mk(ox, oy, cos(faceAngle) * WP_SPEED[w.type] * spdMul,
                        sin(faceAngle) * WP_SPEED[w.type] * spdMul, 1.6f, pierce)
                    // v4.4 狂怒重炮：贯通炮满蓄单发 +90%（A 形态是并列三发）
                    if (w.evolved == 2 && shotChargeFrac >= 0.99f) pr.dmg = max(1, (baseDmg * 1.9f).toInt())
                    projectiles.add(pr)
                }
            }
            WP_HOMING -> {
                // v3.25：追踪蜂刺——kind=4，转向逻辑在 updateProjectiles；觉醒双刺齐发
                val a = faceAngle + (rnd.nextFloat() - 0.5f) * 0.04f
                val spdB = if (w.evolved == 2) 1.25f else 1f   // v4.4 狂怒蜂刺：猎杀刺单刺 +55% 伤、弹速 +25%（A 形态是双刺）
                val pr0 = mk(ox, oy, cos(a) * WP_SPEED[w.type] * spdMul * spdB,
                    sin(a) * WP_SPEED[w.type] * spdMul * spdB, 1.6f, pierceT, kind = 4)
                if (w.evolved == 2) pr0.dmg = max(1, (baseDmg * 1.55f).toInt())
                projectiles.add(pr0)
                if (w.evolved == 1) {
                    val a2 = a + 0.12f
                    val p2 = mk(ox, oy, cos(a2) * WP_SPEED[w.type] * spdMul,
                        sin(a2) * WP_SPEED[w.type] * spdMul, 1.6f, pierceT, kind = 4)
                    p2.dmg = max(1, (baseDmg * 0.7f).toInt())
                    projectiles.add(p2)
                }
            }
            else -> { // 冰杖 / 毒弩 / 雷电法杖
                val a = faceAngle + (rnd.nextFloat() - 0.5f) * 0.04f
                projectiles.add(mk(ox, oy, cos(a) * WP_SPEED[w.type] * spdMul,
                    sin(a) * WP_SPEED[w.type] * spdMul, 1.6f, pierceT))
            }
        }
    }

    private fun breakBarrelsInArc(range: Float, arc: Float) {
        for (b in barrels) {
            if (!b.alive) continue
            val bx = b.x + 0.5f; val by = b.y + 0.5f
            if (hypot(bx - fx, by - fy) <= range + 0.4f &&
                angleDiff(atan2(by - fy, bx - fx), faceAngle) <= arc) breakBarrel(b)
        }
    }

    private fun breakBarrel(b: Barrel, chainDepth: Int = 0) {
        if (!b.alive) return
        b.alive = false
        // v4.45 环境互动：爆裂桶（位置哈希定性约1/4，不耗随机流、读档同判）——
        // 炸伤半径内怪物（Boss半伤）、连锁引爆邻近爆裂桶上限2层、无掉落（与普通桶取舍）；
        // 不伤玩家（近战破桶是主动战术，不惩罚操作者）。
        if (EnvLogic.isBlastBarrel(b.x, b.y, floor)) {
            val cx = b.x + 0.5f; val cy = b.y + 0.5f
            spawnFx(FxSpecs.FX_EXPLOSION, cx, cy, worldW = 3.4f)
            spawnParticle(cx, cy, 0xFFFF8A3B.toInt(), 16, 3.2f)
            sfx("explosion")
            if (!blastHintShown) { blastHintShown = true; say("💥 爆裂桶！红圈木桶无掉落、但会爆炸伤怪——把怪引到桶边再打。") }
            val dmg = EnvLogic.blastDmg(floor)
            for (m in monsters.toList()) {
                if (hypot(m.fx - cx, m.fy - cy) > EnvLogic.BLAST_RADIUS + m.radius) continue
                val d = if (m.isBoss) max(1, dmg / 2) else dmg
                m.hp -= d; statDmgDealt += d; dmgBySrc[SRC_OTHER] += d; m.flashT = 0.12f
                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.7f, "-$d 爆", 0xFFFF8A3B.toInt(), true))
                if (m.hp <= 0) { envKills++; floaters.add(FloatText(m.fx, m.fy - m.radius - 0.95f - (envKills % 3) * 0.35f, 0.9f, "借地形！", 0xFFFFD84A.toInt(), true)); killMonster(m) }   // v4.45修复轮: 多杀飘字错峰防堆叠
            }
            if (chainDepth < 2) for (o in barrels.toList())
                if (o.alive && EnvLogic.isBlastBarrel(o.x, o.y, floor) &&
                    hypot(o.x - b.x.toFloat(), o.y - b.y.toFloat()) <= EnvLogic.BLAST_RADIUS) breakBarrel(o, chainDepth + 1)
            return
        }
        spawnParticle(b.x + 0.5f, b.y + 0.5f, 0xFFB08954.toInt(), 7, 2.2f)
        when (rnd.nextInt(100)) {
            in 0..24 -> items.add(Item(I_GOLD, b.x, b.y, 3 + rnd.nextInt(6), 0))
            in 25..39 -> items.add(Item(I_ENERGY, b.x, b.y, 30, 0))
            in 40..49 -> items.add(Item(I_HEART, b.x, b.y, 6, 0))
            // v4.9：药剂稀缺周木桶药水掉率减半（概率掉落才吃乘区；非该周恒出）
            in 50..56 -> if (weeklyPotionDropMul() >= 1f || rnd.nextFloat() < weeklyPotionDropMul())
                items.add(Item(I_POTION, b.x, b.y, 0, 0))
            else -> { /* 空桶 */ }
        }
    }

    private fun angleDiff(a: Float, b: Float): Float {
        var d = a - b
        while (d > Math.PI) d -= (2 * Math.PI).toFloat()
        while (d < -Math.PI) d += (2 * Math.PI).toFloat()
        return abs(d)
    }

    /**
     * v3.20：伤害飘字收口（damageMonster 结算完成后调用，纯表现层）。
     * 普通档：同怪 0.25 秒窗内的连续小伤害合并成一个累计数字（散射多丸/激光跳伤/
     * 连锁溅射不再糊屏），合并累计跨过重击线时就地升档（字号/颜色随档走）；
     * 重击/暴击/Boss 受击沿用旧口径独立成字（金字大号）。合并只改已生成飘字的
     * 文本与档位，不碰任何结算数值。
     */
    private fun addDamageFloater(m: Monster, dmg: Int, crit: Boolean, tier: Int,
                                   killed: Boolean = false) {
        // v4.81：致命一击不并入旧合并飘字（免 ☠ 标记被小字吞掉），独立成字
        if (tier == DMG_TIER_NORMAL && !killed) {
            val ex = floaters.firstOrNull {
                it.mergeId == m.id && it.tier == DMG_TIER_NORMAL && it.life > 0.45f
            }
            if (ex != null) {
                val total = (ex.text.toIntOrNull() ?: 0) + dmg
                ex.text = total.toString()
                ex.life = 0.7f; ex.maxLife = 0.7f   // v4.28：合并刷新并重弹一次
                ex.fy = m.fy - m.radius - 0.25f
                if (dmgTierOf(total, m.maxHp, false) == DMG_TIER_HEAVY) {
                    ex.tier = DMG_TIER_HEAVY
                    ex.color = if (m.isBoss) 0xFFFFD75E.toInt() else 0xFFFFB03A.toInt()
                    ex.big = true
                }
                return
            }
        }
        val color = when {
            crit -> 0xFFFFD75E.toInt()
            tier == DMG_TIER_HEAVY -> 0xFFFFB03A.toInt()
            m.isBoss -> 0xFFFFD75E.toInt()
            else -> 0xFFFFFFFF.toInt()
        }
        val f = FloatText(m.fx, m.fy - m.radius - 0.25f, if (killed) 0.95f else 0.7f,
            damageFloaterText(dmg, crit, killed), color,
            crit || tier == DMG_TIER_HEAVY || m.isBoss || killed, tier)
        if (tier == DMG_TIER_NORMAL) f.mergeId = m.id
        floaters.add(f)
    }

    fun damageMonster(m: Monster, rawDmg: Int, fromAngle: Float, kbPower: Float,
                      critChance: Int = 0, effectType: Int = -1, effectBase: Int = 0,
                      fromTalent: Boolean = false, src: Int = -1,
                      srcType: Int = -2, srcEvolved: Int = -1,
                      srcSlayerMul: Float = -1f, srcLeechRate: Float = -1f) {
        // v4.64：来源武器快照——srcType=-2 表示调用方未给快照（近战/技能等即时
        // 结算）按当前武器现算；投射物/分裂/溅射/连锁传发射快照，快切不改在途伤害。
        val snapType = if (srcType == -2) weapon.type else srcType
        val snapEvolved = if (srcEvolved < 0) weapon.evolved else srcEvolved
        fun snapEvoOn(t: Int) = snapType == t && snapEvolved == 1
        fun snapEvoBOn(t: Int) = snapType == t && snapEvolved == 2
        // v3.14：词条·屠戮——只认玩家武器直击（!fromTalent：连锁/溅射/盟友/荆棘反弹等衍生
        // 伤害不吃），对精英/Boss 在扣防前按当前武器词条乘区放大（与同函数内吸血读 weapon
        // 同口径：投射物飞行中换不了武器）。普通怪恒 ×1.0、数值不变。
        val slayerMul = if (!fromTalent && (m.elite || m.isBoss)) (if (srcSlayerMul >= 0f) srcSlayerMul else affixSlayerMul(weapon)) else 1f
        // v3.25：天赋·弑君者——只认玩家直击对 Boss 的独立乘区（与屠戮并列连乘；精英不吃）
        val bossHunterMul = if (!fromTalent && m.isBoss && hasTalent(T_BOSSHUNTER)) 1f + BOSSHUNTER_DMG else 1f
        // v4.8：刺客专属·先手——只认玩家直击对满血目标的独立乘区（衍生伤害不吃，同弑君者口径）
        val firstStrikeMul = if (!fromTalent && m.hp >= m.maxHp)
            1f + ASSA_FIRST_MUL * talentCount(T_ASSA_FIRST) else 1f
        m.hurtAgoT = 0f   // v3.25：受击即刷新脱战计时（含被护盾全额吸收的命中；再生词缀读它）
        // v4.10：潜行怪受击显形（护盾全额吸收也算被摸到，同 hurtAgoT 口径）
        if (m.type == M_STALKER) m.revealedT = max(m.revealedT, STALKER_REVEAL_ON_HIT)
        // v4.4 狂怒冰杖·极寒：命中已减速目标时伤害 +30%（A 形态是概率冻结+碎冰）
        val iceBMul = if (effectType == WP_ICE && snapEvoBOn(WP_ICE) && m.slowT > 0f) 1.3f else 1f
        // v4.57：伤害浮动改百分比（代码审查顺延项）——旧扣防后固定 +0..2 与伤害量
        // 脱节（小伤相对浮动大、大伤无浮动）；新 ±5% 前置乘区后、扣防前，
        // +1 保留旧均值补偿（评审团 4/5 定案：不保均值则小伤均值 -16.7% 超帽）。
        // 仍 combatRnd 1 次/击，不碰 genRnd 生成流。公式收口 BalanceLogic 纯函数。
        // v4.78 反击窗：首个武器直击 ×1.10 并消费（衍生/技能不吃不消费，单项≤15%披露）
        val counterMul = if (PlayLogic.counterApplies(counterT, fromTalent, src)) {
            counterT = 0f
            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.85f, 0.8f, "反击！", 0xFF9FD8FF.toInt(), true))
            PlayLogic.COUNTER_DMG_MUL
        } else 1f
        // v4.80：专属机制——本角色武器直击计数（衍生/技能不计），满 SIG_EVERY 触发
        // 重击乘区并在扣血后落状态效果（applySignature）。计数确定性、不掷随机。
        val sigTrigger = if (!fromTalent && (src == -1 || src == SRC_WEAPON) &&
            weaponAllowedFor(character, snapType)) {
            sigHitCount++
            if (sigHitCount >= SIG_EVERY[character]) { sigHitCount = 0; true } else false
        } else false
        val sigMul = if (sigTrigger) SIG_MUL[character] else 1f
        var dmg = BalanceLogic.damageAfterFloat(
            rawDmg * slayerMul * bossHunterMul * firstStrikeMul * iceBMul * counterMul * sigMul, m.def, rnd.nextFloat())
        // 盾卫：正面命中只吃 30%（来袭方向与怪朝向相对即正面）；绕后/侧面全额
        if (m.type == M_SHIELD && angleDiff(fromAngle, m.faceAngle + Math.PI.toFloat()) <= 1.0f) {
            dmg = max(1, (dmg * 0.3f).toInt())
            if (m.blockFxCd <= 0f) {
                m.blockFxCd = 0.4f
                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.55f, "格挡", 0xFF9FD8FF.toInt(), false))
                spawnParticle(m.fx, m.fy, 0xFF9FD8FF.toInt(), 2, 1.6f)
            }
        }
        // v4.54 重甲词缀：正面受击减伤 15%（锥角与盾卫同口径 1.0rad；盾卫型精英
        // 两层连乘 0.3×0.85 已披露。飘字借 blockFxCd 节流，只写标量/飘字安全）
        if (m.affixes and (1 shl AFX_ARMOR) != 0 &&
            angleDiff(fromAngle, m.faceAngle + Math.PI.toFloat()) <= 1.0f) {
            dmg = max(1, (dmg * ARMOR_FRONT_MUL).toInt())
            if (m.blockFxCd <= 0f) {
                m.blockFxCd = 0.4f
                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.55f, "重甲", 0xFFC9B8FF.toInt(), false))
            }
        }
        // 冲锋兽眩晕（撞墙）时受伤 +50%
        if (m.type == M_CHARGER && m.mode == 3) dmg = (dmg * 1.5f).toInt()
        if (m.type == M_ABYSS && m.mode == 3) dmg = (dmg * 1.5f).toInt()   // v3.24：深渊守望者撞墙眩晕同口径 +50%
        // 碎冰：冻结中的敌人受击伤害大增并立刻解冻
        if (m.freezeT > 0f) {
            val shatterMul = if (hasTalent(T_SHATTER)) 2.2f else 1.5f
            dmg = (dmg * shatterMul).toInt()
            m.freezeT = 0f
            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.5f, 0.7f, "碎冰！", 0xFFBDEBFF.toInt(), true))
            spawnParticle(m.fx, m.fy, 0xFFBDEBFF.toInt(), 8, 2.6f)
        }
        var crit = false
        val effCrit = effCritChance(critChance)
        if (effCrit > 0f && rnd.nextFloat() * 100f < effCrit) {   // v2.1：Float 掷点（慧眼小数加项）
            // v4.8：游侠专属·鹰眼暴伤加项 +0.25/层，与暴击强化/熔火/狂战同为倍率加项并列
            dmg = (dmg * (1.8f + 0.4f * talentCount(T_CRITDMG) + RANGER_EYE_CRITDMG * talentCount(T_RANGER_EYE) +
                setCritDmgAdd() + bondCritDmgAdd())).toInt(); crit = true   // v2.8：熔火 4 件暴伤 +0.25 并入倍率加项；v3.13：狂战羁绊 +0.30 同为加项、并列不互斥
        }
        // 精英护盾词缀：先扣护盾
        if (m.shieldHp > 0) {
            val absorbed = min(m.shieldHp, dmg)
            m.shieldHp -= absorbed
            dmg -= absorbed
            if (m.blockFxCd <= 0f) {
                m.blockFxCd = 0.4f
                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.55f, "护盾 -$absorbed", 0xFF7FE3FF.toInt(), false))
            }
            if (dmg <= 0) { m.flashT = 0.09f; return }
        }
        m.hp -= dmg
        if (crit) { hitStop(HIT_STOP_CRIT); pulseHaptic(A11yLogic.HAPTIC_CRIT) }  // v4.47   // v2.2：暴击停顿 0.05s（护盾全额吸收的落空暴击不触发；只写标量截止时刻，投射物迭代中调用安全）
        // v1.15：吸血核心——按护盾吸收后的实际伤害入池；只累加不直接改 hp，
        // update 里每 0.1s 最多结算一次（散射弩一发多命中也不会瞬间回满）。
        // 此处可能在投射物迭代中，只动标量池、不碰任何集合，守 v1.7.8 CME 纪律。
        if (dmg > 0) leechPool += dmg * (if (srcLeechRate >= 0f) srcLeechRate else effModLeechRate(weapon) + effAffixLeechRate(weapon))   // v2.3：经 effMod* 助手（含改装大师放大；无吸血核心时为 0）；v3.14：词条·汲血同路相加（无词条恒 0）
        // v1.8：Boss 半血台词（一次性，日志浮条不打断战斗；v3.17：回声分身不播本体台词）
        if (m.isBoss && !m.isEcho && !m.halfLineShown && m.hp in 1..m.maxHp / 2) {
            m.halfLineShown = true
            say(StoryText.bossLine(m.type, 1))
        }
        // v2.4：Boss 狂暴（血量首次 ≤50% 且未死时一次性触发：提速 + 召唤 + 台词 + 屏震）
        if (m.isBoss && !m.enraged && m.hp in 1..m.maxHp / 2) triggerEnrage(m)
        // v3.20：战斗统计（总输出/最高单次，按护盾吸收后的实际伤害计，溢出计入）与
        // 分级反馈——音效按档分 hit/hitheavy/crit，飘字走 addDamageFloater 收口
        statDmgDealt += dmg
        // v4.7：构成归属——显式 src 优先，未标记者按 fromTalent 推导（衍生=天赋、直击=武器）
        val resolvedSrc = if (src in SRC_NAMES.indices) src else if (fromTalent) SRC_TALENT else SRC_WEAPON
        dmgBySrc[resolvedSrc] += dmg
        if (dmg > statMaxHit) statMaxHit = dmg
        val tier = dmgTierOf(dmg, m.maxHp, crit)
        // v4.7：重击档命中短顿帧（暴击已在上方走 HIT_STOP_CRIT，此处只补非暴击重击；
        // 含对 Boss 的重击。计时挑战倒计时走模拟 dt、与怪同冻，不产生时间优势）
        if (!crit && tier == DMG_TIER_HEAVY) hitStop(HIT_STOP_HEAVY)
        sfx(if (crit) "crit" else if (tier == DMG_TIER_HEAVY) "hitheavy" else "hit")
        spawnFx(if (crit) FxSpecs.FX_CRIT else FxSpecs.FX_HIT, m.fx, m.fy, flip = cos(fromAngle) < 0f)
        // v4.28：闪白按档拉长（普通 0.14/重击暴击 0.20）+ 沿命中方向爆散，
        // 旧版 0.09s 圆罩+3 粒无方向，截图与实机都读不出「打中了」
        m.flashT = if (crit || tier == DMG_TIER_HEAVY) HIT_FLASH_CRIT else HIT_FLASH_TIME
        m.kbx += cos(fromAngle) * kbPower
        m.kby += sin(fromAngle) * kbPower
        addDamageFloater(m, dmg, crit, tier, killed = m.hp <= 0)
        // v4.81：专属机制音色层（致命触发也响——applySignature 只在目标存活时落
        // 状态效果，音效在此与命中音同点叠播，每角色固定音色+变调）
        if (sigTrigger) sfx(AudioLogic.signatureSfx(character), AudioLogic.signatureRate(character))
        spawnBurst(m.fx, m.fy, fromAngle,
            if (crit) 0xFFFFD75E.toInt() else MON_COLORS[m.type],
            when { crit -> 12; tier == DMG_TIER_HEAVY -> 8; else -> 5 },
            if (crit) 4.2f else 3.2f)
        // 武器附带效果（冰缓 / 毒伤 / v1.12 雷电法杖电弧跳跃），effectBase 为本次命中基准伤害
        when (effectType) {
            WP_ICE -> {
                m.slowT = max(m.slowT, if (snapEvoBOn(WP_ICE)) 2.6f else 1.6f)   // v4.4 狂怒冰杖减速更久
                // v3.11：觉醒冰杖——命中 25% 冻结 0.8s（复用现行 freezeT 定身：冻结中
                // 不动、受击走碎冰加伤并解冻，与天赋寒霜叠层共用同一字段不另起系统）
                if (snapEvoOn(WP_ICE) && m.freezeT <= 0f && rnd.nextFloat() < 0.25f) {
                    m.freezeT = 0.8f
                    floaters.add(FloatText(m.fx, m.fy - m.radius - 0.5f, 0.7f, "冻结！", 0xFFBDEBFF.toInt(), true))
                    spawnParticle(m.fx, m.fy, 0xFFBDEBFF.toInt(), 6, 2f)
                }
            }
            WP_POISON -> {
                // v3.11：武器毒按层计（poisonLayers，与天赋叠毒分开）：普通毒弩封顶 1 层
                //（与旧口径逐值一致），觉醒毒弩 2 层，层数线性放大毒伤基准
                val cap = if (snapEvoOn(WP_POISON)) 2 else 1
                m.poisonLayers = min(cap, m.poisonLayers + 1)
                // v4.4 狂怒毒弩·猛毒：单层毒伤 +90%、毒效 4.5s（A 形态是叠 2 层）
                m.poisonT = if (snapEvoBOn(WP_POISON)) 4.5f else 3f
                m.poisonDps = max(m.poisonDps, effectBase * 0.45f * m.poisonLayers *
                    if (snapEvoBOn(WP_POISON)) 1.9f else 1f)
            }
            WP_THUNDER -> staffChain(m, effectBase, fromAngle, snapType, snapEvolved)
        }
        // 天赋元素附魔（连锁闪电的二次伤害不再触发，避免无限连锁）
        if (!fromTalent) applyTalentEffects(m, dmg, fromAngle)
        if (sigTrigger && m.hp > 0) applySignature(m, dmg, fromAngle)   // v4.80 专属状态效果
        // 荆棘词缀：反弹 20%（节流 0.5s，圣盾可挡）
        if (!fromTalent && m.affixes and (1 shl AFX_THORNS) != 0 && m.thornsCd <= 0f && state == STATE_PLAYING) {
            m.thornsCd = 0.5f
            val reflect = max(1, (dmg * 0.2f).toInt())
            floaters.add(FloatText(fx, fy - 0.95f, 0.6f, "荆棘 -$reflect", 0xFFFF9E5E.toInt(), false))
            hurtDirectly(reflect, "${monsterLabel(m)}的荆棘反弹")   // v3.7：死因带反弹来源怪
        }
        // v4.14：传送词缀——实际扣血且未致死时 25% 闪现到玩家身后（护盾全额吸收在
        // 上方已 return、不触发；致死一击不闪，复生拦截在 killMonster 入口另行处理）。
        // 只改怪自身坐标/冷却，投射物迭代中调用安全（同 blink 口径）。
        if (m.hp > 0 && m.affixes and (1 shl AFX_TELEPORT) != 0 && m.teleportCd <= 0f &&
            state == STATE_PLAYING && rnd.nextFloat() < TELEPORT_CHANCE) {
            tryTeleportBehind(m)
        }
        // v4.13：熟练归属——致死来源为武器（含链/溅射等武器衍生）记当时主武器型；
        // 技能/天赋/宠物/盟友致死不记（resolvedSrc 与伤害构成同一归属口径）
        if (m.hp <= 0) killMonster(m, if (resolvedSrc == SRC_WEAPON) snapType else -1)   // v4.64 熟练归发射武器
    }

    /**
     * v4.80：专属机制状态效果（重击乘区已在 damageMonster 结算，此处只落形态差异：
     * 击退护盾/减速/连锁/流血/冻结延盟/点燃/回能——每角色一种可感知形态）。
     * 连锁二次伤害 fromTalent=true 不再计数触发，防递归；只写目标字段/标量池，
     * 投射物迭代中调用安全（同 applyTalentEffects 口径）。
     */
    private fun applySignature(m: Monster, dmg: Int, fromAngle: Float) {
        floaters.add(FloatText(m.fx, m.fy - m.radius - 0.85f, 0.85f,
            "✦${SIG_NAMES[character]}", 0xFFF5C542.toInt(), true))
        when (character) {
            CHAR_KNIGHT -> { m.kbx += cos(fromAngle) * 3f; m.kby += sin(fromAngle) * 3f
                shieldHp = max(shieldHp, 2) }
            CHAR_RANGER -> m.slowT = max(m.slowT, 1.2f)
            CHAR_MAGE -> {
                val other = monsters.filter { it !== m && it.hp > 0 &&
                    hypot(it.fx - m.fx, it.fy - m.fy) <= 2.6f }
                    .minByOrNull { hypot(it.fx - m.fx, it.fy - m.fy) }
                if (other != null) damageMonster(other, max(1, (dmg * 0.30f).toInt()),
                    fromAngle, 1f, 0, fromTalent = true)
                else energy = min(MAX_ENERGY, energy + 4f)
            }
            CHAR_ASSASSIN -> { m.poisonT = max(m.poisonT, 2.5f)
                m.poisonDps = max(m.poisonDps, dmg * 0.18f) }
            CHAR_SUMMONER -> { if (m.freezeT <= 0f) m.freezeT = 0.6f
                if (ally != null) allyT += 1f }
            CHAR_ALCHEMIST -> { m.burnT = max(m.burnT, 2.5f)
                m.burnDps = max(m.burnDps, dmg * 0.20f) }
            CHAR_MECHANIC -> energy = min(MAX_ENERGY, energy + 6f)
        }
        spawnParticle(m.fx, m.fy, 0xFFF5C542.toInt(), 8, 2.6f)
    }

    /** v4.69：Boss 当前阶段（血量推导，结算口径；bossPhase 字段只是预警标记）。 */
    fun bossPhaseNow(m: Monster): Int = bossPhaseOf(m.hp, m.maxHp, difficulty)

    /** v4.69：环形弹幕一轮（起始角走战斗流掷点，不碰生成流；单发伤 ×0.8、
     *  弹速 3.6，密度换单发与可读性，数值逐项披露于 ROADMAP）。 */
    private fun bossRing(m: Monster, n: Int) {
        val dmg = max(1, (m.atk * BOSS_BARRAGE_DMG_MUL).roundToInt())
        val a0 = rnd.nextFloat() * (2 * Math.PI).toFloat()
        for (i in 0 until n) {
            val a = a0 + i * (2 * Math.PI).toFloat() / n
            projectiles.add(Projectile(m.fx, m.fy, cos(a) * BOSS_RING_SPEED,
                sin(a) * BOSS_RING_SPEED, dmg, false).apply { ownerId = m.id })
        }
        spawnParticle(m.fx, m.fy, 0xFFFF8A3B.toInt(), 10, 2.6f)
    }

    /**
     * v4.69：Boss 阶段转换（血量首次跌破 70/40% 门槛，简单档 60/30；每阶段
     * 一次，bossPhase 标记防重播且入存档）。转换给玩家可读窗口：0.8 秒蓄势
     * 停顿（不移动不开火、玩家可打不无敌——奖励压制不打断爆发）+ 清掉 6 格
     * 内敌弹 + 浮字/播报/音效/脉冲环。蓄势期间不触发下一阶段（阶段锁，
     * 清单轮 DeepSeek）：高爆发连穿双门槛时蓄势结束后逐段补播，不跳变。
     * 跳劈腾空/深渊冲锋中不触发（帧检处延后到招式收尾），防状态机打架。
     */
    private fun triggerBossPhase(m: Monster, phase: Int) {
        m.bossPhase = phase
        m.bossPattern = 0          // 循环位清零（清单轮 MiMo：新阶段从扇形起手可读）
        m.spiralLeft = 0
        m.phaseShiftT = BOSS_PHASE_SHIFT_TIME
        if (m.type == M_ABYSS) m.ringCd = min(m.ringCd, 1.5f)
        // 清弹喘息：只清敌弹（含追踪弹），玩家弹/宠物弹不动
        projectiles.removeAll { !it.fromPlayer &&
            hypot(it.fx - m.fx, it.fy - m.fy) <= BOSS_PHASE_CLEAR_R }
        bossPhaseT = BOSS_PHASE_TIME; bossPhaseX = m.fx; bossPhaseY = m.fy
        sfx("boss")
        pulseHaptic(A11yLogic.HAPTIC_BOSS)
        shake = max(shake, 0.35f)
        spawnParticle(m.fx, m.fy, 0xFFFF8A3B.toInt(), 18, 3.4f)
        val pattern = when {
            m.type == M_ABYSS -> if (phase == 1) "裂渊环射" else "环射加密"
            phase == 1 -> "扇形与环形交替"
            m.type == M_DEMON -> "螺旋弹幕+追踪弹"
            else -> "螺旋弹幕"
        }
        floaters.add(FloatText(m.fx, m.fy - m.radius - 0.5f, 1.2f,
            "${BOSS_PHASE_NAMES[phase]}·$pattern！", 0xFFFF8A3B.toInt(), true))
        say("${m.name} 进入${BOSS_PHASE_NAMES[phase]}——$pattern，小心走位！")
    }

    /**
     * v2.4：Boss 狂暴触发（一次性，enraged 标志防重复；回血不重置——祭司奶不到 Boss、
     * 玩家也无回 Boss 血的路径，标志只置位不清零）。效果：移速 ×1.2 与扇形弹间隔 ×0.7
     * 在 updateMonsters 的结算点读标志生效；此处做一次性事件——召唤 2 只当前层普通
     * 小怪 + 狂暴台词（say 浮条）+ 屏震 + 登场级震地特效，精灵在 GameView 按 enraged
     * 叠红色描边/罩色。召唤走现有召唤路径同款写法（makeMonster + monsters.add）：
     * 本函数只从 damageMonster 与 updateMonsters 的 snapshot 迭代里调用，两处都不直接
     * 迭代 monsters 本体（与 eliteSplit 的增删口径一致），守 v1.7.8 CME 纪律。
     * enraged 入存档，读档恢复后不会二次召唤。
     */
    private fun triggerEnrage(m: Monster) {
        if (!m.isBoss || m.isEcho || m.enraged || m.hp <= 0) return
        // v4.28：Boss 阶段脉冲环（半血/狂暴瞬间扩散红环，阶段转换一眼可读）
        bossPhaseT = BOSS_PHASE_TIME; bossPhaseX = m.fx; bossPhaseY = m.fy   // v3.17：回声分身永不狂暴（双保险，调用点已拦）
        m.enraged = true
        // v3.17：二阶段招式解锁——食人魔跳劈进入首跳倒计时；魔王在召小怪之外额外唤出回声分身
        if (m.type == M_OGRE) m.leapCd = LEAP_FIRST_DELAY
        // v3.24：深渊守望者狂暴解锁——冲锋/法阵冷却即刻压短进入密节拍（二段连冲与
        // 4 圈法阵在 AI 分支按 m.enraged 现读，此处只负责把首次节奏提前）
        if (m.type == M_ABYSS) { m.abyssChargeCd = min(m.abyssChargeCd, 1.2f); m.abyssCircleCd = min(m.abyssCircleCd, 1f) }
        sfx("boss")
        pulseHaptic(A11yLogic.HAPTIC_BOSS)  // v4.47
        shake = max(shake, 0.5f)
        spawnFx(FxSpecs.FX_SLAM, m.fx, m.fy)
        spawnParticle(m.fx, m.fy, 0xFFE03B3B.toInt(), 16, 3.2f)
        say(StoryText.bossLine(m.type, 3))   // v2.4：狂暴台词（BOSS_LINES 第 4 条）
        val room = roomByCell(m.roomCell)
        val pool = intArrayOf(M_GOBLIN, M_SKELETON, M_ORC)
        repeat(ENRAGE_SUMMONS) {
            val type = pool[rnd.nextInt(pool.size)]
            val spot = if (room != null) randomFreeTileInRoom(room) else null
            val s = if (spot != null) {
                makeMonster(type, spot % W + 0.5f, spot / W + 0.5f, false)
            } else {
                // 房间无空位时退回精英分裂同款贴身偏移落点
                val a = rnd.nextFloat() * (2 * Math.PI).toFloat()
                makeMonster(type,
                    (m.fx + cos(a) * 1.1f).coerceIn(0.6f, W - 0.6f),
                    (m.fy + sin(a) * 1.1f).coerceIn(0.6f, H - 0.6f), false)
            }
            s.roomCell = m.roomCell
            monsters.add(s)
            spawnParticle(s.fx, s.fy, 0xFFE03B3B.toInt(), 8, 2.2f)
        }
        if (m.type == M_DEMON) summonEcho(m)   // v3.17：魔王狂暴额外唤出回声分身（分身存活时 summonEcho 自行跳过）
        say("${m.name} 狂暴了！小心它的攻势变快。")
    }

    /**
     * v3.17：魔王回声分身召唤——同模型弱化体（生命 = 本体上限 ×0.25、攻击 ×0.6，
     * 扇形弹 3 发且更疏，见 updateMonsters 的 Boss 分支），半透明 + 青色描边在
     * GameView 按 isEcho 绘制。分身存活时不重召（本体侧 echoCd 循环在 updateMonsters）。
     * 无掉落/无经验/无击杀计数在 killMonster 的 isEcho 拦截段收口；图鉴遭遇标记走
     * monsterSeenHook 按房间触发、与击杀无关，分身照常记「遭遇过魔王」。
     * 本函数从 triggerEnrage（damageMonster / 帧检）与 updateMonsters 的 snapshot
     * 迭代里调用，只往 monsters 追加、不迭代本体，守 v1.7.8 CME 纪律。
     */
    private fun summonEcho(m: Monster) {
        if (m.type != M_DEMON || m.isEcho) return
        if (monsters.any { it.isEcho && it.hp > 0 }) return
        val room = roomByCell(m.roomCell)
        val spot = if (room != null) randomFreeTileInRoom(room) else null
        val ex: Float; val ey: Float
        if (spot != null) { ex = spot % W + 0.5f; ey = spot / W + 0.5f }
        else {
            val a = rnd.nextFloat() * (2 * Math.PI).toFloat()
            ex = (m.fx + cos(a) * 1.6f).coerceIn(0.6f, W - 0.6f)
            ey = (m.fy + sin(a) * 1.6f).coerceIn(0.6f, H - 0.6f)
        }
        val echo = makeMonster(M_DEMON, ex, ey, false)
        echo.isEcho = true
        echo.maxHp = max(1, (m.maxHp * ECHO_HP_FRAC).toInt())
        echo.hp = echo.maxHp
        echo.atk = max(1, (m.atk * ECHO_ATK_MUL).toInt())
        echo.xp = 0; echo.gold = 0
        echo.roomCell = m.roomCell
        monsters.add(echo)
        spawnParticle(echo.fx, echo.fy, 0xFF7FE3FF.toInt(), 14, 2.6f)
        floaters.add(FloatText(echo.fx, echo.fy - echo.radius - 0.5f, 0.9f, "回声分身！", 0xFF7FE3FF.toInt(), true))
        say("魔王唤出了自己的回声——先碎回声，还是先斩本体？")
    }

    /**
     * v3.17：食人魔跳劈状态机（仅狂暴后解锁）。返回 true = 本帧被跳劈流程占用
     * （跳过常规移动与扇形弹）。阶段：0 待机（冷却递减，距离窗内锁定落点）→
     * 1 预警 0.8s（本体原地蓄势、落点红圈在 GameView 绘制；预警中被击杀则整招
     * 随怪移除自然取消）→ 2 腾空 0.45s（fx/fy 沿起跳点→落点线性插值，位置真实
     * 移动——远程与近战都可命中，绘制升空偏移在 GameView 按阶段补）→ 落地结算
     * （半径内 damagePlayer ×1.5、死因「跳劈」+ FX_SLAM + 震屏）→ 3 硬直 0.6s。
     * 落点 = 触发瞬间玩家所在格中心；该格不可站立（墙/柱）时螺旋找最近可站立格。
     */
    private fun updateOgreLeap(m: Monster, dt: Float, dist: Float): Boolean {
        when (m.leapPhase) {
            1 -> {
                m.leapT -= dt
                if (m.leapT <= 0f) {
                    m.leapPhase = 2
                    m.leapT = LEAP_AIR_TIME
                    m.leapFromX = m.fx; m.leapFromY = m.fy
                }
                return true
            }
            2 -> {
                m.leapT -= dt
                val k = (1f - (m.leapT / LEAP_AIR_TIME).coerceIn(0f, 1f))
                m.fx = m.leapFromX + (m.leapX - m.leapFromX) * k
                m.fy = m.leapFromY + (m.leapY - m.leapFromY) * k
                if (m.leapT <= 0f) {
                    m.fx = m.leapX; m.fy = m.leapY
                    m.leapPhase = 3
                    m.leapT = LEAP_STUN_TIME
                    spawnFx(FxSpecs.FX_SLAM, m.fx, m.fy)
                    shake = max(shake, 0.4f)
                    spawnParticle(m.fx, m.fy, 0xFFC9A227.toInt(), 16, 3.4f)
                    sfx("boss")
                    if (hypot(fx - m.fx, fy - m.fy) <= LEAP_RADIUS + PLAYER_RADIUS) {
                        damagePlayer((m.atk * LEAP_DMG_MUL).roundToInt(), m, "跳劈")   // v3.7 死因打标：<怪>的跳劈
                    }
                }
                return true
            }
            3 -> {
                m.leapT -= dt
                if (m.leapT <= 0f) m.leapPhase = 0
                return true
            }
        }
        // 阶段 0：未狂暴不递减不触发（二阶段招式锁在狂暴之后）
        if (!m.enraged) return false
        if (m.leapCd > 0f) { m.leapCd -= dt; return false }
        if (dist in LEAP_MIN_DIST..LEAP_MAX_DIST) {
            val spot = nearestStandableTile(fx, fy)
            if (spot != null) {
                m.leapX = spot[0]; m.leapY = spot[1]
                m.leapPhase = 1
                m.leapT = LEAP_WARN_TIME
                m.leapCd = LEAP_CD * diffBossCdMul()   // v4.53：难度招式密度
                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.5f, 0.7f, "跳劈！", 0xFFFF5E5E.toInt(), true))
            }
        }
        return false
    }

    /** 落点合法性：以 (x, y) 所在格为中心螺旋找最近的可站立格中心（墙/柱不可落）。 */
    private fun nearestStandableTile(x: Float, y: Float): FloatArray? {
        val cx = x.toInt(); val cy = y.toInt()
        if (!solidAt(cx, cy)) return floatArrayOf(cx + 0.5f, cy + 0.5f)
        for (r in 1..2) {
            for (dy in -r..r) for (dx in -r..r) {
                if (max(abs(dx), abs(dy)) != r) continue
                val tx = cx + dx; val ty = cy + dy
                if (tx in 0 until W && ty in 0 until H && !solidAt(tx, ty)) {
                    return floatArrayOf(tx + 0.5f, ty + 0.5f)
                }
            }
        }
        return null
    }

    /**
     * v1.12 雷电法杖：命中后电弧跳跃到附近最近的 1–2 个敌人（50% / 25% 递减）。
     * 跳跃伤害以 fromTalent=true 结算：不二次触发天赋连锁/荆棘，与 T_THUNDER 的概率连锁互不递归。
     * 本函数在 damageMonster 内被调用（可能处于投射物迭代中）：只读 monsters 快照式筛选、
     * 只往 zapFx（表现层独立列表）追加，不直接增删投射物/怪物集合，沿用 v1.7.8 纪律。
     */
    private fun staffChain(src: Monster, baseDmg: Int, fromAngle: Float, snapType: Int = -2, snapEvolved: Int = -1) {
        val evoB = if (snapType == -2) evoBOn(WP_THUNDER) else snapType == WP_THUNDER && snapEvolved == 2
        val evoA = if (snapType == -2) evoOn(WP_THUNDER) else snapType == WP_THUNDER && snapEvolved == 1
        if (baseDmg <= 0) return
        var from = src
        val hitIds = hashSetOf(src.id)
        // v4.4 狂怒雷电·集束雷：仍 2 段但衰减更缓（65% / 30%）；A 形态是 3 段（50/25/12.5）
        var mul = if (evoB) 0.65f else 0.5f
        // v3.11：觉醒雷电法杖跳数 2 → 3（衰减口径不变：50% / 25% / 12.5%，每段减半）
        repeat(if (evoA) 3 else 2) {
            val next = monsters.filter { it.roomCell == src.roomCell && it.id !in hitIds &&
                hypot(it.fx - from.fx, it.fy - from.fy) <= CHAIN_RANGE }
                .minByOrNull { hypot(it.fx - from.fx, it.fy - from.fy) } ?: return
            hitIds.add(next.id)
            zapFx.add(ZapFx(from.fx, from.fy, next.fx, next.fy, 0.18f))
            spawnParticle(next.fx, next.fy, 0xFFFFF59E.toInt(), 4, 2f)
            floaters.add(FloatText(next.fx, next.fy - next.radius - 0.4f, 0.6f, "⚡跳跃", 0xFFFFF59E.toInt(), false))
            damageMonster(next, max(1, (baseDmg * mul).toInt()), fromAngle, 0f, 0, -1, 0, fromTalent = true, src = SRC_WEAPON, srcType = snapType, srcEvolved = snapEvolved, srcSlayerMul = 1f, srcLeechRate = 0f)   // v4.7：雷电法杖链归武器
            from = next
            mul = if (evoB) 0.30f else mul * 0.5f
        }
    }

    /**
     * v1.12 爆裂弩：落点爆炸——主目标已在命中处吃全额，周围敌人吃 60% 溅射。
     * 溅射以 fromTalent=true 结算（不触发天赋连锁/荆棘递归）；遍历 monsters 的筛选副本，
     * killMonster 对 monsters 的修改不影响投射物迭代（投射物增删仍只走 dead/pending 队列）。
     */
    private fun explodeAt(x: Float, y: Float, dmg: Int, primary: Monster?, radius: Float = BLAST_RADIUS, splash: Float = 0.6f, snapType: Int = -2, snapEvolved: Int = -1) {
        sfx("hit")
        spawnFx(FxSpecs.FX_EXPLOSION, x, y, worldW = 2.6f * (radius / BLAST_RADIUS))
        spawnParticle(x, y, 0xFFFF8A3B.toInt(), 10, 2.6f)
        val targets = monsters.filter { it !== primary && it.roomCell == playerCell() &&
            hypot(it.fx - x, it.fy - y) <= radius + it.radius }
        for (t in targets) {
            if (!monsters.contains(t)) continue
            damageMonster(t, max(1, (dmg * splash).toInt()), atan2(t.fy - y, t.fx - x), 2.5f, 0, -1, 0, fromTalent = true, src = SRC_WEAPON, srcType = snapType, srcEvolved = snapEvolved, srcSlayerMul = 1f, srcLeechRate = 0f)   // v4.7：爆裂溅射归武器
        }
        // v2.6：爆炸波及伪装墙 → 一并震碎（发现密室的第三条路径）
        if (secretWallX >= 0 && !secretFound &&
            hypot(secretWallX + 0.5f - x, secretWallY + 0.5f - y) <= radius + 0.6f) {
            breakSecretWall(secretWallX, secretWallY)
        }
    }

    /** 天赋元素附魔：点燃 / 寒霜叠层冻结 / 叠毒 / 闪电链。dmg 为本次实际伤害。 */
    private fun applyTalentEffects(m: Monster, dmg: Int, fromAngle: Float) {
        if (hasTalent(T_FIRE) && rnd.nextFloat() < 0.4f) {
            m.burnT = 2.5f
            m.burnDps = max(m.burnDps, dmg * 0.35f * talentCount(T_FIRE))
            spawnParticle(m.fx, m.fy, 0xFFFF8A3B.toInt(), 2, 1.4f)
        }
        if (hasTalent(T_FROST)) {
            m.slowT = max(m.slowT, 1.2f)
            if (m.frostStackCd <= 0f && m.freezeT <= 0f) {
                m.frostStackCd = 0.3f
                m.frostStacks++
                if (m.frostStacks >= 3) {
                    m.frostStacks = 0
                    m.freezeT = 1.3f * (if (hasTalent(T_SHATTER)) 1.5f else 1f)
                    floaters.add(FloatText(m.fx, m.fy - m.radius - 0.5f, 0.7f, "冻结！", 0xFFBDEBFF.toInt(), true))
                    spawnParticle(m.fx, m.fy, 0xFFBDEBFF.toInt(), 6, 2f)
                }
            }
        }
        if (hasTalent(T_VENOM)) {
            m.poisonStacks = min(5, m.poisonStacks + 1)
            m.poisonT = 3f
            m.poisonDps = max(m.poisonDps, dmg * 0.22f * m.poisonStacks * talentCount(T_VENOM))
        }
        if (hasTalent(T_THUNDER) && rnd.nextFloat() < 0.3f) {
            val jumps = 1 + talentCount(T_THUNDER)
            val targets = monsters.filter { it !== m && it.roomCell == m.roomCell && monsters.contains(it) &&
                hypot(it.fx - m.fx, it.fy - m.fy) <= 3.6f }
                .sortedBy { hypot(it.fx - m.fx, it.fy - m.fy) }
                .take(jumps)
            for (t in targets) {
                if (!monsters.contains(t)) continue
                spawnParticle(t.fx, t.fy, 0xFFFFF59E.toInt(), 5, 2.2f)
                floaters.add(FloatText(t.fx, t.fy - t.radius - 0.4f, 0.6f, "⚡连锁", 0xFFFFF59E.toInt(), false))
                damageMonster(t, max(1, (dmg * 0.5f).toInt()), fromAngle, 0f, 0, -1, 0, fromTalent = true)
            }
        }
    }

    /**
     * v4.14：传送词缀落点——玩家身后 TELEPORT_DIST 格（按玩家朝向反方向），依次试
     * 正后方与 ±40°/±80° 偏转候选；候选须为非实心瓦片、与玩家同房（不跨房/不进墙）、
     * 且与玩家保持接触距离外。全部落点非法则不闪、冷却只压一半（下次受击再试）。
     * 成功置满冷却；潜行精英闪后显形 0.8 秒（与疾影闪现同口径）。
     */
    private fun tryTeleportBehind(m: Monster) {
        val back = faceAngle + Math.PI.toFloat()
        for (off in floatArrayOf(0f, 0.7f, -0.7f, 1.4f, -1.4f)) {
            val a = back + off
            val tx = fx + cos(a) * TELEPORT_DIST
            val ty = fy + sin(a) * TELEPORT_DIST
            val cell = (ty.toInt() / CH).coerceIn(0, 2) * 3 + (tx.toInt() / CW).coerceIn(0, 2)
            if (cell != playerCell()) continue
            if (solidAt(tx.toInt(), ty.toInt())) continue
            if (hypot(tx - fx, ty - fy) < m.radius + PLAYER_RADIUS + 0.1f) continue
            spawnParticle(m.fx, m.fy, 0xFFB45EE0.toInt(), 8, 2f)
            m.fx = tx; m.fy = ty
            m.roomCell = cell
            m.kbx = 0f; m.kby = 0f
            if (m.type == M_STALKER) m.revealedT = max(m.revealedT, 0.8f)
            spawnParticle(m.fx, m.fy, 0xFFB45EE0.toInt(), 8, 2f)
            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.55f, "传送", 0xFFD8B4FF.toInt(), false))
            m.teleportCd = TELEPORT_CD
            return
        }
        m.teleportCd = TELEPORT_CD / 2f
    }

    /** creditWp = 熟练记数武器型（-1 不记）；调用点按致死来源归属传入，见 wpMasteryKills 注释。 */
    private fun killMonster(m: Monster, creditWp: Int = -1) {
        if (!monsters.contains(m)) return
        // v3.17：回声分身击杀拦截——无掉落、无经验、无金币、不计击杀数与本局高光、
        // 不触发连战间歇/魔王通关判定（下方 isBoss/isRush/M_DEMON 分支一律够不到）；
        // 只留消散表现与清房复查（分身与本体同房，本体在场时复查天然不通过）。
        // 图鉴遭遇标记走 monsterSeenHook（进房触发），不在此处、不受影响。
        if (m.isEcho) {
            m.dead = true; monsters.remove(m)
            sfx("die")
            spawnFx(FxSpecs.FX_DISINTEGRATE, m.fx, m.fy, worldW = 3.2f)
            spawnParticle(m.fx, m.fy, 0xFF7FE3FF.toInt(), 14, 3f)
            say("魔王的回声消散了。")
            checkRoomCleared(m.roomCell)
            checkArenaWaveCleared()   // v4.88：回声是场上最后一只时同样清波
            return
        }
        // v4.14：复生词缀——首次致死拦截：以 30% 生命复活、词缀位清除（存档天然记录
        // 已消耗，读档不二次复生），击杀计数/掉落/经验/熟练/连击一律只在真死时结算。
        // 冠军带复生时从未被移除、光环不中断（随从乘区现算口径不变）。自爆怪引信
        // 自爆不经此处（explodeBomber 独立路径），带复生也不复活——那是它自己的选择。
        if (m.affixes and (1 shl AFX_REVIVE) != 0) {
            m.affixes = m.affixes and (1 shl AFX_REVIVE).inv()
            m.hp = max(1, (m.maxHp * REVIVE_HP_FRAC).roundToInt())
            m.kbx = 0f; m.kby = 0f
            m.flashT = 0.12f
            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.5f, 0.9f, "复生！", 0xFF7BE382.toInt(), true))
            spawnParticle(m.fx, m.fy, 0xFF7BE382.toInt(), 16, 2.8f)
            sfx("levelup")
            say("${m.name}倒下又站了起来——复生！")
            return
        }
        m.dead = true; monsters.remove(m)
        kills++
        if (creditWp >= 0) creditMastery(creditWp)   // v4.13：武器熟练记数（回声分身上方已 return、不记）
        // v4.2：连击——与击杀计数同口径（召唤/分裂小怪照常计；回声分身在上方拦截段
        // 已 return、不计）。每次击杀刷新窗口，里程碑飘字在玩家头顶。
        combo++; comboT = COMBO_WINDOW
        if (combo > maxCombo) maxCombo = combo
        val msIdx = COMBO_MILESTONES.indexOf(combo)
        if (msIdx >= 0 && !PlayLogic.milestonePaid(comboMilestoneMask, msIdx)) {
            comboMilestoneMask = PlayLogic.markMilestonePaid(comboMilestoneMask, msIdx)   // v4.78 衰减重爬不重复发
            val energyBefore = energy
            energy = min(MAX_ENERGY, energy + 6f)   // v4.38 玩法: 连击里程碑回6能量, 纯反馈转微续航
            // v4.59：满能量/部分封顶报实际到账，不误报 +6（同 v4.58 完美闪避口径）
            floaters.add(FloatText(fx, fy - 1.3f, 1.0f,
                comboMilestoneText(combo, energyBefore), 0xFFFF8A3C.toInt(), true))
            sfx("combo")
        }
        // v3.14：词条·回响——击杀时概率返还技能冷却（走战斗流 rnd，与本函数内掉落掷点同流，
        // 不进生成流）。击杀归属与金币/经验同口径：不论致死来源（直击/毒伤/盟友），
        // 持回响武器即判定；冷却已满（skillCdT<=0）时不掷点、不浪费判定。
        val echoChance = affixEchoChance(weapon)
        if (echoChance > 0f && skillCdT > 0f && rnd.nextFloat() < echoChance) {
            skillCdT = max(0f, skillCdT - WAFF_ECHO_REFUND)
            floaters.add(FloatText(fx, fy - 1.1f, 0.8f,
                "回响！冷却 -${WAFF_ECHO_REFUND.toInt()}s", 0xFFB9A7FF.toInt(), true))
        }
        // v3.7：本局高光计数（Boss 与精英互斥计——Boss 不算精英击杀）
        if (m.isBoss) bossKills++ else if (m.elite) eliteKills++
        // v4.5：冠军倒下、光环消散——同房还有随从存活时飘字明示（光环现算，
        // 此刻起随从移速/攻击乘区自动失效，不需要逐只清状态）
        if (m.champion && monsters.any { it.roomCell == m.roomCell && !it.isBoss }) {
            floaters.add(FloatText(m.fx, m.fy - 1.1f, 1.1f, "👑 光环消散！", 0xFFF5C542.toInt(), true))
            say("冠军倒下了——随从们的光环消散了！")
        }
        // v4.0：远征残响累积（只远征模式、与高光计数同口径分档：Boss/精英整额、普通 1；
        // 自爆怪的 explodeBomber 路径不经此处——引信自爆不算玩家猎获，不给远征残响）
        if (isExpedition()) expShards += when {
            m.isBoss -> EXP_SHARDS_BOSS
            m.elite -> EXP_SHARDS_ELITE
            else -> EXP_SHARDS_KILL
        }
        // v2.2：击杀停顿——Boss 0.12s / 精英 0.07s（普通怪不触发，避免高频击杀把节奏拖碎）
        when {
            m.isBoss -> hitStop(HIT_STOP_BOSS)
            m.elite -> hitStop(HIT_STOP_ELITE)
            else -> hitStop(HIT_STOP_KILL) // v4.36 普通击杀 0.03s（高频但短于重击档）
        }
        onQuestKill()   // v1.13：罗安委托计数（达成自动结算）
        if (!m.isBoss && m.elite) onQuestEliteKill()   // v3.27：岑望·猎手委托计数（与 eliteKills 同口径）
        // v4.81：击杀音分档（die 变调随普通/精英/Boss 压低；精英叠低重击、
        // Boss 叠 boss sting，与顿帧/消散分档同序）
        sfx("die", AudioLogic.killRate(m.isBoss, m.elite))
        if (m.isBoss) sfx("boss", 0.9f) else if (m.elite) sfx("hitheavy", 0.8f)
        if (m.elite || m.isBoss) spawnFx(FxSpecs.FX_DISINTEGRATE, m.fx, m.fy, worldW = if (m.isBoss) 4.4f else 2.9f)
        else spawnFx(FxSpecs.FX_POOF, m.fx, m.fy)
        val gained = addGold(m.gold)
        spawnParticle(m.fx, m.fy, MON_COLORS[m.type], if (m.isBoss) 22 else 11, 3.4f)
        // v4.28：击杀爆散（全向确定性喷溅）+ 金币飞向 HUD
        spawnBurst(m.fx, m.fy, 0f, MON_COLORS[m.type], if (m.isBoss) 20 else 14, 4.6f)
        spawnBurst(m.fx, m.fy, Math.PI.toFloat(), 0xFFFFD75E.toInt(), if (m.isBoss) 12 else 8, 3.8f)
        if (gained > 0) spawnCoinFlies(m.fx, m.fy, when { m.isBoss -> 10; m.elite -> 7; else -> 5 })
        floaters.add(FloatText(m.fx, m.fy - 0.6f, 0.9f, "+$gained 金币", 0xFFF5C542.toInt()))
        // v3.21：盗贼带赃款被杀——赃款双倍奉还（走 addGold 漏斗；被自爆怪炸死/毒死同理，
        // 只要走 killMonster 就追得回；逃满没收的赃款 stolenGold 已清零、此处不再发）
        if (m.type == M_THIEF && m.stolenGold > 0) {
            val back = addGold(m.stolenGold * THIEF_RECOVER_MUL)
            floaters.add(FloatText(m.fx, m.fy - 1.1f, 0.9f, "夺回赃款 +$back 金币！", 0xFFF5C542.toInt(), true))
            say("追回赃款，双倍奉还 +$back 金币！")
            sfx("coin")
        }
        if (m.isBoss) shake = max(shake, 0.55f)
        say("你击杀了${m.name}！+$gained 金币")
        if (m.isBoss) say(StoryText.bossLine(m.type, 2))   // v1.8：Boss 被击败台词
        // v3.18：血战房回报——本房一切击杀经验 ×1.5（按怪的 roomCell 在结算点判定，
        // m.xp 本体已含精英 ×2/狂怒烘入，此处只叠抉择乘区，不动 gainXp 漏斗本身）
        // v4.76 审查 P1：Boss 大额经验不吃越级衰减（衰减只防浅层刷小怪）
        gainXp(if (eliteChoices[m.roomCell] == ELITE_CHOICE_BLOOD)
            (m.xp * ELITE_BLOOD_XP_MUL).roundToInt() else m.xp, decayable = !m.isBoss)
        // 掉落
        if (m.isBoss) {
            val drop = rollWeapon(minRarity = 2)
            dropGroundItem(Item(I_WEAPON, m.fx.toInt(), m.fy.toInt(), 0, 0, drop))   // v3.10：走掉落收口（寿命+散布）
            say("Boss 掉落了一把${drop.displayName()}！")
            gainMod(rollMod())   // v1.15：Boss 必掉 1 件改装件（直接进背包）
        } else if (m.elite && rnd.nextFloat() < dropChance(0.28f)) {   // v4.60: 精英武器掉率 35%→28%(-20%,高级武器门槛);改装件掉率不动
            val drop = rollWeapon(minRarity = 1)
            dropGroundItem(Item(I_WEAPON, m.fx.toInt(), m.fy.toInt(), 0, 0, drop))   // v3.10：同上
            say("精英怪掉落了${drop.displayName()}！")
        }
        // v1.15：精英怪 35% 掉改装件（与武器掉落独立判定，可同时掉）
        // v3.18：血战房的精英改必掉（短路判定：必掉时不掷点，与下方法具必掉同口径）
        // v4.5：冠军必掉改装件（同短路口径；精英击杀计数/猎手委托/高光已由
        // elite=true 在上方同口径计入，冠军不另开计数通道）
        if (!m.isBoss && m.elite &&
            (m.champion || eliteChoices[m.roomCell] == ELITE_CHOICE_BLOOD || rnd.nextFloat() < dropChance(0.35f))) gainMod(rollMod())   // v3.26：概率走 dropChance 收口（短路结构不变、必掉时不掷点）
        // v2.7：防具掉落（与武器/改装掉落独立判定）——Boss 必掉且品质保底稀有、
        // 精英 30% 且保底优秀、普通怪 6%；一律落地成防具物（空槽直穿/有件弹对比卡）
        when {
            m.isBoss -> {
                val ap = rollArmor(minRarity = 2)
                dropGroundItem(armorItem(m.fx.toInt(), m.fy.toInt(), ap))   // v3.10：走掉落收口（与武器同点时自动散布）
                say("Boss 掉落了防具${ap.displayName()}！")
            }
            m.elite -> if (eliteChoices[m.roomCell] == ELITE_CHOICE_BLOOD ||
                rnd.nextFloat() < dropChance(ARMOR_DROP_ELITE)) {   // v3.18：血战房精英必掉防具；v3.26：概率走 dropChance 收口
                val ap = rollArmor(minRarity = 1)
                dropGroundItem(armorItem(m.fx.toInt(), m.fy.toInt(), ap))   // v3.10：同上
                say("精英怪掉落了防具${ap.displayName()}！")
            }
            else -> if (rnd.nextFloat() < dropChance(ARMOR_DROP_NORMAL)) {   // v3.26：概率走 dropChance 收口
                val ap = rollArmor()
                dropGroundItem(armorItem(m.fx.toInt(), m.fy.toInt(), ap))   // v3.10：同上
            }
        }
        // v3.15：药剂掉落（与武器/改装/防具掉落独立判定；掷点走战斗流 rnd，不碰生成流）——
        // Boss 必掉一瓶随机药剂、精英 12%、普通怪不掉。药剂是消耗品：不走 dropGroundItem
        // 的寿命/散布收口（与地面药水同口径，直接入表、永不消失），种类存 Item.value。
        if (m.isBoss) {
            val ek = rnd.nextInt(ELIX_NAMES.size)
            dropElixir(m.fx.toInt(), m.fy.toInt(), ek)
            say("Boss 掉落了一瓶${ELIX_NAMES[ek]}！")
        } else if (m.elite && rnd.nextFloat() < ELITE_ELIXIR_DROP * weeklyPotionDropMul()) {   // 药剂是消耗品、不算「装备」：喧嚣契约的掉落乘区不挂此处（与 CONTRACT_GAIN 文案口径一致）；v4.9：药剂稀缺周减半
            val ek = rnd.nextInt(ELIX_NAMES.size)
            dropElixir(m.fx.toInt(), m.fy.toInt(), ek)
            say("精英怪掉落了${ELIX_NAMES[ek]}！")
        }
        // v4.61：铁矿石掉落（战斗流掷点，不碰生成流）——Boss 必掉 2、精英 35% 掉 1
        if (m.isBoss) gainOre(ORE_BOSS, "Boss 掉落")
        else if (m.elite && rnd.nextFloat() < ORE_ELITE_CHANCE) gainOre(1, "精英怪掉落")
        // v4.62：合成材料掉落（各自独立掷点走战斗流，不与旧掉率共用掷点、不碰生成流）
        when {
            m.isBoss -> { gainHerb(HERB_BOSS, "Boss 掉落"); gainLeather(LEATHER_BOSS, "Boss 掉落"); gainEssence(ESSENCE_BOSS, "Boss 掉落") }
            m.elite -> {
                if (rnd.nextFloat() < HERB_ELITE_CHANCE) gainHerb(1, "精英怪掉落")
                if (rnd.nextFloat() < LEATHER_ELITE_CHANCE) gainLeather(1, "精英怪掉落")
                if (rnd.nextFloat() < ESSENCE_ELITE_CHANCE) gainEssence(1, "精英怪掉落")
            }
            else -> {
                if (rnd.nextFloat() < HERB_NORMAL_CHANCE) gainHerb(1, "怪物掉落")
                if (rnd.nextFloat() < LEATHER_NORMAL_CHANCE) gainLeather(1, "怪物掉落")
            }
        }
        // v2.9：连战模式的 Boss 击杀在此收口（食人魔/魔王同路径，在魔王通关判定之前）——
        // 不触发通关、也不走无尽下潜，进间歇结算（清场/回血/奖励 draft）。
        // 上面的 Boss 掉落（武器/防具/改装件）已照常发放，build 在间歇里继续长。
        if (isRush() && m.isBoss) { onRushBossDown(m); return }
        if (m.type == M_DEMON) {
            if (isEndless() || isExpedition() || isWorld() || isArena()) {
                // v2.0：无尽模式杀魔王不通关——播报后按普通清房走：出口房清完楼梯照常开放，继续下潜
                // v4.88：竞技场 Boss 波魔王同口径不通关，波清判定在此收口
                if (isArena()) say("魔王倒下了——竞技场里没有终点，只有下一波。")   // v4.88 审查P2
                else { say("魔王倒下了——但裂隙还在下面张着口。"); say("裂隙没有尽头……") }
                checkRoomCleared(m.roomCell)
                checkArenaWaveCleared()
                return
            }
            sfx("victory")
            state = STATE_VICTORY
            say("地牢魔王倒下了！你通关了！")
            return
        }
        // 精英词缀：爆裂（死亡 AoE）/ 分裂（裂成两只小的）
        if (m.affixes and (1 shl AFX_BLAST) != 0) eliteBlast(m)
        if (m.affixes and (1 shl AFX_SPLIT) != 0) eliteSplit(m)
        // v3.10：史莱姆招牌技——死亡分裂。小只 sizeMul=0.7 与精英分裂同值，靠它判「不再
        // 分裂」（精英分裂出的小史莱姆同理不二次裂）；精英史莱姆本体（sizeMul=1）照常裂，
        // 小只由 makeMonster(elite=false) 生成、不带词缀。与 eliteSplit 同点调用：都在
        // checkRoomCleared 之前，分裂出的小只还占着房间、不误判清房。
        if (m.type == M_SLIME && m.sizeMul >= 0.99f) slimeSplit(m)
        checkRoomCleared(m.roomCell)
        checkArenaWaveCleared()   // v4.88：分裂/召唤结算后判波清
    }

    // ================= v4.5：计时挑战房 =================

    /** 踏入触发：状态机 idle→active、倒计时起表、刷第 1 波。锁门不另造机制——
     *  RT_CHALLENGE 已进 isCombatRoom，update 的 lockCell 判定（未清 + 房内有怪）自动落锁。 */
    private fun startChallenge() {
        if (challengeState != CHALLENGE_STATE_IDLE || challengeCell < 0) return
        val room = roomByCell(challengeCell) ?: return
        if (room.type != RT_CHALLENGE) return
        challengeState = CHALLENGE_STATE_ACTIVE
        challengeWave = 1
        challengeTimeLeft = CHALLENGE_TIME
        sfx("boss")
        say("⏳ 计时挑战！45 秒清完两波，按剩余时间发奖！")
        floaters.add(FloatText(room.centerX + 0.5f, room.centerY - 0.4f, 1.2f,
            "⏳ 挑战开始！", 0xFFFFC46B.toInt(), true))
        spawnChallengeWave(1)
    }

    /** 刷一波挑战怪：本层怪池（pickMonsterType/pickEliteType 走战斗流 rnd——波次是
     *  战斗期事件，不许污染生成流的下一层布局序列）；第 1 波精英率 8%，第 2 波 25%
     *  且首只保底精英（「略强」的落位）。击杀计数/委托与普通怪同口径（killMonster
     *  不分房型），图鉴遭遇在此逐只上报（进房时房内无怪、visited 钩子报不到它们）。 */
    private fun spawnChallengeWave(wave: Int) {
        val room = roomByCell(challengeCell) ?: return
        val count = challengeWaveCount(floor, wave)
        val eliteChance = if (wave <= 1) 0.08f else 0.25f
        var spawned = 0
        repeat(count) { i ->
            val elite = (wave >= 2 && i == 0) || rnd.nextFloat() < eliteChance
            val type = if (elite) pickEliteType(rnd) else pickMonsterType(rnd)
            val spot = randomFreeTileInRoom(room, rnd) ?: return@repeat
            val m = makeMonster(type, spot % W + 0.5f, spot / W + 0.5f, elite, rnd)
            m.roomCell = room.cell
            monsters.add(m)
            spawned++
            monsterSeenHook?.invoke(m.type)
            spawnFx(FxSpecs.FX_POOF, m.fx, m.fy)
            spawnParticle(m.fx, m.fy, 0xFFFFC46B.toInt(), 6, 2.4f)
        }
        say("第 $wave 波——$spawned 只怪现身！")
        // 落位全失败的极端兜底：房内无怪则直接按清房推进（换波/结算），不卡死倒计时
        if (monsters.none { it.roomCell == challengeCell }) checkRoomCleared(challengeCell)
    }

    /** 超时结算：门解锁、无奖励、场上怪保留（可继续打、可走）；房间标 cleared 防
     *  之后清房再走普通掉箱/奖励路径（挑战只结算一次）。 */
    private fun settleChallengeTimeout() {
        if (challengeState != CHALLENGE_STATE_ACTIVE) return
        challengeState = CHALLENGE_STATE_DONE
        challengeWave = 0; challengeTimeLeft = 0f
        val room = roomByCell(challengeCell)
        if (room != null) room.cleared = true
        if (lockCell == challengeCell) lockCell = -1
        sfx("door")
        say("⏳ 时间到——挑战失败，门开了。场上的怪还在，打不打随你。")
        if (room != null) floaters.add(FloatText(room.centerX + 0.5f, room.centerY - 0.4f, 1.2f,
            "挑战失败", 0xFFB9B3CC.toInt(), true))
    }

    /** 两波全清且未超时：按剩余时间分档发奖并解锁。奖励全走现行收口——武器箱
     *  生成（保底稀有 minRarity=2，与密室箱同口径）、改装件 gainMod 入包、
     *  金币 addGold 漏斗（难度/贪婪/诅咒等乘区照常叠加）。 */
    private fun settleChallengeSuccess(room: FloorRoom) {
        val remain = challengeTimeLeft
        val tier = challengeRewardTier(remain)
        challengeState = CHALLENGE_STATE_DONE
        challengeWave = 0; challengeTimeLeft = 0f
        room.cleared = true
        if (lockCell == room.cell) lockCell = -1
        sfx("levelup")
        val remainSec = remain.toInt().coerceAtLeast(0)
        when (tier) {
            2 -> {
                // v4.7：奖励箱错开房心挑战旗格（相邻空地优先，无空地才回房心）
                val spot = challengeChestSpot(room)
                chests.add(Chest(C_WEAPON, spot.first, spot.second, room.cell, minRarity = 2))
                gainMod(rollMod())
                say("🏆 挑战完成！剩余 ${remainSec} 秒——武器箱（保底稀有）+ 改装件！")
            }
            1 -> {
                gainMod(rollMod())
                val g = addGold(80 + 10 * floor)
                say("🏆 挑战完成！剩余 ${remainSec} 秒——改装件 + $g 金币！")
            }
            else -> {
                val g = addGold(80 + 10 * floor)
                say("🏆 挑战完成！剩余 ${remainSec} 秒——$g 金币！")
            }
        }
        floaters.add(FloatText(room.centerX + 0.5f, room.centerY - 0.4f, 1.4f,
            "🏆 挑战完成！", 0xFFF5C542.toInt(), true))
        spawnParticle(room.centerX + 0.5f, room.centerY + 0.5f, 0xFFF5C542.toInt(), 18, 3.2f)
    }

    /**
     * v4.7：挑战奖励箱落点——房心是挑战旗格，箱子落相邻空地（四邻→对角→房心兜底）：
     * 须为地面瓦片、房内、无已有宝箱。纯查表不掷 RNG（每日同种子确定性不变）。
     */
    fun challengeChestSpot(room: FloorRoom): Pair<Int, Int> {
        val offs = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, -1 to 1, 1 to -1, -1 to -1)
        for ((dx, dy) in offs) {
            val x = room.centerX + dx; val y = room.centerY + dy
            if (x !in room.x0 until room.x0 + CW || y !in room.y0 until room.y0 + CH) continue
            if (tile(x, y) != T_FLOOR) continue
            if (chests.any { it.x == x && it.y == y }) continue
            return x to y
        }
        return room.centerX to room.centerY
    }

    /** 房间里最后一只怪倒下后的结算（开门/掉箱）。 */
    private fun checkRoomCleared(cell: Int) {
        val room = roomByCell(cell) ?: return
        if (!isCombatRoom(room) || room.cleared) return
        if (monsters.any { it.roomCell == cell }) return
        // v4.5：挑战房清房拦截——第 1 波清完不算清房、立即刷第 2 波（门继续锁）；
        // 第 2 波清完走分档发奖；已结算后残怪清完只标 cleared，不走普通掉箱。
        if (room.type == RT_CHALLENGE) {
            if (challengeState == CHALLENGE_STATE_ACTIVE && cell == challengeCell) {
                if (challengeWave <= 1) {
                    challengeWave = 2
                    sfx("boss")
                    say("第 1 波清完——第 2 波来了，抓紧时间！")
                    spawnChallengeWave(2)
                } else settleChallengeSuccess(room)
            } else {
                room.cleared = true
                if (lockCell == cell) lockCell = -1
            }
            return
        }
        room.cleared = true
        if (lockCell == cell) lockCell = -1
        sfx("door")
        say("房间清理完毕，门开了！")
        spawnParticle(fx, fy, 0xFFF5C542.toInt(), 8, 2f)
        when (room.type) {
            RT_ELITE -> chests.add(Chest(if (rnd.nextBoolean()) C_WEAPON else C_SUPPLY, room.centerX, room.centerY, room.cell))
            RT_COMBAT -> if (rnd.nextFloat() < 0.3f) chests.add(Chest(C_GOLD, room.centerX, room.centerY, room.cell))
        }
        if (room.type == RT_ELITE) onQuestEliteClear()   // v1.13：崔三娘委托达成判定
        onQuestRoomClear()   // v4.63：陆九章续章委托计数（普通清房，挑战房不计）
    }

    private fun eliteBlast(m: Monster) {
        spawnFx(FxSpecs.FX_EXPLOSION, m.fx, m.fy, worldW = 2.6f)
        spawnParticle(m.fx, m.fy, 0xFFFF8A3B.toInt(), 20, 4f)
        floaters.add(FloatText(m.fx, m.fy - 0.6f, 0.8f, "💥 爆裂！", 0xFFFF8A3B.toInt(), true))
        shake = max(shake, 0.35f)
        if (hypot(fx - m.fx, fy - m.fy) <= 1.6f + PLAYER_RADIUS) {
            hurtDirectly(10 + floor, "${monsterLabel(m)}的爆裂")   // v3.7：死因带爆裂来源怪
        }
        val victims = monsters.filter { it !== m && hypot(it.fx - m.fx, it.fy - m.fy) <= 1.6f + it.radius }
        for (v in victims) {
            if (!monsters.contains(v)) continue
            v.hp -= 20; statDmgDealt += 20; dmgBySrc[SRC_OTHER] += 20   // v4.7：爆裂波及同口径
            v.flashT = 0.09f
            if (v.hp <= 0) killMonster(v)
        }
    }

    private fun eliteSplit(m: Monster) {
        repeat(2) { i ->
            val a = rnd.nextFloat() * (2 * Math.PI).toFloat()
            val nx = (m.fx + cos(a) * 0.7f).coerceIn(0.6f, W - 0.6f)
            val ny = (m.fy + sin(a) * 0.7f).coerceIn(0.6f, H - 0.6f)
            val copy = makeMonster(m.type, nx, ny, false)
            copy.maxHp = max(1, (m.maxHp * 0.4f).toInt())
            copy.hp = copy.maxHp
            copy.atk = max(1, (m.atk * 0.7f).toInt())
            copy.xp = m.xp / 2; copy.gold = m.gold / 2
            copy.sizeMul = 0.7f
            copy.roomCell = m.roomCell
            monsters.add(copy)
        }
        say("${m.name} 分裂成了两只小的！")
    }

    /** v3.10：史莱姆死亡分裂——与 eliteSplit 同结构（环位生成 + 直接入表；killMonster 的
     *  调用点都不在 monsters 迭代栈上、迭代方走 snapshot + contains 复查，守 CME 纪律）。
     *  小只：生命 = 本体 25%、伤害减半、体型 0.7、经验/金币减半、不带词缀、不再分裂。 */
    private fun slimeSplit(m: Monster) {
        repeat(2) {
            val a = rnd.nextFloat() * (2 * Math.PI).toFloat()
            val nx = (m.fx + cos(a) * 0.7f).coerceIn(0.6f, W - 0.6f)
            val ny = (m.fy + sin(a) * 0.7f).coerceIn(0.6f, H - 0.6f)
            val copy = makeMonster(M_SLIME, nx, ny, false)
            copy.maxHp = max(1, (m.maxHp * SLIME_MINI_HP_FRAC).toInt())
            copy.hp = copy.maxHp
            copy.atk = max(1, (m.atk * SLIME_MINI_ATK_MUL).toInt())
            copy.xp = m.xp / 2; copy.gold = m.gold / 2
            copy.sizeMul = 0.7f
            copy.roomCell = m.roomCell
            monsters.add(copy)
        }
        say("${m.name} 裂成了两只小史莱姆！")
    }

    /** v1.8.2：金币入账漏斗——难度倍率只在此处乘取整，返回实际入账数（供播报显示）；支出不走这里。
     *  v2.1：贪婪（局外成长）作独立乘区与难度倍率连乘，全 0 级时 =1.0 逐值不变。
     *  v2.5：富饶变异作「层级乘区」再连乘（本层一切入账 ×1.5，离层即止）；实际入账同步
     *  累进 goldEarned（本局累计获得量，成就「富甲一方」判定用，消费不冲减）。 */
    private fun addGold(n: Int): Int {
        val richMul = if (floorMutation == MUT_RICH) MUT_RICH_GOLD_MUL else 1f
        // v3.16：诅咒回报作又一「层乘区」连乘（×2；与富饶 ×1.5 叠乘口径 = 同层双开 ×3，
        // 两者都是本层量、下楼同消；无诅咒 =1.0 不变）
        val curseMul = if (floorCurse) CURSE_GOLD_MUL else 1f
        // v2.7：防具贪婪词条作又一独立乘区与上连乘（无词条 =1.0 不变）
        val segMul = when { floor <= 5 -> 1.15f; floor >= 16 -> 0.85f; else -> 1f }   // v4.38 数值: 金币分段 前期x1.15后期x0.85修剪刀差
        val g = (n * segMul * diffGoldMul() * metaGoldMul(metaLv[META_GREED]) * richMul * curseMul * armorGoldMul() * setGoldMul() * contractGoldMul() * weeklyGoldMul() * factorRewardMul()).roundToInt()   // v4.67 因子奖励倍率   // v2.8：霜语 4 件金币 ×1.15 再连乘；v3.26：契约金币乘区（苦行 ×1.3/市侩 ×1.5，整局量）再连乘，无契约恒 1.0 逐值不变；v4.9：每周金币乘区（盛宴 ×1.5/稀缺 ×1.3）再连乘，非该周恒 1.0
        gold += g
        goldEarned += g
        return g
    }

    private fun gainXp(amount: Int, decayable: Boolean = true) {
        xp += (amount * (if (decayable) XpLogic.decayMul(level, floor, difficulty) else 1f) * diffXpMul() * metaXpMul(metaLv[META_XP]) * armorXpMul() * setXpMul() *
            (if (floorCurse) CURSE_XP_MUL else 1f) * contractXpMul() * factorRewardMul()).roundToInt()   // v4.67 因子奖励倍率   // v1.8.2 难度漏斗 + v2.1 底蕴独立乘区 + v2.7 防具博学词条 + v2.8 霜语 2 件 ×1.10 + v3.16 诅咒回报层乘区 ×1.3（本层量；怪个体 xp 的狂怒烘入口径在 makeMonster，两处不重叠）+ v3.26 紧箍契约经验乘区 ×1.3（整局量，无契约恒 1.0 逐值不变）
        while (xp >= xpNext()) {
            xp -= xpNext()
            level++
            maxHp += CHAR_HP_GROWTH[character]   // v4.39 数值: 差异化成长
            hp = min(maxHp, hp + maxHp / XpLogic.levelHealDiv(difficulty))   // v4.76：升级回血简单 1/3 冻结、非简单 1/5 收紧
            pendingDrafts++
            attrPoints += ATTR_POINTS_PER_LEVEL   // v3.9：每级 +3 属性点（静默累积，暂停菜单「属性」随时分配；与天赋 draft 并行不冲突）
            sfx("levelup")
            spawnFx(FxSpecs.FX_LEVELUP, fx, fy, follow = true)
            floaters.add(FloatText(fx, fy - 0.9f, 1.1f, "升级 Lv.$level!", 0xFFF5C542.toInt(), true))
            spawnParticle(fx, fy, 0xFFF5C542.toInt(), 14, 2.6f)
            say("升级！你达到 $level 级，生命上限提升并恢复体力。选择一项天赋！")
        }
    }

    /** 玩家受击（怪接触/敌方投射物共用）。返回实际造成的伤害（被无敌帧/翻滚/圣盾挡下 = 0），
     *  供 v2.3 荆棘反甲按「实际所受伤害」反弹——挡下不反弹，与既有口径一致。
     *  v3.2：attacker 为伤害来源怪（接触/冲锋传本体、敌方投射物传 owner），供吸血词缀结算；
     *  地形/荆棘等无来源伤害不走本函数（hurtDirectly），不触发吸血。
     *  v3.7：how 为这一击的动作名（重击/冲锋重击/远程攻击），与 attacker 拼死因描述；
     *  attacker 为空（无主投射物）时死因记「无主的流弹」。 */
    /** v4.5：冠军光环是否罩着 m——同房有存活冠军且 m 不是冠军/Boss 本人时为真。
     *  现算判定、不存状态：冠军一死光环即刻消失（移速在 updateMonsters 的 speedMul
     *  链、攻击在 damagePlayer 入参侧各挂一处乘区，随从本体 atk 不被污染——读档/
     *  诅咒放大等按本体复现的路径天然不受光环干扰）。同房后召/分裂出的怪同样吃
     *  光环（它们也是「同房随从」）；hurtDirectly 直伤（爆裂/荆棘/地形）不经
     *  damagePlayer、不吃攻击光环，与护甲/护盾同口径。 */
    fun championAuraActive(m: Monster): Boolean =
        !m.champion && !m.isBoss && monsters.any { it.champion && it.hp > 0 && it.roomCell == m.roomCell }

    private fun damagePlayer(rawAtk: Int, attacker: Monster? = null, how: String = "重击"): Int {
        if (state != STATE_PLAYING) return 0
        // v4.58 完美闪避：翻滚无敌帧吞掉有来源来袭（attacker!=null）时给感知+回报，
        // 每滚至多一次；无来源伤害（法阵等 attacker=null）不计，防站场刷取；
        // 受击无敌/圣盾吞伤不触发。直伤（hurtDirectly）翻滚本不免疫，口径不变。
        if (rollT > 0f) {
            if (rawAtk > 0 && attacker != null && !perfectDodgeThisRoll) {
                perfectDodgeThisRoll = true
                perfectDodges++
                counterT = PlayLogic.COUNTER_WINDOW_S   // v4.78 开反击窗：1.5s 内首个武器直击 +10%
                val before = energy
                energy = min(MAX_ENERGY, energy + PERFECT_DODGE_ENERGY)
                if (feelFxOn) {
                    val gained = (energy - before).toInt()
                    floaters.add(FloatText(fx, fy - 1.05f, 0.9f,
                        if (gained > 0) "✨ 完美闪避 +$gained⚡" else "✨ 完美闪避（能量已满）",
                        0xFF9FD8FF.toInt(), true))
                    spawnParticle(fx, fy, 0xFF9FD8FF.toInt(), 8, 2.6f)
                    sfx("roll")
                }
            }
            return 0
        }
        if (invulnT > 0f || shieldT > 0f) return 0
        // v3.25：精英词缀·狂怒——攻击者在残血线下时，攻击先过 ×1.30 乘区再进减伤结算
        // （接触/技能/投射物全部经本漏斗且带 attacker，一处收口；无来源伤害不吃）
        var atkIn = if (attacker != null && attacker.affixes and (1 shl AFX_FURY) != 0 &&
            attacker.hp in 1..(attacker.maxHp * FURY_HP_FRAC).toInt())
            (rawAtk * FURY_ATK_MUL).roundToInt() else rawAtk
        // v4.5：冠军光环攻击 +15%——与狂怒同为入参侧乘区（接触/技能/投射物经
        // attacker 归属一处收口；投射物 owner 已由命中点反查传入）
        if (attacker != null && championAuraActive(attacker))
            atkIn = (atkIn * CHAMPION_AURA_ATK_MUL).roundToInt().coerceAtLeast(1)
        // v2.7：减伤走 effArmorDef——总防御（保底 + 四槽）仍是定值抵扣，但单次封顶为
        // 来袭伤害的 35%（旧公式 rawAtk − def 在深层凑高防后会把低攻小怪打成恒 1 点）
        var dmg = max(1, atkIn - effArmorDef(atkIn) + rnd.nextInt(0, 2))
        // v2.8：守望者 4 件减伤是「定值抵扣之后」的独立乘区（×0.92、下限 1）——35% 封顶只管
        // 定值抵扣段，套装段对扣完的实际伤害（含随机 0~1）再削 8%，两段口径不互相吞并
        if (setTier(SET_WATCHER) >= 2) dmg = max(1, (dmg * (1f - SET_WATCHER_DR)).roundToInt())
        // v4.16：巡风壁垒共鸣（守望×疾风）——同段独立乘区减伤 +4%，与守望 4 件
        // 互斥（共鸣时守望只有 2 件）故永不叠加；hurtDirectly 直伤不吃，同套装口径
        if (resonanceId() == 0) dmg = max(1, (dmg * (1f - RES_WATCHER_GALE_DR)).roundToInt())
        // v3.12：轮间增益·坚韧——与套装段同为「定值抵扣之后」的独立乘区（×0.90、下限 1）；
        // hurtDirectly 的直伤（地形/反弹/爆炸）不经本漏斗、不吃坚韧，与护甲定值抵扣同口径
        if (rushBuffActive == RUSH_BUFF_TOUGH) dmg = max(1, (dmg * RUSH_BUFF_TOUGH_MUL).roundToInt())
        // v3.13：坚韧羁绊——同为「定值抵扣之后」的独立乘区（×0.92、下限 1），与守望者 4 件、
        // 坚韧增益并列不互斥；hurtDirectly 直伤不经本漏斗、不吃羁绊（与护甲/套装同口径）
        if (bondOn(BOND_WARD)) dmg = max(1, (dmg * (1f - BOND_WARD_DR)).roundToInt())
        // v4.8：骑士专属·坚壁——同段独立乘区（−6%/层、下限 1），与坚韧羁绊并列连乘；
        // hurtDirectly 直伤不经本漏斗、不吃坚壁（与护甲/羁绊同口径）
        val wallN = talentCount(T_KNIGHT_WALL)
        if (wallN > 0) dmg = max(1, (dmg * (1f - KNIGHT_WALL_DR * wallN)).roundToInt())
        // v4.55：脆甲契约承伤乘区——同段独立乘区（×1.12、下限 1），在护盾吸收
        // 之前（护盾吃放大后的实际将受伤害，与减伤段同口径）；无契约恒 1.0 跳过
        if (contractId == CT_BRITTLE) dmg = max(1, (dmg * CONTRACT_TAKEN_MUL).roundToInt())
        if (hasFactor(FC_CRACKED)) dmg = max(1, (dmg * 1.10f).roundToInt())   // v4.67 裂甲承伤（护甲后、护盾前）
        if (subTakenMul() < 1f) dmg = max(1, (dmg * subTakenMul()).roundToInt())   // v4.80：副武器被动（承伤向）
        val treeTaken = treeMul(TK_TAKEN)
        if (treeTaken < 1f) dmg = max(1, (dmg * treeTaken).roundToInt())   // v4.83：技能树（承伤向）
        // v3.15：护盾药剂吸收——位置在全部减伤结算（定值抵扣 + 套装/坚韧/羁绊乘区）之后、
        // 扣血之前：护盾吃的是「实际将受伤害」，吸满后剩余才扣血；全额吸收时 dmg=0，
        // 下方吸血词缀按 dmg=0 结算（玩家没掉血、攻击者不回血），口径自洽。
        // hurtDirectly 的直伤（地形/反弹/爆炸）不经本漏斗、不被护盾吸收——与护甲定值
        // 抵扣同口径（护甲也不管直伤），见 hurtDirectly 注释与 v3.15 自测。
        var shieldAbsorbed = 0
        if (shieldHp > 0 && dmg > 0) {
            shieldAbsorbed = min(shieldHp, dmg)
            shieldHp -= shieldAbsorbed
            dmg -= shieldAbsorbed
        }
        hp -= dmg
        // v3.20：总承伤按实际掉血计（护盾吸收量不算承伤，另有护盾飘字口径）；带来源
        // 的受击记方向供 GameView 画红弧（护盾全额吸收也算一次受击、同样给方向）
        statDmgTaken += dmg
        recordTaken(attacker?.let { "${monsterLabel(it)}的$how" } ?: "无主的流弹", dmg)   // v4.41
        if (attacker != null && (dmg > 0 || shieldAbsorbed > 0)) {
            lastHurtAngle = atan2(attacker.fy - fy, attacker.fx - fx)
            lastHurtT = HURT_DIR_TIME
        }
        sfx("hurt")
        if (dmg > 0) { hurtFlashT = HURT_FLASH_TIME; pulseHaptic(A11yLogic.HAPTIC_HURT) }  // v4.28 红闪；v4.47 震动
        invulnT = HURT_INVULN
        calmT = 0f
        // v4.7：受伤震屏按实际掉血分级（小伤微震/大伤强震）；打击感关 → 回旧固定 0.32
        shake = max(shake, if (feelFxOn) hurtShakeOf(dmg, maxHp) else 0.32f)
        if (shieldAbsorbed > 0) floaters.add(FloatText(fx, fy - 1.05f, 0.8f, "护盾 -$shieldAbsorbed", 0xFF9ED8FF.toInt(), true))
        if (dmg > 0) floaters.add(FloatText(fx, fy - 0.75f, 0.8f, "-$dmg", 0xFFFF5E5E.toInt(), true))
        spawnParticle(fx, fy, 0xFFE03B3B.toInt(), 6, 2.4f)
        if (hp <= 0) {
            lethalSource = attacker?.let { "${monsterLabel(it)}的$how" } ?: "无主的流弹"   // v3.7：死因
            lethalDmg = dmg
            onPlayerDeath()
        }
        // v3.2：吸血词缀——攻击者按玩家实际所受伤害（减伤结算后的 dmg）的 50% 回自己的血；
        // 挡下时本函数已在上方 return 0、不进此处。直接写 hp（不经任何伤害/治疗结算路径），
        // 无递归；表现与祭司治疗同色系（绿字 + 绿粒子）。Boss 不带词缀（生成口径），天然不触发。
        // v4.56：真死亡（state 已切 DEAD）后不再结算吸血/汲能；复活币复活
        // 时 state 仍 PLAYING，保持原行为
        if (state == STATE_PLAYING && attacker != null && attacker.hp > 0 && attacker.affixes and (1 shl AFX_LEECH) != 0) {
            val real = min((dmg * LEECH_FRACTION).toInt(), attacker.maxHp - attacker.hp)
            if (real > 0) {
                attacker.hp += real
                floaters.add(FloatText(attacker.fx, attacker.fy - attacker.radius - 0.45f, 0.6f,
                    "+$real", 0xFF7BE382.toInt(), false))
                spawnParticle(attacker.fx, attacker.fy, 0xFF7BE382.toInt(), 3, 1.2f)
            }
        }
        // v4.54 汲能词缀：命中玩家偷取最大能量 6%（玩家侧全局冷却防多精英/多段
        // 叠抽；护盾全额吸收也算命中，与吸血不同——吸血按实际掉血、汲能按命中。
        // 只动 energy 标量与飘字，无递归）
        if (state == STATE_PLAYING && attacker != null && attacker.hp > 0 && drainCdT <= 0f &&
            attacker.affixes and (1 shl AFX_DRAIN) != 0) {
            val stolen = min(MAX_ENERGY * DRAIN_FRAC, energy)
            if (stolen > 0f) {
                energy -= stolen
                drainCdT = DRAIN_CD
                floaters.add(FloatText(fx, fy - 1.15f, 0.6f,
                    "汲能 -${stolen.toInt()}", 0xFF9ED8FF.toInt(), false))
                spawnParticle(fx, fy, 0xFF9ED8FF.toInt(), 3, 1.2f)
            }
        }
        return dmg
    }

    // ================= 怪物 AI（仅玩家所在房间激活） =================

    // v4.56：怪物快照缓冲复用（旧版每 tick new ArrayList + contains O(n)
    // 扫描合计 O(n^2)；现缓冲 clear+addAll、存活读 m.dead 标志）
    private val monsterSnapshotBuf = ArrayList<Monster>()
    private fun updateMonsters(dt: Float) {
        val pc = playerCell()
        monsterSnapshotBuf.clear(); monsterSnapshotBuf.addAll(monsters)
        for (m in monsterSnapshotBuf) {
            if (m.dead) continue
            if (m.flashT > 0) m.flashT -= dt
            if (m.roomCell != pc) continue
            if (m.fireCd > 0) m.fireCd -= dt
            if (m.slowT > 0) m.slowT -= dt
            if (m.frostStackCd > 0) m.frostStackCd -= dt
            if (m.thornsCd > 0) m.thornsCd -= dt
            if (m.blockFxCd > 0) m.blockFxCd -= dt
            if (m.slowT <= 0f && m.freezeT <= 0f) m.frostStacks = 0

            // 毒伤
            if (m.poisonT > 0f) {
                m.poisonT -= dt
                m.poisonTick += dt
                if (m.poisonTick >= 0.5f) {
                    m.poisonTick = 0f
                    val pd = max(1, (m.poisonDps * 0.5f).toInt())
                    m.hp -= pd; statDmgDealt += pd; dmgBySrc[SRC_OTHER] += pd   // v4.7：毒 tick 计入构成（来源混合归持续/地形）
                    spawnParticle(m.fx, m.fy, 0xFF7BE382.toInt(), 2, 1.2f)
                    // v4.13：毒 tick 致死——带武器毒层（poisonLayers 只由毒弩命中叠加）
                    // 记毒弩本型；纯天赋叠毒（poisonStacks）不记，与天赋击杀不记同口径
                    if (m.hp <= 0) { killMonster(m, if (m.poisonLayers > 0) WP_POISON else -1); continue }
                }
                if (m.poisonT <= 0f) { m.poisonStacks = 0; m.poisonLayers = 0 }   // v3.11：武器毒层随毒到期一同清零
            }
            // 燃烧（天赋烈焰附魔）
            if (m.burnT > 0f) {
                m.burnT -= dt
                m.burnTick += dt
                spawnParticle(m.fx, m.fy, 0xFFFF8A3B.toInt(), 1, 1.2f)
                if (m.burnTick >= 0.5f) {
                    m.burnTick = 0f
                    val bd = max(1, (m.burnDps * 0.5f).toInt())
                    m.hp -= bd; statDmgDealt += bd; dmgBySrc[SRC_OTHER] += bd   // v4.7：燃 tick 同口径
                    if (m.hp <= 0) { killMonster(m); continue }
                }
            }
            // 地形伤害（怪物同样受地刺/毒池影响；v4.69 核实同帧去重：单一
            // hazardT 累加器、tick 后清零，击退落入只抬累加器不直伤——同帧
            // 至多结算一次，v469test 断言覆盖）
            val mTile = tile(m.fx.toInt(), m.fy.toInt())
            if (mTile == T_SPIKES || mTile == T_POISON || isLavaTile(mTile)) {   // v4.68 熔岩怪同吃
                m.hazardT += dt
                if (m.hazardT >= HAZARD_TICK) {
                    m.hazardT = 0f
                    m.hp -= 4; statDmgDealt += 4; dmgBySrc[SRC_OTHER] += 4   // v4.7：地形 tick 同口径
                    m.flashT = 0.09f
                    if (m.hp <= 0) {   // v4.45：陷阱致死计借地形击杀+飘字
                        envKills++
                        floaters.add(FloatText(m.fx, m.fy - m.radius - 0.95f - (envKills % 3) * 0.35f, 0.9f, "借地形！", 0xFFFFD84A.toInt(), true))   // v4.45修复轮: 多杀飘字错峰防堆叠
                        killMonster(m); continue
                    }
                }
            } else m.hazardT = 0f

            // 击退位移
            // v2.4：冲锋兽冲锋中（mode=2）不吃击退——击退量直接清零，不让它在冲锋结束后补位移；
            // 蓄力期（mode=1）击退照常生效但冲锋方向已锁定不改向，预警只能被击杀/冻结打断
            if (m.type == M_CHARGER && m.mode == 2) { m.kbx = 0f; m.kby = 0f }
            else if (abs(m.kbx) > 0.05f || abs(m.kby) > 0.05f) {
                val np = moveCircle(m.fx, m.fy, m.kbx * dt, m.kby * dt, m.radius)
                m.fx = np[0]; m.fy = np[1]
                // v4.45：击退落入地刺/毒池即时触发（不等0.7s tick）——把怪推进陷阱是主动战术
                val kbTile = tile(m.fx.toInt(), m.fy.toInt())
                if (kbTile == T_SPIKES || kbTile == T_POISON || isLavaTile(kbTile))   // v4.68 熔岩同口径
                    m.hazardT = max(m.hazardT, HAZARD_TICK - 0.01f)
                val decay = max(0f, 1f - 9f * dt)
                m.kbx *= decay; m.kby *= decay
            }

            // 冻结：不能动也不能打（状态伤害照常结算）
            if (m.freezeT > 0f) {
                m.freezeT -= dt
                continue
            }

            // v2.4：Boss 狂暴帧检——毒/燃/地形等绕过 damageMonster 的掉血路径把 Boss 压到
            // 半血以下时，也在此补触发（与 damageMonster 内的挂钩共用一次性标志，不重复）
            if (m.isBoss && !m.isEcho && !m.enraged && m.hp in 1..m.maxHp / 2) triggerEnrage(m)

            // v4.69：Boss 阶段帧检——蓄势递减中不触发下一阶段（阶段锁）；
            // 跳劈/冲锋招式中延后；阶段只进不退（回血路径不存在，标记防重播）
            if (m.isBoss && !m.isEcho && m.hp > 0) {
                if (m.phaseShiftT > 0f) m.phaseShiftT -= dt
                else if (m.leapPhase == 0 && !(m.type == M_ABYSS && m.mode != 0)) {
                    val ph = bossPhaseNow(m)
                    if (ph > m.bossPhase) triggerBossPhase(m, ph)
                }
            }

            val dx = fx - m.fx; val dy = fy - m.fy
            val dist = hypot(dx, dy)
            if (dist > 0.001f) m.faceAngle = atan2(dy, dx)

            // v3.21：转火目标——只有 ALLY_TARGET_TYPES 的近战怪会转火唤魂者的骷髅盟友：
            // 被盟友打过（allyAggroT 在场）或盟友比玩家近 1 格以上才转（优先级口径：
            // 玩家贴身时近战怪仍先压玩家，不会被盟友轻易拉走）。tdx/tdy/tdist 是本帧
            // 「追击目标」口径，供近战分支的移动与技能触发使用；dx/dy/dist 仍是玩家
            // 口径——远程开火、扇射、法阵、接触伤害、闪现都按玩家结算，不被转火污染。
            // 远程怪/Boss/镜像/冲锋兽/自爆怪永不转火（见 ALLY_TARGET_TYPES 注释）。
            val allyM = ally
            val targetingAlly = allyM!= null && allyT > 0f && m.type in ALLY_TARGET_TYPES &&
            allyM.roomCell == m.roomCell &&
            (m.allyAggroT > 0f || hypot(allyM.fx - m.fx, allyM.fy - m.fy) < dist - 1f)
            // v4.70：雇佣兵转火（同盟友口径：被打过或比玩家近 1 格以上；盟友优先于雇佣兵，
            // 防双随从仇恨抖动——同一怪同一帧只追一个目标）
            val mercM = if (mercAlive()) merc else null
            val targetingMerc =!targetingAlly && mercM!= null && m.type in ALLY_TARGET_TYPES &&
            mercM.roomCell == m.roomCell &&
            (m.mercAggroT > 0f || hypot(mercM.fx - m.fx, mercM.fy - m.fy) < dist - 1f)
            val tdx = when { targetingAlly -> allyM!!.fx - m.fx; targetingMerc -> mercM!!.fx - m.fx; else -> dx}
            val tdy = when { targetingAlly -> allyM!!.fy - m.fy; targetingMerc -> mercM!!.fy - m.fy; else -> dy}
            val tdist = hypot(tdx, tdy)
            // v3.2：疾影闪现——计时到点、距离在 [BLINK_MIN_DIST, BLINK_MAX_DIST]、视线无遮挡时，
            // 沿玩家方向以 0.1 格小步 moveCircle 推进（撞墙即停、不穿墙不穿柱），最多 BLINK_DIST 格、
            // 不贴到玩家身上（停在接触距离外）。冲锋兽蓄力/冲锋/眩晕与自爆怪引信中不闪（行为优先）。
            // 闪现后本帧的 dx/dy/dist 仍是闪前值（单帧方向偏差可接受，与既有径向怪同口径）。
            if (m.affixes and (1 shl AFX_BLINK) != 0) {
                if (m.blinkCd > 0f) m.blinkCd -= dt
                else if (dist >= BLINK_MIN_DIST && dist <= BLINK_MAX_DIST &&
                    lineOfSight(m.fx, m.fy, fx, fy) &&
                    !(m.type == M_CHARGER && m.mode != 0) && !(m.type == M_BOMBER && m.mode == 1)) {
                    spawnParticle(m.fx, m.fy, 0xFF9FD8FF.toInt(), 6, 1.6f)
                    var moved = 0f
                    val stopDist = m.radius + PLAYER_RADIUS + 0.15f
                    while (moved < BLINK_DIST) {
                        val ddx = fx - m.fx; val ddy = fy - m.fy
                        val dd = hypot(ddx, ddy)
                        if (dd <= stopDist || dd < 0.001f) break
                        val step = min(0.1f, dd - stopDist)
                        val ox = m.fx; val oy = m.fy
                        val np = moveCircle(m.fx, m.fy, ddx / dd * step, ddy / dd * step, m.radius)
                        m.fx = np[0]; m.fy = np[1]
                        val realStep = hypot(m.fx - ox, m.fy - oy)
                        if (realStep < step * 0.5f) break   // 被墙/柱挡住：停在原地，不穿障
                        moved += step
                    }
                    if (moved > 0f) {
                        // v4.10：潜行怪疾影闪现强制显形（隐身+闪现双不可读，闪完露 0.8 秒）
                        if (m.type == M_STALKER) m.revealedT = max(m.revealedT, 0.8f)
                        spawnParticle(m.fx, m.fy, 0xFF9FD8FF.toInt(), 6, 1.6f)
                        floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.55f, "疾影", 0xFF9FD8FF.toInt(), false))
                    }
                    m.blinkCd = BLINK_CD
                }
            }

            if (m.teleportCd > 0f) m.teleportCd -= dt   // v4.14：传送词缀冷却（同房激活时推进，同 blinkCd 口径）
            // v3.21：瞬时计时递减（加速剩余 / 转火保持 / 盟友驱散节拍 / 哥布林逃跑冷却）
            if (m.helpBuffT > 0f) m.helpBuffT -= dt
            if (m.allyAggroT > 0f) m.allyAggroT -= dt
            if (m.mercAggroT > 0f) m.mercAggroT -= dt // v4.70
            if (m.contactCd > 0f) m.contactCd -= dt
            if (m.fleeCd > 0f) m.fleeCd -= dt
            // v3.25：再生词缀——脱战（距上次受击 ≥ REGEN_DELAY）后按秒回血（小数累加器
            // 满 1 点落 hp；只写自身字段、不动集合，迭代内安全）。本函数只激活玩家所在
            // 房间的怪（上方 roomCell 门控），故再生也只在同房时推进——风筝拉扯超过
            // 3 秒不输出，它就开始回血，逼玩家保持压制。
            m.hurtAgoT += dt
            if (m.affixes and (1 shl AFX_REGEN) != 0 && m.hp in 1 until m.maxHp &&
                m.hurtAgoT >= REGEN_DELAY) {
                m.regenAcc += m.maxHp * REGEN_RATE * dt
                val heal = m.regenAcc.toInt()
                if (heal > 0) {
                    m.regenAcc -= heal.toFloat()
                    m.hp = min(m.maxHp, m.hp + heal)
                }
                if (m.regenFxT > 0f) m.regenFxT -= dt
                else {
                    m.regenFxT = 1f
                    spawnParticle(m.fx, m.fy, 0xFF7BE382.toInt(), 2, 1.2f)
                }
            }
            // v3.25：狂怒词缀——首次跌破血线时播一次浮字（伤害/移速乘区分别在
            // damagePlayer 与下方 speedMul 现算判定，不另存激活态）
            if (!m.furyShown && m.affixes and (1 shl AFX_FURY) != 0 &&
                m.hp in 1..(m.maxHp * FURY_HP_FRAC).toInt()) {
                m.furyShown = true
                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.7f, "狂怒！", 0xFFFF7043.toInt(), true))
            }
            // v3.21：残血呼救——召唤师/祭司血量首次跌破 35% 时呼救一次：同房非 Boss
            // 怪全体加速 HELP_BUFF_TIME 秒（helpBuffT 与祭司加速术共用一条状态）；
            // 只改字段不增删集合，snapshot 迭代内安全
            if (!m.shoutDone && (m.type == M_SUMMONER || m.type == M_PRIEST) &&
                m.hp in 1..(m.maxHp * SHOUT_HP_FRAC).toInt()) {
                m.shoutDone = true
                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.8f, "呼救！", 0xFFFFD75E.toInt(), true))
                for (o in monsters) {
                    if (o !== m && o.roomCell == m.roomCell && !o.isBoss) {
                        o.helpBuffT = max(o.helpBuffT, HELP_BUFF_TIME)
                    }
                }
            }

            val speedMul = (if (m.slowT > 0f) 0.5f else 1f) *
                // v3.2：疾行与疾影的移速同为 ×1.4——同怪双持时只取一份、不叠乘（闪现才是疾影的本体）
                (if (m.affixes and ((1 shl AFX_SPEED) or (1 shl AFX_BLINK)) != 0) 1.4f else 1f) *
                (if (m.helpBuffT > 0f) HELP_SPEED_MUL else 1f) *   // v3.21：呼救/加速术的加速状态
                (if (m.affixes and (1 shl AFX_FURY) != 0 &&
                    m.hp in 1..(m.maxHp * FURY_HP_FRAC).toInt()) FURY_SPEED_MUL else 1f) *   // v3.25：狂怒残血提速
                (if (championAuraActive(m)) CHAMPION_AURA_SPEED_MUL else 1f) *   // v4.5：冠军光环随从移速 +20%（现算）
                (if (m.enraged) ENRAGE_SPEED_MUL else 1f) *   // v2.4：Boss 狂暴移速 ×1.2
                diffSpeedMul() *   // v4.53：难度移速乘区（简单 ×1.0 逐值不变）
                contractMonSpeedMul() * factorMonSpeedMul() * terrainMonSpeedMul(m)   // v4.55 疾猎契约；v4.67 疾群 x1.08；v4.68 地貌
            val speed = MON_SPEED[m.type] * speedMul
            when (m.type) {
                M_SKELETON -> {
                    m.strafeT -= dt
                    if (m.strafeT <= 0f) { m.strafeT = 1.2f + rnd.nextFloat(); m.strafeDir = if (rnd.nextBoolean()) 1f else -1f }
                    // v2.2：径向进/退与环绕统一走 chaseMove（自带绕障）——旧版裸 moveCircle
                    // 直线顶墙，隔石柱对齐时进退两个方向都可能永久卡死（v1.7.6 只接了直线追击分支）。
                    // 卡死检测置 repathT 期间无视距离带，直追绕障先回到能射击的位置。
                    if (dist > 0.001f) {
                        val ux = dx / dist; val uy = dy / dist
                        // v3.21：风筝距离带——残血（≤30%）时距离带外扩（退带 3.6→5.2 /
                        // 进带 4.8→6.4），把玩家逼在更远处放箭；满血口径逐值不变。
                        // 被墙挡住停火调整由既有判读保证：开火须 LOS、贴墙退无可退时
                        // chaseMove 的绕障会把它带离墙角，不原地蹭墙。
                        val lowHp = m.hp <= (m.maxHp * SKELETON_LOW_HP_FRAC).toInt()
                        val bandLo = if (lowHp) 5.2f else 3.6f
                        val bandHi = if (lowHp) 6.4f else 4.8f
                        when {
                            m.repathT > 0f -> chaseMove(m, ux, uy, speed, dt)
                            dist > bandHi -> chaseMove(m, ux, uy, speed, dt)
                            dist < bandLo -> chaseMove(m, -ux, -uy, speed, dt)
                            else -> chaseMove(m, -uy * m.strafeDir, ux * m.strafeDir, speed, dt)
                        }
                    }
                    // v3.10：三连射的后续支——间隔到点且仍在射程/视线内才出膛（目标躲出
                    // 视线则这一支憋回去，连发队列随之作废，不隔墙补射）
                    if (m.burstLeft > 0) {
                        m.burstT -= dt
                        if (m.burstT <= 0f) {
                            if (dist <= SKELETON_RANGE && lineOfSight(m.fx, m.fy, fx, fy)) {
                                m.burstT = SKELETON_BURST_GAP
                                m.burstLeft--
                                val a = atan2(dy, dx) + (rnd.nextFloat() - 0.5f) * 0.12f
                                projectiles.add(Projectile(m.fx, m.fy, cos(a) * BONE_SPEED, sin(a) * BONE_SPEED,
                                    max(1, (m.atk * SKELETON_BURST_MUL).roundToInt()), false).apply { ownerId = m.id })
                            } else m.burstLeft = 0
                        }
                    }
                    if (m.fireCd <= 0f && dist <= SKELETON_RANGE && lineOfSight(m.fx, m.fy, fx, fy)) {
                        m.fireCd = SKELETON_FIRE_CD + rnd.nextFloat() * 0.5f
                        m.shotRound++
                        // v3.10：每第 3 轮改连发——首支即刻出膛（×0.7），余支进 burst 队列
                        val burst = m.shotRound % SKELETON_BURST_EVERY == 0
                        val a = atan2(dy, dx) + (rnd.nextFloat() - 0.5f) * 0.12f
                        val dmg = if (burst) max(1, (m.atk * SKELETON_BURST_MUL).roundToInt()) else m.atk
                        projectiles.add(Projectile(m.fx, m.fy, cos(a) * BONE_SPEED, sin(a) * BONE_SPEED, dmg, false).apply { ownerId = m.id })
                        if (burst) { m.burstLeft = SKELETON_BURST_COUNT - 1; m.burstT = SKELETON_BURST_GAP }
                    }
                }
                M_OGRE, M_DEMON -> {
                    // v3.17：食人魔跳劈状态机优先占用本帧（预警/腾空/硬直期间不移动不扇射）
                    val leaping = m.type == M_OGRE && updateOgreLeap(m, dt, dist)
                    // v3.17：魔王分身再召循环——分身存活时冷却恒满；分身不在场且本体
                    // 狂暴中，冷却递减到 0 再召（狂暴瞬间的那次在 triggerEnrage 里已召）
                    if (m.type == M_DEMON && !m.isEcho && m.enraged) {
                        if (monsters.any { it.isEcho && it.hp > 0 }) m.echoCd = ECHO_RESUMMON_CD * diffBossCdMul()
                        else {
                            m.echoCd -= dt
                            if (m.echoCd <= 0f) { summonEcho(m); m.echoCd = ECHO_RESUMMON_CD * diffBossCdMul() }
                        }
                    }
                    // v4.69：螺旋引导出弹（站桩逐发旋转；蓄势/跳劈期间暂停出弹）
                    if (!leaping && m.phaseShiftT <= 0f && m.spiralLeft > 0) {
                        m.spiralT -= dt
                        val gap = if (difficulty == DIFF_EASY) BOSS_SPIRAL_GAP_EASY else BOSS_SPIRAL_GAP
                        val step = if (difficulty == DIFF_EASY) BOSS_SPIRAL_STEP_EASY else BOSS_SPIRAL_STEP
                        val sdmg = max(1, (m.atk * BOSS_BARRAGE_DMG_MUL).roundToInt())
                        while (m.spiralT <= 0f && m.spiralLeft > 0) {
                            projectiles.add(Projectile(m.fx, m.fy,
                                cos(m.spiralA) * BOSS_SPIRAL_SPEED, sin(m.spiralA) * BOSS_SPIRAL_SPEED,
                                sdmg, false).apply { ownerId = m.id })
                            m.spiralA += step; m.spiralLeft--; m.spiralT += gap
                        }
                    }
                    if (!leaping && m.phaseShiftT <= 0f) {
                        // 螺旋引导期站桩不追击（可读的出弹源，清单轮 MiMo）
                        if (m.spiralLeft <= 0 && dist > m.radius + PLAYER_RADIUS + 0.05f) {
                            chaseMove(m, dx / dist, dy / dist, speed, dt)
                        }
                        if (m.fireCd <= 0f && dist <= 8.5f && lineOfSight(m.fx, m.fy, fx, fy)) {
                            // v2.4：狂暴后攻击间隔 ×0.7（扇形弹是 Boss 的主攻击节拍，接触伤害走全局节拍不缩放）
                            // v3.17：回声分身扇射更疏（ECHO_FAN_CD），且分身永不狂暴、不吃 ×0.7
                            // v4.69：间隔地板 0.9s（狂暴×难度乘区叠加后取 max，现行最小
                            // 1.79s 不受影响，纯防未来乘区叠穿可读上限）
                            m.fireCd = max(BOSS_FIRE_FLOOR, (if (m.type == M_DEMON) {
                                if (m.isEcho) ECHO_FAN_CD else BOSS_FAN_CD
                            } else BOSS_FAN_CD + 0.5f) *
                                (if (m.enraged) ENRAGE_FIRE_MUL else 1f) *
                                diffBossCdMul())   // v4.53：难度招式密度（简单逐值不变）
                            // v4.69：弹幕模式按阶段循环——一阶段恒扇形（逐值不变）；
                            // 二阶段扇/环交替；三阶段扇→环→螺旋。回声分身恒扇形。
                            val phase = if (m.isEcho) 0 else bossPhaseNow(m)
                            val pattern = when (phase) {
                                1 -> m.bossPattern % 2
                                2 -> m.bossPattern % 3
                                else -> 0
                            }
                            if (!m.isEcho) m.bossPattern++
                            val easyCut = if (difficulty == DIFF_EASY) 2 else 0
                            when (pattern) {
                                1 -> bossRing(m, ((if (m.type == M_DEMON) BOSS_RING_DEMON
                                else BOSS_RING_OGRE) * BOSS_DENSITY_MUL).roundToInt() - easyCut) // v4.70 密度旋钮（默认1.0不变）
                                2 -> {
                                    m.spiralLeft = ((if (m.type == M_DEMON) BOSS_SPIRAL_DEMON
                                    else BOSS_SPIRAL_OGRE) * BOSS_DENSITY_MUL).roundToInt() - easyCut // v4.70 密度旋钮
                                    m.spiralT = 0f
                                    m.spiralA = atan2(dy, dx)   // 螺旋自玩家方向起卷
                                    floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.7f,
                                        "螺旋弹幕！", 0xFFFF8A3B.toInt(), true))
                                }
                                else -> {
                                    val base = atan2(dy, dx)
                                    val n = if (m.type == M_DEMON) (if (m.isEcho) ECHO_FAN_COUNT else 5) else 3
                                    for (i in 0 until n) {
                                        val a = base + (i - (n - 1) / 2f) * 0.16f
                                        // v4.69：魔王三阶段扇形中央弹改追踪（kind=7，
                                        // 弹速 3.4、伤 ×0.9，限速转向见 updateProjectiles；
                                        // 发射浮字预警+异色渲染，复评修复轮公平化）
                                        if (m.type == M_DEMON && !m.isEcho && phase == 2 && i == (n - 1) / 2) {
                                            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.7f,
                                                "追踪弹！", 0xFFFF4FD8.toInt(), true))
                                            projectiles.add(Projectile(m.fx, m.fy,
                                                cos(a) * BOSS_HOMING_SPEED, sin(a) * BOSS_HOMING_SPEED,
                                                max(1, (m.atk * BOSS_HOMING_DMG_MUL).roundToInt()), false,
                                                life = if (difficulty == DIFF_EASY) BOSS_HOMING_LIFE_EASY
                                                    else BOSS_HOMING_LIFE,
                                                kind = 7).apply { ownerId = m.id })
                                        } else {
                                            projectiles.add(Projectile(m.fx, m.fy, cos(a) * 5f, sin(a) * 5f, m.atk, false).apply { ownerId = m.id })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                M_ABYSS -> {
                    // v3.24：深渊守望者——裂渊冲锋（复用 mode/stateT/chargeDx/chargeDy 状态机，
                    // 口径同冲锋兽：0 接近 / 1 蓄力 / 2 冲锋 / 3 眩晕）+ 深渊法阵（玩家脚下布圈）。
                    // 与现有两 Boss 不重复：食人魔是扇射+跳劈、魔王是扇射+召唤+分身，本体两招
                    // 都是「位置博弈」型（预警线躲冲锋、红圈躲法阵），无弹幕无召唤（狂暴通用
                    // 召唤在 triggerEnrage 收口，不在此分支）。
                    // v4.69：阶段蓄势期间深渊停招（冷却一并冻结，蓄势后恢复节拍）
                    if (m.phaseShiftT > 0f) {
                        // 蓄势停顿：不移动不开火（帧检处递减 phaseShiftT）
                    } else {
                    m.abyssChargeCd -= dt
                    m.abyssCircleCd -= dt
                    when (m.mode) {
                        1 -> { // 蓄力：原地闪烁预警，方向已锁定（预警线在 GameView 绘制）
                            m.flashT = 0.06f
                            m.stateT -= dt
                            if (m.stateT <= 0f) { m.mode = 2; m.stateT = ABYSS_CHARGE_TIME }
                        }
                        2 -> { // 直线冲锋（逐步 moveCircle 推进，不穿墙不穿柱）
                            m.stateT -= dt
                            val step = ABYSS_CHARGE_SPEED * dt
                            val ox = m.fx; val oy = m.fy
                            val np = moveCircle(m.fx, m.fy, m.chargeDx * step, m.chargeDy * step, m.radius)
                            m.fx = np[0]; m.fy = np[1]
                            val moved = hypot(m.fx - ox, m.fy - oy)
                            val chargeCdNext = (if (m.enraged) ABYSS_CHARGE_CD_ENRAGED else ABYSS_CHARGE_CD) * diffBossCdMul()   // v4.53
                            if (moved < step * 0.35f) {
                                m.mode = 3; m.stateT = ABYSS_STUN_TIME; m.secondCharge = false
                                m.abyssChargeCd = chargeCdNext
                                shake = max(shake, 0.3f)
                                spawnParticle(m.fx, m.fy, 0xFF2EC4B6.toInt(), 10, 2.6f)
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.7f, "撞墙眩晕！", 0xFFFFD75E.toInt(), true))
                            } else if (hypot(fx - m.fx, fy - m.fy) <= m.radius + PLAYER_RADIUS + 0.08f) {
                                // 冲锋命中：本体攻击 ×1.4 单次重击（damagePlayer 自带无敌帧口径），
                                // 命中后收招进冷却，contactTickT 对齐防同帧二次接触结算（同冲锋兽口径）
                                damagePlayer((m.atk * ABYSS_CHARGE_MUL).roundToInt(), m, "裂渊冲锋")
                                contactTickT = max(contactTickT, 0.5f)
                                spawnParticle(m.fx, m.fy, 0xFF2EC4B6.toInt(), 10, 2.8f)
                                m.mode = 0; m.secondCharge = false
                                m.abyssChargeCd = chargeCdNext
                            } else if (m.stateT <= 0f) {
                                // 狂暴二段连冲：力竭未命中且玩家仍在带内 + 视线内时以更短预警
                                // 立刻再冲一次（每轮至多一次，secondCharge 标记）；否则正常收招
                                if (m.enraged && !m.secondCharge && dist in 1.5f..6.5f &&
                                    lineOfSight(m.fx, m.fy, fx, fy)) {
                                    m.secondCharge = true
                                    m.mode = 1; m.stateT = ABYSS_CHARGE_WARN * 0.7f
                                    if (dist > 0.001f) { m.chargeDx = dx / dist; m.chargeDy = dy / dist }
                                    floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "连冲！", 0xFF2EC4B6.toInt(), true))
                                } else {
                                    m.mode = 0; m.secondCharge = false
                                    m.abyssChargeCd = chargeCdNext
                                }
                            }
                        }
                        3 -> { // 眩晕：受伤 +50%（在 damageMonster 里结算，同冲锋兽口径）
                            m.stateT -= dt
                            if (m.stateT <= 0f) m.mode = 0
                        }
                        else -> {
                            if (dist > m.radius + PLAYER_RADIUS + 0.05f) {
                                chaseMove(m, dx / dist, dy / dist, speed, dt)
                            }
                            // 冲锋触发：距离带内 + 视线无遮挡即锁定直线冲锋（不要求同行同列——
                            // Boss 房开阔，预警线给出完整轨迹，0.7 秒足够横移躲开）
                            if (m.abyssChargeCd <= 0f && dist in ABYSS_CHARGE_MIN..ABYSS_CHARGE_MAX &&
                                lineOfSight(m.fx, m.fy, fx, fy)) {
                                m.mode = 1; m.stateT = ABYSS_CHARGE_WARN; m.secondCharge = false
                                m.chargeDx = dx / dist; m.chargeDy = dy / dist
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "!", 0xFF2EC4B6.toInt(), true))
                            }
                            // 深渊法阵：玩家脚下 1 圈 + 环绕 n−1 圈（圈位在布圈瞬间锁定，
                            // 预警 1.0 秒后爆发——走位题，不是追踪弹）；狂暴后 4 圈且冷却缩短
                            if (m.abyssCircleCd <= 0f && dist <= ABYSS_CIRCLE_RANGE) {
                                m.abyssCircleCd = (if (m.enraged) ABYSS_CIRCLE_CD_ENRAGED else ABYSS_CIRCLE_CD) * diffBossCdMul()   // v4.53
                                val n = if (m.enraged) ABYSS_CIRCLE_COUNT_ENRAGED else ABYSS_CIRCLE_COUNT
                                val a0 = rnd.nextFloat() * 6.2832f
                                abyssCircles.add(AbyssCircle(fx, fy, ABYSS_CIRCLE_DELAY, m.atk))
                                for (i in 1 until n) {
                                    val a = a0 + i * (6.2832f / n)
                                    abyssCircles.add(AbyssCircle(
                                        fx + cos(a.toDouble()).toFloat() * ABYSS_CIRCLE_RING,
                                        fy + sin(a.toDouble()).toFloat() * ABYSS_CIRCLE_RING,
                                        ABYSS_CIRCLE_DELAY, m.atk))
                                }
                                spawnParticle(fx, fy, 0xFF2EC4B6.toInt(), 8, 2.2f)
                            }
                            // v4.69：深渊环射——二阶段起新增弹幕轴（此前无弹幕），
                            // 三阶段加密；冲锋/法阵节拍不变，环射独立冷却
                            val aPhase = bossPhaseNow(m)
                            if (aPhase >= 1) {
                                m.ringCd -= dt
                                if (m.ringCd <= 0f && dist <= 9f) {
                                    m.ringCd = (if (aPhase == 2) ABYSS_RING_CD3 else ABYSS_RING_CD2) *
                                        diffBossCdMul()
                                    bossRing(m, (if (aPhase == 2) BOSS_RING_ABYSS3
                                        else BOSS_RING_ABYSS2) -
                                        (if (difficulty == DIFF_EASY) 2 else 0))
                                }
                            }
                        }
                    }
                    }
                }
                M_CHARGER -> {
                    when (m.mode) {
                        1 -> { // 蓄力：原地闪烁预警，方向已锁定
                            m.flashT = 0.06f
                            m.stateT -= dt
                            if (m.stateT <= 0f) { m.mode = 2; m.stateT = 0.85f }
                        }
                        2 -> { // 直线冲锋（逐步 moveCircle 推进：不穿墙不穿柱，柱子挡冲锋是预期战术）
                            m.stateT -= dt
                            val step = 8.5f * dt
                            val ox = m.fx; val oy = m.fy
                            val np = moveCircle(m.fx, m.fy, m.chargeDx * step, m.chargeDy * step, m.radius)
                            m.fx = np[0]; m.fy = np[1]
                            val moved = hypot(m.fx - ox, m.fy - oy)
                            if (moved < step * 0.35f) {
                                m.mode = 3; m.stateT = 1.2f; m.secondCharge = false   // v3.21：撞墙眩晕——二段连冲作废
                                shake = max(shake, 0.22f)
                                spawnParticle(m.fx, m.fy, 0xFFBBBBCC.toInt(), 8, 2.4f)
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.7f, "撞墙眩晕！", 0xFFFFD75E.toInt(), true))
                            } else if (hypot(fx - m.fx, fy - m.fy) <= m.radius + PLAYER_RADIUS + 0.08f) {
                                // v2.4：冲锋命中玩家——按本体攻击 ×1.6 的单次重击结算（damagePlayer
                                // 自带无敌帧口径，翻滚/圣盾可躲），命中后冲锋结束进冷却，不再贴身补普通接触伤害
                                damagePlayer((m.atk * CHARGE_HIT_MUL).roundToInt(), m, "冲锋重击")   // v3.7：死因动作名
                                contactTickT = max(contactTickT, 0.5f)   // 与全局接触节拍对齐，防同帧二次结算
                                spawnParticle(m.fx, m.fy, 0xFFFF8A3B.toInt(), 8, 2.6f)
                                m.mode = 0; m.stateT = 0.9f; m.secondCharge = false   // v3.21：命中收招——二段连冲作废
                            } else if (m.stateT <= 0f) {
                                // v3.21：二段连冲——首冲力竭（没撞墙、没命中）且玩家仍在
                                // 1.5–6.5 格 + LOS 内时，概率立刻重新锁定方向、以更短
                                // 预警（×0.7）再冲一次；二段已用或条件不满足则正常收招
                                if (!m.secondCharge && rnd.nextFloat() < CHARGER_SECOND_CHANCE &&
                                    dist in 1.5f..6.5f && lineOfSight(m.fx, m.fy, fx, fy)) {
                                    m.secondCharge = true
                                    m.mode = 1; m.stateT = CHARGE_WARN_TIME * CHARGER_SECOND_WARN_MUL
                                    m.chargeDx = dx / dist; m.chargeDy = dy / dist
                                    floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "连冲！", 0xFFFF5E5E.toInt(), true))
                                } else {
                                    m.secondCharge = false
                                    m.mode = 0; m.stateT = 0.9f
                                }
                            }
                        }
                        3 -> { // 眩晕：受伤 +50%（在 damageMonster 里结算）
                            m.stateT -= dt
                            if (m.stateT <= 0f) { m.mode = 0; m.stateT = 0.9f; m.secondCharge = false }
                        }
                        else -> {
                            if (m.stateT > 0f) m.stateT -= dt
                            if (dist > m.radius + PLAYER_RADIUS + 0.02f && dist > 0.001f) {
                                chaseMove(m, dx / dist, dy / dist, speed, dt)
                            }
                            // v2.4 规格化触发：与玩家同行/同列（对齐容差 0.65 格）、距离 2–5 格、
                            // 无遮挡（视线被柱/墙挡住不触发）才进蓄力；预警 0.6 秒（地面预警线在
                            // GameView 按 chargeDx/Dy 绘制、遇墙截断），预警中方向锁定
                            if (m.stateT <= 0f && dist in 2f..5f &&
                                (abs(dx) < CHARGE_ALIGN_TOL || abs(dy) < CHARGE_ALIGN_TOL) &&
                                lineOfSight(m.fx, m.fy, fx, fy)) {
                                m.mode = 1; m.stateT = CHARGE_WARN_TIME
                                m.chargeDx = dx / dist; m.chargeDy = dy / dist
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "!", 0xFFFF5E5E.toInt(), true))
                            }
                        }
                    }
                }
                M_SUMMONER -> {
                    m.strafeT -= dt
                    if (m.strafeT <= 0f) { m.strafeT = 1.4f + rnd.nextFloat(); m.strafeDir = if (rnd.nextBoolean()) 1f else -1f }
                    // v2.2：与骷髅同理，径向进/退与环绕统一走 chaseMove 绕障；repathT 期间直追。
                    if (dist > 0.001f) {
                        val ux = dx / dist; val uy = dy / dist
                        when {
                            m.repathT > 0f -> chaseMove(m, ux, uy, speed, dt)
                            dist > 6.2f -> chaseMove(m, ux, uy, speed, dt)
                            dist < 4.2f -> chaseMove(m, -ux, -uy, speed, dt)
                            else -> chaseMove(m, -uy * m.strafeDir, ux * m.strafeDir, speed, dt)
                        }
                    }
                    m.summonCd -= dt
                    if (m.summonCd <= 0f) {
                        m.summonCd = 4.5f
                        val alive = monsters.count { it.summonerId == m.id }
                        if (alive < 3) {
                            val room = roomByCell(m.roomCell)
                            val spot = if (room != null) randomFreeTileInRoom(room) else null
                            if (spot != null) {
                                val s = makeMonster(M_SLIME, spot % W + 0.5f, spot / W + 0.5f, false)
                                s.summonerId = m.id
                                s.roomCell = m.roomCell
                                monsters.add(s)
                                spawnParticle(s.fx, s.fy, 0xFFB45EE0.toInt(), 10, 2.2f)
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.7f, "召唤！", 0xFFB45EE0.toInt(), false))
                            }
                        }
                    }
                }
                M_PRIEST -> {
                    // v2.4：远程站位（与召唤师同一径向距离带 4.2–6.2 格 + chaseMove 绕障 + 环绕走位）
                    m.strafeT -= dt
                    if (m.strafeT <= 0f) { m.strafeT = 1.4f + rnd.nextFloat(); m.strafeDir = if (rnd.nextBoolean()) 1f else -1f }
                    if (dist > 0.001f) {
                        val ux = dx / dist; val uy = dy / dist
                        when {
                            m.repathT > 0f -> chaseMove(m, ux, uy, speed, dt)
                            dist > 6.2f -> chaseMove(m, ux, uy, speed, dt)
                            dist < 4.2f -> chaseMove(m, -ux, -uy, speed, dt)
                            else -> chaseMove(m, -uy * m.strafeDir, ux * m.strafeDir, speed, dt)
                        }
                    }
                    // 治疗：每 PRIEST_HEAL_CD 秒给同房血量比例最低的非 Boss 同伴回血
                    // （排除自己与 Boss；须在 7 格内且视线无遮挡——隔柱奶不到，与冲锋兽同判读口径）。
                    // 回血量 = 6 + 2×层号（priestHealAmount），不超过目标缺失血量。
                    m.healCd -= dt
                    if (m.healCd <= 0f) {
                        val target = monsters.filter { it !== m && it.roomCell == m.roomCell &&
                            !it.isBoss && it.hp < it.maxHp &&
                            hypot(it.fx - m.fx, it.fy - m.fy) <= 7f &&
                            lineOfSight(m.fx, m.fy, it.fx, it.fy) }
                            .minByOrNull { it.hp.toFloat() / it.maxHp }
                        if (target != null) {
                            m.healCd = PRIEST_HEAL_CD
                            val amount = min(target.maxHp - target.hp, priestHealAmount(floor))
                            target.hp += amount
                            // 表现：绿色粒子沿光束路径 + 目标绿色回血浮字 + 治疗环特效（与喝药同款 FX_HEAL）
                            for (i in 0..4) {
                                val t = i / 4f
                                spawnParticle(m.fx + (target.fx - m.fx) * t, m.fy + (target.fy - m.fy) * t,
                                    0xFF7BE382.toInt(), 1, 0.8f)
                            }
                            spawnFx(FxSpecs.FX_HEAL, target.fx, target.fy)
                            floaters.add(FloatText(target.fx, target.fy - target.radius - 0.45f, 0.7f,
                                "+$amount", 0xFF7BE382.toInt(), false))
                        } else {
                            m.healCd = 0.5f   // 无可奶目标时短间隔复查，不把 CD 一次烧满
                        }
                    }
                    // 自身攻击：弱远程弹（低频低伤，本体攻击即 m.atk），与骷髅同弹道
                    if (m.fireCd <= 0f && dist <= SKELETON_RANGE && lineOfSight(m.fx, m.fy, fx, fy)) {
                        m.fireCd = PRIEST_FIRE_CD + rnd.nextFloat() * 0.5f
                        val a = atan2(dy, dx) + (rnd.nextFloat() - 0.5f) * 0.12f
                        projectiles.add(Projectile(m.fx, m.fy, cos(a) * BONE_SPEED, sin(a) * BONE_SPEED, m.atk, false).apply { ownerId = m.id })
                    }
                    // v3.21：第二招加速术——每 PRIEST_HASTE_CD 秒给 PRIEST_HASTE_RANGE 内
                    // LOS 可达的同房非 Boss 同伴全体上加速（helpBuffT 与呼救共用一条状态、
                    // 同 ×1.25 倍率，时长 3 秒短于呼救的 4 秒）；无同伴在场不烧冷却
                    // （0.5 秒复查，同治疗口径）。只改字段不增删集合，迭代内安全。
                    if (m.hasteCd > 0f) m.hasteCd -= dt
                    if (m.hasteCd <= 0f) {
                        val mates = monsters.filter { it !== m && it.roomCell == m.roomCell && !it.isBoss &&
                            hypot(it.fx - m.fx, it.fy - m.fy) <= PRIEST_HASTE_RANGE &&
                            lineOfSight(m.fx, m.fy, it.fx, it.fy) }
                        if (mates.isNotEmpty()) {
                            m.hasteCd = PRIEST_HASTE_CD
                            for (o in mates) {
                                o.helpBuffT = max(o.helpBuffT, PRIEST_HASTE_TIME)
                                spawnParticle(o.fx, o.fy, 0xFFFFD75E.toInt(), 4, 1.6f)
                            }
                            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.7f, "加速术！", 0xFFFFD75E.toInt(), false))
                        } else m.hasteCd = 0.5f
                    }
                }
                M_BOMBER -> {
                    if (m.mode == 1) { // 引信燃烧中：缓慢逼近，归零自爆
                        m.fuseT -= dt
                        m.flashT = 0.05f
                        if (dist > 0.6f && dist > 0.001f) {
                            // v2.2：引信逼近也走 chaseMove 绕障（旧版裸 moveCircle 隔柱会顶墙烧完引信原地自爆）
                            chaseMove(m, dx / dist, dy / dist, speed * 0.4f, dt)
                        }
                        if (m.fuseT <= 0f) { explodeBomber(m); continue }
                    } else {
                        // v3.21：第二招残血冲刺——血量 ≤35% 后移速 ×1.5 直扑玩家点引信
                        // （引信时长/爆炸规则不变，威胁来自它更难在贴身前点掉）；转入
                        // 冲刺的瞬间播一次浮字，之后靠速度本身读出来
                        val rush = m.hp <= (m.maxHp * BOMBER_RUSH_HP_FRAC).toInt()
                        if (rush && !m.desperate) {
                            m.desperate = true
                            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.6f, "加速冲刺！", 0xFFFF8A3B.toInt(), true))
                        }
                        if (dist > m.radius + PLAYER_RADIUS + 0.02f && dist > 0.001f) {
                            chaseMove(m, dx / dist, dy / dist, if (rush) speed * BOMBER_RUSH_MUL else speed, dt)
                        }
                        if (dist <= 1.15f) {
                            m.mode = 1; m.fuseT = 1.0f
                            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.6f, "💣!", 0xFFFF5E5E.toInt(), true))
                        }
                    }
                }
                M_GOBLIN -> {
                    // v3.10：招牌技疾跑——距离带 3–6 格 + LOS 时进 0.3 秒前摇（方向锁定
                    // 目标当时位置、浮字「！」预警，与冲锋兽同 mode/stateT/chargeD 口径），
                    // 随后 0.9 秒以 ×2.2 移速沿锁定方向突进（chaseMove 绕障、不穿墙），CD 4 秒。
                    // v3.21：残血逃跑——血量 ≤30% 且逃跑冷却完毕时转身逃 GOBLIN_FLEE_TIME
                    // 秒（背离玩家、走 chaseMove 绕障），逃跑中不疾跑；冷却 8 秒内照常战斗、
                    // 不连逃。移动与疾跑触发走转火口径（tdx/tdist）：被盟友拉住仇恨时扑盟友。
                    if (m.dashCd > 0f) m.dashCd -= dt
                    if (m.fleeT <= 0f && m.mode == 0 && m.fleeCd <= 0f &&
                        m.hp in 1..(m.maxHp * FLEE_HP_FRAC).toInt()) {
                        m.fleeT = GOBLIN_FLEE_TIME; m.fleeCd = GOBLIN_FLEE_CD
                        floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.6f, "逃跑！", 0xFF9FD8FF.toInt(), false))
                    }
                    if (m.fleeT > 0f) {
                        m.fleeT -= dt
                        if (dist > 0.001f) chaseMove(m, -dx / dist, -dy / dist, speed, dt)
                    } else when (m.mode) {
                        1 -> { // 前摇：原地压低身形（闪烁提示），不移动
                            m.flashT = 0.06f
                            m.stateT -= dt
                            if (m.stateT <= 0f) { m.mode = 2; m.stateT = GOBLIN_DASH_TIME }
                        }
                        2 -> { // 疾跑：锁定方向突进（贴身接触伤害走全局节拍，不另结算）
                            m.stateT -= dt
                            chaseMove(m, m.chargeDx, m.chargeDy, speed * GOBLIN_DASH_MUL, dt)
                            if (m.stateT <= 0f) { m.mode = 0; m.dashCd = GOBLIN_DASH_CD }
                        }
                        else -> {
                            if (tdist > m.radius + PLAYER_RADIUS + 0.02f && tdist > 0.001f) {
                                chaseMove(m, tdx / tdist, tdy / tdist, speed, dt)
                            }
                            if (m.dashCd <= 0f && tdist in GOBLIN_DASH_MIN..GOBLIN_DASH_MAX &&
                                lineOfSight(m.fx, m.fy, m.fx + tdx, m.fy + tdy)) {
                                m.mode = 1; m.stateT = GOBLIN_DASH_WARN
                                m.chargeDx = tdx / tdist; m.chargeDy = tdy / tdist
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "!", 0xFFFF5E5E.toInt(), true))
                            }
                        }
                    }
                }
                M_ORC -> {
                    // v3.10：招牌技旋风斩——玩家进入 1.6 格触发 0.5 秒蓄力（GameView 按
                    // mode=1 画地面红圈预警），蓄满对圈内玩家结算攻击 ×1.3；蓄力中被击杀
                    // 随怪消亡、不放（killMonster 移除后本分支不再执行）。CD 4 秒。
                    if (m.spinCd > 0f) m.spinCd -= dt
                    if (m.mode == 1) {
                        m.stateT -= dt
                        if (m.stateT <= 0f) {
                            m.mode = 0; m.spinCd = ORC_SPIN_CD
                            spawnParticle(m.fx, m.fy, 0xFFFF8A3B.toInt(), 10, 3f)
                            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.5f, 0.7f, "旋风斩！", 0xFFFF8A3B.toInt(), true))
                            if (hypot(fx - m.fx, fy - m.fy) <= ORC_SPIN_RANGE + PLAYER_RADIUS) {
                                damagePlayer((m.atk * ORC_SPIN_MUL).roundToInt(), m, "旋风斩")   // 死因动作名同冲锋口径
                            }
                            // v3.21：旋风斩是无差别 AoE——圈内的盟友同样吃驱散（与转火接触同一代价口径）
                            val spinAlly = ally
                            if (spinAlly != null && allyT > 0f &&
                                hypot(spinAlly.fx - m.fx, spinAlly.fy - m.fy) <= ORC_SPIN_RANGE + spinAlly.radius) {
                                allyT -= ALLY_DESTAB_HIT
                                spawnParticle(spinAlly.fx, spinAlly.fy, 0xFF9FD8FF.toInt(), 6, 2f)
                            }
                            // v4.70 复评修复：旋风斩 AoE 同样打雇佣兵（无差别范围伤口径）
                            if (mercAlive() && hypot(merc!!.fx - m.fx, merc!!.fy - m.fy) <= ORC_SPIN_RANGE + merc!!.radius) {
                                damageMerc((m.atk * ORC_SPIN_MUL).roundToInt())
                            }
                        }
                    } else {
                        // v3.21：移动与触发走转火口径（tdx/tdist）——扑盟友时旋风斩照样蓄力
                        if (tdist > m.radius + PLAYER_RADIUS + 0.02f && tdist > 0.001f) {
                            chaseMove(m, tdx / tdist, tdy / tdist, speed, dt)
                        }
                        if (m.spinCd <= 0f && tdist <= ORC_SPIN_RANGE && tdist > 0.001f) {
                            m.mode = 1; m.stateT = ORC_SPIN_WARN
                            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "!", 0xFFFF5E5E.toInt(), true))
                        }
                    }
                }
                M_SLIME -> { // 史莱姆：直线接近（带绕障）；v3.21 移动走转火口径
                    if (tdist > m.radius + PLAYER_RADIUS + 0.02f && tdist > 0.001f) {
                        chaseMove(m, tdx / tdist, tdy / tdist, speed, dt)
                    }
                }
                M_SHIELD -> {
                    // v3.21：第二招举盾冲锋——mode 1 预警 0.5 秒（闪烁 + 「！」浮字，
                    // 方向锁定玩家当时位置，与冲锋兽同口径）；mode 2 沿锁定方向以
                    // SHIELD_CHARGE_SPEED 短冲：命中玩家按攻击 ×1.2 结算收招，撞墙/
                    // 超时力竭收招（盾卫不眩晕自己），冷却 5 秒。冲锋期间正面格挡照常
                    // 生效（格挡在 damageMonster 按朝向角结算、冲锋朝向即玩家方向）。
                    // 移动走转火口径，但冲锋触发只对玩家（转火盟友时只贴身驱散、不冲锋）。
                    if (m.shieldChargeCd > 0f) m.shieldChargeCd -= dt
                    when (m.mode) {
                        1 -> { // 预警：原地举盾（闪烁提示），不移动
                            m.flashT = 0.06f
                            m.stateT -= dt
                            if (m.stateT <= 0f) { m.mode = 2; m.stateT = SHIELD_CHARGE_TIME }
                        }
                        2 -> { // 直线冲锋（逐步 moveCircle：不穿墙不穿柱）
                            m.stateT -= dt
                            val step = SHIELD_CHARGE_SPEED * dt
                            val ox = m.fx; val oy = m.fy
                            val np = moveCircle(m.fx, m.fy, m.chargeDx * step, m.chargeDy * step, m.radius)
                            m.fx = np[0]; m.fy = np[1]
                            val moved = hypot(m.fx - ox, m.fy - oy)
                            if (moved < step * 0.35f) {
                                m.mode = 0; m.shieldChargeCd = SHIELD_CHARGE_CD   // 撞墙力竭
                            } else if (hypot(fx - m.fx, fy - m.fy) <= m.radius + PLAYER_RADIUS + 0.08f) {
                                damagePlayer((m.atk * SHIELD_CHARGE_MUL).roundToInt(), m, "盾卫冲锋")
                                contactTickT = max(contactTickT, 0.5f)
                                spawnParticle(m.fx, m.fy, 0xFF7FA8C9.toInt(), 8, 2.6f)
                                m.mode = 0; m.shieldChargeCd = SHIELD_CHARGE_CD
                            } else if (m.stateT <= 0f) {
                                m.mode = 0; m.shieldChargeCd = SHIELD_CHARGE_CD   // 力竭
                            }
                        }
                        else -> {
                            if (tdist > m.radius + PLAYER_RADIUS + 0.02f && tdist > 0.001f) {
                                chaseMove(m, tdx / tdist, tdy / tdist, speed, dt)
                            }
                            if (!targetingAlly && m.shieldChargeCd <= 0f &&
                                dist in SHIELD_CHARGE_MIN..SHIELD_CHARGE_MAX &&
                                lineOfSight(m.fx, m.fy, fx, fy)) {
                                m.mode = 1; m.stateT = SHIELD_CHARGE_WARN
                                m.chargeDx = dx / dist; m.chargeDy = dy / dist
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "!", 0xFFFF5E5E.toInt(), true))
                            }
                        }
                    }
                }
                M_THIEF -> {
                    // v3.21：盗贼——贴身偷窃 + 逃窜状态机（mode 0 寻猎 / mode 1 逃窜）。
                    // 偷窃只对玩家（金币在玩家身上）：接触距离内、无赃款、冷却完毕、
                    // 玩家有钱才下手；偷窃量 = 15 + 3×有效层（effFloor 与数值漏斗同口径），
                    // 不超过玩家现有金币（玩家没钱时它就是只快脆的普通怪）。
                    // 逃窜 THIEF_FLEE_TIME 秒（移速 ×1.6 背离玩家、chaseMove 绕障）：逃满
                    // 赃款没收清零 + 进再偷冷却；逃窜中被杀走 killMonster 的双倍奉还。
                    // 移动走转火口径：被盟友拉住仇恨时先扑盟友（偷窃仍只认玩家距离）。
                    if (m.stealCd > 0f) m.stealCd -= dt
                    if (m.mode == 1) {
                        m.stateT -= dt
                        if (dist > 0.001f) chaseMove(m, -dx / dist, -dy / dist, speed * THIEF_FLEE_SPEED_MUL, dt)
                        if (m.stateT <= 0f) {
                            if (m.stolenGold > 0) {
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.8f, "盗贼逃掉了！赃款被没收", 0xFFFF8A3B.toInt(), true))
                                say("盗贼带着 ${m.stolenGold} 金币逃掉了！")
                                m.stolenGold = 0
                            }
                            m.mode = 0; m.stealCd = THIEF_STEAL_CD
                        }
                    } else {
                        if (tdist > m.radius + PLAYER_RADIUS + 0.02f && tdist > 0.001f) {
                            chaseMove(m, tdx / tdist, tdy / tdist, speed, dt)
                        }
                        if (m.stolenGold == 0 && m.stealCd <= 0f &&
                            dist <= m.radius + PLAYER_RADIUS + 0.10f) {
                            val amt = min(gold, THIEF_STEAL_BASE + THIEF_STEAL_PER_FLOOR * effFloor())
                            if (amt > 0) {
                                gold -= amt
                                m.stolenGold = amt
                                m.mode = 1; m.stateT = THIEF_FLEE_TIME
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.9f, "被偷走 $amt 金币！", 0xFFF5C542.toInt(), true))
                                say("盗贼偷走了 $amt 金币！追上击杀，赃款双倍奉还！")
                                sfx("coin")
                            }
                        }
                    }
                }
                M_MIRROR -> {
                    // v3.21：镜像——距离带 2.5–4 格游走（chaseMove 绕障，风筝口径同骷髅），
                    // 按 mirrorKind 模仿玩家武器打法（近战突进/远程扇射/法术脚下法阵）；
                    // 永远只打玩家本人（不在转火名单内），接触伤害走全局节拍。
                    m.strafeT -= dt
                    if (m.strafeT <= 0f) { m.strafeT = 1.3f + rnd.nextFloat(); m.strafeDir = if (rnd.nextBoolean()) 1f else -1f }
                    if (dist > 0.001f && m.mode != 1) {
                        val ux = dx / dist; val uy = dy / dist
                        when {
                            m.repathT > 0f -> chaseMove(m, ux, uy, speed, dt)
                            dist > MIRROR_BAND_MAX -> chaseMove(m, ux, uy, speed, dt)
                            dist < MIRROR_BAND_MIN -> chaseMove(m, -ux, -uy, speed, dt)
                            else -> chaseMove(m, -uy * m.strafeDir, ux * m.strafeDir, speed, dt)
                        }
                    }
                    // 法术型法阵待爆结算（红圈预警在 GameView 按 circleT/circleX/Y 绘制）：
                    // 到点对圈内玩家结算攻击 ×1.1，走位离开圈即免伤
                    if (m.circleT > 0f) {
                        m.circleT -= dt
                        if (m.circleT <= 0f) {
                            spawnParticle(m.circleX, m.circleY, 0xFF7FE3FF.toInt(), 14, 3f)
                            if (hypot(fx - m.circleX, fy - m.circleY) <= MIRROR_CIRCLE_RADIUS + PLAYER_RADIUS) {
                                damagePlayer((m.atk * MIRROR_CIRCLE_MUL).roundToInt(), m, "镜像法阵")
                            }
                        }
                    }
                    // 近战型突进（mode 1）：沿锁定方向高速突进，贴身结算本体攻击后收招
                    if (m.mode == 1) {
                        m.stateT -= dt
                        chaseMove(m, m.chargeDx, m.chargeDy, speed * MIRROR_DASH_SPEED_MUL, dt)
                        if (hypot(fx - m.fx, fy - m.fy) <= m.radius + PLAYER_RADIUS + 0.10f) {
                            damagePlayer(m.atk, m, "镜像突进")
                            contactTickT = max(contactTickT, 0.5f)
                            m.mode = 0
                        } else if (m.stateT <= 0f) m.mode = 0
                    }
                    // 模仿攻击节拍：8.5 格 + LOS 内按模仿型出手（与 Boss 扇射同射程口径）
                    if (m.mirrorAtkCd > 0f) m.mirrorAtkCd -= dt
                    if (m.mirrorAtkCd <= 0f && m.mode != 1 && m.circleT <= 0f &&
                        dist <= 8.5f && dist > 0.001f && lineOfSight(m.fx, m.fy, fx, fy)) {
                        m.mirrorAtkCd = MIRROR_ATK_CD
                        when (m.mirrorKind) {
                            MIRROR_KIND_MELEE -> if (dist >= 1.2f) {
                                m.mode = 1; m.stateT = MIRROR_DASH_TIME
                                m.chargeDx = dx / dist; m.chargeDy = dy / dist
                            } else {
                                damagePlayer(m.atk, m, "镜像挥砍")
                                contactTickT = max(contactTickT, 0.5f)
                            }
                            MIRROR_KIND_RANGED -> {
                                val base = atan2(dy, dx)
                                for (i in -1..1) {
                                    val a = base + i * 0.16f
                                    projectiles.add(Projectile(m.fx, m.fy, cos(a) * 5f, sin(a) * 5f,
                                        max(1, (m.atk * MIRROR_RANGED_MUL).roundToInt()), false).apply { ownerId = m.id })
                                }
                            }
                            else -> { // 法术型：在玩家脚下布法阵（位置锁定生成瞬间，靠走位躲）
                                m.circleX = fx; m.circleY = fy; m.circleT = MIRROR_CIRCLE_DELAY
                                floaters.add(FloatText(fx, fy - 1f, 0.55f, "法阵！", 0xFF7FE3FF.toInt(), true))
                            }
                        }
                    }
                }
                M_SNIPER -> {
                    // v4.10：狙击怪——距离带 5–7 格游走（风筝口径同骷髅），冷却就绪且
                    // 距离带/视线合格时进蓄力：红线瞄准 1.2 秒、转速限 1.6 弧度/秒
                    // （横移可甩开、绕柱断视线不取消已蓄力——线停在最后角度照常射出，
                    // 躲的是弹道不是取消）；蓄满射高速穿透弹（×1.6），射后换位 2 秒。
                    // 被近身（<3.5 格）不蓄力、优先后撤拉开。接触伤害不结算（同骷髅）。
                    m.strafeT -= dt
                    if (m.strafeT <= 0f) { m.strafeT = 1.2f + rnd.nextFloat(); m.strafeDir = if (rnd.nextBoolean()) 1f else -1f }
                    when (m.mode) {
                        1 -> { // 蓄力瞄准：原地不动，瞄准线限速追玩家
                            val want = atan2(dy, dx)
                            var diff = want - m.aimAngle
                            while (diff > Math.PI) diff -= (2 * Math.PI).toFloat()
                            while (diff < -Math.PI) diff += (2 * Math.PI).toFloat()
                            m.aimAngle += diff.coerceIn(-SNIPER_AIM_TURN * dt, SNIPER_AIM_TURN * dt)
                            m.faceAngle = m.aimAngle
                            m.flashT = 0.06f
                            m.stateT -= dt
                            if (dist < 1.5f) {
                                // 玩家贴脸打断蓄力：收枪后撤（不射，进换位冷却）
                                m.mode = 2; m.stateT = SNIPER_REPOS_TIME * 0.5f
                            } else if (m.stateT <= 0f) {
                                val dmg = max(1, (m.atk * SNIPER_SHOT_MUL).roundToInt())
                                projectiles.add(Projectile(m.fx, m.fy,
                                    cos(m.aimAngle) * SNIPER_SHOT_SPEED, sin(m.aimAngle) * SNIPER_SHOT_SPEED,
                                    dmg, false, life = 1.4f).apply { ownerId = m.id })   // 敌弹本就不与怪碰撞，天然穿透成线
                                spawnParticle(m.fx, m.fy, 0xFFE0483B.toInt(), 6, 2.4f)
                                sfx("wpn_bow")   // 狙击弩弦声（复用弩开火音）
                                m.mode = 2; m.stateT = SNIPER_REPOS_TIME
                            }
                        }
                        2 -> { // 射后换位：加速环绕拉开，不蓄力
                            m.stateT -= dt
                            if (dist > 0.001f) {
                                val ux = dx / dist; val uy = dy / dist
                                when {
                                    dist < SNIPER_BAND_MIN -> chaseMove(m, -ux, -uy, speed * 1.25f, dt)
                                    dist > SNIPER_BAND_MAX -> chaseMove(m, ux, uy, speed, dt)
                                    else -> chaseMove(m, -uy * m.strafeDir, ux * m.strafeDir, speed * 1.25f, dt)
                                }
                            }
                            if (m.stateT <= 0f) m.mode = 0
                        }
                        else -> {
                            if (dist > 0.001f) {
                                val ux = dx / dist; val uy = dy / dist
                                when {
                                    m.repathT > 0f -> chaseMove(m, ux, uy, speed, dt)
                                    dist > SNIPER_BAND_MAX -> chaseMove(m, ux, uy, speed, dt)
                                    dist < SNIPER_BAND_MIN -> chaseMove(m, -ux, -uy, speed, dt)
                                    else -> chaseMove(m, -uy * m.strafeDir, ux * m.strafeDir, speed, dt)
                                }
                            }
                            if (m.fireCd <= 0f && dist in SNIPER_AIM_MIN_DIST..SNIPER_AIM_MAX_DIST &&
                                lineOfSight(m.fx, m.fy, fx, fy)) {
                                m.mode = 1; m.stateT = SNIPER_AIM_TIME
                                m.aimAngle = atan2(dy, dx)
                                floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "瞄准！", 0xFFE0483B.toInt(), true))
                            }
                        }
                    }
                }
                M_STALKER -> {
                    // v4.10：潜行怪——常态隐身接近（绘制 alpha 见 isCloaked），进入
                    // 2.5 格显形；距离带 1.1–2.2 格且冷却就绪时扑击突进（接触伤害
                    // 走全局节拍），扑击后显形 1.5 秒再隐身；受击显形 1 秒
                    // （damageMonster 挂钩）。移动走转火口径（可扑盟友方向）。
                    if (m.revealedT > 0f) m.revealedT -= dt
                    if (m.lungeCd > 0f) m.lungeCd -= dt
                    if (m.mode == 1) { // 扑击突进
                        m.stateT -= dt
                        chaseMove(m, m.chargeDx, m.chargeDy, speed * STALKER_LUNGE_SPEED_MUL, dt)
                        if (m.stateT <= 0f) {
                            m.mode = 0
                            m.revealedT = max(m.revealedT, STALKER_REVEAL_AFTER_LUNGE)
                            m.lungeCd = STALKER_LUNGE_CD
                        }
                    } else {
                        if (tdist > m.radius + PLAYER_RADIUS + 0.02f && tdist > 0.001f) {
                            chaseMove(m, tdx / tdist, tdy / tdist, speed, dt)
                        }
                        if (m.lungeCd <= 0f && tdist in STALKER_LUNGE_MIN..STALKER_LUNGE_MAX &&
                            lineOfSight(m.fx, m.fy, fx, fy)) {
                            m.mode = 1; m.stateT = STALKER_LUNGE_TIME
                            m.chargeDx = tdx / tdist; m.chargeDy = tdy / tdist
                            m.revealedT = max(m.revealedT, STALKER_LUNGE_TIME)
                            floaters.add(FloatText(m.fx, m.fy - m.radius - 0.4f, 0.55f, "扑击！", 0xFFB79CFF.toInt(), true))
                        }
                    }
                }
                else -> { // 兜底（名册内怪种均已显式分支，此处仅防未来扩表漏接）：直线接近
                    if (dist > m.radius + PLAYER_RADIUS + 0.02f && dist > 0.001f) {
                        chaseMove(m, dx / dist, dy / dist, speed, dt)
                    }
                }
            }

            // v2.2：卡死检测（技能文件 AI 卫生条）——与玩家同房、且不在接触距离内
            // （理应正在移动）的怪，以 STUCK_WINDOW 秒为窗、位移 <STUCK_MIN_MOVE 格判卡死：
            // 强制一段 detour 绕行并置 repathT，让径向型怪临时无视距离带直追绕障。
            // 已贴身站着输出的怪（dist 在接触距离内）不判——那是正常站位不是卡死；
            // 冻结/毒/燃/地形致死的怪在本帧前段已 continue，不进此判定。
            if (m.repathT > 0f) m.repathT -= dt
            m.anchorT += dt
            if (m.anchorT >= STUCK_WINDOW) {
                val moved = hypot(m.fx - m.anchorX, m.fy - m.anchorY)
                if (moved < STUCK_MIN_MOVE && dist > m.radius + PLAYER_RADIUS + 0.1f) {
                    // 不翻 detourDir：与 chaseMove 新语义一致（绕行有效保持方向，被挡才翻）
                    m.detourT = max(m.detourT, 0.8f)
                    m.repathT = REPATH_TIME
                }
                m.anchorX = m.fx; m.anchorY = m.fy; m.anchorT = 0f
            }

            // v3.21：转火怪贴身盟友——驱散结算：盟友没有血条，命中代价记在存续时间上
            // （每命中 −ALLY_DESTAB_HIT 秒、单怪节拍 ALLY_HIT_CD，复用 contactCd）；
            // 存续归零由 updateAlly 下一帧 dismissAlly 收尾，本处只改 allyT、不动 ally 对象
            if (targetingAlly && allyM!= null && m.contactCd <= 0f &&
            hypot(allyM.fx - m.fx, allyM.fy - m.fy) <= m.radius + allyM.radius + 0.06f) {
            m.contactCd = ALLY_HIT_CD
            allyT -= ALLY_DESTAB_HIT
            spawnParticle(allyM.fx, allyM.fy, 0xFF9FD8FF.toInt(), 6, 2f)
            }
            // v4.70：转火怪贴身雇佣兵——真实扣血（怪攻击全额、无护甲），节拍同盟友驱散
            if (targetingMerc && mercM!= null && m.contactCd <= 0f &&
            hypot(mercM.fx - m.fx, mercM.fy - m.fy) <= m.radius + mercM.radius + 0.06f) {
            m.contactCd = ALLY_HIT_CD
            damageMerc(m.atk)
            }

            // 接触伤害：全局节拍——不管几只怪贴身，玩家每 0.5 秒最多吃一次接触伤害
            // v3.17：跳劈腾空中的食人魔不结算接触伤害（它在天上，落地伤害由跳劈收口单独结算）
            val nd = hypot(fx - m.fx, fy - m.fy)
            if (m.type != M_SKELETON && m.type != M_SNIPER && !(m.type == M_BOMBER && m.mode == 1) && m.leapPhase != 2 &&
                nd <= m.radius + PLAYER_RADIUS + 0.06f && contactTickT <= 0f) {
                contactTickT = 0.5f
                val dealt = damagePlayer(m.atk, m)
                // v2.3：天赋荆棘反甲——确实吃到接触伤害时，反弹所受伤害 30% 给攻击者。
                // 与怪的荆棘词缀（AFX_THORNS：玩家打怪时反弹给玩家）是两个独立触发点；
                // 反弹伤害以 fromTalent=true 结算，既不触发怪的荆棘词缀、也不触发元素
                // 天赋连锁，杜绝互相反弹的递归（沿用 v1.7.8 审计的荆棘路径口径）。
                // 本处在 updateMonsters 的 snapshot 迭代里：damageMonster→killMonster
                // 对 monsters 的增删与毒/燃击杀同路径（迭代走 snapshot + contains 复查），守 CME 纪律。
                if (dealt > 0 && state == STATE_PLAYING && hasTalent(T_THORNMAIL) && monsters.contains(m)) {
                    val reflect = max(1, (dealt * THORNMAIL_REFLECT).toInt())
                    floaters.add(FloatText(m.fx, m.fy - m.radius - 0.45f, 0.6f,
                        "反甲 -$reflect", 0xFFB8E986.toInt(), false))
                    damageMonster(m, reflect, atan2(m.fy - fy, m.fx - fx), 0f, 0, -1, 0, fromTalent = true)
                }
            }
        }
        // 怪物间分离
        for (i in monsters.indices) for (j in i + 1 until monsters.size) {
            val a = monsters[i]; val b = monsters[j]
            if (a.roomCell != b.roomCell) continue
            val dx = b.fx - a.fx; val dy = b.fy - a.fy
            val d = hypot(dx, dy); val minD = a.radius + b.radius
            if (d > 0.001f && d < minD) {
                val push = (minD - d) / 2f
                val ux = dx / d; val uy = dy / d
                val pa = moveCircle(a.fx, a.fy, -ux * push, -uy * push, a.radius)
                a.fx = pa[0]; a.fy = pa[1]
                val pb = moveCircle(b.fx, b.fy, ux * push, uy * push, b.radius)
                b.fx = pb[0]; b.fy = pb[1]
            }
        }
    }

    /** 自爆怪引信烧完：AoE 伤害玩家与其它怪，只给一半经验、不掉金币。提前击杀则走正常击杀（全额奖励、无爆炸）。 */
    private fun explodeBomber(m: Monster) {
        if (!monsters.contains(m)) return
        m.dead = true; monsters.remove(m)
        kills++
        shake = max(shake, 0.45f)
        spawnFx(FxSpecs.FX_EXPLOSION, m.fx, m.fy)
        spawnParticle(m.fx, m.fy, 0xFFFF8A3B.toInt(), 22, 4.2f)
        spawnParticle(m.fx, m.fy, 0xFFE03B3B.toInt(), 12, 3f)
        floaters.add(FloatText(m.fx, m.fy - 0.6f, 0.9f, "💥 自爆！", 0xFFFF8A3B.toInt(), true))
        val r = 1.7f
        if (hypot(fx - m.fx, fy - m.fy) <= r + PLAYER_RADIUS) hurtDirectly(13 + floor, "${monsterLabel(m)}的爆炸")   // v3.7：死因带自爆来源怪
        val victims = monsters.filter { hypot(it.fx - m.fx, it.fy - m.fy) <= r + it.radius }
        for (v in victims) {
            if (!monsters.contains(v)) continue
            v.hp -= 26
            v.flashT = 0.09f
            if (v.hp <= 0) killMonster(v)
        }
        gainXp(m.xp / 2)
        checkRoomCleared(m.roomCell)
        checkArenaWaveCleared()   // v4.88：自爆清场同样进波间间歇，不卡波
    }

    private fun updateProjectiles(dt: Float) {
        parryEnemyProjectiles()   // v4.66：挥砍窗口内逐帧扫掠挡弹（迭代开始前，集合安全）
        val dead = ArrayList<Projectile>()
        inProjectileLoop = true
        for (p in projectiles) {
            // 回旋镖：去程计时后调头追玩家
            if (p.kind == 1 && p.fromPlayer) {
                p.outT += dt
                if (p.phase == 0 && p.outT >= 0.42f) {
                    p.phase = 1
                    p.hitIds.clear()
                }
                if (p.phase == 1) {
                    val dx = fx - p.fx; val dy = fy - p.fy
                    val d = hypot(dx, dy)
                    if (d < 0.55f) { dead.add(p); continue }
                    val sp = WP_SPEED[WP_BOOMERANG] * 1.15f
                    p.vx = dx / max(d, 0.001f) * sp; p.vy = dy / max(d, 0.001f) * sp
                }
            }
            // v3.25 追踪蜂刺（kind=4）：积分移动前先朝同房最近的未命中怪限速转向
            // （保持速率不变；目标超出寻敌半径或已命中过则直飞，撞墙/命中走 kind 通用口径）
            if (p.kind == 4 && p.fromPlayer) {
                val tgt = monsters.filter { it.roomCell == playerCell() && !p.hitIds.contains(it.id) }
                    .minByOrNull { hypot(it.fx - p.fx, it.fy - p.fy) }
                if (tgt != null) {
                    val dx = tgt.fx - p.fx; val dy = tgt.fy - p.fy
                    val d = hypot(dx, dy)
                    if (d > 0.001f && d <= HOMING_SEEK) {
                        val cur = atan2(p.vy, p.vx)
                        var diff = atan2(dy, dx) - cur
                        while (diff > Math.PI) diff -= (2 * Math.PI).toFloat()
                        while (diff < -Math.PI) diff += (2 * Math.PI).toFloat()
                        val na = cur + diff.coerceIn(-HOMING_TURN * dt, HOMING_TURN * dt)
                        val sp = hypot(p.vx, p.vy)
                        p.vx = cos(na) * sp; p.vy = sin(na) * sp
                    }
                }
            }
            // v4.69 敌方追踪弹（kind=7）：积分前朝玩家限速转向（保持速率；
            // 简单档更钝，翻滚/绕柱可甩开——寿命到或撞墙走通用口径）
            if (p.kind == 7 && !p.fromPlayer) {
                val dx = fx - p.fx; val dy = fy - p.fy
                if (hypot(dx, dy) > 0.001f) {
                    val turn = if (difficulty == DIFF_EASY) BOSS_HOMING_TURN_EASY else BOSS_HOMING_TURN
                    val cur = atan2(p.vy, p.vx)
                    var diff = atan2(dy, dx) - cur
                    while (diff > Math.PI) diff -= (2 * Math.PI).toFloat()
                    while (diff < -Math.PI) diff += (2 * Math.PI).toFloat()
                    val na = cur + diff.coerceIn(-turn * dt, turn * dt)
                    val sp = hypot(p.vx, p.vy)
                    p.vx = cos(na) * sp; p.vy = sin(na) * sp
                }
            }
            // v1.12 月刃轮（kind=2）：不走速度积分/撞墙/砸桶，每帧定位到玩家身边环绕点；
            // hitIds 每 MOON_HIT_RESET 秒清空一次，实现「同一敌人周期性重复受击」
            val orbiting = p.kind == 2 && p.fromPlayer
            if (orbiting) {
                p.orbitA += dt * MOON_ORBIT_SPEED
                p.fx = fx + cos(p.orbitA) * MOON_ORBIT_R
                p.fy = fy + sin(p.orbitA) * MOON_ORBIT_R
                p.outT += dt
                if (p.outT >= MOON_HIT_RESET) { p.outT = 0f; p.hitIds.clear() }
            }
            val prevFx = p.fx; val prevFy = p.fy
            if (!orbiting) { p.fx += p.vx * dt; p.fy += p.vy * dt }
            p.life -= dt
            var kill = p.life <= 0f
            if (!kill && !orbiting && solidAt(p.fx.toInt(), p.fy.toInt())) {
                if (p.fromPlayer && tile(p.fx.toInt(), p.fy.toInt()) == T_FAKE_WALL) {
                    // v2.6：玩家投射物命中伪装墙 → 墙碎开（发现密室的远程路径）；
                    // 回旋镖照旧返航、爆裂弩照旧在落点引爆，其余投射物就此消亡
                    breakSecretWall(p.fx.toInt(), p.fy.toInt())
                    if (p.kind == 3) { explodeAt(p.fx, p.fy, p.dmg, null, BLAST_RADIUS * p.blastMul, p.blastSplash, p.srcType, p.srcEvolved); kill = true }
                    else if (p.kind == 1 && p.phase == 0) { p.phase = 1; p.hitIds.clear() }
                    else kill = true
                } else if (p.kind == 1 && p.phase == 0) {
                    p.phase = 1; p.hitIds.clear()   // 撞墙提前返航
                } else if (p.kind == 3 && p.fromPlayer) {
                    explodeAt(p.fx, p.fy, p.dmg, null, BLAST_RADIUS * p.blastMul, p.blastSplash, p.srcType, p.srcEvolved)   // v1.12 爆裂弩：撞墙在落点爆炸（v3.11 半径倍率）
                    kill = true
                } else if (p.fromPlayer && p.kind == 0 && p.bounce > 0) {
                    // 天赋反弹：按轴判定反弹方向，退回上一位置继续飞
                    val blockX = solidAt(p.fx.toInt(), prevFy.toInt())
                    val blockY = solidAt(prevFx.toInt(), p.fy.toInt())
                    p.bounce--
                    if (blockX && !blockY) { p.vx = -p.vx; p.fx = prevFx }
                    else if (blockY && !blockX) { p.vy = -p.vy; p.fy = prevFy }
                    else { p.vx = -p.vx; p.vy = -p.vy; p.fx = prevFx; p.fy = prevFy }
                    spawnParticle(p.fx, p.fy, 0xFFBDEBFF.toInt(), 3, 1.6f)
                } else {
                    spawnParticle(p.fx, p.fy, 0xFFBBBBCC.toInt(), 2, 1.2f)
                    kill = true
                }
            }
            // 砸木桶
            if (!kill && !orbiting && p.fromPlayer) {
                val hitBarrel = barrels.firstOrNull { it.alive &&
                    hypot(it.x + 0.5f - p.fx, it.y + 0.5f - p.fy) <= 0.5f }
                if (hitBarrel != null) {
                    breakBarrel(hitBarrel)
                    if (p.kind == 3) { explodeAt(p.fx, p.fy, p.dmg, null, BLAST_RADIUS * p.blastMul, p.blastSplash, p.srcType, p.srcEvolved); kill = true }   // v1.12 爆裂弩（v3.11 半径倍率）
                    else if (p.kind != 1 && p.pierce <= 0) kill = true
                }
            }
            if (!kill && p.fromPlayer) {
                val hit = monsters.firstOrNull { it.roomCell == playerCell() &&
                    !p.hitIds.contains(it.id) && hypot(it.fx - p.fx, it.fy - p.fy) <= it.radius + 0.14f }
                if (hit != null) {
                    p.hitIds.add(hit.id)
                    val wasSplit = p.split
                    val angle = atan2(p.vy, p.vx)
                    // v4.6：宠物泡泡（kind=5）走 fromTalent 口径（同盟友：计击杀/连击/掉落，
                    // 无暴击无状态、不吃直击乘区）；其余玩家弹口径不变
                    if (p.kind == 5) damageMonster(hit, p.dmg, angle, 1.0f, 0, -1, 0, fromTalent = true, src = SRC_PET)   // v4.7：团子泡泡归宠物
                    else if (p.kind == 6) damageMonster(hit, p.dmg, angle, 1.0f, 0, -1, 0, fromTalent = true, src = SRC_SKILL) // v4.15：炮台弹归技能（不记武器熟练）
                    else if (p.kind == 8) { // v4.70：雇佣兵弹归盟友；法师弹命中溅射半径内其余怪（半伤）
                    damageMonster(hit, p.dmg, angle, 1.0f, 0, -1, 0, fromTalent = true, src = SRC_ALLY)
                    if (p.mercKindSnap == 2) {
                    val splash = monsters.filter { it!== hit && it.roomCell == playerCell() &&
                    it.hp > 0 && hypot(it.fx - hit.fx, it.fy - hit.fy) <= MERC_MAGE_RADIUS}
                    for (sm in splash) damageMonster(sm, max(1, p.dmg / 2),
                    atan2(sm.fy - hit.fy, sm.fx - hit.fx), 1.0f, 0, -1, 0, fromTalent = true, src = SRC_ALLY)
                    }
                    }
                    else damageMonster(hit, p.dmg, angle, 3.5f, p.crit, p.effect, p.dmg, srcType = p.srcType, srcEvolved = p.srcEvolved, srcSlayerMul = p.srcSlayerMul, srcLeechRate = p.srcLeechRate)
                    // 传说武器：命中分裂出两发小弹（不再二次分裂）
                    // v1.7.8：迭代中只进暂存队列，循环结束后统一并入（直接 add 会 CME）
                    if (wasSplit && monsters.contains(hit)) {
                        for (s in intArrayOf(-1, 1)) {
                            val a = angle + s * 0.38f
                            val sp = Projectile(hit.fx, hit.fy, cos(a) * WP_SPEED[WP_PISTOL],
                                sin(a) * WP_SPEED[WP_PISTOL], max(1, p.dmg / 2), true, life = 0.5f,
                                effect = p.effect, crit = p.crit)
                            sp.srcType = p.srcType; sp.srcEvolved = p.srcEvolved
                            sp.srcSlayerMul = p.srcSlayerMul; sp.srcLeechRate = p.srcLeechRate
                            pendingProjectiles.add(sp)
                        }
                    }
                    when {
                        // v1.12 爆裂弩：命中即在怪身处爆炸（溅射走 explodeAt，伤害不直接增删投射物集合）
                        p.kind == 3 -> { explodeAt(hit.fx, hit.fy, p.dmg, hit, BLAST_RADIUS * p.blastMul, p.blastSplash, p.srcType, p.srcEvolved); kill = true }
                        // v1.12 月刃轮：命中不消耗穿透、不消亡，靠 life 到期回收
                        p.kind == 2 -> { }
                        p.pierce > 0 -> p.pierce--
                        p.kind != 1 -> kill = true
                    }
                }
            }
            if (!kill &&!p.fromPlayer) {
            if (rollT <= 0f && hypot(fx - p.fx, fy - p.fy) <= PLAYER_RADIUS + 0.14f) {
            // v3.2：敌方弹按 ownerId 找回发射怪作吸血归属（怪已死/不存在则无归属、不回血）
            // v3.7：同一归属兼作死因来源，动作名「远程攻击」；无主弹死因记「无主的流弹」
            // v4.70：追踪弹（kind=7）动作名单列「追踪弹」，死因/最近受击可分辨占比（承伤分类仍归远程）
            damagePlayer(p.dmg, if (p.ownerId >= 0) monsters.firstOrNull { it.id == p.ownerId} else null,
            if (p.kind == 7) "追踪弹" else "远程攻击")
            kill = true
            } else if (mercAlive() && merc!!.roomCell == playerCell() &&
            hypot(merc!!.fx - p.fx, merc!!.fy - p.fy) <= merc!!.radius + 0.14f) {
            damageMerc(p.dmg) // v4.70：敌弹可打雇佣兵（挡弹口径：先到先吃，不穿透到玩家）
            kill = true
            }
            }
            if (kill) dead.add(p)
        }
        inProjectileLoop = false
        projectiles.removeAll(dead)
        // v1.7.8：迭代期间暂存的分裂小弹与复活清弹在此统一执行
        if (pendingProjectiles.isNotEmpty()) {
            projectiles.addAll(pendingProjectiles)
            pendingProjectiles.clear()
        }
        if (clearEnemyProjectilesPending) {
            clearEnemyProjectilesPending = false
            projectiles.removeAll { !it.fromPlayer }
        }
    }

    // ================= 触发：拾取 / 宝箱 / 商人 / 楼梯 =================

    /** v4.2 磁铁吸附 + v4.6 宠物拾取——金币堆/药水/药剂锁定一方后飞向该方，越近越快
     *  （速度 3 + (范围−距离)×5 格/秒）；到拾取半径后由 checkTriggers 现行收口拾取。
     *  装备类（武器/防具/改装）与能量/爱心不吸附，避免误触换装弹窗。只改 Item 浮点位置。 */
    private fun updateMagnet(dt: Float) {
        for (item in items) {
            // v4.85 拾光：能量/爱心也可被宠物吸来（只锁宠物、不锁玩家磁铁，
            // 玩家磁铁口径不变；入账仍走 checkTriggers 同一 pickUp 收口）
            val petOnly = item.kind == I_ENERGY || item.kind == I_HEART
            if (petOnly && !petBranchActive(1)) continue
            // v4.85 审查 P2：满血/满能量时不锁爱心/能量（留地待需，防静默浪费；
            // 已锁定在途的不回退，玩家走近踩踏拾取口径不变）
            if (petOnly && item.magnetTarget == 0 &&
                ((item.kind == I_HEART && hp >= maxHp) ||
                 (item.kind == I_ENERGY && energy >= MAX_ENERGY))) continue
            if (!petOnly && item.kind != I_GOLD && item.kind != I_POTION && item.kind != I_ELIXIR) continue
            // v4.6：锁定制——未锁定时玩家磁铁优先（1.6 格内先锁玩家），否则宠物在
            // 拾取半径内锁宠物；锁定后只飞向该方、另一方不再吸（防双吸/重复入账）。
            // 入账仍只在 checkTriggers 一处 remove+pickUp，先到谁算谁、绝不双份。
            if (item.magnetTarget == 0) {
                val dp = hypot(fx - item.cx(), fy - item.cy())
                item.magnetTarget = when {
                    !petOnly && dp <= MAGNET_RANGE -> 1
                    petOn && petFx > -50f &&
                        hypot(petFx - item.cx(), petFy - item.cy()) <= petPickRange() -> 2
                    else -> 0
                }
                if (item.magnetTarget == 0) continue
            }
            val tx = if (item.magnetTarget == 2) petFx else fx
            val ty = if (item.magnetTarget == 2) petFy else fy
            val range = if (item.magnetTarget == 2) petPickRange() else MAGNET_RANGE
            val dx = tx - item.cx(); val dy = ty - item.cy()
            val d = hypot(dx, dy)
            // 玩家锁定沿 v4.2 口径：跑出磁铁半径物品悬停原地（走回去照样拾）；
            // 宠物锁定恒定追赶（宠物本就跟随玩家，物品必达，不留悬空件）
            if (item.magnetTarget == 1 && d > MAGNET_RANGE) continue
            if (d < 0.05f) continue
            val speed = 3f + (range - d).coerceAtLeast(0f) * 5f
            val step = min(speed * dt, d - 0.2f).coerceAtLeast(0f)
            if (step <= 0f) continue
            if (item.mfx < 0f) { item.mfx = item.x + 0.5f; item.mfy = item.y + 0.5f }
            item.mfx += dx / d * step
            item.mfy += dy / d * step
        }
    }

    /** v4.2：商店是否买空（全部货位售罄；无商店时恒 true）。自动地图钉判定用。 */
    fun shopBoughtOut(): Boolean = !hasMerchant ||
        (shopWeaponSold && shopArmorSold && shopPotionLeft <= 0 && shopReviveSold &&
            (shopMod < 0 || shopModSold) && (shopElixir < 0 || shopElixirSold))

    /** v4.2：自动地图钉——已探索（visited）且仍有价值的房间：未用完的事件房、
     *  未买空的商店房、NPC 在场房。未探索绝不钉（不预泄露）；现算不入档。
     *  （小地图无点选通道——触摸只在 ControlsView 按键/摇杆区，故走自动钉路线。） */
    /** v4.9：黑市是否买空（无黑市恒 true）。自动钉/占卜判定用。 */
    fun blackBoughtOut(): Boolean = !hasBlackMarket || blackGoods.all { it.sold }

    fun autoPinRoom(r: FloorRoom): Boolean {
        if (!r.visited) return false
        // v4.9：已探索房内未买空的黑市加钉（买空消失；未探索绝不钉，同自动钉口径）
        if (hasBlackMarket && blackCell == r.cell && !blackBoughtOut()) return true
        return when (r.type) {
            RT_EVENT -> eventCell == r.cell && !eventUsed
            RT_SHOP -> merchantCell == r.cell && !shopBoughtOut()
            RT_NPC -> npcCell == r.cell
            RT_CHALLENGE -> challengeCell == r.cell && challengeState == CHALLENGE_STATE_IDLE   // v4.5：未触发的挑战房值得回访
            else -> false
        }
    }

    /** v4.59：该房是否有手动图钉（掩码 bit=cell；未探索房即使掩码有位也不显示，防泄露）。 */
    fun manualPinned(r: FloorRoom): Boolean =
        r.cell in 0..8 && (manualPinMask shr r.cell) and 1 == 1 && (r.visited || floorRevealed)

    /** v4.59：大地图点房切换手动钉。仅已探索/看透房可钉（未探索不泄露）；
     *  返回 true=已切换，false=不可钉（调用方 no-op 不关图）。 */
    fun toggleManualPin(r: FloorRoom): Boolean {
        if (r.cell !in 0..8 || !(r.visited || floorRevealed)) return false
        manualPinMask = manualPinMask xor (1 shl r.cell)
        return true
    }

    private fun checkTriggers(dt: Float) {
        // v3.18：精英房抉择抬升——visited 翻转只记待抬格（见 update），在此与其它事件
        // 同点抬成对话框：pendingEvent 被 draft 等占着时顺延（对方关窗后 update 恢复、
        // 本段在下一帧补抬，待抬格不丢）；每房只抬一次（抉择落定即记 eliteChoices，
        // 触发侧以记录在场与否判「未抉择」，重进/读档都不补弹）。
        if (eliteChoicePendingCell >= 0 && pendingEvent == EV_NONE) {
            eliteChoiceCell = eliteChoicePendingCell
            eliteChoicePendingCell = -1
            pendingEvent = EV_ELITE_CHOICE
            paused = true
            return
        }
        // 拾取
        val it = items.iterator()
        while (it.hasNext()) {
            val item = it.next()
            val d = hypot(item.cx() - fx, item.cy() - fy)   // v4.2：读浮点位置（磁铁吸附中；装备恒格中心）
            if (item.kind == I_WEAPON) {
                if (item.prompted && d > 1.3f) item.prompted = false
                if (!item.prompted && d < 0.6f && pendingEvent == EV_NONE && item.weapon != null) {
                    item.prompted = true
                    eventItem = item
                    pendingEvent = EV_WEAPON_DROP
                    paused = true
                    return
                }
                continue
            }
            // v2.7：地面防具——对应槽位空则走近直接穿上（不弹窗）；已有则与武器同口径弹对比卡
            if (item.kind == I_ARMOR && item.armor != null) {
                val piece = item.armor!!
                if (armorPieces[piece.slot] == null) {
                    // v3.9：prompted 的防具（背包丢弃刚放下）先走开 1.3 格外才恢复直穿，
                    // 与武器掉落同口径，防「丢下即自动穿回」；普通掉落 prompted=false 不受影响
                    if (item.prompted && d > 1.3f) item.prompted = false
                    if (!item.prompted && d < 0.58f) {
                        equipArmor(piece)
                        sfx("chest")
                        say("穿上${piece.displayName()}！${piece.describe()}")
                        spawnParticle(item.x + 0.5f, item.y + 0.5f, 0xFFF5C542.toInt(), 4, 1.6f)
                        it.remove()
                    }
                } else {
                    if (item.prompted && d > 1.3f) item.prompted = false
                    if (!item.prompted && d < 0.6f && pendingEvent == EV_NONE) {
                        item.prompted = true
                        eventItem = item
                        pendingEvent = EV_ARMOR_DROP
                        paused = true
                        return
                    }
                }
                continue
            }
            // v4.6：宠物锁定件飞到团子身边即入账（同一 pickUp 收口：金币经 addGold
            // 吃加成、药水/药剂入计数）；与玩家拾取同迭代 remove，先到谁算谁不双份
            val petGot = item.magnetTarget == 2 && petOn && petFx > -50f &&
                hypot(item.cx() - petFx, item.cy() - petFy) < 0.45f
            if (d < 0.58f || petGot) {
                pickUp(item)
                it.remove()
            }
        }
        // 宝箱
        for (c in chests) {
            if (c.opened) continue
            if (hypot(c.x + 0.5f - fx, c.y + 0.5f - fy) < INTERACT_RANGE) {   // v1.13 补充：0.72 → 1.05，修北侧贴近不开箱
                openChest(c)
                if (pendingEvent != EV_NONE) return
            }
        }
        // 商人
        if (hasMerchant) {
            val d = hypot(merchantX + 0.5f - fx, merchantY + 0.5f - fy)
            if (d > 1.6f) merchantAway = true
            if (merchantAway && d < INTERACT_RANGE && pendingEvent == EV_NONE) {
                merchantAway = false
                pendingEvent = EV_MERCHANT
                paused = true
                return
            }
        }
        // v4.9：黑市商人——走近触发与商人同机制，但须先清房（战斗房未清不开摊）
        if (hasBlackMarket) {
            val d = hypot(blackX + 0.5f - fx, blackY + 0.5f - fy)
            if (d > 1.6f) blackAway = true
            val room = roomByCell(blackCell)
            if (blackAway && room != null && room.cleared && d < INTERACT_RANGE &&
                pendingEvent == EV_NONE) {
                blackAway = false
                pendingEvent = EV_BLACK_MARKET
                paused = true
                return
            }
        }
        // v1.8：NPC 房（铁匠 / 罗安）——走近触发，与商人同机制
        if (npcKind >= 0) {
            val d = hypot(npcX + 0.5f - fx, npcY + 0.5f - fy)
            if (d > 1.6f) npcAway = true
            if (npcAway && d < INTERACT_RANGE && pendingEvent == EV_NONE) {
                npcAway = false
                if (!npcCountedThisFloor) {
                    npcCountedThisFloor = true
                    if (npcKind == NPC_VETERAN) veteranMeetings++
                    if (npcKind == NPC_WATCHER) watcherMeetings++   // v3.27：岑望相遇计数同点同口径
                    if (npcKind == NPC_HERBALIST) herbalistMeetings++       // v4.63 同点同口径
                    if (npcKind == NPC_STORYTELLER) storytellerMeetings++   // v4.63 同点同口径
                }
                pendingEvent = when (npcKind) {
                    NPC_SMITH -> EV_NPC_SMITH
                    NPC_WATCHER -> EV_NPC_WATCHER
                    NPC_HERBALIST -> EV_NPC_HERBALIST
                    NPC_STORYTELLER -> EV_NPC_STORYTELLER
                    else -> EV_NPC_VETERAN
                }
                paused = true
                return
            }
        }
        // v1.8：咪噜笼子（战斗房须先清房，宝箱房可直接交互）
        if (impCageCell >= 0 && !impCageOpened) {
            val d = hypot(impCageX + 0.5f - fx, impCageY + 0.5f - fy)
            if (d > 1.6f) impAway = true
            val cageRoom = roomByCell(impCageCell)
            val canOpen = cageRoom != null && (cageRoom.type == RT_TREASURE || cageRoom.cleared)
            if (impAway && canOpen && d < INTERACT_RANGE && pendingEvent == EV_NONE) {
                impAway = false
                impEventMode = 0
                pendingEvent = EV_NPC_IMP
                paused = true
                return
            }
        }
        // v1.8：咪噜再遇（宝箱房）
        if (impReCell >= 0) {
            val d = hypot(impReX + 0.5f - fx, impReY + 0.5f - fy)
            if (d > 1.6f) impReAway = true
            if (impReAway && d < INTERACT_RANGE && pendingEvent == EV_NONE) {
                impReAway = false
                impEventMode = 1
                pendingEvent = EV_NPC_IMP
                paused = true
                return
            }
        }
        // v3.0：事件房物件（祭坛 / 泉水 / 赌徒）——走近触发，与 NPC 同机制；
        // 已使用的祭坛/泉水仍可交互（只播一句 flavor，结算函数守一次性）；赌徒离场后不再触发
        if (eventKind >= 0 && !(eventKind == EVK_GAMBLER && eventUsed)) {
            val d = hypot(eventX + 0.5f - fx, eventY + 0.5f - fy)
            if (d > 1.6f) eventAway = true
            if (eventAway && d < INTERACT_RANGE && pendingEvent == EV_NONE) {
                eventAway = false
                pendingEvent = when (eventKind) {
                    EVK_ALTAR -> EV_EVENT_ALTAR
                    EVK_SPRING -> EV_EVENT_SPRING
                    EVK_WELL -> EV_EVENT_WELL
                    EVK_PACT -> EV_EVENT_PACT
                    EVK_CURSE -> EV_EVENT_CURSE
                    EVK_REMNANT -> EV_EVENT_REMNANT
                    EVK_FOUNDRY -> EV_EVENT_FOUNDRY
                    EVK_SCRIBE -> EV_EVENT_SCRIBE
                    EVK_RIFT -> EV_EVENT_RIFT
                    EVK_SACRIFICE -> EV_EVENT_SACRIFICE
                    EVK_CURSED_CHEST -> EV_EVENT_CURSED_CHEST
                    else -> EV_EVENT_GAMBLER
                }
                paused = true
                return
            }
        }
        // v4.79：大地图物件（仅原野）——采集/地标走近自动结算，营地/地窟走对话框
        if (isWorld() && !worldInCave) {
            // 审查 P1-4：布局不变量收口——任何旁路回到原野时惰性重算，不静默失功能
            if (worldLayout == null) worldLayout = WorldLogic.layout(runSeed, floor, worldRegion)
            val lay = worldLayout
            if (lay != null) {
                for (i in lay.gathers.indices) {
                    if (worldGatherMask and (1 shl i) != 0) continue
                    val c = lay.gathers[i]
                    if (hypot(c % W + 0.5f - fx, c / W + 0.5f - fy) < 0.9f) {
                        worldGatherMask = worldGatherMask or (1 shl i)
                        val n = WorldLogic.gatherYield(floor, i, worldRegion)
                        when (WorldLogic.gatherKind(i, worldRegion)) {
                            0 -> gainHerb(n, "采集·药草丛")
                            1 -> gainOre(n, "采集·铁矿脉")
                            3 -> gainEssence(n, "采集·精华泉")
                            else -> gainLeather(n, "采集·兽皮架")
                        }
                        sfx("chest")
                        spawnParticle(c % W + 0.5f, c / W + 0.5f, 0xFF7FD08A.toInt(), 8, 2.2f)
                    }
                }
                for (i in lay.landmarks.indices) {
                    if (worldLandmarkMask and (1 shl i) != 0) continue
                    val c = lay.landmarks[i]
                    if (hypot(c % W + 0.5f - fx, c / W + 0.5f - fy) < INTERACT_RANGE) {
                        worldLandmarkMask = worldLandmarkMask or (1 shl i)
                        val g = addGold(WorldLogic.landmarkGold(floor, worldRegion))
                        say("探访地标「${WorldLogic.landmarkName(worldRegion, i)}」：${WorldLogic.landmarkLore(worldRegion, i)}（金币 +$g，营地可传送至此）")
                        sfx("chest")
                        spawnParticle(c % W + 0.5f, c / W + 0.5f, 0xFFF5C542.toInt(), 14, 2.6f)
                        fireEventUse()
                    }
                }
                if (pendingEvent == EV_NONE) {
                    val campD = hypot(lay.camp % W + 0.5f - fx, lay.camp / W + 0.5f - fy)
                    if (campD > 1.6f) worldCampAway = true
                    if (worldCampAway && campD < INTERACT_RANGE) {
                        worldCampAway = false
                        pendingEvent = EV_WORLD_CAMP; paused = true
                        return
                    }
                    val caveD = hypot(lay.cave % W + 0.5f - fx, lay.cave / W + 0.5f - fy)
                    if (caveD > 1.6f) worldCaveAway = true
                    if (worldCaveAway && caveD < INTERACT_RANGE) {
                        worldCaveAway = false
                        pendingEvent = EV_WORLD_CAVE; paused = true
                        return
                    }
                    // v4.82：界门与野外事件（走对话框，离开后须走远再靠近才重弹）
                    if (lay.gate >= 0) {
                        val gateD = hypot(lay.gate % W + 0.5f - fx, lay.gate / W + 0.5f - fy)
                        if (gateD > 1.6f) worldGateAway = true
                        if (worldGateAway && gateD < INTERACT_RANGE) {
                            worldGateAway = false
                            pendingEvent = EV_WORLD_GATE; paused = true
                            return
                        }
                    }
                    var nearEvent = -1
                    for (i in lay.events.indices) {
                        if (worldEventMask and (1 shl i) != 0) continue
                        val c = lay.events[i]
                        if (hypot(c % W + 0.5f - fx, c / W + 0.5f - fy) < INTERACT_RANGE) { nearEvent = i; break }
                    }
                    if (nearEvent < 0) worldEventAway = true
                    if (worldEventAway && nearEvent >= 0) {
                        worldEventAway = false
                        worldEventIdx = nearEvent
                        pendingEvent = EV_WORLD_EVENT; paused = true
                        return
                    }
                }
            }
        }
        // 楼梯（v2.0：无尽模式不受 MAX_FLOOR 限制，hasStairs 恒真）
        if (hasStairs() && stairsX >= 0 && fx.toInt() == stairsX && fy.toInt() == stairsY) {
            val exitRoom = roomByCell(playerCell())
            if (exitRoom != null && exitRoom.cleared) {
                descend(nextIsTrial = false)
            } else if (stairsHintT <= 0f) {
                stairsHintT = 2.5f
                say("出口房的守卫还没清掉，楼梯被封印着！")
            }
        }
        // v2.4：试炼门（与普通楼梯同门槛：出口房清完才放行；走它 = 下一层为试炼层）
        if (hasStairs() && trialStairsX >= 0 && fx.toInt() == trialStairsX && fy.toInt() == trialStairsY) {
            val exitRoom = roomByCell(playerCell())
            if (exitRoom != null && exitRoom.cleared) {
                descend(nextIsTrial = true)
            } else if (stairsHintT <= 0f) {
                stairsHintT = 2.5f
                say("出口房的守卫还没清掉，试炼门被封印着！")
            }
        }
    }

    /**
     * v2.4：下楼统一收口（普通楼梯与试炼门共用）——离层结算（咪噜祝福换层、按层委托
     * 进度清零、试炼层通关金币犒赏）在 floor++ 之前按「当前层」口径完成，
     * 然后按走的门置 trialNext 再生成下一层（generateFloor 开头消费）。
     */
    private fun descend(nextIsTrial: Boolean) {
        // v1.8：咪噜祝福只在本层有效——离层时失效（活力先扣回上限）
        if (impBlessing == BLESS_VITALITY) {
            maxHp = max(1, maxHp - 10); hp = min(hp, maxHp)
        }
        // v1.13：咪噜委托奖励的整局祝福在离层时自动续上（活力只抬上限、不重复回血）
        impBlessing = impBlessingRun
        if (impBlessing == BLESS_VITALITY) maxHp += 10
        // v1.13：按「本层」计数的委托（罗安击杀 / 咪噜开箱）进度离层清零，委托本身保留
        if (questId == QUEST_VETERAN || questId == QUEST_IMP) questProgress = 0
        // v2.4：试炼层通关犒赏——离开试炼层时结算（公式 30 + 10×层号，走 addGold 漏斗）
        if (trialActive) {
            val bonus = addGold(TRIAL_GOLD_BASE + floor * TRIAL_GOLD_PER_FLOOR)
            say("试炼层通关犒赏：+$bonus 金币！")
            trialClearHook?.invoke()   // v2.5：成就计数（试炼者/试炼大师）由 MainActivity 经钩子累计
        }
        // v2.5：宁静层离层回血——按「当前层」口径在 floor++ 之前结算（回复 15% 最大生命）
        if (floorMutation == MUT_CALM) {
            val heal = (maxHp * MUT_CALM_HEAL_FRAC).roundToInt().coerceAtLeast(1)
            val real = min(maxHp, hp + heal) - hp
            hp += real
            if (real > 0) say("宁静之地：下楼的路上喘了口气，恢复 $real 点生命。")
        }
        // v4.79：地窟层楼梯/试炼梯 = 返回原野（双向引流）——拦截点放在离层通用
        // 清理之后（审查 P1：祝福归还/委托清零/试炼犒赏/宁静回血不跳过，防活力
        // 祝福 +10 上限反复进窟刷永久属性）；试炼梯同口径返回、不另开试炼层。
        if (isWorld() && worldInCave) { returnFromCave(); return }
        trialNext = nextIsTrial
        if (mercAlive()) mercCrossed = true // v4.71：携存活雇佣兵下楼（成就「佣兵同袍」）
        floor++
        generateFloor()
        floorChanged = true
        // v4.87：无尽爬塔里程碑——进入里程碑层（10倍数/25·75…）发金币犒赏，
        // 基础值 TowerLogic.rewardGold（封顶240）走 addGold 漏斗；下楼单向、
        // 每档每局至多一次（读档回下楼前重下同层属存档回滚口径，同试炼犒赏）。
        // 不掷随机、不耗生成流/战斗流（generateFloor 已完成才发）。
        if (isEndless() && TowerLogic.isMilestone(floor)) {
            val g = addGold(TowerLogic.rewardGold(floor))
            say("🏔 爬塔里程碑：第 $floor 层！犒赏 +$g 金币。")
        }
        // v4.0：远征抉择点（到达 5 的倍数层）——先冻住游戏，MainActivity 在 refreshHud
        // 里见 expeditionChoicePending 弹框落定（继续→解冻、撤离→终局）；抉择落定层
        // expLastChoiceFloor 保证同层不重弹、抉择点强杀重进会重新弹（现算量判定）。
        if (expeditionChoicePending) paused = true
        sfx("door")
        say(StoryText.floorLine(floor))   // v2.0：21 层起走深渊文案（原 FLOOR_LINES[floor-1] 会越界）
        StoryText.milestoneLine(floor)?.let { say(it) }   // v4.63：里程碑层层间叙事追加一句
        // v2.4：试炼层过场标识（接在楼层文案之后播，HUD 层数旁另有常驻「试炼」标）
        if (trialActive) say("⚔ 试炼层：怪物更强、精英更多——但宝箱保底稀有，还必掉改装件！")
        // v2.5：变异过场标识（与试炼句并列，各播一句；HUD 层数旁另有常驻变异小标）
        if (floorMutation != MUT_NONE) say(MUT_INTRO[floorMutation])
        descendHook?.invoke()   // v3.4：战绩「总下楼层」计数（MainActivity 经钩子累计，一次下楼只报一次）
    }

    private fun openChest(c: Chest) {
        c.opened = true
        chestsOpened++   // v3.7：本局高光（任意箱种，与咪噜委托同点计）
        if (isExpedition()) expShards += EXP_SHARDS_CHEST   // v4.0：远征残响累积（开箱，与击杀同池）
        onQuestChest()   // v1.13：咪噜委托计数（任意箱种）
        // v2.4：试炼层宝箱房保底——开箱必掉 1 件改装件（走现有 gainMod 发放路径直接进背包；
        // 宝箱房每层仅一箱、opened 保证只发一次）
        if (trialActive && roomByCell(c.roomCell)?.type == RT_TREASURE) gainMod(rollMod())
        sfx("chest")
        spawnFx(FxSpecs.FX_CHEST, c.x + 0.5f, c.y + 0.5f, maxT = 1.2f, fadeOut = true)
        spawnParticle(c.x + 0.5f, c.y + 0.5f, 0xFFF5C542.toInt(), 10, 2.4f)
        when (c.kind) {
            C_GOLD -> {
                val g = addGold(25 + floor * 5 + rnd.nextInt(0, 16))
                say("金币箱！+$g 金币")
                floaters.add(FloatText(c.x + 0.5f, c.y + 0.2f, 0.9f, "+$g 金币", 0xFFF5C542.toInt(), true))
            }
            C_SUPPLY -> {
                val heal = max(1, maxHp / 4)
                hp = min(maxHp, hp + heal)
                if (potions < potionCap()) potions++
                energy = MAX_ENERGY
                say("补给箱：恢复 $heal 生命、+1 药水、能量回满！")
                gainOre(1, "补给箱")   // v4.61：补给箱必给铁矿石 1（定值不掷点）
                gainHerb(1, "补给箱")   // v4.62：补给箱必给药草 1（定值不掷点）
                if (rnd.nextFloat() < 0.35f) {
                    dropGroundItem(armorItem(c.x, c.y, rollArmor()))   // v2.7：补给箱防具改四槽件；v3.10：走掉落收口
                }
            }
            C_WEAPON -> {
                val choices = ArrayList<Weapon>()
                // v2.4：试炼层宝箱品质下限抬到稀有（rarity≥2），三选一与补满都按此下限掷
                // v2.6：宝箱自带下限（密室箱 minRarity=稀有）与试炼下限取大
                val trialMin = max(c.minRarity, if (trialActive) TRIAL_CHEST_MIN_RARITY else 0)
                var tries = 0
                // v4.80：专属池只有 2 种类型，三选一至多 2 种不同、第三格同型不同件
                while (choices.size < 2 && tries++ < 12) {
                    val w = rollWeapon(minRarity = max(trialMin,
                        if (floor >= 4 && rnd.nextFloat() < 0.4f) 1 else 0))
                    if (choices.none { it.type == w.type }) choices.add(w)
                }
                while (choices.size < 3) choices.add(rollWeapon(minRarity = trialMin))
                eventWeapons = choices
                // v2.7：三选一以 ARMOR_CHEST_CHANCE 概率把一格换成防具卡（品质下限与武器同口径，
                // 含试炼/密室保底）；选防具卡走 resolveArmorChoice（直穿、旧件落地）
                eventArmor = null; eventArmorSlot = -1
                if (rnd.nextFloat() < ARMOR_CHEST_CHANCE) {
                    eventArmor = rollArmor(minRarity = trialMin)
                    eventArmorSlot = rnd.nextInt(choices.size)
                }
                pendingEvent = EV_WEAPON_CHEST
                paused = true
                say("武器箱！挑一把顺手的。")
                // v1.15：武器箱 15% 概率附赠一件改装件（三选一之外，直接进背包）
                if (rnd.nextFloat() < MOD_CHEST_BONUS_CHANCE) gainMod(rollMod())
            }
        }
    }

    private fun pickUp(item: Item) {
        when (item.kind) {
            I_POTION -> { sfx("potion"); if (potions < potionCap()) { potions++; say("拾取药水（现有 $potions 瓶）") } else { val g = addGold(10); say("药水已满，卖掉换了 $g 金币") } }
            // v3.15：药剂拾取即入计数；已满与普通药水同口径——当场折 10 金币（不留地）
            I_ELIXIR -> { sfx("potion"); val k = item.value
                if (k in ELIX_NAMES.indices && gainElixir(k)) say("拾取${ELIX_NAMES[k]}（现有 ${elixirCount(k)} 瓶）")
                else if (k in ELIX_NAMES.indices) { val g = addGold(10); say("${ELIX_NAMES[k]}已满，卖掉换了 $g 金币") } }
            I_GOLD -> { sfx("coin"); val g = addGold(item.value); say("拾取 $g 金币") }
            I_ENERGY -> { sfx("potion"); energy = min(MAX_ENERGY, energy + item.value); say("能量 +${item.value}") }
            I_HEART -> { sfx("potion"); hp = min(maxHp, hp + item.value); say("恢复 ${item.value} 点生命") }
            I_ARMOR -> { sfx("chest")
                val piece = item.armor
                if (piece != null) {
                    // 兜底路径：正常拾取走 checkTriggers 的直穿/对比卡，这里只在异常时序下兜底——
                    // 直接穿上，换下的旧件当场折金币（迭代中不往 items 里加东西，避 CME）
                    val old = equipArmor(piece)
                    if (old != null) { val g = addGold(10 + old.def * 2); say("穿上${piece.displayName()}！旧件折了 $g 金币") }
                    else say("穿上${piece.displayName()}！")
                } else {
                    // 旧式单件防具（迁移兜底，正常流程已不存在）：并入保底防御，只升不降（旧口径）
                    val name = ARMOR_NAMES[item.nameIdx]
                    if (item.value > armorDef) { armorDef = item.value; armorName = name; say("换上$name！防御 +$armorDef") }
                    else { val g = addGold(15); say("这件$name 不如现在的防具，卖了 $g 金币") }
                }
            }
        }
        spawnParticle(item.x + 0.5f, item.y + 0.5f, 0xFFF5C542.toInt(), 4, 1.6f)
    }

    /** v3.25：天赋·回瓶术——喝下任意药水瞬间掷点（战斗流），命中则本次不消耗。
     *  四处 drink* 在扣数后同点判定、命中即补回一瓶并给回收表现（不抢 say 行）。 */
    private fun recycleCheck(): Boolean = hasTalent(T_RECYCLE) && rnd.nextFloat() < RECYCLE_CHANCE

    private fun recycleFx() {
        floaters.add(FloatText(fx, fy - 1.05f, 0.8f, "回瓶！", 0xFFB0FF9E.toInt(), false))
        spawnParticle(fx, fy, 0xFFB0FF9E.toInt(), 5, 1.6f)
    }

    fun drinkPotion() {
        if (state != STATE_PLAYING || paused) return
        if (potions <= 0) { say("没有药水了！"); return }
        if (hp >= maxHp) { say("生命已满，不用喝药。"); return }
        potions--
        if (recycleCheck()) { potions++; recycleFx() }   // v3.25：回瓶术
        potionsDrunk++   // v3.7：本局高光（只计真喝下的，满血/无药的空点不计）
        val heal = potionHeal(2f / 5f)   // v3.15：回复量收口 potionHeal（与旧式逐项同式；v2.8 霜语 ×1.25 在收口内）
        hp = min(maxHp, hp + heal)
        floaters.add(FloatText(fx, fy - 0.75f, 0.9f, "+$heal", 0xFF7BE382.toInt(), true))
        spawnParticle(fx, fy, 0xFF7BE382.toInt(), 8, 1.8f)
        sfx("potion")
        spawnFx(FxSpecs.FX_HEAL, fx, fy, follow = true)
        say("你喝下药水，恢复 $heal 点生命。")
    }

    /** v3.15：大药水——回复 70% 上限（potionHeal 同口径：药剂精通/霜语照吃，钳满）。
     *  与普通药水同规矩：满血不喝、不计消耗；喝下计入高光「喝药」（potionsDrunk）。 */
    fun drinkBigPotion() {
        if (state != STATE_PLAYING || paused) return
        if (bigPotions <= 0) { say("没有大药水了！"); return }
        if (hp >= maxHp) { say("生命已满，不用喝药。"); return }
        bigPotions--
        if (recycleCheck()) { bigPotions++; recycleFx() }   // v3.25：回瓶术
        potionsDrunk++
        val heal = potionHeal(BIG_POTION_HEAL_FRAC)
        hp = min(maxHp, hp + heal)
        floaters.add(FloatText(fx, fy - 0.75f, 0.9f, "+$heal", 0xFFFFC44D.toInt(), true))
        spawnParticle(fx, fy, 0xFFFFC44D.toInt(), 10, 2f)
        sfx("potion")
        spawnFx(FxSpecs.FX_HEAL, fx, fy, follow = true)
        say("你喝下大药水，恢复 $heal 点生命。")
    }

    /** v3.15：狂暴药剂——20 秒伤害 +25% / 移速 +10%（独立乘区见 weaponHitDamage/playerSpeed）。
     *  重复喝只把 rageT 刷新到满时长、不叠加倍率。不计高光「喝药」（那是回复口径）。
     *  v3.23：炼金术士时长 ×ALCH_RAGE_MUL（落定瞬间现算；rageT 本体不入档、口径自洽）。 */
    fun drinkRagePotion() {
        if (state != STATE_PLAYING || paused) return
        if (ragePotions <= 0) { say("没有狂暴药剂了！"); return }
        ragePotions--
        if (recycleCheck()) { ragePotions++; recycleFx() }   // v3.25：回瓶术
        val dur = RAGE_DURATION * (if (isAlchemist()) ALCH_RAGE_MUL else 1f)
        rageT = dur
        floaters.add(FloatText(fx, fy - 0.75f, 0.9f, "狂暴！", 0xFFFF7043.toInt(), true))
        spawnParticle(fx, fy, 0xFFFF7043.toInt(), 10, 2.2f)
        sfx("potion")
        say("狂暴药剂下肚！${dur.toInt()} 秒内伤害 +25%、移速 +10%。")
    }

    /** v3.15：护盾药剂——护盾 = 上限 ×30%（shieldAmount），持续到被打掉为止（无时间上限）。
     *  重复喝取较大值刷新、不叠加。不计高光「喝药」。 */
    fun drinkShieldPotion() {
        if (state != STATE_PLAYING || paused) return
        if (shieldPotions <= 0) { say("没有护盾药剂了！"); return }
        shieldPotions--
        if (recycleCheck()) { shieldPotions++; recycleFx() }   // v3.25：回瓶术
        shieldHp = max(shieldHp, shieldAmount())
        floaters.add(FloatText(fx, fy - 0.75f, 0.9f, "护盾 $shieldHp", 0xFF9ED8FF.toInt(), true))
        spawnParticle(fx, fy, 0xFF9ED8FF.toInt(), 10, 2f)
        sfx("potion")
        say("护盾药剂生效，获得 $shieldHp 点护盾（吸收攻击伤害）。")
    }

    // ================= UI 事件处理（MainActivity 调用） =================

    /** 武器箱选择：w=null 表示放弃（保持当前武器）。原武器会掉在脚下可再换回。 */
    fun resolveWeaponChoice(w: Weapon?) {
        if (pendingEvent != EV_WEAPON_CHEST) return
        if (w != null && !canUseWeapon(w)) { say(weaponLockText(w)); return }
        if (w != null) {
            stripModsToBag(weapon)   // v1.15：旧武器改装件先回背包再离手
            dropCurrentWeaponAtPlayer()
            weapon = w
            weaponGainHook?.invoke(w.type)   // v3.1：图鉴武器收集（宝箱选取）
            say("换上${w.displayName()}！")
        } else say("你留下了当前的${weapon.displayName()}。")
        eventWeapons = null
        eventArmor = null; eventArmorSlot = -1   // v2.7：防具卡随箱一并清
        pendingEvent = EV_NONE
        paused = false
    }

    /** v2.7：武器箱里选了防具卡——直接穿上，该槽旧件掉在脚下（与地面换装同一口径）。 */
    fun resolveArmorChoice() {
        if (pendingEvent != EV_WEAPON_CHEST) return
        val piece = eventArmor
        if (piece != null) {
            val old = equipArmor(piece)
            if (old != null) dropGroundItem(armorItem(fx.toInt().coerceIn(0, W - 1), fy.toInt().coerceIn(0, H - 1), old))   // v3.10：走掉落收口
            say("换上${piece.displayName()}！")
        }
        eventWeapons = null
        eventArmor = null; eventArmorSlot = -1
        pendingEvent = EV_NONE
        paused = false
    }

    /** v2.7：地面防具对比卡：take=true 换上（旧件留在原地，与武器换装同一口径）。 */
    fun resolveArmorSwap(take: Boolean) {
        val item = eventItem
        if (pendingEvent != EV_ARMOR_DROP || item == null || item.armor == null) {
            pendingEvent = EV_NONE; paused = false; return
        }
        if (take) {
            val newPiece = item.armor!!
            val old = equipArmor(newPiece)
            item.armor = old
            if (old != null) { item.value = old.def; item.nameIdx = old.rarity; item.lifeT = dropLifeFor(item) }   // v3.10：换下的防具此刻才落地，寿命按其品质重新计
            else items.remove(item)   // 理论不可达（空槽走直穿不弹窗），兜底防留空壳物
            say("换上${newPiece.displayName()}！")
        } else say("你没有捡这件防具。")
        eventItem = null
        pendingEvent = EV_NONE
        paused = false
    }

    /** 地面武器：take=true 换上（旧武器留在原地）。 */
    fun resolveDropSwap(take: Boolean) {
        val item = eventItem
        if (pendingEvent != EV_WEAPON_DROP || item == null || item.weapon == null) {
            pendingEvent = EV_NONE; paused = false; return
        }
        if (take && !canUseWeapon(item.weapon!!)) {
            say(weaponLockText(item.weapon!!))
        } else if (take) {
            stripModsToBag(weapon)   // v1.15：旧武器改装件回背包（留在原地的旧武器空槽）
            val old = weapon
            weapon = item.weapon!!
            item.weapon = old
            item.lifeT = dropLifeFor(item)   // v3.10：换下的武器此刻才落地，寿命按其品质重新计
            weaponGainHook?.invoke(weapon.type)   // v3.1：图鉴武器收集（地面换装）
            say("换上${weapon.displayName()}！")
        } else say("你没有捡这把武器。")
        eventItem = null
        pendingEvent = EV_NONE
        paused = false
    }

    // ================= v3.9：背包 =================

    /** 背包剩余格数。 */
    fun backpackFree(): Int = BACKPACK_CAP - backpack.size

    /** 武器入包（满包返回 false、不动任何状态）。改装件随武器编码走（格内武器可带改装）。 */
    fun backpackAddWeapon(w: Weapon): Boolean {
        if (backpack.size >= BACKPACK_CAP) return false
        backpack.add(BackpackEntry.ofWeapon(w))
        return true
    }

    /** 防具入包（满包返回 false、不动任何状态）。 */
    fun backpackAddArmor(p: ArmorPiece): Boolean {
        if (backpack.size >= BACKPACK_CAP) return false
        backpack.add(BackpackEntry.ofArmor(p))
        return true
    }

    /**
     * 背包装备武器：第 idx 格与当前武器互换——当前武器的改装件先卸回改装背包
     * （与地面/商店一切换武器路径同收口，离手武器恒空槽），旧武器回原格；
     * 格内武器自带的改装件随它一起上身。成功返回 true。
     */
    fun backpackEquipWeapon(idx: Int): Boolean {
        val e = backpack.getOrNull(idx) ?: return false
        val w = e.weapon ?: return false
        if (!canUseWeapon(w)) { say(weaponLockText(w)); return false }   // v4.80 专属校验
        stripModsToBag(weapon)
        val old = weapon
        weapon = w
        backpack[idx] = BackpackEntry.ofWeapon(old)
        weaponGainHook?.invoke(weapon.type)   // v3.1：图鉴武器收集（背包换装也是易主）
        say("换上${weapon.displayName()}！")
        return true
    }

    /**
     * 背包装备防具：第 idx 格与对应槽互换（走 equipArmor 收口：生命词条差值烘焙 +
     * 穿戴钩子）；旧件回原格，空槽时该格直接移除。成功返回 true。
     */
    fun backpackEquipArmor(idx: Int): Boolean {
        val e = backpack.getOrNull(idx) ?: return false
        val p = e.armor ?: return false
        val old = equipArmor(p)
        if (old != null) backpack[idx] = BackpackEntry.ofArmor(old) else backpack.removeAt(idx)
        say("换上${p.displayName()}！")
        return true
    }

    /**
     * 背包丢弃：第 idx 格掉在脚下——武器走 dropCurrentWeaponAtPlayer 同口径的地面物
     * （prompted=true 防刚放下立刻弹取舍窗），防具走 armorItem 同落点；地面物的存续
     * 口径与现行掉落物完全一致（本层内常驻、随楼层重生成消失）。成功返回 true。
     */
    fun backpackDrop(idx: Int): Boolean {
        val e = backpack.getOrNull(idx) ?: return false
        val tx = fx.toInt().coerceIn(0, W - 1); val ty = fy.toInt().coerceIn(0, H - 1)
        when {
            e.weapon != null -> {
                val drop = Item(I_WEAPON, tx, ty, 0, 0, e.weapon)
                drop.prompted = true
                dropGroundItem(drop)   // v3.10：走掉落收口（寿命+散布）
            }
            e.armor != null -> {
                val drop = armorItem(tx, ty, e.armor)
                drop.prompted = true
                dropGroundItem(drop)   // v3.10：同上
            }
            else -> return false
        }
        backpack.removeAt(idx)
        return true
    }

    /**
     * v4.3：把背包第 idx 格武器设为副武器——整件移出背包（不占格）；已有副武器时
     * 旧副武器回原格互换（背包格数不变）。改装件随武器本体走、不剥离（与快切同口径）。
     * 指定不是装备，不触发 weaponGainHook（快切上身时才触发）。
     */
    fun setSubWeaponFromBackpack(idx: Int): Boolean {
        val e = backpack.getOrNull(idx) ?: return false
        val w = e.weapon ?: return false
        if (!canUseWeapon(w)) { say(weaponLockText(w)); return false }   // v4.80 专属校验
        val old = subWeapon
        subWeapon = w
        if (old != null) backpack[idx] = BackpackEntry.ofWeapon(old) else backpack.removeAt(idx)
        say("副武器设为${w.displayName()}——战斗中点 ⇄ 快切！")
        return true
    }

    /** v4.3：副武器收回背包（须有空格；满包返回 false 不动状态）。改装件随件走、不剥离。 */
    fun subWeaponToBackpack(): Boolean {
        val w = subWeapon ?: return false
        if (!backpackAddWeapon(w)) return false
        subWeapon = null
        say("副武器${w.displayName()}收回背包。")
        return true
    }

    /**
     * v4.3：主/副武器快速切换——整件交换，**不剥改装**：两把武器各带各的改装件/
     * 进化/词条（编码天然支持，实例互换零损耗）。与背包换装（stripModsToBag 把
     * 离手武器改装件卸回改装背包）的口径刻意不同：快切是战斗内双持轮换、不是
     * 换装整理，剥离会让副武器永远裸奔。CD SUB_SWAP_CD 秒；切换后攻击间隔清零
     * （fireCd/swingCd/chargeT 全归零——新武器立即可出手，不继承旧武器攻速残值，
     * 也不因慢武器残 CD 卡住快武器；蓄力同理清零，与换下蓄能重炮清蓄力同口径）。
     * 镜像怪模仿型在生成瞬间锁定主武器类型，快切不跟随（与换武器不跟随同口径）。
     */
    fun swapWeapons(): Boolean {
        val sub = subWeapon ?: return false
        if (!canUseWeapon(sub)) { say(weaponLockText(sub)); return false }   // v4.80 专属校验
        if (state != STATE_PLAYING || paused || pendingEvent != EV_NONE) return false
        if (swapCdT > 0f) { swapBufferT = PlayLogic.SWAP_BUFFER_S; return false }   // v4.78 缓冲
        subWeapon = weapon
        weapon = sub
        swapCdT = SUB_SWAP_CD
        if (swapStrikeCdT <= 0f) swapStrikeT = SWAP_STRIKE_WINDOW   // v4.66：内冷却外才开窗（防旋转吃满）
        fireCd = 0f; swingCd = 0f; chargeT = 0f
        weaponGainHook?.invoke(weapon.type)   // v3.1：图鉴武器收集（快切上身也是易主）
        // v4.67 diff审查：内冷中窗口没开就不报切入一击（反馈不说谎）
        floaters.add(FloatText(fx, fy - 0.9f, 0.9f,
            if (swapStrikeT > 0f) "⇄ ${weapon.displayName()} · 切入一击!"
            else "⇄ ${weapon.displayName()}", 0xFFF5C542.toInt(), true))
        sfx("roll")
        return true
    }

    /** v4.66：切入一击消费——窗口内首个攻击动作调用，返回伤害乘区并清窗口（只吃一次）。 */
    fun consumeSwapStrikeMul(): Float {
        if (swapStrikeT <= 0f) return 1f
        swapStrikeT = 0f
        swapStrikeCdT = SWAP_STRIKE_ICD
        return SWAP_STRIKE_MUL
    }

    /** v4.66：武器是否可挥砍挡弹（C2 口径：激光/蓄能重炮/月刃轮不走通用近战，不可挡）。 */
    fun canParryWith(type: Int): Boolean =
        type != WP_LASER && type != WP_CHARGE && type != WP_MOONBLADE

    /**
     * v4.66：近战挡弹幕判定——挥砍窗口（swingT>0）内，敌方投射物进入本次挥砍
     * 射程+0.14 与弧宽内即击落。挥砍瞬间与 updateProjectiles 每帧各调一次
     * （高速弹靠窗口内逐帧扫掠，不做线段求交——弹速 ≤ 约 6 格/秒、帧移 ≤0.1 格，
     * 射程带宽足够）。回能每发 +2、单次挥砍封顶 +6；不反弹伤害。
     * Boss 普通投射物同口径可挡（激光/法阵/AoE 不是投射物，天然不可挡）。
     * 返回本次击落数。迭代外调用（handleAttack）与迭代内（updateProjectiles 循环前）
     * 均安全：本函数自带 removeAll，不在 projectiles 迭代中途改集合。
     */
    fun parryEnemyProjectiles(): Int {
        if (swingT <= 0f || swingRangeF <= 0f) return 0
        val hit = projectiles.filter { p ->
            !p.fromPlayer &&
                hypot(p.fx - fx, p.fy - fy) <= swingRangeF + 0.14f &&
                angleDiff(atan2(p.fy - fy, p.fx - fx), swingAngle) <= swingArcF
        }.sortedBy { hypot(it.fx - fx, it.fy - fy) }
            .take((PARRY_MAX_PER_SWING - parryThisSwing).coerceAtLeast(0))
        if (hit.isEmpty()) return 0
        projectiles.removeAll(hit.toSet())
        parryCountRun += hit.size; parryThisSwing += hit.size
        if (parryEnergyResetT <= 0f) { parryEnergyThisSwing = 0f; parryEnergyResetT = 1.0f }
        val gain = min(PARRY_ENERGY_CAP - parryEnergyThisSwing,
            PARRY_ENERGY_PER * hit.size).coerceAtLeast(0f)
        parryEnergyThisSwing += gain
        energy = min(MAX_ENERGY, energy + gain)
        for (p in hit) spawnParticle(p.fx, p.fy, 0xFF9ED8FF.toInt(), 4, 2.2f)
        floaters.add(FloatText(fx, fy - 1.1f, 0.8f, "🛡 格挡×${hit.size}",
            0xFF9ED8FF.toInt(), true))
        sfx("hit")
        return hit.size
    }

    /** 地面武器取舍第三选项：放入背包。满包返回 false 且不消费事件（UI 侧置灰/提示在前，
     *  这里只作兜底——事件与暂停态原样保留，玩家可改选换装或离开）。 */
    fun resolveDropToBackpack(): Boolean {
        val item = eventItem
        if (pendingEvent != EV_WEAPON_DROP || item == null || item.weapon == null) {
            pendingEvent = EV_NONE; paused = false; return false
        }
        val w = item.weapon!!
        if (!backpackAddWeapon(w)) return false
        items.remove(item)
        say("把${w.displayName()}放进了背包。")
        eventItem = null
        pendingEvent = EV_NONE
        paused = false
        return true
    }

    /** 地面防具取舍第三选项：放入背包（口径同武器版；空槽直穿路径不走事件、不受影响）。 */
    fun resolveArmorToBackpack(): Boolean {
        val item = eventItem
        if (pendingEvent != EV_ARMOR_DROP || item == null || item.armor == null) {
            pendingEvent = EV_NONE; paused = false; return false
        }
        val p = item.armor!!
        if (!backpackAddArmor(p)) return false
        items.remove(item)
        say("把${p.displayName()}放进了背包。")
        eventItem = null
        pendingEvent = EV_NONE
        paused = false
        return true
    }

    private fun dropCurrentWeaponAtPlayer() {
        val tx = fx.toInt().coerceIn(0, W - 1); val ty = fy.toInt().coerceIn(0, H - 1)
        val drop = Item(I_WEAPON, tx, ty, 0, 0, weapon)
        drop.prompted = true   // 避免刚放下就立刻弹换装窗
        dropGroundItem(drop)   // v3.10：走掉落收口（寿命+散布）
    }

    /** 商店购买：kind 0=武器 1=药水 2=复活币 3=改装件（v1.15） 4=防具（v2.7）。返回结果文案。 */
   
// ================= v4.70：扭蛋机 + 雇佣兵 =================

/** 雇佣兵清场收口（解雇/阵亡/真死/新局/读档重建共用；不返金）。 */
/** v4.72：雇佣兵实体 hp/maxHp 与 mercHp/mercMaxHp 同步收口（唯一真值是后者；
* 实体字段供绘制/通用 Monster 路径读取，雇佣/受击/治疗/跨层缩放/读档重建后调用）。 */
internal fun syncMercEntity() {
val a = merc ?: return
a.hp = mercHp; a.maxHp = mercMaxHp
}

private fun dismissMerc() {
merc = null; mercKind = -1; mercHp = 0; mercMaxHp = 0; mercDmg = 0
mercAtkCd = 0f; mercFollowing = false
}

/** 雇佣兵受击（转火接触/敌弹）：扣血、闪白、阵亡播报并清场。 */
private fun damageMerc(dmg: Int) {
if (!mercAlive() || dmg <= 0) return
mercHp -= dmg
syncMercEntity()
merc!!.flashT = 0.12f
spawnParticle(merc!!.fx, merc!!.fy, 0xFFFFD76E.toInt(), 5, 1.8f)
if (mercHp <= 0) {
val name = MERC_NAMES[mercKind]
spawnParticle(merc!!.fx, merc!!.fy, 0xFFFFD76E.toInt(), 16, 2.6f)
floaters.add(FloatText(merc!!.fx, merc!!.fy - 0.9f, 1.2f, "$name 阵亡！", 0xFFFF8A8A.toInt(), true))
say("⚔ 雇佣兵$name 阵亡了——合同终止，不可复活（可在商人处再雇）。")
sfx("hurt")
dismissMerc()
}
}

/** 当前雇佣兵单次伤害现算（盟友在场 ×0.7 衰减；快照本身不改）。 */
fun mercHitDamage(): Int =
if (!mercAlive()) 0 else max(1, (mercDmg *
(if (ally!= null && allyT > 0f) MERC_ALLY_DECAY else 1f)).roundToInt())

/**
* 雇佣兵单帧行为（updateMonsters 之后的安全段，同盟友口径）：
* 同房 MERC_RANGE 内最近怪为目标——剑士贴身砍、弓手/法师保持距离射 kind=8 弹
* （法师命中溅射）；无目标跟随玩家（迟滞同盟友）；超距/换层瞬移回玩家身边
* （跨层保留的落点回收）。命中挂 mercAggroT 转火标记。
*/
private fun updateMerc(dt: Float) {
val a = merc?: return
if (!mercAlive()) { dismissMerc(); return}
if (mercAtkCd > 0f) mercAtkCd -= dt
if (a.flashT > 0) a.flashT -= dt
val pc = playerCell()
a.roomCell = pc
if (hypot(fx - a.fx, fy - a.fy) > 9f) { a.fx = fx - 0.8f; a.fy = fy + 0.4f}
var target: Monster? = null; var bestD = MERC_RANGE
for (m in monsters) {
if (m.roomCell!= pc || m.hp <= 0) continue
val d = hypot(m.fx - a.fx, m.fy - a.fy)
if (d < bestD) { bestD = d; target = m}
}
val t = target
if (t!= null) {
val dx = t.fx - a.fx; val dy = t.fy - a.fy
val dist = hypot(dx, dy)
if (dist > 0.001f) a.faceAngle = atan2(dy, dx)
val reach = if (mercKind == 0) a.radius + t.radius + 0.15f else MERC_ARCHER_RANGE
if (dist <= reach) {
if (mercAtkCd <= 0f) {
mercAtkCd = MERC_ATK_CD[mercKind]
t.mercAggroT = ALLY_AGGRO_TIME
if (mercKind == 0) {
damageMonster(t, mercHitDamage(), a.faceAngle, 1.5f, fromTalent = true, src = SRC_ALLY)
} else {
projectiles.add(Projectile(a.fx, a.fy - 0.15f,
cos(a.faceAngle) * 8f, sin(a.faceAngle) * 8f,
mercHitDamage(), true, life = 0.9f, kind = 8).also { it.mercKindSnap = mercKind })
sfx("shoot")
}
}
} else if (dist > 0.001f) {
chaseMove(a, dx / dist, dy / dist, playerSpeed(), dt)
}
} else {
val dx = fx - a.fx; val dy = fy - a.fy
val dist = hypot(dx, dy)
if (dist > SUMMON_FOLLOW_DIST) mercFollowing = true
if (dist <= SUMMON_STOP_DIST) mercFollowing = false
if (mercFollowing && dist > 0.001f) {
a.faceAngle = atan2(dy, dx)
chaseMove(a, dx / dist, dy / dist, playerSpeed(), dt)
}
}
}

/** 扭蛋品质封顶重掷：rollWeapon/rollArmor 结果超稀有则重掷（战斗流，上限 24 次后钳制）。 */
private fun gachaWeapon(): Weapon {
var w = rollWeapon(rng = rnd); var guard = 0
while (w.rarity > GACHA_RARITY_CAP && guard++ < 24) w = rollWeapon(rng = rnd)
if (w.rarity > GACHA_RARITY_CAP) w = clampWeaponToRarity(w, GACHA_RARITY_CAP)
return w
}

/**
 * v4.71：武器品质钳制整件重构（v4.70 diff 审查 P1：旧兜底只改 rarity 标签，
 * power/暴击/攻速/词条仍是史诗传说数值，等于白送高品质）。按 rollWeapon 的
 * 稀有档公式重算 power（powerBase 以 effFloor 现算、rng 补 0..3 浮动走战斗流），
 * 副属性按稀有档（1 条）重掷、词条按稀有档必带一条重掷、split 清除、耐久回满。
 * 类型保留（玩家看到的还是那把武器，只是成色降到稀有）。internal 供 JVM 直测。
 */
internal fun clampWeaponToRarity(w: Weapon, cap: Int): Weapon {
val powerBase = 5 + effFloor() * 2 + rnd.nextInt(0, 4)
val power = (powerBase * RARITY_MUL[cap]).roundToInt() + cap * 2
var crit = 0; var rateMul = 1f; var energyMul = 1f
when (rnd.nextInt(3)) {
0 -> crit = 12 + rnd.nextInt(7)
1 -> rateMul = 1.15f
else -> energyMul = 0.8f
}
val out = Weapon(w.type, cap, power, crit, rateMul, energyMul, false)
out.affix = rnd.nextInt(WAFF_NAMES.size)
out.durability = out.durabilityMax()
return out
}
private fun gachaArmor(): ArmorPiece {
var ap = rollArmor(rng = rnd); var guard = 0
while (ap.rarity > GACHA_RARITY_CAP && guard++ < 24) ap = rollArmor(rng = rnd)
if (ap.rarity > GACHA_RARITY_CAP) {
ap.rarity = GACHA_RARITY_CAP
ap.def = armorPieceDef(ap.slot, ap.rarity, effFloor())
ap.genFloor = effFloor()
rollArmorAffixes(ap, rnd)
ap.setId = rnd.nextInt(SET_NAMES.size) // v4.71：套装按稀有档必带重掷，整件口径统一
}
return ap
}

/**
* v4.70 扭蛋一抽（商人面板调用）：扣金、战斗流掷点、保底计数维护。
* 返回结果文案（金币不足不扣不掷）。装备落地拾取不强制换装。
*/
// v4.73：最近一抽结构化分类（0武器/1防具/2药剂/3材料/4药水返金，-1未抽/金币不足）
// ——pullGachaTimes 汇总改读此值，不再按中文文案 contains 分类（文案改字即错分）。
var lastGachaKind = -1
    private set
fun pullGacha(quiet: Boolean = false): String {
val price = gachaPrice()
if (gold < price) { lastGachaKind = -1; return "金币不够（扭蛋需要 $price）。" }
gold -= price; gachaPulls++
val pityNow = gachaPity >= GACHA_PITY_AT
val roll = rnd.nextInt(100)
val kind = when {
pityNow -> if (rnd.nextBoolean()) 0 else 1 // 保底：武器/防具各半
roll < 25 -> 0; roll < 40 -> 1; roll < 55 -> 2; roll < 85 -> 3; else -> 4
}
val px = fx.toInt().coerceIn(0, W - 1); val py = fy.toInt().coerceIn(0, H - 1)
val msg = when (kind) {
0 -> { val w = gachaWeapon()
dropGroundItem(Item(I_WEAPON, px, py, w.power, w.type, w))
"扭蛋开出武器！已落在脚下（不自动换装）。"}
1 -> { val ap = gachaArmor()
dropGroundItem(armorItem(px, py, ap))
"扭蛋开出防具！已落在脚下（不自动换装）。"}
2 -> { val ek = rnd.nextInt(ELIX_NAMES.size)
if (gainElixir(ek)) "扭蛋开出${ELIX_NAMES[ek]}（现有 ${elixirCount(ek)} 瓶）。"
else { gold += GACHA_REFUND; "${ELIX_NAMES[ek]}已满，扭蛋折返 $GACHA_REFUND 金币。"}}
3 -> { // 材料包：铁矿石×2 + 药草/皮革各1（精华不入池，守高级合成门槛）
ironOre = min(MATERIAL_CAP, ironOre + 2)
herbs = min(MATERIAL_CAP, herbs + 1)
leather = min(MATERIAL_CAP, leather + 1)
"扭蛋开出材料包：铁矿石×2、药草×1、皮革×1。"}
else -> { gold += GACHA_REFUND
if (potions < potionCap()) { potions++; "扭蛋开出治疗药水×1，并返 $GACHA_REFUND 金币。"}
else "药水包已满，扭蛋返 $GACHA_REFUND 金币。"}
}
gachaPity = if (kind <= 1) 0 else min(GACHA_PITY_AT, gachaPity + 1)
lastGachaKind = kind
// v4.73：连抽 quiet 时逐抽不播报/不响音效，只由汇总说一次（播报合并，防刷屏）
if (!quiet) { say("🎰 $msg（保底进度 $gachaPity/$GACHA_PITY_AT）"); sfx("levelup") }
return msg + "（保底 $gachaPity/$GACHA_PITY_AT）"
}

/** v4.72：扭蛋连抽（商人面板十连）——逐抽走同一 pullGacha 漏斗（概率/保底/
* 品质封顶/RNG 序列与连点单抽逐项一致，零经济改动不打折）；金币不足抽到哪算哪。
* 返回分类汇总文案。装备仍经 dropGroundItem 散落脚下邻格（既有散列逻辑）。 */
fun pullGachaTimes(times: Int): String {
val want = times.coerceIn(1, 10)
var done = 0; var wp = 0; var ar = 0; var el = 0; var mat = 0; var pot = 0
while (done < want) {
if (gold < gachaPrice()) break
pullGacha(quiet = true) // v4.73：逐抽静默，汇总播报一次（Toast/日志合并）
done++
when (lastGachaKind) { // v4.73：结构化分类，不再 contains 中文文案
0 -> wp++; 1 -> ar++; 3 -> mat++; 4 -> pot++; else -> el++
}
}
if (done == 0) return "金币不够（扭蛋需要 ${gachaPrice()}/抽）。"
val parts = ArrayList<String>()
if (wp > 0) parts += "武器×$wp"
if (ar > 0) parts += "防具×$ar"
if (el > 0) parts += "药剂×$el"
if (mat > 0) parts += "材料包×$mat"
if (pot > 0) parts += "药水/返金×$pot"
val summary = "扭蛋连抽 $done/$want 抽：${parts.joinToString("、")}（装备已散落在脚下，保底 $gachaPity/$GACHA_PITY_AT）"
say("🎰 $summary"); sfx("levelup") // v4.73：连抽只播报/响一次
return summary
}

/** v4.70 雇佣本层展示职业（商人面板）：扣金、快照血量/伤害、生成随从。 */
fun hireMerc(): String {
if (mercAlive()) return "已经有一名雇佣兵了（${MERC_NAMES[mercKind]}，血量 $mercHp/$mercMaxHp）。"
val price = mercPrice()
if (gold < price) return "金币不够（雇佣需要 $price）。"
gold -= price
mercKind = mercOfferKind()
mercMaxHp = max(50, (maxHp * MERC_HP_FRAC).roundToInt())
mercHp = mercMaxHp
mercDmg = max(1, (weaponHitDamage(weapon) * MERC_DMG_FRAC[mercKind]).roundToInt())
merc = Monster(MERC_ID, MERC_TYPES[mercKind], fx - 0.8f, fy + 0.4f,
mercHp, mercMaxHp, 0, 0, 0, 0, playerCell(), false)
syncMercEntity() // v4.72：雇佣落定同步
mercAtkCd = 0f; mercFollowing = false
say("⚔ ${MERC_NAMES[mercKind]} 加入队伍！血量 $mercMaxHp、单次伤害 $mercDmg，跨层跟随至阵亡。")
sfx("levelup")
return "雇佣${MERC_NAMES[mercKind]}成功！血量 $mercMaxHp，单次伤害 $mercDmg。"
}

/** v4.70 商人处治疗雇佣兵（40 金回满，吃 shopPrice）。 */
fun healMerc(): String {
if (!mercAlive()) return "没有雇佣兵需要治疗。"
if (mercHp >= mercMaxHp) return "${MERC_NAMES[mercKind]} 血量已满。"
val price = shopPrice(MERC_HEAL_PRICE)
if (gold < price) return "金币不够（治疗需要 $price）。"
gold -= price; mercHp = mercMaxHp
syncMercEntity() // v4.72：治疗回满同步
say("⚔ ${MERC_NAMES[mercKind]} 治疗完毕，血量回满 $mercMaxHp。")
return "${MERC_NAMES[mercKind]} 已回满血量。"
}

/** v4.70 解雇（免费不返金）。 */
fun dismissMercByPlayer(): String {
if (!mercAlive()) return "没有雇佣兵。"
val name = MERC_NAMES[mercKind]
dismissMerc()
say("⚔ $name 离队了（解雇不返金币）。")
return "$name 已离队。"
}

 fun buyFromShop(kind: Int): String {
        return when (kind) {
            0 -> {
                val w = shopWeapon
                if (w == null || shopWeaponSold) "武器已经卖掉了。"
                else if (!canUseWeapon(w)) weaponLockText(w)   // v4.80 专属校验（不扣金）
                else if (gold < shopPrice(shopWeaponPrice)) "金币不够（需要 ${shopPrice(shopWeaponPrice)}）。"   // v3.26：实价走 shopPrice 收口
                else {
                    gold -= shopPrice(shopWeaponPrice)
                    shopWeaponSold = true
                    stripModsToBag(weapon)   // v1.15：旧武器改装件回背包
                    dropCurrentWeaponAtPlayer()
                    weapon = w
                    weaponGainHook?.invoke(w.type)   // v3.1：图鉴武器收集（商店购买）
                    shopWeapon = null
                    "买下${w.displayName()}！（旧武器掉在脚下）"
                }
            }
            3 -> {
                if (shopMod !in MOD_NAMES.indices || shopModSold) "改装件已经卖掉了。"
                else if (gold < shopPrice(MOD_SHOP_PRICE)) "金币不够（需要 ${shopPrice(MOD_SHOP_PRICE)}）。"   // v3.26：同上
                else {
                    gold -= shopPrice(MOD_SHOP_PRICE)
                    shopModSold = true
                    modBag[shopMod]++
                    modGainHook?.invoke(shopMod)   // v3.1：图鉴改装收集（商店直购不走 gainMod，单独报）
                    "买下改装件【${MOD_NAMES[shopMod]}】，已放进背包（暂停菜单「改装」装配）。"
                }
            }
            4 -> {
                // v2.7：防具买下直接穿上（该槽旧件掉在脚下，与武器购买同口径）
                val ap = shopArmor
                if (ap == null || shopArmorSold) "防具已经卖掉了。"
                else if (gold < shopPrice(shopArmorPrice)) "金币不够（需要 ${shopPrice(shopArmorPrice)}）。"   // v3.26：同上
                else {
                    gold -= shopPrice(shopArmorPrice)
                    shopArmorSold = true
                    val old = equipArmor(ap)
                    if (old != null) dropGroundItem(armorItem(fx.toInt().coerceIn(0, W - 1), fy.toInt().coerceIn(0, H - 1), old))   // v3.10：走掉落收口
                    shopArmor = null
                    "买下${ap.displayName()}！已穿上${if (old != null) "，旧件掉在脚下" else ""}。"
                }
            }
            1 -> {
                if (shopPotionLeft <= 0) "药水卖完了。"
                else if (potions >= potionCap()) "药水包已满。"
                else if (gold < shopPrice(shopPotionPriceNow())) "金币不够（需要 ${shopPrice(shopPotionPriceNow())}）。"   // v3.26：同上
                else {
                    gold -= shopPrice(shopPotionPriceNow()); shopPotionLeft--; potions++
                    "买了一瓶药水（现有 $potions 瓶）。"
                }
            }
            5 -> {
                // v3.15：商店药剂货位（每店一种、卖掉不补；满库存直接拒绝不扣钱，与药水格同口径）
                val ek = shopElixir
                if (ek !in ELIX_NAMES.indices || shopElixirSold) "药剂已经卖掉了。"
                else if (elixirCount(ek) >= elixirCap(ek)) "${ELIX_NAMES[ek]}已满（上限 ${elixirCap(ek)} 瓶），买不了了。"
                else if (gold < shopPrice(SHOP_ELIXIR_PRICE)) "金币不够（需要 ${shopPrice(SHOP_ELIXIR_PRICE)}）。"   // v3.26：同上
                else {
                    gold -= shopPrice(SHOP_ELIXIR_PRICE); shopElixirSold = true; gainElixir(ek)
                    "买下${ELIX_NAMES[ek]}！（现有 ${elixirCount(ek)} 瓶）"
                }
            }
            else -> {
                if (shopReviveSold) "复活币已经卖掉了。"
                else if (reviveCoin) "你已经有一枚复活币了。"
                else if (gold < shopPrice(SHOP_REVIVE_PRICE)) "金币不够（需要 ${shopPrice(SHOP_REVIVE_PRICE)}）。"   // v3.26：同上
                else {
                    gold -= shopPrice(SHOP_REVIVE_PRICE); shopReviveSold = true; reviveCoin = true
                    "买下复活币！下次倒下时以半血复活。"
                }
            }
        }
    }

    fun closeMerchantEvent() {
        if (pendingEvent == EV_MERCHANT) pendingEvent = EV_NONE
        paused = false
    }

    /**
     * v4.9：黑市购买（index = blackGoods 下标）。每件限购一次；金币不足/满库存
     * 不扣钱；入包全走现行收口（武器换装同商店、改装 gainMod、防具 equipArmor、
     * 大药水 gainElixir）。定价已含 ×1.8、不再吃市侩契约 shopPrice。买空后
     * 商人消失（hasBlackMarket=false，对话面板据此留收摊台词）。返回结果文案。
     */
    fun buyFromBlackMarket(index: Int): String {
        if (!hasBlackMarket || index !in blackGoods.indices) return "影商已经不在了。"
        val good = blackGoods[index]
        if (good.sold) return "这件已经卖掉了。"
        if (good.kind == BM_WEAPON && good.weapon != null && !canUseWeapon(good.weapon!!))
            return weaponLockText(good.weapon!!)   // v4.80 专属校验（不扣金）
        if (good.kind == BM_ELIXIR && elixirCount(ELIX_BIG) >= elixirCap(ELIX_BIG))
            return "${ELIX_NAMES[ELIX_BIG]}已满（上限 ${elixirCap(ELIX_BIG)} 瓶），买不了了。"
        if (gold < good.price) return "金币不够（需要 ${good.price}）。"
        gold -= good.price
        good.sold = true
        val msg = when (good.kind) {
            BM_WEAPON -> {
                val w = good.weapon!!
                stripModsToBag(weapon)
                dropCurrentWeaponAtPlayer()
                weapon = w
                weaponGainHook?.invoke(w.type)
                "买下${w.displayName()}！（旧武器掉在脚下）"
            }
            BM_ARMOR -> {
                val ap = good.armor!!
                val old = equipArmor(ap)
                if (old != null) dropGroundItem(armorItem(
                    fx.toInt().coerceIn(0, W - 1), fy.toInt().coerceIn(0, H - 1), old))
                "买下${ap.displayName()}！已穿上${if (old != null) "，旧件掉在脚下" else ""}。"
            }
            BM_MODS -> {
                gainMod(good.mod1); gainMod(good.mod2)
                "买下改装件【${MOD_NAMES[good.mod1]}】与【${MOD_NAMES[good.mod2]}】，已放进背包。"
            }
            else -> {
                gainElixir(ELIX_BIG)
                "买下${ELIX_NAMES[ELIX_BIG]}！（现有 ${elixirCount(ELIX_BIG)} 瓶）"
            }
        }
        if (blackGoods.all { it.sold }) {
            hasBlackMarket = false
            say("影商收起摊子，融进了影子里。")
        }
        return msg
    }

    fun closeBlackMarketEvent() {
        if (pendingEvent == EV_BLACK_MARKET) pendingEvent = EV_NONE
        paused = false
    }

    // ================= v3.12：连战轮间商店 =================

    /** 轮间商店是否开放：连战模式且间歇中（draft 对话框打开期间）。开轮后恒关。 */
    fun rushShopOpen(): Boolean = isRush() && rushIntermission

    /** 轮间商店按当前轮次的实价。 */
    fun rushShopPriceNow(base: Int): Int = rushShopPrice(base, rushRound)

    /**
     * 轮间商店购买：kind 0=药水 1=圣光沐浴 2=复活币 3=随机改装件 4/5/6=增益（狂怒/疾风/坚韧）。
     * 返回结果文案（与 buyFromShop 同口径：成功说明去向、失败说明原因，UI 只管 Toast + 刷新）。
     * 口径定案：
     * - 仅间歇期可买（rushShopOpen），战斗中/非连战一律拒绝——商店入口本身也只在间歇
     *   draft 对话框内出现，这里是 Game 侧的第二道闸（自测/防绕过）。
     * - 药水满包（9 瓶）直接拒绝不扣钱（与商店房 buyFromShop(1) 的「药水包已满」同口径，
     *   不走「满包折金」——折金是拾取/奖励路径的口径，购买路径历来是拒绝）。
     * - 复活币单枚持有（与全游戏一致：已有时拒绝），不设间歇限购（有币买不了、无币随便买）。
     * - 随机改装件走 gainMod(rollMod())：rollMod 默认战斗流（与精英掉落/宝箱附赠同流），
     *   不碰生成流——生成指纹不受购物影响（自测断言）。
     * - 增益记待生效位，开下一轮时转正（见 startNextRushRoundIfReady），只活一轮。
     */
    fun buyFromRushShop(kind: Int): String {
        if (!rushShopOpen()) return "商店只在轮次间歇开放。"
        return when (kind) {
            0 -> {
                val price = rushShopPriceNow(RUSH_SHOP_POTION_BASE)
                if (potions >= potionCap()) "药水包已满（${potionCap()} 瓶），买不了了。"
                else if (gold < price) "金币不够（需要 $price）。"
                else {
                    gold -= price; potions++
                    "买了一瓶药水（现有 $potions 瓶）。"
                }
            }
            1 -> {
                val price = rushShopPriceNow(RUSH_SHOP_BATH_BASE)
                if (rushShopBathUsed) "本轮间歇已经沐浴过了。"
                else if (gold < price) "金币不够（需要 $price）。"
                else {
                    gold -= price; rushShopBathUsed = true; hp = maxHp
                    "圣光沐浴，生命全回复！"
                }
            }
            2 -> {
                val price = rushShopPriceNow(RUSH_SHOP_REVIVE_BASE)
                if (reviveCoin) "你已经有一枚复活币了。"
                else if (gold < price) "金币不够（需要 $price）。"
                else {
                    gold -= price; reviveCoin = true
                    "买下复活币！下次倒下时以半血复活。"
                }
            }
            3 -> {
                val price = rushShopPriceNow(RUSH_SHOP_MOD_BASE)
                if (rushShopModsBought >= RUSH_SHOP_MOD_LIMIT) "改装件买够了（每间歇限 $RUSH_SHOP_MOD_LIMIT 件）。"
                else if (gold < price) "金币不够（需要 $price）。"
                else {
                    gold -= price; rushShopModsBought++
                    gainMod(rollMod())
                    "买下随机改装件（本间歇第 $rushShopModsBought 件），已放进背包。"
                }
            }
            else -> {
                val buff = kind - 3   // kind 4/5/6 → 增益 1/2/3（狂怒/疾风/坚韧）
                val price = rushShopPriceNow(RUSH_SHOP_BUFF_BASE)
                if (buff !in RUSH_BUFF_RAGE..RUSH_BUFF_TOUGH) "没有这件商品。"
                else if (rushBuffPending != RUSH_BUFF_NONE) "本间歇已经买过增益【${RUSH_BUFF_NAMES[rushBuffPending]}】了。"
                else if (gold < price) "金币不够（需要 $price）。"
                else {
                    gold -= price; rushBuffPending = buff
                    "买下增益【${RUSH_BUFF_NAMES[buff]}】，下一轮全程生效！"
                }
            }
        }
    }

    // ================= v1.8：NPC 结算 =================

    /** 关闭任一 NPC 对话事件（与 closeMerchantEvent 同语义）。 */
    fun closeNpcEvent() {
        if (pendingEvent == EV_NPC_SMITH || pendingEvent == EV_NPC_VETERAN || pendingEvent == EV_NPC_IMP ||
            pendingEvent == EV_NPC_WATCHER || pendingEvent == EV_NPC_HERBALIST || pendingEvent == EV_NPC_STORYTELLER ||
            pendingEvent == EV_EVENT_ALTAR || pendingEvent == EV_EVENT_SPRING || pendingEvent == EV_EVENT_GAMBLER ||
            pendingEvent == EV_EVENT_WELL || pendingEvent == EV_EVENT_PACT || pendingEvent == EV_EVENT_CURSE ||
            pendingEvent == EV_EVENT_REMNANT || pendingEvent == EV_EVENT_FOUNDRY || pendingEvent == EV_EVENT_SCRIBE ||
            pendingEvent == EV_EVENT_RIFT || pendingEvent == EV_EVENT_SACRIFICE || pendingEvent == EV_EVENT_CURSED_CHEST ||
            pendingEvent == EV_WORLD_CAMP || pendingEvent == EV_WORLD_CAVE) {
            pendingEvent = EV_NONE
        }
        gamblerStage = 0   // v3.0：赌徒大奖待选状态只活在对话内，关对话即作废（注已押下不退）
        paused = false
    }

    // ================= v3.0：事件房结算（对话选项点选时调用；成本与结算都在 Game 侧） =================

    /** 祭坛献祭的支付量 = 当前生命 ×25%（向下取整保底口径用 roundToInt，与全仓口径一致）。 */
    fun altarSacrificeCost(): Int = (hp * ALTAR_HP_FRAC).roundToInt()

    /** 献祭可否：支付量 ≥1 且支付后至少剩 1 点生命（生命太低时祭坛拒绝）。 */
    fun canSacrifice(): Boolean {
        val cost = altarSacrificeCost()
        return cost >= 1 && hp - cost >= 1
    }

    /**
     * 祭坛献祭：成功返回赐福 id（0=天赋三选一 1=金币 2=改装件 3=本层祝福），
     * -1 = 已使用/事件不对，-2 = 生命不足被拒（不置已使用，可养好再来）。
     * 赐福四选一等权（战斗流掷定）；天赋走 pendingDrafts 欠账——对话关掉后
     * update 的 startDraftIfNeeded 会自动开 draft。
     */
    fun resolveAltarSacrifice(): Int {
        if (pendingEvent != EV_EVENT_ALTAR || eventUsed) return -1
        if (!canSacrifice()) return -2
        hp -= altarSacrificeCost()
        eventUsed = true
        val gift = rnd.nextInt(4)
        when (gift) {
            0 -> { pendingDrafts++; say("祭坛赐福：一次领悟的机会——选一项天赋！") }
            1 -> { val g = addGold(ALTAR_GOLD_BASE + ALTAR_GOLD_PER_FLOOR * floor); say("祭坛赐福：金币 +$g！") }
            2 -> gainMod(rollMod())
            else -> { altarBlessing = true; say("祭坛赐福：本层之内，你的武器燃着微光——伤害 +15%！") }
        }
        spawnParticle(fx, fy, 0xFFE0563A.toInt(), 14, 2.6f)
        fireEventUse()
        return gift
    }

    /** 泉水畅饮：回复 50% 最大生命，返回实际回复量；已使用返回 -1。 */
    fun resolveSpringDrink(): Int {
        if (pendingEvent != EV_EVENT_SPRING || eventUsed) return -1
        eventUsed = true
        val heal = (maxHp * SPRING_HEAL_FRAC * contractHealMul() * factorHealMul()).roundToInt().coerceAtLeast(1)   // v4.67 贫瘠   // v3.26：苦行契约回复乘区同挂泉水畅饮（与 potionHeal 同口径）
        val real = min(maxHp, hp + heal) - hp
        hp += real
        say("泉水甘冽：恢复 $real 点生命。")
        spawnParticle(fx, fy, 0xFF5AB0E0.toInt(), 12, 2.4f)
        fireEventUse()
        return real
    }

    /** 泉水汲水：药水 ×2（满包逐瓶按现行口径折 15 金币），返回实际得瓶数；已使用返回 -1。 */
    fun resolveSpringDraw(): Int {
        if (pendingEvent != EV_EVENT_SPRING || eventUsed) return -1
        eventUsed = true
        var gained = 0
        repeat(2) { if (potions < potionCap()) { potions++; gained++ } else addGold(15) }
        say("汲了两瓶泉水（药水 +$gained，装不下的折了金币）。")
        fireEventUse()
        return gained
    }

    /**
     * 赌徒押一注：返回 0=输 1=赢（返 GAMBLE_WIN_PAY） 2=大奖（转 gamblerStage=1 待二选一），
     * -1 = 金币不足（不扣注、不耗注数），-2 = 注数耗尽/事件不对。
     * 每注完成即触发 eventUseHook（成就「命运之轮」按注计）。
     * 注数耗尽且不在大奖待选时，赌徒离场（eventUsed 置位，物件消失）。
     */
    fun resolveGambleBet(): Int {
        if (pendingEvent != EV_EVENT_GAMBLER || eventUsed || gamblerStage != 0) return -2
        if (gamblerBetsLeft <= 0) return -2
        if (gold < GAMBLE_COST) return -1
        gold -= GAMBLE_COST
        gamblerBetsLeft--
        val roll = rnd.nextFloat()
        val result = when {
            roll < GAMBLE_JACKPOT_CHANCE -> { gamblerStage = 1; 2 }
            roll < GAMBLE_JACKPOT_CHANCE + GAMBLE_WIN_CHANCE -> { addGold(GAMBLE_WIN_PAY); 1 }
            else -> 0
        }
        if (gamblerBetsLeft <= 0 && gamblerStage == 0) eventUsed = true
        fireEventUse()
        return result
    }

    /**
     * 赌徒大奖二选一：takeMod=true 拿随机改装件；false 拿稀有+武器——武器按现行
     * 地面掉落路径落在赌徒身旁空地（走过去触发 EV_WEAPON_DROP 取舍），落点找不到
     * 空地时兜底直接换上（旧武器改装件照 stripModsToBag 卸回背包、旧武器消失，
     * 与旧单件护甲时代的自动换装兜底同口径，极小概率才走到）。
     */
    fun resolveGambleJackpot(takeMod: Boolean) {
        if (pendingEvent != EV_EVENT_GAMBLER || gamblerStage != 1) return
        gamblerStage = 0
        if (takeMod) {
            gainMod(rollMod())
        } else {
            val w = rollWeapon(minRarity = 2)
            val room = roomByCell(eventCell)
            val spot = if (room != null) randomFreeTileInRoom(room, rnd) else null
            if (spot != null) {
                dropGroundItem(Item(I_WEAPON, spot % W, spot / W, 0, 0, w))   // v3.10：走掉落收口
                say("赌徒把【${w.displayName()}】扔在脚边——走过去看看要不要换。")
            } else {
                stripModsToBag(weapon)
                weapon = w
                weaponGainHook?.invoke(w.type)   // v3.1：图鉴武器收集（赌徒兜底直给）
                say("赌徒直接把【${w.displayName()}】塞进你手里！")
            }
        }
        if (gamblerBetsLeft <= 0) eventUsed = true
    }

    // ================= v3.6：事件房第二批结算 =================

    /** 许愿井投币价 = 30 + 5×当前层。 */
    fun wellCost(): Int = WELL_COST_BASE + WELL_COST_PER_FLOOR * floor

    /**
     * 许愿井投币：返回结果 id（0=治疗 1=药水 2=金币返还 3=无事发生 4=改装件
     * 5=药水满包折金），-1 = 已用尽/事件不对，-2 = 金币不足（不扣钱、不耗次数）。
     * 结果走战斗流加权（治疗 35 / 药水 20 / 返金 20 / 无事 15 / 改装件 10）；
     * 金币返还 = 2 倍投币价走 addGold 漏斗；药水满包按现行口径折 15 金币。
     * 每投一次触发一次 eventUseHook（与赌徒按注计同口径）；投满 WELL_COINS 次井干
     * （eventUsed 置位，之后再交互只剩 flavor）。
     */
    fun resolveWellThrow(): Int {
        if (pendingEvent != EV_EVENT_WELL || eventUsed) return -1
        if (wellCoinsLeft <= 0) return -1
        val cost = wellCost()
        if (gold < cost) return -2
        gold -= cost
        wellCoinsLeft--
        val roll = rnd.nextFloat()
        val result = when {
            roll < WELL_HEAL_CHANCE -> {
                val heal = (maxHp * WELL_HEAL_FRAC).roundToInt().coerceAtLeast(1)
                val real = min(maxHp, hp + heal) - hp
                hp += real
                say("金币沉入井底，井水泛起微光——恢复 $real 点生命。")
                spawnParticle(fx, fy, 0xFF7FD4A8.toInt(), 12, 2.4f)
                0
            }
            roll < WELL_HEAL_CHANCE + WELL_POTION_CHANCE -> {
                if (potions < potionCap()) {
                    potions++
                    say("一瓶药水从井底浮了上来！")
                    1
                } else {
                    val g = addGold(15)
                    say("药水包装不下，井水把它换成了 $g 金币。")
                    5
                }
            }
            roll < WELL_HEAL_CHANCE + WELL_POTION_CHANCE + WELL_GOLD_CHANCE -> {
                val g = addGold(cost * 2)
                say("金币哗啦啦涌出井口——返你 $g 金币！")
                2
            }
            roll < WELL_HEAL_CHANCE + WELL_POTION_CHANCE + WELL_GOLD_CHANCE + WELL_EMPTY_CHANCE -> {
                say("金币打了个旋沉下去，水面一丝波澜都没有。")
                3
            }
            else -> { gainMod(rollMod()); 4 }
        }
        if (wellCoinsLeft <= 0) eventUsed = true
        fireEventUse()
        return result
    }

    /** 血之契约的代价预览 = 当前生命上限 ×8%（与签约实扣同公式：roundToInt、保底 1）。 */
    fun pactCutPreview(): Int = (maxHp * PACT_HP_FRAC).roundToInt().coerceAtLeast(1)

    /**
     * 血之契约签约：0=成功，-1=已使用/事件不对，-2=护栏拒绝（签后上限 < PACT_MIN_MAXHP，
     * 不置已使用，可养厚再来）。代价整局有效：maxHp 直接扣减（与升级 +8 同为直接改上限，
     * 防具 refreshArmorHp 只结算词条差值、互不干扰），当前生命随之钳制；减益数值本体
     * 随玩家段 maxHp 入存档，bloodPact 标记入尾段 parts[27]，读档不重扣。
     * 回报走 pendingDrafts 欠账（与祭坛天赋赐福同路径，对话关后自动开 draft）。
     */
    fun resolvePactSign(): Int {
        if (pendingEvent != EV_EVENT_PACT || eventUsed) return -1
        val cut = pactCutPreview()
        if (maxHp - cut < PACT_MIN_MAXHP) return -2
        maxHp -= cut
        hp = min(hp, maxHp)
        bloodPact = true
        eventUsed = true
        pendingDrafts++
        say("血之契约：石碑收下了你 $cut 点生命上限——一页天赋已经翻开。")
        spawnParticle(fx, fy, 0xFFC03A4A.toInt(), 14, 2.6f)
        fireEventUse()
        return 0
    }

    /**
     * v3.16：诅咒祭坛——接受本层诅咒：成功返回 0；-1 = 事件不对/已接受（祭坛锁定）。
     * 难度侧：接受瞬间对场上全部已生成怪做原地放大（见 scaleMonsterByCurse），此后
     * 本层新生成的怪（召唤/狂暴召唤/分裂本体经 makeMonster、分裂小只按本体比例覆写）
     * 由 makeMonster 链尾的诅咒乘区自动带上；回报侧走 addGold/gainXp/rollRarity 三漏斗
     * 的层乘区（本函数只立 floorCurse 标志）。离开不消耗、可再来（对话层处理）。
     * 接受计 1 次事件抉择（fireEventUse，与祭坛/泉水同口径）。
     */
    fun resolveCurseAccept(): Int {
        if (pendingEvent != EV_EVENT_CURSE || eventUsed) return -1
        eventUsed = true
        floorCurse = true   // 先立标志：下面的原地放大与此后 makeMonster 都读它
        for (m in monsters) scaleMonsterByCurse(m)
        spawnParticle(fx, fy, 0xFFB04DF0.toInt(), 16, 3f)
        floaters.add(FloatText(fx, fy - 0.9f, 1.4f, "💀 诅咒降临本层！", 0xFFD08CFF.toInt(), true))
        say("💀 诅咒生效：本层怪物生命 +25% · 攻击 +15%（Boss 减半），回报——金币 ×2 · 经验 ×1.3 · 掉落品质更好！")
        fireEventUse()
        return 0
    }

    /**
     * v3.16：单只已生成怪的诅咒原地放大——maxHp/atk 走 curseScaled*（与 makeMonster
     * 链尾同一函数、同一已取整中间值，故读档复现逐值一致）；当前 HP 按新旧上限比例
     * 放大（保血比例，不回满也不倒扣）；精英护盾按同一比例缩放（护盾值本体入存档、
     * 无复现约束）。floorCurse 必须已立（resolveCurseAccept 顺序保证）。
     */
    private fun scaleMonsterByCurse(m: Monster) {
        val oldMax = m.maxHp
        val newMax = curseScaledHp(oldMax, m.isBoss)
        if (oldMax > 0) {
            if (m.hp > 0) m.hp = (m.hp.toFloat() * newMax / oldMax).roundToInt().coerceIn(1, newMax)
            if (m.maxShieldHp > 0) {
                val ratio = newMax.toFloat() / oldMax
                m.maxShieldHp = (m.maxShieldHp * ratio).roundToInt().coerceAtLeast(0)
                m.shieldHp = (m.shieldHp * ratio).roundToInt().coerceIn(0, m.maxShieldHp)
            }
        }
        m.maxHp = newMax
        m.atk = curseScaledAtk(m.atk, m.isBoss)
    }

    // ================= v3.29：事件房第四批结算 =================

    /**
     * 守望者残影·聆听：看透本层（与咪噜「点亮本层」同一 floorRevealed 收口——本层量、
     * 随 NPC 段入存档）。成功返回 0；-1 = 事件不对/已使用。一次性：聆听与试炼
     * 二选一，任一选定即 eventUsed（残影消散），离开不消耗、可再来。
     */
    fun resolveRemnantListen(): Int {
        if (pendingEvent != EV_EVENT_REMNANT || eventUsed) return -1
        eventUsed = true
        floorRevealed = true
        say("残影抬起手——这一层的墙在你眼里淡了下去，路，全亮了。")
        spawnParticle(fx, fy, 0xFF7FE3FF.toInt(), 14, 2.6f)
        fireEventUse()
        return 0
    }

    /**
     * 守望者残影·试炼：先赏后战——馈赠即刻到账（随机改装件 gainMod + 金币
     * 60+10×层走 addGold，两处现行收口），同时在本房唤出两名守卫（1 精英 + 1 普通）。
     * 类型走战斗流小池：精英限近战系 {哥布林/骷髅/兽人/冲锋兽/盾卫}（与 pickEliteType
     * 的回避口径一致——不出自爆/召唤/祭司/盗贼/镜像），普通走狂暴召唤同池
     * {哥布林/骷髅/兽人}；makeMonster 默认战斗流、落位 randomFreeTileInRoom(战斗流)、
     * 无空位退回贴身环位（与狂暴召唤同款兜底），只追加不迭代、守 CME 纪律。
     * 守卫是普通怪：击杀/经验/掉落照常；事件房不在清房/锁门体系内（isCombatRoom
     * 不含 RT_EVENT），玩家可打可走、守卫留房——代价是「迎战」而非「锁死」。
     * 成功返回 0；-1 = 事件不对/已使用。
     */
    fun resolveRemnantTrial(): Int {
        if (pendingEvent != EV_EVENT_REMNANT || eventUsed) return -1
        eventUsed = true
        gainMod(rollMod())
        val g = addGold(REMNANT_GOLD_BASE + REMNANT_GOLD_PER_FLOOR * floor)
        val room = roomByCell(eventCell)
        if (room != null) {
            val elitePool = intArrayOf(M_GOBLIN, M_SKELETON, M_ORC, M_CHARGER, M_SHIELD)
            val normalPool = intArrayOf(M_GOBLIN, M_SKELETON, M_ORC)
            val spawns = listOf(
                elitePool[rnd.nextInt(elitePool.size)] to true,
                normalPool[rnd.nextInt(normalPool.size)] to false)
            for ((type, elite) in spawns) {
                val spot = randomFreeTileInRoom(room, rnd)
                val m = if (spot != null) {
                    makeMonster(type, spot % W + 0.5f, spot / W + 0.5f, elite)
                } else {
                    val a = rnd.nextFloat() * (2 * Math.PI).toFloat()
                    makeMonster(type,
                        (fx + cos(a) * 1.6f).coerceIn(0.6f, W - 0.6f),
                        (fy + sin(a) * 1.6f).coerceIn(0.6f, H - 0.6f), elite)
                }
                m.roomCell = eventCell
                monsters.add(m)
                spawnParticle(m.fx, m.fy, 0xFF7FE3FF.toInt(), 10, 2.4f)
            }
        }
        say("残影的馈赠已经收下（金币 +$g）——守卫也到了。这一课，它亲自考。")
        fireEventUse()
        return 0
    }

    /**
     * 残火熔炉·以药淬火：普通药水 ×FOUNDRY_POTION_COST → 开刃 +1（与铁匠 tryForge
     * 同一 forgeLevel 字段、同一上限 FORGE_PRICES.size）。熔炉是资源转换服务、
     * 不消费铁匠委托的 forgeFree（与洗点/进化「forgeFree 不适用」先例同口径）。
     * 返回 0=成功，-1=事件不对/已使用，-2=药水不足，-3=开刃已满级——失败均不置
     * 已使用（换个选项或攒够再来）。一次性：任一选项成功即 eventUsed（炉火熄）。
     */
    fun resolveFoundryQuench(): Int {
        if (pendingEvent != EV_EVENT_FOUNDRY || eventUsed) return -1
        if (forgeLevel >= FORGE_PRICES.size) return -3
        if (potions < FOUNDRY_POTION_COST) return -2
        potions -= FOUNDRY_POTION_COST
        forgeLevel++
        eventUsed = true
        spawnFx(FxSpecs.FX_FORGE, eventX + 0.5f, eventY + 0.5f)
        spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.6f)
        say("熔炉吞下两瓶药水，火舌一卷——你的武器开刃到了 +$forgeLevel。")
        fireEventUse()
        return 0
    }

    /** 熔炉·以剂淬火将消耗的药剂种类：库存最多者优先，同数按 大→狂暴→护盾；无药剂返回 -1。 */
    fun foundryElixirKind(): Int {
        var best = -1; var bestCount = 0
        for (k in intArrayOf(ELIX_BIG, ELIX_RAGE, ELIX_SHIELD)) {
            val c = elixirCount(k)
            if (c > bestCount) { best = k; bestCount = c }
        }
        return best
    }

    /**
     * 残火熔炉·以剂淬火：任意药剂 ×1（消耗规则见 foundryElixirKind）→ 随机改装件
     * （gainMod/rollMod 现行收口）。返回 0=成功，-1=事件不对/已使用，-2=没有药剂。
     */
    fun resolveFoundryTemper(): Int {
        if (pendingEvent != EV_EVENT_FOUNDRY || eventUsed) return -1
        val kind = foundryElixirKind()
        if (kind < 0) return -2
        when (kind) {
            ELIX_BIG -> bigPotions--
            ELIX_RAGE -> ragePotions--
            else -> shieldPotions--
        }
        eventUsed = true
        gainMod(rollMod())
        say("熔炉炼化了一瓶${ELIX_NAMES[kind]}，渣里滚出一件改装件。")
        fireEventUse()
        return 0
    }

    /** 无名书记可改约的模式口径：与开局签约同界——仅主线/无尽（每日全员同局不许
     *  中途改约；连战无事件房天然不到达；deserialize 亦按此校验契约段、越界判损坏）。 */
    fun canAmendContract(): Boolean = mode == MODE_STORY || mode == MODE_ENDLESS || mode == MODE_ABYSS

    /** 书记抽约：全池等权、exclude 为现契约（换约不抽回原约；补签传 CONTRACT_NONE
     *  即不排除）。走战斗流——书记是局内事件，绝不碰生成流。 */
    fun scribeDrawContract(exclude: Int): Int {
        val pool = CONTRACT_NAMES.indices.filter { it != exclude }
        return pool[rnd.nextInt(pool.size)]
    }

    /**
     * 无名书记·换约：付 SCRIBE_SWAP_COST 金币，把本局契约换成其余契约中随机一份。
     * 全部契约漏斗现读 contractId，改值即刻生效——但只及将来：已生成的怪物数值
     * 不追溯（血税/狂徒的生命乘区只在 makeMonster 结算）、喧嚣的精英率在生成时
     * 结算（本层已定、下层生效）；紧箍只降有效上限、不动存量（deserialize 的药水
     * 校验按基础上限，与 v3.26 注释口径一致，换约不产生坏档）。
     * 返回新契约 id（≥0）；-1=事件不对/已使用/无约可换，-2=金币不足，-3=本模式
     * 不可改约（均不置已使用）。一次性：成功即 eventUsed（书记合上账本）。
     */
    fun resolveScribeSwap(): Int {
        if (pendingEvent != EV_EVENT_SCRIBE || eventUsed) return -1
        if (!canAmendContract()) return -3
        if (contractId == CONTRACT_NONE) return -1
        if (gold < SCRIBE_SWAP_COST) return -2
        gold -= SCRIBE_SWAP_COST
        contractId = scribeDrawContract(contractId)
        eventUsed = true
        say("书记划掉旧约，另起一行——【${CONTRACT_NAMES[contractId]}】即刻生效。")
        fireEventUse()
        return contractId
    }

    /** 无名书记·撕毁：付 SCRIBE_TEAR_COST 金币解除本局契约（负面与奖励一并终止）。
     *  返回 0；负码口径同换约。 */
    fun resolveScribeTear(): Int {
        if (pendingEvent != EV_EVENT_SCRIBE || eventUsed) return -1
        if (!canAmendContract()) return -3
        if (contractId == CONTRACT_NONE) return -1
        if (gold < SCRIBE_TEAR_COST) return -2
        gold -= SCRIBE_TEAR_COST
        contractId = CONTRACT_NONE
        eventUsed = true
        say("书记把那一页撕了下来，扔进风里——这一局，你谁的约都不欠。")
        fireEventUse()
        return 0
    }

    /** 无名书记·补签：无约时免费随机签一份（代价是不可挑选，八份等权）。
     *  返回新契约 id；-1=事件不对/已使用/已有约，-3=本模式不可改约。 */
    fun resolveScribeSign(): Int {
        if (pendingEvent != EV_EVENT_SCRIBE || eventUsed) return -1
        if (!canAmendContract()) return -3
        if (contractId != CONTRACT_NONE) return -1
        contractId = scribeDrawContract(CONTRACT_NONE)
        eventUsed = true
        say("书记替你翻开一页空白，落了笔——【${CONTRACT_NAMES[contractId]}】。签都签了，认吧。")
        fireEventUse()
        return contractId
    }

    // ================= v4.14：事件房第五批结算 =================

    /**
     * 时空裂隙·踏入：随机传送到本层另一间房 + 随机改装件（gainMod 现行收口）。
     * 落点候选排除：事件房本体、挑战房（防误触发计时）、出口房（楼梯封印房不空降）、
     * 起始房（无意义回跳）与含 Boss 的房；其余房（战斗/精英/宝箱/商店/NPC）可落——
     * 落进未清战斗房即按现行锁门口径落锁（房内有怪才锁），是裂隙的代价不是软锁。
     * 落点格走 randomFreeTileInRoom（战斗流），无空位退房中心；目标房标 visited
     * （人已站在里面，小地图/自动钉口径与走进去一致）。候选为空（极小层）返回 -2
     * 不置已使用。成功返回 0；-1 = 事件不对/已使用。
     */
    fun resolveRiftEnter(): Int {
        if (pendingEvent != EV_EVENT_RIFT || eventUsed) return -1
        val cand = rooms.filter { r ->
            r.cell != eventCell && r.type != RT_CHALLENGE && r.type != RT_EXIT &&
                r.type != RT_START && monsters.none { it.roomCell == r.cell && it.isBoss }
        }
        if (cand.isEmpty()) return -2
        val dest = cand[rnd.nextInt(cand.size)]
        val spot = randomFreeTileInRoom(dest, rnd)
        fx = if (spot != null) spot % W + 0.5f else dest.centerX + 0.5f
        fy = if (spot != null) spot / W + 0.5f else dest.centerY + 0.5f
        dest.visited = true
        eventUsed = true
        spawnParticle(fx, fy, 0xFFB45EE0.toInt(), 18, 3f)
        sfx("levelup")
        gainMod(rollMod())
        say("裂隙把你吐在另一头——手里还攥着一件改装件。")
        fireEventUse()
        return 0
    }

    /** 时空裂隙·稳住心神：回复 20% 最大生命（吃苦行契约乘区，同泉水畅饮口径），
     *  返回实际回复量；-1 = 事件不对/已使用。 */
    fun resolveRiftCalm(): Int {
        if (pendingEvent != EV_EVENT_RIFT || eventUsed) return -1
        eventUsed = true
        val heal = (maxHp * RIFT_HEAL_FRAC * contractHealMul() * factorHealMul()).roundToInt().coerceAtLeast(1)   // v4.67 贫瘠
        val real = min(maxHp, hp + heal) - hp
        hp += real
        say("你稳住呼吸，裂隙的嗡鸣退了下去。恢复 $real 点生命。")
        spawnParticle(fx, fy, 0xFF5AB0E0.toInt(), 12, 2.4f)
        fireEventUse()
        return real
    }

    /** 献祭祭坛：背包第 idx 件装备的稀有度（武器/防具同表 0..4）；下标非法返回 -1。 */
    fun sacrificeRarityAt(idx: Int): Int {
        val e = backpack.getOrNull(idx) ?: return -1
        return e.weapon?.rarity ?: e.armor?.rarity ?: -1
    }

    /**
     * 献祭祭坛：献祭背包第 idx 件装备（整件移除、不可撤销——二次确认在对话层），
     * rewardKind 0 = 按稀有度换残响（bonusShards 累计、结算加发，返回残响数），
     * 1 = 天赋 draft 一次（pendingDrafts 欠账，返回 0）。已穿戴/副武器不在背包内、
     * 天然不可献。-1 = 事件不对/已使用，-2 = 下标非法（均不置已使用）。
     */
    fun resolveSacrifice(idx: Int, rewardKind: Int): Int {
        if (pendingEvent != EV_EVENT_SACRIFICE || eventUsed) return -1
        val rarity = sacrificeRarityAt(idx)
        if (rarity !in SACRIFICE_SHARDS.indices) return -2
        val entry = backpack.removeAt(idx)
        eventUsed = true
        val name = entry.weapon?.displayName() ?: entry.armor!!.displayName()
        spawnParticle(eventX + 0.5f, eventY + 0.5f, 0xFFE0563A.toInt(), 16, 2.8f)
        fireEventUse()
        return if (rewardKind == 1) {
            pendingDrafts++
            say("祭坛吞下${name}——火光里浮起一次领悟的机会。")
            0
        } else {
            val shards = SACRIFICE_SHARDS[rarity]
            bonusShards += shards
            say("祭坛吞下${name}——残响 +$shards（结算时一并带回）。")
            shards
        }
    }

    /**
     * 诅咒宝箱二选一预掷：首次开对话时掷定传说武器（minRarity=4）与史诗防具
     * （minRarity=3），本层内保留（关对话再开不重掷防刷货）；已使用/非本事件返回 false。
     */
    fun prepareCursedChest(): Boolean {
        if (pendingEvent != EV_EVENT_CURSED_CHEST || eventUsed) return false
        if (cursedWeapon == null) {
            cursedWeapon = rollWeapon(minRarity = RARITY_NAMES.size - 1)
            cursedArmor = rollArmor(minRarity = RARITY_NAMES.size - 2)
        }
        return true
    }

    /**
     * 诅咒宝箱·开箱：取走二选一（takeWeapon=true 取传说武器、false 取史诗防具；
     * 入背包、满包落脚下走 dropGroundItem 收口），同时在本房唤出两名精英守卫
     * （近战小池同残影试炼口径、词缀走 makeMonster 现行掷点）并把事件房 cleared
     * 置假——RT_EVENT 已进 isCombatRoom，update 的 lockCell 判定自动落锁，
     * 清完守卫 checkRoomCleared 开门（无额外掉箱，宝箱本身即奖励）。
     * 不开箱直接离开不消耗事件、宝箱保留可回头开（eventUsed 只在开箱时置位）。
     * 成功返回 0；-1 = 事件不对/已使用/未预掷。
     */
    fun resolveCursedChest(takeWeapon: Boolean): Int {
        if (pendingEvent != EV_EVENT_CURSED_CHEST || eventUsed) return -1
        if (!prepareCursedChest()) return -1
        eventUsed = true
        if (takeWeapon) {
            val w = cursedWeapon!!
            if (backpackFree() > 0) backpack.add(BackpackEntry.ofWeapon(w))
            else dropGroundItem(Item(I_WEAPON, fx.toInt(), fy.toInt(), 0, 0, w))
            say("诅咒宝箱开了——${w.displayName()}入手，箱底的咒文亮了起来！")
        } else {
            val a = cursedArmor!!
            if (backpackFree() > 0) backpack.add(BackpackEntry.ofArmor(a))
            else dropGroundItem(armorItem(fx.toInt(), fy.toInt(), a))
            say("诅咒宝箱开了——${a.displayName()}入手，箱底的咒文亮了起来！")
        }
        cursedWeapon = null; cursedArmor = null
        val room = roomByCell(eventCell)
        if (room != null) {
            room.cleared = false   // 落锁前提：未清 + 房内有怪（守卫随即刷出）
            val pool = intArrayOf(M_GOBLIN, M_SKELETON, M_ORC, M_CHARGER, M_SHIELD)
            repeat(2) {
                val type = pool[rnd.nextInt(pool.size)]
                val spot = randomFreeTileInRoom(room, rnd)
                val m = if (spot != null) {
                    makeMonster(type, spot % W + 0.5f, spot / W + 0.5f, elite = true)
                } else {
                    val ang = rnd.nextFloat() * (2 * Math.PI).toFloat()
                    makeMonster(type,
                        (fx + cos(ang) * 1.8f).coerceIn(0.6f, W - 0.6f),
                        (fy + sin(ang) * 1.8f).coerceIn(0.6f, H - 0.6f), elite = true)
                }
                m.roomCell = eventCell
                monsters.add(m)
                spawnParticle(m.fx, m.fy, 0xFFB45EE0.toInt(), 12, 2.6f)
            }
            sfx("boss")
            say("两名精英守卫从咒文里站了起来——门，锁上了。")
        }
        fireEventUse()
        return 0
    }

    // ================= v3.18：精英房抉择 =================

    /** 血战生命放大（单一出处：运行时原地放大与读档重演共用，保证两路逐值一致）。 */
    private fun bloodScaledHp(v: Int): Int = (v * ELITE_BLOOD_HP_MUL).roundToInt().coerceAtLeast(1)

    /** 血战攻击放大（精英已有 ≥2 词缀时的替代加码；运行时与读档重演共用同一函数）。 */
    private fun bloodScaledAtk(v: Int): Int = (v * ELITE_BLOOD_ATK_MUL).roundToInt().coerceAtLeast(1)

    /**
     * 单只已生成怪的血战原地放大——与 scaleMonsterByCurse 同法：上限走 bloodScaledHp、
     * 当前 HP 按新旧上限比例放大（保血比例，不回满也不倒扣），精英护盾同比例缩放。
     * 注意：本函数只动 maxHp/hp/护盾——攻击放大与补词缀不在此（见 applyBloodWar），
     * 因为读档重演时 hp/护盾/词缀都由怪段本体恢复、只需重演 maxHp 与攻击两项。
     */
    private fun scaleMonsterByBlood(m: Monster) {
        val oldMax = m.maxHp
        val newMax = bloodScaledHp(oldMax)
        if (oldMax > 0) {
            if (m.hp > 0) m.hp = (m.hp.toFloat() * newMax / oldMax).roundToInt().coerceIn(1, newMax)
            if (m.maxShieldHp > 0) {
                val ratio = newMax.toFloat() / oldMax
                m.maxShieldHp = (m.maxShieldHp * ratio).roundToInt().coerceAtLeast(0)
                m.shieldHp = (m.shieldHp * ratio).roundToInt().coerceIn(0, m.maxShieldHp)
            }
        }
        m.maxHp = newMax
    }

    /**
     * 血战落定：对房内全部怪做生命放大；房内精英再补一条词缀——
     * 现有词缀 <2 条时从未持有的词缀里随机补 1 条（补到 2 条为止；补出护盾/疾影时
     * 按 makeMonster 同口径把护盾量/首闪延迟一并立好）；已有 ≥2 条时不再叠词缀，
     * 改走攻击 ×ELITE_BLOOD_ATK_MUL，并把房 cell 记进 eliteBloodAtkCells——
     * 词缀本体走怪段存档天然保留，唯 maxHp/攻击靠 makeMonster 复现会丢：
     * maxHp 由 deserialize 在怪物解析时按记录以 bloodScaledHp 重演（hp 本体入档、
     * 已是放大后的值，不再二次缩放），攻击仅对册内房的精英以 bloodScaledAtk 重演。
     * 两路共用同一组函数、吃同一个 makeMonster 已取整终值，故往返不漂移、不二次放大。
     */
    private fun applyBloodWar(cell: Int) {
        for (m in monsters) {
            if (m.roomCell != cell || m.isEcho) continue
            scaleMonsterByBlood(m)
            if (!m.elite) continue
            if (Integer.bitCount(m.affixes) < 2) {
                // v4.54：简单档血战补词缀也不出新词缀（与生成入池同口径）
                val pool = AFX_NAMES.indices.filter { m.affixes and (1 shl it) == 0 &&
                    (difficulty != DIFF_EASY || it < AFX_DRAIN) }
                if (pool.isNotEmpty()) {
                    val add = pool[rnd.nextInt(pool.size)]
                    m.affixes = m.affixes or (1 shl add)
                    if (add == AFX_SHIELD) {
                        m.maxShieldHp = (m.maxHp * 0.35f).toInt()
                        m.shieldHp = m.maxShieldHp
                    }
                    if (add == AFX_BLINK) m.blinkCd = BLINK_FIRST_DELAY
                    if (add == AFX_TELEPORT) m.teleportCd = TELEPORT_FIRST_DELAY   // v4.14：同 makeMonster 口径
                }
            } else {
                m.atk = bloodScaledAtk(m.atk)
                eliteBloodAtkCells.add(cell)
            }
        }
    }

    /** 祈福可付（对话框置灰判定与 resolveEliteChoice 守卫共用同一口径）。 */
    fun eliteBlessAffordable(): Boolean = gold >= ELITE_BLESS_COST

    /**
     * 精英房抉择结算：0=成功（对话框关闭）；1=祈福金币不足（不落定、对话框保留）；
     * -1=事件不对/选项越界。对话框的返回键/点外部取消由 MainActivity 按「直接挑战」
     * 调用本函数落定——每房只报价一次，关掉即视为不接受加码（与混沌门口径一致）。
     */
    fun resolveEliteChoice(choice: Int): Int {
        if (pendingEvent != EV_ELITE_CHOICE) return -1
        if (choice !in ELITE_CHOICE_DIRECT..ELITE_CHOICE_BLESS) return -1
        val cell = eliteChoiceCell
        if (cell !in 0..8) return -1
        if (choice == ELITE_CHOICE_BLESS) {
            if (!eliteBlessAffordable()) return 1
            gold -= ELITE_BLESS_COST
        }
        eliteChoices[cell] = choice
        when (choice) {
            ELITE_CHOICE_BLOOD -> {
                applyBloodWar(cell)
                say("🩸 血战！本房怪物生命 +25%、精英更凶——回报：精英必掉改装件与防具，本房经验 ×1.5！")
                floaters.add(FloatText(fx, fy - 0.9f, 1.4f, "🩸 血战！", 0xFFFF6B6B.toInt(), true))
            }
            ELITE_CHOICE_BLESS ->
                say("🙏 祈福生效：身处本房间且未清空时，你的伤害 +12%。")
            else -> say("你决定直接挑战这间精英房。")
        }
        eliteChoiceCell = -1
        pendingEvent = EV_NONE
        paused = false
        return 0
    }

    /**
     * 祈福增益现算判定（weaponHitDamage 乘区用）：抉择记录说本房选了祈福、
     * 玩家此刻身处该房、且该房尚未清空——三者齐备才生效；不另存增益状态，
     * 读档后凭记录 + 房间 cleared 本体自动复现，出房/清房即失效。
     */
    fun eliteBlessActive(): Boolean {
        val cell = playerCell()
        if (eliteChoices[cell] != ELITE_CHOICE_BLESS) return false
        val room = roomByCell(cell) ?: return false
        return !room.cleared
    }

    /** 下一级开刃价格；已满级返回 -1。 */
    fun forgePrice(): Int = if (forgeLevel in FORGE_PRICES.indices) FORGE_PRICES[forgeLevel] else -1

    /** 铁匠开刃：0=成功 1=金币不够 2=已满级。锻造是付费服务，不占「每层一次」。 */
    fun tryForge(): Int {
        val price = forgePrice()
        if (price < 0) return 2
        // v1.13：崔三娘委托奖励——下一次锻造免费（不扣金币，消费标记）
        if (forgeFree) {
            forgeFree = false
            forgeLevel++
            sfx("levelup")
            spawnFx(FxSpecs.FX_FORGE, if (npcX >= 0) npcX + 0.5f else fx, if (npcY >= 0) npcY + 0.5f else fy)
            spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.6f)
            return 0
        }
        if (gold < price) return 1
        gold -= price
        forgeLevel++
        sfx("levelup")
        spawnFx(FxSpecs.FX_FORGE, if (npcX >= 0) npcX + 0.5f else fx, if (npcY >= 0) npcY + 0.5f else fy)
        spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.6f)
        return 0
    }

    /** v2.8：某件防具的下一级强化价（已满级返回 -1）。与武器开刃分开计价：按件查表 + 品质加价。 */
    fun armorForgePrice(p: ArmorPiece): Int =
        if (p.forgeLv in ARMOR_FORGE_PRICES.indices) ARMOR_FORGE_PRICES[p.forgeLv] + p.rarity * 20 else -1

    /**
     * v2.8：铁匠强化防具（强化跟件走，写在 ArmorPiece.forgeLv，换装不转移）：
     * 0=成功 1=金币不够 2=已满级 3=空槽。委托「下次锻造免费」与武器开刃共用同一份 forgeFree——
     * 玩家在铁匠面板里先执行哪种就消费在哪种上，执行成功的那一刻才清标记（满级/空槽不消费）。
     */
    fun tryForgeArmor(slot: Int): Int {
        val p = armorPieces.getOrNull(slot) ?: return 3
        val price = armorForgePrice(p)
        if (price < 0) return 2
        if (forgeFree) {
            forgeFree = false
            p.forgeLv++
            sfx("levelup")
            spawnFx(FxSpecs.FX_FORGE, if (npcX >= 0) npcX + 0.5f else fx, if (npcY >= 0) npcY + 0.5f else fy)
            spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.6f)
            return 0
        }
        if (gold < price) return 1
        gold -= price
        p.forgeLv++
        sfx("levelup")
        spawnFx(FxSpecs.FX_FORGE, if (npcX >= 0) npcX + 0.5f else fx, if (npcY >= 0) npcY + 0.5f else fy)
        spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.6f)
        return 0
    }

    // ================= v4.61 武器耐久 / 修理 / 每件强化 / 材料 =================

    /** 攻击磨损收口：按攻击动作计（多目标/分裂一发只耗一次）。
     *  rate：普通动作 1.0；激光每跳 0.5（每 2 跳 -1，定值不掷点）；高速武器
     *  （间隔<0.34s）0.5；简单档再减半。累积器折算、确定性无随机。跨钝化档
     *  飘字+日志各警告一次（修理/强化回满后重置警告档）。 */
    fun wearWeapon(w: Weapon = weapon, rate: Float = 1f) {
        if (w.durability <= 0) return
        var r = rate
        if (difficulty == 0) r *= 0.5f   // 简单档磨损减半（新手友好，规则在帮助中明示）
        w.wearAcc += r
        while (w.wearAcc >= 1f && w.durability > 0) {
            w.wearAcc -= 1f
            w.durability--
        }
        val tier = w.bluntTier()
        if (tier > w.durWarnTier) {
            w.durWarnTier = tier
            val msg = when (tier) {
                1 -> "⚠ ${w.displayName()} 轻钝了（耐久 ${w.durability}/${w.durabilityMax()}，伤害 ×0.90）"
                2 -> "⚠ ${w.displayName()} 重钝了（耐久 ${w.durability}/${w.durabilityMax()}，伤害 ×0.80）"
                else -> "⚠ ${w.displayName()} 破损了！（伤害 ×0.65，找铁匠修理或用磨刀石）"
            }
            say(msg)
            floaters.add(FloatText(fx, fy - 1.2f, 1.2f,
                when (tier) { 1 -> "⚠ 武器轻钝"; 2 -> "⚠ 武器重钝"; else -> "⚠ 武器破损！" },
                0xFFFF9E5E.toInt(), true))
            sfx("click")
        }
    }

    /** 修理价：ceil(缺失比例×(30+品质×25))，缺失>0 时最低 5 金；满耐久 0。只收金币防软锁。 */
    fun repairPrice(w: Weapon): Int {
        val missing = w.durabilityMax() - w.durability
        if (missing <= 0) return 0
        val full = 30 + w.rarity * 25
        return max(5, kotlin.math.ceil(missing.toFloat() / w.durabilityMax() * full).toInt())
    }

    /** 铁匠修理：0=成功 1=金币不够 2=已满耐久 3=无副武器。forgeFree 不适用修理
     *  （委托免费只认开刃/防具强化，防耐久经济被架空，评审团定案）。 */
    fun tryRepairWeapon(sub: Boolean = false): Int {
        val w = if (sub) subWeapon ?: return 3 else weapon
        val price = repairPrice(w)
        if (price <= 0) return 2
        if (gold < price) return 1
        gold -= price
        w.durability = w.durabilityMax(); w.wearAcc = 0f; w.durWarnTier = 0
        sfx("levelup")
        spawnFx(FxSpecs.FX_FORGE, if (npcX >= 0) npcX + 0.5f else fx, if (npcY >= 0) npcY + 0.5f else fy)
        say("崔三娘把${w.displayName()}修得锃亮（耐久回满，-$price 金币）。")
        return 0
    }

    /** 下一级强化成本 (金币, 铁矿石)；已满级返回 null。金币=基价+品质×10。 */
    fun enhanceCost(w: Weapon): Pair<Int, Int>? =
        if (w.enhanceLv >= ENHANCE_MAX) null
        else (ENHANCE_GOLD[w.enhanceLv] + w.rarity * 10) to ENHANCE_ORE[w.enhanceLv]

    /** 铁匠强化每件武器：0=成功 1=金币不够 2=矿石不够 3=已满级 4=无副武器。
     *  100% 成功、不失败不掉级（明确不坑）；强化附带回复 50% 上限耐久（不回满，
     *  防强化比修理便宜架空修理经济，v4.61 复评修复轮）。forgeFree 不适用。 */
    fun tryEnhanceWeapon(sub: Boolean = false): Int {
        val w = if (sub) subWeapon ?: return 4 else weapon
        val cost = enhanceCost(w) ?: return 3
        if (gold < cost.first) return 1
        if (ironOre < cost.second) return 2
        gold -= cost.first; ironOre -= cost.second
        w.enhanceLv++
        w.durability = min(w.durabilityMax(), w.durability + w.durabilityMax() / 2)
        w.wearAcc = 0f; w.durWarnTier = w.bluntTier()
        sfx("levelup")
        spawnFx(FxSpecs.FX_FORGE, if (npcX >= 0) npcX + 0.5f else fx, if (npcY >= 0) npcY + 0.5f else fy)
        spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.6f)
        say("${w.displayName()} 锻造强化成功！伤害 +4%（现 +${w.enhanceLv * 4}%），耐久回复至 ${w.durability}/${w.durabilityMax()}。")
        return 0
    }

    /** 铁匠买磨刀石：0=成功 1=金币不够。 */
    fun buyWhetstone(): Int {
        if (whetstones >= WHETSTONE_CAP) { say("磨刀石已满（$WHETSTONE_CAP），不扣钱。"); return 2 }
        if (gold < WHETSTONE_PRICE) return 1
        gold -= WHETSTONE_PRICE; whetstones++
        sfx("coin")
        say("买下磨刀石（现有 $whetstones 块，背包里使用回复耐久 $WHETSTONE_RESTORE）。")
        return 0
    }

    /** 使用磨刀石磨当前武器：0=成功 1=没有磨刀石 2=已满耐久。 */
    fun useWhetstone(): Int {
        if (whetstones <= 0) return 1
        if (weapon.durability >= weapon.durabilityMax()) return 2
        whetstones--
        weapon.durability = min(weapon.durabilityMax(), weapon.durability + WHETSTONE_RESTORE)
        weapon.durWarnTier = weapon.bluntTier()
        sfx("levelup")
        say("磨刀石沙沙作响，${weapon.displayName()} 耐久回复到 ${weapon.durability}/${weapon.durabilityMax()}。")
        return 0
    }

    /** 获得铁矿石收口（精英/Boss/补给箱/分解共用；v4.62 合成同池）。 */
    fun gainOre(n: Int, source: String) {
        if (n <= 0) return
        if (ironOre >= ORE_CAP) { say("$source：铁矿石已满（$ORE_CAP），不再入账。"); return }
        val gained = min(n, ORE_CAP - ironOre)
        ironOre += gained
        say("$source：获得铁矿石 ×$gained（现有 $ironOre，铁匠强化/合成材料）。")
        floaters.add(FloatText(fx, fy - 1.0f, 0.9f, "⛏ 铁矿石 +$gained", 0xFFC9B18C.toInt(), true))
    }

    /** 背包单件分解为铁矿石：武器/防具按品质 1..5 颗（定值不掷点）；武器改装件
     *  先卸回背包不丢失。返回矿石数，格子无效返回 0。仅背包件（已装备不分解）。 */
    fun backpackDecomposeOre(idx: Int): Int {
        val e = backpack.getOrNull(idx) ?: return 0
        val rarity = e.weapon?.rarity ?: e.armor?.rarity ?: return 0
        if (ironOre >= ORE_CAP) { say("铁矿石已满（$ORE_CAP），分解取消、装备保留。"); return -1 }   // v4.64 满仓不丢装备
        if (e.weapon != null) stripModsToBag(e.weapon!!)
        backpack.removeAt(idx)
        val n = rarity + 1
        gainOre(n, "分解${e.displayName()}")
        return n
    }

    // ================= v4.62 合成系统 =================

    /** 获得药草收口（掉落/补给箱共用；上限 MATERIAL_CAP 钳取）。 */
    fun gainHerb(n: Int, source: String) {
        if (n <= 0) return
        if (herbs >= MATERIAL_CAP) { say("$source：药草已满（$MATERIAL_CAP），不再入账。"); return }
        val gained = min(n, MATERIAL_CAP - herbs)
        herbs += gained
        onQuestHerb(gained)   // v4.63：白芷采药委托计数（实际入账量）
        say("$source：获得药草 ×$gained（现有 $herbs，背包「⚗ 合成」制药）。")
        floaters.add(FloatText(fx, fy - 1.3f, 0.9f, "🌿 药草 +$gained", 0xFF8FE382.toInt(), true))
    }

    /** 获得皮革收口（防具/护盾药剂材料）。 */
    fun gainLeather(n: Int, source: String) {
        if (n <= 0) return
        if (leather >= MATERIAL_CAP) { say("$source：皮革已满（$MATERIAL_CAP），不再入账。"); return }
        val gained = min(n, MATERIAL_CAP - leather)
        leather += gained
        say("$source：获得皮革 ×$gained（现有 $leather，背包「⚗ 合成」制防具）。")
        floaters.add(FloatText(fx, fy - 1.6f, 0.9f, "🧶 皮革 +$gained", 0xFFD8A86B.toInt(), true))
    }

    /** 获得精华收口（高级合成门槛材料，精英/Boss 才掉）。 */
    fun gainEssence(n: Int, source: String) {
        if (n <= 0) return
        if (essence >= MATERIAL_CAP) { say("$source：精华已满（$MATERIAL_CAP），不再入账。"); return }
        val gained = min(n, MATERIAL_CAP - essence)
        essence += gained
        say("$source：获得精华 ×$gained（现有 $essence，高级合成材料）。")
        floaters.add(FloatText(fx, fy - 1.9f, 0.9f, "✨ 精华 +$gained", 0xFFC07BFF.toInt(), true))
    }

    /** 药品合成配方文本（面板与日志共用口径）。kind: 0 药水/1 大药水/2 狂暴/3 护盾。 */
    fun craftPotionCostText(kind: Int): String = when (kind) {
        0 -> "药草×${CRAFT_POTION_HERB[0]}"
        1 -> "药草×${CRAFT_POTION_HERB[1]} + 药水×1"
        2 -> "药草×${CRAFT_POTION_HERB[2]} + 精华×1"
        else -> "药草×${CRAFT_POTION_HERB[3]} + 皮革×1"
    }

    /** 药品合成材料是否齐（不查库存上限）。 */
    fun craftPotionAffordable(kind: Int): Boolean {
        if (kind !in 0..3 || herbs < CRAFT_POTION_HERB[kind]) return false
        return when (kind) { 1 -> potions >= 1; 2 -> essence >= 1; 3 -> leather >= 1; else -> true }
    }

    /** 合成药品：0=成功 1=材料不够 2=库存已满（拒绝不扣料）3=种类非法。100% 成功无失败率。
     *  产物是普通药水/药剂（炼金术士药效与库存上限被动自然生效，不另给合成折扣）。 */
    fun craftPotion(kind: Int): Int {
        if (kind !in 0..3) return 3
        val full = when (kind) {
            0 -> potions >= potionCap()
            else -> elixirCount(kind - 1) >= elixirCap(kind - 1)
        }
        if (full) return 2
        if (!craftPotionAffordable(kind)) return 1
        herbs -= CRAFT_POTION_HERB[kind]
        when (kind) {
            0 -> potions++
            1 -> { potions--; bigPotions++ }
            2 -> { essence--; ragePotions++ }
            else -> { leather--; shieldPotions++ }
        }
        val name = if (kind == 0) "药水" else ELIX_NAMES[kind - 1]
        sfx("potion")
        spawnParticle(fx, fy, 0xFF8FE382.toInt(), 8, 1.8f)
        say("⚗ 合成$name 成功！（耗 ${craftPotionCostText(kind)}）")
        return 0
    }

    /** 武器/防具合成材料是否齐。armor=false 武器配方，true 防具配方。 */
    fun craftGearAffordable(rarity: Int, armor: Boolean): Boolean {
        if (rarity !in 1..4) return false
        return if (armor) ironOre >= CRAFT_ARMOR_ORE[rarity] &&
            leather >= CRAFT_ARMOR_LEATHER[rarity] && essence >= CRAFT_ARMOR_ESSENCE[rarity]
        else ironOre >= CRAFT_WEAPON_ORE[rarity] &&
            leather >= CRAFT_WEAPON_LEATHER[rarity] && essence >= CRAFT_WEAPON_ESSENCE[rarity]
    }

    /** 武器/防具合成配方文本。 */
    fun craftGearCostText(rarity: Int, armor: Boolean): String {
        if (rarity !in 1..4) return ""
        val ore = if (armor) CRAFT_ARMOR_ORE[rarity] else CRAFT_WEAPON_ORE[rarity]
        val lea = if (armor) CRAFT_ARMOR_LEATHER[rarity] else CRAFT_WEAPON_LEATHER[rarity]
        val ess = if (armor) CRAFT_ARMOR_ESSENCE[rarity] else CRAFT_WEAPON_ESSENCE[rarity]
        val parts = ArrayList<String>()
        if (ore > 0) parts.add("铁矿石×$ore")
        if (lea > 0) parts.add("皮革×$lea")
        if (ess > 0) parts.add("精华×$ess")
        val req = craftFloorReq(rarity)
        if (req > 0) parts.add("等效层≥$req")
        return parts.joinToString(" + ")
    }

    /** 合成武器：品质定档（1..4）、类型可选（type=-1 随机，战斗流掷）。
     *  0=成功 1=材料不够 2=背包已满 3=层锁未达 4=参数非法（拒绝一律不扣料）。
     *  产物 power/属性条/词条与 rollWeapon 同公式同分布（等效层锚定合成时所在层），
     *  满耐久进背包；史诗/传说层锁与 v4.60 入池同口径，不绕高级武器门槛。 */
    fun craftWeapon(rarity: Int, type: Int = -1): Int {
        // v4.80：合成只能合本角色专属武器（指定他角色类型返回 4 不扣料；随机在池内）
        if (rarity !in 1..4 || type !in -1 until WP_NAMES.size) return 4
        if (type >= 0 && !weaponAllowedFor(character, type)) return 4
        if (effFloor() < craftFloorReq(rarity)) return 3
        if (backpackFree() <= 0) return 2
        if (!craftGearAffordable(rarity, false)) return 1
        ironOre -= CRAFT_WEAPON_ORE[rarity]
        leather -= CRAFT_WEAPON_LEATHER[rarity]
        essence -= CRAFT_WEAPON_ESSENCE[rarity]
        val t = if (type >= 0) type else CHAR_WEAPONS[character][rnd.nextInt(WP_NAMES.size) % 2]
        val powerBase = 5 + effFloor() * 2 + rnd.nextInt(0, 4)
        val power = (powerBase * RARITY_MUL[rarity]).roundToInt() + rarity * 2
        var crit = 0; var rateMul = 1f; var energyMul = 1f
        val affixCount = when (rarity) { 2 -> 1; 3, 4 -> 2; else -> 0 }
        val pool = arrayListOf(0, 1, 2)
        repeat(affixCount) {
            if (pool.isEmpty()) return@repeat
            when (pool.removeAt(rnd.nextInt(pool.size))) {
                0 -> crit = 12 + rnd.nextInt(7)
                1 -> rateMul = 1.15f
                2 -> energyMul = 0.8f
            }
        }
        val w = Weapon(t, rarity, power, crit, rateMul, energyMul, rarity == 4)
        w.affix = when {
            rarity == 1 -> if (rnd.nextFloat() < WAFF_FINE_CHANCE) rnd.nextInt(WAFF_NAMES.size) else -1
            else -> rnd.nextInt(WAFF_NAMES.size)
        }
        backpackAddWeapon(w)
        sfx("levelup")
        spawnFx(FxSpecs.FX_FORGE, fx, fy)
        spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.6f)
        say("⚗ 合成武器【${w.displayName()}】成功，已放入背包！（耗 ${craftGearCostText(rarity, false)}）")
        return 0
    }

    /** 合成防具：槽位四选一、品质定档（1..4）。返回码同 craftWeapon。
     *  防御/词条/套装与 rollArmor 同规则（套装随机不自选），生成层=等效层，进背包。 */
    fun craftArmor(slot: Int, rarity: Int): Int {
        if (slot !in SLOT_NAMES.indices || rarity !in 1..4) return 4
        if (effFloor() < craftFloorReq(rarity)) return 3
        if (backpackFree() <= 0) return 2
        if (!craftGearAffordable(rarity, true)) return 1
        ironOre -= CRAFT_ARMOR_ORE[rarity]
        leather -= CRAFT_ARMOR_LEATHER[rarity]
        essence -= CRAFT_ARMOR_ESSENCE[rarity]
        val piece = ArmorPiece(slot, rarity, armorPieceDef(slot, rarity, effFloor()), effFloor())
        rollArmorAffixes(piece, rnd)
        piece.setId = when {
            rarity >= 2 -> rnd.nextInt(SET_NAMES.size)
            rarity == 1 -> if (rnd.nextFloat() < SET_CHANCE_GOOD) rnd.nextInt(SET_NAMES.size) else -1
            else -> -1
        }
        backpackAddArmor(piece)
        sfx("levelup")
        spawnFx(FxSpecs.FX_FORGE, fx, fy)
        spawnParticle(fx, fy, 0xFFF5C542.toInt(), 12, 2.6f)
        say("⚗ 合成防具【${piece.displayName()}】成功，已放入背包！（耗 ${craftGearCostText(rarity, true)}）")
        return 0
    }

    // ================= v1.13 支线任务 =================

    /** 接取委托：同时最多 1 条，进行中返回 false。接取台词在 MainActivity 对话里。 */
    fun acceptQuest(id: Int): Boolean {
        if (questId != QUEST_NONE || id !in 1..7) return false   // v4.63：委托表扩到 7 条
        questId = id
        questProgress = 0
        return true
    }

    /** HUD 用的一行委托进度文案（无委托时为空串）。 */
    fun questHudText(): String = when (questId) {
        QUEST_VETERAN -> "📜 委托：击杀 $questProgress/${QUEST_GOALS[QUEST_VETERAN]}"
        QUEST_SMITH -> "📜 委托：清一间精英房"
        QUEST_IMP -> "📜 委托：开宝箱 $questProgress/${QUEST_GOALS[QUEST_IMP]}"
        QUEST_WATCHER_HUNT -> "📜 委托：击杀精英 $questProgress/${QUEST_GOALS[QUEST_WATCHER_HUNT]}"
        QUEST_WATCHER_TIDE -> "📜 委托：事件抉择 $questProgress/${QUEST_GOALS[QUEST_WATCHER_TIDE]}"
        QUEST_HERBALIST -> "📜 委托：采药草 $questProgress/${QUEST_GOALS[QUEST_HERBALIST]}"
        QUEST_STORYTELLER -> "📜 委托：清房 $questProgress/${QUEST_GOALS[QUEST_STORYTELLER]}"
        else -> ""
    }

    /** 击杀挂钩（killMonster 调用）：罗安委托计数。 */
    fun onQuestKill() {
        if (questId != QUEST_VETERAN) return
        questProgress++
        if (questProgress >= QUEST_GOALS[QUEST_VETERAN]) completeQuest()
    }

    /** 精英房清空挂钩（checkRoomCleared 调用）：崔三娘委托达成。 */
    fun onQuestEliteClear() {
        if (questId != QUEST_SMITH) return
        questProgress = QUEST_GOALS[QUEST_SMITH]
        completeQuest()
    }

    /** 开箱挂钩（openChest 调用）：咪噜委托计数（任意箱种）。 */
    fun onQuestChest() {
        if (questId != QUEST_IMP) return
        questProgress++
        if (questProgress >= QUEST_GOALS[QUEST_IMP]) completeQuest()
    }

    /** v3.27：精英击杀挂钩（killMonster 调用，Boss 不计——与 eliteKills 高光同口径）：
     *  岑望·猎手委托计数（整局累计，下楼不清零）。 */
    fun onQuestEliteKill() {
        if (questId != QUEST_WATCHER_HUNT) return
        questProgress++
        if (questProgress >= QUEST_GOALS[QUEST_WATCHER_HUNT]) completeQuest()
    }

    /** v3.27：事件抉择挂钩（fireEventUse 调用，与成就「命运之轮」同点）：
     *  岑望·听潮委托计数（整局累计，下楼不清零）。 */
    fun onQuestEvent() {
        if (questId != QUEST_WATCHER_TIDE) return
        questProgress++
        if (questProgress >= QUEST_GOALS[QUEST_WATCHER_TIDE]) completeQuest()
    }

    /** v4.63：药草入账挂钩（gainHerb 调用，实际入账量）：白芷采药委托计数（整局累计）。 */
    fun onQuestHerb(gained: Int) {
        if (questId != QUEST_HERBALIST || gained <= 0) return
        questProgress += gained
        if (questProgress >= QUEST_GOALS[QUEST_HERBALIST]) completeQuest()
    }

    /** v4.63：清房挂钩（checkRoomCleared 调用，挑战房不计）：陆九章续章委托计数（整局累计）。 */
    fun onQuestRoomClear() {
        if (questId != QUEST_STORYTELLER) return
        questProgress++
        if (questProgress >= QUEST_GOALS[QUEST_STORYTELLER]) completeQuest()
    }

    /**
     * 达成即自动结算发奖（不跑图交付）：浮条播报 + 奖励即时到账，
     * 同时置 questDeliveryFor，回对应 NPC 处对话时播一句交付台词。
     * 只动药水/金币/标记与 say/sfx，可在投射物迭代中（killMonster 路径）安全调用。
     */
    private fun completeQuest() {
        val id = questId
        if (id == QUEST_NONE) return
        questId = QUEST_NONE
        questProgress = 0
        questDeliveryFor = id
        sfx("levelup")
        when (id) {
            QUEST_VETERAN -> {
                val room = (potionCap() - potions).coerceAtLeast(0)   // v4.64 动态上限
                val given = min(2, max(0, room))
                potions += given
                val overflowGold = (2 - given) * 15
                if (overflowGold > 0) addGold(overflowGold)
                say(if (given > 0) "委托完成！罗安的药水已放进你的包（药水 +$given）"
                    else "委托完成！药水已满，罗安折了 $overflowGold 金币给你")
            }
            QUEST_SMITH -> {
                forgeFree = true
                say("委托完成！崔三娘许你：下一次开刃免费")
            }
            QUEST_IMP -> {
                if (impBlessing != BLESS_NONE) {
                    impBlessingRun = impBlessing
                    say("委托完成！咪噜把祝福【${BLESS_NAMES[impBlessing]}】延长至整局")
                } else {
                    val g = addGold(60)
                    say("委托完成！咪噜塞给你 $g 金币")
                }
            }
            QUEST_WATCHER_HUNT -> {
                // v3.27：奖励走现行改装件收口（rollMod 战斗流等权 + gainMod 入包播报）
                gainMod(rollMod())
                say("委托完成！岑望从回声里替你捞出一件改装件")
            }
            QUEST_WATCHER_TIDE -> {
                val g = addGold(120)
                say("委托完成！岑望付了你 $g 金币——「回声的价钱，一分不少。」")
            }
            QUEST_HERBALIST -> {
                // v4.63：大药水满则折 40 金；药草返还 1 株直接入账（不走 gainHerb 防委托递归计数）
                val got = gainElixir(ELIX_BIG)
                herbs = min(MATERIAL_CAP, herbs + 1)
                if (got) say("委托完成！白芷塞给你一瓶大药水，又退回 1 株药草——「采得不错，留株苗。」")
                else { val g = addGold(40); say("委托完成！大药水已满，白芷折了 $g 金币给你，又退回 1 株药草。") }
            }
            QUEST_STORYTELLER -> {
                val g = addGold(80)
                say("委托完成！陆九章付了你 $g 金币——「这一章，够我讲三年。」")
            }
        }
    }

    // ================= v4.63 新 NPC 服务 =================

    /**
     * 白芷定向药剂：kind = ELIX_RAGE/ELIX_SHIELD，每层各限购 1 瓶（库存掩码）。
     * 返回 0=成功 1=金币不够 2=本层已售 3=库存已满 4=种类非法。失败不扣钱不占库存。
     */
    fun buyHerbalistElixir(kind: Int): Int {
        if (kind != ELIX_RAGE && kind != ELIX_SHIELD) return 4
        val bit = if (kind == ELIX_RAGE) 1 else 2
        if (herbalistStockMask and bit != 0) return 2
        if (elixirCount(kind) >= elixirCap(kind)) return 3
        if (gold < HERBALIST_ELIXIR_PRICE) return 1
        gold -= HERBALIST_ELIXIR_PRICE
        herbalistStockMask = herbalistStockMask or bit
        gainElixir(kind)
        sfx("coin")
        say("从白芷处买下${ELIX_NAMES[kind]}（现有 ${elixirCount(kind)} 瓶）。")
        return 0
    }

    /**
     * 白芷材料回收：kind 0=药草 1=皮革 2=精华；药草/皮革每次至多卖 5、精华每次卖 1。
     * 返回实际卖出数量（0=无货/种类非法），金币走 addGold 漏斗。
     */
    fun sellMaterial(kind: Int): Int {
        val (owned, price, batch) = when (kind) {
            0 -> Triple(herbs, SELL_HERB_PRICE, 5)
            1 -> Triple(leather, SELL_LEATHER_PRICE, 5)
            2 -> Triple(essence, SELL_ESSENCE_PRICE, 1)
            else -> return 0
        }
        val n = min(owned, batch)
        if (n <= 0) return 0
        when (kind) { 0 -> herbs -= n; 1 -> leather -= n; else -> essence -= n }
        val name = arrayOf("药草", "皮革", "精华")[kind]
        val g = addGold(n * price)
        sfx("coin")
        say("卖给白芷$name ×$n，得 $g 金币。")
        return n
    }

    /**
     * 陆九章听书（每层一次，与罗安/岑望共用 npcServiceUsed 本层标记）：
     * 经验基数 15 + 2×min(层,20) 走 gainXp 漏斗（吃难度/底蕴等乘区）。
     * 返回基数经验，-1 = 本层已听过。
     */
    fun resolveStorytellerListen(): Int {
        if (npcServiceUsed) return -1
        npcServiceUsed = true
        val base = STORY_XP_BASE + STORY_XP_PER_FLOOR * min(floor, 20)
        gainXp(base, decayable = false)   // v4.76 审查 P1：剧情一次性经验不吃越级衰减
        sfx("levelup")
        say("听完一段旧事，心里亮堂了些（经验 +$base）。")
        return base
    }

    /** 罗安第 3 次相遇的旧地图是否待领取。 */
    fun veteranMapPending(): Boolean = veteranMeetings >= 3 && !veteranMapOwned

    fun resolveVeteranMap() {
        if (!veteranMapPending()) return
        veteranMapOwned = true
        sfx("levelup")
        say("获得罗安的旧地图：小地图将标出每层的出口房。")
    }

    /**
     * 罗安帮助（每层一次）：choice 0=治疗 40% 1=药水 +1。
     * 返回 0=成功 1=满血未消耗（不占次数） 2=药水已满改给 15 金币。
     */
    fun resolveVeteranHelp(choice: Int): Int {
        if (npcServiceUsed) return 0
        return if (choice == 0) {
            if (hp >= maxHp) {
                1
            } else {
                val heal = max(1, (maxHp * 0.4f).roundToInt())
                hp = min(maxHp, hp + heal)
                npcServiceUsed = true
                sfx("potion")
                spawnFx(FxSpecs.FX_HEAL, fx, fy, follow = true)
                floaters.add(FloatText(fx, fy - 0.75f, 0.9f, "+$heal", 0xFF7BE382.toInt(), true))
                0
            }
        } else {
            npcServiceUsed = true
            sfx("potion")
            if (potions < potionCap()) { potions++; 0 } else { addGold(15); 2 }
        }
    }

    /** v3.27：方位词（以 NPC 房为原点看目标房格，3×3 房间格坐标差）。 */
    private fun dirWord(dx: Int, dy: Int): String = when {
        dx == 0 && dy == 0 -> "就在这一间"
        dx == 0 -> if (dy < 0) "正北边" else "正南边"
        dy == 0 -> if (dx < 0) "正西边" else "正东边"
        dx < 0 && dy < 0 -> "西北边"
        dx > 0 && dy < 0 -> "东北边"
        dx < 0 -> "西南边"
        else -> "东南边"
    }

    /**
     * v3.27：岑望「听潮占卜」的情报行（纯函数，对话与自测共用）：本层精英房 /
     * 宝箱房 / 出口房相对 NPC 房的方位；本层无该房型（如房间数 <6 无精英房）则跳过。
     */
    fun watcherDivineLines(): List<String> {
        if (npcCell < 0) return emptyList()
        val nx = npcCell % 3; val ny = npcCell / 3
        val out = ArrayList<String>()
        fun line(type: Int, label: String) {
            val r = rooms.firstOrNull { it.type == type } ?: return
            out.add("${label}，在你的${dirWord(r.cell % 3 - nx, r.cell / 3 - ny)}")
        }
        line(RT_ELITE, "带紫气的那间（精英房）")
        line(RT_CHALLENGE, "杀气腾腾的那间（挑战房）")   // v4.5
        // v4.9：黑市方位（未买空才报；买空商人已消失、不再指路）
        if (hasBlackMarket && !blackBoughtOut())
            out.add("影子里的摊子（黑市），在你的${dirWord(blackCell % 3 - nx, blackCell / 3 - ny)}")
        line(RT_TREASURE, "宝箱房")
        line(RT_EXIT, "向下的楼梯")
        return out
    }

    /**
     * v3.27：岑望服务（每层一次，与罗安帮助共用 npcServiceUsed 本层标记——
     * 一层只有一位 NPC，天然互斥）：听潮占卜 + 回满能量。
     * 返回 0=成功 1=本层已用过。
     */
    fun resolveWatcherDivine(): Int {
        if (npcServiceUsed) return 1
        npcServiceUsed = true
        energy = MAX_ENERGY
        sfx("potion")
        return 0
    }

    /** 咪噜开笼（选奖励之前调用）：标记已救援，笼子消失。 */
    fun resolveImpRelease() {
        if (impCageOpened) return
        impCageOpened = true
        impRescued = true
        sfx("door")
        spawnParticle(impCageX + 0.5f, impCageY + 0.5f, 0xFFB45EE0.toInt(), 10, 2.2f)
    }

    /** 咪噜奖励二选一：0=看透本层（点亮全部房间） 1=预掷祝福（本层有效）。 */
    fun resolveImpReward(choice: Int) {
        if (choice == 0) {
            floorRevealed = true
            say("咪噜点亮了本层全部房间！")
        } else {
            // v1.13：若整局祝福的活力正在生效，先扣回上限再换本层祝福（避免上限叠加）
            if (impBlessing == BLESS_VITALITY) { maxHp = max(1, maxHp - 10); hp = min(hp, maxHp) }
            impBlessing = impBlessingRolled
            if (impBlessing == BLESS_VITALITY) { maxHp += 10; hp = min(maxHp, hp + 10) }
            say("咪噜的祝福【${BLESS_NAMES[impBlessing]}】：${BLESS_DESC[impBlessing]}（本层有效）")
        }
        sfx("levelup")
    }

    /** 咪噜再遇奖励：随机金币 15–25 或能量回满；返回结果文案（供对话显示）。 */
    fun resolveImpReMeet(): String {
        impReMeetsUsed++
        impReCell = -1
        return if (rnd.nextBoolean()) {
            val g = addGold(15 + rnd.nextInt(11))
            sfx("coin")
            "（金币 +$g）"
        } else {
            energy = MAX_ENERGY
            sfx("potion")
            "（能量回满）"
        }
    }

    // ================= 特效 =================

    private fun spawnParticle(x: Float, y: Float, color: Int, count: Int, speed: Float) {
        repeat(count) {
            val a = rnd.nextFloat() * (2 * Math.PI).toFloat()
            val sp = speed * (0.3f + rnd.nextFloat() * 0.9f)
            val life = 0.3f + rnd.nextFloat() * 0.35f
            particles.add(Particle(x, y, cos(a) * sp, sin(a) * sp, life, life, color, 0.05f + rnd.nextFloat() * 0.06f))
        }
        // v4.12：粒子上限随性能档位收紧——只裁最旧粒子，上面每颗的 4 次 rnd 抽取
        // 次数恒定，战斗流序列与档位无关（每日/每周确定性不受降档影响）
        val cap = Perf.particleCap(perfTier)
        if (particles.size > cap) particles.subList(0, particles.size - cap).clear()
    }

    /** v4.28：方向性爆散粒子——沿命中方向扇形喷出（打击方向感），
     *  角度/速度全确定性公式、不抽 rnd，战斗流序列零扰动（与 Perf 上限同纪律）。
     *  count 随档位：普通 5 / 重击 8 / 暴击 12 / 击杀 16（调用方定）。 */
    private fun spawnBurst(x: Float, y: Float, angle: Float, color: Int, count: Int, speed: Float) {
        for (i in 0 until count) {
            val frac = if (count <= 1) 0f else i.toFloat() / (count - 1) - 0.5f
            val a = angle + frac * 1.5f
            val sp = speed * (0.55f + 0.45f * ((i * 37 % 10) / 9f))
            val life = 0.28f + 0.22f * ((i * 53 % 10) / 9f)
            particles.add(Particle(x, y, cos(a) * sp, sin(a) * sp, life, life,
                color, 0.045f + 0.05f * ((i * 29 % 10) / 9f)))
        }
        val cap = Perf.particleCap(perfTier)
        if (particles.size > cap) particles.subList(0, particles.size - cap).clear()
    }

    /** v4.28：击杀金币飞向 HUD（视觉回执，入账已即时完成）。枚数按怪档，
     *  错峰 delay 确定性排布，不抽 rnd。 */
    private fun spawnCoinFlies(x: Float, y: Float, count: Int) {
        for (i in 0 until count) coinFlies.add(CoinFly(x, y, 0f, i * 0.055f))
        if (coinFlies.size > 24) coinFlies.subList(0, coinFlies.size - 24).clear()
    }

    private fun updateFx(dt: Float) {
        // v1.9：特效暂存队列并入活动表（满员时小特效让位、大特效挤掉最旧的小特效），再统一推进
        if (fxPending.isNotEmpty()) {
            for (a in fxPending) {
                if (fxAnims.size >= maxFxAnims) {
                    if (a.id == FxSpecs.FX_HIT || a.id == FxSpecs.FX_POOF) continue
                    val old = fxAnims.indexOfFirst { it.id == FxSpecs.FX_HIT || it.id == FxSpecs.FX_POOF }
                    if (old >= 0) fxAnims.removeAt(old) else continue
                }
                fxAnims.add(a)
            }
            fxPending.clear()
        }
        val xit = fxAnims.iterator()
        while (xit.hasNext()) {
            val a = xit.next()
            a.t += dt
            val dur = if (a.maxT > 0f) a.maxT else FxSpecs.duration(a.id)
            if (a.t >= dur) xit.remove()
        }
        // v1.12：电弧折线计时消退（zapFx 的迭代只发生在此处；staffChain 的 add 发生在命中结算时，
        // 与本迭代不在同一调用栈，且 zapFx 与投射物/怪物集合无关，无 CME 风险）
        val zit = zapFx.iterator()
        while (zit.hasNext()) {
            val z = zit.next()
            z.t -= dt
            if (z.t <= 0f) zit.remove()
        }
        // v1.14：疾风风线推进（回漂 + 计时消退；生成在主循环 spawnWindStreaks，迭代只在此处）
        val wit = windStreaks.iterator()
        while (wit.hasNext()) {
            val s = wit.next()
            s.life -= dt
            if (s.life <= 0f) { wit.remove(); continue }
            s.fx += s.vx * dt; s.fy += s.vy * dt
        }
        val pit = particles.iterator()
        while (pit.hasNext()) {
            val p = pit.next()
            p.life -= dt
            if (p.life <= 0f) { pit.remove(); continue }
            p.fx += p.vx * dt; p.fy += p.vy * dt
            p.vx *= max(0f, 1f - 3f * dt); p.vy *= max(0f, 1f - 3f * dt)
        }
        val fit = floaters.iterator()
        while (fit.hasNext()) {
            val f = fit.next()
            f.life -= dt
            f.fy -= 0.85f * dt
            if (f.life <= 0f) fit.remove()
        }
        // v4.12：飘字上限随性能档位收紧（伤害数字本已同怪合并，降档再压并发数；
        // 先裁最旧的小字、大字/暴击字保留到最后。飘字生成不抽 rnd，纯表现）
        val fCap = Perf.floaterCap(perfTier)
        if (floaters.size > fCap) {
            var over = floaters.size - fCap
            val sit = floaters.iterator()
            while (over > 0 && sit.hasNext()) {
                if (!sit.next().big) { sit.remove(); over-- }
            }
            if (over > 0) floaters.subList(0, over).clear()
        }
        if (shake > 0f) shake = max(0f, shake - 1.6f * dt)
        if (lastHurtT > 0f) lastHurtT = max(0f, lastHurtT - dt)   // v3.20：受击方向指示倒计时
        // v4.28 打击感计时（表现层 dt，顿帧期间照常推进、反馈不被冻住）
        if (hurtFlashT > 0f) hurtFlashT = max(0f, hurtFlashT - dt)
        if (skillCastT > 0f) skillCastT = max(0f, skillCastT - dt)
        if (bossPhaseT > 0f) bossPhaseT = max(0f, bossPhaseT - dt)
        val cit = coinFlies.iterator()
        while (cit.hasNext()) {
            val cf = cit.next()
            if (cf.delay > 0f) { cf.delay -= dt; continue }
            cf.t += dt
            if (cf.t >= COIN_FLY_TIME) cit.remove()
        }
    }

    // ================= 存档序列化（v11；读入兼容 v4–v10，缺失的新字段给默认值） =================

    private fun encF(v: Float): Int = (v * 100).roundToInt()
    private fun decF(v: Int): Float = v / 100f

    fun serialize(): String {
        if (state != STATE_PLAYING) return ""
        val sb = StringBuilder()
        sb.append("v14;").append(floor).append(';')
        for (row in 0 until H) {
            for (col in 0 until W) sb.append('0' + tiles[row * W + col])
            sb.append('/')
        }
        sb.append(';')
        sb.append("${encF(fx)},${encF(fy)},$hp,$maxHp,$level,$xp,$gold,$potions,$armorDef,$armorName,$kills,${encF(energy)},${if (reviveCoin) 1 else 0},${weapon.encode()},$pendingDrafts")
        sb.append(';').append("$stairsX,$stairsY").append(';')
        sb.append(rooms.joinToString("/") { "${it.cell},${it.type},${if (it.cleared) 1 else 0},${if (it.visited) 1 else 0}" })
        sb.append(';')
        sb.append(doors.joinToString("/") { "${it.x},${it.y},${it.roomA},${it.roomB}" })
        sb.append(';')
        // v2.4（v11）：怪物段尾加第 12 字段 enraged（Boss 狂暴已触发标记，读档不重复召唤）；旧版 11 字段档读入默认未狂暴
        // v3.17：回声分身不写入怪段（isEcho 不入档）——保存瞬间分身即消散、读档后不存在，
        // 狂暴中的魔王读档后按 echoCd 重新召（口径见 ROADMAP v3.17）；若把分身当普通
        // 魔王写进去，读档会多出一只满状态魔王，故在此处过滤。
        sb.append(monsters.filter { !it.isEcho }.joinToString(",") { "${it.type}:${encF(it.fx)}:${encF(it.fy)}:${it.hp}:${it.roomCell}:${if (it.elite) 1 else 0}:${it.affixes}:${it.maxShieldHp}:${it.shieldHp}:${(it.sizeMul * 100).roundToInt()}:${it.summonerId}:${if (it.enraged) 1 else 0}:${when (it.type) { M_THIEF -> it.stolenGold; M_MIRROR -> it.mirrorKind; else -> 0 }}:${if (it.champion) 1 else 0}:${if (it.isBoss) it.bossPhase or (it.bossPattern.coerceIn(0, 2) shl 2) else 0}" })
        // ↑ v3.21 第 13 字段（尾段兼容，同第 12 字段 enraged 先例）：盗贼=赃款 stolenGold、镜像=模仿型 mirrorKind、其余恒 0；旧档 12 字段读档时该位缺省 0 天然合法
        // ↑ v4.69 第 15 字段：Boss 阶段标记（低 2 bit 阶段 + 高位循环位，非 Boss 恒 0；
        // 14 字段旧档缺省按血量推导、不重播预警）
        // ↑ v4.5 第 14 字段 champion（同字段数兼容：13 字段旧档缺省非冠军）；光环现算不入档
        sb.append(';')
        // v2.6（v13）：宝箱段尾加第 6 字段 minRarity（密室箱品质下限；旧档 5 字段读入默认 0）
        sb.append(chests.joinToString(",") { "${it.kind}:${it.x}:${it.y}:${if (it.opened) 1 else 0}:${it.roomCell}:${it.minRarity}" })
        sb.append(';')
        sb.append(barrels.filter { it.alive }.joinToString(",") { "${it.x}:${it.y}" })
        sb.append(';')
        // v2.7（v14）：物品段尾加第 7 字段 = 防具编码（非防具物写 "-"；旧档 6 字段由 deserialize 迁移合成）
        sb.append(items.joinToString(",") { "${it.kind}:${it.x}:${it.y}:${it.value}:${it.nameIdx}:${it.weapon?.encode() ?: "-"}:${it.armor?.encode() ?: "-"}" })
        sb.append(';')
        if (hasMerchant) {
            // v1.15：尾加商店改装件货位两字段（旧版 8 字段，deserialize 按字段数兼容）
            // v2.7（v14）：再尾加商店防具货位三字段（防具编码/价格/售出，旧档 10 字段兼容）
            // v3.15：尾加商店药剂货位两字段（种类/售出，旧档 13 字段兼容）
            sb.append("$merchantX,$merchantY,$merchantCell,${shopWeapon?.encode() ?: "-"},$shopWeaponPrice,${if (shopWeaponSold) 1 else 0},$shopPotionLeft,${if (shopReviveSold) 1 else 0},$shopMod,${if (shopModSold) 1 else 0},${shopArmor?.encode() ?: "-"},$shopArmorPrice,${if (shopArmorSold) 1 else 0},$shopElixir,${if (shopElixirSold) 1 else 0}")
        }
        sb.append(';').append("$character|${talents.joinToString(",")}")
        // v1.8（v5 新增）：整局 NPC 状态 + 本层 NPC/咪噜状态
        sb.append(';').append("$forgeLevel,${if (smithMet) 1 else 0},$veteranMeetings,${if (veteranMet) 1 else 0},${if (veteranMapOwned) 1 else 0},${if (impRescued) 1 else 0},$impReMeetsUsed")
        sb.append(';').append("$npcKind,$npcX,$npcY,$npcCell,${if (npcServiceUsed) 1 else 0},${if (npcCountedThisFloor) 1 else 0},$impCageX,$impCageY,$impCageCell,${if (impCageOpened) 1 else 0},$impBlessing,$impBlessingRolled,${if (floorRevealed) 1 else 0},$impReX,$impReY,$impReCell")
        // v1.8.2（v6 新增）：尾部难度段（单值 0/1/2）；v4/v5 旧档无此段，读入默认普通
        sb.append(';').append(difficulty)
        // v1.13（v7 新增）：尾部支线任务段（委托 id/进度/锻造免费/整局祝福/待交付标记）；旧档无此段默认无任务
        sb.append(';').append("$questId,$questProgress,${if (forgeFree) 1 else 0},$impBlessingRun,$questDeliveryFor")
        // v1.15（v8 新增）：尾部改装件背包段（6 种计数）；当前武器的已装件走武器编码第 8 字段
        sb.append(';').append(modBag.joinToString(","))
        // v2.0（v9 新增）：尾部模式段（单值 0=主线 1=无尽 2=每日）；v4–v8 旧档无此段，读入默认主线
        sb.append(';').append(mode)
        // v2.2（v10 新增）：尾部种子段——本局种子 + 生成流/战斗流的当前 state。
        // 存 state 而非只存种子，读档后下一层的生成序列与不中断游玩逐位一致；
        // 每日挑战跨日续玩时，成绩按这里的种子日期归属（见 MainActivity.recordRunEnd）。
        sb.append(';').append("$runSeed,${genRnd.state},${combatRnd.state}")
        // v2.4（v11 新增）：尾部试炼段——本层是否试炼层、下层是否试炼层（下楼瞬间已消费、
        // 存档时恒 0，仅作完整性保留）、试炼门坐标（不存则读档后门消失，故必须落盘）
        sb.append(';').append("${if (trialActive) 1 else 0},${if (trialNext) 1 else 0},$trialStairsX,$trialStairsY")
        // v2.5（v12 新增）：尾部变异段——本层变异 id（单值）。怪物的狂怒乘区靠它在读档时
        // 经 makeMonster 复现，不存则狂怒层读档后数值漂移。成就计数与 goldEarned 不入存档。
        sb.append(';').append(floorMutation)
        // v2.6（v13 新增）：尾部密室段——发现标志/伪装墙坐标/密室矩形。密室与伪装墙的
        // 瓦片本体已在 tiles 段全量入档，这里只存「在哪、发现没」的元数据供小地图与逻辑判定。
        sb.append(';').append("${if (secretFound) 1 else 0},$secretWallX,$secretWallY,$secretX0,$secretY0,$secretW,$secretH")
        // v2.7（v14 新增）：尾部防具段——四槽已穿戴（槽序固定 0..3 与下标一致，空槽 "-"，
        // 件间 "/" 分隔、件内 "|" 分隔）；保底防御仍在玩家段 armorDef 字段，不重复存
        // v2.8：存档版本不升（仍 v14）——套装 / 强化只扩在 ArmorPiece 编码的第 9/10 字段，
        // decode/rawValid 按字段数兼容，8 字段旧件读入即无套装 / 未强化
        sb.append(';').append(armorPieces.joinToString("/") { it?.encode() ?: "-" })
        // v2.9：尾部连战段（parts[24]：轮次,已杀 Boss 数,间歇标志）——存档版本不升（仍 v14）：
        // 只有连战档（mode=3，而 mode=3 本身只有 v14 档会出现）解析时要求此段在场，
        // 其余模式旧档无此段照常读、连战字段取默认值。等效层不单独存：由轮次现算
        // （effFloor），读档时先借用 rushRound 再解析怪物，Boss 数值逐值复现。
        // v3.12：连战段尾加字段 4..7 = 轮间商店（沐浴已购,改装已购数,待生效增益,生效中增益）
        // ——字段数兼容：v3.11 及更早的连战档只有 3 字段、读入默认未购/无增益；
        // 仅连战局拼此尾巴，非连战局仍写 3 字段、存档与旧版逐字一致（自测断言）。
        sb.append(';').append("$rushRound,$rushBosses,${if (rushIntermission) 1 else 0}" +
            if (isRush()) ",${if (rushShopBathUsed) 1 else 0},$rushShopModsBought,$rushBuffPending,$rushBuffActive" else "")
        // v3.0：尾部事件房段（parts[25]：类型,x,y,cell,已使用,赌徒剩余注数,祭坛祝福）——
        // 存档版本不升（仍 v14）：v2.9 及更早的 v14 档只有 25 段、无此段，deserialize
        // 按「段在场才解析」兼容（同连战段的口径）；gamblerStage 不入档（关对话即作废）
        // v3.6：事件段尾加第 8 字段 wellCoinsLeft（许愿井剩余次数）——字段数兼容：
        // v3.0–v3.5 的 7 字段事件段读入默认 0，deserialize 按 ef.size 分档解析
        // v3.16：事件段尾加第 9 字段 floorCurse（本层诅咒标志）——字段数兼容：
        // 8 字段旧段读入默认无诅咒；此标志影响 makeMonster 复现，deserialize 须在
        // 怪物解析前借用落位（同试炼/变异段口径），不能等事件段的后置解析
        sb.append(';').append("$eventKind,$eventX,$eventY,$eventCell,${if (eventUsed) 1 else 0},$gamblerBetsLeft,${if (altarBlessing) 1 else 0},$wellCoinsLeft,${if (floorCurse) 1 else 0}")
        // v3.3：尾部新周目段（parts[26]：ngLevel 单值）——存档版本不升（仍 v14）：
        // 只有 v3.3 起写出的 v14 档带此段（27 段），v3.2 及更早的 v14 档（26 段）与
        // 全部旧版档无此段、读入默认 0（同事件段口径）。非主线局 ngLevel 恒 0、此段恒写 0。
        // 与事件段不同的是：NG 影响 makeMonster 复现，deserialize 必须把它提前到
        // 顶部借用（紧跟连战段之后），不能像事件段那样在怪物解析之后才读。
        sb.append(';').append(ngLevel)
        // v3.6：尾部血契段（parts[27]：bloodPact 单值）——存档版本不升（仍 v14）：
        // 只有 v3.6 起写出的 v14 档带此段（28 段），旧档无此段、读入默认未签约。
        // 契约减益的数值本体已烘在玩家段 maxHp 里，此段只存「契约在身」标记
        // （HUD 标记用），不影响 makeMonster 复现，故与事件段同在怪物解析之后读。
        sb.append(';').append(if (bloodPact) 1 else 0)
        // v3.9：尾部属性段（parts[28]：力量,体魄,敏捷,灵巧,未分配点数）——存档版本不升
        // （仍 v14）：v3.8 及更早的 v14 档（28 段）无此段，deserialize 按段在场才解析、
        // 默认全零（同血契段口径）。体魄的 maxHp 本体已在玩家段，读档后 attrHpApplied
        // 按存档点数落定、不重烘（与防具 armorHpApplied 同纪律）。
        sb.append(';').append(attrs.joinToString(",") + ",$attrPoints")
        // v3.9：尾部背包段（parts[29]：格间 "/" 分隔，每格 "W"+武器编码或 "A"+防具编码，
        // 空包写 "-"）——同上：旧档无此段默认空背包。编码本体不含 "/"、";"，前缀一位定种类，
        // 格序与 backpack 列表序一致、读档逐格复现。
        sb.append(';').append(
            if (backpack.isEmpty()) "-"
            else backpack.joinToString("/") { e ->
                if (e.weapon != null) "W" + e.weapon!!.encode() else "A" + e.armor!!.encode()
            })
        // v3.15：尾部药水改造段（parts[30]：大药水,狂暴药剂,护盾药剂计数）——存档版本不升
        // （仍 v14）：v3.14 及更早的 v14 档（30 段）无此段，deserialize 按段在场才解析、
        // 默认全零（同属性段口径）。狂暴计时/护盾量是瞬时量不入档，读档清零。
        sb.append(';').append("$bigPotions,$ragePotions,$shieldPotions")
        // v3.18：尾部精英房抉择段（parts[31]：房格间 "/" 分隔，每格 "cell,抉择,血战攻击标志"，
        // 无记录写 "-"）——存档版本不升（仍 v14）：v3.17 及更早的 v14 档（31 段）无此段，
        // deserialize 按段在场才解析、默认无记录（已 visited 的精英房按「直接挑战」补记防补弹）。
        // 血战的生命放大靠本段记录在怪物解析时重演（见 deserialize），词缀本体走怪段。
        sb.append(';').append(
            if (eliteChoices.isEmpty()) "-"
            else eliteChoices.entries.sortedBy { it.key }.joinToString("/") {
                "${it.key},${it.value},${if (eliteBloodAtkCells.contains(it.key)) 1 else 0}"
            })
        // v3.22：尾部种子局段（parts[32]：种子局标志 "0"/"1"）——存档版本不升（仍 v14）：
        // v3.21 及更早的 v14 档（32 段）无此段，deserialize 按段在场才解析、默认非种子局。
        // 种子本体与双流状态在种子段（parts[19]）已有，本段只记「经种子码开局」这一来源。
        sb.append(';').append(if (seededRun) "1" else "0")
        // v3.26：尾部契约段（parts[33]：挑战契约 id，-1 = 无契约）——存档版本不升（仍 v14）：
        // 33 段及更早的旧档无此段，deserialize 按段在场才解析、缺省无契约。契约是整局量
        // 且进 makeMonster 的复现链（contractScaledHp），故解析期须借用落位（见 deserialize）。
        sb.append(';').append(contractId)
        // v3.27：尾部守望者段（parts[34]：岑望初见标记,相遇次数）——存档版本不升（仍 v14）：
        // 34 段及更早的旧档无此段，deserialize 按段在场才解析、缺省未见/0 次。纯对话状态、
        // 不进 makeMonster 复现链，晚段落定即可（见 deserialize）。
        sb.append(';').append("${if (watcherMet) 1 else 0},$watcherMeetings")
        // v4.0：尾部远征段（parts[35]：未存残响,倍率档,抉择落定层,撤离标志）——存档版本
        // 不升（仍 v14）：35 段及更早的旧档无此段，deserialize 按段在场才解析、缺省全零。
        // 纯远征规则量、不进 makeMonster 复现链，晚段落定即可（见 deserialize）。
        sb.append(';').append("$expShards,$expTier,$expLastChoiceFloor,${if (expWithdrawn) 1 else 0}")
        // v4.3：尾部封印段（parts[36]：封印天赋 id 逗号分隔、空集写 "-"）——存档版本
        // 不升（仍 v14）：36 段及更早的旧档无此段，deserialize 按段在场才解析、缺省空集。
        // 额度由集合大小现算（SEAL_LIMIT − size），不另存计数。
        sb.append(';').append(
            if (sealedTalents.isEmpty()) "-" else sealedTalents.joinToString(","))
        // v4.3：尾部副武器段（parts[37]：副武器完整编码、无副武器写 "-"）——同上字段数
        // 兼容。编码含已装改装件（第 8 字段），快切不剥改装的口径靠它跨存档保真。
        sb.append(';').append(subWeapon?.encode() ?: "-")
        // v4.5：尾部挑战房段（parts[38]：挑战房 cell,状态）——存档版本不升（仍 v14）：
        // 38 段及更早旧档无此段，deserialize 按段在场才解析、缺省本层无挑战房。
        // 倒计时/波次是瞬时量不入档：进行中（状态=1）存档读回按失败结算（门解锁、
        // 怪保留、无奖励、不可重开），防「打不过就读档重开挑战」刷奖励。
        sb.append(';').append("$challengeCell,$challengeState")
        // v4.9：尾部黑市段（parts[39]）——存档版本不升（仍 v14）：39 段及更早旧档
        // 无此段，deserialize 按段在场才解析、缺省无黑市。无黑市写 "-"；有则
        // "x,y,cell/货1/货2/货3"，每货 "kind,price,sold,payload"（武器/防具为完整
        // 编码、改装为 mod1.mod2、大药水为 0）——货品原样落盘，读档不重掷防刷传说。
        sb.append(';').append(
            if (!hasBlackMarket) "-"
            else "$blackX,$blackY,$blackCell/" + blackGoods.joinToString("/") { g ->
                val payload = when (g.kind) {
                    BM_WEAPON -> g.weapon?.encode() ?: "-"
                    BM_ARMOR -> g.armor?.encode() ?: "-"
                    BM_MODS -> "${g.mod1}.${g.mod2}"
                    else -> "0"
                }
                "${g.kind},${g.price},${if (g.sold) 1 else 0},$payload"
            })
        // v4.10：尾部激光段（parts[40]：x,y,cell,方向,相位毫弧度）——存档版本不升
        // （仍 v14）：40 段及更早旧档无此段，deserialize 按段在场才解析、缺省无激光。
        // 相位入档保读档光束角度连续（不给玩家读档重置扫射节奏的空子）。
        sb.append(';').append(
            if (!hasLaser) "-"
            else "$laserX,$laserY,$laserCell,$laserDir,${(laserPhase * 1000f).toInt()}")
        // v4.14：尾部献祭残响段（parts[41]：bonusShards 单值）——存档版本不升
        // （仍 v14）：41 段及更早旧档无此段，deserialize 按段在场才解析、缺省 0。
        sb.append(';').append(bonusShards)
        // v4.59：尾部手动图钉段（parts[42]：掩码 0..511，bit=房 cell）——存档版本不升
        // （仍 v14）：42 段及更早旧档无此段，deserialize 缺省 0；外观段 fail-open，
        // 非法值置 0 不判整档损坏（评审团定案）。
        sb.append(';').append(manualPinMask and 0x1FF)
        // v4.61：尾部材料段（parts[43]：铁矿石,磨刀石）——存档版本不升（仍 v14）：
        // 43 段及更早旧档无此段，deserialize 缺省矿石 0 / 磨刀石 1（与新局同口径）。
        sb.append(';').append("$ironOre,$whetstones")
        // v4.62：尾部合成材料段（parts[44]：药草,皮革,精华）——存档版本不升（仍 v14）：
        // 44 段及更早旧档无此段，deserialize 缺省三材料 0（零迁移）。
        sb.append(';').append("$herbs,$leather,$essence")
        // v4.63：尾部新 NPC 段（parts[45]：白芷met,白芷相遇,陆九章met,陆九章相遇,白芷库存掩码）
        // ——存档版本不升（仍 v14）：45 段旧档无此段，deserialize 缺省全 0（零迁移）。
        sb.append(';').append("${if (herbalistMet) 1 else 0},$herbalistMeetings," +
            "${if (storytellerMet) 1 else 0},$storytellerMeetings,$herbalistStockMask")
        // v4.64：尾部本局身份段（parts[46]：runId,快照11值'.'连,codexRunStart,补给标记,
        // 累计用时秒,时长完整标记,武器箱候选'/'连,防具卡编码,防具卡下标）——存档版本
        // 不升（仍 v14）：46 段旧档无此段，deserialize 缺省旧档口径（无身份/时长不完整）。
        // 武器箱三选一待选时候选原样入档（附赠收益已在开箱发放、读档不重发不重抽）。
        val chestPending = pendingEvent == EV_WEAPON_CHEST && !eventWeapons.isNullOrEmpty()
        sb.append(';').append(
            "${runId.ifEmpty { "-" }}," +
            "${runSnapshot?.joinToString(".") ?: "-"},$codexRunStart," +
            "${if (supplyRun) 1 else 0},${runElapsedMs() / 1000}," +
            "${if (elapsedKnown) 1 else 0}," +
            if (chestPending)
                "${eventWeapons!!.joinToString("/") { it.encode() }}," +
                "${eventArmor?.encode() ?: "-"},$eventArmorSlot"
            else "-,-,-1")
        // v4.67：尾部因子段（parts[47]：因子掩码 0..511、选数≤3；v4.69 加第二值
        // 点数快照，旧档只有掩码时按当前表回算）——存档版本
        // 不升（仍 v14）：47 段旧档无此段，deserialize 缺省 0（零迁移）。
        // 厚皮进 makeMonster 复现链，解析期须借用落位（同契约段口径）。
        sb.append(';').append(factorMask).append(',')
            .append(if (factorPointsSnap >= 0) factorPointsSnap else factorPointsOf(factorMask))
        // v4.68 修复轮：尾部提示段（parts[48]：空响已提示 bit0 + 地貌首踏已播报 bit1）
        // ——48 段旧档缺省 0；入档保「每层一次」读档不重播（复评缺陷修复）。
        sb.append(';').append((if (secretHintShown) 1 else 0) or (if (terrainHintShown) 2 else 0))
        // v4.70：尾部扭蛋/雇佣兵段（parts[49]：pity,总抽数,职业,当前血,上限血,伤害快照）
        // ——49 段旧档缺省 pity=0/无佣兵（零迁移）；位置不入档，读档瞬移回玩家身边。
        sb.append(';').append("$gachaPity,$gachaPulls,${if (mercAlive()) mercKind else -1}," +
        "${if (mercAlive()) mercHp else 0},${if (mercAlive()) mercMaxHp else 0}," +
        "${if (mercAlive()) mercDmg else 0},${if (mercCrossed) 1 else 0}")
        // v4.72：parts[50] 键值段（正源，p=保底/n=总抽/k=职业/h=血/m=上限/d=伤害/
        // x=跨层标记）——parts[49] 位置段保留为降级兼容镜像（旧版读新档零丢失；
        // 旧版回写时整串重构会丢弃 parts[50]，故无陈旧键值覆盖新位置段之虞）。
        // 读档优先键值段、缺失回退位置段；未知键忽略、单项非法只清该项。
        sb.append(';').append("v=1,p=$gachaPity,n=$gachaPulls,k=${if (mercAlive()) mercKind else -1}," +
        "h=${if (mercAlive()) mercHp else 0},m=${if (mercAlive()) mercMaxHp else 0}," +
        "d=${if (mercAlive()) mercDmg else 0},x=${if (mercCrossed) 1 else 0}")
        // v4.79：尾部大地图段（parts[51]：在地窟,地标掩码,采集掩码,营地已休,地窟通关数）
        // ——存档版本不升（仍 v14）：51 段旧档无此段，deserialize 缺省全零（零迁移）；
        // 原野物件位置不入档，读档按 WorldLogic 确定性布局重算。
        // v4.82 审查 P1：字段1/2 恒写一区掩码镜像——旧版读新档只认前5字段，
        // 降级时落回一区且一区进度正确、不错位刷地标（二区进度降级丢失，披露）。
        val mirrorLm = if (worldRegion == 0) worldLandmarkMask else worldAltLandmarkMask
        val mirrorGather = if (worldRegion == 0) worldGatherMask else worldAltGatherMask
        sb.append(';').append("${if (worldInCave) 1 else 0},$mirrorLm,$mirrorGather," +
            "${if (worldCampRested) 1 else 0},$worldCavesCleared," +
            // v4.82 尾加：区域,事件掩码,另一区地标/采集/事件掩码（旧 5 字段档缺省全零）
            "$worldRegion,$worldEventMask,$worldAltLandmarkMask,$worldAltGatherMask,$worldAltEventMask")
        // v4.80：尾部专属机制段（parts[52]：命中计数）——52 段旧档缺省 0 零迁移；
        // 主副武器本体仍在玩家段/parts[37]，副槽旧档缺省空槽口径不变。
        sb.append(';').append(sigHitCount.toString())
        // v4.83：尾部技能树段（parts[53]：三层选择 0=未选/1=左/2=右）——53 段旧档
        // 缺省全未选零迁移；旧版读新档忽略本段、回写时选择丢失（降级披露，同 parts[52] 口径）。
        sb.append(';').append(treePicks.joinToString(","))
        // v4.85：尾部宠物二段分支段（parts[54]：0 未选/1 拾光/2 战泡）——54 段
        // 旧档无此段，deserialize 保留读档前 prefs 兜底值（旧局续玩不丢分支）；
        // 旧版读新档忽略本段、回写丢失分支（降级披露，同 parts[53] 口径）。
        sb.append(';').append(petBranch.coerceIn(0, 2))
        // v4.88：尾部竞技场段（parts[55]：波次,间歇标志）——55 段旧档无此段
        // 缺省 wave=1/非间歇零迁移；竞技场档恒由本版写出、deserialize 要求
        // 此段在场且合法，非竞技场带非默认量判损坏。旧版读新档忽略本段、
        // 回写丢失波次（降级披露，同 parts[53] 口径；旧版模式上限 6 本就
        // 读不了竞技场档，实际为整档拒绝而非静默错位）。
        sb.append(';').append("$arenaWave,${if (arenaIntermission) 1 else 0}")
        return sb.toString()
    }

    /** 存档原始校验（背包武器用，与玩家段主武器的内联校验同口径）：类型/品质/改装件
     *  合法性任一越界 = false（deserialize 两段式据此判损坏）。 */
    private fun weaponRawValid(s: String): Boolean = try {
        val f = s.split("|")
        if (f.size < 7) false else {
            var ok = f[0].toInt() in WP_NAMES.indices && f[1].toInt() in RARITY_NAMES.indices
            if (ok && f.size >= 8 && f[7] != "-") {
                val mids = f[7].split(".").map { it.toInt() }
                val slotCap = if (f[1].toInt() == RARITY_NAMES.size - 1) 2 else 1
                ok = mids.size <= slotCap && mids.distinct().size == mids.size &&
                    mids.all { it in MOD_NAMES.indices }
            }
            // v3.11：第 9 字段进化标志（在场时只许 0/1）
            if (ok && f.size >= 9 && f[8] != "0" && f[8] != "1" && f[8] != "2") ok = false
            // v3.14：第 10 字段词条 id（在场时只许 -1..7）
            if (ok && f.size >= 10) { val a = f[9].toInt(); if (a < -1 || a >= WAFF_NAMES.size) ok = false }
            // v4.61：第 11 字段耐久（在场时 0..9999，超品质上限由 decode clamp 不判死）/
            // 第 12 字段强化（在场时 0..ENHANCE_MAX，越界判损坏）
            if (ok && f.size >= 11 && f[10].toInt() !in 0..9999) ok = false
            if (ok && f.size >= 12 && f[11].toInt() !in 0..ENHANCE_MAX) ok = false
            // v4.84：第 13 字段升华分支（在场只许 0/1/2 且须已进化；字段数 >13 判损坏）
            if (ok && f.size > 13) ok = false
            if (ok && f.size >= 13) {
                val e2 = f[12].toInt()
                if (e2 !in 0..2) ok = false
                if (e2 > 0 && (f.size < 9 || (f[8] != "1" && f[8] != "2"))) ok = false
            }
            ok
        }
    } catch (e: Exception) { false }

    fun deserialize(s: String): Boolean {
        // v1.7.8 卡退修复（P2）：两段式解析 + 范围校验。
        // 旧版边解析边写活对象：中途失败会留下「一半新档一半旧档」的混合态；
        // 且数值从不验范围，weapon type/talent id 越界会在后续每帧数组下标处必崩、
        // 而 deserialize 本身又不抛异常（loadRun 清不掉），形成「点继续必崩」死循环。
        // 新版：先全部解析进局部变量并校验（越界即判损坏），全过后才一次性写入。
        val parts = s.split(";")
        // v4.56：版本白名单改数字解析（等价旧硬编码 v4..v14；升版只改上限常量）
        val saveVer = parts.getOrNull(0)?.removePrefix("v")?.toIntOrNull()
        if (parts.size < 13 || saveVer == null || saveVer !in 4..SAVE_VER_MAX) return false
        val oldFloor = floor   // makeMonster 依赖 floor 字段缩放，解析中先借用、失败恢复
        val oldDifficulty = difficulty   // v1.8.2：难度同理借用（读档怪物按档内难度生成），失败恢复
        val oldTrialActive = trialActive   // v2.4：试炼乘区同理借用（试炼层存档的怪物 maxHp/atk 靠它复现），失败恢复
        val oldTrialNext = trialNext
        val oldMutation = floorMutation   // v2.5：变异乘区同理借用（狂怒层怪物 atk/xp 靠它复现），失败恢复
        val oldRushRound = rushRound   // v2.9：等效层同理借用（连战档 Boss 的 maxHp/atk 靠轮次复现），失败恢复
        val oldArenaWave = arenaWave   // v4.88：竞技场等效层=波次同理借用，失败恢复
        val oldMode = mode   // v2.9：模式同理借用——effFloor() 读活对象的 mode 判定是否连战，解析怪物前必须先落位 nMode
        val oldNgLevel = ngLevel   // v3.3：NG 乘区同理借用（主线档怪物的 maxHp/atk 靠周目数复现），失败恢复
        val oldFloorCurse = floorCurse   // v3.16：诅咒乘区同理借用（诅咒层怪物的 maxHp/atk 靠它复现），失败恢复
        val oldContract = contractId   // v3.26：契约乘区同理借用（契约局怪物的 maxHp 靠契约 id 复现），失败恢复
        val oldFactorMask = factorMask   // v4.67：因子厚皮同理借用，失败恢复
        val oldFactorPoints = factorPointsSnap   // v4.69：点数快照同理
        val oldRunSeed = runSeed   // v4.9：周规则由 runSeed 现算，怪物解析前借用落位，失败恢复
        fun bad(): Nothing = throw IllegalArgumentException("corrupt save")
        return try {
            // v2.0：模式段（v9 尾部 parts[18]）须在层数校验之前定下来——无尽档的层数没有 20 上限；
            // v4–v8 旧档无此段 → 默认主线。v9 范围 0..1、v10 放行每日 = 2，越界判损坏（沿用 P2 两段式校验）
            var nMode = MODE_STORY
            if (parts[0] == "v9" || parts[0] == "v10" || parts[0] == "v11" || parts[0] == "v12" || parts[0] == "v13" || parts[0] == "v14") {
                if (parts.size < 19) bad()
                nMode = parts[18].toInt()
                // v2.9：模式上限按存档版本分档——v9 只到无尽(1)、v10–v13 到每日(2)、v14 放行连战(3)
                // v4.0：v14 上限放行远征(4)——远征档只可能由 v4.0 起的构建写出，仍是 v14 格式
                // v4.9：v14 上限再放行每周(5)——每周档只可能由 v4.9 起的构建写出，旧档不误伤
                val modeCap = when (parts[0]) { "v9" -> 1; "v14" -> 7; else -> 2 }   // v4.79 大地图(6)；v4.88 竞技场(7)
                if (nMode !in 0..modeCap) bad()
            }
            // v2.9：连战段（v14 尾部 parts[24]：轮次,已杀 Boss 数,间歇标志）须在解析怪物
            // 之前定下 rushRound——makeMonster 的等效层缩放靠它复现 Boss 的 maxHp/atk；
            // 仅连战档要求此段在场（连战档恒为 v14），其余模式无此段走默认值。
            var nRushRound = 1; var nRushBosses = 0; var nRushIntermission = false
            // v3.12：轮间商店四量（parts[24] 字段 4..7）——与轮次同在此处解析（不影响
            // makeMonster 复现，无需借用活字段，落定阶段统一写入）；3 字段旧连战档默认未购/无增益
            var nRushShopBath = false; var nRushShopMods = 0
            var nRushBuffPending = RUSH_BUFF_NONE; var nRushBuffActive = RUSH_BUFF_NONE
            if (nMode == MODE_RUSH) {
                if (parts.size < 25) bad()
                val rf = parts[24].split(",")
                if (rf.size < 3) bad()
                nRushRound = rf[0].toInt(); if (nRushRound !in 1..999) bad()
                nRushBosses = rf[1].toInt(); if (nRushBosses !in 0..999) bad()
                val ri = rf[2].toInt(); if (ri !in 0..1) bad()
                nRushIntermission = ri == 1
                if (rf.size >= 7) {
                    val rb = rf[3].toInt(); if (rb !in 0..1) bad()
                    nRushShopBath = rb == 1
                    nRushShopMods = rf[4].toInt(); if (nRushShopMods !in 0..RUSH_SHOP_MOD_LIMIT) bad()
                    nRushBuffPending = rf[5].toInt(); if (nRushBuffPending !in RUSH_BUFF_NONE..RUSH_BUFF_TOUGH) bad()
                    nRushBuffActive = rf[6].toInt(); if (nRushBuffActive !in RUSH_BUFF_NONE..RUSH_BUFF_TOUGH) bad()
                    // 一致性：待生效增益只存在于间歇（开轮瞬间即转正清空）——非间歇却带
                    // 待生效增益 = 写档逻辑写不出的自相矛盾组合，判损坏（同事件段口径）
                    if (nRushBuffPending != RUSH_BUFF_NONE && !nRushIntermission) bad()
                }
                rushRound = nRushRound   // 借用落位（怪物解析前；落定阶段再正式写入，失败由 catch 恢复）
            }
            // v4.88：竞技场段（parts[55]：波次,间歇）须在解析怪物之前定下
            // arenaWave——makeMonster 等效层=波次靠它复现。55 段旧档无此段
            // 缺省 wave=1/非间歇；竞技场档缺段/字段数非 2/越界判损坏；
            // 非竞技场带非默认量自相矛盾判损坏（同远征段口径）。
            var nArenaWave = 1; var nArenaIntermission = false
            if (parts[0] == "v14" && parts.size > 55 && parts[55].isNotEmpty()) {
                val af = parts[55].split(",")
                if (af.size != 2) bad()
                nArenaWave = af[0].toInt(); if (nArenaWave !in 1..999) bad()
                val ai = af[1].toInt(); if (ai !in 0..1) bad()
                nArenaIntermission = ai == 1
                if (nMode != MODE_ARENA && (nArenaWave != 1 || nArenaIntermission)) bad()
            } else if (nMode == MODE_ARENA) bad()
            arenaWave = nArenaWave   // 借用落位（怪物解析前；落定再正式写入）
            mode = nMode   // v2.9：借用落位（同 rushRound：effFloor 在怪物解析期读活 mode）
            // v3.3：新周目段（v14 尾部 parts[26]：ngLevel 单值）与连战段同理，须在解析怪物
            // 之前定下——makeMonster 的 NG 乘区靠它复现 maxHp/atk（借用顺序：mode → rush →
            // ng，三者都在怪物解析前落位；ng 的有效性还读 mode，故排在 mode 落位之后）。
            // 只有 v3.3 起写出的 v14 档带此段（27 段）；26 段的 v14 旧档与全部旧版档无此段
            // → 默认 0。一致性校验：非主线档带 ng>0 自相矛盾判损坏（非主线局 ngLevel 恒 0、
            // 写不出这种档，同事件段的自相矛盾口径）。
            var nNgLevel = 0
            if (parts[0] == "v14" && parts.size > 26 && parts[26].isNotEmpty()) {
                nNgLevel = parts[26].toInt()
                if (nNgLevel !in 0..NG_MAX_LEVEL) bad()
                if (nMode != MODE_STORY && nNgLevel != 0) bad()
            }
            ngLevel = nNgLevel   // 借用落位（怪物解析前；落定阶段再正式写入，失败由 catch 恢复）
            // v2.2：种子段（v10 起尾部 parts[19]：runSeed,genState,combatState，均为 Long）。
            // 解析期 makeMonster 会借用当前流掷 fireCd 等，消耗在落定阶段由 fromState 恢复一并作废。
            var nRunSeed = 0L; var nGenState = 0L; var nCombatState = 0L
            val hasSeedSeg = parts[0] == "v10" || parts[0] == "v11" || parts[0] == "v12" || parts[0] == "v13" || parts[0] == "v14"
            if (hasSeedSeg) {
                if (parts.size < 20) bad()
                val sf = parts[19].split(",")
                if (sf.size < 3) bad()
                nRunSeed = sf[0].toLongOrNull() ?: bad()
                nGenState = sf[1].toLongOrNull() ?: bad()
                nCombatState = sf[2].toLongOrNull() ?: bad()
                // 每日档的种子必须是 yyyyMMdd 形态（8 位、月 1..12、日 1..31），否则成绩归属无从谈起
                if (nMode == MODE_DAILY) {
                    val mo = (nRunSeed / 100 % 100).toInt(); val dy = (nRunSeed % 100).toInt()
                    if (nRunSeed !in 10000101L..99991231L || mo !in 1..12 || dy !in 1..31) bad()
                }
                // v4.9：每周档种子须为 YYYYWW 形态（规则由周序派生）；借用落位供
                // makeMonster 的怪物狂暴乘区在怪物解析期复现（失败由 catch 恢复）
                if (nMode == MODE_WEEKLY && !weeklySeedValid(nRunSeed)) bad()
                runSeed = nRunSeed
            }
            // v3.22：种子局段（v14 尾部 parts[32]：种子局标志）——只许 "0"/"1"，越界判损坏；
            // 32 段及更早的旧档无此段 → 默认非种子局。不影响任何复现，落定阶段统一写入。
            var nSeededRun = false
            if (parts[0] == "v14" && parts.size > 32) {
                if (parts[32] != "0" && parts[32] != "1") bad()
                nSeededRun = parts[32] == "1"
            }
            // v3.26：契约段（v14 尾部 parts[33]：挑战契约 id）——与 NG 段同理须在解析怪物
            // 之前定下：makeMonster 的契约乘区（contractScaledHp）靠它复现 maxHp。借用
            // 顺序在 ng 之后、怪物解析之前。33 段及更早的旧档无此段 → 默认无契约。
            // 一致性校验：非主线/无尽档带契约 = 写档逻辑写不出的自相矛盾组合，判损坏
            // （newRun 强制口径：每日/连战恒无契约，同 NG 段口径）。
            var nContract = CONTRACT_NONE
            if (parts[0] == "v14" && parts.size > 33 && parts[33].isNotEmpty()) {
                nContract = parts[33].toInt()
                if (nContract !in CONTRACT_NONE until CONTRACT_NAMES.size) bad()
                if (nMode != MODE_STORY && nMode != MODE_ENDLESS && nMode != MODE_ABYSS && nContract != CONTRACT_NONE) bad()
            }
            contractId = nContract   // 借用落位（怪物解析前；落定阶段再正式写入，失败由 catch 恢复）
            // v4.67：因子段（v14 尾部 parts[47]：掩码）——厚皮进 makeMonster
            // 复现链，须在怪物解析前借用落位（同契约段）。47 段旧档缺省 0；
            // 未知位/选数>3/非白名单模式带因子 = 写档逻辑写不出的组合，判损坏
            // （与契约段一致性口径相同，不做 clamp 降级防奖励口径漂移）。
            var nFactorMask = 0
            var nFactorPoints = -1   // v4.69：点数快照（-1 = 旧档无快照按表回算）
            if (parts[0] == "v14" && parts.size > 47 && parts[47].isNotEmpty()) {
                val ff = parts[47].split(",")
                nFactorMask = ff[0].toInt()
                if (nFactorMask < 0) bad()
                nFactorMask = factorMaskDowngrade(nFactorMask)   // v4.68 未知位/超选降级不判损坏
                if (nMode != MODE_STORY && nMode != MODE_ENDLESS && nMode != MODE_ABYSS &&
                    nFactorMask != 0) bad()
                // v4.69：点数快照越界（>34 满选上限）降级回算不判损坏（前向兼容）
                if (ff.size >= 2) {
                    val pts = ff[1].toInt()
                    if (pts in 0..34) nFactorPoints = pts
                }
            }
            factorMask = nFactorMask   // 借用落位（怪物解析前；失败由 catch 恢复）
            factorPointsSnap = nFactorPoints
            // v4.68：提示段（parts[48]，旧档缺省 0；未知位降级清掉）
            var nHintFlags = 0
            if (parts[0] == "v14" && parts.size > 48 && parts[48].isNotEmpty()) {
            nHintFlags = parts[48].toInt()
            if (nHintFlags < 0) bad()
            nHintFlags = nHintFlags and 3
            }
            // v4.70：扭蛋/雇佣兵段（parts[49]，旧档缺省 pity=0/无佣兵；非法值降级清掉
            // 不判整档损坏——外观/服务段 fail-open 同手动图钉口径，防前向兼容误杀）
            var nGachaPity = 0; var nGachaPulls = 0; var nMercCrossed = false
            var nMercKind = -1; var nMercHp = 0; var nMercMaxHp = 0; var nMercDmg = 0
            if (parts[0] == "v14" && parts.size > 49 && parts[49].isNotEmpty()) {
            val gf = parts[49].split(",").map { it.toIntOrNull()?: -999}
            if (gf.size >= 6 && gf.all { it!= -999}) {
            nGachaPity = gf[0].coerceIn(0, GACHA_PITY_AT)
            nGachaPulls = gf[1].coerceIn(0, 99999)
            if (gf[2] in MERC_NAMES.indices && gf[3] in 1..99999 &&
            gf[4] in gf[3]..99999 && gf[5] in 1..99999) {
            nMercKind = gf[2]; nMercHp = gf[3]; nMercMaxHp = gf[4]; nMercDmg = gf[5]
            }
            if (gf.size >= 7) nMercCrossed = gf[6] == 1 // v4.71 第 7 值，非法降级 false
            }
            }
            // v4.72：parts[50] 键值段优先（正源）；解析失败/缺失保留上方位置段结果。
            // 未知键忽略、重复键后者胜、单项非法只清该项不判整档损坏。
            if (parts[0] == "v14" && parts.size > 50 && parts[50].contains('=')) {
            val kv = HashMap<String, Int>(); val present = HashSet<String>()
            for (tok in parts[50].split(",")) {
            val eq = tok.indexOf('=')
            if (eq <= 0) continue
            present.add(tok.substring(0, eq))
            val v = tok.substring(eq + 1).toIntOrNull() ?: continue
            kv[tok.substring(0, eq)] = v
            }
            // v4.72 diff审查P1修复：仅键存在才覆盖位置段（缺键保留镜像，非法值清该项）
            if ("p" in present) nGachaPity = (kv["p"] ?: 0).coerceIn(0, GACHA_PITY_AT)
            if ("n" in present) nGachaPulls = (kv["n"] ?: 0).coerceIn(0, 99999)
            if ("x" in present) nMercCrossed = kv["x"] == 1
            if (present.any { it in setOf("k", "h", "m", "d") }) {
            // v4.73：佣兵组逐键覆盖位置段镜像（国际版审查 P1：旧口径缺一键整组清零，
            // 残缺段误杀镜像完好佣兵）；仅键存在才覆盖、存在但不可解析按非法值参与
            // 整组校验，组合非法仍只清佣兵不判整档损坏。正常写档恒写全键，零影响。
            val kk = if ("k" in present) kv["k"] ?: -1 else nMercKind
            val hh = if ("h" in present) kv["h"] ?: 0 else nMercHp
            val mm = if ("m" in present) kv["m"] ?: 0 else nMercMaxHp
            val dd = if ("d" in present) kv["d"] ?: 0 else nMercDmg
            if (kk in MERC_NAMES.indices && hh in 1..99999 && mm in hh..99999 && dd in 1..99999) {
            nMercKind = kk; nMercHp = hh; nMercMaxHp = mm; nMercDmg = dd
            } else { nMercKind = -1; nMercHp = 0; nMercMaxHp = 0; nMercDmg = 0 }
            }
            }
            // v3.27：守望者段（v14 尾部 parts[34]：岑望初见标记,相遇次数）——纯对话状态、
            // 不影响任何复现，在此只读入临时量，落定阶段统一写入；34 段及更早的旧档
            // 无此段 → 默认未见/0 次。越界判损坏（与任务段同口径）。
            var nWatcherMet = false; var nWatcherMeetings = 0
            if (parts[0] == "v14" && parts.size > 34 && parts[34].isNotEmpty()) {
                val wf = parts[34].split(",")
                if (wf.size < 2) bad()
                val wm = wf[0].toInt(); if (wm !in 0..1) bad()
                nWatcherMet = wm == 1
                nWatcherMeetings = wf[1].toInt(); if (nWatcherMeetings !in 0..999) bad()
            }
            // v4.0：远征段（v14 尾部 parts[35]：未存残响,倍率档,抉择落定层,撤离标志）——
            // 纯远征规则量、不影响任何复现，在此只读入临时量，落定阶段统一写入；35 段
            // 及更早的旧档无此段 → 默认全零。一致性校验：非远征档带非零远征量 = 写档
            // 逻辑写不出的自相矛盾组合，判损坏（同 NG/契约段口径）。
            var nExpShards = 0; var nExpTier = 0; var nExpLastChoice = 0; var nExpWithdrawn = false
            if (parts[0] == "v14" && parts.size > 35 && parts[35].isNotEmpty()) {
                val ef = parts[35].split(",")
                if (ef.size < 3) bad()
                nExpShards = ef[0].toInt(); if (nExpShards !in 0..999999) bad()
                nExpTier = ef[1].toInt(); if (nExpTier !in 0..99) bad()
                nExpLastChoice = ef[2].toInt(); if (nExpLastChoice !in 0..9999) bad()
                if (ef.size >= 4) {
                    val wd = ef[3].toInt(); if (wd !in 0..1) bad()
                    nExpWithdrawn = wd == 1
                }
                if (nMode != MODE_ABYSS &&
                    (nExpShards != 0 || nExpTier != 0 || nExpLastChoice != 0 || nExpWithdrawn)) bad()
            }
            // v4.79：大地图段（parts[51]）——51 段旧档缺省全零；越界/非大地图带
            // 非零世界量 = 自相矛盾判损坏（同远征段口径）。
            var nWorldInCave = false; var nWorldLandmarkMask = 0; var nWorldGatherMask = 0
            var nWorldCampRested = false; var nWorldCaves = 0
            var nWorldRegion = 0; var nWorldEventMask = 0
            var nWorldAltLm = 0; var nWorldAltGather = 0; var nWorldAltEvent = 0
            if (parts[0] == "v14" && parts.size > 51 && parts[51].isNotEmpty()) {
                val wf = parts[51].split(",")
                if (wf.size < 5) bad()
                val wc = wf[0].toInt(); if (wc !in 0..1) bad()
                nWorldInCave = wc == 1
                nWorldLandmarkMask = wf[1].toInt(); if (nWorldLandmarkMask !in 0..7) bad()
                nWorldGatherMask = wf[2].toInt(); if (nWorldGatherMask !in 0..63) bad()
                val wr = wf[3].toInt(); if (wr !in 0..1) bad()
                nWorldCampRested = wr == 1
                nWorldCaves = wf[4].toInt(); if (nWorldCaves !in 0..9999) bad()
                // v4.82 尾加字段（旧 5 字段档缺省全零）；越界/二区 tier 未达解锁判损坏
                if (wf.size == 10) {
                    nWorldRegion = wf[5].toInt(); if (nWorldRegion !in 0..1) bad()
                    nWorldEventMask = wf[6].toInt(); if (nWorldEventMask !in 0..7) bad()
                    nWorldAltLm = wf[7].toInt(); if (nWorldAltLm !in 0..7) bad()
                    nWorldAltGather = wf[8].toInt(); if (nWorldAltGather !in 0..63) bad()
                    nWorldAltEvent = wf[9].toInt(); if (nWorldAltEvent !in 0..7) bad()
                    // 字段1/2 是一区镜像：人在二区时当前掩码在 alt 字段、镜像即另一区
                    if (nWorldRegion == 1) {
                        val curLm = nWorldAltLm; val curGather = nWorldAltGather
                        nWorldAltLm = nWorldLandmarkMask; nWorldAltGather = nWorldGatherMask
                        nWorldLandmarkMask = curLm; nWorldGatherMask = curGather
                    }
                } else if (wf.size != 5) bad()
                if (nMode != MODE_WORLD &&
                    (nWorldInCave || nWorldLandmarkMask != 0 || nWorldGatherMask != 0 ||
                        nWorldCampRested || nWorldCaves != 0 || nWorldRegion != 0 ||
                        nWorldEventMask != 0 || nWorldAltLm != 0 || nWorldAltGather != 0 ||
                        nWorldAltEvent != 0)) bad()
            }
            // v4.80：专属机制段（parts[52]）——旧档缺省 0；越界（负数或 ≥触发间隔
            // 上限 6）判损坏（计数触发即归零，合法值恒 0..5）。
            var nSigHit = 0
            if (parts[0] == "v14" && parts.size > 52 && parts[52].isNotEmpty()) {
                nSigHit = parts[52].toInt()
                if (nSigHit !in 0..5) bad()
            }
            // v4.83：技能树段（parts[53]）——旧档缺省全未选；字段数非 3 或任一值
            // 不在 0..2 判损坏（篡改拒绝，同 parts[51] 字段数口径）。
            val nTreePicks = IntArray(TREE_TIERS)
            if (parts[0] == "v14" && parts.size > 53 && parts[53].isNotEmpty()) {
                val tf2 = parts[53].split(",")
                if (tf2.size != TREE_TIERS) bad()
                for (i in 0 until TREE_TIERS) {
                    nTreePicks[i] = tf2[i].toInt()
                    if (nTreePicks[i] !in 0..2) bad()
                }
            }
            // v4.85：宠物二段分支段（parts[54]）——无此段旧档 nPetBranch=-1
            // （落定时保留 prefs 兜底）；在场只许单个 0..2，越界/多字段判损坏。
            // 与快照进化解锁的交叉校验在 parts[46] 解析后（见下）。
            var nPetBranch = -1
            if (parts[0] == "v14" && parts.size > 54 && parts[54].isNotEmpty()) {
                if (parts[54].contains(',')) bad()
                nPetBranch = parts[54].toInt()
                if (nPetBranch !in 0..2) bad()
            }
            // v2.4：试炼段（v11 尾部 parts[20]：trialActive,trialNext,trialStairsX,trialStairsY）
            // 须在解析怪物之前定下 trialActive——makeMonster 的试炼乘区靠它复现 maxHp/atk；
            // v4–v10 旧档无此段 → 默认非试炼、无试炼门（与旧版行为一致）
            var nTrialActive = false; var nTrialNext = false
            var nTrialStairsX = -1; var nTrialStairsY = -1
            if (parts[0] == "v11" || parts[0] == "v12" || parts[0] == "v13" || parts[0] == "v14") {
                if (parts.size < 21) bad()
                val tf = parts[20].split(",")
                if (tf.size < 4) bad()
                val ta = tf[0].toInt(); val tn = tf[1].toInt()
                if (ta !in 0..1 || tn !in 0..1) bad()
                nTrialActive = ta == 1; nTrialNext = tn == 1
                nTrialStairsX = tf[2].toInt(); nTrialStairsY = tf[3].toInt()
                if (nTrialStairsX !in -1 until W || nTrialStairsY !in -1 until H) bad()
            }
            // v2.5：变异段（v12 尾部 parts[21]：floorMutation 单值）须在解析怪物之前定下——
            // makeMonster 的狂怒乘区靠它复现 atk/xp；v4–v11 旧档无此段 → 默认无变异
            var nMutation = MUT_NONE
            if (parts[0] == "v12" || parts[0] == "v13" || parts[0] == "v14") {
                if (parts.size < 22) bad()
                nMutation = parts[21].toInt()
                if (nMutation !in MUT_NONE..MUT_CALM) bad()
            }
            // v3.16：诅咒标志（v14 事件段 parts[25] 第 9 字段）须在解析怪物之前定下——
            // makeMonster 的诅咒乘区靠它复现已放大怪的 maxHp/atk；事件段本体在怪物解析
            // 之后才全量解析（要拿 nRooms 验物件所在格），此处只借第 9 字段一个值，
            // 全量一致性校验（诅咒中 ⇒ 本层事件必为诅咒祭坛且已接受）在事件段解析处兜底。
            // 8 字段及更早的事件段无此字段 → 默认无诅咒。
            var nFloorCurse = false
            if (parts[0] == "v14" && parts.size > 25 && parts[25].isNotEmpty()) {
                val efb = parts[25].split(",")
                if (efb.size >= 9) {
                    val cf = efb[8].toInt(); if (cf !in 0..1) bad()
                    nFloorCurse = cf == 1
                }
            }
            val nFloor = parts[1].toInt()
            // 主线档层数 1..MAX_FLOOR；无尽/远征档只设宽松卫生上限（防损坏数据造出天文层数），无玩法上限
            if (if (nMode == MODE_ENDLESS || nMode == MODE_ABYSS || nMode == MODE_WORLD) nFloor !in 1..9999 else nFloor !in 1..MAX_FLOOR) bad()
            // v4.82：二区只能经 tier≥3 界门进入、tier 只升不降——低 tier 二区档自相矛盾
            if (nWorldRegion == 1 && nFloor < WorldLogic.REGION2_UNLOCK_TIER) bad()
            floor = nFloor
            // v1.8.2：难度段（v6/v7 尾部 parts[15]）须在解析怪物（parts[7]）之前定下来；
            // v4/v5 旧档无此段 → 默认普通。越界判损坏（与 P2 两段式校验一致）。
            // v3.2：范围放宽到 0..3（噩梦）——现行结构对难度是 v6+ 统一校验（不像 mode 按
            // 存档版本分档），旧版本构建写不出 3，统一放行不影响旧档判定；存档版本不升（仍 v14）。
            var nDifficulty = DIFF_NORMAL
            if (parts[0] == "v6" || parts[0] == "v7" || parts[0] == "v8" || parts[0] == "v9" || parts[0] == "v10" || parts[0] == "v11" || parts[0] == "v12" || parts[0] == "v13" || parts[0] == "v14") {
                if (parts.size < 16) bad()
                nDifficulty = parts[15].toInt()
                if (nDifficulty !in 0..3) bad()
                // v4.9：每周难度恒普通（newRun 漏斗强制）——非普通每周档自相矛盾判损坏
                if (nMode == MODE_WEEKLY && nDifficulty != DIFF_NORMAL) bad()
            }
            difficulty = nDifficulty
            trialActive = nTrialActive   // v2.4：借用落位（怪物解析前；落定阶段再正式写入，失败由 catch 恢复）
            floorMutation = nMutation   // v2.5：借用落位（同上）
            floorCurse = nFloorCurse   // v3.16：借用落位（同上）
            val rows = parts[2].split("/")
            if (rows.size < H) bad()
            val nTiles = IntArray(W * H)
            for (r in 0 until H) {
                if (rows[r].length < W) bad()
                for (c in 0 until W) {
                    val v = rows[r][c] - '0'
                    // v2.6：v13 档放行伪装墙（6）；v4.68：v14 档放行地貌格（7）；更旧档出现即损坏
                    if (v !in 0..(when (parts[0]) { "v14" -> T_TERRAIN; "v13" -> T_FAKE_WALL; else -> T_PILLAR })) bad()
                    nTiles[r * W + c] = v
                }
            }
            // v2.6：密室段（v13 尾部 parts[22]：found,wallX,wallY,rectX,rectY,rectW,rectH）；
            // v4–v12 旧档无此段 → 默认无密室。与 tiles 段做一致性校验：未发现时墙格必须是
            // 伪装墙（否则档自相矛盾判损坏）；墙格已是地板（已破）则强制按已发现落定。
            var nSecretFound = false
            var nSecretWallX = -1; var nSecretWallY = -1
            var nSecretX0 = -1; var nSecretY0 = -1; var nSecretW = 0; var nSecretH = 0
            if (parts[0] == "v13" || parts[0] == "v14") {
                if (parts.size < 23) bad()
                val sf = parts[22].split(",")
                if (sf.size < 7) bad()
                val fd = sf[0].toInt(); if (fd !in 0..1) bad()
                nSecretFound = fd == 1
                nSecretWallX = sf[1].toInt(); nSecretWallY = sf[2].toInt()
                nSecretX0 = sf[3].toInt(); nSecretY0 = sf[4].toInt()
                nSecretW = sf[5].toInt(); nSecretH = sf[6].toInt()
                if (nSecretWallX !in -1 until W || nSecretWallY !in -1 until H) bad()
                if (nSecretWallX >= 0) {
                    if (nSecretX0 !in 0 until W || nSecretY0 !in 0 until H ||
                        nSecretW !in 3..4 || nSecretH !in 3..4) bad()
                    val wt = nTiles[nSecretWallY * W + nSecretWallX]
                    if (!nSecretFound && wt != T_FAKE_WALL) bad()
                    if (wt == T_FLOOR) nSecretFound = true
                }
            }
            val p = parts[3].split(",")
            if (p.size < 14) bad()
            val nFx = decF(p[0].toInt()); val nFy = decF(p[1].toInt())
            val nHp = p[2].toInt(); val nMaxHp = p[3].toInt()
            if (nMaxHp < 1) bad()
            val nLevel = p[4].toInt()
            if (nLevel < 1) bad()   // level<1 会让 xpNext()=0、gainXp 死循环
            val nXp = p[5].toInt(); val nGold = p[6].toInt(); val nPotions = p[7].toInt()
            val nArmorDef = p[8].toInt(); val nArmorName = p[9]
            val nKills = p[10].toInt(); val nEnergy = decF(p[11].toInt()).coerceIn(0f, MAX_ENERGY)
            val nRevive = p[12].toInt() == 1
            // 主武器先验原始范围（越界=档损坏），decode 内另有 coerce 兜底其他调用点
            val wf = p[13].split("|")
            if (wf.size < 7) bad()
            if (wf[0].toInt() !in WP_NAMES.indices || wf[1].toInt() !in RARITY_NAMES.indices) bad()
            // v1.15：第 8 字段已装改装件原始校验（id 合法、不重复、不超槽数；越界=档损坏）
            if (wf.size >= 8 && wf[7] != "-") {
                val mids = wf[7].split(".").map { it.toInt() }
                val slotCap = if (wf[1].toInt() == RARITY_NAMES.size - 1) 2 else 1
                if (mids.size > slotCap || mids.distinct().size != mids.size ||
                    mids.any { it !in MOD_NAMES.indices }) bad()
            }
            // v3.11：第 9 字段进化标志原始校验（在场时只许 0/1；旧档无此字段 = 未进化）
            if (wf.size >= 9 && wf[8] != "0" && wf[8] != "1" && wf[8] != "2") bad()
            // v3.14：第 10 字段词条 id 原始校验（在场时只许 -1..7；旧档无此字段 = 无词条）
            if (wf.size >= 10) { val a = wf[9].toInt(); if (a < -1 || a >= WAFF_NAMES.size) bad() }
            // v4.84：第 13 字段升华分支原始校验（与 weaponRawValid 同口径；字段数 >13 判损坏）
            if (wf.size > 13) bad()
            if (wf.size >= 13) {
                val e2 = wf[12].toInt()
                if (e2 !in 0..2) bad()
                if (e2 > 0 && (wf.size < 9 || (wf[8] != "1" && wf[8] != "2"))) bad()
            }
            val nWeapon = Weapon.decode(p[13]) ?: bad()
            val nDrafts = p.getOrNull(14)?.toIntOrNull() ?: 0  // 未完成的天赋三选一（旧档无此字段=0）
            val st = parts[4].split(",")
            if (st.size < 2) bad()
            val nStairsX = st[0].toInt(); val nStairsY = st[1].toInt()
            val nRooms = ArrayList<FloorRoom>()
            if (parts[5].isNotEmpty()) for (tok in parts[5].split("/")) {
                val f = tok.split(",")
                if (f.size < 4) bad()
                val cell = f[0].toInt(); val type = f[1].toInt()
                // v3.0：v14 档放行 RT_EVENT=8（事件房只有 v3.0 起的 v14 档会出现）；旧版档房间类型仍只到 RT_NPC=7
                // v4.5：v14 档再放行 RT_CHALLENGE=9（挑战房只有 v4.5 起的 v14 档会出现）
                if (cell !in 0..8 || type !in RT_START..(if (parts[0] == "v14") RT_CHALLENGE else RT_NPC)) bad()
                val room = FloorRoom(cell, type)
                room.cleared = f[2].toInt() == 1
                room.visited = f[3].toInt() == 1
                nRooms.add(room)
            }
            val nDoors = ArrayList<Door>()
            if (parts[6].isNotEmpty()) for (tok in parts[6].split("/")) {
                val f = tok.split(",")
                if (f.size < 4) bad()
                nDoors.add(Door(f[0].toInt(), f[1].toInt(), f[2].toInt(), f[3].toInt()))
            }
            // v3.18：精英房抉择段（v14 尾部 parts[31]）须在解析怪物之前定下——血战房怪的
            // maxHp/攻击靠 makeMonster 复现会丢，要在本段记录的指引下在怪物循环里重演
            // （见循环内重演段）；v3.17 及更早的 v14 档（31 段）与全部旧版档无此段 → 无记录。
            // 一致性：记录的房必须是本层精英房、抉择 1..3、攻击标志只许挂在血战记录上。
            val nEliteChoices = HashMap<Int, Int>()
            val nEliteBloodAtk = HashSet<Int>()
            if (parts[0] == "v14" && parts.size > 31 && parts[31].isNotEmpty() && parts[31] != "-") {
                for (tok in parts[31].split("/")) {
                    val f = tok.split(",")
                    if (f.size < 3) bad()
                    val cell = f[0].toInt(); val choice = f[1].toInt(); val atkF = f[2].toInt()
                    if (cell !in 0..8 || choice !in ELITE_CHOICE_DIRECT..ELITE_CHOICE_BLESS ||
                        atkF !in 0..1) bad()
                    if (atkF == 1 && choice != ELITE_CHOICE_BLOOD) bad()
                    if (nRooms.none { it.cell == cell && it.type == RT_ELITE }) bad()
                    if (nEliteChoices.put(cell, choice) != null) bad()
                    if (atkF == 1) nEliteBloodAtk.add(cell)
                }
            }
            val nMonsters = ArrayList<Monster>()
            if (parts[7].isNotEmpty()) for (tok in parts[7].split(",")) {
                val f = tok.split(":")
                if (f.size < 6) bad()
                val mType = f[0].toInt()
                if (mType !in MON_NAMES.indices) bad()
                val m = makeMonster(mType, decF(f[1].toInt()), decF(f[2].toInt()), f[5].toInt() == 1)
                m.hp = f[3].toInt()
                if (m.isBoss && m.hp <= m.maxHp / 2) m.halfLineShown = true   // v1.8：读档后半血台词不重播
                m.roomCell = f[4].toInt()
                if (m.roomCell !in 0..8) bad()
                if (f.size > 6) {
                    if (f.size < 11) bad()
                    m.affixes = f[6].toInt()
                    // v3.2：词缀是位掩码——合法范围随词缀池大小走（0..2^池长-1）；
                    // 此前未校验，本版起越界位判损坏（既有合法档掩码 ≤31，池扩到 7 后上限 127，不误伤）
                    if (m.affixes !in 0 until (1 shl AFX_NAMES.size)) bad()
                    m.maxShieldHp = f[7].toInt(); m.shieldHp = f[8].toInt()
                    m.sizeMul = f[9].toInt() / 100f
                    m.summonerId = f[10].toInt()
                    // v2.4：第 12 字段 enraged（v11 写入）；11 字段旧档默认未狂暴——
                    // 若 Boss 已在半血以下，读档后首帧帧检会补触发一次（与新档口径一致）
                    if (f.size >= 12) m.enraged = f[11].toInt() == 1
                    // v3.21：第 13 字段（v14 写入；12 字段旧档缺省 0 天然合法）——
                    // 盗贼=赃款、镜像=模仿型；镜像模仿型必须以存档值为准覆盖 makeMonster
                    // 的按当前武器重掷值（读档时玩家武器可能已与生成时不同）
                    if (f.size >= 13) {
                        val v13 = f[12].toInt()
                        when (mType) {
                            M_THIEF -> { if (v13 !in 0..100000) bad(); m.stolenGold = v13 }
                            M_MIRROR -> { if (v13 !in 0..2) bad(); m.mirrorKind = v13 }
                            else -> { if (v13 != 0) bad() }
                        }
                    }
                    // v4.5：第 14 字段 champion（13 字段旧档缺省非冠军）；冠军必是精英
                    // 且不是 Boss——自相矛盾判损坏（生成侧冠军恒 elite=true 非 Boss）
                    if (f.size >= 14) {
                        val v14 = f[13].toInt()
                        if (v14 !in 0..1) bad()
                        m.champion = v14 == 1
                        if (m.champion && (!m.elite || m.isBoss)) bad()
                    }
                    // v4.69：第 15 字段 Boss 阶段标记（低 2 bit 阶段 + 高位循环位）——
                    // 非法值/非 Boss 带值降级为血量推导不判损坏（前向兼容口径）；
                    // 14 字段旧档缺省推导，读档不重播阶段预警。difficulty 已借用落位。
                    if (m.isBoss) {
                        val derived = bossPhaseOf(m.hp, m.maxHp, difficulty)
                        if (f.size >= 15) {
                            val v15 = f[14].toInt()
                            val ph = v15 and 3; val pat = v15 shr 2
                            if (v15 in 0..10 && ph <= 2 && pat <= 2) {
                                m.bossPhase = ph; m.bossPattern = pat
                            } else m.bossPhase = derived
                        } else m.bossPhase = derived
                    }
                }
                // v3.18：血战重演——makeMonster 刚复现的是未加码的 maxHp/atk，此处按抉择
                // 记录把放大重演回来：maxHp 走 bloodScaledHp（与运行时原地放大同一函数、
                // 同一已取整中间值，逐值一致）；hp 本体入档、已是放大后的值，不再缩放；
                // 护盾/词缀本体入档已恢复，不动；攻击仅对「精英原有 ≥2 词缀」的房内精英
                // 以 bloodScaledAtk 重演。重演只认复现值、与已存值无关，往返几次都不二次放大。
                if (nEliteChoices[m.roomCell] == ELITE_CHOICE_BLOOD) {
                    m.maxHp = bloodScaledHp(m.maxHp)
                    if (m.elite && nEliteBloodAtk.contains(m.roomCell)) m.atk = bloodScaledAtk(m.atk)
                }
                nMonsters.add(m)
            }
            val nChests = ArrayList<Chest>()
            if (parts[8].isNotEmpty()) for (tok in parts[8].split(",")) {
                val f = tok.split(":")
                if (f.size < 5) bad()
                if (f[0].toInt() !in C_WEAPON..C_SUPPLY || f[4].toInt() !in 0..8) bad()
                // v2.6：第 6 字段 minRarity（v13 写入）；5 字段旧档默认 0，越界判损坏
                var nMinRarity = 0
                if (f.size >= 6) { nMinRarity = f[5].toInt(); if (nMinRarity !in 0..4) bad() }
                nChests.add(Chest(f[0].toInt(), f[1].toInt(), f[2].toInt(), f[4].toInt(), f[3].toInt() == 1, nMinRarity))
            }
            val nBarrels = ArrayList<Barrel>()
            if (parts[9].isNotEmpty()) for (tok in parts[9].split(",")) {
                val f = tok.split(":")
                if (f.size < 2) bad()
                nBarrels.add(Barrel(f[0].toInt(), f[1].toInt()))
            }
            val nItems = ArrayList<Item>()
            if (parts[10].isNotEmpty()) for (tok in parts[10].split(",")) {
                val f = tok.split(":")
                if (f.size < 6) bad()
                if (f[0].toInt() !in I_POTION..I_ELIXIR || f[4].toInt() !in ARMOR_NAMES.indices) bad()
                // v3.15：药剂物的 value 是药剂种类，越界判损坏
                if (f[0].toInt() == I_ELIXIR && f[3].toInt() !in ELIX_NAMES.indices) bad()
                val w = if (f[5] == "-") null else Weapon.decode(f[5])
                // v2.7：第 7 字段 = 防具编码（仅 v14 写入，越界判损坏）；旧档地面防具只有
                // value/nameIdx，按迁移口径合成一件胸甲（品质 = nameIdx 档位、防御 = value、无词条）
                var nArmor: ArmorPiece? = null
                if (f.size >= 7 && f[6] != "-") {
                    if (!ArmorPiece.rawValid(f[6])) bad()
                    nArmor = ArmorPiece.decode(f[6])
                } else if (f[0].toInt() == I_ARMOR) {
                    nArmor = ArmorPiece(SLOT_CHEST, f[4].toInt(), f[3].toInt(), nFloor)
                }
                nItems.add(Item(f[0].toInt(), f[1].toInt(), f[2].toInt(), f[3].toInt(), f[4].toInt(), w, false, nArmor))
            }
            var nHasMerchant = false
            var nMerchantX = -1; var nMerchantY = -1; var nMerchantCell = -1
            var nShopWeapon: Weapon? = null; var nShopWeaponPrice = 0
            var nShopWeaponSold = false; var nShopPotionLeft = 3; var nShopReviveSold = false
            var nShopMod = -1; var nShopModSold = false   // v1.15：商店改装件（旧档 8 字段无此二项）
            var nShopArmor: ArmorPiece? = null; var nShopArmorPrice = 0; var nShopArmorSold = false   // v2.7：商店防具（旧档 10 字段无此三项）
            var nShopElixir = -1; var nShopElixirSold = false   // v3.15：商店药剂（旧档 13 字段无此二项）
            if (parts[11].isNotEmpty()) {
                val f = parts[11].split(",")
                if (f.size < 8) bad()
                nHasMerchant = true
                nMerchantX = f[0].toInt(); nMerchantY = f[1].toInt(); nMerchantCell = f[2].toInt()
                nShopWeapon = if (f[3] == "-") null else Weapon.decode(f[3])
                nShopWeaponPrice = f[4].toInt(); nShopWeaponSold = f[5].toInt() == 1
                nShopPotionLeft = f[6].toInt(); nShopReviveSold = f[7].toInt() == 1
                if (f.size >= 10) {   // v1.15（v8 写入）：商店改装件货位，越界判损坏
                    nShopMod = f[8].toInt(); if (nShopMod !in -1 until MOD_NAMES.size) bad()
                    nShopModSold = f[9].toInt() == 1
                }
                if (f.size >= 13) {   // v2.7（v14 写入）：商店防具货位，编码越界判损坏
                    if (f[10] != "-") {
                        if (!ArmorPiece.rawValid(f[10])) bad()
                        nShopArmor = ArmorPiece.decode(f[10])
                    }
                    nShopArmorPrice = f[11].toInt()
                    nShopArmorSold = f[12].toInt() == 1
                }
                if (f.size >= 15) {   // v3.15：商店药剂货位，种类越界判损坏
                    nShopElixir = f[13].toInt(); if (nShopElixir !in -1 until ELIX_NAMES.size) bad()
                    nShopElixirSold = f[14].toInt() == 1
                }
            }
            // v1.7：角色与天赋
            var nCharacter = CHAR_KNIGHT
            val nTalents = ArrayList<Int>()
            if (parts.size > 12 && parts[12].isNotEmpty()) {
                val cf = parts[12].split("|")
                nCharacter = cf[0].toInt().coerceIn(0, CHAR_NAMES.size - 1)   // v2.3：放宽到刺客（向后兼容，存档不升版）
                if (cf.size > 1 && cf[1].isNotEmpty()) {
                    for (t in cf[1].split(",")) {
                        val id = t.toInt()
                        if (id !in TALENT_NAMES.indices) bad()
                        nTalents.add(id)
                    }
                }
            }
            // v1.8（v5 新增段；v4 旧档全部给默认值兼容）
            var nForgeLevel = 0; var nSmithMet = false; var nVeteranMeetings = 0
            var nVeteranMet = false; var nVeteranMapOwned = false; var nImpRescued = false
            var nImpReMeetsUsed = 0
            var nNpcKind = -1; var nNpcX = -1; var nNpcY = -1; var nNpcCell = -1
            var nNpcServiceUsed = false; var nNpcCounted = false
            var nImpCageX = -1; var nImpCageY = -1; var nImpCageCell = -1; var nImpCageOpened = false
            var nImpBlessing = BLESS_NONE; var nImpBlessingRolled = BLESS_NONE
            var nFloorRevealed = false
            var nImpReX = -1; var nImpReY = -1; var nImpReCell = -1
            // v1.13：任务段（v7 尾部 parts[16]）解析用临时量，旧档保持默认
            var nQuestId = QUEST_NONE; var nQuestProgress = 0; var nForgeFree = false
            var nImpBlessingRun = BLESS_NONE; var nQuestDeliveryFor = 0
            if (parts[0] != "v4") {   // v5/v6/v7 都有这两段（v6 起尾部多一段难度，v7 再多一段任务）
                if (parts.size > 13 && parts[13].isNotEmpty()) {
                    val f = parts[13].split(",")
                    if (f.size < 7) bad()
                    nForgeLevel = f[0].toInt(); if (nForgeLevel !in 0..3) bad()
                    nSmithMet = f[1].toInt() == 1
                    nVeteranMeetings = f[2].toInt(); if (nVeteranMeetings !in 0..99) bad()
                    nVeteranMet = f[3].toInt() == 1
                    nVeteranMapOwned = f[4].toInt() == 1
                    nImpRescued = f[5].toInt() == 1
                    nImpReMeetsUsed = f[6].toInt(); if (nImpReMeetsUsed !in 0..2) bad()
                }
                if (parts.size > 14 && parts[14].isNotEmpty()) {
                    val f = parts[14].split(",")
                    if (f.size < 16) bad()
                    nNpcKind = f[0].toInt(); if (nNpcKind !in -1..4) bad()   // v4.63：NPC 扩到五位放宽到 4
                    nNpcX = f[1].toInt(); nNpcY = f[2].toInt()
                    nNpcCell = f[3].toInt(); if (nNpcCell !in -1..8) bad()
                    nNpcServiceUsed = f[4].toInt() == 1
                    nNpcCounted = f[5].toInt() == 1
                    nImpCageX = f[6].toInt(); nImpCageY = f[7].toInt()
                    nImpCageCell = f[8].toInt(); if (nImpCageCell !in -1..8) bad()
                    nImpCageOpened = f[9].toInt() == 1
                    nImpBlessing = f[10].toInt(); if (nImpBlessing !in 0..3) bad()
                    nImpBlessingRolled = f[11].toInt(); if (nImpBlessingRolled !in 0..3) bad()
                    nFloorRevealed = f[12].toInt() == 1
                    nImpReX = f[13].toInt(); nImpReY = f[14].toInt()
                    nImpReCell = f[15].toInt(); if (nImpReCell !in -1..8) bad()
                }
            }
            if (parts[0] == "v7" || parts[0] == "v8" || parts[0] == "v9" || parts[0] == "v10" || parts[0] == "v11" || parts[0] == "v12" || parts[0] == "v13" || parts[0] == "v14") {   // v1.13：支线任务段（范围越界判损坏，沿用 P2 两段式校验）
                if (parts.size < 17 || parts[16].isEmpty()) bad()
                val f = parts[16].split(",")
                if (f.size < 5) bad()
                nQuestId = f[0].toInt(); if (nQuestId !in 0..7) bad()   // v4.63：委托表扩到 7 条放宽
                nQuestProgress = f[1].toInt(); if (nQuestProgress !in 0..99) bad()
                nForgeFree = f[2].toInt() == 1
                nImpBlessingRun = f[3].toInt(); if (nImpBlessingRun !in 0..3) bad()
                nQuestDeliveryFor = f[4].toInt(); if (nQuestDeliveryFor !in 0..7) bad()   // v4.63：同上放宽
            }
            // v1.15：改装件背包段（v8 尾部 parts[17]，6 种计数各 0..99；v4–v7 旧档默认空背包）
            val nModBag = IntArray(MOD_NAMES.size)
            if (parts[0] == "v8" || parts[0] == "v9" || parts[0] == "v10" || parts[0] == "v11" || parts[0] == "v12" || parts[0] == "v13" || parts[0] == "v14") {
                if (parts.size < 18 || parts[17].isEmpty()) bad()
                val f = parts[17].split(",")
                if (f.size < MOD_NAMES.size) bad()
                for (i in MOD_NAMES.indices) {
                    nModBag[i] = f[i].toInt(); if (nModBag[i] !in 0..99) bad()
                }
            }
            // v2.7：防具段（v14 尾部 parts[23]：四槽编码 "/" 分隔，槽序与下标一致、错位判损坏；
            // v4–v13 旧档无此段 = 四槽皆空，旧单件护甲的 armorDef 已在玩家段读入作保底防御，
            // 迁移后总防御逐值不变）
            val nArmorPieces = arrayOfNulls<ArmorPiece>(4)
            if (parts[0] == "v14") {
                if (parts.size < 24 || parts[23].isEmpty()) bad()
                val af = parts[23].split("/")
                if (af.size < 4) bad()
                for (i in 0..3) {
                    if (af[i] == "-") continue
                    if (!ArmorPiece.rawValid(af[i])) bad()
                    val p = ArmorPiece.decode(af[i]) ?: bad()
                    if (p.slot != i) bad()
                    nArmorPieces[i] = p
                }
            }
            // v3.0：事件房段（parts[25]）——只有 v3.0 起写出的 v14 档带此段（26 段）；
            // v2.9 及更早的 v14 档（25 段）与全部旧版档无此段 → 默认本层无事件房。
            // 一致性校验：有事件物件时，其所在格必须确有一间 RT_EVENT 房（自相矛盾判损坏）
            var nEventKind = EVK_NONE
            var nEventX = -1; var nEventY = -1; var nEventCell = -1
            var nEventUsed = false; var nGamblerBetsLeft = 0; var nAltarBlessing = false
            var nWellCoinsLeft = 0   // v3.6：事件段第 8 字段（7 字段旧段默认 0）
            // （第 9 字段 floorCurse 已在怪物解析前借用解析为 nFloorCurse，此处只做一致性兜底）
            if (parts[0] == "v14" && parts.size > 25 && parts[25].isNotEmpty()) {
                val ef = parts[25].split(",")
                if (ef.size < 7) bad()
                // v3.6：类型上限随新事件放宽到 EVK_PACT（旧构建写不出 3/4，放宽不误伤旧档）
                // v3.16：类型上限再放宽到 EVK_CURSE（旧构建写不出 5，同口径）
                // v3.29：类型上限再放宽到 EVK_SCRIBE（旧构建写不出 6/7/8，同口径）
                // v4.14：类型上限再放宽到 EVK_CURSED_CHEST（旧构建写不出 9/10/11，同口径）
                nEventKind = ef[0].toInt(); if (nEventKind !in EVK_NONE..EVK_CURSED_CHEST) bad()
                nEventX = ef[1].toInt(); nEventY = ef[2].toInt(); nEventCell = ef[3].toInt()
                val eu = ef[4].toInt(); if (eu !in 0..1) bad()
                nEventUsed = eu == 1
                nGamblerBetsLeft = ef[5].toInt(); if (nGamblerBetsLeft !in 0..GAMBLE_BETS) bad()
                val ab = ef[6].toInt(); if (ab !in 0..1) bad()
                nAltarBlessing = ab == 1
                if (ef.size >= 8) {
                    nWellCoinsLeft = ef[7].toInt(); if (nWellCoinsLeft !in 0..WELL_COINS) bad()
                }
                if (ef.size >= 9) {
                    val cf = ef[8].toInt(); if (cf !in 0..1) bad()
                    if ((cf == 1) != nFloorCurse) bad()   // 与顶部借用同源同值，二次解析不可能不一致
                }
                // v3.16 一致性：诅咒生效 ⇒ 本层事件必为诅咒祭坛且已接受——接受是诅咒的
                // 唯一来源、且接受即锁祭坛（写档逻辑写不出别的组合，自相矛盾判损坏）；
                // 反向同理：诅咒祭坛「已接受」只可能来自接受诅咒，必带诅咒标志
                if (nFloorCurse && !(nEventKind == EVK_CURSE && nEventUsed)) bad()
                if (nEventKind == EVK_CURSE && nEventUsed && !nFloorCurse) bad()
                if (nEventKind >= 0) {
                    if (nEventX !in 0 until W || nEventY !in 0 until H || nEventCell !in 0..8) bad()
                    val er = nRooms.firstOrNull { it.cell == nEventCell }
                    if (er == null || er.type != RT_EVENT) bad()
                    if (nEventKind != EVK_GAMBLER && nGamblerBetsLeft != 0) bad()
                    if (nEventKind != EVK_WELL && nWellCoinsLeft != 0) bad()
                } else {
                    if (nEventUsed || nGamblerBetsLeft != 0 || nAltarBlessing || nWellCoinsLeft != 0 || nFloorCurse) bad()
                }
            }
            // v3.6：血契段（parts[27]）——只有 v3.6 起写出的 v14 档带此段（28 段）；
            // v3.3–v3.5 的 v14 档（27 段）与全部旧版档无此段 → 默认未签约。
            // 减益数值本体在玩家段 maxHp 里（解析时已按存档值落定），这里只恢复标记、不重扣。
            var nBloodPact = false
            if (parts[0] == "v14" && parts.size > 27 && parts[27].isNotEmpty()) {
                val bp = parts[27].toInt(); if (bp !in 0..1) bad()
                nBloodPact = bp == 1
            }
            // v3.9：属性段（parts[28]）——只有 v3.9 起写出的 v14 档带此段（29 段）；
            // v3.8 及更早的 v14 档（28 段）与全部旧版档无此段 → 默认零属性、零点数。
            // 属性不影响 makeMonster 复现，排在怪物解析之后读（同事件/血契段口径）。
            val nAttrs = IntArray(ATTR_NAMES.size)
            var nAttrPoints = 0
            if (parts[0] == "v14" && parts.size > 28 && parts[28].isNotEmpty()) {
                val af = parts[28].split(",")
                if (af.size < 5) bad()
                for (i in ATTR_NAMES.indices) {
                    nAttrs[i] = af[i].toInt(); if (nAttrs[i] !in 0..999) bad()
                }
                nAttrPoints = af[4].toInt(); if (nAttrPoints !in 0..9999) bad()
            }
            // v3.9：背包段（parts[29]）——只有 v3.9 起写出的 v14 档带此段（30 段）；
            // 旧档无此段 → 默认空背包。逐格原始校验（武器 weaponRawValid / 防具 rawValid），
            // 格数超容量、种类前缀非法、编码越界一律判损坏。
            val nBackpack = ArrayList<BackpackEntry>()
            if (parts[0] == "v14" && parts.size > 29 && parts[29].isNotEmpty() && parts[29] != "-") {
                val bf = parts[29].split("/")
                if (bf.size > BACKPACK_CAP) bad()
                for (tok in bf) {
                    if (tok.length < 2) bad()
                    val payload = tok.substring(1)
                    when (tok[0]) {
                        'W' -> {
                            if (!weaponRawValid(payload)) bad()
                            nBackpack.add(BackpackEntry.ofWeapon(Weapon.decode(payload) ?: bad()))
                        }
                        'A' -> {
                            if (!ArmorPiece.rawValid(payload)) bad()
                            nBackpack.add(BackpackEntry.ofArmor(ArmorPiece.decode(payload) ?: bad()))
                        }
                        else -> bad()
                    }
                }
            }
            // v3.15：药水改造段（parts[30]）——只有 v3.15 起写出的 v14 档带此段（31 段）；
            // v3.14 及更早的 v14 档（30 段）与全部旧版档无此段 → 默认三种药水零库存。
            // 狂暴计时/护盾量不入档，落定时清零（见下方落定段）。
            var nBigPotions = 0; var nRagePotions = 0; var nShieldPotions = 0
            if (parts[0] == "v14" && parts.size > 30 && parts[30].isNotEmpty()) {
                val pf = parts[30].split(",")
                if (pf.size < 3) bad()
                nBigPotions = pf[0].toInt(); if (nBigPotions !in 0..ELIX_CAPS[ELIX_BIG] + (if (nCharacter == CHAR_ALCHEMIST) ALCH_CAP_BONUS else 0)) bad()
                nRagePotions = pf[1].toInt(); if (nRagePotions !in 0..ELIX_CAPS[ELIX_RAGE] + (if (nCharacter == CHAR_ALCHEMIST) ALCH_CAP_BONUS else 0)) bad()
                nShieldPotions = pf[2].toInt(); if (nShieldPotions !in 0..ELIX_CAPS[ELIX_SHIELD] + (if (nCharacter == CHAR_ALCHEMIST) ALCH_CAP_BONUS else 0)) bad()
            }
            // v4.3：封印段（parts[36]）——36 段及更早旧档无此段 → 默认空集。
            // id 须合法、distinct、个数不超 SEAL_LIMIT，任一越界判损坏。
            val nSealed = LinkedHashSet<Int>()
            if (parts[0] == "v14" && parts.size > 36 && parts[36].isNotEmpty() && parts[36] != "-") {
                for (tok in parts[36].split(",")) {
                    val id = tok.toInt()
                    if (id !in TALENT_NAMES.indices || id in nSealed) bad()
                    nSealed.add(id)
                }
                if (nSealed.size > SEAL_LIMIT) bad()
            }
            // v4.3：副武器段（parts[37]）——旧档无此段 → 默认无副武器。编码走与背包
            // 武器同口径的 weaponRawValid 原始校验，越界判损坏。
            var nSubWeapon: Weapon? = null
            if (parts[0] == "v14" && parts.size > 37 && parts[37].isNotEmpty() && parts[37] != "-") {
                if (!weaponRawValid(parts[37])) bad()
                nSubWeapon = Weapon.decode(parts[37]) ?: bad()
            }
            // v4.5：挑战房段（parts[38]：cell,状态）——38 段及更早旧档无此段 → 本层
            // 无挑战房（旧档房间段里也不会有 RT_CHALLENGE）。一致性：cell 指向的房
            // 必须是挑战房、状态 0..2、无挑战房时状态必须为未触发；段缺失但房间段
            // 里有挑战房（手工拼档）则按该房未触发落定，不判损坏。
            var nChallengeCell = -1
            var nChallengeState = CHALLENGE_STATE_IDLE
            if (parts[0] == "v14" && parts.size > 38 && parts[38].isNotEmpty()) {
                val cf = parts[38].split(",")
                if (cf.size < 2) bad()
                nChallengeCell = cf[0].toInt(); nChallengeState = cf[1].toInt()
                if (nChallengeCell !in -1..8 || nChallengeState !in CHALLENGE_STATE_IDLE..CHALLENGE_STATE_DONE) bad()
                if (nChallengeCell < 0 && nChallengeState != CHALLENGE_STATE_IDLE) bad()
                if (nChallengeCell >= 0 && nRooms.none { it.cell == nChallengeCell && it.type == RT_CHALLENGE }) bad()
            } else {
                val cr = nRooms.firstOrNull { it.type == RT_CHALLENGE }
                if (cr != null) nChallengeCell = cr.cell
            }
            // v4.9：黑市段（parts[39]）——39 段及更早旧档无此段 → 本层无黑市。
            // 一致性：合格层（≥4、非 Boss、非连战）、落点在普通战斗房内干净地板、
            // 恰三件不重复类别、保底品质/价格/售出标志合法、全售出（买空即消失，
            // 写档逻辑写不出）判损坏。货品原样恢复、绝不重掷（防读档刷传说）。
            var nHasBlack = false
            var nBlackX = -1; var nBlackY = -1; var nBlackCell = -1
            val nBlackGoods = ArrayList<BlackGood>()
            if (parts[0] == "v14" && parts.size > 39 && parts[39].isNotEmpty() && parts[39] != "-") {
                if (nMode == MODE_RUSH || nFloor < BLACK_MARKET_MIN_FLOOR ||
                    bossTypeAt(nFloor) >= 0) bad()
                val bf = parts[39].split("/")
                if (bf.size != 4) bad()
                val pos = bf[0].split(",")
                if (pos.size < 3) bad()
                nBlackX = pos[0].toInt(); nBlackY = pos[1].toInt(); nBlackCell = pos[2].toInt()
                if (nBlackX !in 0 until W || nBlackY !in 0 until H || nBlackCell !in 0..8) bad()
                val broom = nRooms.firstOrNull { it.cell == nBlackCell } ?: bad()
                if (broom.type != RT_COMBAT) bad()
                if (nBlackX !in broom.x0 + 1 until broom.x0 + CW - 1 ||
                    nBlackY !in broom.y0 + 1 until broom.y0 + CH - 1) bad()
                if (nTiles[nBlackY * W + nBlackX] != T_FLOOR) bad()
                val seenKinds = HashSet<Int>()
                for (tok in bf.drop(1)) {
                    val f = tok.split(",")
                    if (f.size < 4) bad()
                    val kind = f[0].toInt(); val price = f[1].toInt(); val sold = f[2].toInt()
                    if (kind !in BM_WEAPON..BM_ELIXIR || !seenKinds.add(kind)) bad()
                    if (price !in 1..999999 || sold !in 0..1) bad()
                    val good = BlackGood(kind, price, sold == 1)
                    when (kind) {
                        BM_WEAPON -> {
                            if (!weaponRawValid(f[3])) bad()
                            val w = Weapon.decode(f[3]) ?: bad()
                            if (w.rarity != 4) bad()
                            good.weapon = w
                        }
                        BM_ARMOR -> {
                            if (!ArmorPiece.rawValid(f[3])) bad()
                            val ap = ArmorPiece.decode(f[3]) ?: bad()
                            if (ap.rarity < 3) bad()
                            good.armor = ap
                        }
                        BM_MODS -> {
                            val mf = f[3].split(".")
                            if (mf.size != 2) bad()
                            good.mod1 = mf[0].toInt(); good.mod2 = mf[1].toInt()
                            if (good.mod1 !in MOD_NAMES.indices ||
                                good.mod2 !in MOD_NAMES.indices) bad()
                        }
                        else -> if (f[3] != "0") bad()
                    }
                    nBlackGoods.add(good)
                }
                if (nBlackGoods.all { it.sold }) bad()
                nHasBlack = true
            }
            // v4.10：激光段（parts[40]）——40 段及更早旧档无此段 → 本层无激光。
            // 一致性：合格层（≥5、非 Boss、非连战）、落点在普通战斗房内干净地板、
            // 方向 ±1、相位毫弧度 0..6283，任一越界判损坏（生成逻辑写不出的形态）。
            var nHasLaser = false
            var nLaserX = -1; var nLaserY = -1; var nLaserCell = -1
            var nLaserDir = 1; var nLaserPhase = 0f
            if (parts[0] == "v14" && parts.size > 40 && parts[40].isNotEmpty() && parts[40] != "-") {
                if (nMode == MODE_RUSH || nFloor < LASER_MIN_FLOOR ||
                    bossTypeAt(nFloor) >= 0) bad()
                val lf = parts[40].split(",")
                if (lf.size < 5) bad()
                nLaserX = lf[0].toInt(); nLaserY = lf[1].toInt(); nLaserCell = lf[2].toInt()
                nLaserDir = lf[3].toInt()
                val phaseMilli = lf[4].toInt()
                if (nLaserX !in 0 until W || nLaserY !in 0 until H || nLaserCell !in 0..8) bad()
                if (nLaserDir != 1 && nLaserDir != -1) bad()
                if (phaseMilli !in 0..6283) bad()
                nLaserPhase = phaseMilli / 1000f
                val lroom = nRooms.firstOrNull { it.cell == nLaserCell } ?: bad()
                if (lroom.type != RT_COMBAT) bad()
                if (nLaserX !in lroom.x0 + 1 until lroom.x0 + CW - 1 ||
                    nLaserY !in lroom.y0 + 1 until lroom.y0 + CH - 1) bad()
                if (nTiles[nLaserY * W + nLaserX] != T_FLOOR) bad()
                nHasLaser = true
            }
            // v4.14：献祭残响段（parts[41]）——41 段及更早旧档无此段 → 0。
            // 上限按「每层至多献祭一次、传说 45」宽放校验，越界判损坏。
            var nBonusShards = 0
            if (parts[0] == "v14" && parts.size > 41 && parts[41].isNotEmpty()) {
                nBonusShards = parts[41].toInt()
                if (nBonusShards !in 0..9999) bad()
            }
            // v4.59：手动图钉段（parts[42]）——42 段旧档缺省 0；外观段 fail-open：
            // 非数字/越界一律置 0，绝不因图钉毁档（评审团定案）。
            var nManualPinMask = 0
            if (parts[0] == "v14" && parts.size > 42) {
                val v = parts[42].toIntOrNull() ?: 0
                nManualPinMask = if (v in 0..511) v else 0
            }
            // v4.61：材料段（parts[43]：铁矿石,磨刀石）——43 段旧档缺省矿石 0/磨刀石 1
            var nIronOre = 0; var nWhetstones = 1
            if (parts[0] == "v14" && parts.size > 43 && parts[43].isNotEmpty()) {
                val mf = parts[43].split(",")
                if (mf.size < 2) bad()
                nIronOre = mf[0].toInt(); nWhetstones = mf[1].toInt()
                if (nIronOre !in 0..ORE_CAP || nWhetstones !in 0..WHETSTONE_CAP) bad()
            }
            // v4.62：合成材料段（parts[44]：药草,皮革,精华）——44 段旧档缺省 0
            var nHerbs = 0; var nLeather = 0; var nEssence = 0
            if (parts[0] == "v14" && parts.size > 44 && parts[44].isNotEmpty()) {
                val cf = parts[44].split(",")
                if (cf.size < 3) bad()
                nHerbs = cf[0].toInt(); nLeather = cf[1].toInt(); nEssence = cf[2].toInt()
                if (nHerbs !in 0..MATERIAL_CAP || nLeather !in 0..MATERIAL_CAP ||
                    nEssence !in 0..MATERIAL_CAP) bad()
            }
            // v4.63：新 NPC 段（parts[45]）——45 段旧档缺省全 0；越界判损坏
            var nHerbalistMet = false; var nHerbalistMeetings = 0
            var nStorytellerMet = false; var nStorytellerMeetings = 0
            var nHerbalistStockMask = 0
            if (parts[0] == "v14" && parts.size > 45 && parts[45].isNotEmpty()) {
                val nf = parts[45].split(",")
                if (nf.size < 5) bad()
                nHerbalistMet = nf[0].toInt() == 1
                nHerbalistMeetings = nf[1].toInt(); if (nHerbalistMeetings !in 0..99) bad()
                nStorytellerMet = nf[2].toInt() == 1
                nStorytellerMeetings = nf[3].toInt(); if (nStorytellerMeetings !in 0..99) bad()
                nHerbalistStockMask = nf[4].toInt(); if (nHerbalistStockMask !in 0..3) bad()
            }
            // v4.64：本局身份段（parts[46]）——46 段旧档缺省：无 runId/无快照/
            // 时长不完整（elapsedKnown=false，不以不完整时长判胜）；越界判损坏。
            var nRunId = ""; var nRunSnapshot: IntArray? = null
            var nCodexRunStart = -1; var nSupplyRun = false
            var nElapsedSec = 0L; var nElapsedKnown = false
            var nChestWeapons: ArrayList<Weapon>? = null
            var nChestArmor: ArmorPiece? = null; var nChestArmorSlot = -1
            if (parts[0] == "v14" && parts.size > 46 && parts[46].isNotEmpty()) {
                val f = parts[46].split(",")
                if (f.size < 9) bad()
                if (f[0] != "-") {
                    if (f[0].length > 64 || !f[0].all { it.isLetterOrDigit() || it == '_' || it == '-' }) bad()
                    nRunId = f[0]
                }
                if (f[1] != "-") {
                    val sv = f[1].split(".").map { it.toInt() }
                    if (sv.size != META_NAMES.size + 5) bad()
                    if (sv.take(META_NAMES.size).any { it !in 0..META_MAX_LV }) bad()
                    if (sv[META_NAMES.size] !in 0..1 || sv[META_NAMES.size + 1] !in 0..PET_PICK_MAX_LV ||
                        sv[META_NAMES.size + 2] !in 0..1 || sv[META_NAMES.size + 3] !in 0..1 ||
                        sv[META_NAMES.size + 4] !in 0..1) bad()
                    nRunSnapshot = sv.toIntArray()
                }
                nCodexRunStart = f[2].toInt(); if (nCodexRunStart !in -1..100000) bad()
                nSupplyRun = f[3].toInt() == 1
                nElapsedSec = f[4].toLong(); if (nElapsedSec !in 0..100000000L) bad()
                nElapsedKnown = f[5].toInt() == 1
                if (f[6] != "-") {
                    val ws = f[6].split("/")
                    if (ws.size !in 1..3) bad()
                    nChestWeapons = ArrayList(ws.map { enc ->
                        if (!weaponRawValid(enc)) bad()
                        Weapon.decode(enc) ?: bad()
                    })
                    if (f[7] != "-") {
                        if (!ArmorPiece.rawValid(f[7])) bad()
                        nChestArmor = ArmorPiece.decode(f[7]) ?: bad()
                    }
                    nChestArmorSlot = f[8].toInt()
                    if (nChestArmor == null) { if (nChestArmorSlot != -1) bad() }
                    else if (nChestArmorSlot !in ws.indices) bad()
                }
            }
            // v4.85：分支与快照交叉校验——已选分支必须有快照且进化已解锁，
            // 否则判损坏（防手工拼档白嫖分支；无 parts[54] 旧档不走此路）。
            if (nPetBranch > 0 && (nRunSnapshot == null ||
                nRunSnapshot[META_NAMES.size + 3] != 1)) bad()
            // —— 校验全过，一次性写入活对象 ——
            tiles = nTiles
            fx = nFx; fy = nFy; hp = nHp; maxHp = nMaxHp
            level = nLevel; xp = nXp; gold = nGold; potions = nPotions
            armorDef = nArmorDef; armorName = nArmorName
            // v2.7：四槽落定；存档 maxHp 已含生命词条量，烘入量按当前词条总量落定（不二次调整）
            // v2.8：烘入量口径含守望者 2 件加成（与 refreshArmorHp 同一总量定义，防读档后差值误判）
            armorPieces.fill(null)
            for (i in 0..3) armorPieces[i] = nArmorPieces[i]
            armorHpApplied = armorAffixSum(AFF_ARMOR_HP) + watcherHpBonus()
            kills = nKills; energy = nEnergy; reviveCoin = nRevive
            weapon = nWeapon
            stairsX = nStairsX; stairsY = nStairsY
            rooms.clear(); rooms.addAll(nRooms)
            doors.clear(); doors.addAll(nDoors)
            monsters.clear(); monsters.addAll(nMonsters)
            chests.clear(); chests.addAll(nChests)
            barrels.clear(); barrels.addAll(nBarrels)
            items.clear(); items.addAll(nItems)
            // v3.10：地面装备寿命不入存档——读档后按品质重置为满寿命（口径见 ROADMAP v3.10）
            for (item in items) if (item.kind == I_WEAPON || item.kind == I_ARMOR) item.lifeT = dropLifeFor(item)
            // v1.7.6：木桶开始挡实体，旧档里正压在玩家/怪物脚下的木桶直接清掉，防卡死
            barrels.removeAll { b ->
                (b.x == fx.toInt() && b.y == fy.toInt()) ||
                    monsters.any { it.fx.toInt() == b.x && it.fy.toInt() == b.y }
            }
            hasMerchant = nHasMerchant
            merchantX = nMerchantX; merchantY = nMerchantY; merchantCell = nMerchantCell
            shopWeapon = nShopWeapon; shopWeaponPrice = nShopWeaponPrice
            shopWeaponSold = nShopWeaponSold; shopPotionLeft = nShopPotionLeft
            shopReviveSold = nShopReviveSold
            // v3.15：商店药剂货位落定（旧档为默认无货）
            shopElixir = nShopElixir; shopElixirSold = nShopElixirSold
            // v1.15：商店改装件货位 + 背包计数（旧档为默认值）；吸血池不入存档，读档清零
            shopMod = nShopMod; shopModSold = nShopModSold
            // v2.7：商店防具货位落定（旧档为默认无货）
            shopArmor = nShopArmor; shopArmorPrice = nShopArmorPrice; shopArmorSold = nShopArmorSold
            for (i in MOD_NAMES.indices) modBag[i] = nModBag[i]
            leechPool = 0f; leechFlushT = 0f
            character = nCharacter
            difficulty = nDifficulty   // v1.8.2（解析期已借用同值，这里正式落定）
            mode = nMode   // v2.0：模式落定（v4–v8 旧档为默认主线）
            // v2.9：连战状态落定（解析期已借用 rushRound 同值；非连战档为默认值）
            rushRound = nRushRound; rushBosses = nRushBosses; rushIntermission = nRushIntermission
            arenaWave = nArenaWave; arenaIntermission = nArenaIntermission   // v4.88 竞技场落定
            // v3.12：轮间商店落定——间歇已购计数与增益原样恢复（限购不重置防刷、
            // 轮中增益不丢）；3 字段旧连战档与非连战档为默认值
            rushShopBathUsed = nRushShopBath; rushShopModsBought = nRushShopMods
            rushBuffPending = nRushBuffPending; rushBuffActive = nRushBuffActive
            ngLevel = nNgLevel   // v3.3：新周目落定（解析期已借用同值；无 NG 段的旧档为默认 0）
            // v2.4：试炼状态落定（解析期已借用 trialActive 同值；v4–v10 旧档为默认非试炼）
            trialActive = nTrialActive; trialNext = nTrialNext
            trialStairsX = nTrialStairsX; trialStairsY = nTrialStairsY
            // v2.5：变异落定（解析期已借用同值；v4–v11 旧档为默认无变异）。
            // goldEarned 不入存档：以读入的金币余额为底继续累加（余额 ≤ 真实累计获得量，
            // 只会少报不会多报，成就「富甲一方」口径见字段注释）。
            floorMutation = nMutation
            goldEarned = nGold
            // v2.6：密室落定（v4–v12 旧档为默认无密室）；环路门记录是生成期统计量，读档清空
            secretFound = nSecretFound
            secretWallX = nSecretWallX; secretWallY = nSecretWallY
            secretX0 = nSecretX0; secretY0 = nSecretY0; secretW = nSecretW; secretH = nSecretH
            genLoopDoorTiles.clear()
            // v2.2：种子与双流落定——v10 按存档 state 原样恢复（解析期的借用消耗作废，
            // 下一层生成序列与不中断游玩逐位一致）；v4–v9 旧档无种子段，新起双流
            // （旧档本就不可复现，runSeed 记一个新随机种子仅作标识）。
            if (hasSeedSeg) {
                runSeed = nRunSeed
                genRnd = SplitMixRandom.fromState(nGenState)
                combatRnd = SplitMixRandom.fromState(nCombatState)
            } else {
                resetStreams(System.nanoTime())
            }
            seededRun = nSeededRun   // v3.22：种子局标志落定（无此段的旧档恒 false）
            contractId = nContract   // v3.26：契约落定（解析期已借用同值；无契约段的旧档为默认 NONE）
            factorMask = nFactorMask   // v4.67：因子落定（47 段旧档为 0）
            factorPointsSnap = nFactorPoints   // v4.69：点数快照落定
            secretHintShown = nHintFlags and 1!= 0 // v4.68 提示标志落定
            terrainHintShown = nHintFlags and 2!= 0
            // v4.70：扭蛋/雇佣兵落定（位置瞬移回玩家身边，updateMerc 超距回收同口径）
            gachaPity = nGachaPity; gachaPulls = nGachaPulls; mercCrossed = nMercCrossed
            dismissMerc()
            if (nMercKind in MERC_NAMES.indices) {
            mercKind = nMercKind; mercHp = nMercHp; mercMaxHp = nMercMaxHp; mercDmg = nMercDmg
            merc = Monster(MERC_ID, MERC_TYPES[nMercKind], fx - 0.8f, fy + 0.4f,
            nMercHp, nMercMaxHp, 0, 0, 0, 0, playerCell(), false)
            syncMercEntity() // v4.72：读档重建同步
            }
            talents.clear(); talents.addAll(nTalents)
            // v1.8：NPC 状态写入（v4 旧档为默认值）
            forgeLevel = nForgeLevel; smithMet = nSmithMet
            veteranMeetings = nVeteranMeetings; veteranMet = nVeteranMet
            veteranMapOwned = nVeteranMapOwned; impRescued = nImpRescued
            impReMeetsUsed = nImpReMeetsUsed
            npcKind = nNpcKind; npcX = nNpcX; npcY = nNpcY; npcCell = nNpcCell
            npcServiceUsed = nNpcServiceUsed; npcCountedThisFloor = nNpcCounted
            impCageX = nImpCageX; impCageY = nImpCageY; impCageCell = nImpCageCell
            impCageOpened = nImpCageOpened
            impBlessing = nImpBlessing; impBlessingRolled = nImpBlessingRolled
            // v1.13：支线任务状态写入（旧档为默认值）
            questId = nQuestId; questProgress = nQuestProgress; forgeFree = nForgeFree
            impBlessingRun = nImpBlessingRun; questDeliveryFor = nQuestDeliveryFor
            watcherMet = nWatcherMet; watcherMeetings = nWatcherMeetings   // v3.27：岑望状态落定（无此段旧档为默认）
            expShards = nExpShards; expTier = nExpTier   // v4.0：远征状态落定（无此段旧档为默认）
            // v4.79：大地图状态落定；原野物件位置按确定性布局重算（地窟中不重算）
            worldInCave = nWorldInCave; worldLandmarkMask = nWorldLandmarkMask
            worldGatherMask = nWorldGatherMask; worldCampRested = nWorldCampRested
            worldCavesCleared = nWorldCaves
            worldRegion = nWorldRegion; worldEventMask = nWorldEventMask
            worldAltLandmarkMask = nWorldAltLm; worldAltGatherMask = nWorldAltGather
            worldAltEventMask = nWorldAltEvent; worldEventIdx = -1
            worldLayout = if (mode == MODE_WORLD && !worldInCave)
                WorldLogic.layout(runSeed, floor, worldRegion) else null
            worldCampAway = true; worldCaveAway = true
            worldGateAway = true; worldEventAway = true
            expLastChoiceFloor = nExpLastChoice; expWithdrawn = nExpWithdrawn
            floorRevealed = nFloorRevealed
            impReX = nImpReX; impReY = nImpReY; impReCell = nImpReCell
            npcAway = true; impAway = true; impReAway = true; impEventMode = 0
            // v3.0：事件房状态写入（无事件段的旧档为默认值：本层无事件房）
            // v3.6：许愿井剩余次数 + 血契标记同点落定（无对应段的旧档为默认值）
            eventKind = nEventKind; eventX = nEventX; eventY = nEventY; eventCell = nEventCell
            eventUsed = nEventUsed; gamblerBetsLeft = nGamblerBetsLeft
            altarBlessing = nAltarBlessing
            wellCoinsLeft = nWellCoinsLeft
            bloodPact = nBloodPact
            floorCurse = nFloorCurse   // v3.16：诅咒落定（借用值正式写入；怪已按此复现）
            // v3.18：精英房抉择落定（无抉择段的旧档为无记录）；血战放大已在怪物解析时
            // 按 nEliteChoices 重演完毕（见怪物循环），此处只落记录本体。
            // 防补弹口径：已 visited 的精英房若无抉择记录（旧档从前版本续玩、或抉择
            // 对话框开着时存的档），一律按「直接挑战」补记——进房报价只发生一次，
            // 读档不重弹；未 visited 的房无记录，之后首次踏入照常报价。
            eliteChoices.clear(); eliteChoices.putAll(nEliteChoices)
            eliteBloodAtkCells.clear(); eliteBloodAtkCells.addAll(nEliteBloodAtk)
            for (room in rooms) {
                if (room.type == RT_ELITE && room.visited && !eliteChoices.containsKey(room.cell))
                    eliteChoices[room.cell] = ELITE_CHOICE_DIRECT
            }
            eliteChoiceCell = -1; eliteChoicePendingCell = -1
            // v4.5：挑战房落定——防刷口径：进行中（状态=1）存档读回按失败结算：
            // 状态落已结算、房间标 cleared 解锁、场上怪原样保留、无奖励、不可重开
            // （倒计时/波次本就不入档）。已结算同样确保 cleared（解锁）；未触发确保
            // 未清（踏入时 startChallenge 才刷怪落锁）。
            challengeCell = nChallengeCell
            challengeWave = 0; challengeTimeLeft = 0f
            var challengeFailedOnLoad = false
            if (nChallengeState == CHALLENGE_STATE_ACTIVE) {
                challengeState = CHALLENGE_STATE_DONE
                challengeFailedOnLoad = true
            } else challengeState = nChallengeState
            if (challengeCell >= 0) {
                val cr = roomByCell(challengeCell)
                if (cr != null) cr.cleared = challengeState == CHALLENGE_STATE_DONE
            }
            if (lockCell == challengeCell && challengeState == CHALLENGE_STATE_DONE) lockCell = -1
            // v4.9：黑市落定（无此段旧档为无黑市）；blackAway=false 防读档站在摊边
            // 立刻弹窗（走远再回来才触发，与 merchantAway 同口径）
            hasBlackMarket = nHasBlack
            blackX = nBlackX; blackY = nBlackY; blackCell = nBlackCell
            blackGoods.clear(); blackGoods.addAll(nBlackGoods)
            blackAway = false
            // v4.10：激光落定（无此段旧档为无激光）；节拍计时归零、相位按档恢复
            hasLaser = nHasLaser
            laserX = nLaserX; laserY = nLaserY; laserCell = nLaserCell
            laserDir = nLaserDir; laserPhase = nLaserPhase; laserTickT = 0f
            bonusShards = nBonusShards   // v4.14：献祭残响落定（无此段旧档为 0）
            manualPinMask = nManualPinMask   // v4.59：手动图钉落定（42 段旧档为 0）
            ironOre = nIronOre; whetstones = nWhetstones   // v4.61：材料落定（43 段旧档缺省）
            herbs = nHerbs; leather = nLeather; essence = nEssence   // v4.62：合成材料落定（44 段旧档缺省 0）
            herbalistMet = nHerbalistMet; herbalistMeetings = nHerbalistMeetings   // v4.63（45 段旧档缺省 0）
            storytellerMet = nStorytellerMet; storytellerMeetings = nStorytellerMeetings
            herbalistStockMask = nHerbalistStockMask
            cursedWeapon = null; cursedArmor = null   // v4.14：预掷瞬时量，读档重开对话重掷
            // v4.14：诅咒宝箱已开但守卫全灭的档（清房结算前存档的边角）——房间 cleared
            // 本体已入档、正常路径为真；若为假且房内无怪，兜底标清防锁门判定空转
            if (eventKind == EVK_CURSED_CHEST && eventUsed) {
                val er = roomByCell(eventCell)
                if (er != null && !er.cleared && monsters.none { it.roomCell == eventCell }) er.cleared = true
            }
            // v3.9：属性与背包落定（无对应段的旧档为默认值：零属性、空背包）。
            // 体魄烘入量按存档点数落定——存档 maxHp 已含体魄量，绝不在此重烘
            // （与防具 armorHpApplied 落定同一纪律，防读档涨/扣血）。
            for (i in ATTR_NAMES.indices) attrs[i] = nAttrs[i]
            attrPoints = nAttrPoints
            attrHpApplied = attrs[ATTR_VIT] * ATTR_VIT_HP
            backpack.clear(); backpack.addAll(nBackpack)
            // v4.3：封印集与副武器落定（无对应段的旧档为空集/无副武器）；
            // 重抽计价与快切 CD 是瞬时量，读档归零（draft 本体不入档、读档重开）
            sealedTalents.clear(); sealedTalents.addAll(nSealed)
            subWeapon = nSubWeapon
            sigHitCount = nSigHit   // v4.80（52 段旧档缺省 0）
            nTreePicks.copyInto(treePicks)   // v4.83（53 段旧档缺省全未选）
            if (nPetBranch >= 0) petBranch = nPetBranch   // v4.85（无段旧档保留 prefs 兜底）
            // v4.80 旧档转换：主/副/背包中不合规武器自动转换为本角色专属武器
            // （类型按奇偶映射、其余字段全保留，不丢档不贬值；新档恒合规零触发）
            weapon.type = convertWeaponTypeFor(character, weapon.type)
            subWeapon?.let { it.type = convertWeaponTypeFor(character, it.type) }
            for (e in backpack) e.weapon?.let { it.type = convertWeaponTypeFor(character, it.type) }
            for (item in items) item.weapon?.let { it.type = convertWeaponTypeFor(character, it.type) }
            shopWeapon?.let { it.type = convertWeaponTypeFor(character, it.type) }
            for (g in blackGoods) g.weapon?.let { it.type = convertWeaponTypeFor(character, it.type) }
            draftRerollCount = 0; swapCdT = 0f; swapStrikeT = 0f; swapStrikeCdT = 0f   // v4.66：切入窗口瞬时量读档清零
            swingT = 0f; swingRangeF = 0f; swingArcF = 0f; parryThisSwing = 0; parryEnergyThisSwing = 0f; parryEnergyResetT = 0f   // v4.67：挥砍几何/回能封顶残值读档清零
            // v3.15：药水改造落定（无对应段的旧档为零库存）；狂暴/护盾是瞬时量不入档，
            // 读档一律清零（与地面装备寿命读档重置同为「续玩不占便宜也不吃亏」口径外的一次
            // 明示例外：增益不跨存档，计数才是资产）
            bigPotions = nBigPotions; ragePotions = nRagePotions; shieldPotions = nShieldPotions
            rageT = 0f; shieldHp = 0
            gamblerStage = 0; eventAway = true
            applyCharacter()
            skillCdT = 0f; shieldT = 0f; burstT = 0f; contactTickT = 0f; petSkillCdT = 0f   // v4.16：宠物主动技 CD 开局/读档归零（同技能口径）
            pendingDrafts = nDrafts; eventTalents = null
            pendingDrafts = nDrafts; eventTalents = null
            // v2.9：连战间歇档保险——间歇态存档时奖励 draft 必然未结清（结清的瞬间已同步
            // 开下一轮、间歇标志随之清零），故间歇标志为真而 pendingDrafts 异常为 0 时补 1 次，
            // 读档回到「间歇未选奖励」态：draft 重开、选完才刷下一轮 Boss，不卡死不跳奖
            if (mode == MODE_RUSH && rushIntermission && pendingDrafts <= 0) pendingDrafts = 1
            if (mode == MODE_ARENA && arenaIntermission && pendingDrafts <= 0) pendingDrafts = 1   // v4.88 同口径
            dismissAlly(withFx = false)   // v3.5：盟友不入存档——读档后不在场，技能 CD 已在上方按现行口径重置为 0，可立即再召
        clearTurret()                 // v4.15：炮台不入存档——读档后不在场，CD 已重置可立即再部署
            petFloorSeen = -1; petAtkCd = 0f   // v4.6：宠物位置/CD 不入档——读档首帧瞬移到玩家身边
            meteors.clear(); flasks.clear(); abyssCircles.clear()   // v3.23：炼金瓶与陨星同口径（开局/读档清零）；v3.24 深渊法阵同口径
            projectiles.clear(); particles.clear(); floaters.clear(); coinFlies.clear(); windStreaks.clear()
            pendingProjectiles.clear(); clearEnemyProjectilesPending = false
            invulnT = 0.6f; rollT = 0f; rollCdT = 0f; calmT = 0f; shake = 0f
            pendingEvent = EV_NONE; eventWeapons = null; eventItem = null
            eventArmor = null; eventArmorSlot = -1
            merchantAway = false
            paused = false
            // v4.64：本局身份落定（快照含宠物随档恢复，不读全局 prefs 快照）
            runId = nRunId; runSnapshot = nRunSnapshot
            codexRunStart = nCodexRunStart; supplyRun = nSupplyRun
            elapsedBaseSec = nElapsedSec; elapsedKnown = nElapsedKnown
            if (nRunSnapshot != null) bindRunIdentity(nRunId, nRunSnapshot, nCodexRunStart)
            resetRunStats()   // v4.64：读档统一重置输出统计（防热切换串档）
            // v4.64：武器箱三选一待选恢复——保持暂停、重开原面板（候选原样）
            if (nChestWeapons != null) {
                for (w in nChestWeapons) w.type = convertWeaponTypeFor(character, w.type)   // v4.80 旧档候选转换
                eventWeapons = nChestWeapons; eventArmor = nChestArmor
                eventArmorSlot = nChestArmorSlot
                pendingEvent = EV_WEAPON_CHEST; paused = true
            }
            // v3.7：死因/高光不入存档——续玩局在此清零重计（MainActivity 复用同一 Game 实例，
            // 不清会把上一局的数串进续玩局）；用时从读档时刻重新起算（口径见字段注释）
            deathCause = ""; deathFloor = 0; lethalSource = ""; deathDmg = 0; lethalDmg = 0; takenByCat.fill(0); recentHits.clear()
            eliteKills = 0; bossKills = 0; chestsOpened = 0; potionsDrunk = 0; eventsUsed = 0
        combo = 0; comboT = 0f; maxCombo = 0   // v4.2：连击与高光计数同口径重置
        perfectDodges = 0; perfectDodgeThisRoll = false   // v4.58：完美闪避同口径重置
        comboMilestoneMask = 0; counterT = 0f   // v4.78 瞬时量同口径重置
        rollBufferT = 0f; skillBufferT = 0f; swapBufferT = 0f
            runStartMs = System.currentTimeMillis()
            state = STATE_PLAYING
            log.clear(); logCounts.clear()
            if (challengeFailedOnLoad) say("⏳ 挑战中途读档——按挑战失败结算，门已解锁、无奖励。")
            if (mode == MODE_RUSH) say("继续连战——第 $rushRound 轮。")
            else if (mode == MODE_ARENA) say("继续竞技场——第 $arenaWave 波。")
            else if (mode == MODE_WORLD) say(
                if (worldInCave) "继续探索——地窟第 $floor 层，楼梯通向原野。"
                else "继续探索——临渊原野 · 区域等级 $floor。")
            else say("继续冒险——地牢第 $floor 层。")
            true
        } catch (e: Exception) {
            floor = oldFloor
            difficulty = oldDifficulty
            trialActive = oldTrialActive
            trialNext = oldTrialNext
            floorMutation = oldMutation
            rushRound = oldRushRound   // v2.9：等效层借用恢复
            arenaWave = oldArenaWave   // v4.88：竞技场等效层借用恢复
            mode = oldMode   // v2.9：模式借用恢复
            ngLevel = oldNgLevel   // v3.3：NG 乘区借用恢复
            floorCurse = oldFloorCurse   // v3.16：诅咒乘区借用恢复
            contractId = oldContract   // v3.26：契约乘区借用恢复
            factorMask = oldFactorMask   // v4.67：因子借用恢复
            factorPointsSnap = oldFactorPoints   // v4.69：点数快照借用恢复
            runSeed = oldRunSeed   // v4.9：周规则借用恢复
            false
        }
    }

}

// ================= v1.8：叙事文案（逐字取自 STORY-NPC-DESIGN.md，不自行改写） =================

object StoryText {
    /** 开场导入（新局开始时逐屏展示，可跳过）。 */
    val INTRO_PAGES = arrayOf(
        "三十年前，临渊城外的地脉，裂开了一道口子。",
        "裂隙会学死人说话。\n学着学着，就学出了怪物。\n骑士团下去封口，团长霍恩留在第二十层，做了封印的锁。",
        "三十年过去，锁锈了。\n每年秋天，都有东西顺着废井，爬上地面。",
        "今年，轮到你下去。\n不是为了宝藏——\n是为了让上面的人，能睡个整觉。"
    )

    /** 职业开场白（索引 = 角色 0 骑士 / 1 游侠 / 2 法师 / 3 刺客 / 4 唤魂者 / 5 炼金术士 / 6 机械师（v4.15 补））。 */
    val CHAR_OPENING_LINES = arrayOf(
        "团长的徽记在发烫。他在下面——我接他回家。",
        "悬赏金够修三遍水渠了。怪物们，排好队。",
        "回声里藏着失传的星辰魔法。抄完书，顺便救个世。",
        "影子比剑快。团长，等我——我从暗处来。",
        "回声里有太多没回家的人。我听得见——团长也在其中。带路吧，亡者们。",
        "瓶子都灌满了。回声要是学我说话——先尝尝这瓶再说。团长，我来了。",
        "锁锈了就换锁，封印松了就加固。团长，工具箱我带齐了——下去检修。"
    )

    /**
     * 每层过场文案（索引 = 层号 - 1，共 20 层）。
     * v1.11 扩层调整：原第 5 层「锅」句随食人魔顺移到第 10 层；第 5 层补新句；
     * 原第 10 层终局句的意象移入第 20 层新句；11–20 层为 v1.11 续写（见设计稿文末）。
     */
    val FLOOR_LINES = arrayOf(
        "废井的风往上吹，像有人在下面叹气。（清掉房间的怪，才能开门前进）",
        "墙上钉着骑士团的旧哨牌，字还认得出。",
        "水声近了。营房沉了半截，炉灶上还摆着碗。",
        "军报写到一半，墨迹像昨天才干的。",
        "营房尽头有座塌了的哨塔。三十年前，他们就是从这儿开始，往下守的。",
        "从这里开始，墙上的字，都是冒险者留的了。",
        "怪物们长得越来越像人。别多看。",
        "回声变稠了——能听见自己的心跳，被学走。",
        "有军歌。很轻，从最下面飘上来。",
        "前面有火光，和一口很大的锅。",
        "伙房的火留在身后。风冷下来，墙上结了霜，霜里冻着旧脚印。",
        "水声没了。只剩冰层下边，像有什么在慢慢爬。",
        "回声学东西越来越快。刚才那句叹气，是你自己的。",
        "墙上的留言断在这一层。最后一句是：听见我说话，就跑。",
        "冷到深处，反而不冷了。黑，开始发亮。",
        "脚下的黑里有星点。裂隙的本体，离得不远了。",
        "死人的声音多起来了。它们在商量，用谁的嗓子迎你。",
        "霍恩的声音清楚了。他在数步子——数的是你的。",
        "最后一道门。门上是团长的字：换班的，你总算来了。",
        "封印之间。一个坐了三十年的人，在等你——最后一班岗，交到你手里。"
    )

    /**
     * v2.0：无尽模式 21 层起的深渊文案（按层轮换）。
     * 主线 20 句是写给「接霍恩回家」的收束叙事，21 层起再播会自相矛盾，故另备三句无指向的深渊独白。
     */
    val ABYSS_LINES = arrayOf(
        "裂隙没有尽头。越往下，回声叠得越厚。",
        "这里的墙已经不记得地面了。只有你的脚步声，还是新的。",
        "霍恩的声音早就听不见了。现在往下，是你自己的路。"
    )

    /** 取某层的过场文案：1–20 用 FLOOR_LINES，21 起轮换 ABYSS_LINES（无尽模式）。 */
    fun floorLine(floor: Int): String = when {
        floor in 1..FLOOR_LINES.size -> FLOOR_LINES[floor - 1]
        floor > FLOOR_LINES.size -> ABYSS_LINES[(floor - FLOOR_LINES.size - 1) % ABYSS_LINES.size]
        else -> FLOOR_LINES[0]
    }

    /** Boss 台词：索引 0=登场 1=半血 2=被击败 3=狂暴（v2.4 新增，与半血同点触发、排在其后）。 */
    val BOSS_LINES_OGRE = arrayOf(
        "闻到了……新鲜的肉。开饭——开饭了！",
        "疼！你们……和三十年前那帮人一样坏！",
        "锅……还在火上……别让汤，糊了……",
        "嗷——！疼！小的们都出来！把肉给俺撕碎！"
    )
    val BOSS_LINES_DEMON = arrayOf(
        "又是新面孔。孩子，回去吧——下面的东西，不该看。",
        "锁……在响。三十年了，它终于要断了。",
        "谢谢你。替我跟地面说一声：霍恩，站完最后一班岗了。",
        "……锁已经断了。那我，就不守了。回声——再借我一次。"
    )
    // v3.24：深渊守望者——裂隙在冰层之下睁开的第一只眼，替深渊「看守」往下走的人
    val BOSS_LINES_ABYSS = arrayOf(
        "上面的人把锁交给了霍恩……而我，替裂隙看着你们往下走的每一步。",
        "你的脚步声……和三十年前那批人，一模一样。",
        "守望者，倒下了一层……下面还有更深的黑。替我——看好它。",
        "好——那就让你看看，深渊是怎么扑过来的！"
    )

    fun bossLine(type: Int, stage: Int): String = when (type) {
        Game.M_OGRE -> BOSS_LINES_OGRE[stage]
        Game.M_DEMON -> BOSS_LINES_DEMON[stage]
        Game.M_ABYSS -> BOSS_LINES_ABYSS[stage]
        else -> ""
    }

    const val ENDING_TEXT = "裂隙合拢的那一刻，整个地牢安静了一瞬。\n" +
        "霍恩把团长徽记放进你手里，像交出一把值夜的钥匙。\n" +
        "「上面……还下雪吗？」\n" +
        "你上去的时候，天刚亮。\n" +
        "临渊城的人，第一次在秋天睡了个整觉。\n" +
        "——而地牢深处，炉火还亮着。有人替你们，守着下一道口子。"
    const val VICTORY_SUBTITLE = "「霍恩团长，站完最后一班岗。」"

    // ---- 铁匠 · 崔三娘 ----
    const val SMITH_FIRST_1 = "站住——先把家伙放下，我看看。……刃口都卷了，你就拿这个去见魔王？"
    const val SMITH_FIRST_2 = "我是崔三娘，骑士团军械官的女儿。这炉子烧了三十年，专给不要命的人磨刀。"
    const val SMITH_LORE_1 = "我爹给团长打了最后一副盔甲，就没上来。"
    const val SMITH_LORE_2 = "我守着炉子，等他们回来领。……三十年了，先等到你。"
    const val SMITH_FORGE_OK = "听这声儿——脆生。下一回，它替你说话。"
    const val SMITH_FORGE_FIRST = "我调的不只是刀，是你握刀的手。换了家伙，一样使。"
    const val SMITH_FORGE_POOR = "钱不够就去多砍两只。炉子不赊账——赊账的人，都没回来过。"
    // v4.65 营地名册台词（已相遇才显示；营地只读聚合，服务仍在局内）
    const val CAMP_SMITH = "炉子给你留着火。刀钝了、甲破了，下去找我——别拿命省钱。"
    const val CAMP_VETERAN = "营地的风比井底干净。坐会儿，听我把第七层的事再讲一遍。"
    const val CAMP_WATCHER = "我守的口子在下面，心却总往篝火边飘。你活着回来，就是好消息。"
    const val CAMP_HERBALIST = "药草晒在篝火边。缺药了下去找我，采药的委托也一直有效。"
    const val CAMP_STORYTELLER = "书摊摆好了。地牢里的事，讲一遍，就少一分怕。"
    const val SMITH_LEAVE = "去吧。刀钝了就回来——别拿命省钱。"
    const val SMITH_AGAIN = "又是你。活着就好——刀呢，给我看看。"
    const val SMITH_MAXED = "你那把家伙，现在比我爹打的还利。去吧，别在我这儿耗着。"
    // v3.9：洗点（属性点全退重分，100 金币；委托免费不适用）
    const val SMITH_RESPEC_OK = "洗好了。筋骨还是那副筋骨，怎么使，你重新说了算。这回——想清楚再点。"
    const val SMITH_RESPEC_NONE = "你身上还没点过属性，洗什么洗？先去升级，攒了点数再来。"
    // v3.11：武器进化台词（金币不足复用 SMITH_FORGE_POOR）
    const val SMITH_EVO_OK = "听见了吗？这声儿，跟刚才不一样了——它醒了。往后它替你说话，也替你记仇。好好使，别辱没了它。"
    const val SMITH_EVO_NOMOD = "改装都没装满，就想让它脱胎换骨？家伙得先吃饱，才蜕得动皮。把槽装满，再拿来给我看。"
    const val SMITH_EVO_DONE = "这把已经醒透了。醒过的家伙，不会再睡回去——也不用再醒第二回。"
    // v3.14：武器洗练台词（金币不足复用 SMITH_FORGE_POOR）
    const val SMITH_REFORGE_OK = "新纹路刻上了——词条这东西，七分天意三分手气。合不合用，你使两天就知道。"

    // ---- 前辈 · 罗安 ----
    const val VET_FIRST_1 = "嘘——先别踩那块砖。下面几间房，动静不对。"
    const val VET_FIRST_2 = "我叫罗安。十年前我也是这么走下去的。走到第七层，腿，留在了那儿。"
    const val VET_HEAL_OK = "绷带是旧了点，命是新的。坐会儿，别逞强。"
    const val VET_FULL_HP = "你这气色比我强。用不着，留着吧。"
    const val VET_POTION_OK = "我那份，用不上了。你替我，多走两层。"
    const val VET_POTION_FULL = "瓶子满啦？那拿钱，路上买命。"
    const val VET_LORE_1 = "第七层的怪，长得像人，喊起来也像人。"
    const val VET_LORE_2 = "记住——它们学的是死人的声音。别答话。"
    const val VET_DONE = "去吧。我在这儿坐会儿，听听上面的风。"
    val VET_IDLE = arrayOf(
        "今天井口的风是干的。好兆头，适合赶路。",
        "我数着呢。你是今年第十二个下去的。前十一个……回来仨。",
        "要是见到团长，替我问声好。就说——罗安的腿，不疼了。"
    )
    const val VET_MAP_1 = "这图，我画了十年。哪间房有楼梯的味儿，我都标了。"
    const val VET_MAP_2 = "拿去。别死。"

    // ---- 小妖精 · 咪噜 ----
    const val IMP_FIRST_1 = "别打别打！笼子是锁的，我是被关的！"
    const val IMP_FIRST_2 = "我叫咪噜。食人魔抓我来看仓库——它数金币数到八就睡着，我替它数了三年！"
    const val IMP_LORE_1 = "魔王？它夜里哼歌，哼得可难听了。还对着墙说『再守一年』。"
    const val IMP_LORE_2 = "我看它呀，比我还像被关的。"
    const val IMP_FREE = "自由啦！说好的一命换一命——我给你留了个好东西，挑一个！"
    const val IMP_BYE = "恩情还清！后会——最好无期，这地方我可不回来了。"

    // v1.13 支线任务文案（接取/交付；完成播报在 Game.completeQuest 的 say 里）
    const val VET_QUEST_OFFER = "这一层不太平。你替我清十二只怪——手脚利索点。清满了，药水自会进你的包，两瓶，不用回来找我。"
    const val VET_QUEST_ACCEPT = "去吧。数着点，十二只，一只别少。"
    const val VET_QUEST_DONE = "药收到了？……嗯。你的手脚，比三十年前那批人利索。团长当年，也是这么清路的。"
    const val SMITH_QUEST_OFFER = "帮我个忙：去清一间精英房——带紫气的那种。成了，下回开刃，我不收你钱。炉子闲着也是闲着，正好看看你的本事。"
    const val SMITH_QUEST_ACCEPT = "说定了。紫气的房，清干净了回来吱一声——不回来也行，我看你的刀刃就知道。"
    const val SMITH_QUEST_DONE = "精英房都清得动……行，我说话算话：下一次开刃，免费。情分记着，别死了浪费。"
    const val IMP_QUEST_OFFER = "再帮个忙嘛！这一层再开两个箱子给咪噜听——开箱的声音最好听啦！成了，咪噜把你的祝福续到最最下面，一直陪着你！"
    const val IMP_QUEST_DONE = "说好的报酬到账啦！咪噜从不赖账——赖账的妖精会被雷劈的，真的！"
    const val IMP_AGAIN = "恩人！仓库我熟——这个，顺的，不要钱。"
    const val IMP_SEEN_BEFORE = "又是你！上次你没救我！……算了，这次救，也行。"

    // ---- v3.27：守望者遗裔 · 岑望 ----
    // 守望者一族世代守裂隙口、记回声；第 15 层的深渊守望者是他祖辈的统领，
    // 如今只剩他一人游走各层，把每一层的动静记进一本听潮册。
    const val WATCHER_FIRST_1 = "脚步声……不对，这一层的回声里，多了一个活人。哦，是你啊——活人。"
    const val WATCHER_FIRST_2 = "我叫岑望。守望者一族，守裂隙、记回声——守到我这辈，就剩我一个了。你下去的每一层，我都听得见。"
    val WATCHER_IDLE = arrayOf(
        "这一层的回声很干净。干净的意思是——死的东西，还没学会说话。",
        "我祖辈说，裂隙那头也有人在听。所以我们说话，从不大声。",
        "你身上的动静，比上一层沉了些。好事——活人，就该越走越沉。"
    )
    const val WATCHER_LORE_1 = "第十五层那位，我得叫他一声老祖宗。守望者守了一千年的口子，最后是守的人，先变成了口子的一部分。"
    const val WATCHER_LORE_2 = "你要是碰见他——别留手。他要是还认得我，早就自己走回来了。"
    const val WATCHER_DONE = "去吧。你的脚步声，我记下了。哪天它断在哪一层，我会去把那一页，撕下来烧掉。"
    const val WATCHER_DIVINE_INTRO = "闭上眼。……听见了吗？潮水退的时候，石头会先响。我替你听这一层的石头——"
    const val WATCHER_DIVINE_USED = "这一层的石头，我已经听过了。再听，就该听出不该听的了。"
    // v3.27：岑望的委托文案（接取/交付；完成播报在 Game.completeQuest 的 say 里）
    const val WATCHER_HUNT_OFFER = "精英——带紫气的那些。它们死的时候，回声最响，响得不像话。你替我收两只回来，我把回声里沉着的好东西，捞一件给你。"
    const val WATCHER_HUNT_ACCEPT = "两只。一只都别多杀——多杀的，回声会变味。"
    const val WATCHER_HUNT_DONE = "两只的回声，我都记下了。你听——这一层，是不是安静了些？"
    const val WATCHER_TIDE_OFFER = "祭坛、泉水、井、赌摊……这一层的东西，个个都留着耳朵。你去跟它们打两回交道——回来告诉我，它们这一辈子，听没听见过潮声。"
    const val WATCHER_TIDE_ACCEPT = "去吧。跟它们说话的时候，记得压低声音。"
    const val WATCHER_TIDE_DONE = "听见了？它们啊，比魔王更早醒，也比魔王更怕黑。……金币收好，这是回声的价钱。"

    // ---- v3.0：事件房文案（祭坛 / 泉水 / 赌徒 · 老张） ----
    const val ALTAR_GREET = "石坛上刻着一行小字：『拿命换的，才作数。』坛心的火，自己燃着——它在等你伸手。"
    const val ALTAR_REFUSE = "你刚把手探过去，坛心的火『噗』地缩了回去——这点血，连它都看不上。先去把命养肥些。"
    val ALTAR_GIFT_LINES = arrayOf(
        "火焰猛地窜高，又落回去——你脑子里多了一页别人的人生。",   // 0 天赋三选一
        "坛底的石缝里哗啦啦滚出金币，像谁在下面数了三十年。",       // 1 金币
        "火焰里凝出一件小东西，落在你掌心，还带着余温。",         // 2 改装件
        "一层微光顺着你的武器爬上来——只这一层，趁热。"           // 3 本层祝福
    )
    const val ALTAR_USED = "坛心的火已经熄了，只剩一层冷灰。拿命换的东西，一层只换一次。"
    const val SPRING_GREET = "石缝里涌出一汪清泉，水声很小，像怕吵醒谁。喝一口，还是灌进瓶里——只能选一样，泉眼就这么大。"
    const val SPRING_DRINK_OK = "泉水凉得牙酸，可一股暖意顺着喉咙往下走，伤口都在发痒——是在长新肉。"
    const val SPRING_DRAW_OK = "你把药瓶一个个灌满、塞紧。泉眼的水位肉眼可见地矮了下去。"
    const val SPRING_USED = "泉水已经干涸，只剩一圈深色的湿痕。"
    const val GAMBLER_NAME = "老张"
    const val GAMBLER_GREET = "嘿，嘿嘿。下去的人我见得多了——活着上来的，个个都说自己运气好。坐，押一注？五十金币，赢了翻倍还多十个，输了……就当买个教训。"
    val GAMBLER_WIN_LINES = arrayOf(
        "啧，又让你蒙着了。拿好，一百一，一个子儿不少——老张的摊子，靠的就是个信字。",
        "行啊，手气在你那边。见好就收是聪明人，接着押是痛快人——你是哪种？"
    )
    val GAMBLER_LOSE_LINES = arrayOf(
        "哎哟，就差一点！我这骰子跟了我三十年，它就爱逗命苦的人。",
        "没了。别瞪我——地牢里输钱，总好过输命，对吧？"
    )
    const val GAMBLER_JACKPOT_LINE = "等、等等——这骰子……三十年了，头一回！大奖！老规矩：改装件、好武器，你挑一样，我老张绝不赖账！"
    const val GAMBLER_POOR = "五十金币都没有？……去去去，把命押在别处吧，别押我这儿。"
    const val GAMBLER_LEAVE = "三注押满，我也该挪窝了。记住——回头客，都是输光了才回头的。"
    const val GAMBLER_BYE = "慢走。骰子声送你——下一层，可没人陪你赌了。"

    // ---- v3.6：事件房第二批文案（许愿井 / 血之契约） ----
    const val WELL_GREET = "井口砌着一圈发亮的旧金币——都是前人许的愿。井水黑得看不见底，只有一点金光在深处晃，像谁在下面数钱。投一枚下去，井会自己看着办。"
    val WELL_RESULT_LINES = arrayOf(
        "井水忽然暖了，一股热流顺着指尖爬上来，伤口的疼淡了下去。",        // 0 治疗
        "『咕嘟』一声，一瓶药水从井底浮了上来，瓶塞上还沾着水珠。",          // 1 药水
        "金币在井里翻了个身——哗啦啦涌出来的，比你投进去的还多一倍！",      // 2 金币返还
        "金币打了个旋，沉了。井水黑着脸，什么也没说。",                    // 3 无事发生
        "井底叮的一声，浮上一件小东西，还带着水渍——是改装件。",            // 4 改装件
        "浮上来的药水瓶塞不进你的包——井水很懂事，把它换成了金币。"         // 5 药水满包折金
    )
    const val WELL_POOR = "愿望不赊账。"
    const val WELL_USED = "井水沉到了井底，只剩一圈湿漉漉的石壁。这一层的愿，许完了。"
    const val PACT_GREET = "石碑上没有碑文，只有一道道指甲刻的痕——每一道，都是一个签过约的人。碑面最下方空着一行，像在等你的名字。痕底还有一行小字：『回声不收利息，只收命。』"
    const val PACT_OK = "你把手按上去。碑面凉得刺骨，一道红痕顺着你的掌纹爬上石碑——约，成了。你觉得身上轻了一点，也空了一点。那些没回家的人，似乎在回声里替你让出了一页。"
    const val PACT_REFUSE = "红痕爬到一半，停住了。石碑似乎嫌你的命太薄——这点本钱，它不收。先把命养厚些再来。"
    const val PACT_USED = "石碑上你的那道红痕还在，微微发烫。签过的约，不签第二回。"

    // ---- v3.16：诅咒祭坛（黑石祭坛 · 紫焰，接受后转血红常燃） ----
    const val CURSE_GREET = "祭坛是黑的，火是紫的——凑近了，能听见火里有人在轻轻数数，数的全是人名。坛面刻着一行字：『回声说：这一层，疼归你，富归你。』"
    const val CURSE_OK = "你把手伸进紫火。火不烫，只冷——冷得指尖发木。再抽出来时，火焰已经转成了血一样的红。这一层的东西都醒了，也都更饿了。不过没关系——饿的，不只是它们。"
    const val CURSE_REFUSE = "你把手收了回来。紫火轻轻晃了晃，像一声叹息：『不急。疼和富，都在这儿等你。』"
    const val CURSE_USED = "血红的火焰常燃不熄。这一层的账已经记下了——疼归你，富，也归你。"

    // ---- v3.29：事件房第四批文案（守望者残影 / 残火熔炉 / 无名书记） ----
    const val REMNANT_GREET = "雾气在房中央凝成一个人形——披着守望者的旧甲，面孔是化不开的青雾。岑望说过，他的先祖还守在裂隙边上，一班岗站了三百年。你走近时，残影睁开眼，看了你很久，像在认人。"
    const val REMNANT_LISTEN_OK = "残影抬起手，指尖过处，墙影一层层淡下去。『这一层的路，』它说，声音像风过空塔，『我替你看着。』"
    const val REMNANT_TRIAL_OK = "残影把手一翻——一件小东西和一串金币落在你掌心，带着裂隙边的凉气。『拿着。』雾里走出两名守卫，甲叶无声。『守望者家的规矩：东西可以给，课，要考。』"
    const val REMNANT_USED = "雾散了。只有一层青灰落在地上，像谁站过很久，又刚刚离开。"
    const val FOUNDRY_GREET = "一座矮炉蹲在房中央，炉膛里的火是残的，却一直没熄——炉壁上刻着两行小字：『药能化火，火能淬刃。』『瓶中物进，铁中物出。』炉口微微张着，像在等投喂。"
    const val FOUNDRY_QUENCH_OK = "两瓶药水浇下去，火舌猛地窜高，又缓缓收回成一线金红。炉口吐出你的武器时，刃上多了一层新光。"
    const val FOUNDRY_TEMPER_OK = "药剂在炉膛里炸开一团彩烟，炉渣冷却后，扒出一件还带着余温的改装件。炉子这买卖，童叟无欺——大概。"
    const val FOUNDRY_NO_POTION = "炉火矮了矮，像在摇头：药水不够，这一淬，开不了。"
    const val FOUNDRY_MAXED = "炉火绕着你的武器转了一圈，又缩回去——这刃，它淬不动了。"
    const val FOUNDRY_NO_ELIXIR = "炉口空张着：没有药剂，渣里淘不出东西。"
    const val FOUNDRY_USED = "炉火熄成一堆温灰。残火只够淬一次——这是它的规矩，也是它的命。"
    const val SCRIBE_GREET = "一张小桌，一盏油灯，一个看不清脸的人坐在账本后面。『开局签的约，走到这儿，想改？』书记的笔尖悬在纸上，『我的账本，只认今朝。换约八十，撕约一百五；没约的——免费替你补一份，只是签哪份，我说了算。』"
    const val SCRIBE_DAILY = "书记翻了翻账本，摇头：『今日的局是定死的，全员同图——你的约，改不得。』"
    const val SCRIBE_SWAP_OK = "书记把旧约那一页划得满是墨杠，另起一行，笔走龙蛇。『新约即刻生效——不过账要说清：已经站在这一层的东西，不认新约；下一层起，全认。』"
    const val SCRIBE_TEAR_OK = "书记捏着那一页，对着油灯看了看，松了手。纸页打着旋儿烧没了。『干净了。这一局，你谁的约都不欠——谁的情，也都不承。』"
    const val SCRIBE_SIGN_OK = "书记替你翻开一页空白，蘸饱了墨：『哪一份？——我说了算。』笔尖落下，你的名字旁边，多了一行新字。"
    // v4.14：事件房第五批文案
    const val RIFT_GREET = "房中央悬着一道竖着的口子，边缘泛着紫光，里面是错位的走廊和倒着流的灰。裂隙不大，刚好够一个人侧身挤过去——对面是哪儿，没人说得准。"
    const val RIFT_ENTER_OK = "你侧身挤进裂隙，耳边全是碎玻璃似的脆响。落地时踉跄一步——已经是另一间房了。"
    const val RIFT_CALM_OK = "你退开两步，数着呼吸等心跳慢下来。裂隙在身后无声地合拢，像什么都没发生过。"
    const val RIFT_USED = "裂隙合拢了，只剩空气里一丝淡淡的紫，和耳鸣。"
    const val SACRIFICE_GREET = "一座黑石祭坛，坛面刻着秤的纹样，凹槽大小正好放一件装备。坛边小字：『铁换响，响换命——献什么，得什么。』"
    const val SACRIFICE_OK = "火焰没有颜色。装备在坛面上一点点化成光尘，飘起来的样子，像极了回声。"
    const val SACRIFICE_USED = "祭坛冷了。秤的纹样还亮着，只是这一层，它吃饱了。"
    const val CURSED_GREET = "一只黑铁宝箱蹲在房中央，箱盖上缠着咒文，缝里透出宝光。箱子在轻轻发抖——不是怕你，是里面的东西和守着它的东西，都在等你开盖。"
    const val CURSED_OPEN_OK = "箱盖弹开的瞬间，咒文顺着地面爬满整间房。宝物是你的了——代价，站在门口。"
    const val CURSED_USED = "空箱子敞着口，咒文黯了下去。这一课的学费，你已经交过了。"
    const val SCRIBE_POOR = "书记把笔搁下：『账上可以欠，墨钱不能欠。』"
    const val SCRIBE_USED = "账本合上了。书记和那张小桌都不见了，只剩油灯的一点余烟。"

    // ---- v4.63：NPC 扩充 + 背景故事收官 ----
    const val NG_OPENING_LINE = "井口的风还是那股风。只是这一次，你知道下面每一层，都有人在等你。"

    // ---- 药剂师 · 白芷 ----
    const val HERB_FIRST_1 = "别动——你靴子上沾的是蚀骨苔，踩进伤口要烂三天。……好了，刮干净了。"
    const val HERB_FIRST_2 = "我叫白芷，采药的。地牢里的药草比地面上烈十倍，毒也烈十倍——分不清的人，都成了药引子。"
    val HERB_IDLE = arrayOf(
        "这一层的药草长得急。急着长大的东西，药性都躁，用的时候悠着点。",
        "你包里的材料要是堆着占地方，卖我。我这儿明码标价，不坑活人。",
        "狂暴药剂不是酒，喝之前想清楚——心跳太快的人，我不卖第二瓶。"
    )
    const val HERB_LORE_1 = "我师父是骑士团的军医。三十年前他下去，就没上来——药箱倒是漂上来了，里面全是空瓶。"
    const val HERB_LORE_2 = "我采的每一株药，都是替他把没用完的方子，接着用完。你活着，就是方子有效。"
    const val HERB_DONE = "去吧。伤口别沾水，药别乱吃——这两句，比什么药都管用。"
    const val HERB_QUEST_OFFER = "帮我采药：这一趟累计采到七株药草，算你出师。成了，我配一瓶大药水给你，再退你一株留苗。"
    const val HERB_QUEST_ACCEPT = "七株。认准三叶带银边的，别把蚀骨苔当宝贝。"
    const val HERB_QUEST_DONE = "七株，一株不少。……手稳，心也稳。这瓶大药水，你配得上。"
    const val HERB_POOR = "钱不够。药不赊账——赊出去的药，十有八九要不回来，人也一样。"
    const val HERB_SOLD_OUT = "这一瓶卖完了。药要现配现卖，隔夜的，我不卖给活人。"
    const val HERB_FULL = "你包里都塞满了。药再多，带不走也是白搭。"

    // ---- 说书人 · 陆九章 ----
    const val STORY_FIRST_1 = "且住——这一段，正讲到要紧处。……哦，是活人。那坐下，听我把这段讲完。"
    const val STORY_FIRST_2 = "在下陆九章，说书的。地面上没人听地牢的故事了，我就下来，讲给地牢听。它听得懂——它什么都学得会。"
    val STORY_IDLE = arrayOf(
        "昨儿夜里，墙那头有人学我说话。学得挺像，就是少了醒木那一下。",
        "故事这东西，讲一遍少一遍，听一遍多一遍。所以我不怕讲，你也别怕听。",
        "你下去的每一层，我都编进了书里。编到哪一回，就看你走到哪一层。"
    )
    const val STORY_LORE_1 = "我这本书，写了二十年，写的是三十年前那支骑士团。写到团长留在第二十层，就再也写不下去了。"
    const val STORY_LORE_2 = "结尾不在我手里。在你手里——你把人接上来，我这本书，才算有个收场。"
    const val STORY_DONE = "去吧。下一回，咱们下层再讲——只要你还活着，这书就断不了。"
    const val STORY_QUEST_OFFER = "续章：你替我清五间房——清一间，我续一页。五间清完，这一章就立得住。酬劳八十金币，童叟无欺。"
    const val STORY_QUEST_ACCEPT = "五间房。打得热闹些，我写起来也热闹。"
    const val STORY_QUEST_DONE = "五间，全清了。这一章我写完了——你的名字，在头一行。"
    const val STORY_LISTEN_DONE = "这一层的故事讲完了。再讲，就该讲到你头上了——留着下层听。"

    /** v4.63：层段问候（纯函数）：kind = NPC_*，floor 分浅/中/深/终局/无尽五段。 */
    fun floorBandGreeting(kind: Int, floor: Int): String {
        val band = when {
            floor <= 5 -> 0
            floor <= 14 -> 1
            floor <= 19 -> 2
            floor == 20 -> 3
            else -> 4
        }
        val lines = when (kind) {
            Game.NPC_SMITH -> arrayOf(
                "浅层也别大意，刃口卷了照样要命。",
                "走到这儿了？行，刀给我，我看看豁口。",
                "深层的怪骨头硬，你这家伙，得再利三分。",
                "最后一层了。……把团长带回来，炉子我给你留着火。",
                "无尽的下面没有炉子。刀钝了，就回我这儿来。")
            Game.NPC_VETERAN -> arrayOf(
                "浅层风大，站稳了再走。",
                "中层的怪开始学人说话了。别答话，记住了？",
                "再往下，我当年没走过。路，得你自己探了。",
                "团长就在下面。替我跟他说，罗安的腿，不疼了。",
                "还往下走？你这股劲，比我当年强。")
            Game.NPC_WATCHER -> arrayOf(
                "浅层的回声薄，听得清你的脚步。",
                "中层的回声开始学你了。说话，记得压低。",
                "深层的潮声近了。老祖宗，也近了。",
                "封印之间就在下面。锁响了一夜——它知道你要来。",
                "无尽的回声没有潮汐。只有你，还在往下走。")
            Game.NPC_HERBALIST -> arrayOf(
                "浅层的药草嫩，药性温和，正好练手。",
                "中层的药草开始带毒了。采的时候，戴手套。",
                "深层的药，一株顶地面十株。毒，也顶十株。",
                "最后一层了。把这瓶药带好——团长兴许用得上。",
                "无尽下面也有药。只是采药的人，越来越少了。")
            else -> arrayOf(
                "浅层的故事短，三句就讲完。往下，才是长篇。",
                "中层的故事开始吓人了。听书的人，胆子都得大些。",
                "深层的故事，我讲的时候都得压低声音。",
                "最后一回了。这一回的主角，是你。",
                "无尽的故事没有结尾。讲书的人，只能一直讲下去。")
        }
        return lines[band]
    }

    /** v4.63：角色专属一句（纯函数）：铁匠/罗安/岑望 × 7 角色，初见时拼在介绍之后。 */
    fun charLine(kind: Int, character: Int): String {
        val c = character.coerceIn(0, 6)
        return when (kind) {
            Game.NPC_SMITH -> arrayOf(
                "骑士的徽记……我爹打的。我认得这道纹。",
                "游侠的弓弦该换了。别等断了再来找我。",
                "法师也下地牢？把袍子扎紧，别燎着。",
                "刺客的匕首要薄刃。你的，磨得还行。",
                "唤魂者的家伙沾阴气。磨之前，我得先洗手。",
                "炼金术士的瓶子离炉子远点。炸了算你的。",
                "机械师？正好，我这炉子的风箱，正缺个懂行的人看。")[c]
            Game.NPC_VETERAN -> arrayOf(
                "骑士……三十年前，下去的也都是骑士。",
                "游侠眼力好。中层的陷阱，你先看。",
                "法师的记性好。墙上的字，你替大伙记着。",
                "刺客走暗处。第七层那种地方，正适合你。",
                "唤魂者听得见亡者。……他们，有没有提过我？",
                "炼金术士的药，比我的绷带管用。省着点使。",
                "机械师的手稳。哨塔的机关，你兴许修得好。")[c]
            Game.NPC_WATCHER -> arrayOf(
                "骑士的脚步最沉。回声学不来这个。",
                "游侠的脚步轻。轻得像一句没说完的话。",
                "法师身上有星辰的回声。裂隙，喜欢这个味道。",
                "刺客的脚步是断的。回声拼了半天，没拼全。",
                "唤魂者的回声最吵——亡者都在替你说话。",
                "炼金术士的瓶子里，有回声在冒泡。",
                "机械师的工具箱叮当响。回声学得最像这个。")[c]
            else -> ""
        }
    }

    /** v4.63：里程碑层间叙事（纯函数）：非里程碑层返回 null，不打扰普通下楼。 */
    fun milestoneLine(floor: Int): String? = when (floor) {
        9 -> "军歌声近了。明天，就是伙房那一层。"
        10 -> "锅的香气飘满了走廊。食人魔在等开饭——等的是你。"
        11 -> "伙房的火留在身后。接下来，是冰和更深的黑。"
        15 -> "冰层之下，有什么睁开了眼。深渊守望者，在等你。"
        19 -> "最后一道门就在下面。门上是团长的字。"
        20 -> "封印之间。三十年的岗，今夜交班。"
        30 -> "三十层了。地面上的故事，早讲不到这儿了。"
        40 -> "四十层。回声叠得太厚，连你的名字都快听不清了。"
        50 -> "五十层。往下每一步，都是没人走过的路。"
        else -> null
    }

    /** v4.63：结局故人回响（纯函数）：按本局相遇名单拼一句，最多提两位，防文本膨胀。 */
    fun endingEcho(metNames: List<String>): String = when {
        metNames.isEmpty() -> "地牢深处，炉火还亮着。"
        metNames.size == 1 -> "地牢深处，${metNames[0]}还守着那一层。有人替你们，守着下一道口子。"
        else -> "地牢深处，${metNames[0]}和${metNames[1]}还守着各自的那一层。有人替你们，守着下一道口子。"
    }

    // ---- v4.63：故人志（图鉴 lore 页文案唯一源；解锁口径在 MainActivity）----
    val LORE_TITLES = arrayOf(
        "临渊城与废井", "三十年前的封印", "团长霍恩", "铁匠 · 崔三娘",
        "前辈 · 罗安", "小妖精 · 咪噜", "守望者 · 岑望", "药剂师 · 白芷",
        "说书人 · 陆九章", "食人魔 · 伙夫", "深渊守望者", "陆九章的残卷 · 上",
        "陆九章的残卷 · 中", "陆九章的残卷 · 下", "最后一班岗", "无尽深渊")
    val LORE_BODIES = arrayOf(
        "临渊城建在地脉的口子上。城外的废井，深不见底——每年秋天，都有东西顺着井壁爬上来。城里人把井口封了三层铁栅，还是睡不踏实。",
        "三十年前地脉裂开，裂隙学死人说话，学出了怪物。骑士团整团下去封口，只回来一半。团长霍恩留在第二十层，以身为锁。",
        "霍恩，骑士团团长。他的徽记在骑士手里发烫——锁锈了三十年，他在下面，也等了三十年。回声把他同化成了魔王，可他夜里还哼着军歌。",
        "崔三娘，骑士团军械官的女儿。她爹给团长打了最后一副盔甲，就没上来。她守着炉子三十年，等人回来领——先等到了你。",
        "罗安，十年前下到第七层，腿留在了那儿。他画了十年的旧地图，标着哪间房有楼梯的味儿。他的委托和药水，是浅层最实在的照应。",
        "咪噜，替食人魔数金币的小妖精，数到八就睡着的那种。她说魔王比她还像被关的——这话，只有她敢说。",
        "岑望，守望者一族的末裔。守望者守裂隙、记回声，守到他这辈只剩一人。他有一本听潮册，记着每一层的动静，也记着你的脚步声。",
        "白芷，采药人，师父是骑士团的军医。她采的每一株药，都是替师父把没用完的方子接着用完。她卖的药明码标价，不坑活人。",
        "陆九章，说书人。地面上没人听地牢的故事，他就下来讲给地牢听。他那本书写了二十年，结尾不在他手里——在你手里。",
        "镇守第十层的食人魔，三十年前是骑士团的伙夫。锅还在火上，汤别糊了——这是他最后记得的事。",
        "第十五层的深渊守望者，裂隙在冰层之下睁开的第一只眼。岑望得叫他一声老祖宗：守口子的人，最后成了口子的一部分。",
        "残卷上：骑士团下井那日，临渊城下了一场雪。团长说，回来的时候，要吃一碗热汤面。说书人把这句，写在了第一页。",
        "残卷中：第七层的怪学人说话，学的是死人的声音。罗安的腿，就是在那一层，听信了一句假话。",
        "残卷下：守望者一族守了一千年的口子。最后一页只有半句——「锁会锈，人不会。只要还有人往下走——」后面，是空白。",
        "裂隙合拢，霍恩交出徽记，像交出一把值夜的钥匙。临渊城的人，第一次在秋天睡了个整觉。最后一班岗，站完了。",
        "二十层之下没有封印，只有裂隙的本体和叠厚的回声。往下走的人，走的是自己的路——故事，也从这儿开始没人讲过。")
    val LORE_HINTS = arrayOf(
        "开局即解锁", "与铁匠崔三娘相遇后解锁", "到达第 20 层后解锁", "与崔三娘相遇后解锁",
        "与罗安相遇后解锁", "与咪噜相遇后解锁", "与岑望相遇后解锁", "与白芷相遇后解锁",
        "与陆九章相遇后解锁", "遭遇食人魔后解锁", "遭遇深渊守望者后解锁", "听陆九章讲书解锁",
        "再听陆九章讲书解锁", "第三次听陆九章讲书解锁", "主线通关后解锁", "无尽到达第 30 层后解锁")
}


/**
 * v4.12：存档码导出/导入编解码（纯逻辑，无 Android 依赖，JVM 可测）。
 *
 * 打包范围 = SharedPreferences("dungeon") 全部键（局内存档 run_v4/_bak、meta 残响/
 * 宠物/皮肤、名人堂、成就、图鉴、战绩、设置），只排除瞬时键 [EXCLUDE]
 * （run_v4_tmp 是原子写临时键、crash_unread 是崩溃提示标记，迁移无意义）。
 * 格式：明文行表（首行版本号，其后 key<TAB>类型<TAB>值，键排序保证确定性）
 * → gzip → Base64，成品 = "DCSAVE<版本>.<base64>.<明文 CRC32 十六进制>"。
 * 导入校验全在落盘之前：前缀/版本（高于本机拒绝）/Base64/gzip（限膨胀体积防
 * zip 炸弹）/CRC/行格式/已知键类型，任一不过整体返回 null，调用方不动现有数据；
 * 未知键跳过（同版本前向兼容），已知键类型不符视为篡改整体拒绝——SharedPreferences
 * 类型错配要等读取时才抛 ClassCastException，不在导入口拦住会埋下启动崩溃。
 */
/**
 * v4.20：日志播报合并（纯逻辑，JVM 可测）。连续同模板播报（文案仅数字不同，
 * 如「+5 金币」「能量 +12」、或完全相同如「生命已满」）合并为一条并计数 ×N，
 * 显示最新一条的数值；不同类播报照常顶替，只保留最新 2 条（旧口径不变）。
 * 名称不同的播报（天赋名/改装名不同）模板不同、永不合并，不吞重要信息。
 */
object LogMerge {
    const val MAX_LINES = 2

    /** 模板键：数字串归一为 #（含小数点后的数字段各自归一）。 */
    fun key(msg: String): String {
        val sb = StringBuilder(msg.length)
        var inDigits = false
        for (ch in msg) {
            if (ch.isDigit()) {
                if (!inDigits) { sb.append('#'); inDigits = true }
            } else {
                sb.append(ch); inDigits = false
            }
        }
        return sb.toString()
    }

    /** 把一条播报压入 log（新到旧序）+ 等长计数表；返回是否发生了合并。 */
    fun push(log: ArrayList<String>, counts: ArrayList<Int>, msg: String): Boolean {
        if (msg.isBlank()) return false
        // 计数表与 log 等长对齐（外部 clear 只清 log 时在此自愈）
        while (counts.size < log.size) counts.add(1)
        while (counts.size > log.size) counts.removeAt(counts.size - 1)
        if (log.isNotEmpty() && key(stripCount(log[0])) == key(msg)) {
            counts[0] += 1
            log[0] = "$msg ×${counts[0]}"
            return true
        }
        log.add(0, msg)
        counts.add(0, 1)
        while (log.size > MAX_LINES) {
            log.removeAt(log.size - 1)
            counts.removeAt(counts.size - 1)
        }
        return false
    }

    /** 去掉合并计数后缀再算模板键（「+5 金币 ×3」→「+5 金币」）。 */
    private fun stripCount(s: String): String {
        val i = s.lastIndexOf(" ×")
        if (i <= 0) return s
        val tail = s.substring(i + 2)
        return if (tail.isNotEmpty() && tail.all { it.isDigit() }) s.substring(0, i) else s
    }
}

object SaveCode {
    const val VERSION = 1
    private const val PREFIX = "DCSAVE"
    private const val MAX_PLAIN_BYTES = 4 * 1024 * 1024
    // v4.64：tmp 槽键由 SaveLogic.slotKeys 枚举（导出时 MainActivity 先按
    // chooseLoad 把最新有效值提升进主档口径，见 exportSaveCode）；此处只排除崩溃标记。
    val EXCLUDE = setOf("crash_unread")
    /** v4.64：全部局内槽键（7 槽主/备/tmp + 旧单槽三键 + orphan 留底），与
     *  SaveLogic.slotKeys 同源枚举——类型表与未知键判定共用，防再漏登记。 */
    val RUN_KEYS: Set<String> = buildSet {
        for (slot in 0 until SaveLogic.SLOT_COUNT) {
            val (m, b, t) = SaveLogic.slotKeys(slot); add(m); add(b); add(t)
        }
        add(SaveLogic.LEGACY_KEYS.first); add(SaveLogic.LEGACY_KEYS.second)
        add(SaveLogic.LEGACY_KEYS.third); add(SaveLogic.LEGACY_ORPHAN_KEY)
    }
    /** v4.64：解码结果——entries 为可落盘表；unknownRunKeys 非空 = 码里有本版
     *  不认识的局内槽键（如未来新槽），导入必须中止覆盖（宁可拒绝不可清档）。 */
    data class DecodeResult(val entries: Map<String, Any>, val unknownRunKeys: List<String>)

    // 已知键类型表（审计自全仓 get/put 调用点；新加 prefs 键须同步登记，
    // 未登记者导出照带、导入被跳过——宁可漏带新键，不可类型错配崩启动）
    private val STRING_KEYS = setOf(
        "meta_run_snapshot", "meta_run_id", "meta_paid_run_id", "daily_streak_last",
        "meta_paid_keys", "tower_board", "arena_board") + RUN_KEYS
    private val LONG_KEYS = setOf("codex_talent")
    private val BOOL_KEYS = setOf(
        "imp_met", "pet_on", "pet_evo_unlocked", "sfx_on", "music_on",
        "stats_seeded_v34", "ctl_reduce_shake", "ctl_hit_feel", "ctl_cb_palette",
        "ctl_ui_anim", "ctl_guide_on", "ctl_input_diag", "ctl_objective_on",
        "ctl_reduce_flash", "supply_run_active", "v460_diff_notice",
        "story_prologue_seen")
    private val FLOAT_KEYS = setOf(
        "hud_opacity", "ctl_opacity", "ctl_scale",
        "ctl_joy_dx", "ctl_joy_dy", "ctl_btn_dx", "ctl_btn_dy")
    private val INT_KEYS = setOf(
        "abyss_deepest", "abyss_kills", "ach_chars", "ach_events_total",
        "ach_kills_total", "ach_reward_mask", "ach_trials_total", "ach_wins_total",
        "char", "daily_clears_total", "daily_streak", "difficulty",
        "endless_deepest", "endless_kills", "meta_shards", "mode", "music_vol",
        "ng", "ng_max_unlocked", "pet_atk_lv", "pet_branch", "pet_evo_form", "pet_pick_lv",
        "rec_deepest", "rec_kills", "rush_best_kills", "rush_best_round",
        "arena_best_wave", "arena_best_kills",
        "sfx_vol", "stats_abyss_runs", "stats_abyss_shards",
        "stats_daily_best_floor", "stats_daily_best_kills", "stats_deaths",
        "stats_floors", "stats_gold", "stats_runs", "stats_shards",
        "stats_weekly_best_floor", "stats_weekly_best_kills",
        "weekly_clears_total", "wins", "ctl_perf_mode", "lore_mask",
        "codex_claim_mask", "codex_run_start", "early_death_streak",
        "ctl_guide_mask", "ctl_joy_dz_tier", "ctl_tip_mask",
        "ctl_font_tier", "ctl_haptic_tier",
        "codex_mon", "codex_wp", "codex_set", "codex_mod", "codex_evo_wp")

    /** 已知键期望类型（i/l/b/f/s），未知键返回 null。精确键先于前缀规则
     *  （ach_chars 是 Int、ach_<日期> 是 String，顺序不可换）。 */
    fun expectedType(key: String): Char? = when {
        key in STRING_KEYS -> 's'
        key in LONG_KEYS -> 'l'
        key in BOOL_KEYS -> 'b'
        key in FLOAT_KEYS -> 'f'
        key in INT_KEYS -> 'i'
        key.startsWith("hof_") || key.startsWith("ach_") ||
            key.startsWith("char_stat_") || key.startsWith("daily_history_") ||
            key.startsWith("daily_target_") -> 's'
        key.startsWith("npc_met_") -> 'b'
        key.startsWith("meta_lv_") || key.startsWith("wp_mastery_") || key.startsWith("skin_sel_") ||
            key.startsWith("skin_unlocked_") || key.startsWith("daily_best_") ||
            key.startsWith("rec_deepest_") || key.startsWith("rec_kills_") ||
            key.startsWith("wins_") || key.startsWith("weekly_best_") ||
            key.startsWith("codex_") -> 'i'
        else -> null
    }

    private fun escape(s: String): String = s.replace("\\", "\\\\")
        .replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun unescape(s: String): String? {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\') { sb.append(c); i++; continue }
            if (i + 1 >= s.length) return null
            when (s[i + 1]) {
                '\\' -> sb.append('\\')
                't' -> sb.append('\t')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                else -> return null
            }
            i += 2
        }
        return sb.toString()
    }

    /** 编码：entries 为 prefs.all 原样（值只可能是 Int/Long/Boolean/Float/String）。 */
    fun encode(entries: Map<String, Any?>): String {
        val sb = StringBuilder()
        sb.append(VERSION).append('\n')
        for ((k, v) in entries.toSortedMap()) {
            if (k in EXCLUDE || v == null) continue
            val (t, s) = when (v) {
                is Int -> 'i' to v.toString()
                is Long -> 'l' to v.toString()
                is Boolean -> 'b' to if (v) "1" else "0"
                is Float -> 'f' to v.toString()
                is String -> 's' to escape(v)
                else -> continue
            }
            sb.append(k).append('\t').append(t).append('\t').append(s).append('\n')
        }
        val plain = sb.toString().toByteArray(Charsets.UTF_8)
        val crc = java.util.zip.CRC32().apply { update(plain) }.value
        val gz = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gz).use { it.write(plain) }
        val b64 = java.util.Base64.getEncoder().encodeToString(gz.toByteArray())
        return "$PREFIX$VERSION.$b64.${crc.toString(16).padStart(8, '0')}"
    }

    /**
     * 解码+全量校验：成功返回可直接落盘的键值表（未知键已跳过），
     * 任一校验失败返回 null。粘贴容错：忽略全部空白（聊天软件折行）。
     */
    fun decode(code: String): Map<String, Any>? = decodeFull(code)?.entries

    /** v4.64：全量解码——未知局内键（run_v4* 不在 RUN_KEYS）记入
     *  unknownRunKeys 而非静默跳过，导入方据此中止覆盖；其余未知键仍跳过
     *  （新版小键不毁旧版导入），已知键类型不符仍整码拒绝。 */
    fun decodeFull(code: String): DecodeResult? {
        val s = code.filter { !it.isWhitespace() }
        val parts = s.split(".")
        if (parts.size != 3) return null
        if (!parts[0].startsWith(PREFIX)) return null
        val ver = parts[0].removePrefix(PREFIX).toIntOrNull() ?: return null
        if (ver !in 1..VERSION) return null   // 版本过新（或为 0）拒绝，不猜格式
        val gzBytes = try {
            java.util.Base64.getDecoder().decode(parts[1])
        } catch (e: Exception) { return null }
        val plain = try {
            val out = java.io.ByteArrayOutputStream()
            java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(gzBytes)).use { ins ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_PLAIN_BYTES) return null
                }
            }
            out.toByteArray()
        } catch (e: Exception) { return null }
        val crc = java.util.zip.CRC32().apply { update(plain) }.value
        if (crc.toString(16).padStart(8, '0') != parts[2].lowercase()) return null
        val lines = plain.toString(Charsets.UTF_8).split("\n")
        if (lines.isEmpty() || lines[0].toIntOrNull() != ver) return null
        val result = LinkedHashMap<String, Any>()
        val unknownRun = ArrayList<String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val f = line.split("\t", limit = 3)
            if (f.size != 3 || f[1].length != 1) return null
            val (key, type, raw) = Triple(f[0], f[1][0], f[2])
            if (key.isEmpty() || key in EXCLUDE) return null
            val expected = expectedType(key)
            if (expected == null) {
                if (key.startsWith("run_v4")) unknownRun.add(key)   // v4.64 未知局内键不静默丢
                continue
            }
            if (type != expected) return null              // 已知键类型不符 = 篡改
            val value: Any = when (type) {
                'i' -> raw.toIntOrNull() ?: return null
                'l' -> raw.toLongOrNull() ?: return null
                'b' -> when (raw) { "1" -> true; "0" -> false; else -> return null }
                'f' -> raw.toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
                's' -> unescape(raw) ?: return null
                else -> return null
            }
            if (result.put(key, value) != null) return null   // 重复键 = 篡改
        }
        return DecodeResult(result, unknownRun)
    }
}

/**
 * v4.12：性能自适应档位（纯逻辑，JVM 可测）。
 *
 * 三档只压表现层：粒子并发上限（spawnParticle 裁最旧、每颗 4 次战斗流抽取
 * 次数恒定）、飘字并发上限（生成不抽 RNG）、Fx 序列帧并发、震幅乘数
 * （GameView 渲染侧）。数值结算与双流 RNG 抽取一概不碰，每日/每周同种子
 * 确定性与档位无关。Governor 以帧时 EMA + 持续时长双门槛升降档（滞回防抖）。
 * v4.27：门槛按显示刷新率归一——降档 max(22ms, vsync×1.35)、升档 vsync×1.05
 * （60Hz 时 22.5/17.5ms 与旧口径等效；15Hz 云机 vsync 66.7ms 不再误降省电，
 * 30Hz 正常帧 33.3ms 不降）。刷新率取不到按 60Hz。
 * 单帧 >250ms 视为切后台/卡顿尖峰直接忽略，不污染 EMA。
 */
object Perf {
    const val TIER_SMOOTH = 0
    const val TIER_BALANCED = 1
    const val TIER_SAVER = 2
    val TIER_NAMES = arrayOf("流畅", "均衡", "省电")
    /** 设置手动档：0 自动 / 1 流畅 / 2 均衡 / 3 省电（prefs ctl_perf_mode）。 */
    val MODE_NAMES = arrayOf("自动", "流畅", "均衡", "省电")

    // v4.34 省电落差收敛：均衡/省电上限整体上抬（绘制侧分配清零+暂停降频
    // 省下的帧时预算还给表现），省电粒子 65→90、飘字 24→32、Fx 10→12、
    // 震幅 0.45→0.55；仍与流畅档拉开梯度，数值/RNG 口径不变。
    fun particleCap(tier: Int): Int = when (tier) { 0 -> 260; 1 -> 160; else -> 90 }
    fun floaterCap(tier: Int): Int = when (tier) { 0 -> 64; 1 -> 48; else -> 32 }
    fun fxCap(tier: Int): Int = when (tier) { 0 -> 24; 1 -> 18; else -> 12 }
    fun shakeMul(tier: Int): Float = when (tier) { 0 -> 1f; 1 -> 0.8f; else -> 0.55f }

    /**
     * v4.20：界面过渡动效总判定（纯函数）——设置开关关、或有效档位为省电档时
     * 全部 UI 动效（面板过渡/draft 错峰/评级揭晓）直接静态呈现；流畅/均衡档
     * 且开关开才播。手动省电与自动降到省电同口径（都看有效档位 tier）。
     */
    fun uiAnimEnabled(animOn: Boolean, tier: Int): Boolean =
        animOn && tier < TIER_SAVER

    class Governor(refreshRateHz: Float = 60f) {
        var tier = TIER_SMOOTH
            private set
        /** 显示刷新率（Hz）；GameView 从 display.refreshRate 写入，取不到保持 60。 */
        var refreshRateHz: Float = if (refreshRateHz.isFinite() && refreshRateHz > 0f) refreshRateHz else 60f
            set(v) {
                val nv = if (v.isFinite() && v > 0f) v else 60f
                // v4.34：刷新率切换（120↔60 等）时清滞回计时+EMA 归位到新 vsync，
                // 不让旧刷新率下攒的 slow/fast 时长在新门槛下误触发升降档。
                if (kotlin.math.abs(nv - field) > 1f) {
                    slowT = 0f; fastT = 0f; emaMs = 1000f / nv
                }
                field = nv
            }
        /** 降档门槛：max(22ms, vsync×1.35)——真掉帧才降，低刷屏正常帧不误判。 */
        val downMs: Float get() = maxOf(22f, 1000f / refreshRateHz * 1.35f)
        /** 升档门槛：max(vsync×1.05, 17.5ms)。v4.34 修复高刷陷阱：120Hz 旧门槛
         *  8.75ms 要求跑满 120fps 才升档，稳定 60fps 的机器一旦降到省电永不升回；
         *  稳定 ≥57fps 即证明有余量，17.5ms 地板与 60Hz 口径一致，滞回带 17.5–22 不变。 */
        val upMs: Float get() = maxOf(1000f / refreshRateHz * 1.05f, 17.5f)
        private var emaMs = 16.7f
        private var slowT = 0f
        private var fastT = 0f
        // v4.34 审查修复轮：升档冷却——降档后 10s 内不升，防边界机器
        // 在 17.5ms 地板附近升降横跳（五模型共识风险）；降档不受冷却限制。
        private var clockSec = 0f
        private var lastDownSec = -100f

        /** 喂一帧真实帧时（毫秒），返回当前档位。 */
        fun onFrame(dtMs: Float): Int {
            // v4.34：NaN/Inf 直接忽略——旧版 NaN 会毒化 EMA（之后所有比较恒假、永不升降档）
            if (!dtMs.isFinite() || dtMs <= 0f || dtMs > 250f) return tier
            emaMs += (dtMs - emaMs) * 0.05f
            val dt = dtMs / 1000f
            clockSec += dt
            when {
                emaMs > downMs -> { slowT += dt; fastT = 0f }
                emaMs < upMs -> { fastT += dt; slowT = 0f }
                else -> { slowT = 0f; fastT = 0f }
            }
            if (slowT >= 2f && tier < TIER_SAVER) {
                tier++; slowT = 0f; fastT = 0f; lastDownSec = clockSec
            } else if (fastT >= 5f && tier > TIER_SMOOTH &&
                clockSec - lastDownSec >= 10f) {
                tier--; slowT = 0f; fastT = 0f
            }
            return tier
        }
    }
}

/**
 * v4.59 HUD 签名混合器（纯逻辑，MainActivity refreshHud 用）：FNV-1a 64 位逐字段混入。
 * 签名必须覆盖 HUD 全部已显示字段——漏字段 = 该字段变化时签名不变、显示滞留到
 * 300 帧强制刷新（约 5 秒）。单线程 UI 调用，begin/mix/value 三步。
 */
object HudSig {
    private var sig = 0L
    fun begin() { sig = 1469598103934665603L }
    fun mix(v: Long) { sig = (sig xor v) * 1099511628211L }
    fun mix(v: Int) = mix(v.toLong())
    fun mix(v: Boolean) = mix(if (v) 1L else 0L)
    fun mixAll(values: List<Int>) { mix(values.size); for (v in values) mix(v) }
    fun value(): Long = sig
}

/**
 * v4.21：地图 UI 几何收口（纯函数，GameView 绘制与 ControlsView 点按共用同一份，
 * 避免「画的位置」与「点的热区」两处公式漂移；仿 Perf/LogMerge 纯逻辑先例，
 * 不碰生成/战斗/存档）。
 * v4.30 地图 P0（五模型第 12 轮共识）：单一符号源 MapSymbol——小地图、大地图、
 * 图例全部同源生成，根除「试」等字形在图上出现却不在图例里的不一致；图例动态化
 * 只列本层已实际画出的符号（未探索不泄露）；大地图按已探索包围盒居中放大；
 * 走廊已探索实线/未探索虚线；玩家白芯深描边最后绘制。
 */
object MapUi {
    const val CELL_DP = 24f        // 小地图单房格边长（dp）
    const val PAD_DP = 9f   // v4.32 标记离框更远（评审团贴边）          // v4.30 小地图底板内边距（dp，房间不贴框）
    const val MARGIN_DP = 10f  // v4.32 内边距+2外边距-2净占屏不变      // 小地图距屏右/HUD 底的边距（dp）
    const val HIT_PAD_DP = 6f      // 点按热区外扩（dp，视觉外一圈也算点中小地图）
    const val PAUSE_GAP_DP = 8f    // v4.30 小地图底边与暂停键顶边间距（dp，不重叠）

    /** 小地图单格 px：24dp 与屏宽 1/13 取小（窄屏自动缩，不盖中央浮条）。 */
    fun cellPx(screenW: Int, density: Float): Float =
        minOf(CELL_DP * density, screenW / 13f)

    /** 小地图整图边长 px（含底板内边距）。 */
    fun mapSizePx(screenW: Int, density: Float): Float =
        cellPx(screenW, density) * 3f + PAD_DP * density * 2f

    /** 小地图底板左上角（px）：右上角列，HUD 实测底边之下。返回 [x, y, size]。 */
    fun minimapRect(screenW: Int, hudInsetPx: Float, density: Float): FloatArray {
        val size = mapSizePx(screenW, density)
        return floatArrayOf(
            screenW - size - MARGIN_DP * density,
            hudInsetPx + MARGIN_DP * density,
            size
        )
    }

    /** v4.31 修复轮（五模型共识）：出口箭头安全区——不贴 HUD、不压小地图。
     *  箭头中心先钳到 HUD 底边之下；落入小地图底板（外扩箭头半径）时下移到
     *  底板下方，x 不变（方向语义靠箭头朝向，不靠精确落点）。返回 [x, y]。 */
    fun exitArrowSafe(ax: Float, ay: Float, arrowR: Float,
                      screenW: Int, hudInsetPx: Float, density: Float): FloatArray {
        val y = maxOf(ay, hudInsetPx + arrowR)
        var x = ax
        val r = minimapRect(screenW, hudInsetPx, density)
        if (ax >= r[0] - arrowR && ax <= r[0] + r[2] + arrowR &&
            y >= r[1] - arrowR && y <= r[1] + r[2] + arrowR) {
            // v4.35 评审团五家共识：旧版下移到小地图下方正落暂停键旁易误触；
            // 改推到小地图左侧 14dp，纵向不动，远离暂停键
            x = r[0] - arrowR - 14f * density
        }
        return floatArrayOf(x, y)
    }

    /** 点按是否落入小地图热区（底板 + HIT_PAD 外扩；暂停键在底板下方不重叠）。 */
    fun minimapHit(x: Float, y: Float, screenW: Int, hudInsetPx: Float, density: Float): Boolean {
        val r = minimapRect(screenW, hudInsetPx, density)
        val pad = HIT_PAD_DP * density
        return x >= r[0] - pad && x <= r[0] + r[2] + pad &&
            y >= r[1] - pad && y <= r[1] + r[2] + pad
    }

    /** v4.30：暂停键顶边 px——小地图底边（hud+MARGIN+mapH）之下再留 PAUSE_GAP，
     *  修旧公式漏算 MARGIN 导致与小地图重叠约 3dp；连战无小地图时贴 HUD 下 8dp。 */
    fun pauseTopPx(hudInsetPx: Float, mapHPx: Float, density: Float, rush: Boolean): Float =
        if (rush) hudInsetPx + PAUSE_GAP_DP * density
        else hudInsetPx + MARGIN_DP * density + mapHPx + PAUSE_GAP_DP * density

    /** 展开大地图面板最大边长 px：屏宽 94% 与屏高 52% 取小（地图区占屏宽
     *  目标 ≥55%，下方留动态图例+关闭提示）。 */
    fun bigPanelPx(screenW: Int, screenH: Int): Float =
        minOf(screenW * 0.94f, screenH * 0.52f)

    /** v4.30 修复轮：大地图面板按已探索包围盒宽高比自适应矩形（低探索时
     *  不再方形面板大片黑海），返回 panelW/panelH；图例另用全宽。 */
    fun bigPanelRect(screenW: Int, screenH: Int, bw: Int, bh: Int): FloatArray {
        val maxW = screenW * 0.94f
        val maxH = screenH * 0.52f
        val aspect = bw.coerceAtLeast(1).toFloat() / bh.coerceAtLeast(1)
        var w = minOf(maxW, maxH * aspect)
        var h = w / aspect
        if (h > maxH) { h = maxH; w = h * aspect }
        return floatArrayOf(w, h)
    }

    /**
     * v4.30：大地图内容包围盒居中放大（纯函数）。给定面板宽高与已画房间的
     * 格坐标包围盒，返回 cell/originX/originY（origin 为格坐标原点房左上角
     * 相对面板左上角偏移）。格子放大到包围盒填满面板内区，单房封顶防撑满屏；
     * 包围盒中心恒与面板中心重合（不偏右下）。
     */
    fun bigFit(panelW: Float, panelH: Float, padPx: Float,
               minCx: Int, minCy: Int, maxCx: Int, maxCy: Int): FloatArray {
        val bw = (maxCx - minCx + 1).coerceAtLeast(1)
        val bh = (maxCy - minCy + 1).coerceAtLeast(1)
        val cell = minOf((panelW - padPx * 2f) / bw, (panelH - padPx * 2f) / bh,
            minOf(panelW, panelH) * if (bw * bh == 1) 0.46f else 0.92f)
        val ox = (panelW - cell * bw) / 2f - minCx * cell
        val oy = (panelH - cell * bh) / 2f - minCy * cell
        return floatArrayOf(cell, ox, oy)
    }

    /** v4.30：走廊线型——两端都已探索（或看透本层）实线，否则虚线（通向未探索）。 */
    fun corridorDashed(aVisited: Boolean, bVisited: Boolean, revealAll: Boolean): Boolean =
        !revealAll && !(aVisited && bVisited)

    /**
     * v4.30 单一符号源：地图上能出现的每一个字形/标记都在此登记
     * （glyph 字形 / color 强调色 ARGB / label 图例名 / showInLegend 是否进图例）。
     * 小地图、大地图房内字、图例行全部读这里；新增房型/事件先加枚举，
     * 图例自动跟随，不再手写第二份表。事件 12 种与 Game.EVENT_GLYPH/EVENT_NAMES
     * 同序（自测逐项对齐防漂移）。
     */
    enum class MapSymbol(val glyph: String, val color: Int, val label: String,
                         val showInLegend: Boolean = true) {
        PLAYER("●", 0xFFFFFFFF.toInt(), "你（白芯）"),
        CURRENT("□", 0xFFFFD66E.toInt(), "当前房间（金框）"),
        DOOR("—", 0xFFBCB096.toInt(), "门（墙线缺口）"),
        PIN("◆", 0xFFD8B260.toInt(), "值得回访（自动图钉）"),
        MANUAL_PIN("◆", 0xFF4DD8E6.toInt(), "手动图钉（点房间钉/取消）"),
        START("起", 0xFF8CDCF5.toInt(), "起始房"),
        EXIT("▼", 0xFFFFAF5F.toInt(), "楼梯出口"),
        BOSS("王", 0xFFFF6B57.toInt(), "Boss 房"),
        TREASURE("宝", 0xFFFFD66E.toInt(), "宝箱房"),
        SHOP("商", 0xFF82EBA0.toInt(), "商店"),
        ELITE("精", 0xFFCDA5FF.toInt(), "精英房"),
        CHALLENGE("战", 0xFFFF966E.toInt(), "挑战房"),
        NPC_SMITH("锻", 0xFFFFE196.toInt(), "铁匠"),
        NPC_VETERAN("药", 0xFFFFE196.toInt(), "罗安（药剂）"),
        NPC_WATCHER("望", 0xFFFFE196.toInt(), "岑望"),
        NPC_HERBALIST("芷", 0xFFFFE196.toInt(), "白芷（药剂师）"),
        NPC_STORYTELLER("说", 0xFFFFE196.toInt(), "陆九章（说书人）"),
        NPC_OTHER("人", 0xFFFFE196.toInt(), "NPC"),
        BLACK_MARKET("影", 0xFFB8A6FF.toInt(), "黑市"),
        SECRET("密", 0xFFFFD66E.toInt(), "密室"),
        TRIAL("试", 0xFFFFAF5F.toInt(), "试炼门"),
        EV_ALTAR("祭", 0xFFE1AFFF.toInt(), "祭坛"),
        EV_SPRING("泉", 0xFFE1AFFF.toInt(), "泉水"),
        EV_GAMBLER("赌", 0xFFE1AFFF.toInt(), "赌徒"),
        EV_WELL("井", 0xFFE1AFFF.toInt(), "许愿井"),
        EV_PACT("契", 0xFFE1AFFF.toInt(), "血之契约"),
        EV_CURSE("咒", 0xFFE1AFFF.toInt(), "诅咒祭坛"),
        EV_REMNANT("望", 0xFFE1AFFF.toInt(), "守望者残影"),
        EV_FOUNDRY("炉", 0xFFE1AFFF.toInt(), "残火熔炉"),
        EV_SCRIBE("书", 0xFFE1AFFF.toInt(), "无名书记"),
        EV_RIFT("裂", 0xFFE1AFFF.toInt(), "时空裂隙"),
        EV_SACRIFICE("献", 0xFFE1AFFF.toInt(), "献祭祭坛"),
        EV_CURSED_CHEST("箱", 0xFFE1AFFF.toInt(), "诅咒宝箱"),
        COMBAT("怪", 0xFFB8C4D8.toInt(), "战斗房", false),
        EVENT_ANY("事", 0xFFE1AFFF.toInt(), "事件房", false),
        PREVIEW("?", 0xFF9FB4CC.toInt(), "门后预览（虚框·红点危/金菱利）"),
    }

    /** 事件符号（与 Game.EVENT_GLYPH 同序，索引 = EVK_*）。 */
    val EVENT_SYMBOLS = listOf(
        MapSymbol.EV_ALTAR, MapSymbol.EV_SPRING, MapSymbol.EV_GAMBLER,
        MapSymbol.EV_WELL, MapSymbol.EV_PACT, MapSymbol.EV_CURSE,
        MapSymbol.EV_REMNANT, MapSymbol.EV_FOUNDRY, MapSymbol.EV_SCRIBE,
        MapSymbol.EV_RIFT, MapSymbol.EV_SACRIFICE, MapSymbol.EV_CURSED_CHEST
    )

    /**
     * 房间主符号（纯函数，GameView 传现算状态）：口径与旧字形判定逐项一致——
     * 出口房有 Boss 在场显示「王」否则「▼」；NPC 按在场种类；事件按在场种类；
     * 黑市所在战斗房「影」；普通战斗房无字（null）。未探索不泄露由调用方守
     * （未 visited 且未看透时不调用/不画）。
     * npcKindHere/eventKindHere 传 -1 = 该房无此物；blackHere = 黑市在此房。
     */
    fun roomSymbol(type: Int, bossHere: Boolean, npcKindHere: Int,
                   eventKindHere: Int, blackHere: Boolean): MapSymbol? = when {
        type == Game.RT_START -> MapSymbol.START
        type == Game.RT_EXIT && bossHere -> MapSymbol.BOSS
        type == Game.RT_EXIT -> MapSymbol.EXIT
        type == Game.RT_TREASURE -> MapSymbol.TREASURE
        type == Game.RT_SHOP -> MapSymbol.SHOP
        type == Game.RT_ELITE -> MapSymbol.ELITE
        type == Game.RT_NPC && npcKindHere == Game.NPC_SMITH -> MapSymbol.NPC_SMITH
        type == Game.RT_NPC && npcKindHere == Game.NPC_VETERAN -> MapSymbol.NPC_VETERAN
        type == Game.RT_NPC && npcKindHere == Game.NPC_WATCHER -> MapSymbol.NPC_WATCHER
        type == Game.RT_NPC && npcKindHere == Game.NPC_HERBALIST -> MapSymbol.NPC_HERBALIST
        type == Game.RT_NPC && npcKindHere == Game.NPC_STORYTELLER -> MapSymbol.NPC_STORYTELLER
        type == Game.RT_NPC -> MapSymbol.NPC_OTHER
        type == Game.RT_EVENT && eventKindHere in EVENT_SYMBOLS.indices ->
            EVENT_SYMBOLS[eventKindHere]
        type == Game.RT_CHALLENGE -> MapSymbol.CHALLENGE
        blackHere -> MapSymbol.BLACK_MARKET
        else -> null
    }

    /** v4.40 门后预览符号（纯函数）：只露房型大类，不露 NPC/事件种类与黑市
     *  （决策够用、探索保留）；出口房有 Boss 露「王」——进不进是真决策。 */
    fun previewSymbol(type: Int, bossHere: Boolean): MapSymbol = when (type) {
        Game.RT_START -> MapSymbol.START
        Game.RT_EXIT -> if (bossHere) MapSymbol.BOSS else MapSymbol.EXIT
        Game.RT_TREASURE -> MapSymbol.TREASURE
        Game.RT_SHOP -> MapSymbol.SHOP
        Game.RT_ELITE -> MapSymbol.ELITE
        Game.RT_NPC -> MapSymbol.NPC_OTHER
        Game.RT_EVENT -> MapSymbol.EVENT_ANY
        Game.RT_CHALLENGE -> MapSymbol.CHALLENGE
        else -> MapSymbol.COMBAT
    }

    /** v4.40 前线房掩码（纯函数）：与已探索房有门相连的未探索房——
     *  只有这一圈给门后预览，更深的房间仍全黑（分叉决策点恰在门前）。
     *  visitedMask bit=cell；doorPairs 为 [roomA,roomB] 扁平数组。 */
    /** v4.58：cell 集合→位掩码（cell 0..30，越界忽略；小地图帧内快照纯逻辑）。 */
    fun cellMask(cells: IntArray): Int {
        var out = 0
        for (c in cells) if (c in 0..30) out = out or (1 shl c)
        return out
    }
    fun maskHas(mask: Int, cell: Int): Boolean =
        cell in 0..30 && (mask shr cell) and 1 == 1

    fun frontierMask(visitedMask: Int, doorPairs: IntArray): Int {
        var out = 0
        var i = 0
        while (i + 1 < doorPairs.size) {
            val a = doorPairs[i]; val b = doorPairs[i + 1]; i += 2
            if (a !in 0..30 || b !in 0..30) continue
            val av = (visitedMask shr a) and 1 == 1
            val bv = (visitedMask shr b) and 1 == 1
            if (av && !bv) out = out or (1 shl b)
            if (bv && !av) out = out or (1 shl a)
        }
        return out and visitedMask.inv()
    }

    /** v4.40 危度档（纯函数）：0=无危（宝/商/事/人/梯）1=普通战斗
     *  2=挑战/精英 3=Boss；地图右上角红点数=危度，选路先看危再看利。 */
    fun dangerTier(type: Int, bossHere: Boolean): Int = when {
        bossHere -> 3
        type == Game.RT_ELITE || type == Game.RT_CHALLENGE -> 2
        type == Game.RT_COMBAT -> 1
        else -> 0
    }

    /** v4.30 动态图例：只列本层已实际画出的符号（去重、按枚举序稳定排列），
     *  不再固定 12 行、也不泄露未探索房型。 */
    fun legendFor(present: Collection<MapSymbol>): List<MapSymbol> =
        MapSymbol.values().filter { it.showInLegend && it in present }
}

/**
 * v4.30 新手引导压缩（纯逻辑，JVM 可测）：首层三步操作提示，逐步自动推进、
 * 可整段跳过、prefs 记忆完成位、设置开关可关（降级）。只读局内状态判定，
 * 不碰数值/生成/存档格式；完成位存 SharedPreferences 不入游戏存档。
 * 步序：0 移动（进相邻房完成）→ 1 攻击（首杀完成）→ 2 翻滚/药水/地图
 * （探索满 3 房或下楼完成）。每步也可点「知道了」手动推进，点「跳过引导」
 * 直接全完成。老玩家首层也会看到一次（可跳过），设置里关掉永不再出。
 */

/**
 * v4.86 剧情序章纯逻辑层：审计——INTRO_PAGES 4 页自 v1.8 起每局新开无条件全播
 * （无已看标记、无幕题、无角色幕、无重看入口、跳过热区 <48dp），真缺口在
 * 「只看一次 + 可重看 + 角色为何下地牢」，不在重写世界观。故原 4 页原文保留
 * 为前四幕，新增第五幕角色专属动机（与开局日志 CHAR_OPENING_LINES 互补不重复），
 * 已看标记只存 prefs（SEEN_KEY，旧 prefs 无此键默认未看、零迁移），不入存档、
 * 不碰生成流/战斗 RNG、零数值。文案与判定同源于此，JVM 可测。
 */
object StoryLogic {
    const val SEEN_KEY = "story_prologue_seen"
    const val PAGE_COUNT = 5
    val ACT_TITLES = arrayOf("第一幕 · 裂隙", "第二幕 · 封印", "第三幕 · 锁锈", "第四幕 · 轮到你")
    /** 七位角色为何下地牢（索引同 CHAR_NAMES；与 CHAR_OPENING_LINES 的临场一句分工：此为动机）。 */
    val CHAR_MOTIVE_LINES = arrayOf(
        "骑士团只剩你一个还穿得动这身甲。\n团长霍恩的徽记在你手里——接他回家，或者接他的岗。",
        "临渊城的水渠年年被爬上来的东西堵死，悬赏贴满了酒馆的墙。\n你接了最贵的那张：下到第二十层，把源头堵上。",
        "裂隙的回声里，混着失传的星辰魔法——学院禁了三十年的那一页。\n你想亲耳听完它，顺便看看，锁为什么会锈。",
        "三十年前没能把团长带回来的人里，有你的师父。\n这一次，你从暗处走——把欠的那条命，还上。",
        "回声里有太多没回家的人，夜夜在废井边排队。\n你听得见他们，也听得见霍恩。带路这件事，只能你来。",
        "你的药剂能让伤口闭合，却治不好一座城的失眠。\n下去看看：回声到底是病，还是有人在下面喊疼。",
        "封印在你眼里不是传说，是一套三十年没检修的机关。\n锁锈了就换锁——工具箱带齐，你下去检修。"
    )

    /** 序章五页（前四幕=INTRO_PAGES 原文加幕题，第五幕=角色动机+开场白引文）。char 越界钳制。 */
    fun pages(char: Int): Array<String> {
        val c = char.coerceIn(0, Game.CHAR_NAMES.size - 1)
        val out = ArrayList<String>(PAGE_COUNT)
        for (i in StoryText.INTRO_PAGES.indices)
            out.add("序章\n${ACT_TITLES.getOrElse(i) { "第${i + 1}幕" }}\n\n${StoryText.INTRO_PAGES[i]}")   // v4.86 审查 P2-2：幕题表长漂移不越界
        out.add("序章\n第五幕 · ${Game.CHAR_NAMES[c]}\n\n${CHAR_MOTIVE_LINES[c]}\n\n「${StoryText.CHAR_OPENING_LINES[c]}」")
        return out.toTypedArray()
    }

    /** 自动播放判定：仅主线首看（未看过）自动播；看过/跳过后不再自动弹，其余模式不打断开局。 */
    fun shouldAutoShow(seen: Boolean, mode: Int): Boolean = !seen && mode == Game.MODE_STORY

    /** 翻页推进：返回下一页号，-1=播完收尾。越界输入一律收尾，防卡死在文案层。 */
    fun advance(cur: Int, total: Int): Int =
        if (total <= 0 || cur < 0 || cur + 1 >= total) -1 else cur + 1

    fun pageHint(cur: Int, total: Int): String =
        if (total <= 0) "" else "${cur.coerceIn(0, total - 1) + 1}/$total · 轻点任意处继续"
}


/**
 * v4.87 无尽爬塔纯逻辑层：审计——无尽已有无限下潜/endless_deepest 单条最佳/
 * 名人堂单条无尽榜/30·50层成就/每10层Boss轮换，真缺口是「历史最佳局次列表」
 * 与「爬塔里程碑目标/奖励/结算名次」。本层只做本地爬塔榜（Top10，prefs
 * tower_board，不入游戏存档、旧 prefs 无键=空榜零迁移）+ 里程碑判定/金币
 * 公式/目标文案，文案与结算常量同源，JVM 可测；不掷随机、不耗生成流/战斗流。
 * 排序：层数降序、同层击杀降序、同层同杀先达者（日期早）在前；种子局入榜
 * 带标注（同名人堂口径），endless_deepest 纪录键仍不认种子局（口径不变）。
 */
object TowerLogic {
    const val BOARD_KEY = "tower_board"
    const val BOARD_MAX = 10
    const val REWARD_BASE = 40
    const val REWARD_PER_FLOOR = 4
    const val REWARD_CAP = 240

    data class Entry(val floor: Int, val kills: Int, val char: Int, val diff: Int,
                     val date: String, val seeded: Boolean)

    fun entryValid(e: Entry): Boolean =
        e.floor in 1..9999 && e.kills in 0..999999 &&
            e.char in Game.CHAR_NAMES.indices && e.diff in Game.DIFF_NAMES.indices &&
            e.date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) &&
            runCatching { java.time.LocalDate.parse(e.date) }.isSuccess   // v4.87审查P2: 日期语义校验(9999-99-99整榜作废)

    /** 编码：条目间 '/'、字段间 ','（层,杀,角色,难度,日期,种子0/1）。 */
    fun encodeBoard(list: List<Entry>): String =
        list.filter { entryValid(it) }.take(BOARD_MAX).joinToString("/") {
            "${it.floor},${it.kills},${it.char},${it.diff},${it.date},${if (it.seeded) 1 else 0}"
        }

    /** 解码：任一条目格式/范围不过整榜作废返回空（篡改不崩、同名人堂口径）；
     *  合法榜重排并截 Top10（防手改 prefs 塞超量/乱序）。 */
    fun decodeBoard(s: String?): List<Entry> {
        if (s.isNullOrEmpty()) return emptyList()
        val out = ArrayList<Entry>()
        for (tok in s.split("/")) {
            val f = tok.split(",")
            if (f.size != 6) return emptyList()
            val fl = f[0].toIntOrNull() ?: return emptyList()
            val ki = f[1].toIntOrNull() ?: return emptyList()
            val ch = f[2].toIntOrNull() ?: return emptyList()
            val di = f[3].toIntOrNull() ?: return emptyList()
            if (f[5] != "0" && f[5] != "1") return emptyList()
            val e = Entry(fl, ki, ch, di, f[4], f[5] == "1")
            if (!entryValid(e)) return emptyList()
            out.add(e)
        }
        return sorted(out).take(BOARD_MAX)
    }

    fun sorted(list: List<Entry>): List<Entry> = list.sortedWith(
        compareByDescending<Entry> { it.floor }
            .thenByDescending { it.kills }
            .thenBy { it.date })

    /** 入榜：返回 (新榜, 名次1..10；未进榜=-1)。非法条目不入榜原样返回。
     *  同层同杀新局排在先达者之后（稳定排序+日期升序双保险）。 */
    fun insert(list: List<Entry>, e: Entry): Pair<List<Entry>, Int> {
        if (!entryValid(e)) return sorted(list).take(BOARD_MAX) to -1
        val merged = sorted(list + e).take(BOARD_MAX)
        // v4.87审查P2: 名次按「排在本局之前者」计数——完全等值旧条目在前,
        // indexOf 会误报靠前名次/榜满等值谎报入榜; 计数口径与排序同源。
        val before = list.count { o ->
            o.floor > e.floor || (o.floor == e.floor && o.kills > e.kills) ||
                (o.floor == e.floor && o.kills == e.kills && o.date <= e.date)
        }
        return merged to if (before < BOARD_MAX) before + 1 else -1
    }

    /** 里程碑层：10 的倍数，或 25/75/125…（每 50 层中点加一档）。 */
    fun isMilestone(floor: Int): Boolean =
        floor >= 10 && (floor % 10 == 0 || floor % 50 == 25)

    /** 下一里程碑（严格大于当前层；当前正在里程碑层则指下一档）。 */
    fun nextMilestone(floor: Int): Int {
        var f = maxOf(floor, 0) + 1
        while (!isMilestone(f)) f++
        return f
    }

    /** 里程碑金币（基础值，走 addGold 漏斗、难度/贪婪等乘区照常叠加）：
     *  min(240, 40+4×层)，非里程碑层 0。10层80/25层140/50层起封顶240。 */
    fun rewardGold(floor: Int): Int =
        if (isMilestone(floor)) minOf(REWARD_CAP, REWARD_BASE + REWARD_PER_FLOOR * floor) else 0

    /** 目标条爬塔段（与里程碑判定同源）。 */
    fun goalText(floor: Int): String {
        val next = nextMilestone(floor)
        return if (isMilestone(floor)) "爬塔里程碑第${floor}层·下一档${next}层"
        else "爬塔下一里程碑${next}层(差${next - floor})"
    }

    /** 榜单行文案（名人堂/结算共用，角色/难度名同源表）。 */
    fun entryLine(rank: Int, e: Entry): String =
        "#$rank 第${e.floor}层 · ${e.kills}杀 · ${Game.CHAR_NAMES[e.char]} · " +
            "${Game.DIFF_NAMES[e.diff]} · ${e.date}" + if (e.seeded) " · 种子局" else ""
}

/**
 * v4.88 竞技场模式纯逻辑层：审计——Boss 连战已有单层竞技场/轮间 draft/商店，
 * 挑战房已有两波限时刷怪，真缺口是「怪群波次生存」独立模式（连战只打 Boss、
 * 挑战房是层内事件）。本层只做波次构成/难度曲线/波间奖励/本地榜 Top10
 * （prefs arena_board，不入游戏存档、旧 prefs 无键=空榜零迁移，防篡改口径
 * 同 TowerLogic：任一条目非法整榜作废、日期语义校验、名次按排前计数），
 * 文案与结算常量同源，JVM 可测；刷怪种类走战斗流 rnd（种子局可复现），
 * 不耗生成流、主线生成指纹零扰动。
 * 数值（新模式内部自洽披露）：等效层=波次（怪池/缩放走 effFloor 现行漏斗）；
 * 每波怪数 3 起每波+1 封顶 10，精英自第 3 波 1 只起每 3 波+1 封顶 3；
 * 每 5 波 Boss 波（Boss 轮换同连战 + 随从 min(4,波/5+1)）；波间回血 15%
 * 最大生命（连战 30% 的一半，波次更密）、金币 min(120,20+5×波) 走 addGold
 * 漏斗、Boss 波另药水+1；残响=到达波×2+击杀/5。
 */
object ArenaLogic {
    const val BOARD_KEY = "arena_board"
    const val BOARD_MAX = 10
    const val BOSS_EVERY = 5
    const val COUNT_BASE = 3
    const val COUNT_CAP = 10
    const val ELITE_FROM_WAVE = 3
    const val ELITE_CAP = 3
    const val HEAL_FRAC = 0.15f
    const val REWARD_BASE = 20
    const val REWARD_PER_WAVE = 5
    const val REWARD_CAP = 120
    const val SHARDS_PER_WAVE = 2

    data class Entry(val wave: Int, val kills: Int, val char: Int, val diff: Int,
                     val date: String, val seeded: Boolean)

    /** 等效层 = 波次（第 1 波即 1 层强度，怪池随波解锁同楼层口径）。 */
    fun effFloor(wave: Int): Int = wave.coerceAtLeast(1)
    fun isBossWave(wave: Int): Boolean = wave >= BOSS_EVERY && wave % BOSS_EVERY == 0
    /** 普通波怪数：3 起每波 +1，封顶 10。 */
    fun monsterCount(wave: Int): Int =
        minOf(COUNT_CAP, COUNT_BASE + (wave.coerceAtLeast(1) - 1))
    /** 精英数：第 3 波起 1 只，每 3 波 +1，封顶 3（Boss 波随从不含精英）。 */
    fun eliteCount(wave: Int): Int =
        if (wave < ELITE_FROM_WAVE) 0
        else minOf(ELITE_CAP, 1 + (wave - ELITE_FROM_WAVE) / 3)
    /** Boss 波随从数：min(4, 波/5+1)（5 波 2 只、10 波 3 只、15 波起 4 只）。 */
    fun bossMinionCount(wave: Int): Int =
        if (isBossWave(wave)) minOf(4, wave / BOSS_EVERY + 1) else 0
    /** 本波总怪数（含 Boss 本体）。 */
    fun totalCount(wave: Int): Int =
        if (isBossWave(wave)) 1 + bossMinionCount(wave) else monsterCount(wave)
    /** 下一 Boss 波（严格大于当前波）。 */
    fun nextBossWave(wave: Int): Int = (wave.coerceAtLeast(0) / BOSS_EVERY + 1) * BOSS_EVERY
    /** 波间金币（基础值，走 addGold 漏斗）：min(120, 20+5×波)。 */
    fun rewardGold(wave: Int): Int =
        minOf(REWARD_CAP, REWARD_BASE + REWARD_PER_WAVE * wave.coerceAtLeast(1))

    fun entryValid(e: Entry): Boolean =
        e.wave in 1..9999 && e.kills in 0..999999 &&
            e.char in Game.CHAR_NAMES.indices && e.diff in Game.DIFF_NAMES.indices &&
            e.date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) &&
            runCatching { java.time.LocalDate.parse(e.date) }.isSuccess

    fun encodeBoard(list: List<Entry>): String =
        list.filter { entryValid(it) }.take(BOARD_MAX).joinToString("/") {
            "${it.wave},${it.kills},${it.char},${it.diff},${it.date},${if (it.seeded) 1 else 0}"
        }

    fun decodeBoard(s: String?): List<Entry> {
        if (s.isNullOrEmpty()) return emptyList()
        val out = ArrayList<Entry>()
        for (tok in s.split("/")) {
            val f = tok.split(",")
            if (f.size != 6) return emptyList()
            val w = f[0].toIntOrNull() ?: return emptyList()
            val ki = f[1].toIntOrNull() ?: return emptyList()
            val ch = f[2].toIntOrNull() ?: return emptyList()
            val di = f[3].toIntOrNull() ?: return emptyList()
            if (f[5] != "0" && f[5] != "1") return emptyList()
            val e = Entry(w, ki, ch, di, f[4], f[5] == "1")
            if (!entryValid(e)) return emptyList()
            out.add(e)
        }
        return sorted(out).take(BOARD_MAX)
    }

    fun sorted(list: List<Entry>): List<Entry> = list.sortedWith(
        compareByDescending<Entry> { it.wave }
            .thenByDescending { it.kills }
            .thenBy { it.date })

    /** 入榜：返回 (新榜, 名次1..10；未进榜=-1)，名次按排前计数（同 TowerLogic）。 */
    fun insert(list: List<Entry>, e: Entry): Pair<List<Entry>, Int> {
        if (!entryValid(e)) return sorted(list).take(BOARD_MAX) to -1
        val merged = sorted(list + e).take(BOARD_MAX)
        val before = list.count { o ->
            o.wave > e.wave || (o.wave == e.wave && o.kills > e.kills) ||
                (o.wave == e.wave && o.kills == e.kills && o.date <= e.date)
        }
        return merged to if (before < BOARD_MAX) before + 1 else -1
    }

    /** 目标条竞技场段（与波次构成同源）。 */
    fun goalText(wave: Int, remaining: Int, intermission: Boolean): String = when {
        intermission -> "竞技场第${wave}波已清·选奖励迎战第${wave + 1}波"
        isBossWave(wave) -> "竞技场第${wave}波·Boss波（剩${remaining}只）"
        else -> "竞技场第${wave}波（剩${remaining}只）·下一Boss波${nextBossWave(wave)}"
    }

    fun entryLine(rank: Int, e: Entry): String =
        "#$rank 第${e.wave}波 · ${e.kills}杀 · ${Game.CHAR_NAMES[e.char]} · " +
            "${Game.DIFF_NAMES[e.diff]} · ${e.date}" + if (e.seeded) " · 种子局" else ""
}

object GuideLogic {
    const val STEP_COUNT = 3
    const val MASK_ALL = 0b111
    val TITLES = arrayOf("移动", "攻击", "保命与地图")
    val BODIES = arrayOf(
        "左下摇杆移动，走进相邻房间。\n清掉房里的怪，门才会开。",
        "右下大键攻击（可按住连打）。\n怪头顶红圈是蓄力，躲开再打。",
        "翻滚躲红圈，药水键回血（长按选药）。\n翻滚恰好躲开攻击=完美闪避，回8点能量。\n小地图虚框是门后预览：字是房型，红点越多越危。"
    )

    /** 当前应显示的步（-1 = 不显示）：开关关/已全完成/不在第 1 层/非游玩态不显示。 */
    fun currentStep(mask: Int, enabled: Boolean, floor: Int, playing: Boolean): Int {
        if (!enabled || !playing || floor != 1) return -1
        for (i in 0 until STEP_COUNT) if (mask and (1 shl i) == 0) return i
        return -1
    }

    /** 某步的自动完成条件（局内状态现算）：visitedRooms 已探索房数、kills 本局击杀。 */
    fun autoDone(step: Int, visitedRooms: Int, kills: Int, floor: Int): Boolean = when (step) {
        0 -> visitedRooms >= 2
        1 -> kills >= 1
        2 -> visitedRooms >= 3 || floor > 1
        else -> true
    }

    /** 把已自动达成的步并入完成位（只进不退）；返回新 mask。 */
    fun advance(mask: Int, visitedRooms: Int, kills: Int, floor: Int): Int {
        // 非首层不推进：继续高层存档的老玩家不能被静默完成引导（mask=0 保持，
        // 下次新局首层照常出现）；已在首层开始过引导又下楼的直接收尾不纠缠
        if (floor != 1) return if (mask == 0) 0 else MASK_ALL
        var m = mask and MASK_ALL
        for (i in 0 until STEP_COUNT)
            if (autoDone(i, visitedRooms, kills, floor)) m = m or (1 shl i)
        return m
    }

    fun markDone(mask: Int, step: Int): Int =
        if (step in 0 until STEP_COUNT) (mask or (1 shl step)) and MASK_ALL else mask and MASK_ALL
}

/**
 * v4.42 输入可信度（纯逻辑，JVM 可测）：摇杆死区三档 + 热区直径口径 +
 * 八向识别。评审团清单轮 5/5 共识（操作 9.52 五维最低、真机手感未验
 * 148 项）：不盲调手感，补「判定参数外显 + 自检」证据链。默认档 =
 * 现行固定死区 14%，老玩家零感知；档位只存 prefs 不入存档，不碰
 * 生成流/数值。热区口径与 ControlsView.hitR 同源：max(视觉+10dp, 24dp) 半径。
 */
object InputLogic {
    /** 死区三档（占摇杆半径比例）：灵敏 / 标准（现行默认）/ 稳重。 */
    val DZ_TIERS = floatArrayOf(0.08f, 0.14f, 0.20f)
    val DZ_NAMES = arrayOf("灵敏 8%", "标准 14%", "稳重 20%")
    const val DZ_DEFAULT_TIER = 1

    fun dzOf(tier: Int): Float = DZ_TIERS[tier.coerceIn(0, DZ_TIERS.size - 1)]

    /** 摇杆输出（归一化偏移 nx/ny → 有效输出）：死区内 0，死区外重缩放
     *  0→1 线性（与 v1.8.1 现行公式逐值一致，dz=0.14 时零变化）。 */
    fun joyOutput(nx: Float, ny: Float, dz: Float): FloatArray {
        val mag = kotlin.math.hypot(nx, ny)
        if (mag < dz || mag == 0f) return floatArrayOf(0f, 0f)
        val eff = minOf(1f, (mag - dz) / (1f - dz))
        return floatArrayOf(nx / mag * eff, ny / mag * eff)
    }

    /** 按键热区直径（dp）：视觉半径 dp × 缩放 +10dp 外扩，半径下限 24dp
     *  （直径 ≥48dp，与 UiKit.minHitDp 同口径）。 */
    fun hitDiameterDp(visualRDp: Float, scale: Float): Float =
        2f * maxOf(visualRDp * scale + 10f, 24f)

    /** 输出向量八向扇区（0=东，逆时针每 45° 一格，屏幕 y 向下故顺时针读）；
     *  幅度 <0.9 返回 -1（未推满不算识别）。 */
    fun octantOf(ox: Float, oy: Float): Int {
        if (kotlin.math.hypot(ox, oy) < 0.9f) return -1
        var deg = Math.toDegrees(kotlin.math.atan2(oy.toDouble(), ox.toDouble()))
        if (deg < 0) deg += 360.0
        return (((deg + 22.5) / 45.0).toInt()) % 8
    }

    /** 自检命中率文案：落空占比（落空 = 右半屏按下未命中任何键）。 */
    fun missRateText(hits: Int, misses: Int): String {
        val total = hits + misses
        if (total == 0) return "落空 —"
        return "落空 $misses/${total}（${misses * 100 / total}%）"
    }
}

/**
 * v4.43 局内目标提示 + 首次系统提示（纯逻辑，JVM 可测）：评审团清单轮
 * 3/5 共识「新手引导+局内目标」（MiMo/DeepSeek/Kimi），GLM 数值深挖留
 * 下版。只读局内状态现算文案，不碰数值/生成/存档；首次提示完成位存
 * prefs（tipMask）不入存档，每条一生只弹一次、点「知道了」关闭。
 */
object ObjectiveLogic {
    const val TIP_COUNT = 6
    const val TIP_MASK_ALL = 0b111111
    const val LOW_HP_FRAC = 0.35f
    val TIP_TITLES = arrayOf("精英房", "商店房", "NPC 房", "事件房", "挑战房", "血线告急")
    val TIP_BODIES = arrayOf(
        "精英怪带词缀（头顶图标）：\n荆棘反弹/吸血/召唤，清掉掉好装。",
        "金币买武器/药水/改装件。\n影商更贵更稀有，先看委托再花。",
        "铁匠开刃/修理/强化武器，罗安/岑望\n给委托，咪噜给祝福。走近对话。",
        "祭坛/泉水/赌徒三选一：收益与\n风险并存，看清代价再选。",
        "踏入锁门刷两波，45 秒清完按\n剩余时间发奖。没把握可绕开。",
        "血量低于 35%：点药水键回血\n（长按选药），别带药进坟墓。"
    )

    /** 当前应弹的首次提示（-1=无）：低血优先于房型；已看过/开关关不弹。 */
    fun tipFor(roomType: Int, hpFrac: Float, potions: Int, mask: Int, enabled: Boolean): Int {
        if (!enabled) return -1
        val m = mask and TIP_MASK_ALL
        if (hpFrac in 0.01f..LOW_HP_FRAC && potions > 0 && m and (1 shl 5) == 0) return 5
        val tip = when (roomType) {
            Game.RT_ELITE -> 0
            Game.RT_SHOP -> 1
            Game.RT_NPC -> 2
            Game.RT_EVENT -> 3
            Game.RT_CHALLENGE -> 4
            else -> -1
        }
        return if (tip >= 0 && m and (1 shl tip) == 0) tip else -1
    }

    /** 目标条超宽省略（评审团修复轮）：按字符数截断加省略号，保主目标在前。 */
    fun fitText(text: String, maxChars: Int): String =
        if (maxChars < 4 || text.length <= maxChars) text
        else text.take(maxChars - 1) + "…"

    fun markTip(mask: Int, tip: Int): Int =
        if (tip in 0 until TIP_COUNT) (mask or (1 shl tip)) and TIP_MASK_ALL
        else mask and TIP_MASK_ALL

    /** 局内目标一行：主目标 + 探索进度 + 委托短文案；低血喝药提醒置顶。 */
    fun objectiveText(
        rush: Boolean, bossFloor: Boolean, roomType: Int, roomCleared: Boolean,
        visited: Int, total: Int, exitVisited: Boolean, questShort: String,
        hpFrac: Float, potions: Int, challengeActive: Boolean,
        world: Boolean = false, worldInCave: Boolean = false,   // v4.79：大地图目标文案
        worldRegion: Int = 0, worldTier: Int = 1,                // v4.82：区域/界门提示
        endless: Boolean = false, floor: Int = 1,                // v4.87：爬塔里程碑目标
        arena: Boolean = false, arenaWave: Int = 1,              // v4.88：竞技场波次目标
        arenaRemaining: Int = 0, arenaIntermission: Boolean = false
    ): String {
        val main = when {
            challengeActive -> "限时清房！"
            arena -> ArenaLogic.goalText(arenaWave, arenaRemaining, arenaIntermission)
            rush -> "击败本轮 Boss"
            world && !worldInCave && worldRegion == 1 -> "霜烬荒原：探访地标与事件，西侧界门返回原野"
            world && !worldInCave && worldTier >= WorldLogic.REGION2_UNLOCK_TIER ->
                "采集探访地标与事件，东侧界门通往霜烬荒原"
            world && !worldInCave -> "采集探访地标与事件，北边地窟通关升区域"
            world && roomType == Game.RT_EXIT && roomCleared -> "踩楼梯返回原野"
            (roomType == Game.RT_COMBAT || roomType == Game.RT_ELITE) && !roomCleared ->
                "清掉本房怪，门才会开"
            roomType == Game.RT_EXIT && roomCleared -> "踩楼梯下楼"
            bossFloor && !exitVisited -> "找到 Boss 房（虚框看门后）"
            !exitVisited -> "探索找出口（虚框看门后）"
            else -> "出口已找到，下楼或继续搜刮"
        }
        val sb = StringBuilder()
        if (hpFrac in 0.01f..LOW_HP_FRAC && potions > 0) sb.append("⚠血低喝药 · ")
        sb.append("目标：").append(main)
        if (!rush && !arena && !world && total > 0) sb.append(" · 探索 ").append(visited).append('/').append(total)
        if (endless) sb.append(" · ").append(TowerLogic.goalText(floor))   // v4.87
        if (questShort.isNotEmpty()) sb.append(" · ").append(questShort)
        return sb.toString()
    }
}

/**
 * v4.44 数值深挖·结构层（纯逻辑，JVM 可测）：评审团清单轮 4/5 到齐
 * 2-2 平票（GLM/MiMo 数值深挖 vs DeepSeek/Kimi 环境互动，MiniMax
 * 断连），模拟证据裁决先做数值：300 种子真实生成 f20→f50 怪均血
 * 159→842（×5.3，双线性叠乘二次膨胀），玩家单发按武器 power 线性
 * +等级伤害只 ×3.25，击杀发数 0.99→1.61；金币/经验每层恒定
 * ~197/~242 不随层涨，武器价随 power 线性涨，深层经济与等级双双
 * 脱节。全部改动只动 20 层后（主线逐值不变、存档兼容、生成随机流
 * 零消耗变化），环境互动排下一版候选。
 */
/** v4.45 环境互动纯逻辑（评审团5/5环境互动）：爆裂桶定性走位置哈希——
 *  不耗任何随机流（生成指纹零移位）、读档按同层同位复判、存档格式不变。 */
object EnvLogic {
    const val BLAST_RADIUS = 1.7f
    fun isBlastBarrel(x: Int, y: Int, floor: Int): Boolean =
        ((x * 31 + y * 17 + floor * 13) and 3) == 0   // 约1/4木桶为爆裂桶
    /** 爆裂桶伤害：10+层数，封顶40（f1=11/f20=30/f30+=40；Boss半伤在调用处）。 */
    fun blastDmg(floor: Int): Int = minOf(40, 10 + maxOf(0, floor))
}

/** v4.46 图鉴收集奖励闭环（纯逻辑，JVM 可测；评审团清单轮 3/4 图鉴闭环、
 *  MiniMax 未到齐）：总完成度四档 25/50/75/100% 一次性残响 15/30/60/120，
 *  五类（怪物/武器/套装/改装/天赋）任一集齐再 +20/类，终身合计封顶
 *  225+100=325 残响（约两局通关量、spread 在 78 条全收集长线里）。
 *  已领总档位另给结算残响 +1%/档（封顶 +4%，单项 ≤15% 披露口径内），
 *  只在 recordRunEnd 残响漏斗收口，不碰局内金币/经验/战斗数值。
 *  领取位图存 prefs codex_claim_mask（bit0-3 总档、bit4-8 类集齐），
 *  不入游戏存档；存档码导出走 codex_ 前缀 Int 口径自动带上，防导入双领。
 *  老玩家已达档位不静默吞掉：首次打开图鉴即可领（与成就回溯补发同口径）。 */
object CodexLogic {
    val TIER_PCTS = intArrayOf(25, 50, 75, 100)
    val TIER_SHARDS = intArrayOf(15, 30, 60, 120)
    const val CAT_FULL_SHARDS = 20
    const val CAT_COUNT = 5
    const val CLAIM_MASK_ALL = 0b111111111   // 4 总档 + 5 类集齐

    /** 总完成度已达档位数（0-4）：got/total 按百分比判定，total<=0 恒 0。 */
    fun tiersReached(got: Int, total: Int): Int {
        if (total <= 0 || got <= 0) return 0
        return TIER_PCTS.count { got * 100 >= it * total }
    }

    /** 当前可领位图（已达未领）：catGot/catTotal 下标同图鉴五页顺序。 */
    fun claimableMask(got: Int, total: Int, catGot: IntArray, catTotal: IntArray,
                      claimedMask: Int): Int {
        var m = 0
        val tiers = tiersReached(got, total)
        for (i in 0 until tiers) m = m or (1 shl i)
        for (c in 0 until minOf(CAT_COUNT, minOf(catGot.size, catTotal.size))) {
            if (catTotal[c] > 0 && catGot[c] >= catTotal[c]) m = m or (1 shl (4 + c))
        }
        return m and CLAIM_MASK_ALL and claimedMask.inv()
    }

    /** 位图对应残响总额（领取发放与角标/结算提示共用唯一口径）。 */
    fun rewardForMask(mask: Int): Int {
        var sum = 0
        for (i in TIER_SHARDS.indices) if (mask and (1 shl i) != 0) sum += TIER_SHARDS[i]
        for (c in 0 until CAT_COUNT) if (mask and (1 shl (4 + c)) != 0) sum += CAT_FULL_SHARDS
        return sum
    }

    /** 已领总档位给的结算残响加成百分比（每档 +1%，封顶 +4%）。 */
    fun shardBonusPct(claimedMask: Int): Int =
        (0 until TIER_SHARDS.size).count { claimedMask and (1 shl it) != 0 }

    /** 结算残响吃图鉴加成后的值（四舍五入；无已领档位逐值不变）。 */
    fun applyShardBonus(base: Int, claimedMask: Int): Int {
        val pct = shardBonusPct(claimedMask)
        if (pct == 0 || base <= 0) return base
        return kotlin.math.round(base * (1f + pct / 100f)).toInt()
    }

    /** v4.46 修复轮：可领明细一行（多档补领汇总预览，防账目困惑）。
     *  例：「25%档+15 · 50%档+30 · 怪物集齐+20」；无可领返回空串。 */
    fun claimBreakdownText(mask: Int, catNames: Array<String>): String {
        val parts = ArrayList<String>()
        for (i in TIER_PCTS.indices)
            if (mask and (1 shl i) != 0) parts += "${TIER_PCTS[i]}%档+${TIER_SHARDS[i]}"
        for (c in 0 until minOf(CAT_COUNT, catNames.size))
            if (mask and (1 shl (4 + c)) != 0) parts += "${catNames[c]}集齐+$CAT_FULL_SHARDS"
        return parts.joinToString(" · ")
    }

    /** 距下一总档还差几条（已满档返回 -1）；结算/图鉴页进度文案用。 */
    fun toNextTier(got: Int, total: Int): Int {
        if (total <= 0) return -1
        val tiers = tiersReached(got, total)
        if (tiers >= TIER_PCTS.size) return -1
        val need = (TIER_PCTS[tiers] * total + 99) / 100   // 向上取整到条数
        return maxOf(1, need - got)
    }
}

/** v4.53 难度提升（用户 2026-12-18「游戏太简单了」指定主题；纯逻辑 JVM 可测）：
 *  审计真值（300 种子×20 层真实生成模拟 gen453sim + 玩家参照模型）：普通档
 *  击杀发数 f1/f5/f10/f15/f20 = 0.48/0.77/0.62/0.71/0.73（平均不到一发）、
 *  致死下数 17/14/16/17/20、Boss 2.5/2.4/2.7 发（f10/f15/f20）；困难发数
 *  0.62–1.03、噩梦 0.72–1.25，高收益喂出的等级/武器部分抵消梯度。
 *  落地：简单档全表逐值不变（新手友好，连败补给/新手牵引不被抵消）；普通/
 *  困难/噩梦单项改动 ≤15% 多项叠加，全部只动 diff*Mul 漏斗系数 + 移速/
 *  Boss 招式 CD 两个新漏斗。生成随机流零消耗零移位（精英率只改阈值、抽取
 *  次数不变；怪量公式不动——改怪量会移位生成流）；存档格式不变，旧档已生成
 *  怪保留旧数值、新生成怪（下层/召唤/分裂）吃新系数，读档重建同口径。
 *  影响面：每日/每周强制普通档同步变难（同种子布局不变、怪数值变，历史最佳
 *  对比口径随之变化）；种子局按所选难度吃新系数；NG+/试炼/契约/变异乘区
 *  正交叠乘不变；连战/无尽/远征同难度口径。收益小幅上调为部分补偿、已披露，
 *  幅度远小于威胁增幅，不抵消加难。 */
/** v4.76 经验曲线纯逻辑（用户「升级太容易了」；参考国际版分段陡曲线+相对
 *  等级衰减建议，按本游戏怪经验量级 6–22/只重新标定，未照抄其系数）：
 *  简单档冻结旧曲线 20×等级；非简单档 20×等级^1.35（L1 20 不变、
 *  L5 100→176 +76%、L10 200→448 +124%、L15 300→774 +158%，逐项披露）；
 *  累计到 10 级 900→1686、到 15 级 2100→4559。天赋丰收周两档同 ×0.75。
 *  模拟（50 种子全清怪经验）：旧曲线 f10 约 12 级/f20 约 20 级，
 *  新曲线 f10 约 9 级/f20 约 14 级（未计剧情/宝箱等额外经验）。
 *  越级衰减：等级超过层数+5 后每超 1 级经验 ×(1−0.12×超额)，下限 ×0.35
 *  （简单档恒 1）；防浅层刷级。存档零迁移：xp/level 原样存，旧 xp 恒小于
 *  新 xpNext（新曲线处处 ≥ 旧曲线），读档不会瞬间连升或负经验。 */
object XpLogic {
    fun xpNext(level: Int, diff: Int, weeklyTalent: Boolean): Int {
        val lv = level.coerceAtLeast(1)
        val base = if (diff == Game.DIFF_EASY) 20.0 * lv
            else 20.0 * Math.pow(lv.toDouble(), 1.35)
        val v = if (weeklyTalent) base * 0.75 else base
        return kotlin.math.round(v).toInt().coerceAtLeast(1)
    }
    /** 越级经验衰减乘区（gainXp 单点；简单档恒 1）。 */
    fun decayMul(level: Int, floor: Int, diff: Int): Float {
        if (diff == Game.DIFF_EASY) return 1f
        val excess = level - (floor.coerceAtLeast(1) + 5)
        if (excess <= 0) return 1f
        return maxOf(0.35f, 1f - 0.12f * excess)
    }
    /** 升级回血分母：简单 3（回 1/3 冻结）、非简单 5（回 1/5，−40%）。 */
    fun levelHealDiv(diff: Int): Int = if (diff == Game.DIFF_EASY) 3 else 5
}

object DifficultyLogic {
    // 下标 = 难度档 0 简单 / 1 普通 / 2 困难 / 3 噩梦
    // v4.76 用户第三次报「还是太简单了，升级太容易了」再加难（逐项披露、可破
    // 15% 帽；简单档全表逐值冻结保新手，金/经验收益仍冻结不补偿）：
    // 怪血普通 +11.7%/困难 +11.8%/噩梦 +12.2%，Boss 血 +13.8%/+12.8%/+12.9%，
    // 攻击 +9.2%/+9.9%/+9.6%，精英率 15.8%→18.0%/23.8%→27.0%/31.7%→36.0%，
    // 精英个体血攻再 ×1.08/×1.10/×1.12，移速/Boss CD/药水回复/药水价见各行。
    val MON_HP = floatArrayOf(0.75f, 1.62f, 2.18f, 2.75f)     // v4.76: 普通 1.45→1.62 困难 1.95→2.18 噩梦 2.45→2.75
    val BOSS_HP = floatArrayOf(0.75f, 1.65f, 2.12f, 2.62f)    // v4.76: 普通 1.45→1.65 困难 1.88→2.12 噩梦 2.32→2.62
    val ATK = floatArrayOf(0.8f, 1.42f, 1.78f, 2.06f)         // v4.76: 普通 1.30→1.42 困难 1.62→1.78 噩梦 1.88→2.06
    val GOLD = floatArrayOf(0.85f, 1f, 1.3f, 1.6f)            // 收益冻结不补偿
    val XP = floatArrayOf(0.85f, 1f, 1.25f, 1.5f)             // 同上冻结（曲线本身见 XpLogic）
    val ELITE_MUL = floatArrayOf(1f, 1.50f, 2.25f, 3.00f)     // v4.76: 普通房混精英 15.8%→18.0% / 23.8%→27.0% / 31.7%→36.0%
    val ELITE_CAP = floatArrayOf(0.45f, 0.52f, 0.60f, 0.75f)  // v4.76: 普通 50%→52% 困难 56%→60% 噩梦 72%→75%
    val ELITE_STAT = floatArrayOf(1f, 1.08f, 1.10f, 1.12f)    // v4.76 新增: 精英个体血/攻乘区（简单恒 1）
    val SPEED = floatArrayOf(1f, 1.14f, 1.18f, 1.21f)         // v4.76: 普通 ×1.12→×1.14 困难 ×1.15→×1.18 噩梦 ×1.18→×1.21
    val BOSS_CD = floatArrayOf(1f, 0.80f, 0.78f, 0.76f)       // v4.76: Boss 招式 CD 普通 ×0.85→×0.80 困难 ×0.82→×0.78 噩梦 ×0.80→×0.76(预警不变)
    val SHARDS = floatArrayOf(1f, 1f, 1.25f, 1.85f)           // 残响冻结
    val POTION_HEAL_MUL = floatArrayOf(1f, 0.72f, 0.70f, 0.66f)  // v4.76: 药水回复普通 32%→28.8% 困难 31.2%→28% 噩梦 30%→26.4%(大药水同口径)
    val POTION_PRICE_ADD = intArrayOf(0, 9, 9, 9)             // v4.76: 商店药水价非简单 28→31 金(深层价同 +9)
    private fun at(t: FloatArray, diff: Int): Float = t[diff.coerceIn(0, t.size - 1)]
    fun monHp(diff: Int): Float = at(MON_HP, diff)
    fun bossHp(diff: Int): Float = at(BOSS_HP, diff)
    fun atk(diff: Int): Float = at(ATK, diff)
    fun gold(diff: Int): Float = at(GOLD, diff)
    fun xp(diff: Int): Float = at(XP, diff)
    fun eliteMul(diff: Int): Float = at(ELITE_MUL, diff)
    fun eliteStat(diff: Int): Float = at(ELITE_STAT, diff)
    fun eliteCap(diff: Int): Float = at(ELITE_CAP, diff)
    fun speed(diff: Int): Float = at(SPEED, diff)
    fun bossCd(diff: Int): Float = at(BOSS_CD, diff)
    fun shards(diff: Int): Float = at(SHARDS, diff)
    fun potionHealMul(diff: Int): Float = at(POTION_HEAL_MUL, diff)
    fun potionPriceAdd(diff: Int): Int = POTION_PRICE_ADD[diff.coerceIn(0, POTION_PRICE_ADD.size - 1)]
    /** v4.53 修复轮：旧档继续/每日口径提示文案（评审团首评共识：新旧系数混值
     *  与历史最佳口径变化须前置明示，不让玩家当 bug）。 */
    const val NOTICE = "v4.76 难度与升级节奏再提升：非简单档升级所需经验大幅上调、怪物与精英/Boss 更强、药水回复收紧（简单档不变）；旧存档可直接继续"
    const val DAILY_NOTICE = "注：v4.76 起普通档难度与升级曲线再提升（同种子地形布局不变、怪构成/数值与升级节奏可不同），与旧版本历史最佳非同一口径。"
    /** 普通房混精英基础概率（f4 起，试炼/NG/契约/每周增量在调用点另叠）。 */
    fun eliteBaseP(diff: Int): Float = 0.12f * eliteMul(diff)
}

object BalanceLogic {
    const val DEEP_TAPER_FLOOR = 20      // 主线终点：此层及以内一切逐值不变
    const val DEEP_HP_RATE = 0.062f      // 10-20 层深层血斜率（v4.39 现行）
    const val DEEP_HP_RATE_LATE = 0.04f  // 20 层后斜率收敛（治二次膨胀）
    const val ELITE_DEEP_RATE = 0.02f
    const val ELITE_DEEP_RATE_LATE = 0.01f
    const val BOSS_ATK_PER_FLOOR = 0.8f
    const val BOSS_ATK_PER_FLOOR_LATE = 0.5f
    const val DEEP_REWARD_PER_FLOOR = 0.0125f  // 20 层后金币/经验每层 +1.25%（修复轮: 首评共识1%追赶武器价不足）
    const val DEEP_REWARD_CAP = 1.6f
    const val POTION_PRICE_BASE = 22
    const val POTION_PRICE_LATE_CAP = 18      // 深层药水价增量封顶（f50=40，修复轮斜率加大）
    // v4.56：怪物工厂魔法数收口（原内联 makeMonster/bossHpScale，逐值等价零改动）
    const val MON_HP_FLOOR_RATE = 0.17       // 非 Boss 血量层成长（v4.38：0.15->0.17 修后期 TTK 塌陷）
    const val ELITE_HP_BASE = 1.7            // 精英血倍率基数（早层平滑削 f4 断崖）
    const val ELITE_HP_PER_FLOOR = 0.05
    const val ELITE_HP_MIN = 1.87
    const val ELITE_HP_MAX = 2.2
    const val ELITE_ATK_MUL = 1.3f           // 精英攻击倍率
    const val MON_ATK_FLOOR_DIV = 3          // 非 Boss 攻击层补正 = effFloor/3（整数除）
    const val BOSS_HP_RATE_OGRE = 0.64       // v4.38：Boss 血 +约8% 拉长决战
    const val BOSS_HP_RATE_DEMON = 0.375
    // v4.57：伤害浮动百分比（旧扣防后 +0..2 均值 +1；新 ±5% + 均值补偿 +1）
    const val DMG_FLOAT_PCT = 0.05f
    const val DMG_FLOAT_MEAN_COMP = 1

    /** v4.57 伤害浮动纯函数：base=乘区后原始伤害，r∈[0,1) 均匀随机。
     *  dmg = max(1, round(base×(1±5%)) + 1 − def)。均值≈base+1−def，
     *  与旧 round(base)−def+U{0,1,2} 均值（round(base)−def+1）差 ≤0.5 取整；
     *  浮动幅度随伤害量走（raw50 约 ±2.5、raw5 取整后近乎恒定，均值不降）。 */
    fun damageAfterFloat(base: Float, def: Int, r: Float): Int =
        maxOf(1, kotlin.math.round(base * (1f - DMG_FLOAT_PCT + 2f * DMG_FLOAT_PCT * r)).toInt()
            + DMG_FLOAT_MEAN_COMP - def)

    /** 非 Boss 血量层倍率：1 + 0.17×(effFloor-1)。 */
    fun monHpFloorMul(effFloor: Int): Double = 1.0 + MON_HP_FLOOR_RATE * (effFloor - 1)

    /** 精英血倍率：min(2.2, max(1.87, 1.7 + 0.05×effFloor))（f4=1.9 / f10+=2.2）。 */
    fun eliteHpMul(effFloor: Int): Double =
        minOf(ELITE_HP_MAX, maxOf(ELITE_HP_MIN, ELITE_HP_BASE + ELITE_HP_PER_FLOOR * effFloor))

    /** 非 Boss 攻击层补正：effFloor/3 整数除。 */
    fun monAtkFloorBonus(effFloor: Int): Int = effFloor / MON_ATK_FLOOR_DIV

    /** 深层血系数：10 层内 1.0，10-20 层斜率 0.062，20 层后 0.04。
     *  f20=1.62（不变）/ f30=2.02（旧 2.24，-9.8%）/ f50=2.82（旧 3.48，-19%）。 */
    fun deepHpMul(fl: Int): Float = when {
        fl <= 10 -> 1f
        fl <= DEEP_TAPER_FLOOR -> 1f + DEEP_HP_RATE * (fl - 10)
        fl <= 50 -> 1f + DEEP_HP_RATE * 10 + DEEP_HP_RATE_LATE * (fl - DEEP_TAPER_FLOOR)
        // 修复轮三段斜率: 50层后0.025, f100=4.07(旧6.58)防无尽远期再二次膨胀
        else -> 1f + DEEP_HP_RATE * 10 + DEEP_HP_RATE_LATE * 30 + 0.025f * (fl - 50)
    }

    /** 精英深层系数：同口径收敛，f20=1.20 不变 / f50=1.50（旧 1.80）。 */
    fun eliteDeepMul(fl: Int): Float = when {
        fl <= 10 -> 1f
        fl <= DEEP_TAPER_FLOOR -> 1f + ELITE_DEEP_RATE * (fl - 10)
        fl <= 50 -> 1f + ELITE_DEEP_RATE * 10 + ELITE_DEEP_RATE_LATE * (fl - DEEP_TAPER_FLOOR)
        else -> 1f + ELITE_DEEP_RATE * 10 + ELITE_DEEP_RATE_LATE * 30 + 0.005f * (fl - 50)
    }

    /** Boss 攻击层补正：锚点到 20 层 0.8/层（现行逐值），20 层后 0.5/层。
     *  魔王 f20=+8 不变 / f50=+23（旧 +32）。 */
    fun bossAtkBonus(fl: Int, anchor: Int): Int {
        val early = maxOf(0, minOf(fl, DEEP_TAPER_FLOOR) - anchor)
        val late = maxOf(0, fl - DEEP_TAPER_FLOOR)
        return kotlin.math.round(BOSS_ATK_PER_FLOOR * early + BOSS_ATK_PER_FLOOR_LATE * late).toInt()
    }

    /** 深层奖励系数（金币/经验）：20 层内 1.0，之后每层 +1.25% 封顶 ×1.6
     *  （v4.56 注释对齐实现）。f30=1.125 / f50=1.375，与武器价涨幅部分对齐。 */
    fun deepRewardMul(fl: Int): Float =
        if (fl <= DEEP_TAPER_FLOOR) 1f
        else minOf(DEEP_REWARD_CAP, 1f + DEEP_REWARD_PER_FLOOR * (fl - DEEP_TAPER_FLOOR))

    /** 商店药水价：20 层内 22 不变，之后每层 +0.6（整数 (f-20)*3/5）
     *  封顶 +18（f50=40；v4.56 注释对齐实现）。药水回复随血量成长，
     *  价格此前恒定、深层近乎白送。 */
    fun potionPrice(fl: Int): Int =
        POTION_PRICE_BASE + if (fl <= DEEP_TAPER_FLOOR) 0
        else minOf(POTION_PRICE_LATE_CAP, (fl - DEEP_TAPER_FLOOR) * 3 / 5)
}


/** v4.47 无障碍（评审团清单轮 4/5 共识，Kimi 主推每日分享留后续；纯逻辑 JVM 可测）：
 *  审计真值：此前无任何震动（面板假设的固定震动不存在）、字号阶梯集中 UiKit、
 *  受击红闪 alpha 上限 72、怪闪白 225、低血红晕 0.8Hz 脉动、减震/色盲已有。
 *  本版三件套全部只动设置/表现层：字号三档（界面文本）、震动三档（新增，
 *  默认轻档）、减少闪烁开关（默认关）。战斗数值/生成随机流/存档格式零改动，
 *  设置存 prefs 不入存档（与减震/色盲同仓）。 */
object A11yLogic {
    val FONT_NAMES = arrayOf("标准 100%", "大 115%", "特大 130%")
    val FONT_SCALES = floatArrayOf(1f, 1.15f, 1.3f)
    const val FONT_DEFAULT_TIER = 0
    fun fontScale(tier: Int): Float = FONT_SCALES[tier.coerceIn(0, FONT_SCALES.size - 1)]
    /** 界面字号缩放：base 为 UiKit 阶梯 sp；标题/正文/次级/微字走此口径，
     *  展示大字（游戏名/评级/字形图标）不缩放防溢出。 */
    fun scaledSp(base: Float, tier: Int): Float = base * fontScale(tier)

    val HAPTIC_NAMES = arrayOf("关", "轻", "标准")
    const val HAPTIC_DEFAULT_TIER = 1   // 新增功能默认轻档：有反馈不扰人，可关
    const val HAPTIC_HURT = 1
    const val HAPTIC_CRIT = 2
    const val HAPTIC_BOSS = 3
    const val HAPTIC_MIN_GAP_MS = 120L  // 连发节流：散射/多段命中不连震
    /** 事件震动时长 ms：关档恒 0；轻/标准两档，Boss 狂暴最长。 */
    fun hapticMs(kind: Int, tier: Int): Long {
        val t = tier.coerceIn(0, 2)
        if (t == 0) return 0L
        return when (kind) {
            HAPTIC_HURT -> if (t == 1) 35L else 70L
            HAPTIC_CRIT -> if (t == 1) 20L else 45L
            HAPTIC_BOSS -> if (t == 1) 70L else 140L
            else -> 0L
        }
    }
    /** 节流判定：距上次震动不足 MIN_GAP 不再震（Boss 事件豁免，阶段转换必达）。 */
    fun hapticAllowed(kind: Int, lastMs: Long, nowMs: Long): Boolean =
        kind == HAPTIC_BOSS || lastMs <= 0L || nowMs - lastMs >= HAPTIC_MIN_GAP_MS

    /** 减少闪烁：受击红闪 alpha 上限 72→26（约 10% 不透明度），怪闪白乘 0.35，
     *  低血红晕改静态弱框（不再脉动）。默认关，开启才降。 */
    const val FLASH_ALPHA_NORMAL = 72
    const val FLASH_ALPHA_REDUCED = 26
    fun flashAlphaCap(reduceFlash: Boolean): Int =
        if (reduceFlash) FLASH_ALPHA_REDUCED else FLASH_ALPHA_NORMAL
    fun monsterFlashMul(reduceFlash: Boolean): Float = if (reduceFlash) 0.35f else 1f
    fun lowHpPulse(reduceFlash: Boolean, pulse01: Float): Float =
        if (reduceFlash) 0f else pulse01.coerceIn(0f, 1f)
}

/** v4.48 每日挑战码与同种子对比（评审团清单轮 4/5 共识，MiMo 主推精英词缀留后续；纯逻辑 JVM 可测）：
 *  审计真值：海报存相册（v4.12/4.20）、种子码长按复制（v3.22）、每日最佳层/击杀/通关已在；
 *  缺的是系统分享出口、可导入的机器可读结果、同种子历史对照。本版只补这三件：
 *  挑战码 D1.<种子码>.<通关0/1>.<层>.<击杀>.<用时秒>.<CRC16>，CRC 只防截断/抄错、不宣称防伪；
 *  用时沿用结算墙钟口径（含暂停，与「本局用时」同源，不冒充有效局内时间）。
 *  历史存 prefs（daily_history_<日期>，近 5 次），不入游戏存档；战斗数值/生成随机流零改动。 */
object ChallengeLogic {
    data class Result(val seedCode: String, val victory: Boolean, val floor: Int,
                      val kills: Int, val elapsedSec: Long) {
        /** 种子码解出的开局参数（角色/日期种子）；构造时已校验，恒非空。 */
        val params: Game.SeedParams get() = Game.decodeSeedCode(seedCode)!!
        val dateKey: String get() = params.seed.toString().padStart(8, '0')
    }
    const val HISTORY_MAX = 5
    fun historyKey(dateKey: String) = "daily_history_$dateKey"
    fun targetKey(dateKey: String) = "daily_target_$dateKey"

    /** CRC-16/CCITT-FALSE（多项式 0x1021，初值 0xFFFF）。 */
    fun crc16(s: String): Int {
        var crc = 0xFFFF
        for (ch in s) {
            crc = crc xor (ch.code shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xFFFF
        }
        return crc
    }
    const val ELAPSED_UNKNOWN = 9999999L   // v4.64：旧档无历史时长的哨兵（不判胜）
    fun encode(r: Result): String {
        val sec = if (r.elapsedSec < 0) ELAPSED_UNKNOWN else r.elapsedSec
        val body = "D1.${r.seedCode}.${if (r.victory) 1 else 0}.${r.floor}.${r.kills}.$sec"
        return body + "." + crc16(body).toString(16).uppercase().padStart(4, '0')
    }
    /** 从整段粘贴文本里提取并校验挑战码：格式/CRC/种子码/范围任一不过返回 null。
     *  只认每日模式种子码（同种子对比的前提是同日同局）。 */
    fun decode(raw: String): Result? {
        val m = Regex("""D1\.([0-9A-Za-z\-]{20,24})\.([01])\.(\d{1,3})\.(\d{1,6})\.(\d{1,7})\.([0-9A-Fa-f]{4})""")
            .find(raw) ?: return null
        val seedCode = m.groupValues[1].uppercase().replace("-", "")
        if (seedCode.length != 20) return null
        val params = Game.decodeSeedCode(seedCode) ?: return null
        if (params.mode != Game.MODE_DAILY) return null
        val floor = m.groupValues[3].toInt(); val kills = m.groupValues[4].toInt()
        val sec = m.groupValues[5].toLong()
        if (floor !in 1..Game.MAX_FLOOR || kills !in 0..999999 || (sec !in 0..604800L && sec != ELAPSED_UNKNOWN)) return null
        val r = Result(seedCode, m.groupValues[2] == "1", floor, kills, if (sec == ELAPSED_UNKNOWN) -1 else sec)
        if (encode(r).substringAfterLast('.') != m.groupValues[6].uppercase()) return null
        return r
    }
    /** 胜负判定：通关 > 到达层 > 击杀 > 用时短。返回 1 本局胜 / 0 平 / -1 对方胜。 */
    fun verdict(mine: Result, other: Result): Int {
        if (mine.victory != other.victory) return if (mine.victory) 1 else -1
        if (mine.floor != other.floor) return if (mine.floor > other.floor) 1 else -1
        if (mine.kills != other.kills) return if (mine.kills > other.kills) 1 else -1
        if (mine.elapsedSec >= 0 && other.elapsedSec >= 0 && mine.elapsedSec != other.elapsedSec)
            return if (mine.elapsedSec < other.elapsedSec) 1 else -1   // v4.64 任一时长未知不以用时判胜
        return 0
    }
    fun resultLine(r: Result): String {
        val dk = r.dateKey
        return "${dk.substring(0, 4)}-${dk.substring(4, 6)}-${dk.substring(6, 8)} · " +
            "${Game.CHAR_NAMES[r.params.char]} · " +
            (if (r.victory) "通关" else "到达第 ${r.floor} 层") +
            " · 击杀 ${r.kills} · " + if (r.elapsedSec < 0) "用时未知（旧档续玩）" else "用时 ${Game.fmtRunTime(r.elapsedSec * 1000)}"
    }
    /** 对比行（结算页/导入后展示）：结论 + 三项差值，不只靠颜色表意。 */
    fun compareLines(mine: Result, other: Result, otherLabel: String): List<String> {
        val head = when (verdict(mine, other)) {
            1 -> "🏆 本局胜过$otherLabel"
            -1 -> "本局暂逊于${otherLabel}——同种子再战一局？"
            else -> "🤝 与${otherLabel}完全打平"
        }
        fun diff(label: String, a: Long, b: Long, unit: String, lowerBetter: Boolean = false): String {
            val d = a - b
            val tag = when {
                d == 0L -> "持平"
                (d > 0) != lowerBetter -> "领先 ${kotlin.math.abs(d)}$unit"
                else -> "落后 ${kotlin.math.abs(d)}$unit"
            }
            return "${label}：本局 $a$unit / $otherLabel $b$unit（$tag）"
        }
        return listOf(head, "${otherLabel}：${resultLine(other)}",
            diff("层数", mine.floor.toLong(), other.floor.toLong(), " 层"),
            diff("击杀", mine.kills.toLong(), other.kills.toLong(), ""),
            if (mine.elapsedSec < 0 || other.elapsedSec < 0) "用时：一方为旧档续玩、历史时长未知，不参与判定"
            else diff("用时", mine.elapsedSec, other.elapsedSec, " 秒", lowerBetter = true),
            "（用时为墙钟含暂停，双方同口径）")
    }
    /** 分享文本：人读战报 + 机器可读挑战码（对方粘贴导入即可对照）。 */
    fun shareText(r: Result): String =
        "【地牢探险·每日挑战】${resultLine(r)}\n" +
        "同一地牢，比我更深？在游戏「每日挑战」里导入挑战码对照：\n${encode(r)}"
    /** 导入失败定位：0=可解码 1=文本里没有挑战码 2=有码但校验未过（格式/CRC/范围/非每日）。 */
    fun decodeErrorKind(raw: String): Int = when {
        decode(raw) != null -> 0
        !raw.contains("D1.") -> 1
        else -> 2
    }
    /** 历史串（分号分隔挑战码，最新在前）解析：坏条目跳过不崩。 */
    fun parseHistory(raw: String?): List<Result> =
        raw?.split(';')?.mapNotNull { decode(it) } ?: emptyList()
    /** 写入一条历史：去重（同码不重复）、截断近 HISTORY_MAX 次，返回新串。 */
    fun pushHistory(raw: String?, r: Result): String {
        val code = encode(r)
        val old = parseHistory(raw).map { encode(it) }.filter { it != code }
        return (listOf(code) + old).take(HISTORY_MAX).joinToString(";")
    }
    /** 历史最佳（按 verdict 排序取最强；空返回 null）。 */
    fun bestOf(list: List<Result>): Result? =
        list.maxWithOrNull { a, b -> verdict(a, b) }
}

/** v4.49 新手第二局牵引 + 职业存活矩阵（评审团清单轮 3/5 共识：GLM 职业存活
 *  矩阵 / DeepSeek+Kimi 新手第二局，MiMo 主推宠物套装留后续，MiniMax 空回复；
 *  纯逻辑 JVM 可测）：审计真值——7 角色全部直接可选、无解锁门槛（Kimi「降解锁
 *  层数」不成立）；承伤账本（v4.41）是单局瞬时量、从不跨局聚合；无分角色
 *  跨局统计；残响六系强化已在、但结算页不报「距下一级还差多少」。本版只补
 *  数据地基与牵引，不凭空调职业数值（无样本先调平衡 = 玄学，GLM 阈值制留待
 *  矩阵有样本后）：①分角色跨局聚合存 prefs char_stat_<i>（局/胜/亡/层和/
 *  最深/七类承伤累计），freshRun 防重同点写入、种子局不计（防刷矩阵）；
 *  ②战绩页「职业存活矩阵」分区（<3 局标样本少，不误导平衡判断）；
 *  ③结算页「下一局目标」卡（图鉴待领/距下一档→未用角色→残响距下一级→
 *  换角色深挖，纯展示）；④连败补给：主线/无尽简单·普通连两局倒在 5 层内，
 *  下一局开局 +1 药水 +10 金币（局外直发、不进生成/掉落流，每日/每周/种子/
 *  连战/远征/困难以上不发，保同种子公平）；⑤残响预览行并入目标卡。
 *  战斗数值/生成随机流/存档格式零改动（药水金币走既有字段入档）。 */
object RetentionLogic {
    const val SUPPLY_STREAK_NEED = 2     // 连败局数门槛
    const val SUPPLY_FLOOR_MAX = 5       // 倒在此层及以内算「早夭」
    const val SUPPLY_POTIONS = 1
    const val SUPPLY_GOLD = 10
    const val MATRIX_MIN_SAMPLE = 3      // 少于此局数标「样本少」
    const val MATRIX_EVAL_SAMPLE = 10    // 达到此局数标「可评估」（阈值制平衡评估节点）

    data class CharStat(val runs: Int = 0, val wins: Int = 0, val deaths: Int = 0,
                        val floorSum: Int = 0, val bestFloor: Int = 0,
                        val taken: List<Int> = List(Game.TAKEN_CAT_NAMES.size) { 0 },
                        val supplyRuns: Int = 0)   // 修复轮：补给局打标，防补给抬升污染均深样本

    fun statKey(char: Int) = "char_stat_$char"
    const val STREAK_KEY = "early_death_streak"
    const val SUPPLY_RUN_KEY = "supply_run_active"   // 本局是否吃了补给（发放置位、结算读后清）

    /** 编码：runs,wins,deaths,floorSum,bestFloor,taken0..6,supplyRuns（坏串解出空统计不崩）。 */
    fun encode(s: CharStat): String =
        (listOf(s.runs, s.wins, s.deaths, s.floorSum, s.bestFloor) + s.taken + s.supplyRuns)
            .joinToString(",")
    fun decode(raw: String?): CharStat {
        val f = raw?.split(',')?.map { it.toIntOrNull() } ?: return CharStat()
        if (f.size != 6 + Game.TAKEN_CAT_NAMES.size || f.any { it == null || it < 0 })
            return CharStat()
        val v = f.filterNotNull()
        return CharStat(v[0], v[1], v[2], v[3], v[4],
            v.subList(5, 5 + Game.TAKEN_CAT_NAMES.size), v.last())
    }

    /** 一局结算并入聚合（depth：连战传轮次、其余传到达层；taken 本局承伤账本）。 */
    fun record(s: CharStat, victory: Boolean, depth: Int, takenByCat: IntArray,
               supply: Boolean = false): CharStat {
        val d = maxOf(0, depth)
        return CharStat(
            runs = s.runs + 1,
            wins = s.wins + if (victory) 1 else 0,
            deaths = s.deaths + if (victory) 0 else 1,
            floorSum = s.floorSum + d,
            bestFloor = maxOf(s.bestFloor, d),
            taken = s.taken.mapIndexed { i, v -> v + maxOf(0, takenByCat.getOrElse(i) { 0 }) },
            supplyRuns = s.supplyRuns + if (supply) 1 else 0)
    }

    /** 平均到达层（一位小数文本；无局返回 —）。 */
    fun avgFloorText(s: CharStat): String =
        if (s.runs <= 0) "—" else {
            val t = s.floorSum * 10 / s.runs
            "${t / 10}.${t % 10}"
        }

    /** 主承伤类别与占比（无承伤返回 null）。 */
    fun topTaken(s: CharStat): Pair<Int, Int>? {
        val total = s.taken.sum()
        if (total <= 0) return null
        val idx = s.taken.indices.maxByOrNull { s.taken[it] } ?: return null
        return idx to (s.taken[idx] * 100 / total)
    }

    /** 战绩页矩阵一行（只读展示；样本少明示，不拿 1 局数据判强弱）。 */
    fun matrixLine(char: Int, s: CharStat): String {
        val name = Game.CHAR_NAMES.getOrElse(char) { "?" }
        if (s.runs <= 0) return "$name · 未出战"
        val top = topTaken(s)?.let { " · 主承伤${Game.TAKEN_CAT_NAMES[it.first]} ${it.second}%" } ?: ""
        val sample = when {
            s.runs < MATRIX_MIN_SAMPLE -> "（样本少）"
            s.runs >= MATRIX_EVAL_SAMPLE -> "（可评估）"
            else -> ""
        }
        val supply = if (s.supplyRuns > 0) " · 补给${s.supplyRuns}局" else ""
        return "$name · ${s.runs}局 胜${s.wins} · 均深 ${avgFloorText(s)} 层 · 最深 ${s.bestFloor}$top$supply$sample"
    }

    /** 早夭连败计数推进：通关或深入过 5 层清零，5 层内战死 +1。 */
    fun nextStreak(cur: Int, victory: Boolean, depth: Int): Int =
        if (victory || depth > SUPPLY_FLOOR_MAX) 0 else maxOf(0, cur) + 1

    /** 补给资格：连败达门槛 + 主线/无尽 + 简单/普通 + 非种子局（同种子公平）。 */
    fun supplyEligible(streak: Int, mode: Int, diff: Int, seeded: Boolean): Boolean =
        streak >= SUPPLY_STREAK_NEED && !seeded &&
            (mode == Game.MODE_STORY || mode == Game.MODE_ENDLESS) &&
            diff <= Game.DIFF_NORMAL

    /** 残响距下一级强化（六系取最便宜的下一级）：全满返回 null；
     *  返回 (系下标, 还差残响)——还差 <=0 表示现在就升得起。 */
    fun cheapestNextMeta(levels: IntArray, balance: Int): Pair<Int, Int>? {
        var best: Pair<Int, Int>? = null
        for (i in levels.indices) {
            val lv = levels[i]
            if (lv >= Game.META_MAX_LV) continue
            val gap = Game.META_COSTS[lv] - balance
            if (best == null || gap < best.second) best = i to gap
        }
        return best
    }

    /** 结算「下一局目标」：按牵引力排序只给一个明确目标 + 残响预览行。
     *  codexClaim>0 待领优先；codexToNext 1..5 距下一档；unusedChar 未用角色；
     *  否则残响目标；全满给换角色深挖。纯展示不改任何数值。 */
    fun nextGoalLines(codexClaimShards: Int, codexToNext: Int, unusedChar: Int,
                      metaLevels: IntArray, shardBalance: Int): List<String> {
        val lines = ArrayList<String>()
        val nextMeta = cheapestNextMeta(metaLevels, shardBalance)
        lines += when {
            codexClaimShards > 0 ->
                "🎯 下一局目标：图鉴有 $codexClaimShards 残响待领——回主页图鉴页领取，再开一局。"
            codexToNext in 1..5 ->
                "🎯 下一局目标：图鉴距下一档奖励只差 $codexToNext 项——再打一局大概率点亮。"
            unusedChar in Game.CHAR_NAMES.indices ->
                "🎯 下一局目标：还没用过「${Game.CHAR_NAMES[unusedChar]}」——换个角色，同一地牢另一种打法。"
            nextMeta != null && nextMeta.second <= 0 ->
                "🎯 下一局目标：残响已够升「${Game.META_NAMES[nextMeta.first]}」一级——回主页强化后再战。"
            nextMeta != null ->
                "🎯 下一局目标：再攒 ${nextMeta.second} 残响可升「${Game.META_NAMES[nextMeta.first]}」——一局的量。"
            else ->
                "🎯 下一局目标：六系强化已全满——换个角色冲更深层，或去每日挑战同种子比一比。"
        }
        if (nextMeta != null)
            lines += "残响预览：余额 $shardBalance · 最便宜下一级「${Game.META_NAMES[nextMeta.first]}」" +
                if (nextMeta.second <= 0) "现在就升得起。" else "还差 ${nextMeta.second}。"
        return lines
    }
}
