package com.chang.dungeoncrawl

/**
 * v4.29 存档可靠性纯逻辑（无 Android 依赖，JVM 自测直测）：
 * 三槽（主/备/tmp）选档与写档轮换决策。存储与探针校验由 MainActivity 适配：
 * probe = 用一次性探针 Game 跑完整 deserialize（不碰活局）。
 * 存档格式零改动，只加备份/恢复语义。
 */
object SaveLogic {

    // ---- v4.60 模式独立存档槽（用户指定：不同模式存档互不覆盖）----
    // 槽位 id：0..7 = 八模式（Game.MODE_*，v4.79 大地图探索=6、v4.88 竞技场=7），
    // 8 = 种子局独立槽（不占模式槽，新种子局只覆盖旧种子局）。每槽独立三键
    // （主/备/tmp 原子写口径不变）。v4.88 种子槽 id 由 7 改 8，但键名
    // run_v4_seed 不变，旧种子档零迁移；竞技场用新键 run_v4_m7，不覆盖任何旧槽。
    const val SLOT_SEED = 8
    const val SLOT_COUNT = 9
    fun slotId(mode: Int, seeded: Boolean): Int =
        if (seeded) SLOT_SEED else mode.coerceIn(0, 7)
    /** 槽位三键（main, bak, tmp）。 */
    fun slotKeys(slot: Int): Triple<String, String, String> {
        val base = if (slot == SLOT_SEED) "run_v4_seed" else "run_v4_m${slot.coerceIn(0, 7)}"
        return Triple(base, base + "_bak", base + "_tmp")
    }
    /** v4.59 及以前单槽旧键（迁移来源，迁移后全清防复活）。 */
    val LEGACY_KEYS = Triple("run_v4", "run_v4_bak", "run_v4_tmp")
    /** 迁移冲突时旧档留底键（目标槽已有可读档时旧组不静默丢弃，留一版）。 */
    const val LEGACY_ORPHAN_KEY = "run_v4_legacy_orphan"

    /** 三槽快照；null/空串 = 无档。 */
    data class Slots(val main: String?, val bak: String?, val tmp: String?)

    enum class Source { TMP, MAIN, BAK, NONE }

    /**
     * 选档决策：
     * - source/value：应读的槽与文本（NONE 时 value=null）；
     * - clearTmp：tmp 已无用（坏档/与主档相同/已被提升）应清；
     * - clearAll：三槽全坏/全空且有残留，应全清防假「继续」与旧档复活；
     * - hadAny：三槽曾有非空残留（决定是否提示损坏）。
     */
    data class LoadDecision(
        val source: Source,
        val value: String?,
        val clearTmp: Boolean,
        val clearAll: Boolean,
        val hadAny: Boolean,
    )

    private fun present(s: String?) = !s.isNullOrEmpty()

    /**
     * 选档顺序（新→旧）：tmp（写档中途被杀时最新好档）> 主 > 备。
     * tmp 能完整解析且与主档不同 → 它是提升前被杀的最新档，优先恢复；
     * tmp 与主档相同 → 提升已完成一半的残留，读主档并清 tmp；
     * tmp 坏 → 清掉，不影响主/备。
     */
    fun chooseLoad(slots: Slots, probe: (String) -> Boolean): LoadDecision {
        val hadAny = present(slots.main) || present(slots.bak) || present(slots.tmp)
        val tmpOk = present(slots.tmp) && probe(slots.tmp!!)
        if (tmpOk && slots.tmp != slots.main) {
            return LoadDecision(Source.TMP, slots.tmp, clearTmp = true, clearAll = false, hadAny = true)
        }
        val clearTmp = present(slots.tmp) // 坏 tmp 或与主档相同的残留 tmp 都清
        if (present(slots.main) && probe(slots.main!!)) {
            return LoadDecision(Source.MAIN, slots.main, clearTmp, clearAll = false, hadAny = true)
        }
        if (present(slots.bak) && slots.bak != slots.main && probe(slots.bak!!)) {
            return LoadDecision(Source.BAK, slots.bak, clearTmp, clearAll = false, hadAny = true)
        }
        // 三槽无一可读：有残留则全清（坏 bak 残留会让 hasSaveRun 假阳性、旧档复活）
        return LoadDecision(Source.NONE, null, clearTmp = false, clearAll = hadAny, hadAny = hadAny)
    }

    /** hasSaveRun 与真实可读性对齐：任一槽能完整解析才算有档（探针校验，无副作用）。 */
    fun hasReadableSave(slots: Slots, probe: (String) -> Boolean): Boolean =
        chooseLoad(slots, probe).source != Source.NONE

    /**
     * 写档轮换决策：
     * - clearAll：新档为空（结算/死亡）→ 三槽全清，防 bak 旧档复活；
     * - abort：新档探针不过 → 放弃本次写入，主/备原样保留；
     * - bakToWrite：提升时备份槽应写的值；null = 应清备份槽（无已验证好档可备）。
     *   旧主档转 bak 前先探针校验：坏主档不覆盖好 bak；旧主档坏则保留原 bak
     *   （原 bak 也坏则清掉，不留假备份）。
     */
    data class SavePlan(val clearAll: Boolean, val abort: Boolean, val bakToWrite: String?)

    fun planSave(oldMain: String?, oldBak: String?, newSave: String,
                 probe: (String) -> Boolean): SavePlan {
        if (newSave.isEmpty()) return SavePlan(clearAll = true, abort = false, bakToWrite = null)
        if (!probe(newSave)) return SavePlan(clearAll = false, abort = true, bakToWrite = null)
        val bak = when {
            present(oldMain) && probe(oldMain!!) -> oldMain
            present(oldBak) && oldBak != oldMain && probe(oldBak!!) -> oldBak
            else -> null
        }
        return SavePlan(clearAll = false, abort = false, bakToWrite = bak)
    }
}
