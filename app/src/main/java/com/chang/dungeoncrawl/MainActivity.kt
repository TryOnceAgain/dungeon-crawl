package com.chang.dungeoncrawl

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * 主界面：开始画面（继续/新开/战绩/检查更新）+ 游戏中 HUD（血条/能量/层数/击杀/金币/
 * 药水/当前武器（稀有度颜色）+ 日志）+ 游戏画布 + 触控区。
 * 游戏内事件（武器宝箱三选一 / 地面武器取舍 / 商人）由 Game 通过 pendingEvent 抛出，这里弹窗处理。
 */
class MainActivity : Activity() {

    // v4.60：模式独立存档槽——每模式（+种子局）独立三键，见 SaveLogic.slotKeys；
    // 旧单槽键仅作迁移来源（SaveLogic.LEGACY_KEYS）
    // v2.2：存档原子写三键——写时先落临时键、读回用探针 Game 校验通过才提升为主键，
    // 提升前把旧主键转存备份键；读档主档解析失败自动回退备份键（见 saveRun/loadRun）
    private fun slotKeys(slot: Int) = SaveLogic.slotKeys(slot)
    // v4.29：写档单线程执行器——commit 同步落盘在后台线程做（5 秒自动存档不卡主线程），
    // 单线程保证多次写档严格按序、不互相覆盖；关键点（切后台/手动保存/回主菜单/清档）
    // 提交后等它落完再继续。守护线程不挡进程退出。
    private val saveExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "dungeon-save").apply { isDaemon = true }
    }
    // v4.29：hasSaveRun 探针结果缓存（键=三槽文本哈希），菜单反复刷新不重复全量解析
    private val hasSaveCache = HashMap<Int, Pair<Int, Boolean>>()   // v4.60: 按槽缓存
    // v4.29 复评修复：写档合并序号——队列里旧的非清档任务若已被更新提交取代直接跳过，
    // 关键点等待不被堆积的自动存档拖长（清档任务永不跳过，防死亡局复活）
    // v4.60：写档序号按槽独立——清/写一槽不误杀他槽待写任务
    private val saveSeq = Array(SaveLogic.SLOT_COUNT) { java.util.concurrent.atomic.AtomicLong(0) }
    // v4.47 无障碍震动消费状态（节流口径在 A11yLogic）
    private var lastHapticSeq = 0
    private var lastHapticMs = 0L

    /** v4.47：消费 Game 震动事件（受击/暴击/Boss 狂暴），档位/节流走 A11yLogic；
     *  无震动硬件或权限异常一律吞掉，绝不带崩游戏。 */
    private fun consumeHaptic() {
        if (game.hapticSeq == lastHapticSeq) return
        lastHapticSeq = game.hapticSeq
        val ms = A11yLogic.hapticMs(game.hapticKind, ControlSettings.hapticTier)
        if (ms <= 0L) return
        val now = System.currentTimeMillis()
        if (!A11yLogic.hapticAllowed(game.hapticKind, lastHapticMs, now)) return
        lastHapticMs = now
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (!vib.hasVibrator()) return
            vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) { }
    }
    // v3.1：图鉴收集（位掩码存 prefs，与成就同属档案数据；不进游戏存档，
    // 结算清档只清上面三个 run 键，图鉴永不随局消失）
    private val CODEX_MON_KEY = "codex_mon"
    private val CODEX_WP_KEY = "codex_wp"
    private val CODEX_SET_KEY = "codex_set"
    private val CODEX_MOD_KEY = "codex_mod"
    // v3.11：图鉴觉醒标记（曾进化过的武器类型位掩码；与 codex_wp 分开存，
    // 不计入图鉴总数——总数口径此前是「曾装备」，觉醒只是条目上的小字标记）
    private val CODEX_EVO_KEY = "codex_evo_wp"
    // v4.8：图鉴天赋页（36 条超 Int 位宽，走 Long 位掩码 codex_talent；
    // 领悟即解锁，计入图鉴总数——总数口径随之扩为五类）
    private val CODEX_TALENT_KEY = "codex_talent"

    private lateinit var game: Game
    private lateinit var prefs: SharedPreferences

    private lateinit var root: FrameLayout
    private lateinit var startLayer: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var bestView: TextView
    private lateinit var startMenu: LinearLayout
    private lateinit var continueBtn: Button
    private lateinit var newBtn: Button
    private lateinit var updateBtn: Button
    private lateinit var settingsBtn: Button
    private lateinit var metaBtn: Button   // v2.1：开始画面「局外成长」入口
    private lateinit var campBtn: Button   // v4.65：开始画面「营地」入口（与设置/局外成长同行三等分）
    private lateinit var achBtn: Button   // v2.5：开始画面「成就」入口
    private lateinit var codexBtn: Button   // v3.1：开始画面「图鉴」入口
    private lateinit var statsBtn: Button   // v3.4：开始画面「战绩」入口（与成就/图鉴同排三等分）
    private lateinit var hofBtn: Button   // v3.22：开始画面「名人堂」入口（档案行改四等分）
    private lateinit var seedBtn: Button   // v3.22：开始画面「种子局」入口（输码开指定局）
    private lateinit var challengeBtn: Button   // v4.48：开始画面「导入挑战码」入口（同种子对照）
    // v2.1：最近一局结算发放的残响与发放后余额（recordRunEnd 写入、showEndDialog 展示）
    private var lastShardsEarned = 0
    private var lastTowerRank = -1   // v4.87：本局无尽爬塔榜名次（1..10，-1=未入榜/非无尽/重复结算）
    private var lastArenaRank = -1   // v4.88：本局竞技场榜名次（同口径）
    // v3.26：最近一局契约带来的残响加成额（带契约结算 − 同参数无契约结算；非血税契约恒 0）
    private var lastContractBonus = 0
    private var lastFactorBonus = 0   // v4.67：因子残响加成（展示量）
    private var importApplied = false   // v4.67：导入成功后旧实例禁写档（防 onPause 写回旧局）
    // v4.9：最近一局每周脆皮英雄带来的残响加成额（展示量，结算页用；发放块内算）
    private var lastWeeklyBonus = 0
    // v4.14：最近一局献祭祭坛换得的残响加发额（展示量，结算页用；发放块内并入总额）
    private var lastSacrificeBonus = 0
    private var lastShardsBalance = 0
    // v2.5：最近一局结算中新解锁的成就 id（recordRunEnd 写入、showEndDialog 单列一行展示）
    private var lastRunNewAch: List<Int> = emptyList()
    // v4.46：图鉴结算展示量（recordRunEnd 写入、showEndDialog 展示）
    private var lastCodexNew = 0          // 本局新点亮条数
    private var lastCodexClaimShards = 0  // 当前可领图鉴奖励残响（0=无）
    private var lastCodexBonus = 0        // 本局图鉴档位残响加成额
    // v1.10.0：按键位置编辑模式的顶部工具条（完成/恢复默认位置）与设置弹窗防重入
    private lateinit var editBar: LinearLayout
    private var settingsDialog: Dialog? = null
    private lateinit var crashBtn: TextView
    private lateinit var hud: LinearLayout
    // v3.8：三行布局提为字段——闲置淡出要分别给血/蓝条行与信息行设 alpha
    private lateinit var hpRow: LinearLayout
    private lateinit var enRow: LinearLayout
    private lateinit var infoRow: LinearLayout
    private lateinit var hpBar: SegmentBarView
    private lateinit var hpIcon: ImageView
    private lateinit var hpText: TextView
    private lateinit var enBar: SegmentBarView
    private lateinit var enText: TextView
    private lateinit var xpBar: SegmentBarView
    // v3.8：HUD 瘦身——等级圆徽（经验细条贴其下）+ 血条右侧状态标记排 + 委托浮现提示
    private lateinit var levelBadge: TextView
    private lateinit var badgeBox: LinearLayout
    private lateinit var questToast: TextView
    private var lastBadgeKey = ""
    private var lastQuestText: String? = null
    private var questShownAtMs = 0L
    private var questToastShown = false
    // v3.8：顶栏闲置淡出（3 秒无操作/无受伤 → 信息区 55%；血条本体下限 85%）
    private var lastHudActiveMs = 0L
    private var lastHpSeen = -1
    private var hudFadeCur = 1f
    // v3.8：状态栏安全区（px）与 HUD 实测高度同步（minimap/浮条/暂停键都按它定位）
    private var statusInsetPx = 0
    private var lastHudHeightSeen = -1
    private var lastPausePosKey = ""
    private lateinit var goldPill: LinearLayout
    private lateinit var goldText: TextView
    private var prevGold = -1
    private lateinit var infoText: TextView
    private lateinit var weaponSlot: LinearLayout
    private lateinit var weaponGlyph: FrameLayout
    private var weaponGlyphKey = ""
    private lateinit var weaponText: TextView
    // v4.3：副武器小槽（武器槽右侧小框：⇄ + glyph + 短名，无副武器时 GONE）
    private lateinit var subWeaponSlot: LinearLayout
    private lateinit var subWeaponText: TextView
    private lateinit var logToast: TextView
    private var lastLogText = ""
    // v3.28：主题名横幅（与 logToast 同款表面：限宽/底板/硬阴影、3.2 秒后 600ms 淡出）
    // + 上次已播报主题（-1 = 本次进游戏还没播过，enterGame 重置）
    private lateinit var themeBanner: TextView
    private var lastThemeSeen = -1   // 仅主题横幅口径（v4.76 起音轨走 lastBgmTrack）
    private var lastBgmTrack = -1     // v4.76 场景 BGM 现行轨，变化才切
    private val themeFadeRunnable = Runnable {
        if (::themeBanner.isInitialized && themeBanner.visibility == View.VISIBLE) {
            themeBanner.animate().alpha(0f).setDuration(600).withEndAction {
                themeBanner.visibility = View.GONE
            }.start()
        }
    }
    private val logFadeRunnable = Runnable {
        if (::logToast.isInitialized && logToast.visibility == View.VISIBLE) {
            logToast.animate().alpha(0f).setDuration(600).withEndAction {
                logToast.visibility = View.GONE
            }.start()
        }
    }
    private lateinit var gameView: GameView
    private lateinit var controlsView: ControlsView
    private lateinit var pauseBtn: Button
    private lateinit var attrBadge: TextView   // v3.9：未分配属性点角标（贴暂停键右上，>0 才显示）
    private lateinit var charRow: LinearLayout
    private lateinit var charDesc: TextView
    private val charBtns = ArrayList<LinearLayout>()
    private val charNameViews = ArrayList<TextView>()
    private var selectedChar = Game.CHAR_KNIGHT
    // v1.8.2：难度选择（选人界面三档，默认普通，选择记 prefs；开新局时传入 Game）
    private lateinit var diffRow: LinearLayout
    private val diffBtns = ArrayList<LinearLayout>()
    private val diffNameViews = ArrayList<TextView>()
    private var selectedDifficulty = Game.DIFF_NORMAL
    // v2.0：模式选择（主线 / 无尽，与难度并列、互不冲突，默认主线，选择记 prefs；开新局时传入 Game）
    private lateinit var modeRow: LinearLayout
    private val modeBtns = ArrayList<LinearLayout>()
    private val modeNameViews = ArrayList<TextView>()
    private val modeDescViews = ArrayList<TextView>()   // v4.9：每周卡说明动态显本周规则名
    private var selectedMode = Game.MODE_STORY
    // v3.3：新周目选择（步进器；仅主线模式且已解锁 NG+≥1 时显示，选择记 prefs；开新局时传入 Game）
    private lateinit var ngLabel: View
    private lateinit var ngRow: LinearLayout
    private lateinit var ngValueView: TextView
    private var selectedNg = 0
    // v3.3：最近一局结算中新解锁的周目（0 = 本局无新解锁；recordRunEnd 写入、showEndDialog 展示）
    private var lastNgUnlocked = 0

    private var pauseMenuShowing = false
    private var expeditionDialogShowing = false   // v4.0：远征抉择弹窗在场标志（防 refreshHud 重复弹）
    private var lastAutoSaveMs = 0L

    private var inGame = false
    private var endHandled = false
    // v1.8：全屏文案页（开场导入 / 结局页共用一层）
    private lateinit var storyLayer: FrameLayout
    private lateinit var storyText: TextView
    private var storyPages: Array<String> = emptyArray()
    private var storyPage = 0
    private var storyDone: (() -> Unit)? = null
    private lateinit var storyHint: TextView   // v4.86：序章页码提示（1/5）
    private var storyMarkSeen = false          // v4.86：本轮文案播完/跳过后落已看标记
    private var endingShown = false
    private var eventDialog: Dialog? = null
    private var gachaTenArmedAt = 0L // v4.73：扭蛋十连二次确认待确认时刻（5 秒窗，面板重开清零）
    private var lastDialogKey = ""
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastHudSignature = Long.MIN_VALUE  // v4.34 整型哈希签名
    private var hudForceCounter = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        // v1.7.8：崩溃捕获必须装在任何业务代码之前（堆栈落盘，下次启动可查看）
        CrashLog.install(this)
        super.onCreate(savedInstanceState)
        registerPredictiveBack()  // v4.74：targetSdk36 预测返回默认开启，返回逻辑须走回调
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("dungeon", Context.MODE_PRIVATE)
        // 清掉旧格式进行中存档（v1.6 的 "run_v3" 与更早的 "save"）：按设计不兼容续玩，战绩键保留
        if (prefs.contains("save")) prefs.edit().remove("save").apply()
        if (prefs.contains("run_v3")) prefs.edit().remove("run_v3").apply()
        migrateLegacySave()   // v4.60：旧单槽档归入其模式槽（幂等，见函数注释）
        selectedChar = prefs.getInt("char", Game.CHAR_KNIGHT).coerceIn(0, Game.CHAR_NAMES.size - 1)   // v2.3：放行刺客
        selectedDifficulty = prefs.getInt("difficulty", Game.DIFF_NORMAL).coerceIn(0, 3)   // v3.2：难度扩到 4 档（噩梦=3）
        selectedMode = prefs.getInt("mode", Game.MODE_STORY).coerceIn(0, Game.MODE_NAMES.size - 1)   // v4.9：放行至每周挑战（顺带修复远征选择重启被钳的旧上限）
        selectedNg = prefs.getInt("ng", 0).coerceIn(0, ngMaxUnlocked())   // v3.3：周目选择（上限随解锁进度走）
        // v3.20：启动即按已存开关应用色盲友好色板（设置里切换时也即时应用，两处同口径）
        ControlSettings.ensureLoaded(this)
        Game.applyRarityPalette(ControlSettings.cbPalette)
        ControlSettings.ensureLoaded(this)  // v1.10.0：按键设置在 ControlsView 首帧前就位
        statusInsetPx = statusBarHeightPx()  // v3.8：状态栏安全区（HUD/浮条/暂停键定位共用）
        game = Game()
        // v1.7.8：崩溃快照提供者 + 音效钩子（Game 只报事件名，Sfx 负责播放/节流）
        CrashLog.contextProvider = {
            try {
                "楼层=${game.floor} 角色=${game.character} 武器=${game.weapon.encode()} " +
                    "天赋数=${game.talents.size} state=${game.state} pendingEvent=${game.pendingEvent}"
            } catch (e: Exception) { "(快照失败)" }
        }
        Sfx.init(this)
        game.sfxHook = { name, rate -> Sfx.play(name, rate) }   // v4.81 定向变调透传
        // v2.5：试炼层完成钩子——Game 在 descend 结算试炼犒赏时触发，成就计数在此累计
        game.trialClearHook = { onTrialFloorCleared() }
        // v3.4：下楼钩子——Game 每次成功下楼触发，战绩「总下楼层」在此累计
        game.descendHook = { onDescended() }
        // v2.7：防具穿戴钩子——每次穿戴后判定成就「铁壁」（四槽集满）
        // v3.1：同一钩子顺带标记图鉴套装（穿过的套装任意一件即解锁该套装条目；
        // 地面/宝箱/商店三路穿戴都收口在 equipArmor，一处覆盖）
        game.armorEquipHook = {
            if (game.armorPieces.all { it != null }) achUnlock(Game.ACH_IRONWALL)
            for (p in game.armorPieces) if (p != null && p.setId >= 0) codexMark(CODEX_SET_KEY, p.setId)
        }
        // v3.0：事件抉择钩子——每次完成一次事件抉择（赌徒按注）累计，判定成就「命运之轮」
        game.eventUseHook = { onEventUsed() }
        // v3.1：图鉴三钩子——怪物遭遇（进房标记）/ 武器易主 / 改装件进背包
        game.monsterSeenHook = { t -> onMonsterSeen(t) }
        game.weaponGainHook = { t -> codexMark(CODEX_WP_KEY, t) }
        game.modGainHook = { id -> codexMark(CODEX_MOD_KEY, id) }
        // v4.8：图鉴天赋钩子——领悟即解锁（resolveTalent 收口触发）
        game.talentGainHook = { id -> codexTalentMark(id) }
        // v4.13：武器熟练落盘钩子——Game 节流 flush（每 20 杀/升级/结算/存档）时逐型写 prefs
        game.masteryPersistHook = { t, kills ->
            prefs.edit().putInt("wp_mastery_$t", kills).apply()
        }
        loadMasteryPrefs()   // v4.13：开始页图鉴在开局快照前打开，先灌一次计数免得显示 0
        // v3.11：武器进化钩子——成就「进化者」（首次进化）+ 图鉴该武器条目觉醒标记
        game.evolveHook = { t ->
            achUnlock(Game.ACH_EVOLVE)
            codexMark(CODEX_EVO_KEY, t)
        }
        buildUi()
        gameView.onFrame = { refreshHud(); handlePendingEvent(); consumeHaptic() }  // v4.47
        showStartScreen()
        // 启动后静默检查更新（失败不打扰）；v4.75 商店版编译期关闭自更新，启动不查
        if (!BuildChannel.STORE_BUILD) Updater.check(this, manual = false)
    }

    override fun onPause() {
        super.onPause()
        // v1.7.8（P1 兜底）：切后台先关掉事件弹窗，防帧回调在生命周期边缘 show 弹窗闪退；
        // pendingEvent 还在，回来后 handlePendingEvent 会重新弹
        try { eventDialog?.dismiss() } catch (e: Exception) { }
        if (inGame && game.state == Game.STATE_PLAYING) {
            game.paused = true
            // v4.67：导入已替换档案时旧实例绝不写回旧局
            if (!importApplied) saveRun(sync = true)   // v4.29：切后台关键点，等 commit 落盘再走
        }
        gameView.stopLoop()
        Sfx.onBackground()
    }

    override fun onDestroy() {
        Sfx.release()
        super.onDestroy()
    }

    // ---------------- 存档（Game 只负责序列化，存储归 Activity） ----------------

    /**
     * v2.2 原子写 + v4.29 可靠性专项（存档格式零改动，只加备份/恢复语义；
     * 三槽选档与轮换决策在 SaveLogic 纯逻辑，JVM 故障注入自测直测）：
     * ① 新档先写 tmp 槽并 commit 同步落盘，读回探针 deserialize 校验；
     * ② 旧主档探针验证后才转 bak（坏主档不覆盖好 bak），tmp 提升为主档并 commit；
     * ③ serialize 为空（结算/死亡）三槽全清，防 bak 旧档复活；
     * ④ 读档认 tmp 槽：tmp 是最新好档（提升前被杀）优先恢复并提升留痕，
     *    主坏回退 bak 并修复主档，三槽全坏全清+明确提示，不留假「继续」。
     * 落盘走后台单线程 commit：5 秒自动存档/换层存档不卡主线程；
     * 关键点 sync=true 提交后等落盘（切后台/手动保存/回主菜单/导出/清档）。
     * 任何一步失败只降级（留 tmp 待下次恢复/保留旧档），绝不崩。
     */
    private fun saveRun(sync: Boolean = false): Boolean {   // v4.66：返回落盘成败（手动保存提示用）
        try {
            game.flushMastery()   // v4.13：存档点顺带落盘熟练增量（切后台 onPause 也走这里）
            val s = game.serialize()
            // v4.56：空串（非 PLAYING）默认不清槽——清槽唯一入口是
            // recordRunEnd 的串行清槽；旧版空串经 planSave 清三槽，
            // 任一误触发的 saveRun 都可能抹掉有效进度
            if (s.isEmpty()) return false
            val mustSync = sync
            // v4.60：按本局模式选槽（种子局独立槽），他模式存档分毫不动
            val slot = SaveLogic.slotId(game.mode, game.seededRun)
            val seq = saveSeq[slot].incrementAndGet()
            val task = saveExecutor.submit<Boolean> {
                if (seq < saveSeq[slot].get()) false  // 已被本槽更新写档/清槽取代
                else writeSaveSlots(s, seq, slot)
            }
            if (mustSync) {
                return try { task.get(3, java.util.concurrent.TimeUnit.SECONDS) }
                catch (e: Exception) {
                    android.util.Log.w("DungeonCrawl", "存档同步落盘超时/失败，降级后台继续", e)
                    false
                }
            }
            return true   // 异步路径已排队（成败由下次读档探针兜底）
        } catch (e: Exception) {
            android.util.Log.w("DungeonCrawl", "saveRun 失败（降级：保留旧档）", e)
            return false
        }
    }

    /** 后台线程执行：tmp commit → 探针校验 → 轮换提升 commit。失败不崩、留恢复路径。
     *  v4.56：commit 前复核 seq——期间 recordRunEnd 清槽（bump seq）或更新
     *  写档已排队时放弃提升，防结束局被迟到写档复活。 */
    private fun writeSaveSlots(s: String, seq: Long, slot: Int): Boolean {   // v4.66：主档落定才算成功
        val (kMain, kBak, kTmp) = slotKeys(slot)
        try {
            val oldMain = prefs.getString(kMain, null)
            val oldBak = prefs.getString(kBak, null)
            val plan = SaveLogic.planSave(oldMain, oldBak, s) { probeParses(it) }
            if (plan.clearAll) {
                if (!prefs.edit().remove(kMain).remove(kBak)
                        .remove(kTmp).commit()) {
                    prefs.edit().remove(kMain).remove(kBak)
                        .remove(kTmp).apply()
                }
                return true
            }
            if (plan.abort) {
                android.util.Log.w("DungeonCrawl", "新档探针校验不过，放弃本次写入、保留旧档")
                return false
            }
            // ① tmp 先同步落盘：此后进程被杀，tmp 槽就是最新好档，读档可恢复
            if (!prefs.edit().putString(kTmp, s).commit()) {
                android.util.Log.w("DungeonCrawl", "tmp 槽 commit 失败，降级 apply")
                prefs.edit().putString(kTmp, s).apply()
            }
            val written = prefs.getString(kTmp, null)
            if (written != s || !probeParses(written)) {
                prefs.edit().remove(kTmp).apply()
                return false
            }
            if (seq < saveSeq[slot].get()) {   // v4.56：已被本槽清槽/更新写档取代，放弃提升
                prefs.edit().remove(kTmp).apply()
                return false
            }
            // ② 提升：bak 只存已验证好档（plan 决策），主档=新档，清 tmp，一次 commit
            val e = prefs.edit()
            if (plan.bakToWrite != null) e.putString(kBak, plan.bakToWrite)
            else e.remove(kBak)
            e.putString(kMain, s).remove(kTmp)
            if (!e.commit()) {
                prefs.edit().putString(kTmp, s).apply()
            }
            hasSaveCache.remove(slot)
            return prefs.getString(kMain, null) == s   // v4.66：读回核对主档
        } catch (e: Exception) {
            android.util.Log.w("DungeonCrawl", "writeSaveSlots 失败（降级：旧档/tmp 仍可恢复）", e)
            return false
        }
    }

    // v4.56：探针结果按内容哈希缓存（planSave/chooseLoad 对同一串最多探
    // 3 次全量 deserialize；同串结果恒定，缓存后只探一次）。有界防膨胀。
    private val probeCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /** 用一次性探针 Game 校验一段存档文本能否完整解析（探针的 metaLv 无关紧要：deserialize 不读它）。 */
    private fun probeParses(s: String?): Boolean {
        if (s.isNullOrEmpty()) return false
        val key = UpdateLogic.sha256Hex(s.toByteArray(Charsets.UTF_8))   // 内容寻址防哈希碰撞误判
        probeCache[key]?.let { return it }
        val v = try { Game().deserialize(s) } catch (e: Exception) { false }
        if (probeCache.size > 64) probeCache.clear()
        probeCache[key] = v
        return v
    }

    private fun saveSlots(slot: Int): SaveLogic.Slots {
        val (kMain, kBak, kTmp) = slotKeys(slot)
        return SaveLogic.Slots(
            prefs.getString(kMain, null),
            prefs.getString(kBak, null),
            prefs.getString(kTmp, null))
    }

    /** v4.60：指定槽是否有可读存档（探针校验，与真实可读性对齐；按槽缓存）。 */
    private fun hasSaveRun(slot: Int = selectedMode): Boolean {
        val slots = saveSlots(slot)
        val key = (slots.main?.hashCode() ?: 0) * 31 * 31 +
            (slots.bak?.hashCode() ?: 0) * 31 + (slots.tmp?.hashCode() ?: 0)
        hasSaveCache[slot]?.let { if (it.first == key) return it.second }
        val v = SaveLogic.hasReadableSave(slots) { probeParses(it) }
        hasSaveCache[slot] = key to v
        return v
    }

    /** v4.60 旧单槽档迁移（启动时一次，幂等）：探针解析旧档模式/种子标志，
     *  整组三键复制到对应模式槽、校验可读后才清旧键（防中断丢档）；
     *  目标槽已有可读档时旧组留底 orphan 键一版不静默丢弃；旧组全坏清掉
     *  （同旧口径防假「继续」）。解析不出模式默认主线槽。 */
    private fun migrateLegacySave() {
        try {
            // v4.61：v4.60 迁移冲突留底的 orphan 旧键留一版到期，启动清理（不读不复活）
            if (prefs.contains(SaveLogic.LEGACY_ORPHAN_KEY)) {
                prefs.edit().remove(SaveLogic.LEGACY_ORPHAN_KEY).commit()
                android.util.Log.w("DungeonCrawl", "orphan 留底键已到期清理")
            }
            val (lMain, lBak, lTmp) = SaveLogic.LEGACY_KEYS
            val legacy = SaveLogic.Slots(
                prefs.getString(lMain, null), prefs.getString(lBak, null),
                prefs.getString(lTmp, null))
            if (legacy.main.isNullOrEmpty() && legacy.bak.isNullOrEmpty() &&
                legacy.tmp.isNullOrEmpty()) return
            val d = SaveLogic.chooseLoad(legacy) { probeParses(it) }
            if (d.source == SaveLogic.Source.NONE) {
                prefs.edit().remove(lMain).remove(lBak).remove(lTmp).commit()
                android.util.Log.w("DungeonCrawl", "旧单槽存档全坏，已清理")
                return
            }
            val probe = Game()
            val slot = if (probe.deserialize(d.value!!))
                SaveLogic.slotId(probe.mode, probe.seededRun) else Game.MODE_STORY
            val (kMain, kBak, kTmp) = slotKeys(slot)
            if (hasSaveRun(slot)) {
                // 目标槽已有档：旧组留底一版（不读、不复活），清旧键防重复迁移
                prefs.edit().putString(SaveLogic.LEGACY_ORPHAN_KEY, d.value)
                    .remove(lMain).remove(lBak).remove(lTmp).commit()
                android.util.Log.w("DungeonCrawl", "旧档与模式槽冲突，已留底 orphan 键")
                return
            }
            val e = prefs.edit()
            if (!legacy.main.isNullOrEmpty()) e.putString(kMain, legacy.main)
            if (!legacy.bak.isNullOrEmpty()) e.putString(kBak, legacy.bak)
            if (!legacy.tmp.isNullOrEmpty()) e.putString(kTmp, legacy.tmp)
            if (!e.commit() || !hasSaveRun(slot)) {
                android.util.Log.w("DungeonCrawl", "旧档迁移校验未过，保留旧键待下次重试")
                return
            }
            prefs.edit().remove(lMain).remove(lBak).remove(lTmp).commit()
            hasSaveCache.clear()
            val where = if (slot == SaveLogic.SLOT_SEED) "种子局"
                else Game.MODE_NAMES[slot]
            Toast.makeText(this, "存档已按模式独立：旧存档归入「$where」，其他模式互不覆盖",
                Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            android.util.Log.w("DungeonCrawl", "旧档迁移失败（保留旧键）", e)
        }
    }

    /** v4.60：读指定槽存档（默认当前选中模式；种子局槽传 SLOT_SEED）。 */
    private fun loadRun(slot: Int = selectedMode): Boolean {
        applyMetaSnapshot(forLoad = true)   // v2.1：读档沿用开局时的局外成长快照
        val (kMain, kBak, kTmp) = slotKeys(slot)
        val slots = saveSlots(slot)
        val d = SaveLogic.chooseLoad(slots) { probeParses(it) }
        if (d.source == SaveLogic.Source.NONE) {
            if (d.clearAll) {
                prefs.edit().remove(kMain).remove(kBak).remove(kTmp).commit()
                hasSaveCache.remove(slot)
                android.util.Log.w("DungeonCrawl", "该模式三槽存档全坏，已全清")
                Toast.makeText(this, "存档损坏且无法修复，本局进度已重置；图鉴/成就等收集进度不受影响，请开始新的一局",
                    Toast.LENGTH_LONG).show()
            }
            return false
        }
        if (!game.deserialize(d.value!!)) {
            prefs.edit().remove(kMain).remove(kBak).remove(kTmp).commit()
            hasSaveCache.remove(slot)
            Toast.makeText(this, "存档损坏且无法修复，本局进度已重置；图鉴/成就等收集进度不受影响，请开始新的一局",
                Toast.LENGTH_LONG).show()
            return false
        }
        migrateLegacyIdentity(slot)   // v4.64：旧档独立编号+快照落盘
        when (d.source) {
            SaveLogic.Source.TMP -> {
                android.util.Log.w("DungeonCrawl", "已从 tmp 槽恢复最新存档（上次写档中途被杀）")
                Toast.makeText(this, "检测到上次保存被打断，已恢复到最近一次完整进度", Toast.LENGTH_LONG).show()
                val v = d.value
                saveExecutor.submit {
                    val e = prefs.edit()
                    if (probeParses(slots.main) && slots.main != v)
                        e.putString(kBak, slots.main)
                    e.putString(kMain, v).remove(kTmp).commit()
                }
            }
            SaveLogic.Source.BAK -> {
                android.util.Log.w("DungeonCrawl", "主存档解析失败，已回退备份存档")
                Toast.makeText(this, "主存档损坏，已从备份恢复（进度可能略旧）",
                    Toast.LENGTH_LONG).show()
                val v = d.value
                saveExecutor.submit {
                    prefs.edit().putString(kMain, v).remove(kTmp).commit()
                }
            }
            SaveLogic.Source.MAIN -> if (d.clearTmp) {
                saveExecutor.submit { prefs.edit().remove(kTmp).commit() }
            }
            SaveLogic.Source.NONE -> Unit
        }
        hasSaveCache.remove(slot)
        if (game.armorPieces.all { it != null }) achUnlock(Game.ACH_IRONWALL)
        return true
    }

    // ---------------- v2.1 局外成长（残响 / 六系强化；存 prefs，不入游戏存档） ----------------

    private fun metaShards(): Int = prefs.getInt("meta_shards", 0)

    /** v4.64 天赋加难层数门槛：升第 4 级需最深 ≥10 层、第 5 级需 ≥15 层
     *  （任一模式纪录）；已解锁等级不回收、门槛只拦下一级。返回 null=可升。 */
    private fun metaGateText(lv: Int): String? {
        val deepest = maxOf(prefs.getInt("rec_deepest", 0),
            prefs.getInt("endless_deepest", 0), prefs.getInt("abyss_deepest", 0))
        return when {
            lv == 3 && deepest < 10 -> "需最深达 10 层（现 $deepest 层）"
            lv == 4 && deepest < 15 && prefs.getInt("wins", 0) <= 0 ->
                "需最深达 15 层或通关一次（现 $deepest 层）"
            else -> null
        }
    }

    private fun metaLevels(): IntArray = IntArray(Game.META_NAMES.size) {
        prefs.getInt("meta_lv_$it", 0).coerceIn(0, Game.META_MAX_LV)
    }

    // v4.6：宠物团子局外量（存 prefs，不入游戏存档，与六系同口径）：携带开关默认开
    // （直接拥有）、拾取范围 0..3 级、攻击型 0/1。旧 prefs 无此三键 → 默认开/0/0。
    private fun petOnPref(): Boolean = prefs.getBoolean("pet_on", true)
    // v4.7：皮肤染色（prefs：skin_unlocked_<角色> 位掩码 bit0/1=两套、skin_sel_<角色> 0 原色/1/2；
    // 旧档无键默认未解锁+原色，纯外观不入游戏存档）
    private fun skinUnlockedMask(ch: Int): Int = prefs.getInt("skin_unlocked_$ch", 0)
    private fun skinSelPref(ch: Int): Int {
        val sel = prefs.getInt("skin_sel_$ch", 0).coerceIn(0, Game.SKIN_PER_CHAR)
        // 选中了未解锁的皮肤（prefs 被改/回滚）→ 回原色，不白穿
        return if (sel == 0 || skinUnlockedMask(ch) and (1 shl (sel - 1)) != 0) sel else 0
    }
    /** v4.7：皮肤选择 + 打击感开关灌入 Game（开局/读档同口径，局内不变）。 */
    private fun syncSkinAndFeel() {
        game.skinSelByChar = IntArray(Game.CHAR_NAMES.size) { skinSelPref(it) }
        game.feelFxOn = ControlSettings.hitFeel
    }
    private fun petPickLvPref(): Int = prefs.getInt("pet_pick_lv", 0).coerceIn(0, Game.PET_PICK_MAX_LV)
    private fun petAtkLvPref(): Int = prefs.getInt("pet_atk_lv", 0).coerceIn(0, 1)
    // v4.11：宠物进化「团团」（pet_evo_unlocked 解锁 / pet_evo_form 当前形态 0 团子 1 团团；
    // 旧 prefs 无此二键 → 未进化/团子形态。未解锁时形态恒按团子读，防改 prefs 白嫖数值）
    private fun petEvoUnlockedPref(): Boolean = prefs.getBoolean("pet_evo_unlocked", false)
    private fun petEvoFormPref(): Boolean =
        petEvoUnlockedPref() && prefs.getInt("pet_evo_form", 1).coerceIn(0, 1) == 1
    // v4.85：宠物二段分支（pet_branch 0 未选/1 拾光/2 战泡；未进化解锁恒读 0
    // 防改 prefs 白嫖，与 pet_evo_form 同口径）
    private fun petBranchPref(): Int =
        if (petEvoUnlockedPref()) prefs.getInt("pet_branch", 0).coerceIn(0, 2) else 0
    /** v4.11：宠物当前名字（残响页文案随形态；v4.85 分支生效带前缀）。 */
    private fun petNamePref(): String = when {
        petEvoFormPref() && petBranchPref() in 1..2 ->
            Game.PET_BRANCH_NAMES[petBranchPref()] + Game.PET_EVO_NAME
        petEvoFormPref() -> Game.PET_EVO_NAME
        else -> Game.PET_NAME
    }

    /**
     * 把六系等级快照交给 Game（Game.metaLv）。开局（forLoad=false）：取当前等级、写
     * meta_run_snapshot 并生成本局 run_id（残响结算防重用）。读档（forLoad=true）：沿用
     * 开局写下的快照——局外面板只在开始画面可达、局内改不了等级，快照与实时读等价，
     * 且中途在面板升的级不会半路改掉进行中这一局的加成；v2.0 旧档没有快照/run_id 时
     * 以当前等级兜底并补一个 run_id，保证老玩家续玩的老局结算也能正常发残响。
     */
    /** v4.13：把 prefs 熟练计数灌入 Game（onCreate 与开局/读档快照共用）。 */
    private fun loadMasteryPrefs() {
        for (t in Game.WP_NAMES.indices)
            game.wpMasteryKills[t] = prefs.getInt("wp_mastery_$t", 0).coerceAtLeast(0)
    }

    /** v4.64：生成本局独立 runId（时间+随机后缀，跨模式/同毫秒不撞）。 */
    private fun newRunId(): String =
        "r" + System.currentTimeMillis().toString(36) + "_" +
            (System.nanoTime() and 0xFFFFFF).toString(36)

    /** v4.64：当前局外快照（六系+宠物五字段）现算。 */
    private fun currentMetaSnapshot(): IntArray = metaLevels() + intArrayOf(
        if (petOnPref()) 1 else 0, petPickLvPref(), petAtkLvPref(),
        if (petEvoUnlockedPref()) 1 else 0, if (petEvoFormPref()) 1 else 0)

    private fun applyMetaSnapshot(forLoad: Boolean) {
        game.flushMastery()
        loadMasteryPrefs()
        syncSkinAndFeel()
        if (!forLoad) {
            // v4.64：开局定格进 Game 本局身份（随存档 parts[46] 主/备恢复），
            // 不再写全局 meta_run_*（跨模式共用是结算漏发根因）；旧键保留只读兼容。
            game.bindRunIdentity(newRunId(), currentMetaSnapshot(), codexTotals().first)
            game.petBranch = petBranchPref()   // v4.85：分支开局定格（随 parts[54] 入档）
            game.supplyRun = false
            return
        }
        // v4.64 读档：身份/快照/宠物由存档 parts[46] 在 deserialize 落定，
        // 这里只做旧档（无身份段）迁移——在 loadRun 成功后调 migrateLegacyIdentity。
        // 读档前先按当前 prefs 灌一遍作兜底（旧档无快照时即迁移快照来源）。
        val snap = currentMetaSnapshot()
        game.metaLv = IntArray(Game.META_NAMES.size) { snap[it] }
        game.petOn = snap[Game.META_NAMES.size] == 1
        game.petPickLv = snap[Game.META_NAMES.size + 1]
        game.petAtkLv = snap[Game.META_NAMES.size + 2]
        game.petEvoUnlocked = snap[Game.META_NAMES.size + 3] == 1
        game.petEvoForm = snap[Game.META_NAMES.size + 4] == 1
        game.petBranch = petBranchPref()   // v4.85：读档兜底（parts[54] 在场时 deserialize 覆盖）
    }

    /** v4.64：旧档（parts[46] 无 runId/快照）首次读档迁移——分配独立 runId
     *  （绝不复用全局 meta_run_id，它可能已是另一局已支付编号）、以当前
     *  prefs 为快照定格、codex 起点按当前图鉴数（本局新增从现在起算，不虚报），
     *  随即落盘持久化；之后该槽主/备都带独立身份。 */
    private fun migrateLegacyIdentity(slot: Int) {
        if (game.runId.isNotEmpty() && game.runSnapshot != null) return
        val snap = game.runSnapshot ?: currentMetaSnapshot()
        game.bindRunIdentity(
            if (game.runId.isNotEmpty()) game.runId else newRunId(),
            snap,
            if (game.codexRunStart >= 0) game.codexRunStart else codexTotals().first)
        saveRun(sync = true)
        android.util.Log.w("DungeonCrawl", "旧档已分配独立 runId 并落盘（槽 $slot）")
    }

    // ---------------- v2.5 成就（解锁状态与累计计数存 prefs 的 ach_* 键，不进游戏存档） ----------------

    /** 成就解锁日期（未解锁 = null）。键 ach_<id> 存 yyyy-MM-dd 日期串，存在即已解锁。 */
    private fun achDate(id: Int): String? = prefs.getString("ach_$id", null)

    // ---------------- v4.71 称号（纯展示零数值，解锁现读成就状态） ----------------
    /** 已解锁成就位掩码（bit i = 成就 i 已解锁），称号判定与墙面共用。 */
    private fun achMask(): Int {
        var m = 0
        for (id in Game.ACH_NAMES.indices) if (achDate(id) != null) m = m or (1 shl id)
        return m
    }
    private fun achCount(): Int = Game.ACH_NAMES.indices.count { achDate(it) != null }
    /** 当前佩戴称号 id（-1 = 无）。prefs title_worn 非法/未解锁静默降级并回写，不判损坏。 */
    private var titleDegradeNotified = false // v4.71 复评修复：降级轻提示每进程只弹一次
    private fun wornTitle(): Int {
        val raw = prefs.getInt("title_worn", -1)
        val valid = Game.wornTitleValid(raw, achMask(), achCount())
        if (valid != raw) {
            prefs.edit().putInt("title_worn", valid).apply()
            if (raw >= 0 && !titleDegradeNotified) {
                titleDegradeNotified = true
                Toast.makeText(this, "佩戴的称号未解锁，已自动卸下", Toast.LENGTH_SHORT).show()
            }
        }
        return valid
    }
    /** 佩戴/卸下称号（再点佩戴中 = 卸下）；未解锁称号拒绝佩戴。返回是否成功。 */
    private fun wearTitle(titleId: Int): Boolean {
        if (titleId == wornTitle()) {
            prefs.edit().putInt("title_worn", -1).apply(); return true
        }
        if (!Game.titleUnlocked(titleId, achMask(), achCount())) return false
        prefs.edit().putInt("title_worn", titleId).apply(); return true
    }
    /** 展示位文案：「◆◆◆ 称号名」（档位菱形数+名，色弱友好不只靠配色）；无称号返回 null（展示位留空）。 */
    private fun wornTitleText(): String? {
        val t = wornTitle(); if (t < 0) return null
        return "${"◆".repeat(Game.TITLE_TIER[t] + 1)} ${Game.TITLE_NAMES[t]}"
    }
    private fun titleTierColor(tier: Int): Int = when (tier) {
        0 -> android.graphics.Color.rgb(198, 140, 96)   // 铜
        1 -> android.graphics.Color.rgb(196, 202, 212)  // 银
        2 -> UiKit.gold                                  // 金
        else -> android.graphics.Color.rgb(232, 160, 255) // 传说紫
    }

    /**
     * 解锁成就（已解锁则什么都不做、返回 false，每项一生只播报一次）。
     * announce=true 立即 Toast（局内事件/面板操作触发）；结算路径传 false，
     * 由 recordRunEnd 收集、showEndDialog 单列一行展示。
     */
    private fun achUnlock(id: Int, announce: Boolean = true): Boolean {
        if (achDate(id) != null) return false
        prefs.edit().putString("ach_$id", java.time.LocalDate.now().toString()).apply()
        // v3.20：成就残响奖励——解锁即发（与结算残响同一 meta_shards 收口），并在
        // ach_reward_mask 记「已发奖」位：回溯补发只认掩码不认日期，保证一生只发一次
        val reward = Game.achReward(id)
        prefs.edit()
            .putInt("meta_shards", metaShards() + reward)
            .putInt("ach_reward_mask", prefs.getInt("ach_reward_mask", 0) or (1 shl id))
            .apply()
        if (announce) {
            Toast.makeText(this, "🏆 成就解锁：${Game.ACH_NAMES[id]}（+$reward 残响）", Toast.LENGTH_LONG).show()
        }
        return true
    }

    /**
     * v3.20：老成就回溯补发——v3.20 之前解锁的成就从没领过残响奖励，在开始画面的
     * 回溯判定同点一次性补齐（已解锁且掩码未置位才发；发后置位，永不重发）。
     */
    private fun grantRetroAchRewards() {
        val mask = prefs.getInt("ach_reward_mask", 0)
        var total = 0
        var newMask = mask
        for (id in Game.ACH_NAMES.indices) {
            if (achDate(id) != null && mask and (1 shl id) == 0) {
                total += Game.achReward(id)
                newMask = newMask or (1 shl id)
            }
        }
        if (total > 0) {
            prefs.edit()
                .putInt("meta_shards", metaShards() + total)
                .putInt("ach_reward_mask", newMask)
                .apply()
            Toast.makeText(this, "🏆 成就奖励补发：+$total 残响", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------- v3.1 图鉴（收集状态存 prefs 的 codex_* 位掩码，不进游戏存档） ----------------

    /** 图鉴某条是否已解锁。 */
    private fun codexHas(key: String, idx: Int): Boolean =
        idx >= 0 && (prefs.getInt(key, 0) and (1 shl idx)) != 0

    /** 标记图鉴一条为已解锁；首次标记返回 true（已解锁过返回 false，不重复写）。 */
    private fun codexMark(key: String, idx: Int): Boolean {
        if (idx < 0 || codexHas(key, idx)) return false
        prefs.edit().putInt(key, prefs.getInt(key, 0) or (1 shl idx)).apply()
        return true
    }

    /** 图鉴某类已解锁数（total = 该类条目总数）。 */
    private fun codexCount(key: String, total: Int): Int =
        (0 until total).count { codexHas(key, it) }

    /** v4.8：图鉴天赋（Long 位掩码，36 条超 Int 位宽）。 */
    private fun codexTalentHas(idx: Int): Boolean =
        idx >= 0 && (prefs.getLong(CODEX_TALENT_KEY, 0L) and (1L shl idx)) != 0L

    private fun codexTalentMark(idx: Int) {
        if (idx < 0 || codexTalentHas(idx)) return
        prefs.edit().putLong(CODEX_TALENT_KEY,
            prefs.getLong(CODEX_TALENT_KEY, 0L) or (1L shl idx)).apply()
    }

    private fun codexTalentCount(): Int =
        Game.TALENT_NAMES.indices.count { codexTalentHas(it) }

    /** 图鉴总完成度（已解锁数，总数）：各表长现算（v4.15 天赋 38，总数 16+14+4+6+38=78）。 */
    private fun codexTotals(): Pair<Int, Int> {
        val got = codexCount(CODEX_MON_KEY, Game.MON_NAMES.size) +
            codexCount(CODEX_WP_KEY, Game.WP_NAMES.size) +
            codexCount(CODEX_SET_KEY, Game.SET_NAMES.size) +
            codexCount(CODEX_MOD_KEY, Game.MOD_NAMES.size) +
            codexTalentCount()
        val total = Game.MON_NAMES.size + Game.WP_NAMES.size +
            Game.SET_NAMES.size + Game.MOD_NAMES.size + Game.TALENT_NAMES.size
        return got to total
    }

    /** v4.46：图鉴五类已收集/总数（下标同图鉴五页：怪物/武器/套装/改装/天赋）。 */
    private fun codexCatCounts(): Pair<IntArray, IntArray> {
        val got = intArrayOf(
            codexCount(CODEX_MON_KEY, Game.MON_NAMES.size),
            codexCount(CODEX_WP_KEY, Game.WP_NAMES.size),
            codexCount(CODEX_SET_KEY, Game.SET_NAMES.size),
            codexCount(CODEX_MOD_KEY, Game.MOD_NAMES.size),
            codexTalentCount())
        val total = intArrayOf(Game.MON_NAMES.size, Game.WP_NAMES.size,
            Game.SET_NAMES.size, Game.MOD_NAMES.size, Game.TALENT_NAMES.size)
        return got to total
    }

    /** v4.46：图鉴奖励已领位图（prefs codex_claim_mask，不入游戏存档）。 */
    private fun codexClaimMask(): Int =
        prefs.getInt("codex_claim_mask", 0) and CodexLogic.CLAIM_MASK_ALL

    /** v4.46：当前可领图鉴奖励位图（已达档位/集齐类 − 已领）。 */
    private fun codexClaimableMask(): Int {
        val (got, total) = codexTotals()
        val (catGot, catTotal) = codexCatCounts()
        return CodexLogic.claimableMask(got, total, catGot, catTotal, codexClaimMask())
    }

    /**
     * v4.46：领取全部可领图鉴奖励（图鉴页领取钮调用）：残响入 meta_shards
     * 同一收口、位图置位防重领；无可领返回 0。老玩家已达档位在此补领，
     * 与成就回溯补发同口径，不静默吞掉。
     */
    private fun claimCodexRewards(): Int {
        val claimable = codexClaimableMask()
        val reward = CodexLogic.rewardForMask(claimable)
        if (reward <= 0) return 0
        prefs.edit()
            .putInt("meta_shards", metaShards() + reward)
            .putInt("codex_claim_mask", codexClaimMask() or claimable)
            .apply()
        refreshCodexBadge()
        return reward
    }

    /** v4.46：开始画面图鉴钮角标——有可领奖励时挂「●N」（N=可领档位数）。 */
    private fun refreshCodexBadge() {
        if (!::codexBtn.isInitialized) return
        val n = Integer.bitCount(codexClaimableMask())
        codexBtn.text = if (n > 0) "图鉴 ●$n" else "图鉴"
    }

    /** 怪物遭遇（Game.monsterSeenHook，进房首次标记时逐类触发）：记图鉴，集满判定成就「博学者」。 */
    private fun onMonsterSeen(type: Int) {
        if (codexMark(CODEX_MON_KEY, type) &&
            codexCount(CODEX_MON_KEY, Game.MON_NAMES.size) >= Game.MON_NAMES.size) {
            achUnlock(Game.ACH_CODEX)
        }
    }

    /** 事件抉择完成（Game.eventUseHook，祭坛献祭/泉水取用/赌徒每注/许愿井每投/血契签约触发）：累计次数并判定命运之轮。 */
    private fun onEventUsed() {
        val n = prefs.getInt("ach_events_total", 0) + 1
        prefs.edit().putInt("ach_events_total", n).apply()
        if (n >= 10) achUnlock(Game.ACH_FATE_WHEEL)
    }

    /** 试炼层完成（Game.trialClearHook，descend 结算犒赏时触发）：累计层数并判定试炼者/试炼大师。 */
    private fun onTrialFloorCleared() {
        val n = prefs.getInt("ach_trials_total", 0) + 1
        prefs.edit().putInt("ach_trials_total", n).apply()
        if (n >= 1) achUnlock(Game.ACH_TRIAL1)
        if (n >= 5) achUnlock(Game.ACH_TRIAL5)
    }

    /** 累计主线通关数：ach_wins_total 已播种则读它，否则按既有分难度 wins 键现算（播种口径，两处共用）。
     *  v3.2：播种求和范围随难度档数走 DIFF_NAMES.indices（噩梦 wins 也计入未播种玩家的种子；
     *  已播种玩家走存储计数、逐次 +1 本就不分难度，口径不变）。 */
    private fun achWinsTotal(): Int =
        if (prefs.contains("ach_wins_total")) prefs.getInt("ach_wins_total", 0)
        else Game.DIFF_NAMES.indices.sumOf { recInt("wins", it) }

    /**
     * 状态型成就的回溯判定（开始画面调用）：累计通关/局外成长/每日 streak 的数据在 prefs
     * 里本就现成，v2.5 之前已达标的老玩家在此补解锁（achDate 守卫保证只播报一次）。
     * 累计击杀/试炼层数/四面手没有历史数据可回溯，从 v2.5 起累计。
     */
    private fun checkProfileAchievements() {
        grantRetroAchRewards()   // v3.20：先补发老成就奖励（只认掩码，与下方新解锁互不重叠）
        if (!prefs.contains("ach_wins_total")) {
            prefs.edit().putInt("ach_wins_total", achWinsTotal()).apply()
        }
        val wins = achWinsTotal()
        if (wins >= 1) achUnlock(Game.ACH_VICTORY)
        if (wins >= 3) achUnlock(Game.ACH_VETERAN)
        // v3.3：NG 成就回溯（保险口径）——ng_max_unlocked = k 蕴含已通关 NG+(k-1)；
        // 解锁与成就判定本在同一结算点，此处只防结算守卫漏记，不会误发
        val ngMax = ngMaxUnlocked()
        if (ngMax >= 2) achUnlock(Game.ACH_NG1)
        if (ngMax >= 4) achUnlock(Game.ACH_NG3)
        val lvs = metaLevels()
        if (lvs.any { it >= Game.META_MAX_LV } || lvs.sum() >= 15) achUnlock(Game.ACH_GROWTH)
        if (effectiveDailyStreak() >= 3) achUnlock(Game.ACH_DAILY3)
    }

    /** v3.3：已解锁的最高周目（prefs ng_max_unlocked；主线通关 NG+n 后解锁 NG+(n+1)，
     *  规则纯函数在 Game.ngUnlockAfter，封顶 Game.NG_MAX_LEVEL）。 */
    private fun ngMaxUnlocked(): Int =
        prefs.getInt("ng_max_unlocked", 0).coerceIn(0, Game.NG_MAX_LEVEL)

    // ---------------- v3.4 战绩统计（计数存 prefs 的 stats_* 键，不进游戏存档） ----------------

    /** 下楼计数（Game.descendHook）：每次成功下楼 +1 终身下楼层数。 */
    private fun onDescended() {
        prefs.edit().putInt("stats_floors", prefs.getInt("stats_floors", 0) + 1).apply()
    }

    /**
     * v3.4 一次性播种（标记 stats_seeded_v34 防重复，开始画面调用）：能从真实历史对齐的
     * 只有每日终身最佳——旧版只按日期存 daily_best_floor_<日期> / daily_best_kills_<日期>，
     * 扫全部日期键取最大值写入 stats_daily_best_*。其余新计数（对局/下楼/赚金/残响/死亡）
     * 没有任何历史数据可对齐，从本版起算（战绩页有小字标注）；击杀/通关/试炼/事件等
     * 累计本就存在 ach_* 权威键，组装时直接现读、不复制（防双写漂移）。
     */
    private fun seedStatsIfNeeded() {
        if (prefs.getBoolean("stats_seeded_v34", false)) return
        val (bestFloor, bestKills) = Game.dailyBestSeed(
            prefs.all,
            prefs.getInt("stats_daily_best_floor", 0),
            prefs.getInt("stats_daily_best_kills", 0))
        prefs.edit()
            .putInt("stats_daily_best_floor", bestFloor)
            .putInt("stats_daily_best_kills", bestKills)
            .putBoolean("stats_seeded_v34", true)
            .apply()
    }

    /** 战绩页入参：从 prefs 各权威键现读（组装与格式化在 Game.assembleCareer 纯函数层）。 */
    private fun careerInput(): Game.CareerInput {
        val (codexGot, codexTotal) = codexTotals()
        return Game.CareerInput(
            runs = prefs.getInt("stats_runs", 0),
            floors = prefs.getInt("stats_floors", 0),
            gold = prefs.getInt("stats_gold", 0),
            shards = prefs.getInt("stats_shards", 0),
            deaths = prefs.getInt("stats_deaths", 0),
            killsTotal = prefs.getInt("ach_kills_total", 0),
            winsTotal = achWinsTotal(),
            trialsTotal = prefs.getInt("ach_trials_total", 0),
            eventsTotal = prefs.getInt("ach_events_total", 0),
            achUnlocked = Game.ACH_NAMES.indices.count { achDate(it) != null },
            achTotal = Game.ACH_NAMES.size,
            codexGot = codexGot,
            codexTotal = codexTotal,
            storyDeepest = IntArray(Game.DIFF_NAMES.size) { recInt("rec_deepest", it) },
            storyKills = IntArray(Game.DIFF_NAMES.size) { recInt("rec_kills", it) },
            storyWins = IntArray(Game.DIFF_NAMES.size) { recInt("wins", it) },
            endlessDeepest = prefs.getInt("endless_deepest", 0),
            endlessKills = prefs.getInt("endless_kills", 0),
            rushRound = prefs.getInt("rush_best_round", 0),
            rushKills = prefs.getInt("rush_best_kills", 0),
            dailyBestFloor = prefs.getInt("stats_daily_best_floor", 0),
            dailyStreak = effectiveDailyStreak(),
            dailyClears = prefs.getInt("daily_clears_total", 0),
            ngMaxUnlocked = ngMaxUnlocked(),
            abyssDeepest = prefs.getInt("abyss_deepest", 0),
            abyssRuns = prefs.getInt("stats_abyss_runs", 0),
            abyssShards = prefs.getInt("stats_abyss_shards", 0)
        )
    }

    /** v4.56：结算清槽入 saveExecutor 串行队列并 bump seq——旧版直接
     *  apply 清槽，已排队/正在跑的写档可随后 commit 复活结束局。 */
    private fun clearSaveSlotsSerialized(slot: Int) {
        saveSeq[slot].incrementAndGet()
        val (kMain, kBak, kTmp) = slotKeys(slot)
        saveExecutor.submit {
            if (!prefs.edit().remove(kMain).remove(kBak).remove(kTmp).commit()) {
                prefs.edit().remove(kMain).remove(kBak).remove(kTmp).apply()
            }
            hasSaveCache.remove(slot)
        }
    }

    private fun recordRunEnd() {
        clearSaveSlotsSerialized(SaveLogic.slotId(game.mode, game.seededRun))   // v4.60: 只清本局模式槽,他模式存档保留
        game.flushMastery()   // v4.13：结算落盘熟练增量（防重守卫之外、重复调无副作用）
        // v2.1：残响结算——只在结算时发一次。防重两道：本函数本有 endHandled 单次守卫；
        // 再以 prefs 的 meta_paid_run_id 记「已发放的 run_id」作持久防线（进程被杀、
        // 重进结算流程也不会重复领）。强杀 App 不经结算则不发（可接受口径）。
        // v4.64：结算防重按「槽位+runId」记账（meta_paid_keys 集合串，保留最近
        // 64 条）；旧 meta_paid_run_id 单值一并认（升级前已支付的局不重发）。
        val slot = SaveLogic.slotId(game.mode, game.seededRun)
        val rid = game.runId.ifEmpty { null }
        val paidKey = if (rid != null) "$slot:$rid" else null
        val paidSet = (prefs.getString("meta_paid_keys", "") ?: "")
            .split(",").filter { it.isNotEmpty() }.toMutableSet()
        val alreadyPaid = paidKey != null &&
            (paidKey in paidSet || rid == prefs.getString("meta_paid_run_id", null))
        val freshRun = paidKey != null && !alreadyPaid
        lastShardsEarned = 0
        lastTowerRank = -1   // v4.87
        lastArenaRank = -1   // v4.88
        lastContractBonus = 0   // v3.26：本局契约残响加成（展示量，结算页用；发放块内算）
        lastFactorBonus = 0   // v4.67：因子加成展示量同口径
        lastWeeklyBonus = 0   // v4.9：本局脆皮周残响加成（展示量，结算页用；发放块内算）
        lastSacrificeBonus = 0   // v4.14：本局献祭残响加发（展示量，结算页用；发放块内算）
        lastCodexBonus = 0       // v4.46：图鉴档位残响加成额（展示量，发放块内算）
        // v4.46：本局点亮图鉴条数（开局定格 codex_run_start 对照；老局无定格按 0）
        lastCodexNew = if (game.codexRunStart >= 0)
            maxOf(0, codexTotals().first - game.codexRunStart) else 0   // v4.64 本局起点随档
        lastCodexClaimShards = CodexLogic.rewardForMask(codexClaimableMask())
        lastNgUnlocked = 0   // v3.3：本局 NG 解锁展示量先清零（通关分支命中才写）
        if (freshRun) {
            // v2.9：连战走自己的残响公式（已杀 Boss×15 + 击杀÷5），防重口径与其它模式共用同一道 run_id 防线
            // v3.2：残响公式传入本局难度——噩梦 ×1.5 在公式内收口（连战同口径；每日档
            // game.difficulty 恒为普通，天然不吃加成）
            // v3.3：再传入本局周目——NG 每级 +25% 在公式内收口（非主线局 ngLevel 恒 0）
            // v3.26：再传入本局契约——血税 ×1.5 在公式内收口（contractShardsMul）；展示用
            // 的契约加成额 = 带契约值 − 同参数无契约值，同源现算、不另立公式
            lastShardsEarned = when {
                game.isRush() -> Game.shardsForRush(game.rushBosses, game.kills, game.difficulty)
                game.isArena() -> Game.shardsForArena(game.arenaWave, game.kills, game.difficulty)   // v4.88
                // v4.0：远征走自己的结算——存入撤离按倍率、战死按三成（Game.expeditionPayout
                // 唯一口径，含契约残响乘区）；仍共用同一道 run_id 防重，重复进结算不双发
                game.isExpedition() -> game.expeditionPayout()
                else -> Game.shardsForRun(game.floor, game.kills, game.state == Game.STATE_VICTORY, game.difficulty, game.ngLevel, game.contractId, game.weeklyRuleId(), game.factorMask, game.factorPointsSnap)   // v4.67 因子倍率（v4.69 点数快照）
            }
            if (!game.isRush() && !game.isExpedition() && game.contractId in Game.CONTRACT_NAMES.indices) {
                lastContractBonus = lastShardsEarned - Game.shardsForRun(
                    game.floor, game.kills, game.state == Game.STATE_VICTORY,
                    game.difficulty, game.ngLevel, Game.CONTRACT_NONE, game.weeklyRuleId(),
                    game.factorMask, game.factorPointsSnap)
            }
            // v4.9：脆皮周加成额 = 带规则值 − 同参数无规则值（同契约加成展示口径）
            if (game.weeklyRuleId() == Game.WEEKLY_RULE_FRAGILE) {
                lastWeeklyBonus = lastShardsEarned - Game.shardsForRun(
                    game.floor, game.kills, game.state == Game.STATE_VICTORY,
                    game.difficulty, game.ngLevel, game.contractId, -1, game.factorMask, game.factorPointsSnap)
            }
            // v4.67：因子加成额 = 带因子值 - 同参数无因子值（同源现算；
            // 远征走 payout 差额、连战恒无因子为 0）
            if (game.factorMask != 0) {
                lastFactorBonus = if (game.isExpedition())
                    lastShardsEarned - (if (game.expWithdrawn)
                        Game.expeditionWithdrawOf(game.expShards, game.expTier, game.contractId)
                        else Game.expeditionDeathOf(game.expShards, game.contractId))
                else lastShardsEarned - Game.shardsForRun(
                    game.floor, game.kills, game.state == Game.STATE_VICTORY,
                    game.difficulty, game.ngLevel, game.contractId, game.weeklyRuleId(), 0)
            }
            // v4.14：献祭祭坛的残响加发并入本局发放（全模式同口径：事件房不进连战，
            // 连战 bonusShards 恒 0；远征不进 expShards 倍率池、按面额加发）
            // v4.46：图鉴已领总档位给结算残响 +1%/档（封顶 +4%），只吃公式
            // 部分、献祭加发按面额不吃（与远征口径一致）；无已领档位逐值不变
            val withCodex = CodexLogic.applyShardBonus(lastShardsEarned, codexClaimMask())
            lastCodexBonus = withCodex - lastShardsEarned
            lastShardsEarned = withCodex
            lastSacrificeBonus = game.bonusShards
            lastShardsEarned += lastSacrificeBonus
            paidSet.add(paidKey!!)
            prefs.edit()
                .putInt("meta_shards", metaShards() + lastShardsEarned)
                .putString("meta_paid_run_id", rid)
                .putString("meta_paid_keys", paidSet.toList().takeLast(64).joinToString(","))
                .apply()
        }
        lastShardsBalance = metaShards()
        val e = prefs.edit()
        // v2.5：成就结算（模式无关的通用项）——freshRun 时才累计/判定，解锁走静默版收集，
        // 模式专属项（无尽层数/每日 streak/主线通关）在下面各分支内继续往同一列表追加
        val newAch = ArrayList<Int>()
        fun settleAch(id: Int) { if (achUnlock(id, announce = false)) newAch.add(id) }
        if (freshRun) {
            settleAch(Game.ACH_FIRST_RUN)
            // v3.26：契约者——签下任意契约并完成该局（契约只存在于主线/无尽，通用块判定即可）
            if (game.contractId in Game.CONTRACT_NAMES.indices) settleAch(Game.ACH_CONTRACT)
            // v4.71：新三成就（自本版起计、旧行为不回溯；判定全走本局整局量）
            if (game.gachaPulls >= 10) settleAch(Game.ACH_GACHA10)
            if (game.mercCrossed) settleAch(Game.ACH_MERC_CROSS)
            if (Integer.bitCount(game.factorMask) >= 3 &&
                (game.floor >= 10 || game.state == Game.STATE_VICTORY)) settleAch(Game.ACH_FACTOR3)
            if (game.floor >= 10) settleAch(Game.ACH_FLOOR10)
            if (game.floor >= 20) settleAch(Game.ACH_FLOOR20)
            val killsTotal = prefs.getInt("ach_kills_total", 0) + game.kills
            e.putInt("ach_kills_total", killsTotal)
            if (killsTotal >= 1000) settleAch(Game.ACH_KILLS1000)
            if (game.goldEarned >= Game.ACH_RICH_GOLD) settleAch(Game.ACH_RICH)
            val chars = prefs.getInt("ach_chars", 0) or (1 shl game.character)
            e.putInt("ach_chars", chars)
            if (chars == (1 shl Game.CHAR_NAMES.size) - 1) settleAch(Game.ACH_ALLCHAR)   // v3.5：角色扩到 5（唤魂者），全角色掩码按 CHAR 表长现算（原写死 0b1111）
            // v3.4：战绩终身计数（对局/赚金/残响/死亡）——与成就累计同点、同 freshRun 防重
            // （重复结算不双计）；残响取本局刚发放的 lastShardsEarned，与残响发放同口径；
            // 累加规则走 Game.accumulateRunTotals 纯函数
            val totals = Game.accumulateRunTotals(
                Game.RunTotals(
                    prefs.getInt("stats_runs", 0), prefs.getInt("stats_gold", 0),
                    prefs.getInt("stats_shards", 0), prefs.getInt("stats_deaths", 0)),
                game.goldEarned, lastShardsEarned, game.state == Game.STATE_VICTORY)
            e.putInt("stats_runs", totals.runs)
            e.putInt("stats_gold", totals.gold)
            e.putInt("stats_shards", totals.shards)
            e.putInt("stats_deaths", totals.deaths)
            // v4.0：远征专属战绩累计（趟数 / 累计带回残响）——同 freshRun 防重；
            // 带回取本局实际发放 lastShardsEarned（撤离全额/战死三成，均为实际入账量）
            if (game.isExpedition()) {
                e.putInt("stats_abyss_runs", prefs.getInt("stats_abyss_runs", 0) + 1)
                e.putInt("stats_abyss_shards", prefs.getInt("stats_abyss_shards", 0) + lastShardsEarned)
            }
            // v3.22：名人堂（最佳单局）——与战绩累计同点、同 freshRun 防重；五榜判定走
            // Game.hofBeats 纯函数，本局按模式喂对应榜、击杀/残响喂全模式总榜；日期记
            // 结算当天（当地日期），种子局条目带 seeded 标注（面板展示来源）。
            updateHallOfFame(e)
            // v4.49：职业存活矩阵 + 早夭连败计数——同 freshRun 防重；种子局不计
            // （防拿易图种子刷矩阵/连败）；连败只认主线/无尽简单·普通（补给口径）
            if (!game.seededRun) {
                val depth = when { game.isRush() -> game.rushRound; game.isArena() -> game.arenaWave; else -> game.floor }
                val won = game.state == Game.STATE_VICTORY ||
                    (game.isExpedition() && game.expWithdrawn)
                val key = RetentionLogic.statKey(game.character)
                e.putString(key, RetentionLogic.encode(RetentionLogic.record(
                    RetentionLogic.decode(prefs.getString(key, null)),
                    won, depth, game.takenByCat,
                    supply = game.supplyRun)))   // v4.64 补给标记随局
                e.putBoolean(RetentionLogic.SUPPLY_RUN_KEY, false)   // 修复轮：读后清标
                if ((game.mode == Game.MODE_STORY || game.mode == Game.MODE_ENDLESS) &&
                    game.difficulty <= Game.DIFF_NORMAL)
                    e.putInt(RetentionLogic.STREAK_KEY, RetentionLogic.nextStreak(
                        prefs.getInt(RetentionLogic.STREAK_KEY, 0), won, game.floor))
            }
        }
        lastRunNewAch = newAch
        // v2.2：每日挑战纪录单独存（不写主线分难度键、不写无尽键）。成绩按存档里的
        // 种子日期归属（game.runSeed 即 yyyyMMdd）——昨天开的每日局今天打完，仍记昨天的账。
        // 通关另记累计通关次数与连续通关天数：同一天重复通关不重复计 streak；
        // 与上次通关日恰隔一个自然日则 +1，否则从 1 重计（断签清零在展示侧按自然日折算）。
        if (game.isDaily()) {
            // v3.22：种子局（经种子码开的每日图）不写每日按日最佳/终身最佳/streak——
            // 每日纪录只认菜单入口的当日局，防拿旧日期种子码刷 streak；存档清除照常。
            if (!game.seededRun) {
            val dateKey = game.runSeed.toString().padStart(8, '0')
            // v4.48：同种子近 5 次历史（freshRun 防重复结算灌水；种子局隔离口径同上）
            if (freshRun) e.putString(ChallengeLogic.historyKey(dateKey),
                ChallengeLogic.pushHistory(prefs.getString(ChallengeLogic.historyKey(dateKey), null),
                    currentChallengeResult()))
            if (game.floor > prefs.getInt("daily_best_floor_$dateKey", 0)) e.putInt("daily_best_floor_$dateKey", game.floor)
            if (game.kills > prefs.getInt("daily_best_kills_$dateKey", 0)) e.putInt("daily_best_kills_$dateKey", game.kills)
            // v3.4：每日终身最佳（战绩页用）——旧版只有按日期键，终身值由 seedStatsIfNeeded
            // 扫日期键一次性对齐，此后逐局在此维护（与按日期键同点、非 freshRun 口径同纪录键惯例）
            if (game.floor > prefs.getInt("stats_daily_best_floor", 0)) e.putInt("stats_daily_best_floor", game.floor)
            if (game.kills > prefs.getInt("stats_daily_best_kills", 0)) e.putInt("stats_daily_best_kills", game.kills)
            if (game.state == Game.STATE_VICTORY) {
                e.putInt("daily_best_win_$dateKey", 1)
                e.putInt("daily_clears_total", prefs.getInt("daily_clears_total", 0) + 1)
                val last = prefs.getString("daily_streak_last", null)
                val cur = prefs.getInt("daily_streak", 0)
                val next = when {
                    last == dateKey -> maxOf(1, cur)
                    last != null && isPrevDay(last, dateKey) -> cur + 1
                    else -> 1
                }
                e.putInt("daily_streak", next)
                e.putString("daily_streak_last", dateKey)
                if (freshRun && next >= 3) settleAch(Game.ACH_DAILY3)   // v2.5：每日三连
            }
            }   // v3.22：种子局隔离块结束（上方每日纪录写入整段跳过）
            e.apply()
            return
        }
        // v4.9：每周挑战纪录单独存（按周种子键 weekly_best_*_<YYYYWW>，跨周读新键
        // 即自动重置、不清旧键；成绩按存档种子归属，上周开的局本周打完仍记上周账）。
        // 种子局不写本周最佳/终身最佳（只进名人堂），口径同每日分支。
        if (game.isWeekly()) {
            if (!game.seededRun) {
                if (game.floor > prefs.getInt(Game.weeklyBestKey("floor", game.runSeed), 0))
                    e.putInt(Game.weeklyBestKey("floor", game.runSeed), game.floor)
                if (game.kills > prefs.getInt(Game.weeklyBestKey("kills", game.runSeed), 0))
                    e.putInt(Game.weeklyBestKey("kills", game.runSeed), game.kills)
                if (game.floor > prefs.getInt("stats_weekly_best_floor", 0))
                    e.putInt("stats_weekly_best_floor", game.floor)
                if (game.kills > prefs.getInt("stats_weekly_best_kills", 0))
                    e.putInt("stats_weekly_best_kills", game.kills)
                if (game.state == Game.STATE_VICTORY) {
                    e.putInt(Game.weeklyBestKey("win", game.runSeed), 1)
                    e.putInt("weekly_clears_total", prefs.getInt("weekly_clears_total", 0) + 1)
                }
            }
            e.apply()
            return
        }
        // v2.0：无尽纪录单独存（endless_deepest / endless_kills），不写主线分难度键——
        // 否则无尽冲到的 30+ 层会污染主线「到达第 N 层」纪录；无尽也没有通关 wins
        if (game.isEndless()) {
            // v3.22：种子局不写无尽纪录键（只进名人堂），口径同每日分支
            if (!game.seededRun) {
            if (game.floor > prefs.getInt("endless_deepest", 0)) e.putInt("endless_deepest", game.floor)
            if (game.kills > prefs.getInt("endless_kills", 0)) e.putInt("endless_kills", game.kills)
            }
            // v4.87：无尽爬塔榜入榜——freshRun 防重（重复结算不灌榜），种子局
            // 入榜带标注（同名人堂口径）；名次存 lastTowerRank 供结算页展示。
            if (freshRun) {
                val entry = TowerLogic.Entry(game.floor, game.kills, game.character,
                    game.difficulty, java.time.LocalDate.now().toString(), game.seededRun)
                val (board, rank) = TowerLogic.insert(
                    TowerLogic.decodeBoard(prefs.getString(TowerLogic.BOARD_KEY, null)), entry)
                lastTowerRank = rank
                e.putString(TowerLogic.BOARD_KEY, TowerLogic.encodeBoard(board))
            }
            // v2.5：无尽层数成就
            if (freshRun && game.floor >= 30) settleAch(Game.ACH_ENDLESS30)
            if (freshRun && game.floor >= 50) settleAch(Game.ACH_ENDLESS50)
            e.apply()
            return
        }
        // v4.0：深渊远征纪录单独存（abyss_deepest / abyss_kills），不写主线分难度键、
        // 不写无尽键（远征与无尽同为无限下潜，但存入/深入的赌局口径独立成榜）；
        // 残响已在上方按 expeditionPayout 发放（撤离倍率/战死三成），此处只记纪录与成就。
        if (game.isExpedition()) {
            // 种子局不写远征纪录键（只进名人堂），口径同无尽分支
            if (!game.seededRun) {
                if (game.floor > prefs.getInt("abyss_deepest", 0)) e.putInt("abyss_deepest", game.floor)
                if (game.kills > prefs.getInt("abyss_kills", 0)) e.putInt("abyss_kills", game.kills)
            }
            // v4.0：远征成就——完成首趟（撤离或战死均算本分支到达）/ 单趟到达 30 层
            if (freshRun) settleAch(Game.ACH_ABYSS_FIRST)
            if (freshRun && game.floor >= 30) settleAch(Game.ACH_ABYSS_DEEP)
            e.apply()
            return
        }
        // v2.9：连战纪录单独存（rush_best_round = 撑到的轮次 / rush_best_kills），
        // 不写主线分难度键、不写无尽键；连战没有通关 wins。成就「连战者」在此判定。
        if (game.isRush()) {
            // v3.22：种子局不写连战纪录键（只进名人堂），口径同每日分支
            if (!game.seededRun) {
            if (game.rushRound > prefs.getInt("rush_best_round", 0)) e.putInt("rush_best_round", game.rushRound)
            if (game.kills > prefs.getInt("rush_best_kills", 0)) e.putInt("rush_best_kills", game.kills)
            }
            if (freshRun && game.rushBosses >= 3) settleAch(Game.ACH_RUSH3)
            e.apply()
            return
        }
        // v4.88：竞技场纪录单独存（arena_best_wave / arena_best_kills）+ 本地榜
        // Top10 入榜（freshRun 防重、种子局入榜带标注、纪录键不认种子局，
        // 同无尽爬塔口径）；无通关 wins。
        if (game.isArena()) {
            if (!game.seededRun) {
                if (game.arenaWave > prefs.getInt("arena_best_wave", 0))
                    e.putInt("arena_best_wave", game.arenaWave)
                if (game.kills > prefs.getInt("arena_best_kills", 0))
                    e.putInt("arena_best_kills", game.kills)
            }
            if (freshRun) {
                val entry = ArenaLogic.Entry(game.arenaWave, game.kills, game.character,
                    game.difficulty, java.time.LocalDate.now().toString(), game.seededRun)
                val (board, rank) = ArenaLogic.insert(
                    ArenaLogic.decodeBoard(prefs.getString(ArenaLogic.BOARD_KEY, null)), entry)
                lastArenaRank = rank
                e.putString(ArenaLogic.BOARD_KEY, ArenaLogic.encodeBoard(board))
            }
            e.apply()
            return
        }
        // v4.79：大地图纪录单独存（world_deepest / world_kills），不写主线分难度键；
        // 无通关终点（战死结算残响走通用漏斗），名人堂只进击杀/残响两榜。
        if (game.isWorld()) {
            if (!game.seededRun) {
                if (game.floor > prefs.getInt("world_deepest", 0)) e.putInt("world_deepest", game.floor)
                if (game.kills > prefs.getInt("world_kills", 0)) e.putInt("world_kills", game.kills)
            }
            e.apply()
            return
        }
        val d = game.difficulty
        // v3.22：种子局不写主线分难度纪录键（只进名人堂），口径同每日分支
        if (!game.seededRun) {
        // v1.8.2：战绩按难度分键写，不同难度不混记；普通难度同时维护旧版全局键
        // （键名沿用 v1.5 的 rec_deepest / rec_kills，升级前的纪录本就是普通难度，延续不丢）
        if (game.floor > recInt("rec_deepest", d)) e.putInt("rec_deepest_$d", game.floor)
        if (game.kills > recInt("rec_kills", d)) e.putInt("rec_kills_$d", game.kills)
        if (game.state == Game.STATE_VICTORY) e.putInt("wins_$d", recInt("wins", d) + 1)
        if (d == Game.DIFF_NORMAL) {
            if (game.floor > prefs.getInt("rec_deepest", 0)) e.putInt("rec_deepest", game.floor)
            if (game.kills > prefs.getInt("rec_kills", 0)) e.putInt("rec_kills", game.kills)
            if (game.state == Game.STATE_VICTORY) e.putInt("wins", prefs.getInt("wins", 0) + 1)
        }
        }
        // v2.5：主线通关成就（累计次数以 achWinsTotal 播种口径为底 +1，与分难度 wins 键并行维护）
        // v3.22：种子局不推进通关成就/累计通关/NG 解锁（防拿易图种子刷进度），同纪录隔离口径
        if (freshRun && !game.seededRun && game.state == Game.STATE_VICTORY) {
            val winsTotal = achWinsTotal() + 1
            e.putInt("ach_wins_total", winsTotal)
            settleAch(Game.ACH_VICTORY)
            if (winsTotal >= 3) settleAch(Game.ACH_VETERAN)
            // v3.3：新周目解锁与成就——与通关成就同点、同 freshRun 防重口径：
            // 通关 NG+n 解锁 NG+(n+1)（规则 Game.ngUnlockAfter，封顶 NG_MAX_LEVEL）；
            // 本分支只在主线模式走到（每日/无尽/连战已在上方各自 return），game.ngLevel 即本局周目
            val curNgMax = ngMaxUnlocked()
            val newNgMax = Game.ngUnlockAfter(game.ngLevel, curNgMax)
            if (newNgMax > curNgMax) {
                e.putInt("ng_max_unlocked", newNgMax)
                lastNgUnlocked = newNgMax
            }
            if (game.ngLevel >= 1) settleAch(Game.ACH_NG1)
            if (game.ngLevel >= 3) settleAch(Game.ACH_NG3)
        }
        e.apply()
        // v3.20：成就奖励在上方残响发放之后才入账（settleAch 走 achUnlock 发奖），
        // 结算页展示的余额在函数末尾统一按最终值刷新，避免少报本局成就奖励
        lastShardsBalance = metaShards()
    }

    /** v2.2：两个 yyyyMMdd 日期键是否恰隔一个自然日（a 的次日 == b）。解析失败按不连续处理。 */
    private fun isPrevDay(a: String, b: String): Boolean = try {
        val fmt = java.time.format.DateTimeFormatter.BASIC_ISO_DATE
        java.time.LocalDate.parse(a, fmt).plusDays(1) == java.time.LocalDate.parse(b, fmt)
    } catch (e: Exception) { false }

    /**
     * v3.22：名人堂写入——只在 recordRunEnd 的 freshRun 块内调用（与残响/战绩累计
     * 同一道 run_id 防重，重复结算不重复喂榜）。五榜口径：主线/无尽喂到达层数、
     * 连战喂撑到轮次（各只认本模式的局）、击杀与残响喂全模式总榜（残响取本局结算
     * 实发量 lastShardsEarned）；刷新判定走 Game.hofBeats（严格大于才换，同值保留
     * 先达者）；条目 = 数值+本局角色+结算当天日期+种子局标注，编码走 Game.hofEncode。
     */
    private fun updateHallOfFame(e: SharedPreferences.Editor) {
        val today = java.time.LocalDate.now().toString()   // yyyy-MM-dd
        fun feed(idx: Int, value: Int) {
            val key = Game.HOF_KEYS[idx]
            if (Game.hofBeats(value, Game.hofDecode(prefs.getString(key, null)))) {
                e.putString(key, Game.hofEncode(
                    Game.HofEntry(value, game.character, today, game.seededRun, game.contractId)))
            }
        }
        when (game.mode) {
            Game.MODE_STORY -> feed(0, game.floor)
            Game.MODE_ENDLESS -> feed(1, game.floor)
            Game.MODE_RUSH -> feed(2, game.rushRound)
            Game.MODE_ABYSS -> feed(5, game.floor)   // v4.0：远征最深层（与无尽榜分开）
            Game.MODE_WEEKLY -> feed(6, game.floor)   // v4.9：周挑战最深层（第七榜）
            Game.MODE_ARENA -> feed(7, game.arenaWave)   // v4.88：竞技场最高波（第八榜）
        }
        feed(3, game.kills)
        feed(4, lastShardsEarned)
    }

    /** v2.2：今天的每日挑战种子与日期键（当地日期）。 */
    private fun todayDailySeed(): Long {
        val d = java.time.LocalDate.now()
        return Game.dailySeedFor(d.year, d.monthValue, d.dayOfMonth)
    }

    private fun todayKey(): String =
        java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)

    /** v4.9：本周的每周挑战种子（当地日期的 ISO 周，与每日同为当地时区口径）。 */
    private fun thisWeekSeed(): Long {
        val d = java.time.LocalDate.now()
        val iso = java.time.temporal.WeekFields.ISO
        return Game.weeklySeedFor(d.get(iso.weekBasedYear()), d.get(iso.weekOfWeekBasedYear()))
    }

    /** v2.2：当前有效连续通关天数——上次通关日是今天或昨天才算数，再早即已断签（展示 0）。 */
    private fun effectiveDailyStreak(): Int {
        val last = prefs.getString("daily_streak_last", null) ?: return 0
        val t = todayKey()
        return if (last == t || isPrevDay(last, t)) prefs.getInt("daily_streak", 0) else 0
    }

    override fun onResume() {
        super.onResume()
        // v4.26：未知来源授权页返回后自动续在线升级；v4.75 商店版无自更新不续装
        if (!BuildChannel.STORE_BUILD) Updater.onResume(this)
        Sfx.onForeground()
        if (inGame) {
            // v4.67 外部评审余项：切后台只解除后台暂停——暂停菜单/大地图/
            // 事件弹窗在场时回前台不得误解暂停（怪贴脸时地图打开血量冻结）
            if (game.state == Game.STATE_PLAYING && game.pendingEvent == Game.EV_NONE &&
                !pauseMenuShowing && !gameView.bigMapOpen &&
                eventDialog?.isShowing != true) game.paused = false
            gameView.startLoop()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** v3.8：系统状态栏高度（px）。targetSdk 35 在 Android 15 起强制 edge-to-edge，
     *  内容会画到状态栏底下（真机截图实证：血量数字被系统图标截断），HUD 须自留安全区。
     *  资源口径取不到时回退 WindowInsets，再取不到按 24dp 兜底。 */
    private fun statusBarHeightPx(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        if (resId > 0) {
            val v = resources.getDimensionPixelSize(resId)
            if (v > 0) return v
        }
        return dp(24)
    }

    /** v4.27：底部导航栏高度（px），主菜单底部安全区用（edge-to-edge 下内容不钻导航栏）。 */
    private fun navBarHeightPx(): Int {
        val resId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        if (resId > 0) {
            val v = resources.getDimensionPixelSize(resId)
            if (v > 0) return v
        }
        return 0
    }

    private fun buildUi() {
        // v1.7.5 全屏沉浸：根改 FrameLayout 叠层——GameView 铺满全屏，HUD/操作/日志全部悬浮其上，
        // 开始画面是独立全屏层盖在最上。旧版纵向三段式（HUD+一条游戏区+190dp 操作区）退役。
        root = FrameLayout(this).apply { setBackgroundColor(UiKit.bgDeep) }

        gameView = GameView(this, game).apply { visibility = View.GONE }
        gameView.hudInsetPx = dp(104).toFloat() // 小地图避开悬浮 HUD（v1.7.7 瘦身后的高度）
        root.addView(gameView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        controlsView = ControlsView(this, game).apply { visibility = View.GONE }
        controlsView.onMapTap = { x, y -> gameView.handleMapTap(x, y) }   // v4.21：小地图点按展开大地图
        // v4.30：大地图干净模态层——隐藏按键层/暂停键/属性角标/HUD（不再半透明残影），
        // 触摸落到 GameView 只关地图；关闭按 inGame 恢复
        gameView.onBigMapChanged = { open ->
            if (open) {
                controlsView.visibility = View.GONE
                pauseBtn.visibility = View.GONE
                attrBadge.visibility = View.GONE
                hud.visibility = View.GONE
            } else if (inGame) {
                controlsView.visibility = View.VISIBLE
                pauseBtn.visibility = View.VISIBLE
                hud.visibility = View.VISIBLE
                refreshAttrBadge()
            }
        }
        // v4.30 新手引导：prefs 开关/完成位灌入 GameView，完成位变化落盘
        ControlSettings.ensureLoaded(this)
        gameView.guideEnabled = ControlSettings.guideOn
        gameView.guideMask = ControlSettings.guideMask
        gameView.onGuideMaskChanged = { mask -> ControlSettings.setGuideMask(this, mask) }
        // v4.43：局内目标提示开关 + 首次系统提示完成位灌入
        gameView.objectiveEnabled = ControlSettings.objectiveOn
        gameView.tipMask = ControlSettings.tipMask
        gameView.onTipMaskChanged = { mask -> ControlSettings.setTipMask(this, mask) }
        gameView.onGuideStepChanged = { step -> controlsView.guideStep = step; controlsView.invalidate() }
        root.addView(controlsView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 开始层：砖墙纹理铺满（纹理取不到时回退纯色），标题与菜单面板排在纹理上
        startLayer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.brickWallpaper(this@MainActivity) ?: ColorDrawable(UiKit.bgDeep)
        }

        titleView = StrokeTitleView(this).apply {
            text = "地牢探险"
            textSize = UiKit.textDisplay
            setTextColor(UiKit.gold)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            strokeWidthPx = dp(9).toFloat()
            // v4.18：顶部内边距含状态栏安全区（edge-to-edge 下标题不钻到系统图标底下）
            setPadding(0, dp(8) + statusInsetPx, 0, dp(2)) // v4.36 再收紧：模式区首行完整露出
        }
        startLayer.addView(titleView)

        bestView = TextView(this).apply {
            textSize = UiKit.textSmall   // v4.17：长纪录串单行可容，不再孤字换行
            setTextColor(UiKit.paleGold)
            gravity = Gravity.CENTER
            // v4.18：纪录行胶囊化——与下方选择区拉开层级，一眼是「成绩」不是说明文字
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat() // v4.25 纪录行直角石板签
                setColor(UiKit.panelFillAlt)
                setStroke(dp(1), UiKit.steelDeep)
            }
            setPadding(dp(14), dp(5), dp(14), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) }
        }

        startMenu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(12) + navBarHeightPx()) // v4.27 顶内边距 14dp 防纪录行贴边裁切；底加导航栏安全区
            // 半透明面板：身后的砖墙纹理隐约透出，不再是实心板压在虚空上
            background = UiKit.panelBg(this@MainActivity, fill = UiKit.withAlpha(UiKit.panelFill, 232))
        }
        startMenu.addView(bestView)
        continueBtn = menuButton("继续游戏", MenuBtnStyle.NORMAL)
        newBtn = menuButton("开始游戏", MenuBtnStyle.PRIMARY)
        updateBtn = menuButton("检查更新", MenuBtnStyle.WEAK)
        settingsBtn = menuButton("设置", MenuBtnStyle.NORMAL)
        metaBtn = menuButton("局外成长", MenuBtnStyle.NORMAL)   // v2.1
        campBtn = menuButton("🏕 营地", MenuBtnStyle.NORMAL)   // v4.65
        achBtn = menuRowButton("成就")   // v2.5（v3.4 改档案行三等分小按钮）
        codexBtn = menuRowButton("图鉴", leftMarginDp = 8)   // v3.1（同上）
        statsBtn = menuRowButton("战绩", leftMarginDp = 8)   // v3.4
        hofBtn = menuRowButton("名人堂", leftMarginDp = 8)   // v3.22（档案行改四等分）
        seedBtn = menuButton("🌱 种子局", MenuBtnStyle.NORMAL)   // v3.22（v4.48 与挑战码并排，文案缩短）
        challengeBtn = menuButton("🏁 导入挑战码", MenuBtnStyle.NORMAL)   // v4.48
        // 角色选择（开始游戏前选人，三选一）
        val charLabel = UiKit.sectionHeader(this, "选择角色")   // v4.18 分区标题
        startMenu.addView(charLabel)
        // v4.17：7 卡改 4+3 两行——单排每卡仅约 43dp 宽（热区 <48dp、四字名被迫
        // 8.5sp）；两行后每卡约 78dp，名字回到正文档 15sp，热区达标。
        charRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val charRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        val uiSprites = UiKit.sprites(this)
        for (i in Game.CHAR_NAMES.indices) {
            // 选人卡片（v1.7.4）：上方职业像素精灵图 + 下方名字，选中态由 refreshCharUi 切金色粗描边
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                // v4.15：7 卡同排——横向 padding 4→2、卡间距 6→4，给四字名「炼金术士」腾宽度
                setPadding(dp(4), dp(5), dp(4), dp(4)) // v4.36 选人卡再压 4dp（模式区硬裁共识）
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (i % 4 > 0) leftMargin = dp(6) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedChar = i
                    prefs.edit().putInt("char", i).apply()
                    refreshCharUi()
                }
            }
            val spr = uiSprites?.heroIdle?.getOrNull(i)
            if (spr != null) {
                card.addView(ImageView(this).apply {
                    setImageBitmap(UiKit.nearest(spr, 3))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)) // v4.36 修复轮 精灵 42→32dp 模式卡说明完整露出
                    adjustViewBounds = true
                })
            }
            val nameTv = TextView(this).apply {
                text = Game.CHAR_NAMES[i]
                // 名字满宽单行居中（v4.17 两行排布后不再需要按字数缩字）
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setSingleLine(true)
                // v4.17：4+3 两行后卡宽约 78dp，四字名正文档 15sp 单行可容
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
            }
            charNameViews.add(nameTv)
            card.addView(nameTv)
            charBtns.add(card)
            if (i < 4) charRow.addView(card) else charRow2.addView(card)
        }
        startMenu.addView(charRow)
        startMenu.addView(charRow2)
        charDesc = TextView(this).apply {
            textSize = UiKit.textSmall
            setTextColor(UiKit.infoBlue)
            gravity = Gravity.CENTER
            minLines = 2   // v4.19：固定两行（名+生命一行、特性一行），不再孤尾折行
            setPadding(0, 0, 0, dp(3)) // v4.36
        }
        startMenu.addView(charDesc)
        // v1.8.2：难度选择（三档小卡，语言与选人卡一致：选中金边；只影响新局，继续游戏沿用存档难度）
        val diffLabel = UiKit.sectionHeader(this, "选择难度")   // v4.18 分区标题
        startMenu.addView(diffLabel)
        diffRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7) }
        }
        for (i in Game.DIFF_NAMES.indices) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(4), dp(4), dp(3)) // v4.36 修复轮再压
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (i > 0) leftMargin = dp(8) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedDifficulty = i
                    prefs.edit().putInt("difficulty", i).apply()
                    refreshDiffUi()
                }
            }
            val nameTv = TextView(this).apply {
                text = Game.DIFF_NAMES[i]
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            diffNameViews.add(nameTv)
            card.addView(nameTv)
            card.addView(TextView(this).apply {
                text = Game.DIFF_DESC[i]
                textSize = UiKit.textMicro
                setTextColor(UiKit.textSub)
                gravity = Gravity.CENTER
                minLines = 2   // v4.18：说明两行等高（「标准体验」单行也不矮一截）
                setPadding(0, dp(2), 0, 0)
            })
            diffBtns.add(card)
            diffRow.addView(card)
        }
        startMenu.addView(diffRow)
        // v2.0：模式选择（小卡与难度行同语言；只影响新局，继续游戏沿用存档模式）
        // v4.9：模式扩到六档——改 3×2 两行（六卡同排每卡太窄、四字名必裁），
        // 每周挑战卡说明动态显示本周规则名（refreshModeUi 刷新，跨周自动换）
        val modeLabel = UiKit.sectionHeader(this, "选择模式")   // v4.18 分区标题
        startMenu.addView(modeLabel)
        modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val modeRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7) }
        }
        for (i in Game.MODE_NAMES.indices) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(4), dp(4), dp(3)) // v4.36 修复轮再压
                minimumHeight = dp(UiKit.minHitDp)   // v4.79：七模式卡热区 ≥48dp 保底
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (i % 3 > 0) leftMargin = dp(8) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedMode = i
                    prefs.edit().putInt("mode", i).apply()
                    refreshModeUi()
                }
            }
            val nameTv = TextView(this).apply {
                text = Game.MODE_NAMES[i]
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            modeNameViews.add(nameTv)
            card.addView(nameTv)
            val descTv = TextView(this).apply {
                text = Game.MODE_DESC[i]
                textSize = UiKit.textMicro
                setTextColor(UiKit.textSub)
                gravity = Gravity.CENTER
                minLines = 2   // v4.18：说明两行等高（每周卡动态单行说明也不矮一截）
                setPadding(0, dp(2), 0, 0)
            }
            modeDescViews.add(descTv)
            card.addView(descTv)
            modeBtns.add(card)
            if (i < 4) modeRow.addView(card) else modeRow2.addView(card)   // v4.88 八模式 4+4
        }
        startMenu.addView(modeRow)
        startMenu.addView(modeRow2)
        // v3.3：周目选择（步进器）——选项 0..已解锁最高（上限 NG_MAX_LEVEL=10），横排卡
        // 放不下故用步进器：左右箭头切档、中间显示当前周目与说明。仅主线模式且已解锁
        // NG+≥1 时显示（refreshNgUi 控制可见性）；只影响新局，继续游戏沿用存档周目
        ngLabel = UiKit.sectionHeader(this, "选择周目")   // v4.18 分区标题
        startMenu.addView(ngLabel)
        ngRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        fun ngArrow(label: String, delta: Int): TextView = TextView(this).apply {
            text = label
            textSize = UiKit.textBody
            setTextColor(UiKit.gold)
            gravity = Gravity.CENTER
            minWidth = dp(UiKit.minHitDp); minHeight = dp(UiKit.minHitDp)   // v4.17 热区 ≥48dp
            setPadding(dp(20), dp(7), dp(20), dp(7))
            background = UiKit.cardBg(this@MainActivity, false)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val next = (selectedNg + delta).coerceIn(0, ngMaxUnlocked())
                if (next != selectedNg) {
                    selectedNg = next
                    prefs.edit().putInt("ng", next).apply()
                    refreshNgUi()
                }
            }
        }
        ngRow.addView(ngArrow("◀", -1))
        ngValueView = TextView(this).apply {
            textSize = UiKit.textBody
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
        }
        ngRow.addView(ngValueView)
        ngRow.addView(ngArrow("▶", +1))
        startMenu.addView(ngRow)
        startMenu.addView(continueBtn)
        startMenu.addView(newBtn)
        // v4.48：种子局与导入挑战码并排一行（同为「码」型入口，纵向空间零增量、热区各 ≥48dp）
        val codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seedBtn.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { bottomMargin = dp(10) }
        challengeBtn.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { bottomMargin = dp(10); leftMargin = dp(8) }
        codeRow.addView(seedBtn); codeRow.addView(challengeBtn)
        startMenu.addView(codeRow)
        // v4.18：设置/局外成长改并排一行（同为「系统」型入口），检查更新沉到档案行
        // 之下弱化——旧版全宽弱按钮夹在主按钮与设置之间抢焦点、还多占一行纵向空间
        val sysRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        // v4.65：营地加入系统行改三等分（评审团清单轮共识：零新增行、纵向不增长，
        // 每格热区仍 ≥48dp；档案行保留不动，营地内另有档案聚合入口）
        settingsBtn.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        campBtn.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
        metaBtn.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
        sysRow.addView(settingsBtn)
        sysRow.addView(campBtn)
        sysRow.addView(metaBtn)
        startMenu.addView(sysRow)
        // v3.4：档案三入口（成就/图鉴/战绩）改一行三等分——开始画面全宽按钮已达 6 个，
        // 档案类都是「查看」型面板，收成一行省纵向空间，主按钮区保持全宽醒目
        // v3.22：名人堂加入档案行改四等分（行高不变、纵向空间零增量，ScrollView 兜底）
        val archiveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        archiveRow.addView(achBtn)
        archiveRow.addView(codexBtn)
        archiveRow.addView(statsBtn)
        archiveRow.addView(hofBtn)
        startMenu.addView(archiveRow)
        // v4.18：检查更新沉底弱化（版本信息不抢开局焦点）；v4.75 商店版不挂此按钮
        if (!BuildChannel.STORE_BUILD) startMenu.addView(updateBtn)
        // v1.7.8：上次崩溃报告入口（小字弱按钮，仅有未读崩溃记录时显示）
        crashBtn = TextView(this).apply {
            text = "⚠ 上次崩溃报告（点开查看）"
            textSize = UiKit.textSmall
            setTextColor(UiKit.dangerSoft)
            gravity = Gravity.CENTER
            minHeight = dp(UiKit.minHitDp)   // v4.17 热区 ≥48dp
            setPadding(0, dp(10), 0, dp(2))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { showCrashReport() }
        }
        startMenu.addView(crashBtn)
        // v3.19.1：菜单面板套一层 ScrollView。面板内容约 800dp（选人/难度/模式/周目
        // 三组卡片 + 5 个主按钮 + 档案行），矮屏（640dp 级，如 720×1280@320dpi）下
        // 旧版靠 weight 压缩 + 面板内居中，内容比面板高时上下两头被裁出屏外、按钮
        // 点不到且无从滚动（v3.19 冒烟靠临时改密度才绕过）。套滚动层后矮屏可纵向
        // 滑动够到全部按钮；isFillViewport=true 让高屏时面板仍撑满标题下方剩余
        // 空间、内容继续垂直居中（startMenu 的 gravity=CENTER 不变），观感不回退。
        // v4.33：底部实色渐隐盖层替代原生双边 fading edge（顶部残影/选中边穿渐隐）
        val startScroll = BottomFadeScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        startScroll.addView(startMenu, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        startLayer.addView(startScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(4); bottomMargin = dp(6)
        })
        continueBtn.setOnClickListener {
            Sfx.play("click")
            if (loadRun()) {
                // v4.53 修复轮：旧档继续一次性难度提示（同局旧怪旧系数/新怪新系数）
                if (!prefs.getBoolean("v460_diff_notice", false)) {
                    prefs.edit().putBoolean("v460_diff_notice", true).apply()
                    Toast.makeText(this, DifficultyLogic.NOTICE, Toast.LENGTH_LONG).show()
                }
                enterGame()
            } else {
                Toast.makeText(this, "没有可继续的存档", Toast.LENGTH_SHORT).show()
                showStartScreen() // 存档已失效被清掉时同步刷新按钮可见性
            }
        }
        newBtn.setOnClickListener { Sfx.play("click"); confirmNewRun() }
        updateBtn.setOnClickListener { Sfx.play("click"); Updater.check(this, manual = true) }
        settingsBtn.setOnClickListener { Sfx.play("click"); openSettings(fromPause = false) }
        metaBtn.setOnClickListener { Sfx.play("click"); openMetaPanel() }
        campBtn.setOnClickListener { Sfx.play("click"); openCampPanel() }   // v4.65
        achBtn.setOnClickListener { Sfx.play("click"); openAchPanel() }
        codexBtn.setOnClickListener { Sfx.play("click"); openCodexPanel() }
        statsBtn.setOnClickListener { Sfx.play("click"); openStatsPanel() }
        hofBtn.setOnClickListener { Sfx.play("click"); openHallOfFamePanel() }   // v3.22
        seedBtn.setOnClickListener { Sfx.play("click"); promptSeedCode() }   // v3.22
        challengeBtn.setOnClickListener { Sfx.play("click"); promptChallengeCode() }   // v4.48

        hud = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // v3.8：顶部内边距含状态栏安全区，整条 HUD 下移避开系统时间/图标
            setPadding(dp(10), dp(3) + statusInsetPx, dp(10), dp(3)) // v4.24 HUD收敛高度
            visibility = View.GONE
            // v1.7.5 悬浮底板：半透明深色 + 下圆角，压在全屏画面顶部，不再独占布局高度
            // v1.7.7：底板 alpha 再降到 ≈64%（163/255），下方地图隐约透出
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                val r = dp(6).toFloat() // v4.24 切角小圆角
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r)
                setColor(UiKit.scrimHudDeep)
                setStroke(dp(1), UiKit.steelDeep) // v4.24 HUD冷钢边统一
            }
        }
        val hudSprites = UiKit.sprites(this)
        // 血行：像素心图标 + 分段血条 + 数字
        hpRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hpIcon = ImageView(this).apply {
            if (hudSprites != null) setImageBitmap(UiKit.nearest(hudSprites.heart, 2))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
            adjustViewBounds = true
        }
        hpRow.addView(hpIcon)
        hpBar = SegmentBarView(this, UiKit.hpRed)
        hpRow.addView(hpBar, LinearLayout.LayoutParams(0, dp(15), 1f).apply { leftMargin = dp(6) })
        hpText = TextView(this).apply {
            textSize = UiKit.textBody; setTextColor(UiKit.textMain)   // v4.18：血量数字升正文档，小屏一眼可读
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(1f, 1.5f, 1.5f, UiKit.shadowHard)
            setPadding(dp(8), 0, 0, 0)
        }
        hpRow.addView(hpText)
        // v3.8：状态标记排（试炼/变异/祭坛/血契的小图标）；内容由 refreshHud 按
        // Game.hudBadgeTexts 重建，无状态时整排 GONE 不占位。
        // v4.18：由血行右端改到信息行下方独立成排——徽章多时（试炼+变异+羁绊+狂暴+
        // 护盾+诅咒+挑战）旧位把血条挤成一小截、徽章还可能溢出屏外；独立排后
        // 血条恒定满宽，HUD 高度变化由 updateHudChrome 实测同步小地图/浮条避让。
        badgeBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        // 顶行只剩血行（v3.8：暂停键已搬出顶栏——悬浮到小地图下方单独成键，见 logToast 之后）
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(hpRow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hud.addView(topRow)
        // 能量行：蓝药瓶图标 + 分段蓝条 + 数字
        enRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val enIcon = ImageView(this).apply {
            if (hudSprites != null) setImageBitmap(UiKit.nearest(hudSprites.flaskBigBlue, 2))
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14))
            adjustViewBounds = true
        }
        enRow.addView(enIcon)
        enBar = SegmentBarView(this, UiKit.enBlue)
        enRow.addView(enBar, LinearLayout.LayoutParams(0, dp(10), 1f).apply { leftMargin = dp(6) })
        enText = TextView(this).apply {
            // v3.8：信息行文字提亮一档（旧 textSub 在深紫底上对比不足）
            textSize = UiKit.textMicro; setTextColor(UiKit.textSoft)
            typeface = Typeface.DEFAULT_BOLD   // v4.18：能量数字加粗保可读
            setPadding(dp(8), 0, 0, 0)
        }
        enRow.addView(enText)
        hud.addView(enRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        // 信息行：左=等级圆徽（经验细条贴其下），中=一行信息文本，右=金币胶囊
        // v3.8：经验数字从信息行退役——旧版「经验 68/840」与信息文本同行打架（截图实证），
        // 改为圆徽+细条只读进度；精确数值仍可在暂停菜单/角色信息里看（原有口径不变）
        infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val levelBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        levelBadge = TextView(this).apply {
            textSize = UiKit.textSmall; setTextColor(UiKit.textMain)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat() // v4.25 方徽直角
                setColor(UiKit.panelFillAlt)
                setStroke(dp(2), UiKit.steelEdge)
            }
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
        }
        levelBox.addView(levelBadge)
        xpBar = SegmentBarView(this, UiKit.successGreen, segments = 1)
        levelBox.addView(xpBar, LinearLayout.LayoutParams(dp(26), dp(4)).apply { topMargin = dp(2) })
        infoRow.addView(levelBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(8)
        })
        infoText = TextView(this).apply {
            textSize = UiKit.textSmall; setTextColor(UiKit.textMain)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            // v3.19：自动缩字（v4.17 阶梯化：小字 13sp 起、最小微字下限 11sp）——长信息串（连战轮次+复活币+天赋数）
            // 与金币胶囊同行时旧版固定字号直接截断成「复活..」（用户真机截图）；
            // 改为先缩字保全串，缩到下限仍放不下才走 ellipsize 兜底。
            setAutoSizeTextTypeUniformWithConfiguration(
                11, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        infoRow.addView(infoText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        goldPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.pillBg(this@MainActivity)
            setPadding(dp(8), dp(3), dp(10), dp(3))
        }
        val goldIcon = ImageView(this).apply {
            if (hudSprites != null) setImageBitmap(UiKit.nearest(hudSprites.coin, 3))
            layoutParams = LinearLayout.LayoutParams(dp(15), dp(15))
            adjustViewBounds = true
        }
        goldPill.addView(goldIcon)
        goldText = TextView(this).apply {
            textSize = UiKit.textBody; setTextColor(UiKit.gold)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(5), 0, 0, 0)
        }
        goldPill.addView(goldText)
        infoRow.addView(goldPill, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(8)
        })
        hud.addView(infoRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(3)
        })
        hud.addView(badgeBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(3)
        })
        // 武器槽（v1.7.5 是独立一行的小框；v1.7.7 并入能量行右端，不再独占一行）：
        // 品质色边框小框（glyph 图标 + 短名/伤害），边框色在 refreshHud 里按当前武器品质刷新
        weaponSlot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(8), dp(2))
        }
        weaponGlyph = FrameLayout(this).apply {   // v4.64 图形武器图标(原 emoji 文字)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)) }
        weaponSlot.addView(weaponGlyph)
        weaponText = TextView(this).apply {
            textSize = UiKit.textSmall; typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), 0, 0, 0)
            // v4.18：限宽省略——长武器名（觉醒·传说武器+锻造标注）不再把能量条挤没
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(150)
        }
        weaponSlot.addView(weaponText)
        enRow.addView(weaponSlot, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(8)
        })
        // v4.3：副武器小槽紧贴武器槽右侧（同排不新占行高）：⇄ 标记 + glyph + 武器短名，
        // 边框按副武器品质色；无副武器时 GONE（refreshHud 同步），不挤压能量行
        subWeaponSlot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(2), dp(7), dp(2))
            visibility = View.GONE
        }
        subWeaponText = TextView(this).apply {
            textSize = UiKit.textMicro; typeface = Typeface.DEFAULT_BOLD
            maxLines = 1   // v4.18：副槽限宽省略，同武器槽口径
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(84)
        }
        subWeaponSlot.addView(subWeaponText)
        enRow.addView(subWeaponSlot, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(5)
        })
        root.addView(hud, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // 日志浮动提示条（v1.7.5）：画面上方居中悬浮，新日志出现时显示、约 3 秒后淡出；
        // 不占布局高度，常驻日志行退役（内容仍完整显示，只是换载体）
        logToast = TextView(this).apply {
            textSize = UiKit.textSmall
            setTextColor(UiKit.infoBluePale)
            gravity = Gravity.CENTER
            // v3.19：限宽 + 允许 3 行换行——旧版不限宽，长日志横贯全屏、右端钻到暂停键
            // 下面，文字又压在掉落物图标阵上难读（用户真机截图）。限宽 = 屏宽 −168dp
            // （右侧让出暂停键列、左侧留边），超长日志换行而不是顶到屏幕边缘；
            // 底色同步加深一档（168→190），压住繁杂背景保可读性。
            maxLines = 2   // v4.18：2 行封顶（槽位表 hudLogTopDp 预留 44dp，与委托浮条不重叠）
            ellipsize = android.text.TextUtils.TruncateAt.END   // v4.20：超长行省略号收尾，不静默裁字
            maxWidth = resources.displayMetrics.widthPixels - dp(168)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat() // v4.25 浮条直角石板
                setColor(UiKit.scrimPill)
                setStroke(dp(1), UiKit.steelDeep)
            }
            setShadowLayer(1f, 1.5f, 1.5f, UiKit.shadowHard)
            visibility = View.GONE
        }
        root.addView(logToast, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(108) })   // 初值，updateHudChrome 按 HUD 实测高+槽位表校准

        // v3.8：委托浮现提示——新委托/进度变化时在日志浮条下方浮现、4 秒淡出，不再常驻信息行占行
        questToast = TextView(this).apply {
            textSize = UiKit.textSmall
            setTextColor(UiKit.paleGold)
            gravity = Gravity.CENTER
            maxLines = 1
            // v4.18：限宽省略（同日志浮条口径）——长委托串不再钻到小地图/暂停键底下
            maxWidth = resources.displayMetrics.widthPixels - dp(168)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat() // v4.25 浮条直角石板
                setColor(UiKit.scrimHud)
                setStroke(dp(1), UiKit.goldDeep)
            }
            setShadowLayer(1f, 1.5f, 1.5f, UiKit.shadowHard)
            visibility = View.GONE
        }
        root.addView(questToast, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(146) })   // 初值，updateHudChrome 按槽位表校准

        // v3.28：主题名横幅——进新主题段首层时浮现（判定在 refreshHud 的主题钩子），
        // 表面与 logToast 同款（限宽 = 屏宽 −168dp、底板/描边/硬阴影、3.2 秒后淡出），
        // 字号略大、金字加粗；纵向排在委托浮条之下，避免与日志/委托同时出现时叠字。
        themeBanner = TextView(this).apply {
            // v4.21：横幅改小胶囊（正文→小字、内边距收紧）+ 槽位上移（UiKit 表），
            // 不再居中压住英雄；停留 3.2→2.2 秒（showThemeBanner）
            textSize = UiKit.textSmall
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(UiKit.gold)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END   // v4.20：同日志浮条防截断口径
            maxWidth = resources.displayMetrics.widthPixels - dp(168)
            setPadding(dp(14), dp(5), dp(14), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat() // v4.25 浮条直角石板
                setColor(UiKit.scrimPill)
                setStroke(dp(1), UiKit.steelDeep)
            }
            setShadowLayer(1f, 1.5f, 1.5f, UiKit.shadowHard)
            visibility = View.GONE
        }
        root.addView(themeBanner, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(186) })   // 初值，updateHudChrome 按槽位表校准

        // v3.8：暂停键搬出顶栏——悬浮在右上角小地图下方单独成键（圆形 ⏸、52dp、
        // 点击区即整键、四周不放其他控件）；纵向位置由 refreshHud 的 updatePauseBtnPos
        // 按「HUD 高 + 小地图高」动态排（连战模式隐藏小地图时自动上移补位）
        pauseBtn = Button(this).apply {
            text = "❚❚"   // v4.22：文本字形替代橙色 emoji，与深色键统一
            textSize = UiKit.textBody   // v4.18：字形收敛（旧 textTitle 在 52dp 圆里显臃肿）
            isAllCaps = false
            setTextColor(UiKit.textMain)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat() // v4.25 暂停键直角石板
                setColor(UiKit.withAlpha(UiKit.panelFill, 205))
                setStroke(dp(2), UiKit.steelEdge)
            }
            setPadding(0, 0, 0, dp(2))
            visibility = View.GONE
            UiKit.pressFeedback(this)   // v4.20：按压反馈统一
            setOnClickListener { Sfx.play("click"); openPauseMenu() }
        }
        root.addView(pauseBtn, FrameLayout.LayoutParams(dp(UiKit.minHitDp), dp(UiKit.minHitDp),   // v4.18：52→48dp（热区下限）
            Gravity.TOP or Gravity.END).apply {
            topMargin = dp(120); rightMargin = dp(10)
        })

        // v3.9：属性点角标——显示未分配点数；纵向位置由 updatePauseBtnPos 跟随暂停键
        // 同步，显隐/数字由 refreshAttrBadge 按「暂停键可见 && attrPoints>0」统一判定
        // （各暂停键显隐点与 refreshHud 都会调）
        // v3.19：由「22dp 红圆贴暂停键右上角」改为「小胶囊挂在暂停键正下方」——旧位正压
        // 暂停键金环与 ⏸ 字形、两位数时更显拥挤（用户真机截图：红圆「63」糊住暂停键），
        // 新位与键零重叠，暂停键完整可见可点，角标作键下小注脚。
        attrBadge = TextView(this).apply {
            textSize = UiKit.textMicro
            isAllCaps = false
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), 0, dp(6), 0)
            minWidth = dp(22)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat() // v4.25 角标直角
                setColor(UiKit.badgeRed)
                setStroke(dp(1), UiKit.steelEdge)
            }
            visibility = View.GONE
        }
        root.addView(attrBadge, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(20),
            Gravity.TOP or Gravity.END).apply {
            topMargin = dp(174); rightMargin = dp(10)
        })

        // 开始层最后加 = 叠层最上，盖住游戏层与 HUD
        root.addView(startLayer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // v1.8：全屏文案页（开场导入 / 结局页）——砖墙底 + 居中文案，点任意处翻页，右上角可跳过；
        // 叠在开始层之上，默认隐藏
        storyLayer = FrameLayout(this).apply {
            background = UiKit.brickWallpaper(this@MainActivity) ?: ColorDrawable(UiKit.bgDeep)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { advanceStory() }
        }
        storyText = TextView(this).apply {
            textSize = UiKit.textTitle
            setTextColor(UiKit.textMain)
            gravity = Gravity.CENTER
            setPadding(dp(36), 0, dp(36), 0)
            setLineSpacing(0f, 1.5f)
        }
        storyLayer.addView(storyText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val storySkip = TextView(this).apply {
            text = "跳过 ▸"
            textSize = UiKit.textBody
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            minHeight = dp(UiKit.minHitDp)   // v4.86：跳过热区补至 ≥48dp（旧版约 40dp）
            minWidth = dp(88)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { finishStory() }
        }
        storyLayer.addView(storySkip, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END).apply { topMargin = dp(28); rightMargin = dp(12) })
        storyHint = TextView(this).apply {
            text = "轻点任意处继续"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textWeak)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(28))
        }
        storyLayer.addView(storyHint, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM))
        root.addView(storyLayer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // v1.10.0：按键位置编辑工具条（最上层，默认隐藏）——提示文案 + 完成 / 恢复默认位置
        editBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(10))
            background = UiKit.panelBg(this@MainActivity, fill = UiKit.withAlpha(UiKit.panelFill, 238))
            visibility = View.GONE
        }
        editBar.addView(TextView(this).apply {
            text = "拖动摇杆区或按键区，移动整簇位置"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textMain)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        })
        val editRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        editRow.addView(editBarButton("恢复默认位置", primary = false) {
            ControlSettings.resetPositions(this)
            controlsView.applyControlSettings()
            Toast.makeText(this, "按键位置已恢复默认", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(10) })
        editRow.addView(editBarButton("完成", primary = true) { exitLayoutEdit() })
        editBar.addView(editRow)
        root.addView(editBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(112) })

        setContentView(root)
    }

    /** 编辑工具条的小果冻按钮（横排版，与 dialogJellyButton 同语言、尺寸更紧凑）。 */
    private fun editBarButton(label: String, primary: Boolean, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = UiKit.textBody
            if (primary) typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (primary) UiKit.gold else UiKit.textMain)
            background = if (primary) {
                UiKit.jellyBtn(this@MainActivity, UiKit.panelFill, UiKit.goldDeep, UiKit.gold, baseDp = 3f)
            } else {
                UiKit.jellyBtn(this@MainActivity, UiKit.panelFillAlt, UiKit.strokeDark, UiKit.textSub, baseDp = 3f)
            }
            minHeight = dp(UiKit.minHitDp)   // v4.17 热区下限 48dp
            setPadding(dp(16), 0, dp(16), 0)
            UiKit.pressFeedback(this)   // v4.20
            setOnClickListener { Sfx.play("click"); onClick() }
        }

    private enum class MenuBtnStyle { PRIMARY, NORMAL, WEAK }

    /** v1.7.4 果冻按钮：主按钮金描边、次按钮常规、检查更新弱化（规格 1-3）。
     *  v4.18：字号收敛到阶梯（旧 NORMAL 18sp 是阶梯外散值）、高度 60→56/52/48dp
     *  （v4.17 遗留「主菜单按钮偏高」）；样式抽成 applyMenuStyle 供继续/开始动态互换主次。 */
    private fun menuButton(label: String, style: MenuBtnStyle): Button = Button(this).apply {
        text = label
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
        applyMenuStyle(this, style)
        UiKit.pressFeedback(this)   // v4.20
    }

    /** v4.18：菜单按钮样式单收口——有存档时继续游戏升主按钮、开始游戏降次按钮
     *  （showStartScreen 按 hasSaveRun 互换），视觉权重永远给最可能的下一步。 */
    private fun applyMenuStyle(btn: Button, style: MenuBtnStyle) {
        btn.background = when (style) {
            MenuBtnStyle.PRIMARY -> UiKit.jellyBtn(
                this, UiKit.panelFill, UiKit.goldDeep, UiKit.gold)
            MenuBtnStyle.NORMAL -> UiKit.jellyBtn(
                this, UiKit.panelFillAlt, UiKit.strokeDark, UiKit.textSub)
            MenuBtnStyle.WEAK -> UiKit.jellyBtn(
                this, UiKit.panelFillAlt, UiKit.strokeDark, UiKit.strokeDark, baseDp = 2f)
        }
        btn.setTextColor(when (style) {
            MenuBtnStyle.PRIMARY -> UiKit.gold
            MenuBtnStyle.NORMAL -> UiKit.textMain
            MenuBtnStyle.WEAK -> UiKit.textWeak
        })
        btn.textSize = when (style) {
            MenuBtnStyle.PRIMARY -> UiKit.textTitle
            MenuBtnStyle.NORMAL -> UiKit.textBody
            MenuBtnStyle.WEAK -> UiKit.textSmall
        }
        btn.typeface = if (style == MenuBtnStyle.WEAK) Typeface.DEFAULT else Typeface.DEFAULT_BOLD
        // 高度阶梯：主 56 / 次 52 / 弱 48（均 ≥48dp 热区下限）；高度可随文字增高，
        // 继续按钮的存档信息两行时也不被裁切
        btn.minHeight = dp(when (style) {
            MenuBtnStyle.PRIMARY -> 56
            MenuBtnStyle.NORMAL -> 52
            MenuBtnStyle.WEAK -> UiKit.minHitDp
        })
    }

    /** v3.4：档案行小按钮（成就/图鉴/战绩三等分一行）——与 menuButton NORMAL 同果冻
     *  语言（深底+描边），只是更矮、三等分权重排布；行内间距由相邻按钮的 leftMargin 给。 */
    private fun menuRowButton(label: String, leftMarginDp: Int = 0): Button = Button(this).apply {
        text = label
        isAllCaps = false
        background = UiKit.jellyBtn(
            this@MainActivity, UiKit.panelFillAlt, UiKit.strokeDark, UiKit.textSub)
        setTextColor(UiKit.textMain)
        textSize = UiKit.textSmall   // v4.18：四等分后正文档「名人堂」折两行，降一档
        maxLines = 1
        typeface = Typeface.DEFAULT_BOLD
        minHeight = dp(UiKit.minHitDp)   // v4.18：档案行收敛到热区下限
        layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { if (leftMarginDp > 0) leftMargin = dp(leftMarginDp) }
        UiKit.pressFeedback(this)   // v4.20
    }

    private fun refreshCharUi() {
        for (i in charBtns.indices) {
            val selected = i == selectedChar
            charBtns[i].background = UiKit.cardBg(this, selected)
            charBtns[i].scaleX = if (selected) 1.05f else 1f
            charBtns[i].scaleY = if (selected) 1.05f else 1f
            charNameViews[i].setTextColor(if (selected) UiKit.gold else UiKit.textMain)
        }
        charDesc.text = "${Game.CHAR_NAMES[selectedChar]} · 生命 ${Game.CHAR_HP[selectedChar]}\n${Game.CHAR_TRAIT[selectedChar]}"
    }

    /** v1.8.2：战绩按难度分键（rec_deepest_<d> / rec_kills_<d> / wins_<d>），不同难度不混记。
     *  旧版全局键是难度系统之前（=普通难度）攒下的，只作普通难度的兜底读，不回写污染其他难度。 */
    private fun recInt(key: String, d: Int): Int {
        if (prefs.contains("${key}_$d")) return prefs.getInt("${key}_$d", 0)
        return if (d == Game.DIFF_NORMAL) prefs.getInt(key, 0) else 0
    }

    private fun updateBestViewInner() {
        // v2.2：每日挑战纪录行——今日最佳（层/击杀/是否通关）+ 连续通关天数 + 累计通关
        if (selectedMode == Game.MODE_DAILY) {
            val key = todayKey()
            val f = prefs.getInt("daily_best_floor_$key", 0)
            val k = prefs.getInt("daily_best_kills_$key", 0)
            val win = prefs.getInt("daily_best_win_$key", 0) == 1
            val streak = effectiveDailyStreak()
            val total = prefs.getInt("daily_clears_total", 0)
            bestView.text = when {
                f > 0 -> "今日最佳：${if (win) "已通关" else "到达第 $f 层"} · 击杀 $k" +
                    (if (streak > 0) " · 连续通关 $streak 天" else "") +
                    (if (total > 0) " · 累计通关 $total 次" else "")
                else -> "每日挑战：今天所有人同一局（种子 $key），难度固定普通。"
            }
            // v4.48：同种子历史/好友目标提示行
            val histN = ChallengeLogic.parseHistory(
                prefs.getString(ChallengeLogic.historyKey(key), null)).size
            val tgt = prefs.getString(ChallengeLogic.targetKey(key), null)
                ?.let { ChallengeLogic.decode(it) }
            if (histN > 0 || tgt != null) bestView.text = bestView.text.toString() +
                "\n🏁 同种子历史 $histN 次" +
                (if (tgt != null) " · 好友目标：第 ${tgt.floor} 层/击杀 ${tgt.kills}" else "")
            return
        }
        // v4.9：每周挑战纪录行——本周规则 + 本周最佳（按周键存，跨周自动重置）
        if (selectedMode == Game.MODE_WEEKLY) {
            val seed = thisWeekSeed()
            val rule = Game.weeklyRuleOfSeed(seed)
            val f = prefs.getInt(Game.weeklyBestKey("floor", seed), 0)
            val k = prefs.getInt(Game.weeklyBestKey("kills", seed), 0)
            val win = prefs.getInt(Game.weeklyBestKey("win", seed), 0) == 1
            val total = prefs.getInt("weekly_clears_total", 0)
            bestView.text = "本周规则【${Game.WEEKLY_RULE_NAMES[rule]}】：${Game.WEEKLY_RULE_DESC[rule]}\n" +
                when {
                    f > 0 -> "本周最佳：${if (win) "已通关" else "到达第 $f 层"} · 击杀 $k" +
                        (if (total > 0) " · 累计通关 $total 次" else "")
                    else -> "每周挑战：同周所有人同一局（种子 $seed），可反复挑战刷最佳，难度固定普通。"
                }
            return
        }
        // v2.9：连战纪录行——撑到第 N 轮 / 单局击杀（单独键 rush_best_*，不污染主线/无尽）
        if (selectedMode == Game.MODE_RUSH) {
            val round = prefs.getInt("rush_best_round", 0)
            val kills = prefs.getInt("rush_best_kills", 0)
            bestView.text = if (round > 0) {
                "最佳纪录（连战）：撑到第 $round 轮 · 单局击杀 $kills · Boss 越打越强，构筑越磨越利。"
            } else {
                "Boss 连战：单层竞技场，轮轮见 Boss——检验你的构筑成色。"
            }
            return
        }
        // v4.0：远征纪录行（与无尽分开存 abyss_deepest / abyss_kills）
        if (selectedMode == Game.MODE_ABYSS) {
            val deep = prefs.getInt("abyss_deepest", 0)
            val kills = prefs.getInt("abyss_kills", 0)
            bestView.text = if (deep > 0) {
                "最佳纪录（远征）：到达第 $deep 层 · 单局击杀 $kills · 深渊的账，要一层一层算。"
            } else {
                "深渊远征：每 5 层抉择一次——存入撤离落袋为安，或继续深入把倍率赌大。"
            }
            return
        }
        // v4.79：大地图纪录行（world_deepest / world_kills 独立键）
        if (selectedMode == Game.MODE_WORLD) {
            val deep = prefs.getInt("world_deepest", 0)
            val kills = prefs.getInt("world_kills", 0)
            bestView.text = if (deep > 0) {
                "最佳纪录（大地图）：到达区域等级 $deep · 单局击杀 $kills · 原野与地窟，一来一回。"
            } else {
                "大地图探索：开放原野采集探访地标，北边地窟通关后区域等级 +1、野外更危险。"
            }
            return
        }
        // v4.88：竞技场纪录行（arena_best_* + 榜首）
        if (selectedMode == Game.MODE_ARENA) {
            val wave = prefs.getInt("arena_best_wave", 0)
            val kills = prefs.getInt("arena_best_kills", 0)
            val top = ArenaLogic.decodeBoard(
                prefs.getString(ArenaLogic.BOARD_KEY, null)).firstOrNull()
            bestView.text = if (wave > 0) {
                "最佳纪录（竞技场）：撑到第 $wave 波 · 单局击杀 $kills" +
                    (if (top != null) " · 榜首 ${top.wave}波/${top.kills}杀" else "") +
                    " · 每 ${ArenaLogic.BOSS_EVERY} 波一只 Boss。"
            } else {
                "竞技场：波次生存，怪群一波强过一波、每 ${ArenaLogic.BOSS_EVERY} 波 Boss 波，成绩进本地榜 Top${ArenaLogic.BOARD_MAX}。"
            }
            return
        }
        // v2.0：纪录行随所选模式切换——无尽显示无尽最深层/击杀，主线沿用分难度纪录
        if (selectedMode == Game.MODE_ENDLESS) {
            val deep = prefs.getInt("endless_deepest", 0)
            val kills = prefs.getInt("endless_kills", 0)
            val towerTop = TowerLogic.decodeBoard(
                prefs.getString(TowerLogic.BOARD_KEY, null)).firstOrNull()
            bestView.text = if (deep > 0) {
                "最佳纪录（无尽）：到达第 $deep 层 · 单局击杀 $kills" +
                    (if (towerTop != null) " · 爬塔榜首 ${towerTop.floor}层/${towerTop.kills}杀" else "") +
                    " · 裂隙没有尽头。"
            } else {
                "无尽爬塔：无限下潜拼最深层，10/25 层里程碑有金币犒赏，成绩进本地爬塔榜 Top${TowerLogic.BOARD_MAX}。"
            }
            return
        }
        val d = selectedDifficulty
        val best = recInt("rec_deepest", d)
        val wins = recInt("wins", d)
        val bestKills = recInt("rec_kills", d)
        bestView.text = if (best > 0) {
            "最佳纪录（${Game.DIFF_NAMES[d]}）：到达第 $best 层 · 单局击杀 $bestKills" +
                if (wins > 0) " · 通关 $wins 次" else ""
        } else {
            "七角色 · 天赋构筑 · 14 种武器 5 档稀有度 · 通关 20 层 Boss 吧！"
        }
    }

    /** v4.71：纪录行 + 当前称号行（无称号不加行，防布局抖动）。 */
    private fun updateBestView() {
        updateBestViewInner()
        val t = wornTitleText()
        if (t != null) bestView.text = bestView.text.toString() + "\n称号：$t"
    }

    private fun refreshDiffUi() {
        for (i in diffBtns.indices) {
            val selected = i == selectedDifficulty
            diffBtns[i].background = UiKit.cardBg(this, selected)
            diffBtns[i].scaleX = if (selected) 1.05f else 1f
            diffBtns[i].scaleY = if (selected) 1.05f else 1f
            diffNameViews[i].setTextColor(if (selected) UiKit.gold else UiKit.textMain)
        }
        if (::bestView.isInitialized) updateBestView()   // 纪录行跟着当前所选难度走
    }

    /** v2.0：模式卡选中态刷新（与 refreshDiffUi 同语言：金边 + 放大 + 金字）；纪录行随模式切换。 */
    private fun refreshModeUi() {
        for (i in modeBtns.indices) {
            val selected = i == selectedMode
            modeBtns[i].background = UiKit.cardBg(this, selected)
            modeBtns[i].scaleX = if (selected) 1.05f else 1f
            modeBtns[i].scaleY = if (selected) 1.05f else 1f
            modeNameViews[i].setTextColor(if (selected) UiKit.gold else UiKit.textMain)
            // v4.60：有独立存档的模式名后加金点，切换模式即见各槽进度
            modeNameViews[i].text = Game.MODE_NAMES[i] + if (hasSaveRun(i)) " ●" else ""
        }
        refreshContinueUi()   // v4.60：继续按钮跟随选中模式槽
        // v4.9：每周挑战卡说明显示本周规则名（跨周打开开始页自动换新规则）
        if (modeDescViews.size > Game.MODE_WEEKLY) {
            val rule = Game.weeklyRuleOfSeed(thisWeekSeed())
            modeDescViews[Game.MODE_WEEKLY].text = "本周：${Game.WEEKLY_RULE_NAMES[rule]}"
        }
        if (::bestView.isInitialized) updateBestView()   // 纪录行跟着当前所选模式走
        refreshNgUi()   // v3.3：周目行可见性随模式走（仅主线显示）
    }

    /** v3.3：周目步进器刷新——仅主线模式且已解锁 NG+≥1 时可见；选择钳在 0..已解锁最高
     * （解锁进度变化后旧选择可能越界，在此收口并回写 prefs）。 */
    private fun refreshNgUi() {
        if (!::ngRow.isInitialized) return
        val maxNg = ngMaxUnlocked()
        val visible = selectedMode == Game.MODE_STORY && maxNg >= 1
        ngLabel.visibility = if (visible) View.VISIBLE else View.GONE
        ngRow.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        if (selectedNg > maxNg) {
            selectedNg = maxNg
            prefs.edit().putInt("ng", selectedNg).apply()
        }
        ngValueView.text = if (selectedNg == 0) {
            "普通周目\n标准强度"
        } else {
            "NG+$selectedNg（第 ${selectedNg + 1} 周目）\n" +
                "怪生命 +${(Game.NG_HP_PER_LV * selectedNg * 100).toInt()}% · 攻击 +${(Game.NG_ATK_PER_LV * selectedNg * 100).toInt()}% · 残响 +${(Game.NG_SHARDS_PER_LV * selectedNg * 100).toInt()}%"
        }
        ngValueView.setTextColor(if (selectedNg == 0) UiKit.textMain else UiKit.gold)
    }

    /** v4.60：继续按钮跟随当前选中模式的独立存档槽（切换模式即刷新）。 */
    private fun refreshContinueUi() {
        if (!::continueBtn.isInitialized || !::newBtn.isInitialized) return
        val hasSave = hasSaveRun(selectedMode)
        continueBtn.visibility = if (hasSave) View.VISIBLE else View.GONE
        applyMenuStyle(continueBtn, if (hasSave) MenuBtnStyle.PRIMARY else MenuBtnStyle.NORMAL)
        applyMenuStyle(newBtn, if (hasSave) MenuBtnStyle.NORMAL else MenuBtnStyle.PRIMARY)
        val info = saveInfoText(selectedMode)
        continueBtn.text = if (info != null) "继续游戏\n$info" else "继续游戏"
    }

    private fun showStartScreen() {
        gameView.closeBigMap(restorePause = false)   // v4.21：回主页收大地图，paused 归新局漏斗
        inGame = false
        checkProfileAchievements()   // v2.5：状态型成就回溯判定（老玩家已达标的在此补解锁，只播报一次）
        refreshCodexBadge()          // v4.46：图鉴可领奖励角标随开始画面刷新
        seedStatsIfNeeded()   // v3.4：战绩一次性播种（每日终身最佳扫按日期旧键对齐，标记防重复）
        refreshCharUi()
        refreshDiffUi()
        refreshModeUi()
        refreshNgUi()   // v3.3：周目行（refreshModeUi 内已连带刷一次，这里保开始画面首显口径一致）
        startLayer.visibility = View.VISIBLE
        hud.visibility = View.GONE
        pauseBtn.visibility = View.GONE
        refreshAttrBadge()   // v3.9：角标随暂停键一起隐藏
        questToast.visibility = View.GONE
        questToastShown = false
        // v4.76：回开始画面收起主题横幅并把 BGM 切回菜单/营地轨（营地弹窗同轨）
        if (::themeBanner.isInitialized) themeBanner.visibility = View.GONE
        mainHandler.removeCallbacks(themeFadeRunnable)
        lastThemeSeen = -1
        lastBgmTrack = AudioLogic.BGM_MENU
        Sfx.setMusicTheme(AudioLogic.BGM_MENU)
        gameView.visibility = View.GONE
        controlsView.visibility = View.GONE
        logToast.visibility = View.GONE
        mainHandler.removeCallbacks(logFadeRunnable)
        refreshContinueUi()
        updateBestView()
        updateBtn.text = "检查更新（当前 v${appVersionName()}）"
        if (::crashBtn.isInitialized) {
            crashBtn.visibility = if (CrashLog.hasUnread(this)) View.VISIBLE else View.GONE
        }
    }

    /** 崩溃报告弹窗：可滚动查看堆栈，可复制（发给开发者定位）或清除。 */
    private fun showCrashReport() {
        val text = CrashLog.readLatest(this)
        if (text == null) {
            crashBtn.visibility = View.GONE
            return
        }
        val tv = TextView(this).apply {
            this.text = text
            textSize = UiKit.textSmall
            setTextColor(UiKit.textMain)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("上次崩溃报告")
            .setView(scroll)
            .setPositiveButton("复制") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("crash", text))
                Toast.makeText(this, "已复制，发给开发者就能定位", Toast.LENGTH_SHORT).show()
                CrashLog.markRead(this)
                crashBtn.visibility = View.GONE
            }
            .setNegativeButton("清除") { _, _ ->
                CrashLog.clearAll(this)
                crashBtn.visibility = View.GONE
            }
            .setNeutralButton("关闭") { _, _ ->
                CrashLog.markRead(this)
                crashBtn.visibility = View.GONE
            }
            .show()
    }

    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    private fun confirmNewRun() {
        if (hasSaveRun(selectedMode)) {
            AlertDialog.Builder(this)
                .setTitle("开始游戏？")
                .setMessage("「${Game.MODE_NAMES[selectedMode]}」进行中的存档会被覆盖，其他模式存档不受影响，战绩纪录保留。")
                .setPositiveButton("开始新的") { _, _ -> startNewRun() }
                .setNegativeButton("取消", null)
                .show()
        } else {
            startNewRun()
        }
    }

    // ---------------- v1.8：全屏文案页（开场导入 / 结局页） ----------------

    private fun showStoryPages(pages: Array<String>, markSeen: Boolean = false, done: () -> Unit) {
        storyPages = pages
        storyPage = 0
        storyDone = done
        storyMarkSeen = markSeen
        storyText.text = pages.getOrElse(0) { "" }
        storyHint.text = StoryLogic.pageHint(0, pages.size)
        storyLayer.visibility = View.VISIBLE
        Sfx.play("click")
    }

    private fun advanceStory() {
        val next = StoryLogic.advance(storyPage, storyPages.size)
        if (next < 0) {
            finishStory()
        } else {
            storyPage = next
            storyText.text = storyPages[storyPage]
            storyHint.text = StoryLogic.pageHint(storyPage, storyPages.size)
            Sfx.play("click")
        }
    }

    private fun finishStory() {
        if (storyLayer.visibility != View.VISIBLE) return
        storyLayer.visibility = View.GONE
        // v4.86：序章看完或跳过都算已看，不再自动弹出（重看走图鉴入口）
        if (storyMarkSeen) {
            storyMarkSeen = false
            prefs.edit().putBoolean(StoryLogic.SEEN_KEY, true).apply()
        }
        val done = storyDone
        storyDone = null
        done?.invoke()
    }

    /** v4.49 连败补给：主线/无尽简单·普通连两局倒在 5 层内，下一局开局
     *  +1 药水 +10 金币（局外直发、不进生成/掉落流；每日/每周/种子/连战/
     *  远征/困难以上不发，保同种子公平）。发放即清连败计数，防连发。 */
    private fun maybeGrantEarlySupply() {
        val streak = prefs.getInt(RetentionLogic.STREAK_KEY, 0)
        if (!RetentionLogic.supplyEligible(streak, game.mode, game.difficulty,
                game.seededRun)) {
            game.supplyRun = false
            return
        }
        game.potions += RetentionLogic.SUPPLY_POTIONS
        game.gold += RetentionLogic.SUPPLY_GOLD
        game.supplyRun = true   // v4.64：标记入本局存档（parts[46]），不串其他模式
        prefs.edit().putInt(RetentionLogic.STREAK_KEY, 0).apply()
        Toast.makeText(this,
            "🎒 连败补给：+${RetentionLogic.SUPPLY_POTIONS} 药水 +${RetentionLogic.SUPPLY_GOLD} 金币——这一局走远点。",
            Toast.LENGTH_LONG).show()
    }

    private fun startNewRun() {
        // v4.86：序章五幕仅主线首看自动播（看过/跳过不再弹，其余模式不打断；
        // 重看走图鉴「重看序章」）；继续游戏不走这里
        val proceed: () -> Unit = {
            applyMetaSnapshot(forLoad = false)   // v2.1：开局定格局外成长快照 + 本局 run_id
            // v3.26：主线/无尽在开局漏斗处先过契约三选一（可跳过）——契约须在 newRun
            // 之前定下，第一层生成即刻吃契约口径；每日/连战由 promptContract 直接放行
            promptContract(selectedMode) { contract ->
            // v4.67：契约之后自选因子（0~3 个叠加）；不签契约也弹
            promptFactors(selectedMode, contract) { factors ->
                // v2.2：每日挑战传当地日期种子（全员同日同局）；其余模式传 null 由 Game 取随机种子
                // v3.3：周目仅主线传所选值（Game.newRun 对其余模式还会再强制 0，双保险）
                game.newRun(selectedChar, selectedDifficulty, selectedMode,
                    when (selectedMode) {
                        Game.MODE_DAILY -> todayDailySeed()
                        Game.MODE_WEEKLY -> thisWeekSeed()   // v4.9：每周传 ISO 周种子
                        else -> null
                    },
                    if (selectedMode == Game.MODE_STORY) selectedNg else 0,
                    contract = contract, factors = factors)
                maybeGrantEarlySupply()   // v4.49
                enterGame()
                toastSeedCode()   // v3.22：开局信息报本局种子码（可分享/复现本局）
            }
            }
        }
        if (StoryLogic.shouldAutoShow(prefs.getBoolean(StoryLogic.SEEN_KEY, false), selectedMode)) {
            showStoryPages(StoryLogic.pages(selectedChar), markSeen = true) { proceed() }
        } else {
            proceed()
        }
    }

    /**
     * v3.26：挑战契约三选一——开局漏斗（菜单开局与种子局共用）在 newRun 之前弹。
     * 抽 3 份走 Game.contractOffers 纯函数 + 本 Activity 的独立 Random（System 种子），
     * 不碰 Game 的生成流/战斗流，第一层指纹零影响。逐份列名称 +「负面 ⇄ 奖励」+
     * 风味文案，另设「不签约」一项；取消（返回键/点外部）同样按不签约开局——契约是
     * 临场自愿加码，不设取消惩罚。回调只执行一次（done 守卫，防 onPause 兜底
     * dismiss 与按钮点击竞态双开局）。每日/连战不弹、直接回调无契约。
     * 注意本框走 panelDialog 而非 eventDialog 通道：弹出时游戏尚未开始（inGame=false、
     * game.paused 未置位），与局内事件弹窗的生命周期互不干扰。
     */
    private fun promptContract(mode: Int, onPick: (Int) -> Unit) {
        if (mode != Game.MODE_STORY && mode != Game.MODE_ENDLESS && mode != Game.MODE_ABYSS) {
            onPick(Game.CONTRACT_NONE); return
        }
        if (!canShowDialog()) { onPick(Game.CONTRACT_NONE); return }
        val offers = Game.contractOffers(kotlin.random.Random(System.nanoTime()))
        var done = false
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun pick(id: Int) {
            if (done) return
            done = true
            dialogRef[0]?.dismiss()
            onPick(id)
        }
        val panel = dialogPanel()
        panel.addView(dialogTitle("📜 挑战契约"))
        panel.addView(TextView(this).apply {
            text = "临行前，回声递来三份契约。签下一份：整局背上一条负面，换一条奖励。也可以不签——量力而行。"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(0, 0, 0, dp(8))
        })
        for (id in offers) {
            panel.addView(shopButton(
                "📜 ${Game.CONTRACT_NAMES[id]}\n" +
                    "负面：${Game.CONTRACT_COST[id]} ⇄ 奖励：${Game.CONTRACT_GAIN[id]}\n" +
                    Game.CONTRACT_FLAVOR[id]
            ) { pick(id) })
        }
        panel.addView(shopButton("🚪 不签约\n按平常的规矩下地牢，不加码也不加奖。") {
            pick(Game.CONTRACT_NONE)
        })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { pick(Game.CONTRACT_NONE) }
        dialog.show()
    }

    /**
     * v4.67：因子自选面板——契约之后、newRun 之前弹（菜单/种子局共用）。
     * 全池 9 因子固定序自选 0~3 个（整行点选切换、热区 shopButton ≥48dp），
     * 实时显示奖励倍率与已签契约（叠乘可预期）；确认按当前选择开局，
     * 取消/返回 = 无因子开局（不设惩罚）。每日/每周/连战不弹直接回调 0。
     * 选择纯 UI 状态、不耗任何随机流；回调只执行一次（done 守卫同契约）。
     */
    private fun promptFactors(mode: Int, contract: Int, onPick: (Int) -> Unit) {
        if (mode != Game.MODE_STORY && mode != Game.MODE_ENDLESS && mode != Game.MODE_ABYSS) {
            onPick(0); return
        }
        if (!canShowDialog()) { onPick(0); return }
        var mask = 0
        var done = false
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun pick(m: Int) {
            if (done) return
            done = true
            dialogRef[0]?.dismiss()
            onPick(m)
        }
        val panel = dialogPanel()
        panel.addView(dialogTitle("🧬 选择因子"))
        val head = TextView(this).apply {
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(0, 0, 0, dp(8))
        }
        panel.addView(head)
        val rows = ArrayList<Button>()
        fun refresh() {
            val n = Integer.bitCount(mask)
            head.text = "自选至多 3 个因子叠加：每条整局负面换奖励点，" +
                "统一奖励倍率挂金币/经验/残响。" +
                (if (contract in Game.CONTRACT_NAMES.indices)
                    "\n已签契约：${Game.CONTRACT_NAMES[contract]}（与因子倍率叠乘）" else "") +
                "\n已选 $n/3 · 奖励 x" +
                String.format(java.util.Locale.US, "%.2f", Game.factorRewardMulOf(mask))
            for (id in Game.FACTOR_NAMES.indices) {
                val on = mask and (1 shl id) != 0
                rows[id].text = (if (on) "✅ " else "⬜ ") + Game.FACTOR_NAMES[id] +
                    "：${Game.FACTOR_COST[id]} ⇄ 奖励 +${Game.FACTOR_POINTS[id]}%"
                rows[id].alpha = if (on || n < Game.FACTOR_MAX_PICK) 1f else 0.45f
            }
        }
        for (id in Game.FACTOR_NAMES.indices) {
            val b = shopButton("") {
                mask = if (mask and (1 shl id) != 0) mask and (1 shl id).inv()
                    else if (Integer.bitCount(mask) < Game.FACTOR_MAX_PICK) mask or (1 shl id)
                    else mask
                refresh()
            }
            rows.add(b)
            panel.addView(b)
        }
        panel.addView(shopButton("🚪 确认开局\n按当前选择下地牢（0 个 = 不带因子）。") { pick(mask) })
        refresh()
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { pick(0) }
        dialog.show()
    }

    /** v3.22：开局/重开后短暂报出本局种子码（暂停菜单与结算页可再查看/复制）。 */
    private fun toastSeedCode() {
        Toast.makeText(this, "本局种子码：${Game.formatSeedCode(game.seedCode())}",
            Toast.LENGTH_LONG).show()
    }

    /**
     * v3.22：种子局入口——输入种子码，解码出全套开局参数（种子/模式/难度/角色/周目）
     * 后直接开局，图面与原局逐层一致（双流 PRNG 只认种子+参数，见 Game 种子码注释）。
     * 纪律口径：种子局成绩只进名人堂（条目标注来源），不写各模式纪录键、不推进通关
     * 成就与 NG 解锁（防拿易图种子刷档案），残响与生涯累计照常（recordRunEnd 内隔离）。
     * 开局走与 startNewRun 相同的漏斗（applyMetaSnapshot + newRun），跳过开场导入页
     * （输码点「开始」本身即确认，与结算再来一局同口径）；有进行中存档时先确认覆盖。
     */
    private fun promptSeedCode() {
        if (!canShowDialog()) return
        val input = EditText(this).apply {
            hint = "粘贴或输入种子码（20 个字符）"
            maxLines = 2
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = "种子码决定一局的种子、模式、难度、角色与周目，同一串码开出的图面逐层一致。种子局成绩只进名人堂（标注来源），不刷各模式纪录。契约不在种子码里：主线/无尽/远征种子局开局照样自选契约，同码重开、契约可换。种子局有独立存档槽，不覆盖各模式进度；各模式存档也互不覆盖（模式名后金点=该模式有存档）。"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, 0, 0, dp(8))
            })
            addView(input)
        }
        val seedInfo = saveInfoText(SaveLogic.SLOT_SEED)
        val builder = AlertDialog.Builder(this)
            .setTitle("🌱 种子局")
            .setView(body)
        if (seedInfo != null && hasSaveRun(SaveLogic.SLOT_SEED)) {
            // v4.64：种子局继续入口（此前有档无入口）；同码重开与输入新码分开
            builder.setNeutralButton("继续种子局") { _, _ ->
                if (loadRun(SaveLogic.SLOT_SEED)) enterGame()
                else Toast.makeText(this, "种子局存档损坏，无法继续",
                    Toast.LENGTH_LONG).show()
            }
            body.addView(TextView(this).apply {
                text = "进行中的种子局：$seedInfo\n点「继续种子局」接着打；" +
                    "输入种子码点「开始」= 用新码开新局（覆盖种子槽）；" +
                    "同码重开请进局后用暂停菜单「重新开始」（保留模式与种子）。"
                textSize = UiKit.textSmall
                setTextColor(UiKit.gold)
                setPadding(0, dp(8), 0, 0)
            })
        }
        builder
            .setPositiveButton("开始") { _, _ ->
                val p = Game.decodeSeedCode(input.text.toString())
                when {
                    p == null -> Toast.makeText(this, "种子码无效，请核对后重试",
                        Toast.LENGTH_LONG).show()
                    hasSaveRun(SaveLogic.SLOT_SEED) -> AlertDialog.Builder(this)
                        .setTitle("开始种子局？")
                        .setMessage("上一局种子局存档会被覆盖，各模式存档不受影响，战绩纪录保留。")
                        .setPositiveButton("开始") { _, _ -> startSeededRun(p) }
                        .setNegativeButton("取消", null)
                        .show()
                    else -> startSeededRun(p)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }


    /** v4.48：本局挑战结果（每日局专用；用时沿用结算墙钟口径含暂停）。 */
    private fun currentChallengeResult(): ChallengeLogic.Result = ChallengeLogic.Result(
        game.seedCode(), game.state == Game.STATE_VICTORY, game.floor, game.kills,
        if (game.elapsedKnown) game.runElapsedMs() / 1000 else -1)   // v4.64 旧档时长未知不判胜

    /** v4.48：分享挑战码——系统分享面板优先，不可用时复制到剪贴板兜底。 */
    private fun shareChallenge(r: ChallengeLogic.Result) {
        val text = ChallengeLogic.shareText(r)
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(send, "分享每日挑战"))
        } catch (ex: Exception) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("challenge", text))
            Toast.makeText(this, "分享面板不可用，挑战码已复制", Toast.LENGTH_LONG).show()
        }
    }

    /** v4.48：导入挑战码——粘贴好友战报，校验通过后存为该日对照目标；
     *  若本机已有该日历史最佳，立即并排对照；打完当日每日局结算页也会自动对照。 */
    private fun promptChallengeCode() {
        if (!canShowDialog()) return
        val input = EditText(this).apply {
            hint = "粘贴好友的战报或挑战码（D1.…）"
            maxLines = 4
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = "导入后，该成绩成为这一天的对照目标：你打完同日每日挑战，结算页会并排比层数/击杀/用时。挑战码只防抄错、不防伪造——好友之间，图个乐。"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, 0, 0, dp(8))
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("🏁 导入挑战码")
            .setView(body)
            .setPositiveButton("导入") { _, _ ->
                val r = ChallengeLogic.decode(input.text.toString())
                if (r == null) {
                    Toast.makeText(this, if (ChallengeLogic.decodeErrorKind(input.text.toString()) == 1)
                        "没找到挑战码，请粘贴好友战报全文" else "挑战码校验未通过（格式/CRC/范围），请核对后重试",
                        Toast.LENGTH_LONG).show()
                } else {
                    prefs.edit().putString(ChallengeLogic.targetKey(r.dateKey),
                        ChallengeLogic.encode(r)).apply()
                    val mine = ChallengeLogic.bestOf(ChallengeLogic.parseHistory(
                        prefs.getString(ChallengeLogic.historyKey(r.dateKey), null)))
                    val dateNote = if (r.dateKey != todayKey())
                        "⚠ 这是 ${r.dateKey.substring(0, 4)}-${r.dateKey.substring(4, 6)}-${r.dateKey.substring(6, 8)} 的旧每日码，已存为该日对照目标（不影响今日）。\n" else ""
                    val msg = dateNote + if (mine != null)
                        ChallengeLogic.compareLines(mine, r, "好友").joinToString("\n")
                    else "目标已定：${ChallengeLogic.resultLine(r)}\n打完这一天的每日挑战，结算页自动对照。"
                    AlertDialog.Builder(this).setTitle("🏁 对照目标")
                        .setMessage(msg).setPositiveButton("好", null).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startSeededRun(p: Game.SeedParams) {
        applyMetaSnapshot(forLoad = false)
        // v3.26：种子局同样在开局前自选契约（主线/无尽）——种子码只定图面，契约是
        // 玩家临场决定、不入种子码：同码重开同图、契约可换（入口文案已写明此口径）
        promptContract(p.mode) { contract ->
            // v4.67：种子局因子临场自选、不入种子码（同契约口径）
            promptFactors(p.mode, contract) { factors ->
                game.newRun(p.char, p.diff, p.mode, p.seed, p.ng, seeded = true,
                    contract = contract, factors = factors)
                enterGame()
                toastSeedCode()
            }
        }
    }

    private fun enterGame() {
        inGame = true
        endHandled = false
        endingShown = false
        lastThemeSeen = -1   // v3.28：进游戏（新局/续局）后首层主题重新播报一次
        lastHudSignature = Long.MIN_VALUE
        lastDialogKey = ""
        lastAutoSaveMs = System.currentTimeMillis()
        startLayer.visibility = View.GONE
        lastLogText = ""
        lastQuestText = null
        questToastShown = false
        lastHudActiveMs = System.currentTimeMillis()
        hud.visibility = View.VISIBLE
        pauseBtn.visibility = View.VISIBLE
        refreshAttrBadge()   // v3.9：角标随暂停键一起显示判定
        gameView.visibility = View.VISIBLE
        controlsView.visibility = View.VISIBLE
        controlsView.applyControlSettings()  // v1.10.0：进游戏前按当前设置重排按键（大小/位置）
        gameView.startLoop()
    }

    /** 从存档串里便宜地解析出「第X层 · Lv.Y · 金币 Z」，供继续按钮标注；解析不了返回 null。 */
    private fun saveInfoText(slot: Int = selectedMode): String? {
        // v4.60：标注当前选中模式槽（与 loadRun 同口径选档）
        val s = SaveLogic.chooseLoad(saveSlots(slot)) { probeParses(it) }.value ?: return null
        if (!s.startsWith("v4;") && !s.startsWith("v5;") && !s.startsWith("v6;") && !s.startsWith("v7;") && !s.startsWith("v8;") && !s.startsWith("v9;") && !s.startsWith("v10;") && !s.startsWith("v11;") && !s.startsWith("v12;") && !s.startsWith("v13;") && !s.startsWith("v14;")) return null
        return try {
            val parts = s.split(";")
            val f = parts[3].split(",") // fx,fy,hp,maxHp,level,xp,gold,...
            // v2.9：连战档（模式段 = 3）的层数恒 1 无意义，改标轮次（连战段 parts[24] 首字段）
            val where = if (slot == SaveLogic.SLOT_SEED) "种子局" else Game.MODE_NAMES[slot]
            if (parts.size > 24 && parts[18] == Game.MODE_RUSH.toString()) {
                "$where · 连战第 ${parts[24].split(",")[0]} 轮 · Lv.${f[4]} · 金币 ${f[6]}"
            } else if (parts.size > 55 && parts[18] == Game.MODE_ARENA.toString()) {
                "$where · 竞技场第 ${parts[55].split(",")[0]} 波 · Lv.${f[4]} · 金币 ${f[6]}"
            } else if (parts.size > 18 && parts[18] == Game.MODE_WORLD.toString()) {
                "$where · 区域等级 ${parts[1]} · Lv.${f[4]} · 金币 ${f[6]}"
            } else {
                "$where · 第 ${parts[1]} 层 · Lv.${f[4]} · 金币 ${f[6]}"
            }
        } catch (e: Exception) {
            null
        }
    }

    // ---------------- v1.7.5 游戏内弹窗工厂（替代系统 AlertDialog 外观，回调流程不变） ----------------

    /** 透明窗背景 + 自定义面板内容的 Dialog：窗口宽 92% 屏宽，背景全透明只剩面板本体。 */
    /** v4.20：界面动效是否播——设置开关 × 有效性能档（省电档自动减动效）。 */
    private fun uiAnimOn(): Boolean =
        Perf.uiAnimEnabled(ControlSettings.uiAnim, game.perfTier)

    private fun panelDialog(content: View, cancelable: Boolean = true): Dialog {
        // v4.20：统一面板过渡——打开淡入上滑、关闭淡出下滑（150ms，UiKit 收口）；
        // 动效关/省电档时静态直显直关。关闭动画只延迟 dismiss 本身，
        // OnDismiss/OnCancel 语义与时序口径不变（回调在动画后照常触发）。
        val d = object : Dialog(this@MainActivity) {
            var closing = false
            override fun dismiss() {
                val capped = window?.decorView?.findViewWithTag<View>("panelCapped")
                if (closing || !isShowing || !uiAnimOn() || capped == null ||
                    isFinishing || isDestroyed) {
                    super.dismiss(); return
                }
                closing = true
                var done = false
                fun finish() { if (!done) { done = true; super.dismiss() } }
                UiKit.animatePanelOut(this@MainActivity, capped, true) { finish() }
                // 兜底：动画被打断/视图脱离时也不许把弹窗挂死
                mainHandler.postDelayed({ finish() }, UiKit.animPanelMs + 80)
            }
        }
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        // v4.17：统一套限高滚动层（封顶屏高 92%）——设置/铁匠等长面板在小屏
        // （720×1280@320dpi）底部不再被裁出屏外不可达；短面板观感不变。
        val capped = MaxHeightScrollView(this,
            (resources.displayMetrics.heightPixels * 0.92f).toInt(), fadeColor = null).apply {
            tag = "panelCapped"
            addView(content, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        if (uiAnimOn()) {
            capped.alpha = 0f
            capped.post { UiKit.animatePanelIn(this, capped, uiAnimOn()) }
        }
        d.setContentView(capped)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        d.setCancelable(cancelable)
        d.setCanceledOnTouchOutside(cancelable)
        return d
    }

    private fun dialogPanel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(22)) // v4.36 底距 14→22dp（暂停面板贴底共识）
        background = UiKit.panelBg(this@MainActivity)
    }

    private fun dialogTitle(label: String): TextView = TextView(this).apply {
        text = label
        textSize = UiKit.textTitle
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(UiKit.gold)
        gravity = Gravity.CENTER
        setPadding(0, 0, 0, dp(10))
    }

    private fun dialogJellyButton(
        label: String, primary: Boolean = false, onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = UiKit.textBody
        if (primary) typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (primary) UiKit.gold else UiKit.textMain)
        background = if (primary) {
            UiKit.jellyBtn(this@MainActivity, UiKit.panelFill, UiKit.goldDeep, UiKit.gold, baseDp = 3f)
        } else {
            UiKit.jellyBtn(this@MainActivity, UiKit.panelFillAlt, UiKit.strokeDark, UiKit.textSub, baseDp = 3f)
        }
        minHeight = dp(50)
        setPadding(dp(14), dp(6), dp(14), dp(6))  // v4.47 修复轮：大字号长文案贴边冗余
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
        UiKit.pressFeedback(this)   // v4.20
        setOnClickListener { Sfx.play("click"); onClick() }
    }

    /** 弹窗可安全 show 的生命周期守卫（v1.7.8 P1）：finishing/destroyed 时 show 必抛 BadToken。 */
    private fun canShowDialog(): Boolean = !isFinishing && !isDestroyed

    /** 暂停菜单：游戏中点「❚❚ 暂停」或按返回键打开。游戏本体靠 game.paused 冻结。 */
    private fun openPauseMenu() {
        if (!canShowDialog()) return   // v1.7.8 P1：生命周期边缘不许 show
        if (!inGame || game.state != Game.STATE_PLAYING) return
        if (pauseMenuShowing || eventDialog?.isShowing == true) return
        if (game.pendingEvent != Game.EV_NONE) return
        gameView.closeBigMap(restorePause = false)   // v4.21：大地图开着时点暂停键，先收地图
        game.paused = true
        pauseMenuShowing = true
        // v1.7.5：系统列表弹窗 → 游戏内面板 + 果冻按钮列表（六个动作与回调与旧版一一对应）
        val panel = dialogPanel()
        panel.addView(dialogTitle("游戏暂停"))
        // v1.8.2：暂停菜单信息区标注当前难度（继续游戏的局以存档难度为准）
        // v2.0：无尽局在难度前加「无尽 · 」前缀（主线局文案不变）
        panel.addView(TextView(this).apply {
            text = (if (game.isExpedition()) "深渊远征 · " else if (game.isEndless()) "无尽 · " else "") +
                (if (game.ngLevel > 0) "第 ${game.ngLevel + 1} 周目 · NG+${game.ngLevel} · " else "") +   // v3.3
                "难度：${Game.DIFF_NAMES[game.difficulty]} · ${when {
                    game.isRush() -> "连战第 ${game.rushRound} 轮（已杀 Boss ${game.rushBosses}）"
                    game.isArena() -> "竞技场第 ${game.arenaWave} 波（场上 ${game.monsters.size} 只）"
                    game.isWorld() && game.worldInCave -> "地窟第 ${game.floor} 层（已通关 ${game.worldCavesCleared} 次）"
                    game.isWorld() -> "${WorldLogic.REGION_NAMES[game.worldRegion]} · 区域等级 ${game.floor}（地标 ${Integer.bitCount(game.worldLandmarkMask)}/3 · 采集 ${Integer.bitCount(game.worldGatherMask)}/6 · 事件 ${Integer.bitCount(game.worldEventMask)}/3）"
                    else -> "第 ${game.floor} 层${if (game.trialActive) "（试炼）" else ""}${if (game.floorMutation != Game.MUT_NONE) "（变异·${Game.MUT_NAMES[game.floorMutation]}）" else ""}${if (game.floorCurse) "（诅咒）" else ""}"
                }} · Lv.${game.level}"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        })
        // v3.22：种子码行（长按可选中复制去分享；种子局另标注来源口径）
        panel.addView(TextView(this).apply {
            text = "种子码：${Game.formatSeedCode(game.seedCode())}" +
                (if (game.seededRun) "（种子局）" else "")
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
            setTextIsSelectable(true)
        })
        // v3.26：本局契约行（名称 + 负面 ⇄ 奖励；无契约不显示，HUD 不加常驻元素）
        if (game.contractId in Game.CONTRACT_NAMES.indices) {
            panel.addView(TextView(this).apply {
                text = game.contractSummary()
                textSize = UiKit.textSmall
                setTextColor(UiKit.gold)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(8))
            })
        }
        // v4.67：本局因子行（名称 + 奖励倍率；无因子不显示）
        if (game.factorMask != 0) {
            panel.addView(TextView(this).apply {
                text = game.factorSummary()
                textSize = UiKit.textSmall
                setTextColor(UiKit.gold)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(8))
            })
        }
        // v4.9：每周规则行（仅每周局显示，局内可查本周规则）
        if (game.isWeekly()) {
            panel.addView(TextView(this).apply {
                text = game.weeklySummary()
                textSize = UiKit.textSmall
                setTextColor(UiKit.gold)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(8))
            })
        }
        // v4.0：远征状态行（未存残响/倍率/下个抉择点；仅远征局显示）
        if (game.isExpedition()) {
            val nextChoice = (game.floor / Game.EXP_CHOICE_EVERY + 1) * Game.EXP_CHOICE_EVERY
            panel.addView(TextView(this).apply {
                text = "🌑 未存远征残响 ${game.expShards} · 倍率 ×${game.expeditionMultLabel()} · 下个抉择点第 $nextChoice 层（战死只带回三成）"
                textSize = UiKit.textSmall
                setTextColor(UiKit.gold)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(8))
            })
        }
        // v4.7：伤害构成区（来源占比条，与结算页同文案收口 Game.dmgCompositionText）
        // v4.37 评审团：无伤害数据时整行隐藏，不占位下压主按钮
        if (game.dmgBySrc.sum() > 0) panel.addView(TextView(this).apply {
            text = game.dmgCompositionText()
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(dp(4), 0, dp(4), dp(8))
        })
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun item(label: String, primary: Boolean = false, action: () -> Unit) {
            panel.addView(dialogJellyButton(label, primary) {
                dialogRef[0]?.dismiss()
                action()
            })
        }
        item("继续游戏", primary = true) { game.paused = false }
        // v4.37 评审团：暂停面板分组留隙——高频「继续」与设置组/查看组视觉分层
        panel.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(10)) })
        item(if (Sfx.sfxEnabled) "音效：开" else "音效：关") {
            Sfx.setSfxEnabled(this, !Sfx.sfxEnabled)
            pauseMenuShowing = false
            mainHandler.post { openPauseMenu() }
        }
        item(if (Sfx.musicEnabled) "音乐：开" else "音乐：关") {
            Sfx.setMusicEnabled(this, !Sfx.musicEnabled)
            pauseMenuShowing = false
            mainHandler.post { openPauseMenu() }
        }
        item("设置") {
            // v1.10.0：设置面板（音效/音乐/按键透明度·大小·位置）；关闭后回暂停菜单
            pauseMenuShowing = false
            openSettings(fromPause = true)
        }
        panel.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(10)) })
        item("查看天赋") {
            // 查看天赋：面板列出本局已领悟的天赋，关闭后回暂停菜单
            pauseMenuShowing = false
            val p2 = dialogPanel()
            p2.addView(dialogTitle("已领悟天赋（${game.talents.size}）"))
            p2.addView(TextView(this).apply {
                text = game.talentSummary()
                textSize = UiKit.textBody
                setTextColor(UiKit.textMain)
                setPadding(0, 0, 0, dp(4))
            })
            val d2 = panelDialog(p2)
            p2.addView(dialogJellyButton("返回", primary = true) { d2.dismiss() })
            d2.setOnDismissListener { openPauseMenu() }
            if (canShowDialog()) d2.show() else pauseMenuShowing = false
        }
        item("改装") {
            // v1.15：改装件装配面板（当前武器插槽 + 背包），关闭后回暂停菜单
            pauseMenuShowing = false
            openModsPanel()
        }
        item("装备") {
            // v2.7：防具装备页（四槽 + 总防御/减伤估算），关闭后回暂停菜单
            pauseMenuShowing = false
            openArmorPanel()
        }
        item(if (game.treeAvailableCount() > 0) "技能树（可解锁 ${game.treeAvailableCount()}）" else "技能树") {
            // v4.83：角色技能树面板（3 层二选一，等级+金币解锁，本局不可逆），关闭后回暂停菜单
            pauseMenuShowing = false
            openSkillTreePanel()
        }
        item(if (game.attrPoints > 0) "属性（可分配 ${game.attrPoints}）" else "属性") {
            // v3.9：四维属性分配面板（升级 +3 点/级，随时分配），关闭后回暂停菜单
            pauseMenuShowing = false
            openAttrsPanel()
        }
        item("背包（${game.backpack.size}/${Game.BACKPACK_CAP}）") {
            // v3.9：背包面板（武器/防具存取与换装），关闭后回暂停菜单
            pauseMenuShowing = false
            openBackpackPanel()
        }
        item("保存进度") {
            // 保存进度：立即落盘并明确确认，然后回到暂停菜单（仍保持暂停）
            val savedOk = saveRun(sync = true)   // v4.66：失败如实提示，不再无条件报已保存
            if (savedOk) lastAutoSaveMs = System.currentTimeMillis()
            Toast.makeText(this,
                if (savedOk) "已保存：第 ${game.floor} 层 · Lv.${game.level} · 金币 ${game.gold}"
                else "保存失败：旧存档仍保留，请稍后再试",
                Toast.LENGTH_LONG).show()
            pauseMenuShowing = false
            mainHandler.post { openPauseMenu() }
        }
        item("读取存档") {
            if (!hasSaveRun(SaveLogic.slotId(game.mode, game.seededRun))) {
                Toast.makeText(this, "暂无存档可读取", Toast.LENGTH_SHORT).show()
                pauseMenuShowing = false
                mainHandler.post { openPauseMenu() }
            } else if (loadRun(SaveLogic.slotId(game.mode, game.seededRun))) {
                // deserialize 已把 paused 置 false，直接续玩
                Toast.makeText(this,
                    "已读取存档：第 ${game.floor} 层 · Lv.${game.level} · 金币 ${game.gold}",
                    Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "存档损坏，无法读取", Toast.LENGTH_SHORT).show()
                pauseMenuShowing = false
                mainHandler.post { openPauseMenu() }
            }
        }
        item("回主菜单") {
            // 回主菜单：先存档再退，避免进度无声丢失
            saveRun(sync = true)
            game.paused = true
            showStartScreen()
        }
        item("重新开始") {
            AlertDialog.Builder(this)
                .setTitle("重新开始？")
                .setMessage("当前进度会被新的一局覆盖（保留本局模式" +
                    (if (game.seededRun) "与种子码，同码重开" else "") + "）。")
                .setPositiveButton("重新开始") { _, _ -> restartRun() }   // v4.64 不串模式
                .setNegativeButton("取消") { _, _ ->
                    pauseMenuShowing = false
                    openPauseMenu()
                }
                .setOnCancelListener {
                    pauseMenuShowing = false
                    openPauseMenu()
                }
                .show()
        }
        // v4.4：暂停面板套 ScrollView——720×1280@320dpi 下底部按钮（背包/保存/读取）
        // 曾被裁出屏外不可达（v4.3 云机冒烟实测）；高度封顶屏高 88%，大屏内容不满时
        // 与旧版观感一致（WRAP_CONTENT 不拉伸）。
        val pauseScroll = BottomFadeScrollView(this).apply {
            addView(panel)
            isVerticalScrollBarEnabled = false
        }
        val dialog = panelDialog(pauseScroll)
        dialog.setOnShowListener {
            // 内容矮于上限时保持 WRAP_CONTENT 原样；超高才封顶滚动（大屏观感不变）
            val cap = (resources.displayMetrics.heightPixels * 0.88f).toInt()
            panel.measure(
                View.MeasureSpec.makeMeasureSpec(pauseScroll.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            if (panel.measuredHeight > cap) {
                pauseScroll.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, cap)
                pauseScroll.requestLayout()
            }
        }
        dialogRef[0] = dialog
        dialog.setOnCancelListener {
            // 按返回键/点弹窗外 = 继续游戏（与旧版语义一致）
            if (game.state == Game.STATE_PLAYING && game.pendingEvent == Game.EV_NONE) {
                game.paused = false
            }
        }
        dialog.setOnDismissListener { if (dialogRef[0] === dialog) pauseMenuShowing = false }
        dialog.show()
    }

    /**
     * v2.7：装备页——四槽防具列表 + 顶部汇总（总防御构成 + 减伤估算，口径见
     * Game.armorReductionEstimate：本层普通怪平均攻击下的期望减伤率）。只读展示，
     * 换装走地面/宝箱/商店三路；关闭后回暂停菜单（同查看天赋的面板模式）。
     */
    private fun openArmorPanel() {
        if (!canShowDialog()) { pauseMenuShowing = false; return }
        val panel = dialogPanel()
        panel.addView(dialogTitle("🛡 装备"))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(UiKit.listScroll(this, content))
        val estPct = (game.armorReductionEstimate() * 100).roundToInt()
        content.addView(TextView(this).apply {
            text = "总防御 ${game.def}（保底 ${game.armorDef} + 防具 ${game.def - game.armorDef}）\n" +
                "对本层普通怪约减伤 $estPct%（按平均攻击估算）"
            textSize = UiKit.textBody
            setTextColor(UiKit.textMain)
            setPadding(0, 0, 0, dp(6))
        })
        if (game.armorDef > 0) {
            content.addView(TextView(this).apply {
                text = "保底防御来自旧护甲「${game.armorName}」（老存档迁移，永久计入总防御）"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, 0, 0, dp(6))
            })
        }
        for (slot in Game.SLOT_NAMES.indices) {
            val p = game.armorPieces[slot]
            // v4.19：每槽一张统一卡（品质色边；空槽禁用态底）
            val card = UiKit.listCard(this,
                accent = if (p == null) null else Game.RARITY_COLORS[p.rarity],
                disabled = p == null, horizontal = true)
            // v4.60：槽位图形图标（空槽灰轮廓）替代文字字形
            card.addView(armorIconView(slot, p?.rarity ?: 0, p?.setId ?: -1, 48, p?.forgeLv ?: 0))
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { leftMargin = dp(10) }
            }
            texts.addView(TextView(this).apply {
                text = if (p == null) "${Game.SLOT_NAMES[slot]}：（空）"
                    else p.displayName()
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (p == null) UiKit.textWeak else Game.RARITY_COLORS[p.rarity])
            })
            if (p != null) {
                texts.addView(TextView(this).apply {
                    text = p.describe()
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            card.addView(texts)
            content.addView(card)
        }
        // 词条汇总（有才显示）：六系当前总加成一目了然
        val affixLines = Game.ARMOR_AFF_NAMES.indices.mapNotNull { id ->
            val v = game.armorAffixSum(id)
            if (v > 0) Game.armorAffixText(id, v) else null
        }
        if (affixLines.isNotEmpty()) {
            val card = UiKit.listCard(this, accent = UiKit.gold)
            card.addView(TextView(this).apply {
                text = "词条汇总：" + affixLines.joinToString(" · ")
                textSize = UiKit.textSmall
                setTextColor(UiKit.gold)
            })
            content.addView(card)
        }
        // v2.8：套装进度（有套装件才显示）：每套一行件数 + 激活档位 + 两档效果；
        // 差 1 件集齐 4 件（3 件）或差 1 件激活 2 件档（1 件）时金色高亮提示
        if (Game.SET_NAMES.indices.any { game.setCount(it) > 0 }) {
            content.addView(UiKit.sectionHeader(this, "套装进度"))
            val setDesc = arrayOf(
                "2 件 生命上限 +10 · 4 件 受击减伤 +8%、脱战回血",
                "2 件 移速 +5% · 4 件 翻滚冷却 −25%、移速再 +4%",
                "2 件 伤害 +6% · 4 件 暴击 +6、暴伤倍率 +0.25",
                "2 件 经验 +10% · 4 件 金币 +15%、药水效果 +25%")
            for (s in Game.SET_NAMES.indices) {
                val n = game.setCount(s)
                if (n == 0) continue
                val state = when (game.setTier(s)) { 2 -> "4 件档已激活"; 1 -> "2 件档已激活"; else -> "未激活" }
                val hint = when (n) { 3 -> " · 差 1 件集齐 4 件！"; 1 -> " · 再 1 件激活 2 件档"; else -> "" }
                val card = UiKit.listCard(this,
                    accent = if (n == 3 || n == 1) UiKit.gold else null,
                    selected = game.setTier(s) > 0)
                card.addView(TextView(this).apply {
                    text = "${Game.SET_NAMES[s]}：$n 件（$state）$hint\n${setDesc[s]}" +
                        (if (game.petBondActive(s)) "\n🐾 " + Game.PET_BOND_DESC[s] + (if (game.setTier(s) >= 2) "（4 件不叠加羁绊）" else "") else "")   // v4.50
                    textSize = UiKit.textSmall
                    setTextColor(if (n == 3 || n == 1) UiKit.gold else UiKit.textSub)
                })
                content.addView(card)
            }
            // v4.16：套装共鸣当前行（双套各 2 件才有；换装重开面板即重算）
            val resLine = game.resonanceLine()
            if (resLine.isNotEmpty()) {
                val card = UiKit.listCard(this, selected = true)   // 共鸣激活=选中态金边
                card.addView(TextView(this).apply {
                    text = resLine
                    textSize = UiKit.textSmall
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(UiKit.gold)
                })
                content.addView(card)
            }
        }
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("返回", primary = true) { dialogRef[0]?.dismiss() })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnDismissListener { openPauseMenu() }
        dialog.show()
    }

    /**
     * v3.9：属性面板——四维逐行（已分配点数 + 当前总收益 + ＋按钮），顶部显示未分配
     * 点数。点 ＋ 经 Game.allocateAttr 即时生效；落盘走现行存档时机（refreshHud 的
     * 5 秒兜底自动存档 + 层切换/暂停存档，与其他面板同口径，不另起存档路径）。
     * 操作后原地 refresh（同改装面板模式），关闭后回暂停菜单。
     */
    private fun openAttrsPanel() {
        if (!canShowDialog()) { pauseMenuShowing = false; return }
        val panel = dialogPanel()
        panel.addView(dialogTitle("⭐ 属性"))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(UiKit.listScroll(this, content))
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun totalText(id: Int): String {
            val n = game.attrs[id]
            return when (id) {
                Game.ATTR_STR -> "当前：武器伤害 +${(Game.ATTR_STR_PER * n * 100).roundToInt()}%"
                Game.ATTR_VIT -> "当前：生命上限 +${Game.ATTR_VIT_HP * n}"
                Game.ATTR_AGI -> "当前：暴击 +${(Game.ATTR_AGI_CRIT_PER * n * 10).roundToInt() / 10.0} · 移速 +${(Game.ATTR_AGI_SPEED_PER * n * 1000).roundToInt() / 10.0}%"
                else -> "当前：攻速 +${(Game.ATTR_DEX_RATE_PER * n * 1000).roundToInt() / 10.0}% · 翻滚冷却 −${(Game.ATTR_DEX_ROLL_PER * n * 100).roundToInt()}%"
            }
        }
        fun refresh() {
            content.removeAllViews()
            content.addView(TextView(this).apply {
                text = "未分配点数：${game.attrPoints}（升级 +${Game.ATTR_POINTS_PER_LEVEL}/级 · 洗点找铁匠崔三娘）"
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (game.attrPoints > 0) UiKit.gold else UiKit.textSub)
                setPadding(0, 0, 0, dp(6))
            })
            for (id in Game.ATTR_NAMES.indices) {
                val card = UiKit.listCard(this,
                    accent = if (game.attrPoints > 0) UiKit.gold else null)
                card.addView(TextView(this).apply {
                    text = "${Game.ATTR_NAMES[id]} · ${game.attrs[id]} 点\n${totalText(id)}"
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textMain)
                })
                if (game.attrPoints > 0) {
                    card.addView(dialogJellyButton("${Game.ATTR_NAMES[id]} +1（${Game.ATTR_PER_TEXT[id]}）") {
                        game.allocateAttr(id)
                        refresh()
                    })
                }
                content.addView(card)
            }
            if (game.attrPoints <= 0) {
                content.addView(TextView(this).apply {
                    text = "点数已分配完——继续升级攒点，或找铁匠洗点重分。"
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(8), 0, 0)
                })
            }
        }
        refresh()
        panel.addView(dialogJellyButton("返回", primary = true) { dialogRef[0]?.dismiss() })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnDismissListener { openPauseMenu() }
        dialog.show()
    }


    /**
     * v4.83：角色技能树面板——本角色 3 层、每层二选一。已选/可选/锁定三态：
     * 已选金边卡标注「已选」且同层另一支置灰「本层已定」；等级达标可点解锁
     * （金币不足按钮文案明示差额、点击只提示不扣费）；等级未达锁定卡明示门槛。
     * 解锁经 Game.unlockTreeNode 即时生效，本局不可逆（顶部明示）；操作后原地
     * refresh，关闭后回暂停菜单（同属性面板模式）。按钮走 dialogJellyButton
     * （minHeight 50dp ≥48dp 热区）。
     */
    private fun openSkillTreePanel() {
        if (!canShowDialog()) { pauseMenuShowing = false; return }
        val panel = dialogPanel()
        panel.addView(dialogTitle("🌳 技能树 · ${Game.CHAR_NAMES[game.character]}"))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(UiKit.listScroll(this, content))
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun refresh() {
            content.removeAllViews()
            content.addView(TextView(this).apply {
                text = "Lv.${game.level} · 金币 ${game.gold} · 每层二选一，解锁后本局不可更改"
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.gold)
                setPadding(0, 0, 0, dp(6))
            })
            for (tier in 0 until Game.TREE_TIERS) {
                val pick = game.treePicks[tier]
                val lvNeed = Game.TREE_LEVELS[tier]
                val cost = Game.TREE_COSTS[tier]
                content.addView(UiKit.sectionHeader(this,
                    "第 ${tier + 1} 层 · Lv.$lvNeed 解锁 · $cost 金币" +
                        when {
                            pick != 0 -> " · 已选「${Game.TREE_NAMES[game.character][tier][pick - 1]}」"
                            game.level < lvNeed -> " · 🔒 还差 ${lvNeed - game.level} 级"
                            game.gold < cost -> " · 金币还差 ${cost - game.gold}"
                            else -> " · 可解锁"
                        }))
                for (branch in 1..2) {
                    val name = Game.TREE_NAMES[game.character][tier][branch - 1]
                    val desc = Game.treeDesc(game.character, tier, branch - 1)
                    when {
                        pick == branch -> content.addView(UiKit.listCard(this,
                            accent = UiKit.gold, selected = true).apply {
                            addView(TextView(this@MainActivity).apply {
                                text = "✓ $name（已选）\n$desc"
                                textSize = UiKit.textBody
                                typeface = Typeface.DEFAULT_BOLD
                                setTextColor(UiKit.gold)
                            })
                        })
                        pick != 0 -> content.addView(UiKit.listCard(this, disabled = true).apply {
                            addView(TextView(this@MainActivity).apply {
                                text = "$name（本层已定，未选）\n$desc"
                                textSize = UiKit.textBody
                                setTextColor(UiKit.textWeak)
                            })
                        })
                        game.level < lvNeed -> content.addView(UiKit.listCard(this, disabled = true).apply {
                            addView(TextView(this@MainActivity).apply {
                                text = "🔒 $name（Lv.$lvNeed 解锁）\n$desc"
                                textSize = UiKit.textBody
                                setTextColor(UiKit.textWeak)
                            })
                        })
                        else -> content.addView(dialogJellyButton(
                            "解锁「$name」· $cost 金币\n$desc") {
                            when (game.unlockTreeNode(tier, branch)) {
                                0 -> refresh()
                                3 -> Toast.makeText(this@MainActivity,
                                    "金币不足：需要 $cost，现有 ${game.gold}",
                                    Toast.LENGTH_SHORT).show()
                                else -> refresh()
                            }
                        })
                    }
                }
            }
        }
        refresh()
        panel.addView(dialogJellyButton("返回", primary = true) { dialogRef[0]?.dismiss() })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnDismissListener { openPauseMenu() }
        dialog.show()
    }

    /** v3.9：背包格子图标——自定义 View 直接调 DropIcons（与地面掉落同一套矢量图标：
     *  品质框 + 武器类型/防具槽位轮廓），保证背包里和地上长得一样。 */
    private fun itemIconView(weapon: Weapon?, armor: ArmorPiece?): View {
        val size = dp(46)
        return object : View(this) {
            override fun onDraw(c: Canvas) {
                super.onDraw(c)
                val s = minOf(width, height).toFloat() * 0.92f
                val cx = width / 2f; val cy = height / 2f
                when {
                    weapon != null -> {
                        DropIcons.drawFrame(c, cx, cy, s, weapon.rarity, -1, 0f)
                        DropIcons.drawWeaponShape(c, cx, cy, s, weapon.type, weapon.rarity)
                    }
                    armor != null -> {
                        DropIcons.drawFrame(c, cx, cy, s, armor.rarity, armor.setId, 0f)
                        DropIcons.drawArmorShape(c, cx, cy, s, armor.slot,
                            armor.rarity, armor.setId, armor.forgeLv)
                    }
                }
            }
        }.apply { layoutParams = LinearLayout.LayoutParams(size, size) }
    }

    /**
     * v3.9：背包面板——顶部只读展示容量与药水/改装件计数（两者不占格、各有自己的
     * 计数），格子列表逐件（图标 + 名称 + 关键数值），点一件进详情：装备（与当前
     * 互换，武器改装件随编码走）/ 丢弃（掉在脚下）/ 返回列表。操作全走 Game 收口
     * （backpackEquipWeapon / backpackEquipArmor / backpackDrop），操作后原地
     * refresh；关闭后回暂停菜单（同改装面板模式）。
     */
    private fun openBackpackPanel() {
        if (!canShowDialog()) { pauseMenuShowing = false; return }
        val panel = dialogPanel()
        panel.addView(dialogTitle("🎒 背包"))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(UiKit.listScroll(this, content))
        val dialogRef = arrayOfNulls<Dialog>(1)
        var showDetail: (Int) -> Unit = {}
        var showCraft: () -> Unit = {}
        var craftWeaponType = -1   // v4.62：合成武器类型选择（-1 随机）
        var craftArmorSlot = 0     // v4.62：合成防具槽位选择
        fun refresh() {
            content.removeAllViews()
            content.addView(TextView(this).apply {
                text = "容量 ${game.backpack.size}/${Game.BACKPACK_CAP} · 药水 ×${game.potions} · 大药水 ×${game.bigPotions} · 狂暴 ×${game.ragePotions} · 护盾 ×${game.shieldPotions} · 改装件 ×${game.modBag.sum()} · ⛏铁矿石 ×${game.ironOre} · 🌿药草 ×${game.herbs} · 🧶皮革 ×${game.leather} · ✨精华 ×${game.essence} · 磨刀石 ×${game.whetstones}（药水/改装件/材料不占格）\n当前武器 ${game.weapon.displayName()} 耐久 ${game.weapon.durability}/${game.weapon.durabilityMax()}"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, 0, 0, dp(6))
            })
            // v4.61：磨刀石应急修理当前武器（+40 耐久，铁匠 28 金币有售）
            if (game.whetstones > 0) {
                val wb = dialogJellyButton(
                    "使用磨刀石（×${game.whetstones}，当前武器耐久 +${Game.WHETSTONE_RESTORE}）") {
                    when (game.useWhetstone()) {
                        0 -> Toast.makeText(this@MainActivity,
                            "耐久回复到 ${game.weapon.durability}/${game.weapon.durabilityMax()}",
                            Toast.LENGTH_SHORT).show()
                        else -> Toast.makeText(this@MainActivity, "当前武器耐久已满",
                            Toast.LENGTH_SHORT).show()
                    }
                    refresh()
                }
                content.addView(wb)
            }
            // v4.62：合成入口（药品/武器/防具统管子面板，配方全表可见）
            content.addView(dialogJellyButton("⚗ 合成（药品 / 武器 / 防具）", primary = true) { showCraft() })
            // v4.3：副武器行（不占背包格）——显示当前副武器与收回入口；指定入口在
            // 武器详情的「设为副武器」。收回须有空格，满包时按钮置灰。
            val subW = game.subWeapon
            if (subW != null) {
                val subCard = UiKit.listCard(this, accent = Game.RARITY_COLORS[subW.rarity])
                subCard.addView(TextView(this).apply {
                    text = "⇄ 副武器：${subW.displayName()}（被动：${Game.subPassiveText(subW.type)}；点快切钮双持轮换：切后 2 秒内首击 +12%；近战挥砍可格挡弹幕回能量）"
                    textSize = UiKit.textSmall
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Game.RARITY_COLORS[subW.rarity])
                })
                content.addView(subCard)
                val backBtn = dialogJellyButton(
                    if (game.backpackFree() > 0) "副武器收回背包" else "副武器收回背包（背包已满）") {
                    game.subWeaponToBackpack()
                    refresh()
                }
                if (game.backpackFree() <= 0) { backBtn.isEnabled = false; backBtn.alpha = UiKit.disabledAlpha }
                content.addView(backBtn)
            }
            // v3.10：一键分解低品质防具（普通/优秀；武器不分解）——先弹确认（件数与总金币），
            // 确认后走 Game 收口 backpackDecomposeLowArmor（每件走 addGold 漏斗）
            val lowArmor = game.backpackLowArmorCount()
            if (lowArmor > 0) {
                content.addView(dialogJellyButton("分解低品质防具（$lowArmor 件 · 每件 ${Game.DECOMP_ARMOR_GOLD} 金币）") {
                    val n = game.backpackLowArmorCount()
                    if (n <= 0) { refresh() } else {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("分解防具")
                            .setMessage("将分解背包内 $n 件普通/优秀防具，每件折 ${Game.DECOMP_ARMOR_GOLD} 金币，共约 ${n * Game.DECOMP_ARMOR_GOLD} 金币（实际入账经金币倍率漏斗）。武器不会被分解。确定吗？")
                            .setPositiveButton("分解") { _, _ ->
                                val (cnt, gained) = game.backpackDecomposeLowArmor()
                                Toast.makeText(this@MainActivity, "分解了 $cnt 件防具，换得 $gained 金币", Toast.LENGTH_SHORT).show()
                                refresh()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                })
            }
            if (game.backpack.isEmpty()) {
                content.addView(TextView(this).apply {
                    text = "背包是空的。\n拾取武器/防具时选「放入背包」，就能先存起来慢慢挑。"
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textMain)
                })
                return
            }
            for ((idx, e) in game.backpack.withIndex()) {
                // v4.19：格子行统一卡（品质色边，整卡可点进详情）
                val row = UiKit.listCard(this,
                    accent = Game.RARITY_COLORS[(e.weapon?.rarity ?: e.armor?.rarity ?: 0)],
                    horizontal = true)
                row.addView(itemIconView(e.weapon, e.armor))
                row.addView(TextView(this).apply {
                    val w = e.weapon; val a = e.armor
                    // v4.77 三行制+对比箭头：vs 当前件差值（武器比基础伤害 approxDamage 中性口径，与卡面同源、
                    // 不吃当前构筑乘区防误导——国际版审查 P1；防具比有效防御）
                    text = when {
                        w != null -> "${w.displayName()}  ${UiLogic.compareMark(w.approxDamage(game.level) - game.weapon.approxDamage(game.level))}\n${w.describe(game.level)}\n${game.masteryLine(w.type)}"
                        a != null -> "${a.displayName()}  ${UiLogic.compareMarkOrNew(a.effDef() - (game.armorPieces[a.slot]?.effDef() ?: 0), game.armorPieces[a.slot] == null)}\n${a.describe()}\n当前${Game.SLOT_NAMES[a.slot]}：${game.armorPieces[a.slot]?.let { it.displayName() + " 防御" + it.effDef() } ?: "（空）"}"
                        else -> "？"
                    }
                    textSize = UiKit.textSmall
                    setTextColor(Game.RARITY_COLORS[(w?.rarity ?: a?.rarity ?: 0)])
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { leftMargin = dp(10) }
                })
                row.setOnClickListener { Sfx.play("click"); showDetail(idx) }
                content.addView(row)
            }
        }
        showDetail = { idx ->
            val e = game.backpack.getOrNull(idx)
            if (e == null) { refresh() } else {
                content.removeAllViews()
                val w = e.weapon; val a = e.armor
                val head = UiKit.listCard(this,
                    accent = Game.RARITY_COLORS[(w?.rarity ?: a?.rarity ?: 0)], horizontal = true)
                head.addView(itemIconView(w, a))
                head.addView(TextView(this).apply {
                    text = e.displayName()
                    textSize = UiKit.textBody
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Game.RARITY_COLORS[(w?.rarity ?: a?.rarity ?: 0)])
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { leftMargin = dp(10) }
                })
                content.addView(head)
                val detailCard = UiKit.listCard(this)
                detailCard.addView(TextView(this).apply {
                    text = when {
                        w != null -> "${w.describe(game.level)}\n结算伤害 ~${game.displayDamage(w)}\n${game.masteryLine(w.type)}\n当前武器：${game.weapon.displayName()}（结算伤害 ~${game.displayDamage(game.weapon)}）"
                        a != null -> {
                            val cur = game.armorPieces[a.slot]
                            "${a.describe()}\n当前${Game.SLOT_NAMES[a.slot]}：${cur?.let { "${it.displayName()} · 防御 ${it.effDef()}" } ?: "（空）"}"
                        }
                        else -> ""
                    }
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.textMain)
                })
                content.addView(detailCard)
                val wpLocked = w != null && !game.canUseWeapon(w)   // v4.80 专属校验
                val equipBtn = dialogJellyButton(
                    if (wpLocked) "装备（${Game.CHAR_NAMES[Game.WP_OWNER[w!!.type]]}专属，不能装备）" else "装备",
                    primary = true) {
                    if (w != null) game.backpackEquipWeapon(idx) else game.backpackEquipArmor(idx)
                    refresh()
                }
                if (wpLocked) { equipBtn.isEnabled = false; equipBtn.alpha = UiKit.disabledAlpha }
                content.addView(equipBtn)
                // v4.3：设为副武器（仅武器）——整件移出背包不占格，已有副武器则互换回原格
                if (w != null) {
                    val subBtn = dialogJellyButton(
                        "设为副武器" + (game.subWeapon?.let { "（与当前副武器 ${it.displayName()} 互换）" } ?: "")) {
                        game.setSubWeaponFromBackpack(idx)
                        refresh()
                    }
                    if (!game.canUseWeapon(w)) { subBtn.isEnabled = false; subBtn.alpha = UiKit.disabledAlpha }
                    content.addView(subBtn)
                }
                // v4.61：分解为铁矿石（按品质 1..5 颗，改装件自动卸回背包）
                content.addView(dialogJellyButton(
                    "分解为铁矿石（+${(w?.rarity ?: a?.rarity ?: 0) + 1} 颗）") {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("分解装备")
                        .setMessage("将【${e.displayName()}】分解为铁矿石 ×${(w?.rarity ?: a?.rarity ?: 0) + 1}？武器上的改装件会自动卸回背包。此操作不可撤销。")
                        .setPositiveButton("分解") { _, _ ->
                            val n = game.backpackDecomposeOre(idx)
                            Toast.makeText(this@MainActivity,
                                if (n < 0) "铁矿石已满，分解取消、装备保留"
                                else "分解得铁矿石 ×$n（现有 ${game.ironOre}）",
                                Toast.LENGTH_SHORT).show()
                            refresh()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                })
                content.addView(dialogJellyButton("丢弃（掉在脚下）") {
                    game.backpackDrop(idx)
                    refresh()
                })
                content.addView(dialogJellyButton("返回列表") { refresh() })
            }
        }
        // v4.62：合成子面板——药品/武器/防具配方全表，材料不够/层锁/满包置灰并注明原因
        showCraft = {
            content.removeAllViews()
            content.addView(TextView(this).apply {
                text = "⚗ 合成（100% 成功，不失败）\n" +
                    "材料：⛏铁矿石 ×${game.ironOre} · 🌿药草 ×${game.herbs} · 🧶皮革 ×${game.leather} · ✨精华 ×${game.essence}\n" +
                    "药草/皮革：怪物掉落 · 铁矿石：精英/Boss/补给箱/分解装备 · 精华：精英/Boss（高级合成门槛）\n" +
                    "史诗装备需等效层≥6、传说≥11（与掉落入池同口径）；产物进背包（${game.backpack.size}/${Game.BACKPACK_CAP}）"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, 0, 0, dp(6))
            })
            fun craftBtn(label: String, enabled: Boolean, action: () -> Int) {
                val b = dialogJellyButton(label) {
                    when (action()) {
                        0 -> Toast.makeText(this@MainActivity, "合成成功！", Toast.LENGTH_SHORT).show()
                        1 -> Toast.makeText(this@MainActivity, "材料不够", Toast.LENGTH_SHORT).show()
                        2 -> Toast.makeText(this@MainActivity, "已满，合不了", Toast.LENGTH_SHORT).show()
                        3 -> Toast.makeText(this@MainActivity, "层数未达，暂不能合", Toast.LENGTH_SHORT).show()
                        else -> Toast.makeText(this@MainActivity, "合成失败", Toast.LENGTH_SHORT).show()
                    }
                    showCraft()
                }
                if (!enabled) { b.isEnabled = false; b.alpha = UiKit.disabledAlpha }
                content.addView(b)
            }
            content.addView(UiKit.sectionHeader(this, "药品合成"))
            val potionNames = arrayOf("药水（回 40% 生命）", "大药水（回 70% 生命）",
                "狂暴药剂（20 秒伤害+25%）", "护盾药剂（30% 生命护盾）")
            for (kind in 0..3) {
                val stock = if (kind == 0) game.potions else game.elixirCount(kind - 1)
                val cap = if (kind == 0) game.potionCap() else game.elixirCap(kind - 1)
                val full = stock >= cap
                val afford = game.craftPotionAffordable(kind)
                craftBtn("合${potionNames[kind]} — ${game.craftPotionCostText(kind)}（现有 $stock/$cap）" +
                    when { full -> "【已满】"; !afford -> "【材料不够】"; else -> "" },
                    afford && !full) { game.craftPotion(kind) }
            }
            content.addView(UiKit.sectionHeader(this, "武器合成（品质定档，词条随机）"))
            // v4.80：合成类型只在随机/本角色两把专属武器间循环（他角色类型不可选）
            if (craftWeaponType >= 0 && !Game.weaponAllowedFor(game.character, craftWeaponType))
                craftWeaponType = -1
            content.addView(dialogJellyButton(
                "武器类型：${if (craftWeaponType < 0) "随机（专属池）" else Game.WP_NAMES[craftWeaponType]}（点按切换）") {
                val pool = Game.CHAR_WEAPONS[game.character]
                craftWeaponType = when (craftWeaponType) { -1 -> pool[0]; pool[0] -> pool[1]; else -> -1 }
                showCraft()
            })
            for (rarity in 1..4) {
                val locked = game.effFloor() < Game.craftFloorReq(rarity)
                val afford = game.craftGearAffordable(rarity, false)
                val bagFull = game.backpackFree() <= 0
                craftBtn("合${Game.RARITY_NAMES[rarity]}武器 — ${game.craftGearCostText(rarity, false)}" +
                    when { locked -> "【层锁】"; bagFull -> "【背包满】"; !afford -> "【材料不够】"; else -> "" },
                    afford && !locked && !bagFull) { game.craftWeapon(rarity, craftWeaponType) }
            }
            content.addView(UiKit.sectionHeader(this, "防具合成（槽位可选，套装随机）"))
            val slotRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            slotRow.addView(itemIconView(null, ArmorPiece(craftArmorSlot, 2, 3, 1)))
            slotRow.addView(TextView(this).apply {
                text = "当前槽位：${Game.SLOT_NAMES[craftArmorSlot]}（图标为该槽图形）"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textMain)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { leftMargin = dp(10) }
            })
            content.addView(slotRow)
            content.addView(dialogJellyButton(
                "防具槽位：${Game.SLOT_NAMES[craftArmorSlot]}（点按切换）") {
                craftArmorSlot = (craftArmorSlot + 1) % Game.SLOT_NAMES.size
                showCraft()
            })
            for (rarity in 1..4) {
                val locked = game.effFloor() < Game.craftFloorReq(rarity)
                val afford = game.craftGearAffordable(rarity, true)
                val bagFull = game.backpackFree() <= 0
                craftBtn("合${Game.RARITY_NAMES[rarity]}${Game.SLOT_NAMES[craftArmorSlot]} — ${game.craftGearCostText(rarity, true)}" +
                    when { locked -> "【层锁】"; bagFull -> "【背包满】"; !afford -> "【材料不够】"; else -> "" },
                    afford && !locked && !bagFull) { game.craftArmor(craftArmorSlot, rarity) }
            }
            content.addView(dialogJellyButton("返回背包列表", primary = true) { refresh() })
        }
        refresh()
        panel.addView(dialogJellyButton("返回", primary = true) { dialogRef[0]?.dismiss() })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnDismissListener { openPauseMenu() }
        dialog.show()
    }

    /**
     * v1.15：改装面板——当前武器插槽（已装件点按卸下）+ 背包改装件（点按装配），
     * 操作后原地刷新（同商人面板 refresh 模式）；关闭后回暂停菜单。
     * 结算全在 Game 侧（installMod / uninstallMod / stripModsToBag），本面板只读写状态。
     */
    private fun openModsPanel() {
        if (!canShowDialog()) { pauseMenuShowing = false; return }
        val panel = dialogPanel()
        panel.addView(dialogTitle("🔧 武器改装"))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(UiKit.listScroll(this, content))
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun refresh() {
            content.removeAllViews()
            val w = game.weapon
            content.addView(TextView(this).apply {
                text = "当前武器：${w.displayName()}\n" +
                    "改装槽 ${w.mods.size}/${w.slotCount()}（传说武器 2 槽，其余 1 槽；同种不可叠装）\n" +
                    "换武器时已装件自动卸下回背包，不会丢。"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, 0, 0, dp(4))
            })
            content.addView(UiKit.sectionHeader(this, "已装配"))
            if (w.mods.isEmpty()) {
                content.addView(TextView(this).apply {
                    text = "（未装改装件）"
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(4), 0, 0)
                })
            } else {
                for (id in ArrayList(w.mods)) {
                    content.addView(shopButton(
                        "🔩 ${Game.MOD_NAMES[id]} — ${Game.MOD_DESC[id]}\n（点按卸下回背包）"
                    ) {
                        game.uninstallMod(id)
                        refresh()
                    })
                }
            }
            content.addView(UiKit.sectionHeader(this, "背包"))
            var anyBag = false
            for (id in Game.MOD_NAMES.indices) {
                val cnt = game.modBag[id]
                if (cnt <= 0) continue
                anyBag = true
                val status = when {
                    w.hasMod(id) -> "已装同种，不能叠装"
                    w.mods.size >= w.slotCount() -> "槽已满，先卸下一件"
                    else -> "点按装配"
                }
                content.addView(shopButton(
                    "🔩 ${Game.MOD_NAMES[id]} ×$cnt — ${Game.MOD_DESC[id]}\n（$status）",
                    dimmed = status != "点按装配"
                ) {
                    if (game.installMod(id)) {
                        Toast.makeText(this, "已装上${Game.MOD_NAMES[id]}", Toast.LENGTH_SHORT).show()
                        // v2.5：全副武装——装完后恰好占满该武器全部槽位（普通 1 槽/传说 2 槽）即解锁
                        if (game.weapon.mods.size >= game.weapon.slotCount()) achUnlock(Game.ACH_FULLMOD)
                    } else {
                        Toast.makeText(this, status, Toast.LENGTH_SHORT).show()
                    }
                    refresh()
                })
            }
            if (!anyBag) {
                content.addView(TextView(this).apply {
                    text = "（背包是空的：精英怪 35%、Boss 必掉、武器宝箱附赠、商店刷货）"
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(4), 0, 0)
                })
            }
        }
        panel.addView(dialogJellyButton("返回", primary = true) { dialogRef[0]?.dismiss() })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnDismissListener { openPauseMenu() }
        refresh()
        dialog.show()
    }

    // ---------------- v2.1 局外成长面板（残响余额 + 六系强化） ----------------

    /**
     * 局外成长面板：只从开始画面打开（局内改不了等级，故 Game 的快照与实时读等价）。
     * 六系各一张卡：系名/等级、当前效果 → 下一级效果、成本按钮（满级 MAX、余额不足置灰）。
     * 升级即时写 prefs 并原地刷新余额与全部卡片。
     */
    // ---------------- v4.65 营地/大厅（元气骑士借鉴批：NPC常驻名册/工坊配方预览/图鉴档案聚合） ----------------

    /**
     * v4.65 营地：纯只读聚合层（评审团清单轮 5/5 选 A、否 B 开局补给——祝福/补给是
     * 新的局输入，不进种子链就破同码同局确定性，进链则动挑战码格式，单独立项）。
     * 零数值、零存档字段、零 prefs 写入：残响/天赋/图鉴/成就/纪录全部现读现有口径，
     * NPC 相遇状态派生自既有 npc_met_* 档案标记（与图鉴故人志页同源），配方预览读
     * 局内合成同一数据源（craftPotionCostText/craftGearCostText），不建第二套表。
     * NPC 服务与合成均标注「局内」，营地不提供可点击服务，防假大厅误解。
     * 子面板（局外成长/成就/图鉴/战绩/名人堂）复用开始画面同一 handler、叠在营地
     * 之上打开，关闭后自然回营地（返回栈正确）；开始画面档案行保留不动。
     */
    private fun openCampPanel() {
        if (!canShowDialog()) return
        val panel = dialogPanel()
        panel.addView(dialogTitle("🏕 营地"))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(UiKit.listScroll(this, content, maxFrac = 0.72f))
        fun body(text: String, color: Int = UiKit.textSub, bold: Boolean = false) =
            TextView(this).apply {
                this.text = text
                textSize = UiKit.textSmall
                setTextColor(color)
                if (bold) typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(2), 0, dp(2))
            }
        // ① 篝火摘要：残响 / 六系天赋总进度 / 图鉴完成度 / 成就 / 最深纪录（只读现算）
        content.addView(UiKit.sectionHeader(this, "🔥 篝火"))
        val metaSum = metaLevels().sum()
        val metaMax = Game.META_NAMES.size * Game.META_MAX_LV
        val (codexGot, codexTotal) = codexTotals()
        val codexPct = if (codexTotal > 0) codexGot * 100 / codexTotal else 0
        val achGot = Game.ACH_NAMES.indices.count { achDate(it) != null }
        val deepest = maxOf(prefs.getInt("rec_deepest", 0),
            prefs.getInt("endless_deepest", 0), prefs.getInt("abyss_deepest", 0))
        val fireCard = UiKit.listCard(this, accent = UiKit.gold)
        // v4.66：摘要做成可刷新引用——子面板（领奖/成长）返回后窗口焦点恢复时重算
        fun fireText(): String {
            val ms = metaLevels().sum()
            val (cg, ct) = codexTotals()
            val cp = if (ct > 0) cg * 100 / ct else 0
            val ag = Game.ACH_NAMES.indices.count { achDate(it) != null }
            val dp2 = maxOf(prefs.getInt("rec_deepest", 0),
                prefs.getInt("endless_deepest", 0), prefs.getInt("abyss_deepest", 0))
            val tt = wornTitleText()
            return "残响 ${Game.fmtNum(metaShards())} · 六系天赋 $ms/$metaMax 级\n" +
                "图鉴 $cg/$ct（$cp%）· 成就 $ag/${Game.ACH_NAMES.size} · 最深纪录 $dp2 层" +
                (if (tt != null) "\n称号：$tt" else "")
        }
        val fireTv = body(fireText(), UiKit.textMain, bold = true)
        fireCard.addView(fireTv)
        fireCard.addView(body("下地牢前先在篝火边坐坐——成长、故人、配方与档案都在这里。"))
        content.addView(fireCard)
        content.addView(dialogJellyButton("局外成长（残响强化六系）", primary = true) {
            openMetaPanel()
        })
        // ② 常驻 NPC 名册：已相遇显姓名/服务/营地台词，未相遇只显职衔防剧透
        content.addView(UiKit.sectionHeader(this, "🧑‍🤝‍🧑 营地故人"))
        data class CampNpc(val key: String, val title: String, val name: String,
                           val services: String, val line: String)
        val npcs = listOf(
            CampNpc("smith", "🔨 铁匠", "崔三娘",
                "局内服务：开刃 · 武器进化/洗练 · 修理强化 · 洗点 · 委托",
                StoryText.CAMP_SMITH),
            CampNpc("veteran", "🏹 前辈", "罗安",
                "局内服务：治疗 · 药水 · 旧地图 · 委托",
                StoryText.CAMP_VETERAN),
            CampNpc("watcher", "👁 守望者", "岑望",
                "局内相遇：守望深渊的故人，听他讲封印旧事",
                StoryText.CAMP_WATCHER),
            CampNpc("herbalist", "🌿 药剂师", "白芷",
                "局内服务：定向药剂 · 材料回收 · 采药委托",
                StoryText.CAMP_HERBALIST),
            CampNpc("storyteller", "📖 说书人", "陆九章",
                "局内服务：听书得经验 · 残卷故人志",
                StoryText.CAMP_STORYTELLER))
        val metCount = npcs.count { prefs.getBoolean("npc_met_${it.key}", false) }
        content.addView(body("已相遇 $metCount/${npcs.size} —— 故人们在地牢里等你，营地只记名册。"))
        for (npc in npcs) {
            val met = prefs.getBoolean("npc_met_${npc.key}", false)
            val card = UiKit.listCard(this,
                accent = if (met) UiKit.gold else null, disabled = !met)
            if (met) {
                card.addView(body("${npc.title} · ${npc.name}（已相遇）",
                    UiKit.textMain, bold = true))
                card.addView(body(npc.services))
                card.addView(body("「${npc.line}」", UiKit.paleGold))
            } else {
                card.addView(body("${npc.title} · ？？？（尚未相遇）",
                    UiKit.textMain, bold = true))
                card.addView(body("在地牢的随机房间里与他相遇后，名册会亮起。"))
            }
            content.addView(card)
        }
        // ③ 工坊/合成台：配方全表只读预览（同一数据源），合成仍在局内背包
        content.addView(UiKit.sectionHeader(this, "⚗ 工坊 · 配方预览"))
        val shopCard = UiKit.listCard(this)
        shopCard.addView(body(
            "材料：药草/皮革为怪物掉落 · 铁矿石出自精英/Boss/补给箱/分解装备 · " +
                "精华只出精英/Boss。合成在局内背包进行（100% 成功），营地只看配方。"))
        val potionNames = arrayOf("药水（回 40% 生命）", "大药水（回 70% 生命）",
            "狂暴药剂（20 秒伤害+25%）", "护盾药剂（30% 生命护盾）")
        shopCard.addView(body("药品合成", UiKit.gold, bold = true))
        for (kind in potionNames.indices) {
            shopCard.addView(body("· ${potionNames[kind]} — ${game.craftPotionCostText(kind)}"))
        }
        shopCard.addView(body("武器合成（品质定档，类型可选/随机，词条随机）",
            UiKit.gold, bold = true))
        for (rarity in 1..4) {
            // craftGearCostText 已含层锁后缀，不再重复拼接（云机实拍发现）
            shopCard.addView(body("· ${Game.RARITY_NAMES[rarity]}武器 — " +
                game.craftGearCostText(rarity, false)))
        }
        shopCard.addView(body("防具合成（槽位可选，套装随机）", UiKit.gold, bold = true))
        for (rarity in 1..4) {
            shopCard.addView(body("· ${Game.RARITY_NAMES[rarity]}防具 — " +
                game.craftGearCostText(rarity, true)))
        }
        content.addView(shopCard)
        // ④ 档案聚合：四入口复用开始画面 handler，徽章数现算
        content.addView(UiKit.sectionHeader(this, "📚 档案"))
        val hofGot = Game.HOF_KEYS.count {
            Game.hofDecode(prefs.getString(it, null)) != null
        }
        val claimable = codexClaimableMask()
        val claimN = Integer.bitCount(claimable)
        fun archiveRow(left: Pair<String, () -> Unit>,
                       right: Pair<String, () -> Unit>): Pair<Button, Button> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val btns = ArrayList<Button>()
            for ((i, item) in listOf(left, right).withIndex()) {
                val b = dialogJellyButton(item.first) { item.second() }
                b.layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { topMargin = dp(8); if (i > 0) leftMargin = dp(8) }
                row.addView(b); btns.add(b)
            }
            content.addView(row)
            return btns[0] to btns[1]
        }
        val (achBtn, codexBtn) = archiveRow(
            "成就 $achGot/${Game.ACH_NAMES.size}" to { openAchPanel() },
            "图鉴 $codexPct%" + (if (claimN > 0) " ●$claimN" else "") to { openCodexPanel() })
        val (statsBtn, hofBtn) = archiveRow(
            "战绩 · 最深 ${deepest} 层" to { openStatsPanel() },
            "名人堂 $hofGot/${Game.HOF_KEYS.size}" to { openHallOfFamePanel() })
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("离开营地", primary = true) {
            dialogRef[0]?.dismiss()
        })
        val d = panelDialog(panel)
        dialogRef[0] = d
        // v4.66：子面板关闭、营地窗口重获焦点时刷新摘要与档案徽章（只读重算、幂等，
        // 不重触发任何发奖——MiniMax v4.65 复评指出领奖后摘要不刷新）
        val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus && d.isShowing) {
                fireTv.text = fireText()
                val ag = Game.ACH_NAMES.indices.count { achDate(it) != null }
                val (cg, ct) = codexTotals()
                val cp = if (ct > 0) cg * 100 / ct else 0
                val cn = Integer.bitCount(codexClaimableMask())
                val dp2 = maxOf(prefs.getInt("rec_deepest", 0),
                    prefs.getInt("endless_deepest", 0), prefs.getInt("abyss_deepest", 0))
                val hg = Game.HOF_KEYS.count {
                    Game.hofDecode(prefs.getString(it, null)) != null }
                achBtn.text = "成就 $ag/${Game.ACH_NAMES.size}"
                codexBtn.text = "图鉴 $cp%" + (if (cn > 0) " ●$cn" else "")
                statsBtn.text = "战绩 · 最深 $dp2 层"
                hofBtn.text = "名人堂 $hg/${Game.HOF_KEYS.size}"
            }
        }
        d.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(focusListener)
        d.setOnDismissListener {
            d.window?.decorView?.viewTreeObserver
                ?.removeOnWindowFocusChangeListener(focusListener)
        }
        d.show()
    }

    private fun openMetaPanel() {
        if (!canShowDialog()) return
        val panel = dialogPanel()
        panel.addView(dialogTitle("局外成长"))
        val balanceTv = TextView(this).apply {
            textSize = UiKit.textBody
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.gold)
            gravity = Gravity.CENTER
        }
        panel.addView(balanceTv)
        panel.addView(TextView(this).apply {
            text = "残响来自每局结算：最深层 ×2 + 击杀 ÷5 + 通关 50"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(6))
        })
        val dialogRef = arrayOfNulls<Dialog>(1)
        val metaContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(UiKit.listScroll(this, metaContent, maxFrac = 0.62f))
        val headTvs = arrayOfNulls<TextView>(Game.META_NAMES.size)
        val effTvs = arrayOfNulls<TextView>(Game.META_NAMES.size)
        val buyBtns = arrayOfNulls<Button>(Game.META_NAMES.size)
        lateinit var refresh: () -> Unit   // v4.6：宠物按钮先于 refresh 定义，前向声明
        // v4.6：宠物团子区（开关 + 拾取范围 + 攻击型），refresh 同步刷新
        val petEffTv = TextView(this).apply {
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(0, dp(2), 0, 0)
        }
        val petToggleBtn = dialogJellyButton("") {
            prefs.edit().putBoolean("pet_on", !petOnPref()).apply()
            refresh()
        }
        val petPickBtn = dialogJellyButton("") {
            val lv = petPickLvPref()
            when {
                lv >= Game.PET_PICK_MAX_LV ->
                    Toast.makeText(this, "拾取范围已满级", Toast.LENGTH_SHORT).show()
                metaShards() < Game.PET_PICK_COST ->
                    Toast.makeText(this, "残响不足", Toast.LENGTH_SHORT).show()
                else -> {
                    prefs.edit()
                        .putInt("meta_shards", metaShards() - Game.PET_PICK_COST)
                        .putInt("pet_pick_lv", lv + 1)
                        .apply()
                    refresh()
                }
            }
        }
        val petAtkBtn = dialogJellyButton("") {
            when {
                petAtkLvPref() >= 1 ->
                    Toast.makeText(this, "攻击型已解锁", Toast.LENGTH_SHORT).show()
                metaShards() < Game.PET_ATK_COST ->
                    Toast.makeText(this, "残响不足", Toast.LENGTH_SHORT).show()
                else -> {
                    prefs.edit()
                        .putInt("meta_shards", metaShards() - Game.PET_ATK_COST)
                        .putInt("pet_atk_lv", 1)
                        .apply()
                    refresh()
                }
            }
        }
        // v4.11：团子进化节点——前置攻击型、400 残响解锁二段形态「团团」；
        // 解锁后此钮变形态切换（免费，形态即数值开关：切回团子强化全关）
        val petEvoBtn = dialogJellyButton("") {
            when {
                petEvoUnlockedPref() -> {
                    prefs.edit().putInt("pet_evo_form", if (petEvoFormPref()) 0 else 1).apply()
                    refresh()
                }
                petAtkLvPref() < 1 ->
                    Toast.makeText(this, "需先解锁攻击型，团子才能进化", Toast.LENGTH_SHORT).show()
                metaShards() < Game.PET_EVO_COST ->
                    Toast.makeText(this, "残响不足", Toast.LENGTH_SHORT).show()
                else -> {
                    prefs.edit()
                        .putInt("meta_shards", metaShards() - Game.PET_EVO_COST)
                        .putBoolean("pet_evo_unlocked", true)
                        .putInt("pet_evo_form", 1)   // 解锁默认使用进化形态
                        .apply()
                    Toast.makeText(this,
                        "🎉 团子进化成了${Game.PET_EVO_NAME}！拾取半径 +1.0 格、泡泡伤害 45%、间隔 1.6 秒",
                        Toast.LENGTH_LONG).show()
                    refresh()
                }
            }
        }
        // v4.85：二段进化分支二选一（前置团团解锁、600 残响、不可逆；
        // 判定走 Game.petBranchBuyCode 与自测同源，按钮热区沿用 50dp）
        fun petBranchBtn(branch: Int) = dialogJellyButton("") {
            when (Game.petBranchBuyCode(petEvoUnlockedPref(), petBranchPref(), metaShards(), branch)) {
                0 -> {
                    prefs.edit()
                        .putInt("meta_shards", metaShards() - Game.PET_BRANCH_COST)
                        .putInt("pet_branch", branch)
                        .putInt("pet_evo_form", 1)   // 选分支默认使用进化形态
                        .apply()
                    Toast.makeText(this,
                        "🎉 ${Game.PET_EVO_NAME}二段进化为【${Game.PET_BRANCH_NAMES[branch]}】！" +
                            Game.petBranchDesc(branch) + "（不可更改）",
                        Toast.LENGTH_LONG).show()
                    refresh()
                }
                1 -> Toast.makeText(this, "残响不足（需 ${Game.PET_BRANCH_COST}）", Toast.LENGTH_SHORT).show()
                2 -> Toast.makeText(this, "需先解锁团子进化（团团），才能二段进化", Toast.LENGTH_SHORT).show()
                3 -> Toast.makeText(this, "二段分支已选定，不可更改", Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, "分支非法", Toast.LENGTH_SHORT).show()
            }
        }
        val petBranchBtn1 = petBranchBtn(1)
        val petBranchBtn2 = petBranchBtn(2)
        val petTitleTv = TextView(this).apply {
            textSize = UiKit.textBody
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.textMain)
        }
        // v4.7：皮肤染色区——每角色一键轮换 原色→皮肤1→皮肤2→原色；轮到未解锁的
        // 先扣残响解锁再穿上，残响不足只提示不轮换（不跳过付费项误穿）
        val skinBtns = arrayOfNulls<Button>(Game.CHAR_NAMES.size)
        // v4.72：皮肤收集总进度头（x/21，集齐显「万色归一」纯展示徽记）
        val skinHeadTv = TextView(this).apply {
            textSize = UiKit.textBody
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.gold)
            setPadding(0, dp(8), 0, dp(4))
        }
        fun skinCollectedTotal(): Int = Game.CHAR_NAMES.indices.sumOf {
            Integer.bitCount(skinUnlockedMask(it) and ((1 shl Game.SKIN_PER_CHAR) - 1)) }
        fun skinBtnText(ch: Int): String {
            val sel = skinSelPref(ch)
            val cur = if (sel == 0) "原色" else Game.SKIN_NAMES[ch][sel - 1]
            val next = (sel + 1) % (Game.SKIN_PER_CHAR + 1)
            val nextLabel = when {
                next == 0 -> "原色"
                skinUnlockedMask(ch) and (1 shl (next - 1)) != 0 -> Game.SKIN_NAMES[ch][next - 1]
                else -> "${Game.SKIN_NAMES[ch][next - 1]} · ${Game.skinCost(next)} 残响解锁"
            }
            // v4.72：收集点 ●已解锁/○未解锁（不只靠颜色，色弱友好）
            val dots = (1..Game.SKIN_PER_CHAR).joinToString("") {
                if (skinUnlockedMask(ch) and (1 shl (it - 1)) != 0) "●" else "○" }
            val full = if (dots.all { it == '●' }) " ◆已集齐" else ""
            return "${Game.CHAR_NAMES[ch]}皮肤 $dots：$cur（点按→$nextLabel）$full"
        }
        for (ch in Game.CHAR_NAMES.indices) {
            skinBtns[ch] = dialogJellyButton("") {
                val sel = skinSelPref(ch)
                val next = (sel + 1) % (Game.SKIN_PER_CHAR + 1)
                if (next != 0 && skinUnlockedMask(ch) and (1 shl (next - 1)) == 0) {
                    val cost = Game.skinCost(next)
                    if (metaShards() < cost) {
                        Toast.makeText(this, "残响不足（解锁皮肤需 $cost）", Toast.LENGTH_SHORT).show()
                        return@dialogJellyButton
                    }
                    prefs.edit()
                        .putInt("meta_shards", metaShards() - cost)
                        .putInt("skin_unlocked_$ch", skinUnlockedMask(ch) or (1 shl (next - 1)))
                        .putInt("skin_sel_$ch", next)
                        .apply()
                    // v4.72：收集里程碑纯展示（不发残响/不进成就表，成就 id 已冻结）
                    val charFull = Integer.bitCount(skinUnlockedMask(ch) and ((1 shl Game.SKIN_PER_CHAR) - 1)) >= Game.SKIN_PER_CHAR // v4.73：掩码按 SKIN_PER_CHAR 现算，不写死 0b111
                    val allFull = skinCollectedTotal() >= Game.CHAR_NAMES.size * Game.SKIN_PER_CHAR
                    // v4.73：Toast 合并——解锁/花费/收集进度/里程碑一条说完，不连弹
                    val gotNow = skinCollectedTotal()
                    val allNow = Game.CHAR_NAMES.size * Game.SKIN_PER_CHAR
                    Toast.makeText(this, "已解锁并穿上【${Game.SKIN_NAMES[ch][next - 1]}】（-$cost 残响，收集 $gotNow/$allNow）" + when {
                        allFull -> "\n🎨 万色归一！$allNow 套皮肤全收集（纯展示，无数值加成）"
                        charFull -> "\n🎨 ${Game.CHAR_NAMES[ch]}皮肤已集齐 ◆"
                        else -> ""
                    }, Toast.LENGTH_LONG).show()
                } else {
                    prefs.edit().putInt("skin_sel_$ch", next).apply()
                }
                syncSkinAndFeel()
                refresh()
            }
        }
        refresh = {
            val bal = metaShards()
            for (ch in Game.CHAR_NAMES.indices) skinBtns[ch]?.text = skinBtnText(ch)
            val skinGot = skinCollectedTotal()
            val skinAll = Game.CHAR_NAMES.size * Game.SKIN_PER_CHAR
            skinHeadTv.text = "🎨 角色皮肤（染色 · 纯外观）收集 $skinGot/$skinAll" +
                if (skinGot >= skinAll) " · 万色归一 ◆" else ""
            balanceTv.text = "残响：$bal"
            val lvs = metaLevels()
            for (i in Game.META_NAMES.indices) {
                val lv = lvs[i]
                headTvs[i]?.text = "${Game.META_NAMES[i]}  Lv.$lv/${Game.META_MAX_LV}"
                effTvs[i]?.text = if (lv >= Game.META_MAX_LV) {
                    "${Game.metaEffectText(i, lv)}（已满级）"
                } else {
                    "${Game.metaEffectText(i, lv)} → ${Game.metaEffectText(i, lv + 1)}"
                }
                val b = buyBtns[i] ?: continue
                val gate = metaGateText(lv)
                when {
                    lv >= Game.META_MAX_LV -> { b.text = "MAX"; UiKit.setDimmed(b, true) }
                    gate != null -> { b.text = "升级 · ${Game.META_COSTS[lv]} 残响（$gate）"; UiKit.setDimmed(b, true) }
                    bal >= Game.META_COSTS[lv] -> { b.text = "升级 · ${Game.META_COSTS[lv]} 残响"; UiKit.setDimmed(b, false) }
                    else -> { b.text = "${Game.META_COSTS[lv]} 残响（不足）"; UiKit.setDimmed(b, true) }
                }
            }
            // v4.6：宠物区刷新（半径文案与 Game.petPickRange 同式现算；
            // v4.11：名字/半径/泡泡数值随进化形态）
            val pickLv = petPickLvPref()
            val evolved = petEvoFormPref()
            val branchNow = petBranchPref()
            val rangeNow = (Game.PET_PICK_BASE + Game.PET_PICK_PER_LV * pickLv +
                if (evolved) Game.PET_EVO_PICK_BONUS else 0f) *
                if (evolved && branchNow == 1) Game.PET_BRANCH_PICK_MUL else 1f
            petTitleTv.text = "宠物 · ${petNamePref()}" + when {
                evolved && branchNow in 1..2 -> "（二段进化·${Game.PET_BRANCH_NAMES[branchNow]}）"
                evolved -> "（进化形态）"
                else -> ""
            }
            petEffTv.text = "跟随拾取金币/药水/药剂（半径 ${"%.1f".format(rangeNow)} 格）" +
                when {
                    petAtkLvPref() < 1 -> "；攻击型未解锁"
                    evolved -> "；攻击型：每 1.6 秒吐泡泡（武器伤害 45%）"
                    else -> "；攻击型：每 2 秒吐泡泡（武器伤害 30%）"
                } + (if (branchNow in 1..2)
                    "\n二段分支【${Game.PET_BRANCH_NAMES[branchNow]}】：${Game.petBranchDesc(branchNow)}" +
                        if (evolved) "" else "（切回团团形态生效）"
                else "\n二段进化（团团深化，${Game.PET_BRANCH_COST} 残响二选一、不可更改）：拾光 ${Game.petBranchDesc(1)}；战泡 ${Game.petBranchDesc(2)}") +
                "\n宠物羁绊（套装 2 件激活、4 件不叠加）：守望主动技量+10% · 疾风泡泡间隔−7.5% · 熔火泡泡伤害+7% · 霜语主动技CD 40秒；双套共鸣另拾取+0.3格"
            petToggleBtn.text = if (petOnPref()) "携带${petNamePref()}：开（点按关闭）"
                else "携带${petNamePref()}：关（点按开启）"
            when {
                pickLv >= Game.PET_PICK_MAX_LV -> { petPickBtn.text = "拾取范围 Lv.$pickLv/${Game.PET_PICK_MAX_LV} · MAX"; UiKit.setDimmed(petPickBtn, true) }
                bal >= Game.PET_PICK_COST -> { petPickBtn.text = "拾取范围 Lv.$pickLv/${Game.PET_PICK_MAX_LV} 升级 · ${Game.PET_PICK_COST} 残响"; UiKit.setDimmed(petPickBtn, false) }
                else -> { petPickBtn.text = "拾取范围 Lv.$pickLv/${Game.PET_PICK_MAX_LV} · ${Game.PET_PICK_COST} 残响（不足）"; UiKit.setDimmed(petPickBtn, true) }
            }
            when {
                petAtkLvPref() >= 1 -> { petAtkBtn.text = "攻击型 · 已解锁"; UiKit.setDimmed(petAtkBtn, true) }
                bal >= Game.PET_ATK_COST -> { petAtkBtn.text = "解锁攻击型 · ${Game.PET_ATK_COST} 残响"; UiKit.setDimmed(petAtkBtn, false) }
                else -> { petAtkBtn.text = "攻击型 · ${Game.PET_ATK_COST} 残响（不足）"; UiKit.setDimmed(petAtkBtn, true) }
            }
            // v4.11：进化节点文案（前置未满足置灰并写明前置；解锁后变形态切换）
            when {
                petEvoUnlockedPref() && evolved -> {
                    petEvoBtn.text = "形态：${Game.PET_EVO_NAME}（点按切回${Game.PET_NAME}）"; UiKit.setDimmed(petEvoBtn, false) }
                petEvoUnlockedPref() -> {
                    petEvoBtn.text = "形态：${Game.PET_NAME}（点按切换${Game.PET_EVO_NAME}）"; UiKit.setDimmed(petEvoBtn, false) }
                petAtkLvPref() < 1 -> {
                    petEvoBtn.text = "团子进化 · 需先解锁攻击型"; UiKit.setDimmed(petEvoBtn, true) }
                bal >= Game.PET_EVO_COST -> {
                    petEvoBtn.text = "解锁团子进化 · ${Game.PET_EVO_COST} 残响"; UiKit.setDimmed(petEvoBtn, false) }
                else -> {
                    petEvoBtn.text = "团子进化 · ${Game.PET_EVO_COST} 残响（不足）"; UiKit.setDimmed(petEvoBtn, true) }
            }
            // v4.85：二段分支按钮三态（未解锁进化/可买/不足/已选/另一支关闭）
            for ((btn, br) in listOf(petBranchBtn1 to 1, petBranchBtn2 to 2)) {
                when {
                    branchNow == br -> {
                        btn.text = "二段进化【${Game.PET_BRANCH_NAMES[br]}】· 已选定"; UiKit.setDimmed(btn, false) }
                    branchNow in 1..2 -> {
                        btn.text = "二段进化【${Game.PET_BRANCH_NAMES[br]}】· 已关闭"; UiKit.setDimmed(btn, true) }
                    !petEvoUnlockedPref() -> {
                        btn.text = "二段进化【${Game.PET_BRANCH_NAMES[br]}】· 需先解锁团团"; UiKit.setDimmed(btn, true) }
                    bal >= Game.PET_BRANCH_COST -> {
                        btn.text = "二段进化【${Game.PET_BRANCH_NAMES[br]}】· ${Game.PET_BRANCH_COST} 残响（不可更改）"
                        UiKit.setDimmed(btn, false) }
                    else -> {
                        btn.text = "二段进化【${Game.PET_BRANCH_NAMES[br]}】· ${Game.PET_BRANCH_COST} 残响（不足）"
                        UiKit.setDimmed(btn, true) }
                }
            }
        }
        for (i in Game.META_NAMES.indices) {
            val head = TextView(this).apply {
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.textMain)
            }
            headTvs[i] = head
            val card = UiKit.listCard(this)
            card.addView(head)
            val eff = TextView(this).apply {
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, dp(2), 0, 0)
            }
            effTvs[i] = eff
            card.addView(eff)
            val btn = dialogJellyButton("") {
                val lv = metaLevels()[i]
                when {
                    lv >= Game.META_MAX_LV ->
                        Toast.makeText(this, "${Game.META_NAMES[i]} 已满级", Toast.LENGTH_SHORT).show()
                    metaGateText(lv) != null ->
                        Toast.makeText(this, metaGateText(lv), Toast.LENGTH_SHORT).show()
                    metaShards() < Game.META_COSTS[lv] ->
                        Toast.makeText(this, "残响不足", Toast.LENGTH_SHORT).show()
                    else -> {
                        prefs.edit()
                            .putInt("meta_shards", metaShards() - Game.META_COSTS[lv])
                            .putInt("meta_lv_$i", lv + 1)
                            .apply()
                        refresh()
                        // v2.5：成长之路——升完后任意一系满级或六系总等级 ≥15 即解锁
                        val lvsNow = metaLevels()
                        if (lvsNow.any { it >= Game.META_MAX_LV } || lvsNow.sum() >= 15) {
                            achUnlock(Game.ACH_GROWTH)
                        }
                    }
                }
            }
            buyBtns[i] = btn
            card.addView(btn)
            metaContent.addView(card)
        }
        // v4.6：宠物团子区（六系之后；v4.11 标题随形态、追加进化节点）
        val petCard = UiKit.listCard(this, accent = UiKit.petBubble)
        petCard.addView(petTitleTv)
        petCard.addView(petEffTv)
        petCard.addView(petToggleBtn)
        petCard.addView(petPickBtn)
        petCard.addView(petAtkBtn)
        petCard.addView(petEvoBtn)
        petCard.addView(petBranchBtn1)   // v4.85 二段分支
        petCard.addView(petBranchBtn2)
        metaContent.addView(petCard)
        // v4.7：皮肤染色区（宠物区之后；纯外观，每套 ${Game.SKIN_COST} 残响解锁）
        metaContent.addView(skinHeadTv) // v4.72：区头带收集进度（refresh 更新）
        val skinCard = UiKit.listCard(this)
        for (ch in Game.CHAR_NAMES.indices) skinCard.addView(skinBtns[ch])
        metaContent.addView(skinCard)
        panel.addView(dialogJellyButton("完成", primary = true) { dialogRef[0]?.dismiss() })
        refresh()
        val d = panelDialog(panel)
        dialogRef[0] = d
        d.show()
    }

    // ---------------- v2.5 成就墙面板（v4.71 称号墙升级） ----------------

    /**
     * v4.71 成就称号墙：顶部总进度条 + 当前称号；分类筛选行（全部/征程/战斗/收集/
     * 挑战/称号，热区 ≥48dp）；成就卡显状态/日期/条件/奖励残响/绑定称号徽记，
     * 累计型未解锁显数字进度（现读 prefs，无键不伪造）；称号页点已解锁称号卡佩戴
     * （再点卸下），未解锁显来源。称号纯展示零数值（评审团清单轮 4/5 共识）。
     */
    private fun openAchPanel() {
        if (!canShowDialog()) return
        val panel = dialogPanel()
        val mask = achMask(); val unlockedCount = achCount()
        panel.addView(dialogTitle("🏆 成就称号墙（$unlockedCount/${Game.ACH_NAMES.size}）"))
        // 顶部总进度条 + 当前称号行
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(2))
            addView(UiKit.progressBar(this@MainActivity,
                if (Game.ACH_NAMES.isEmpty()) 0f
                else unlockedCount.toFloat() / Game.ACH_NAMES.size).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(7), 1f)
            })
            addView(TextView(this@MainActivity).apply {
                text = " 已解锁 $unlockedCount/${Game.ACH_NAMES.size}"
                textSize = UiKit.textSmall
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.gold)
            })
        })
        val wornTv = TextView(this).apply {
            textSize = UiKit.textBody
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(2), 0, dp(4))
        }
        fun refreshWorn() {
            val t = wornTitle()
            wornTv.text = if (t >= 0) "当前称号：${wornTitleText()}（${Game.TITLE_TIER_LABEL[Game.TITLE_TIER[t]]}）"
                else "当前称号：无（在「称号」页佩戴已解锁称号）"
            wornTv.setTextColor(if (t >= 0) titleTierColor(Game.TITLE_TIER[t]) else UiKit.textWeak)
        }
        refreshWorn()
        panel.addView(wornTv)
        // 分类筛选行：-1 全部 / 0..3 分类 / 4 称号
        val tabLabels = arrayOf("全部", "征程", "战斗", "收集", "挑战", "称号")
        var curTab = -1
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tabViews = ArrayList<TextView>()
        fun progressOf(id: Int): Pair<Int, Int>? = when (id) {
            Game.ACH_VETERAN -> achWinsTotal() to 3
            Game.ACH_TRIAL1 -> prefs.getInt("ach_trials_total", 0) to 1
            Game.ACH_TRIAL5 -> prefs.getInt("ach_trials_total", 0) to 5
            Game.ACH_KILLS1000 -> prefs.getInt("ach_kills_total", 0) to 1000
            Game.ACH_FATE_WHEEL -> prefs.getInt("ach_events_total", 0) to 10
            Game.ACH_ALLCHAR -> Integer.bitCount(prefs.getInt("ach_chars", 0)) to Game.CHAR_NAMES.size
            Game.ACH_CODEX -> codexCount(CODEX_MON_KEY, Game.MON_NAMES.size) to Game.MON_NAMES.size
            Game.ACH_NPC_ALL -> listOf("smith", "veteran", "imp", "watcher")
                .count { prefs.getBoolean("npc_met_$it", false) } to 4
            Game.ACH_NPC_ALL6 -> listOf("smith", "veteran", "imp", "watcher", "herbalist", "storyteller")
                .count { prefs.getBoolean("npc_met_$it", false) } to 6
            Game.ACH_GROWTH -> metaLevels().sum() to 15
            Game.ACH_NG1 -> ngMaxUnlocked() to 2   // v4.72：NG 进度提示（解锁 NG+2 即已通关 NG+1）
            Game.ACH_NG3 -> ngMaxUnlocked() to 4   // 解锁 NG+4 即已通关 NG+3
            Game.ACH_GACHA10 -> game.gachaPulls to 10
            Game.ACH_MERC_CROSS -> (if (game.mercCrossed) 1 else 0) to 1
            Game.ACH_FACTOR3 -> Integer.bitCount(game.factorMask) to 3
            else -> null
        }
        fun achCard(id: Int): LinearLayout {
            val date = achDate(id); val unlocked = date != null
            val card = UiKit.listCard(this,
                accent = if (unlocked) UiKit.gold else null, disabled = !unlocked)
            val titleId = Game.TITLE_ACH.indexOf(id)
            card.addView(TextView(this).apply {
                text = "${if (unlocked) "✔" else "🔒"} ${Game.ACH_NAMES[id]}" +
                    " · ${Game.ACH_CAT_NAMES[Game.ACH_CAT[id]]}" +
                    (if (titleId >= 0) " · 称号「${Game.TITLE_NAMES[titleId]}」" else "") +
                    if (unlocked) " · $date 解锁" else " · 奖励 ${Game.achReward(id)} 残响"
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (unlocked) UiKit.gold else UiKit.textWeak)
            })
            card.addView(TextView(this).apply {
                val prog = if (!unlocked) progressOf(id) else null
                text = Game.ACH_DESC[id] +
                    if (prog != null) "（进度 ${minOf(prog.first, prog.second)}/${prog.second}）" else ""
                textSize = UiKit.textSmall
                setTextColor(if (unlocked) UiKit.textSub else UiKit.textWeak)
                setPadding(0, dp(2), 0, 0)
            })
            if (!unlocked) progressOf(id)?.let { (cur, tgt) ->
                if (tgt > 0) card.addView(UiKit.progressBar(this@MainActivity,
                    (cur.toFloat() / tgt).coerceIn(0f, 1f)).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(5)).apply { topMargin = dp(4) }
                })
            }
            return card
        }
        fun renderList() {
            listBox.removeAllViews()
            if (curTab == 4) {
                // 称号页：点已解锁卡佩戴/卸下（整卡热区，minHeight 48dp）
                for (tid in Game.TITLE_NAMES.indices) {
                    val unlocked = Game.titleUnlocked(tid, mask, unlockedCount)
                    val wearing = wornTitle() == tid
                    val card = UiKit.listCard(this,
                        accent = if (wearing) UiKit.gold else if (unlocked) titleTierColor(Game.TITLE_TIER[tid]) else null,
                        selected = wearing, disabled = !unlocked)
                    card.minimumHeight = dp(48)
                    card.addView(TextView(this).apply {
                        text = "${"◆".repeat(Game.TITLE_TIER[tid] + 1)} ${Game.TITLE_NAMES[tid]}" +
                            "（${Game.TITLE_TIER_LABEL[Game.TITLE_TIER[tid]]}）" +
                            when { wearing -> " · 佩戴中 ✔（再点卸下）"
                                unlocked -> " · 点按佩戴"
                                else -> " · 🔒 未解锁" }
                        textSize = UiKit.textBody
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(if (unlocked) titleTierColor(Game.TITLE_TIER[tid]) else UiKit.textWeak)
                    })
                    card.addView(TextView(this).apply {
                        text = "来源：${Game.titleSourceText(tid)} · 纯展示，无数值加成"
                        textSize = UiKit.textSmall
                        setTextColor(if (unlocked) UiKit.textSub else UiKit.textWeak)
                        setPadding(0, dp(2), 0, 0)
                    })
                    if (unlocked) {
                        card.isClickable = true; card.isFocusable = true
                        card.setOnClickListener {
                            if (wearTitle(tid)) {
                                Sfx.play("click"); refreshWorn(); renderList()
                                Toast.makeText(this,
                                    if (wornTitle() == tid) "已佩戴称号「${Game.TITLE_NAMES[tid]}」"
                                    else "已卸下称号", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    listBox.addView(card)
                }
            } else {
                for (id in Game.ACH_NAMES.indices) {
                    if (curTab >= 0 && Game.ACH_CAT[id] != curTab) continue
                    listBox.addView(achCard(id))
                }
            }
        }
        fun renderTabs() {
            for (i in tabViews.indices) {
                val sel = (i - 1) == curTab || (i == 5 && curTab == 4)
                tabViews[i].background = UiKit.cardBg(this, sel)
                tabViews[i].setTextColor(if (sel) UiKit.gold else UiKit.textMain)
                tabViews[i].typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(6))
        }
        for (i in tabLabels.indices) {
            val tv = TextView(this).apply {
                text = tabLabels[i]
                textSize = UiKit.textBody
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(2), dp(10), dp(2), dp(10))
                layoutParams = LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (i > 0) leftMargin = dp(4) }
                isClickable = true; isFocusable = true
                setOnClickListener {
                    curTab = if (i == 0) -1 else if (i == 5) 4 else i - 1
                    Sfx.play("click"); renderTabs(); renderList()
                }
            }
            tabViews.add(tv); tabRow.addView(tv)
        }
        panel.addView(tabRow)
        panel.addView(UiKit.listScroll(this, listBox))
        renderTabs(); renderList()
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("完成", primary = true) { dialogRef[0]?.dismiss() })
        val d = panelDialog(panel)
        dialogRef[0] = d
        d.show()
    }

    // ---------------- v3.1 图鉴面板 ----------------

    /**
     * 图鉴：开始画面入口。顶部总完成度 + 四页签（怪物/武器/套装/改装），列表滚动。
     * 未解锁条目显「？？？」+ 剪影 + 解锁条件；已解锁显全信息。收集状态读 prefs codex_*。
     */
    private fun openCodexPanel() {
        if (!canShowDialog()) return
        // v4.8：本局已持有天赋顺带补记图鉴（更新前领悟的存量天赋不漏记）
        for (id in game.talents) codexTalentMark(id)
        val panel = dialogPanel()
        val (got, total) = codexTotals()
        val pct = if (total == 0) 0 else got * 100 / total
        panel.addView(dialogTitle("📖 图鉴 · $pct%"))  // v4.33：计数只在进度条行，标题不再重复 got/total
        // v4.1：收集进度条（PokeCatch 章节卡式细条：金填充 + 右侧计数）
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(2))
            addView(UiKit.progressBar(this@MainActivity, if (total == 0) 0f else got.toFloat() / total).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(7), 1f)
            })
            addView(TextView(this@MainActivity).apply {
                text = " 已收集 $got/$total"
                textSize = UiKit.textSmall
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.gold)
            })
        })
        // v4.46：收集奖励行——档位进度文案 + 可领时领取钮（热区 ≥48dp 由
        // dialogJellyButton 统一保证）；领取后就地刷新文案与按钮态，不关面板
        val rewardBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(2))
        }
        fun renderCodexReward() {
            rewardBox.removeAllViews()
            val claimable = CodexLogic.rewardForMask(codexClaimableMask())
            val bonusPct = CodexLogic.shardBonusPct(codexClaimMask())
            val toNext = CodexLogic.toNextTier(got, total)
            val tierIdx = CodexLogic.tiersReached(got, total)
            rewardBox.addView(TextView(this).apply {
                // v4.46 修复轮：奖励行瘦身（评审团：顶部文案偏密）+ 终身封顶明示
                text = "🎁 收集奖励 25/50/75/100%：+15/30/60/120，单类集齐 +20（终身封顶 325）" +
                    (if (bonusPct > 0) "；结算残响 +$bonusPct%" else "") +
                    (if (toNext > 0) "；距 ${CodexLogic.TIER_PCTS[tierIdx]}% 还差 $toNext 项" else "；已满档")
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
            })
            if (claimable > 0) {
                // v4.46 修复轮：领取前明细预览（老玩家多档补领一次看清账目）
                rewardBox.addView(TextView(this).apply {
                    text = "待领明细：" + CodexLogic.claimBreakdownText(
                        codexClaimableMask(), arrayOf("怪物", "武器", "套装", "改装", "天赋"))
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.gold)
                    setPadding(0, dp(2), 0, 0)
                })
                rewardBox.addView(dialogJellyButton("领取图鉴奖励 +$claimable 残响", primary = true) {
                    val gotReward = claimCodexRewards()
                    if (gotReward > 0) {
                        Sfx.play("coin")
                        Toast.makeText(this, "📖 图鉴奖励 +$gotReward 残响（余额 ${metaShards()}）",
                            Toast.LENGTH_LONG).show()
                    }
                    renderCodexReward()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                })
            }
        }
        renderCodexReward()
        panel.addView(rewardBox)
        // v4.86：序章重看入口（按当前所选角色的第五幕；热区由 dialogJellyButton 保证 ≥48dp）
        val codexDialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("📖 重看序章（${Game.CHAR_NAMES[selectedChar]}篇）") {
            codexDialogRef[0]?.dismiss()
            showStoryPages(StoryLogic.pages(selectedChar)) {}   // v4.86 审查 P2-1：重看不落已看标记，防新玩家先翻图鉴封口主线首播
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(12)) }  // v4.33 末卡与完成钮留距（DeepSeek）
        val tabLabels = arrayOf(
            "怪物 ${codexCount(CODEX_MON_KEY, Game.MON_NAMES.size)}/${Game.MON_NAMES.size}",
            "武器 ${codexCount(CODEX_WP_KEY, Game.WP_NAMES.size)}/${Game.WP_NAMES.size}",
            "套装 ${codexCount(CODEX_SET_KEY, Game.SET_NAMES.size)}/${Game.SET_NAMES.size}",
            "改装 ${codexCount(CODEX_MOD_KEY, Game.MOD_NAMES.size)}/${Game.MOD_NAMES.size}",
            "天赋 ${codexTalentCount()}/${Game.TALENT_NAMES.size}",   // v4.8：图鉴第五页
            "词缀",   // v4.54：图鉴第六页（说明页不计收集总数，13 条常显）
            "故人志"  // v4.63：图鉴第七页（lore 页不计收集总数与奖励，同词缀页口径）
        )
        var curTab = 0
        val tabViews = ArrayList<TextView>()
        fun renderTabs() {
            for (i in tabViews.indices) {
                tabViews[i].background = UiKit.cardBg(this, i == curTab)
                tabViews[i].setTextColor(if (i == curTab) UiKit.gold else UiKit.textMain)
                tabViews[i].typeface = if (i == curTab) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        fun renderList() {
            listBox.removeAllViews()
            when (curTab) {
                0 -> buildMonsterCodex(listBox)
                1 -> buildWeaponCodex(listBox)
                2 -> buildSetCodex(listBox)
                3 -> buildModCodex(listBox)
                4 -> buildTalentCodex(listBox)
                5 -> buildAffixCodex(listBox)   // v4.54
                else -> buildLoreCodex(listBox)   // v4.63
            }
        }
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(4))
        }
        for (i in tabLabels.indices) {
            val tv = TextView(this).apply {
                text = tabLabels[i]
                textSize = UiKit.textSmall
                gravity = Gravity.CENTER
                minHeight = dp(UiKit.minHitDp)   // v4.17 页签热区 ≥48dp
                setPadding(dp(4), dp(7), dp(4), dp(7))
                // v4.63：7 页签改横向滚动 + 最小宽 76dp，热区高度 ≥48dp 不挤压
                minWidth = dp(76)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (i > 0) leftMargin = dp(6) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (curTab != i) {
                        curTab = i
                        Sfx.play("click")
                        renderTabs(); renderList()
                    }
                }
            }
            tabViews.add(tv)
            tabRow.addView(tv)
        }
        panel.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabRow)
        })
        listBox.setPadding(0, 0, 0, dp(36))   // v4.35 评审团：末卡不被完成钮/渐隐硬裁
        panel.addView(UiKit.listScroll(this, listBox, maxFrac = 0.50f))
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("完成", primary = true) { dialogRef[0]?.dismiss() })
        renderTabs(); renderList()
        val d = panelDialog(panel)
        dialogRef[0] = d
        codexDialogRef[0] = d   // v4.86：重看序章钮关面板用
        d.show()
    }

    /**
     * v4.1 图鉴条目卡（PokeCatch 式：圆角卡 + 语义色描边 + 标题行彩色小标签 + 正文）。
     * 已解锁按 accent 描边并挂 chips，未解锁灰描边 + 「？？？」。
     */
    /** v4.33：图鉴正文数值高亮（评审团：武器页正文密度高、数值需分组高亮）——
     *  数字/倍率/百分比段金色加粗，其余正文色不变。纯展示，不改文案。 */
    private fun highlightNums(text: String): CharSequence {
        val sp = android.text.SpannableString(text)
        val re = Regex("[×x]?\\d+(\\.\\d+)?%?|\\+\\d+%?")
        for (m in re.findAll(text)) {
            sp.setSpan(android.text.style.ForegroundColorSpan(UiKit.gold),
                m.range.first, m.range.last + 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(android.text.style.StyleSpan(Typeface.BOLD),
                m.range.first, m.range.last + 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sp
    }

    private fun codexTextBlock(list: LinearLayout, title: String, unlocked: Boolean, body: String, lockedHint: String,
                               accent: Int = UiKit.gold, chips: List<Pair<String, Int>> = emptyList(),
                               index: Int = -1, icon: View? = null) {
        val card = UiKit.listCard(this,
            accent = if (unlocked) accent else null, disabled = !unlocked)
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (unlocked && icon != null) titleRow.addView(icon.apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(8) } })
        titleRow.addView(TextView(this).apply {
            // v4.33：未收集卡带编号（图鉴补评 5/5 共识：剪影/编号），怪物页已有剪影
            text = if (unlocked) title
                   else if (index >= 0) "？？？ · No.${index + 1}" else "？？？"
            textSize = UiKit.textBody
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (unlocked) UiKit.gold else UiKit.textWeak)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (!unlocked) {
            titleRow.addView(UiKit.chipView(this@MainActivity, "未收集", UiKit.borderSoft, textColor = UiKit.textMain))
        }
        card.addView(titleRow)
        if (unlocked && chips.isNotEmpty()) {
            // v4.19：徽章独占一行（原与标题同行会把武器名挤折行）
            val chipRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, 0)
            }
            for ((chipText, chipColor) in chips) {
                chipRow.addView(UiKit.chipView(this@MainActivity, chipText, chipColor).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(5) }
                })
            }
            card.addView(chipRow)
        }
        card.addView(TextView(this).apply {
            text = if (unlocked) highlightNums(body) else lockedHint
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setLineSpacing(0f, 1.18f)  // v4.33：正文行距放宽降密度
            setPadding(0, dp(4), 0, 0)
        })
        list.addView(card)
    }

    private fun buildMonsterCodex(list: LinearLayout) {
        val portraits = UiKit.monsterPortraits(this)
        // v4.1：属性条归一基准 = 名册内最大值（生命 120 / 攻击 15，随名册自动算）
        val maxHp = Game.MON_BASE.maxOf { it[0] }.coerceAtLeast(1)
        val maxAtk = Game.MON_BASE.maxOf { it[1] }.coerceAtLeast(1)
        for (t in Game.MON_NAMES.indices) {
            val unlocked = codexHas(CODEX_MON_KEY, t)
            val isBoss = t == Game.M_OGRE || t == Game.M_DEMON || t == Game.M_ABYSS   // v3.24：图鉴 Boss 标记补深渊守望者
            val accent = if (unlocked) Game.MON_COLORS[t] else UiKit.strokeDark
            val card = UiKit.listCard(this,
                accent = if (unlocked) accent else null, disabled = !unlocked, horizontal = true)
            // 左：头像瓦片（同色描边小方卡，未解锁剪影）——PokeCatch「Found here」式瓦片
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = UiKit.strokeCardBg(this@MainActivity, accent, fill = UiKit.panelFillAlt, radiusDp = 4f) // v4.33 图鉴头像底提亮（GLM：深色怪图标近全黑）
                layoutParams = LinearLayout.LayoutParams(dp(58), dp(58)).apply { rightMargin = dp(10) }
            }
            val bmp = portraits.getOrNull(t)
            if (bmp != null) {
                tile.addView(ImageView(this).apply {
                    setImageBitmap(UiKit.nearest(if (unlocked) bmp else UiKit.silhouette(bmp), 3))
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                    adjustViewBounds = true
                })
            } else {
                tile.addView(TextView(this).apply {
                    text = if (unlocked) Game.MON_GLYPH[t] else "？"
                    textSize = UiKit.textTitle
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(if (unlocked) Game.MON_COLORS[t] else UiKit.trackDark)
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                })
            }
            card.addView(tile)
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            titleRow.addView(TextView(this).apply {
                text = if (unlocked) Game.MON_NAMES[t] else "？？？ · No.${t + 1}"  // v4.33 编号（剪影已有）
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (unlocked) UiKit.gold else UiKit.textMain)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (unlocked && isBoss) {
                titleRow.addView(UiKit.chipView(this@MainActivity, "BOSS", UiKit.hpRed, textColor = Color.WHITE))
            }
            if (!unlocked) {
                titleRow.addView(UiKit.chipView(this@MainActivity, "未遭遇", UiKit.borderSoft, textColor = UiKit.textMain))
            }
            col.addView(titleRow)
            if (unlocked) {
                // 属性条（第 1 层基准）：生命红条 / 攻击橙条，长度按名册最大值归一
                col.addView(UiKit.statRow(this, "生命", Game.MON_BASE[t][0].toString(),
                    Game.MON_BASE[t][0].toFloat() / maxHp, UiKit.hpRed))
                col.addView(UiKit.statRow(this, "攻击", Game.MON_BASE[t][1].toString(),
                    Game.MON_BASE[t][1].toFloat() / maxAtk, UiKit.treeBullet))
                col.addView(TextView(this).apply {
                    text = Game.MON_CODEX[t] + "（数值第 1 层基准，随层成长）"
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(3), 0, 0)
                })
            } else {
                col.addView(TextView(this).apply {
                    text = "在地牢中遭遇后解锁"
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(3), 0, 0)
                })
            }
            card.addView(col)
            list.addView(card)
        }
    }

    private fun buildWeaponCodex(list: LinearLayout) {
        for (t in Game.WP_NAMES.indices) {
            val unlocked = codexHas(CODEX_WP_KEY, t)
            val mul = Game.WP_DMG_MUL[t]
            val mulText = if (mul == mul.toInt().toFloat()) mul.toInt().toString() else mul.toString()
            // v3.11：曾进化过的武器在条目尾加觉醒小字（专属效果文与 Weapon.describe 共用 EVO_DESC）
            // v4.4：进化分支两形态都展示；已进化过标注，手持同型已进化武器时标当前形态
            val evoMark = if (unlocked) {
                val cur = if (game.weapon.type == t && game.weapon.evolved > 0)
                    "（当前手持：${if (game.weapon.evolved == 1) "觉醒" else "狂怒"}形态）" else ""
                val done = if (codexHas(CODEX_EVO_KEY, t)) "✨ 已进化过$cur\n" else ""
                "\n${done}进化二选一（伤害 +25% · 出手更快）：\n· 觉醒：${Game.EVO_DESC[t]}\n· 狂怒：${Game.EVO_B_DESC[t]}" +
                    "\n升华二选一（进化后强化 +${Game.EVO2_ENHANCE_REQ} · ${Game.EVO2_PRICE} 金币，不可逆）：\n· 专精：${Game.evo2Desc(1)}\n· 共鸣：${Game.evo2Desc(2)}"
            } else ""
            val wpChips = mutableListOf("威力 ×$mulText" to UiKit.gold,
                "${Game.CHAR_NAMES[Game.WP_OWNER[t]]}专属" to UiKit.treeElem)   // v4.80
            if (unlocked && codexHas(CODEX_EVO_KEY, t)) wpChips.add("✨已觉醒" to UiKit.treeElem)
            // v4.13：熟练行（等级/累计击杀/进度/伤害加成）+ Lv≥1 时加熟练 chip
            val masteryMark = if (unlocked) "\n${game.masteryLine(t)}" else ""
            if (unlocked && game.masteryLv(t) > 0)
                wpChips.add("🎖熟练 Lv.${game.masteryLv(t)}" to UiKit.gold)
            codexTextBlock(list, Game.WP_NAMES[t], unlocked,
                "${Game.WP_CODEX[t]}\n专属：${Game.CHAR_NAMES[Game.WP_OWNER[t]]}·${Game.SIG_NAMES[Game.WP_OWNER[t]]}（每${Game.SIG_EVERY[Game.WP_OWNER[t]]}次命中${Game.SIG_DESC[Game.WP_OWNER[t]]}）；作副武器被动：${Game.subPassiveText(t)}$evoMark$masteryMark", "曾装备这件武器后解锁",
                accent = UiKit.gold, chips = wpChips, index = t, icon = itemIconView(Weapon(t, 3, 50), null))
        }
    }

    private fun buildSetCodex(list: LinearLayout) {
        for (s in Game.SET_NAMES.indices) {
            val unlocked = codexHas(CODEX_SET_KEY, s)
            codexTextBlock(list, "${Game.SET_NAMES[s]}套装", unlocked,
                Game.SET_CODEX[s], "曾穿戴该套装任意一件防具后解锁（2 件另激活宠物羁绊、4 件不叠加，详见局外成长宠物区）",
                accent = UiKit.enBlue, chips = listOf("套装" to UiKit.enBlue), index = s,
                icon = itemIconView(null, ArmorPiece(1, 4, 20, 5, setId = s)))
        }
    }

    private fun buildModCodex(list: LinearLayout) {
        for (m in Game.MOD_NAMES.indices) {
            val unlocked = codexHas(CODEX_MOD_KEY, m)
            codexTextBlock(list, "🔧 ${Game.MOD_NAMES[m]}", unlocked,
                Game.MOD_DESC[m], "曾获得该改装件后解锁",
                accent = UiKit.upGreen, chips = listOf("改装件" to UiKit.upGreen), index = m)
        }
    }

    /**
     * v4.8 图鉴天赋页：36 条（通用 24 + 角色专属 12），领悟即解锁。
     * 专属条目未解锁也显示所属角色（条目可见、名称仍「？？？」），
     * 引导玩家换角色收集；已解锁挂流派/专属 chips 与叠层上限。
     */
    private fun buildTalentCodex(list: LinearLayout) {
        for (id in Game.TALENT_NAMES.indices) {
            val unlocked = codexTalentHas(id)
            val charId = Game.TALENT_CHAR[id]
            val accent = when (Game.TALENT_TREE[id]) {
                0 -> UiKit.treeBullet
                1 -> UiKit.treeElem
                3 -> UiKit.treeExclusive
                else -> UiKit.treeGeneral
            }
            val tag = if (charId >= 0) "${Game.CHAR_NAMES[charId]}专属"
                else Game.TALENT_TREE_NAMES[Game.TALENT_TREE[id]]
            codexTextBlock(list, "⭐ ${Game.TALENT_NAMES[id]}", unlocked,
                "${Game.TALENT_DESC[id]}（上限 ${Game.TALENT_MAX[id]} 层）",
                if (charId >= 0) "${Game.CHAR_NAMES[charId]}专属天赋——用${Game.CHAR_NAMES[charId]}升级领悟后解锁"
                else "升级三选一领悟后解锁",
                accent = accent, chips = listOf(tag to accent), index = id)
        }
    }

    /**
     * v4.54 图鉴词缀页：精英词缀 13 条效果说明（此前只有头顶金字名签、无说明，
     * 玩家见「复生/传送」不知效果）。说明页常显不解锁、不计入收集总数 78 与
     * 奖励口径；文案唯一源 Game.AFX_DESC 与实现逐值一致。页签热区 ≥48dp
     * 由 tabRow minHeight 统一保证。
     */
    private fun buildAffixCodex(list: LinearLayout) {
        list.addView(TextView(this).apply {
            text = "精英怪头顶金字即词缀名；普通难度起新词缀「汲能/重甲」入池（简单档不出）。"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(0, dp(2), 0, dp(6))
        })
        for (id in Game.AFX_NAMES.indices) {
            codexTextBlock(list, "✦ ${Game.AFX_NAMES[id]}", true,
                Game.AFX_DESC[id], "",
                accent = UiKit.gold,
                chips = listOf((if (id >= Game.AFX_DRAIN) "v4.54 新" else "精英词缀") to UiKit.gold),
                index = id)
        }
    }

    /**
     * v4.63 图鉴故人志页：世界观与故人小传 16 条。解锁口径 = prefs npc_met_* /
     * lore_mask（说书人残卷）/ 成就 / 怪物图鉴遭遇；不计入收集总数与奖励
     * （同词缀页口径，老玩家完成度不倒退）。文案唯一源 StoryText.LORE_*。
     */
    private fun buildLoreCodex(list: LinearLayout) {
        list.addView(TextView(this).apply {
            text = "地牢里的人和事。与故人相遇、听陆九章讲书、走到更深处，条目会逐页亮起（不计收集奖励）。"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(0, dp(2), 0, dp(6))
        })
        val loreMask = prefs.getInt("lore_mask", 0)
        fun met(key: String) = prefs.getBoolean("npc_met_$key", false)
        val unlocked = booleanArrayOf(
            true,                                   // 临渊城与废井
            met("smith"),                           // 三十年前的封印
            achDate(Game.ACH_FLOOR20) != null,      // 团长霍恩
            met("smith"), met("veteran"), met("imp"), met("watcher"),
            met("herbalist"), met("storyteller"),
            codexHas(CODEX_MON_KEY, Game.M_OGRE),
            codexHas(CODEX_MON_KEY, Game.M_ABYSS),
            loreMask and 1 != 0, loreMask and 2 != 0, loreMask and 4 != 0,
            achDate(Game.ACH_VICTORY) != null,
            achDate(Game.ACH_ENDLESS30) != null)
        for (id in StoryText.LORE_TITLES.indices) {
            codexTextBlock(list, "📜 ${StoryText.LORE_TITLES[id]}", unlocked[id],
                StoryText.LORE_BODIES[id], StoryText.LORE_HINTS[id],
                accent = UiKit.gold,
                chips = listOf("故人志" to UiKit.gold),
                index = id)
        }
    }

    // ---------------- v3.4 战绩面板 ----------------

    /**
     * 战绩：开始画面入口（档案行三等分之一）。两分区——「生涯总览」（终身累计，
     * 数字千分位）与「各模式最佳」（读现行纪录键，无记录显「—」）。数据组装与口径
     * 全在 Game.assembleCareer 纯函数层，本函数只负责现读 prefs 并渲染。
     * 口径标注：总对局/总下楼层/总赚金/总残响/死亡次数自 v3.4 起统计（无历史数据）；
     * 总击杀/通关/试炼/事件/各模式最佳含此前版本的真实历史（播种口径见 seedStatsIfNeeded）。
     */
    private fun openStatsPanel() {
        if (!canShowDialog()) return
        seedStatsIfNeeded()   // 兜底：万一开始画面流程没跑过，打开战绩页时也先对齐播种
        val view = Game.assembleCareer(careerInput())
        val panel = dialogPanel()
        panel.addView(dialogTitle("📊 战绩"))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun sectionHeader(label: String) {
            list.addView(UiKit.sectionHeader(this, label))
        }
        fun noteLine(label: String) {
            list.addView(TextView(this).apply {
                text = label
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, 0, 0, dp(4))
            })
        }
        val overviewCard = UiKit.listCard(this)
        fun statRow(label: String, value: String) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(3), 0, dp(3))
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = UiKit.textBody
                setTextColor(UiKit.textMain)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(this).apply {
                text = value
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.gold)
                gravity = Gravity.END
            })
            overviewCard.addView(row)
        }
        sectionHeader("生涯总览")
        noteLine("总对局 / 总下楼层 / 总赚金 / 总残响 / 死亡次数自 v3.4 起统计；其余含历史累计。")
        for ((label, value) in view.overview) statRow(label, value)
        list.addView(overviewCard)
        sectionHeader("各模式最佳")
        noteLine("主线按难度分列；「—」表示该模式还没有纪录。")
        for ((label, line) in view.modeLines) {
            val card = UiKit.listCard(this)
            card.addView(TextView(this).apply {
                text = label
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.textMain)
            })
            card.addView(TextView(this).apply {
                text = line
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, dp(2), 0, 0)
            })
            list.addView(card)
        }
        // v4.49：职业存活矩阵（自 v4.49 起分角色聚合，旧局无分角色数据不追溯；
        // 种子局不计；<3 局标样本少——先攒样本再谈职业平衡，不凭空调数值）
        sectionHeader("职业存活矩阵")
        noteLine("自 v4.49 起统计（种子局不计；各模式/难度混合口径，补给局单独打标）；样本少时别急着判强弱，每角色≥10局标「可评估」再谈平衡。")
        val matrixCard = UiKit.listCard(this)
        for (ch in Game.CHAR_NAMES.indices) {
            matrixCard.addView(TextView(this).apply {
                text = RetentionLogic.matrixLine(ch, RetentionLogic.decode(
                    prefs.getString(RetentionLogic.statKey(ch), null)))
                textSize = UiKit.textBody
                setTextColor(UiKit.textMain)
                setPadding(0, dp(3), 0, dp(3))
            })
        }
        list.addView(matrixCard)
        panel.addView(UiKit.listScroll(this, list))
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("完成", primary = true) { dialogRef[0]?.dismiss() })
        val d = panelDialog(panel)
        dialogRef[0] = d
        d.show()
    }

    // ---------------- v3.22 名人堂面板 ----------------

    /**
     * 名人堂：开始画面入口（档案行四等分之一）。只收「最佳单局」五榜（与战绩页的
     * 生涯累计/分难度纪录分工不同，不重复展示）：主线最深层（总榜）/ 无尽最深层 /
     * 连战最高轮 / 单局击杀最高 / 单局残响最高，每条带达成角色、日期与种子局标注。
     * 数据自 v3.22 起记（旧版本纪录无日期/角色可溯，不追溯播种）；主线最快通关用时
     * 因现行无局内计时数据未设此榜。空榜显占位文案。
     */
    private fun openHallOfFamePanel() {
        if (!canShowDialog()) return
        val panel = dialogPanel()
        panel.addView(dialogTitle("🏆 名人堂"))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(TextView(this).apply {
            text = "只记最佳单局 · 自 v3.22 起记录（旧纪录无日期可溯，不追溯）"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(0, 0, 0, dp(4))
        })
        var any = false
        fun valueText(idx: Int, v: Int): String = when (idx) {
            0, 1, 5, 6 -> "第 ${Game.fmtNum(v)} 层"   // v4.9：远征/周挑战榜同显层数（旧版远征误显残响一并修正）
            2 -> "第 ${Game.fmtNum(v)} 轮"
            7 -> "第 ${Game.fmtNum(v)} 波"   // v4.88 竞技场榜
            3 -> "${Game.fmtNum(v)} 杀"
            else -> "${Game.fmtNum(v)} 残响"
        }
        for (idx in Game.HOF_KEYS.indices) {
            val e = Game.hofDecode(prefs.getString(Game.HOF_KEYS[idx], null))
            val card = UiKit.listCard(this,
                accent = if (e != null) UiKit.gold else null, disabled = e == null)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(TextView(this).apply {
                text = Game.HOF_LABELS[idx]
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.textMain)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(this).apply {
                text = if (e != null) valueText(idx, e.value) else "—"
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.gold)
                gravity = Gravity.END
            })
            card.addView(row)
            if (e != null) {
                any = true
                card.addView(TextView(this).apply {
                    text = "${Game.CHAR_NAMES[e.char]} · ${e.date}" +
                        (if (e.seeded) " · 种子局" else "") +
                        (if (e.contract in Game.CONTRACT_NAMES.indices) " · 契约：${Game.CONTRACT_NAMES[e.contract]}" else "")
                    textSize = UiKit.textSmall
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            list.addView(card)
        }
        if (!any) {
            list.addView(TextView(this).apply {
                text = "暂无纪录——打一局，来留名。"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                gravity = Gravity.CENTER
                setPadding(0, dp(14), 0, dp(6))
            })
        }
        // v4.87：无尽爬塔榜（本地 Top10 历史最佳局次，与上方单条最佳榜分工：
        // 上方记单值纪录，此处记整局名次；自 v4.87 起记录，不追溯旧局）
        list.addView(TextView(this).apply {
            text = "🏔 无尽爬塔榜（Top${TowerLogic.BOARD_MAX} · 自 v4.87 起记录）"
            textSize = UiKit.textBody
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.gold)
            setPadding(0, dp(12), 0, dp(4))
        })
        val towerBoard = TowerLogic.decodeBoard(prefs.getString(TowerLogic.BOARD_KEY, null))
        if (towerBoard.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "暂无爬塔纪录——打一局无尽，来留名。"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(6))
            })
        } else {
            towerBoard.forEachIndexed { i, e ->
                val card = UiKit.listCard(this, accent = if (i == 0) UiKit.gold else null)
                card.addView(TextView(this).apply {
                    text = TowerLogic.entryLine(i + 1, e)
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textMain)
                })
                list.addView(card)
            }
        }
        // v4.88：竞技场榜（本地 Top10，与爬塔榜同口径，自本版起记录）
        list.addView(TextView(this).apply {
            text = "⚔ 竞技场榜（Top${ArenaLogic.BOARD_MAX} · 自 v4.88 起记录）"
            textSize = UiKit.textBody
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.gold)
            setPadding(0, dp(12), 0, dp(4))
        })
        val arenaBoard = ArenaLogic.decodeBoard(prefs.getString(ArenaLogic.BOARD_KEY, null))
        if (arenaBoard.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "暂无竞技场纪录——打一局竞技场，来留名。"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(6))
            })
        } else {
            arenaBoard.forEachIndexed { i, e ->
                val card = UiKit.listCard(this, accent = if (i == 0) UiKit.gold else null)
                card.addView(TextView(this).apply {
                    text = ArenaLogic.entryLine(i + 1, e)
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textMain)
                })
                list.addView(card)
            }
        }
        panel.addView(UiKit.listScroll(this, list))
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("完成", primary = true) { dialogRef[0]?.dismiss() })
        val d = panelDialog(panel)
        dialogRef[0] = d
        d.show()
    }

    // ---------------- v1.10.0 设置面板（音效/音乐 + 按键透明度·大小·位置） ----------------

    private class SliderRow(val root: LinearLayout, val setValue: (Int) -> Unit)

    /** 设置面板滑杆行：标签（含当前值）+ 金色 SeekBar；拖动即生效并回调写 prefs。 */
    private fun sliderRow(
        label: String, min: Int, max: Int, initial: Int,
        fmt: (Int) -> String, onChange: (Int) -> Unit
    ): SliderRow {
        val valueTv = TextView(this).apply {
            textSize = UiKit.textBody
            setTextColor(UiKit.textMain)
        }
        val bar = SeekBar(this).apply {
            this.max = max - min
            progressTintList = ColorStateList.valueOf(UiKit.gold)
            thumbTintList = ColorStateList.valueOf(UiKit.gold)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fun render(v: Int) { valueTv.text = "${label}：${fmt(v)}" }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = min + progress
                render(v)
                onChange(v)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { }
            override fun onStopTrackingTouch(sb: SeekBar?) { }
        })
        bar.progress = (initial - min).coerceIn(0, max - min)  // 触发一次回调，值与现状一致无副作用
        render(initial)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
            addView(valueTv)
            addView(bar)
        }
        return SliderRow(root) { v -> bar.progress = (v - min).coerceIn(0, max - min) }
    }

    /**
     * 设置面板：开始画面与暂停菜单共用。音效/音乐与暂停菜单快捷开关共用 Sfx 同一份
     * prefs（改哪边都同步）；按键三项写 ControlSettings（不入游戏存档）。
     * fromPause=true 时关闭后回暂停菜单；进入位置编辑模式时不回（编辑退出时另行回到本面板）。
     */
    private fun openSettings(fromPause: Boolean) {
        if (!canShowDialog()) return
        if (settingsDialog?.isShowing == true) return
        if (inGame) game.paused = true
        ControlSettings.ensureLoaded(this)
        val panel = dialogPanel()
        panel.addView(dialogTitle("设置"))
        val dialogRef = arrayOfNulls<Dialog>(1)
        var enteringEdit = false
        var reopenSettings = false  // v4.47 修复轮：字号切档自动重开面板热刷新

        // 音效 / 音乐：原地切换并刷新文案，不重开面板
        val sfxBtnRef = arrayOfNulls<Button>(1)
        val sfxBtn = dialogJellyButton(if (Sfx.sfxEnabled) "音效：开" else "音效：关") {
            Sfx.setSfxEnabled(this, !Sfx.sfxEnabled)
            sfxBtnRef[0]?.text = if (Sfx.sfxEnabled) "音效：开" else "音效：关"
        }
        sfxBtnRef[0] = sfxBtn
        panel.addView(sfxBtn)
        val musicBtnRef = arrayOfNulls<Button>(1)
        val musicBtn = dialogJellyButton(if (Sfx.musicEnabled) "音乐：开" else "音乐：关") {
            Sfx.setMusicEnabled(this, !Sfx.musicEnabled)
            musicBtnRef[0]?.text = if (Sfx.musicEnabled) "音乐：开" else "音乐：关"
        }
        musicBtnRef[0] = musicBtn
        panel.addView(musicBtn)

        // v3.20：减震开关（震幅 ×0.35）与色盲友好配色（稀有度备用色板，切换即全局生效）
        val shakeBtnRef = arrayOfNulls<Button>(1)
        val shakeBtn = dialogJellyButton(if (ControlSettings.reduceShake) "减震：开" else "减震：关") {
            ControlSettings.setReduceShake(this, !ControlSettings.reduceShake)
            shakeBtnRef[0]?.text = if (ControlSettings.reduceShake) "减震：开" else "减震：关"
        }
        shakeBtnRef[0] = shakeBtn
        panel.addView(shakeBtn)
        val cbBtnRef = arrayOfNulls<Button>(1)
        val cbBtn = dialogJellyButton(if (ControlSettings.cbPalette) "色盲友好配色：开" else "色盲友好配色：关") {
            ControlSettings.setCbPalette(this, !ControlSettings.cbPalette)
            Game.applyRarityPalette(ControlSettings.cbPalette)
            cbBtnRef[0]?.text = if (ControlSettings.cbPalette) "色盲友好配色：开" else "色盲友好配色：关"
        }
        cbBtnRef[0] = cbBtn
        panel.addView(cbBtn)
        // v4.7：打击感开关（顿帧 + 受伤震屏分级；关 = 无顿帧、震屏回固定值）
        val feelBtnRef = arrayOfNulls<Button>(1)
        val feelBtn = dialogJellyButton(if (ControlSettings.hitFeel) "打击感（顿帧/震屏分级）：开" else "打击感（顿帧/震屏分级）：关") {
            ControlSettings.setHitFeel(this, !ControlSettings.hitFeel)
            game.feelFxOn = ControlSettings.hitFeel
            feelBtnRef[0]?.text = if (ControlSettings.hitFeel) "打击感（顿帧/震屏分级）：开" else "打击感（顿帧/震屏分级）：关"
        }
        feelBtnRef[0] = feelBtn
        panel.addView(feelBtn)
        // v4.73：皮肤光环开关（纯渲染，关掉脚下主色椭圆环，染色本体保留）
        val auraBtnRef = arrayOfNulls<Button>(1)
        val auraBtn = dialogJellyButton(if (ControlSettings.skinAura) "皮肤光环：开" else "皮肤光环：关") {
            ControlSettings.setSkinAura(this, !ControlSettings.skinAura)
            auraBtnRef[0]?.text = if (ControlSettings.skinAura) "皮肤光环：开" else "皮肤光环：关"
        }
        auraBtnRef[0] = auraBtn
        panel.addView(auraBtn)
        // v4.12：性能档位（自动=帧率监测升降档；手动三档只压表现层上限，见 Perf）
        val perfBtnRef = arrayOfNulls<Button>(1)
        fun perfLabel() = "性能档位：${Perf.MODE_NAMES[ControlSettings.perfMode]}" +
            if (ControlSettings.perfMode == 0) "（当前 ${Perf.TIER_NAMES[game.perfTier]}）" else ""
        val perfBtn = dialogJellyButton(perfLabel()) {
            ControlSettings.setPerfMode(this, (ControlSettings.perfMode + 1) % 4)
            perfBtnRef[0]?.text = perfLabel()
        }
        perfBtnRef[0] = perfBtn
        panel.addView(perfBtn)
        // v4.20：界面动效开关（面板过渡/draft 错峰/评级揭晓；省电档自动减动效）
        val animBtnRef = arrayOfNulls<Button>(1)
        fun animLabel() = if (ControlSettings.uiAnim)
            "界面动效：开" + if (game.perfTier >= Perf.TIER_SAVER) "（省电档自动减动效）" else ""
            else "界面动效：关"
        val animBtn = dialogJellyButton(animLabel()) {
            ControlSettings.setUiAnim(this, !ControlSettings.uiAnim)
            animBtnRef[0]?.text = animLabel()
        }
        animBtnRef[0] = animBtn
        panel.addView(animBtn)
        // v4.30：新手引导开关（降级开关；重新打开清完成位，下局首层重看）
        val guideBtnRef = arrayOfNulls<Button>(1)
        fun guideLabel() = if (ControlSettings.guideOn) "新手引导（首层操作提示）：开"
            else "新手引导（首层操作提示）：关"
        val guideBtn = dialogJellyButton(guideLabel()) {
            ControlSettings.setGuideOn(this, !ControlSettings.guideOn)
            gameView.guideEnabled = ControlSettings.guideOn
            gameView.guideMask = ControlSettings.guideMask
            guideBtnRef[0]?.text = guideLabel()
        }
        guideBtnRef[0] = guideBtn
        panel.addView(guideBtn)
        // v4.42 输入可信度：摇杆死区三档（默认标准14%=旧固定值）+ 触控自检透视
        val dzBtnRef = arrayOfNulls<Button>(1)
        fun dzLabel() = "摇杆死区：${InputLogic.DZ_NAMES[ControlSettings.joyDzTier]}（点按切换）"
        val dzBtn = dialogJellyButton(dzLabel()) {
            ControlSettings.setJoyDzTier(this, (ControlSettings.joyDzTier + 1) % 3)
            dzBtnRef[0]?.text = dzLabel()
            controlsView.invalidate()
        }
        dzBtnRef[0] = dzBtn
        panel.addView(dzBtn)
        val diagBtnRef = arrayOfNulls<Button>(1)
        fun diagLabel() = if (ControlSettings.inputDiag)
            "触控自检（热区透视）：开" else "触控自检（热区透视）：关"
        val diagBtn = dialogJellyButton(diagLabel()) {
            ControlSettings.setInputDiag(this, !ControlSettings.inputDiag)
            // v4.42修复轮: 计数常驻累积, 开关透视不清零
            diagBtnRef[0]?.text = diagLabel()
            controlsView.invalidate()
        }
        diagBtnRef[0] = diagBtn
        panel.addView(diagBtn)
        // v4.43：局内目标提示开关（目标条常驻一行；首次系统提示随新手引导开关）
        val objBtnRef = arrayOfNulls<Button>(1)
        fun objLabel() = if (ControlSettings.objectiveOn)
            "局内目标提示（目标条）：开" else "局内目标提示（目标条）：关"
        val objBtn = dialogJellyButton(objLabel()) {
            ControlSettings.setObjectiveOn(this, !ControlSettings.objectiveOn)
            gameView.objectiveEnabled = ControlSettings.objectiveOn
            objBtnRef[0]?.text = objLabel()
            gameView.invalidate()
        }
        objBtnRef[0] = objBtn
        panel.addView(objBtn)
        // v4.47 无障碍三件套：字号三档 / 震动三档（新增，默认轻）/ 减少闪烁
        val fontBtnRef = arrayOfNulls<Button>(1)
        fun fontLabel() = "字号（界面文本）：${A11yLogic.FONT_NAMES[ControlSettings.fontTier]}（点按切换）"
        val fontBtn = dialogJellyButton(fontLabel()) {
            ControlSettings.setFontTier(this, (ControlSettings.fontTier + 1) % 3)
            fontBtnRef[0]?.text = fontLabel()
            // v4.47 修复轮（首评共识）：自动重开设置面板热刷新字号，免手动两步
            reopenSettings = true
            dialogRef[0]?.dismiss()
        }
        fontBtnRef[0] = fontBtn
        panel.addView(fontBtn)
        val hapBtnRef = arrayOfNulls<Button>(1)
        fun hapLabel() = "震动反馈（受击/暴击/Boss）：${A11yLogic.HAPTIC_NAMES[ControlSettings.hapticTier]}（点按切换）"
        val hapBtn = dialogJellyButton(hapLabel()) {
            ControlSettings.setHapticTier(this, (ControlSettings.hapticTier + 1) % 3)
            hapBtnRef[0]?.text = hapLabel()
            if (ControlSettings.hapticTier > 0) {  // 切档即试震一次，所见即所得
                game.pulseHaptic(A11yLogic.HAPTIC_HURT); lastHapticMs = 0L; consumeHaptic()
            }
        }
        hapBtnRef[0] = hapBtn
        panel.addView(hapBtn)
        val flashBtnRef = arrayOfNulls<Button>(1)
        fun flashLabel() = if (ControlSettings.reduceFlash)
            "减少闪烁（红闪/闪白/低血脉动）：开" else "减少闪烁（红闪/闪白/低血脉动）：关"
        val flashBtn = dialogJellyButton(flashLabel()) {
            ControlSettings.setReduceFlash(this, !ControlSettings.reduceFlash)
            flashBtnRef[0]?.text = flashLabel()
            gameView.invalidate()
        }
        flashBtnRef[0] = flashBtn
        panel.addView(flashBtn)
        // v4.50 商店就绪穿插：自动检查更新开关（默认开；关后启动不查，手动检查更新恒可查）
        // v4.75：商店版无自更新，设置页不挂此开关（整段仅 direct 渠道执行）
        if (!BuildChannel.STORE_BUILD) {
        val updBtnRef = arrayOfNulls<Button>(1)
        fun updLabel() = if (Updater.autoCheckOn(this))
            "自动检查更新（启动时）：开" else "自动检查更新（启动时）：关（手动检查仍可查）"
        val updBtn = dialogJellyButton(updLabel()) {
            Updater.setAutoCheck(this, !Updater.autoCheckOn(this))
            updBtnRef[0]?.text = updLabel()
            if (!Updater.autoCheckOn(this)) Toast.makeText(this,
                "已关闭自动检查；主菜单「检查更新」仍可手动查", Toast.LENGTH_LONG).show()
        }
        updBtnRef[0] = updBtn
        panel.addView(updBtn)
        }
        // v4.12：存档码导出/导入（全档案打包，换机/备份；导入全量校验后覆盖并重启）
        panel.addView(dialogJellyButton("📋 导出存档码") { exportSaveCode() })
        panel.addView(dialogJellyButton("📥 导入存档码") { promptImportSaveCode() })

        // v2.3：音量滑杆（0–100%，平方映射在 Sfx.sliderToGain；开关管静音、滑杆管大小）
        val musicVolRow = sliderRow("音乐音量", 0, 100, Sfx.musicVolumePct, { "$it%" }) { pct ->
            Sfx.setMusicVolume(this, pct)
        }
        panel.addView(musicVolRow.root)
        val sfxVolRow = sliderRow("音效音量", 0, 100, Sfx.sfxVolumePct, { "$it%" }) { pct ->
            Sfx.setSfxVolume(this, pct)
        }
        panel.addView(sfxVolRow.root)

        val opacityRow = sliderRow("按键透明度", 10, 100,
            (ControlSettings.opacity * 100).roundToInt(), { "$it%" }) { pct ->
            ControlSettings.setOpacity(this, pct / 100f)
            controlsView.invalidate()
        }
        panel.addView(opacityRow.root)
        val scaleRow = sliderRow("按键大小", 80, 130,
            (ControlSettings.scale * 100).roundToInt(), { "$it%" }) { pct ->
            ControlSettings.setScale(this, pct / 100f)
            controlsView.applyControlSettings()
        }
        panel.addView(scaleRow.root)

        // v3.8：界面透明度（HUD 顶栏 alpha 基准 50–100%；与闲置淡出叠乘，淡出逻辑在 refreshHud）
        val hudOpacityRow = sliderRow("界面透明度", 50, 100,
            (ControlSettings.hudOpacity * 100).roundToInt(), { "$it%" }) { pct ->
            ControlSettings.setHudOpacity(this, pct / 100f)
        }
        panel.addView(hudOpacityRow.root)

        panel.addView(dialogJellyButton("调整按键位置") {
            enteringEdit = true
            dialogRef[0]?.dismiss()
            enterLayoutEdit()
        })
        panel.addView(dialogJellyButton("恢复默认") {
            ControlSettings.resetAll(this)
            Game.applyRarityPalette(false)   // v3.20：色板开关随恢复默认一并回标准板
            shakeBtnRef[0]?.text = "减震：关"
            cbBtnRef[0]?.text = "色盲友好配色：关"
            feelBtnRef[0]?.text = "打击感（顿帧/震屏分级）：开"   // v4.7：恢复默认回开
            game.feelFxOn = true
            perfBtnRef[0]?.text = perfLabel()   // v4.12：性能档位回自动
            animBtnRef[0]?.text = animLabel()   // v4.20：界面动效回开
            guideBtnRef[0]?.text = guideLabel()   // v4.30：新手引导回开（完成位保留不重扰）
            dzBtnRef[0]?.text = dzLabel()         // v4.42：死区回标准档
            diagBtnRef[0]?.text = diagLabel()     // v4.42：自检透视关
            objBtnRef[0]?.text = objLabel()       // v4.43：目标提示回开
            fontBtnRef[0]?.text = fontLabel()     // v4.47：字号回标准
            hapBtnRef[0]?.text = hapLabel()       // v4.47：震动回轻档
            flashBtnRef[0]?.text = flashLabel()   // v4.47：减少闪烁关
            gameView.objectiveEnabled = ControlSettings.objectiveOn
            gameView.guideEnabled = ControlSettings.guideOn
            opacityRow.setValue((ControlSettings.OPACITY_DEFAULT * 100).roundToInt())
            scaleRow.setValue((ControlSettings.SCALE_DEFAULT * 100).roundToInt())
            hudOpacityRow.setValue((ControlSettings.HUD_OPACITY_DEFAULT * 100).roundToInt())
            controlsView.applyControlSettings()
            Toast.makeText(this, "按键设置已恢复默认", Toast.LENGTH_SHORT).show()
        })
        // v4.35 商店就绪：隐私政策入口（设置内可达，商店审核硬要求）
        panel.addView(dialogJellyButton("隐私政策") { openPrivacyPolicy() })
        panel.addView(dialogJellyButton("完成", primary = true) { dialogRef[0]?.dismiss() })

        val d = panelDialog(panel)
        dialogRef[0] = d
        settingsDialog = d
        d.setOnDismissListener {
            if (settingsDialog === d) settingsDialog = null
            if (reopenSettings) {
                mainHandler.post { openSettings(fromPause) }
            } else if (fromPause && !enteringEdit && inGame) {
                pauseMenuShowing = false
                mainHandler.post { openPauseMenu() }
            }
        }
        d.show()
    }

    /** v4.35 商店就绪：隐私政策（与商店数据安全表单同口径——无账号/无广告/无分析 SDK，
     *  存档仅存本机，联网仅查更新与下载新版）。 */
    private fun openPrivacyPolicy() {
        if (!canShowDialog()) return
        val panel = dialogPanel()
        panel.addView(dialogTitle("隐私政策"))
        val body = TextView(this).apply {
            // v4.75：隐私文案双口径——商店版全离线（无网络/安装权限，更新由商店负责）
            text = if (BuildChannel.STORE_BUILD)
                "《地牢探险》隐私政策\n\n" +
                "1. 本游戏不注册账号、不投放广告、不接入任何数据分析或第三方 SDK，不收集姓名、电话、位置、通讯录等个人信息。\n\n" +
                "2. 游戏存档、成就、图鉴与设置仅保存在你的设备本地（应用私有存储），卸载应用即删除，也不随云备份/换机迁移；换机请用存档码导出/导入，由你自行保管。\n\n" +
                "3. 本游戏全程离线运行，不联网、不上传任何数据；版本更新由应用商店负责。\n\n" +
                "4. 权限说明：仅震动（战斗反馈，可在设置关闭）；战绩海报经系统相册接口保存，不申请存储权限。\n\n" +
                "5. 本游戏含卡通战斗画面，无真实货币内购、无抽奖付费。\n\n" +
                "如对隐私有疑问，可通过应用商店的开发者联系方式与开发者联系。"
            else
                "《地牢探险》隐私政策\n\n" +
                "1. 本游戏不注册账号、不投放广告、不接入任何数据分析或第三方 SDK，不收集姓名、电话、位置、通讯录等个人信息。\n\n" +
                "2. 游戏存档、成就、图鉴与设置仅保存在你的设备本地（应用私有存储），卸载应用即删除，也不随云备份/换机迁移；换机请用存档码导出/导入，由你自行保管。\n\n" +
                "3. 联网用途仅限检查更新与下载新版安装包（dixia-tanxian.pages.dev），请求不携带个人信息。\n\n" +
                "4. 权限说明：网络（查更新）、安装应用（游戏内升级）、震动（战斗反馈）；战绩海报经系统相册接口保存，不申请存储权限。\n\n" +
                "5. 本游戏含卡通战斗画面，无真实货币内购、无抽奖付费。\n\n" +
                "如对隐私有疑问，可通过游戏下载站与开发者联系。"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textMain)
            setLineSpacing(0f, 1.35f)
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        panel.addView(UiKit.listScroll(this, body, maxFrac = 0.62f))
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("知道了", primary = true) { dialogRef[0]?.dismiss() })
        val d = panelDialog(panel)
        dialogRef[0] = d
        d.show()
    }

    /**
     * v4.12：导出存档码——prefs 全档案（局内存档/meta/名人堂/成就/图鉴/设置）
     * 经 SaveCode 打包复制到剪贴板。局内导出时先把当前局落盘，保证码里是最新进度。
     */
    private fun exportSaveCode() {
        game.flushMastery()   // v4.13：码里带最新熟练计数（局外导出也兜底）
        if (inGame && game.state == Game.STATE_PLAYING) saveRun(sync = true)
        // v4.64：导出前每槽按 chooseLoad 选最新有效值（tmp 是被打断写入的最新
        // 好档时提升为导出主值，旧主档降为备），不遗漏 tmp 进度。
        val entries = HashMap<String, Any?>(prefs.all)
        for (slot in 0 until SaveLogic.SLOT_COUNT) {
            val slots = saveSlots(slot)
            val d = SaveLogic.chooseLoad(slots) { probeParses(it) }
            val (kMain, kBak, kTmp) = slotKeys(slot)
            if (d.source == SaveLogic.Source.TMP && d.value != null) {
                if (probeParses(slots.main) && slots.main != d.value) entries[kBak] = slots.main
                entries[kMain] = d.value
            }
            entries.remove(kTmp)   // tmp 本体不入码（最新值已提升/或为坏残留）
        }
        val code = SaveCode.encode(entries)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("dungeon-save", code))
        Toast.makeText(this,
            "存档码已复制（${code.length} 字符）\n粘贴到备忘录或聊天里保存，换机时在设置里导入",
            Toast.LENGTH_LONG).show()
    }

    /**
     * v4.12：导入存档码——粘贴后先全量校验（SaveCode 解码/CRC/类型 + 局内存档
     * 走 deserialize 校验器探针），全过才弹覆盖确认；确认后整仓替换并重启 Activity
     * 让全部内存状态（meta/设置/音效/开始页选择）按新档案重读，不留半旧半新。
     * 任一校验失败只 Toast、现有数据分毫不动。
     */
    private fun promptImportSaveCode() {
        if (!canShowDialog()) return
        val input = EditText(this).apply {
            hint = "粘贴存档码（DCSAVE 开头）"
            maxLines = 4
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = "导入会用存档码里的全部档案覆盖本机：进行中的局、残响与宠物皮肤、" +
                    "名人堂、成就图鉴与设置。建议先导出一份本机存档码留底。"
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                setPadding(0, 0, 0, dp(8))
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("📥 导入存档码")
            .setView(body)
            .setPositiveButton("校验并导入") { _, _ ->
                val decoded = SaveCode.decodeFull(input.text.toString())
                val entries = decoded?.entries
                // v4.64：未知局内槽键（未来新槽）中止覆盖，绝不跳过后清档
                if (decoded != null && decoded.unknownRunKeys.isNotEmpty()) {
                    Toast.makeText(this,
                        "存档码含本版不认识的存档槽（${decoded.unknownRunKeys.joinToString()}），" +
                        "请升级游戏后再导入，未做任何改动", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                // v4.64：各槽存档全量校验 + 槽号与内容模式匹配（种子槽须 seeded、
                // 模式槽须同模式非种子；旧单槽/orphan 只验可读）
                val runOk = entries != null && entries.all { (k, v) ->
                    if (!k.startsWith("run_v4") || v !is String || v.isEmpty()) true
                    else {
                        val probe = Game()
                        if (!probe.deserialize(v)) false
                        else {
                            val slotOfKey = (0 until SaveLogic.SLOT_COUNT).firstOrNull { sl ->
                                val (m, b, t) = slotKeys(sl); k == m || k == b || k == t
                            }
                            slotOfKey == null ||
                                SaveLogic.slotId(probe.mode, probe.seededRun) == slotOfKey
                        }
                    }
                }
                if (entries == null || !runOk) {
                    Toast.makeText(this, "存档码无效或已损坏，未做任何改动",
                        Toast.LENGTH_LONG).show()
                } else {
                    // v4.64：确认框列各槽（码内将导入 / 本机将被覆盖）
                    fun slotLine(slot: Int, src: Map<String, Any?>): String {
                        val (m, b, _) = slotKeys(slot)
                        val v = (src[m] as? String)?.takeIf { it.isNotEmpty() }
                            ?: (src[b] as? String)?.takeIf { it.isNotEmpty() }
                        val name = if (slot == SaveLogic.SLOT_SEED) "种子局"
                            else Game.MODE_NAMES[slot]
                        if (v == null) return "$name：无"
                        val probe = Game()
                        return if (probe.deserialize(v))
                            "$name：第 ${probe.floor} 层 · Lv.${probe.level}"
                        else "$name：损坏"
                    }
                    val lines = (0 until SaveLogic.SLOT_COUNT).joinToString("\n") { slot ->
                        "· ${slotLine(slot, entries)}（本机 ${slotLine(slot, prefs.all)}）"
                    }
                    AlertDialog.Builder(this)
                        .setTitle("覆盖本机档案？")
                        .setMessage("存档码校验通过（${entries.size} 项档案）。\n" +
                            "将导入的进行中对局（括号内为将被覆盖的本机进度）：\n$lines\n" +
                            "确认后本机档案将被整体替换并重启游戏（替换前自动留一份可恢复备份）。")
                        .setPositiveButton("覆盖导入") { _, _ -> applyImportedSave(entries) }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** v4.64：导入落盘——先把本机档案打包成备份码存入独立 prefs 仓
     *  （dungeon_import_backup，可恢复），再整仓替换 commit 并复核关键槽；
     *  commit 失败/复核不过则用备份码回滚，原档案保持可读。 */
    private fun applyImportedSave(entries: Map<String, Any>) {
        // v4.68 修复轮（v4.67 diff P1）：排空等待+整仓 commit 移后台线程，
        // UI 线程只弹提示，防同步 get(3s) 触发 ANR；结果回 UI 线程收尾。
        Toast.makeText(this, "正在导入…", Toast.LENGTH_SHORT).show()
        Thread { applyImportedSaveBlocking(entries) }.start()
    }

    private fun applyImportedSaveBlocking(entries: Map<String, Any>) {
        // v4.67 外部评审余项：导入前先失效全部在途写档（bump 各槽序号）并
        // 等写档队列排空，防旧局迟到写档覆盖刚导入的档案；成功后置
        // importApplied，旧 Activity 的 onPause 不再写回（recreate 新实例
        // 读新档案）。排空超时也继续：序号已 bump，迟到任务会在提升前放弃。
        for (seq in saveSeq) seq.incrementAndGet()
        try {
            saveExecutor.submit { }.get(3, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            android.util.Log.w("DungeonCrawl", "导入前写档队列排空超时，靠序号失效兜底", e)
        }
        val backupPrefs = getSharedPreferences("dungeon_import_backup", Context.MODE_PRIVATE)
        val backupCode = SaveCode.encode(prefs.all)
        backupPrefs.edit().putString("backup_code", backupCode)
            .putLong("backup_ms", System.currentTimeMillis()).commit()
        fun writeAll(src: Map<String, Any>): Boolean {
            val e = prefs.edit().clear()
            for ((k, v) in src) {
                when (v) {
                    is Int -> e.putInt(k, v)
                    is Long -> e.putLong(k, v)
                    is Boolean -> e.putBoolean(k, v)
                    is Float -> e.putFloat(k, v)
                    is String -> e.putString(k, v)
                }
            }
            return e.commit()
        }
        val ok = writeAll(entries) && entries.all { (k, v) ->
            !k.startsWith("run_v4") || prefs.getString(k, null) == v
        }
        if (!ok) {
            val restore = SaveCode.decode(backupCode)
            if (restore != null) writeAll(restore)
            runOnUiThread {
                Toast.makeText(this, "导入写入失败，已恢复本机原档案，未做改动",
                    Toast.LENGTH_LONG).show()
            }
            return
        }
        importApplied = true   // v4.67：旧实例禁写档
        runOnUiThread {
            Toast.makeText(this, "导入成功，正在重启…（原档案已留备份）", Toast.LENGTH_LONG).show()
            recreate()
        }
    }

    /**
     * v4.12：结算战绩海报——Canvas 绘制 1080×1350 竖版图（数据组装在
     * Game.posterData），存入相册 Pictures/地牢探险。API 29+ 走 MediaStore
     * 分区存储免权限；API 26–28 无存储权限时退到应用外部目录并报路径，
     * 不申请运行时权限打断结算流程（Manifest 亦无此权限声明）。
     */
    /** v4.20：海报渲染与保存拆分——预览展示的与最终入册的是同一张 Bitmap。 */
    private fun renderPoster(): android.graphics.Bitmap {
        val (title, lines) = game.posterData()
        val w = 1080; val h = 1350
        val bmp = android.graphics.Bitmap.createBitmap(
            w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(UiKit.bgDeep)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        // 面板底 + 金边
        paint.style = android.graphics.Paint.Style.FILL
        paint.color = UiKit.panelFill
        c.drawRoundRect(60f, 60f, w - 60f, h - 60f, 36f, 36f, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = 6f
        paint.color = UiKit.goldDeep
        c.drawRoundRect(60f, 60f, w - 60f, h - 60f, 36f, 36f, paint)
        paint.style = android.graphics.Paint.Style.FILL
        paint.textAlign = android.graphics.Paint.Align.CENTER
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.color = UiKit.gold
        paint.textSize = 64f
        c.drawText("⚔ 地牢探险", w / 2f, 200f, paint)
        paint.color = UiKit.textMain
        paint.textSize = 84f
        c.drawText(title, w / 2f, 340f, paint)
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 52f
        var y = 500f
        for ((i, line) in lines.withIndex()) {
            paint.color = if (i == lines.lastIndex) UiKit.textWeak else UiKit.textSub
            if (i == lines.lastIndex) paint.textSize = 42f
            c.drawText(line, w / 2f, y, paint)
            y += 92f
        }
        paint.color = UiKit.textWeak
        paint.textSize = 38f
        c.drawText("dixia-tanxian.pages.dev", w / 2f, h - 130f, paint)
        return bmp
    }

    /** v4.20：保存已渲染海报（落盘口径与 v4.12 一致），Toast 成功/失败统一。 */
    private fun savePoster(bmp: android.graphics.Bitmap) {
        val name = "dungeon_${System.currentTimeMillis()}.png"
        val saved = try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                        "Pictures/地牢探险")
                }
                val uri = contentResolver.insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                uri != null && contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                } == true
            } else {
                val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES)
                if (dir == null) false else {
                    java.io.FileOutputStream(java.io.File(dir, name)).use { out ->
                        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    }
                    true
                }
            }
        } catch (e: Exception) { false }
        Toast.makeText(this,
            if (saved) "战绩海报已保存到相册（Pictures/地牢探险）" else "海报保存失败",
            Toast.LENGTH_LONG).show()
    }

    /**
     * v4.20：海报预览——先看缩略图再决定保存/取消，不再点完直接入册。
     * 保存与取消都回到结算页（onDone），结算奖励已在 recordRunEnd 发放、
     * 预览往返不重复结算。取消（返回键/点外部）同「取消」按钮口径。
     */
    private fun showPosterPreview(onDone: () -> Unit) {
        if (!canShowDialog()) { onDone(); return }
        val bmp = renderPoster()
        val panel = dialogPanel()
        panel.addView(dialogTitle("🖼 战绩海报预览"))
        val imgH = (resources.displayMetrics.heightPixels * 0.52f).toInt()
        panel.addView(ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, imgH)
        })
        panel.addView(TextView(this).apply {
            text = "保存后可在相册 Pictures/地牢探险 找到，可发给朋友炫耀战绩。"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        })
        val dialogRef = arrayOfNulls<Dialog>(1)
        var finished = false
        fun finish(save: Boolean) {
            if (finished) return
            finished = true
            if (save) savePoster(bmp)
            dialogRef[0]?.dismiss()
            onDone()
        }
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(dialogJellyButton("💾 保存到相册", primary = true) { finish(true) }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f
                ).apply { topMargin = dp(10) }
            })
            addView(dialogJellyButton("取消") { finish(false) }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { topMargin = dp(10); leftMargin = dp(8) }
            })
        })
        val d = panelDialog(panel)
        dialogRef[0] = d
        d.setOnCancelListener { finish(false) }
        d.show()
    }

    /** 按键位置编辑模式：游戏保持 paused（Game.update 首行拦截，怪不推进），
     *  ControlsView 只处理整簇拖动；顶部工具条负责完成/恢复默认位置。 */
    private fun enterLayoutEdit() {
        gameView.closeBigMap(restorePause = false)   // v4.21
        if (inGame) game.paused = true
        if (!inGame) startLayer.visibility = View.GONE
        pauseBtn.visibility = View.GONE   // v3.8：编辑按键位置时暂停键让位（工具条接管顶部）
        refreshAttrBadge()   // v3.9：角标随暂停键一起隐藏
        controlsView.visibility = View.VISIBLE
        controlsView.applyControlSettings()
        controlsView.editMode = true
        // v4.18：工具条贴 HUD 下沿（旧版固定 112dp，状态栏高/徽章排出现时压住 HUD）
        (editBar.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.topMargin = if (inGame && hud.height > 0) hud.height + dp(8) else dp(112)
            editBar.layoutParams = it
        }
        editBar.visibility = View.VISIBLE
    }

    private fun exitLayoutEdit() {
        controlsView.editMode = false
        editBar.visibility = View.GONE
        if (inGame) pauseBtn.visibility = View.VISIBLE   // v3.8：与 enterLayoutEdit 的隐藏配对
        if (inGame) refreshAttrBadge()   // v3.9：角标随暂停键一起恢复判定
        ControlSettings.savePositions(this)
        if (inGame) {
            openSettings(fromPause = true)   // 回到设置面板（仍暂停中，关面板再回暂停菜单）
        } else {
            controlsView.visibility = View.GONE
            showStartScreen()
            openSettings(fromPause = false)
        }
    }

    /**
     * v4.74：targetSdk 36 起预测返回默认开启，系统不再派发 onBackPressed，
     * 返回统一走 OnBackInvokedCallback（API 33+ 注册；更旧系统仍走
     * onBackPressed，两路共用 handleBackPress，行为逐值不变）。
     * 弹窗（AlertDialog）有自己的窗口返回派发，不受此回调影响。
     */
    private fun registerPredictiveBack() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                OnBackInvokedCallback { if (!handleBackPress()) finish() }
            )
        }
    }

    /** 返回键统一处理：true=已内部消费（编辑/关地图/暂停/局内吞掉），false=退出。 */
    private fun handleBackPress(): Boolean {
        if (::controlsView.isInitialized && controlsView.editMode) {
            exitLayoutEdit()   // 编辑模式下返回键 = 完成
            return true
        }
        if (::gameView.isInitialized && gameView.bigMapOpen) {
            gameView.closeBigMap()   // v4.21：大地图开着时返回键先关地图（恢复游玩）
            return true
        }
        if (inGame && game.state == Game.STATE_PLAYING) {
            // 游戏中返回键 = 打开暂停菜单（事件弹窗开着时交给弹窗自己处理取消）
            if (game.pendingEvent == Game.EV_NONE && eventDialog?.isShowing != true) {
                openPauseMenu()
            }
            return true
        }
        return inGame  // 局内非游玩态吞掉返回（原行为）；局外放行退出
    }

    @Deprecated("targetSdk36 预测返回走 registerPredictiveBack；此路仅 API<33")
    override fun onBackPressed() {
        if (!handleBackPress()) super.onBackPressed()
    }

    /**
     * v4.0：深渊远征抉择——到达第 5/10/15…层时弹（refreshHud 见 expeditionChoicePending
     * 触发；Game 在 descend 时已把游戏冻住）。两条路：存入撤离（整趟结束，未存远征残响
     * 按当前倍率全额换成普通残响，走 recordRunEnd 发放）或继续深入（倍率档 +1，未存
     * 部分下次结算更值钱，但战死只带回三成）。取消（返回键/点外部）按「继续深入」落
     * 定——不落定会卡住冻结的游戏，继续是对玩家无损的缺省。走 panelDialog 通道、
     * 不挂 eventDialog（抉择不是物件事件，生命周期与局内事件弹窗互不干扰）。
     */
    private fun showExpeditionChoice() {
        if (!canShowDialog()) return
        expeditionDialogShowing = true
        game.paused = true   // descend 已冻；读档直达抉择层时在此补冻
        val unbanked = game.expShards
        // 预览用撤离公式直算：此刻 expWithdrawn 尚未置位，expeditionPayout() 会按
        // 「未撤离=战死口径」给三成数——那是结算收口专用，预览不能用它
        val payoutNow = Game.expeditionWithdrawOf(unbanked, game.expTier, game.contractId, game.factorMask, game.factorPointsSnap)   // v4.67 含因子倍率预览（v4.69 点数快照）
        val nextTier = game.expTier + 1
        val dialogRef = arrayOfNulls<Dialog>(1)
        var done = false
        fun settle(withdraw: Boolean) {
            if (done) return
            done = true
            expeditionDialogShowing = false
            dialogRef[0]?.dismiss()
            if (withdraw) game.withdrawExpedition() else game.continueExpedition()
        }
        val panel = dialogPanel()
        panel.addView(dialogTitle("🌑 深渊远征 · 第 ${game.floor} 层"))
        panel.addView(TextView(this).apply {
            text = "裂隙在这里张开一道回头路。你怀里揣着 $unbanked 点未存的远征残响——" +
                "存入撤离，它们按 ×${game.expeditionMultLabel()} 倍率全额带回；继续深入，倍率再涨一档，" +
                "但记住：战死时未存的只剩三成能带回去。"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(0, 0, 0, dp(8))
        })
        panel.addView(shopButton(
            "🏦 存入撤离\n带回 $payoutNow 残响，结束这一趟远征。"
        ) { settle(true) })
        panel.addView(shopButton(
            "⬇ 继续深入\n倍率升至 ×${Game.expeditionMultLabelOf(nextTier)}，" +
                "未存残响全留在怀里，赌下一段深渊。"
        ) { settle(false) })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { settle(false) }
        dialog.setOnDismissListener { expeditionDialogShowing = false }
        dialog.show()
    }

    /** v3.28：主题名横幅播报（v4.21 起 2.2 秒后淡出，缩短遮挡战场的时间）。 */
    private fun showThemeBanner(theme: Int) {        if (!::themeBanner.isInitialized) return
        mainHandler.removeCallbacks(themeFadeRunnable)
        themeBanner.text = "❖ ${Game.THEME_NAMES[theme]} ❖"
        themeBanner.animate().cancel()
        themeBanner.alpha = 1f
        themeBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(themeFadeRunnable, 2200)
    }

    private fun refreshHud() {
        if (!inGame) return
        controlsView.invalidate()
        if (game.floorChanged) {
            game.floorChanged = false
            saveRun()
        }
        // v3.28：主题呈现钩子——当前层主题与上次播报不同（进新主题段首层，含开局/
        // 续局进入的第一层）时播主题名横幅并切主题 BGM；同主题内换层不重复。
        // 深渊回廊层（15/45…）themeOf 恒为 4，进层必触发。
        // v4.0：主题改读 game.currentTheme()——远征全程恒深渊回廊，进远征首层播报一次后不再变。
        if (game.state == Game.STATE_PLAYING) {
            val theme = game.currentTheme()
            if (theme != lastThemeSeen) {
                lastThemeSeen = theme
                showThemeBanner(theme)
            }
            // v4.76 场景 BGM：同房 Boss/精英切专属轨，离房/清怪回主题轨；
            // 审查 P1/P2：单次扫描算两标志 + lastBgmTrack 仅变化时调用，
            // 防 Boss 死→精英→清房数帧连切叠淡化；交叉淡化/ducking 保留。
            val pc = game.playerCell()
            var bossHere = false; var eliteHere = false
            for (m in game.monsters) {
                if (m.hp <= 0 || m.roomCell != pc) continue
                if (m.isBoss && !m.isEcho) bossHere = true
                else if (m.elite && !m.isBoss) eliteHere = true
            }
            val track = AudioLogic.bgmTrackFor(theme, bossHere, eliteHere)
            if (track != lastBgmTrack) { lastBgmTrack = track; Sfx.setMusicTheme(track) }
        }
        // v4.0：远征抉择弹窗——到达抉择层且本层未落定时弹（Game 在 descend 时已冻
        // 游戏；读档进抉择层同样命中现算量判定）。事件弹窗/暂停菜单在场时让行，
        // 待其关闭后下一帧再弹；落定（继续/撤离）后 expeditionChoicePending 自灭。
        if (game.expeditionChoicePending && game.pendingEvent == Game.EV_NONE &&
            eventDialog?.isShowing != true && !pauseMenuShowing && !expeditionDialogShowing) {
            showExpeditionChoice()
        }
        // 兜底自动存档：每 5 秒落盘一次。进程被系统/任务管理器直接杀掉（收不到
        // onPause）时最多丢 5 秒进度，「继续游戏」也总能出现，不再无声无息。
        if (game.state == Game.STATE_PLAYING) {
            val now = System.currentTimeMillis()
            if (now - lastAutoSaveMs > 5000) {
                lastAutoSaveMs = now
                saveRun()
            }
        }
        updateHudChrome()
        refreshAttrBadge()   // v3.9：角标随每帧 HUD 刷新同步（升级发点/分配/洗点后即时反映）
        if (game.state != Game.STATE_PLAYING && !endHandled) {
            endHandled = true
            recordRunEnd()
            mainHandler.postDelayed({
                if (inGame && !isFinishing && !isDestroyed) {
                    // v1.8：通关先过结局文案页，再出结算面板（结算里加稿中加行）
                    // v4.0：结局文案页只属主线——远征存入撤离同为 VICTORY 收场，不误播主线结局
                    if (game.state == Game.STATE_VICTORY && !endingShown && game.mode == Game.MODE_STORY) {
                        endingShown = true
                        // v4.63：结局故人回响——按本局相遇名单拼一句（最多提两位）
                        val metNames = ArrayList<String>()
                        if (game.smithMet) metNames.add("崔三娘")
                        if (game.veteranMet) metNames.add("罗安")
                        if (game.watcherMet) metNames.add("岑望")
                        if (game.herbalistMet) metNames.add("白芷")
                        if (game.storytellerMet) metNames.add("陆九章")
                        if (game.impRescued) metNames.add("咪噜")
                        showStoryPages(arrayOf(StoryText.ENDING_TEXT + "\n" +
                            StoryText.endingEcho(metNames))) { showEndDialog() }
                    } else {
                        showEndDialog()
                    }
                }
            }, 2400)
        }
        // v4.34：HUD 签名改 64 位整型哈希逐字段混入——旧版每帧 buildString
        // +weapon.encode()+log.joinToString 全量拼串（60/120Hz 下纯分配浪费）。
        // v4.59：签名改走 HudSig 纯逻辑并补齐全部已显示字段——旧版漏挑战倒计时秒/波次、
        // 楼层诅咒、连战增益、羁绊徽章（talents 只混 size）、远征残响/倍率、NG、模式，
        // 静止时这些显示可滞留到 300 帧强制刷新（约 5 秒）。
        HudSig.begin()
        fun mix(v: Long) = HudSig.mix(v)
        fun mixW(w: Weapon?) {
            if (w == null) { mix(-1); return }
            mix(w.type.toLong()); mix(w.rarity.toLong()); mix(w.power.toLong())
            mix(w.crit.toLong()); mix(w.rateMul.toRawBits().toLong())
            mix(w.energyMul.toRawBits().toLong()); mix(if (w.split) 1 else 0)
            mix(w.evolved.toLong()); mix(w.affix.toLong())
            mix(w.mods.size.toLong()); for (m in w.mods) mix(m.toLong())
        }
        mix(game.hp.toLong()); mix(game.maxHp.toLong()); mix(game.energy.toInt().toLong())
        mix(game.floor.toLong()); mix(game.kills.toLong()); mix(game.gold.toLong())
        mix(game.level.toLong()); mix(game.xp.toLong()); mixW(game.weapon); mixW(game.subWeapon)
        mix(if (game.reviveCoin) 1 else 0); mix(game.character.toLong())
        HudSig.mixAll(game.talents)   // v4.59：逐个混内容（同 size 不同天赋徽章必变）
        mix(game.skillCdT.toInt().toLong())
        mix(game.forgeLevel.toLong()); mix(game.impBlessing.toLong())
        mix(if (game.trialActive) 1 else 0); mix(game.floorMutation.toLong())
        mix(if (game.altarBlessing) 1 else 0); mix(if (game.bloodPact) 1 else 0)
        mix(game.shieldHp.toLong())
        mix(if (game.rageT > 0f) kotlin.math.ceil(game.rageT.toDouble()).toInt().toLong() else 0)
        mix(game.questId.toLong()); mix(game.rushRound.toLong())
        // v4.59 补齐：模式/NG/诅咒/挑战/连战增益/羁绊/远征（均为 HUD 已显示字段）
        mix(game.mode.toLong()); mix(game.ngLevel.toLong())
        mix(if (game.floorCurse) 1 else 0)
        mix(game.challengeState.toLong())
        mix(if (game.challengeState == Game.CHALLENGE_STATE_ACTIVE)
            kotlin.math.ceil(game.challengeTimeLeft.toDouble()).toInt().coerceAtLeast(1).toLong() else 0)
        mix(game.challengeWave.toLong())
        mix(if (game.isRush()) game.rushBuffActive.toLong() else Game.RUSH_BUFF_NONE.toLong())
        HudSig.mixAll(game.activeBonds())
        mix(game.expShards.toLong()); mix(game.expTier.toLong())
        mix(game.log.size.toLong()); for (l in game.log) mix(l.hashCode().toLong())
        val sig = HudSig.value()
        // 低血量时让血条持续重绘（SegmentBarView 内部按时间闪烁），不依赖 sig 变化
        if (game.maxHp > 0 && game.hp.toFloat() / game.maxHp < 0.3f) hpBar.invalidate()
        // v4.34 审查修复轮：哈希碰撞兜底——每 300 帧强制全量刷新一次，
        // 碰撞漏刷最长存活约 5 秒（60Hz），成本可忽略。
        hudForceCounter++
        if (sig == lastHudSignature && hudForceCounter < 300) return
        hudForceCounter = 0
        lastHudSignature = sig
        val hpFrac = game.hp.toFloat() / game.maxHp
        hpBar.frac = hpFrac
        hpBar.alert = hpFrac < 0.3f
        hpBar.shieldFrac = if (game.maxHp > 0) game.shieldHp.toFloat() / game.maxHp else 0f   // v3.15：护盾覆层
        hpBar.invalidate()
        val spr = UiKit.sprites(this)
        if (spr != null) {
            hpIcon.setImageBitmap(UiKit.nearest(
                when {
                    hpFrac >= 0.5f -> spr.heart
                    hpFrac >= 0.25f -> spr.heartHalf
                    else -> spr.heartEmpty
                }, 2))
        }
        hpText.text = "${game.hp}/${game.maxHp}"
        hpText.setTextColor(if (hpBar.alert) UiKit.hpRed else UiKit.textMain)
        enBar.frac = game.energy / Game.MAX_ENERGY
        enBar.invalidate()
        enText.text = "${game.energy.toInt()}/${Game.MAX_ENERGY.toInt()}"
        // v3.8：信息行只留一行——层数/模式/周目 + 角色 + 击杀/天赋；
        // 等级进圆徽、试炼/变异/祭坛/血契进标记排、委托改进浮现提示（各自在别处渲染）
        infoText.text = "${if (game.ngLevel > 0) "NG+${game.ngLevel} · " else ""}${when {
            game.isRush() -> "连战第 ${game.rushRound} 轮"
            game.isArena() -> "竞技场第 ${game.arenaWave} 波"
            game.isWorld() && game.worldInCave -> "地窟第 ${game.floor} 层"
            game.isWorld() -> "原野 · 区域 ${game.floor}"
            else -> "第 ${game.floor} 层"
        }} · ${Game.CHAR_NAMES[game.character]} · " +
            "击杀 ${game.kills}" + if (game.reviveCoin) " · 复活币✓" else "" +
            if (game.talents.isNotEmpty()) " · 天赋 ${game.talents.size}" else "" +
            // v4.0：远征未存残响与当前倍率（顶部信息行内，不新造遮挡层）
            if (game.isExpedition()) " · 🌑 ${game.expShards}（×${game.expeditionMultLabel()}）" else ""
        levelBadge.text = "${game.level}"
        xpBar.frac = game.xp.toFloat() / game.xpNext()
        xpBar.invalidate()
        // v3.8：状态标记排重建（内容不变则跳过，避免每帧重建 View）
        val badges = Game.hudBadgeTexts(game.trialActive, game.floorMutation,
            game.altarBlessing, game.bloodPact,
            if (game.isRush()) game.rushBuffActive else Game.RUSH_BUFF_NONE,   // v3.12：轮间增益（本轮生效中）
            game.activeBonds(),   // v3.13：已激活羁绊（现算量，随 talents 变化即时刷新）
            if (game.rageT > 0f) kotlin.math.ceil(game.rageT.toDouble()).toInt() else 0,   // v3.15：狂暴剩余秒
            game.shieldHp,   // v3.15：护盾量
            curse = game.floorCurse,   // v3.16：本层诅咒
            // v4.5：挑战倒计时（进行中才显示，秒数向上取整与狂暴芯片同口径）
            challengeSec = if (game.challengeState == Game.CHALLENGE_STATE_ACTIVE)
                kotlin.math.ceil(game.challengeTimeLeft.toDouble()).toInt().coerceAtLeast(1) else 0,
            challengeWave = game.challengeWave)
        val badgeKey = badges.joinToString("|")
        if (badgeKey != lastBadgeKey) {
            lastBadgeKey = badgeKey
            badgeBox.removeAllViews()
            for (b in badges) {
                val chipBg = UiKit.hudBadgeFill(b)   // v4.17：徽章语义色收口 UiKit
                badgeBox.addView(TextView(this).apply {
                    text = b; textSize = UiKit.textMicro; setTextColor(UiKit.textMain)
                    setPadding(dp(5), dp(1), dp(5), dp(1))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(3).toFloat() // v4.25 徽章直角
                        setColor(chipBg)
                        setStroke(dp(1), UiKit.strokeDark)
                    }
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4) })
            }
            badgeBox.visibility = if (badges.isEmpty()) View.GONE else View.VISIBLE
        }
        goldText.text = "${game.gold}"
        if (prevGold >= 0 && game.gold != prevGold) {
            // 金币变化时胶囊弹一下（规格 L10 的小动效）
            goldPill.animate().cancel()
            goldPill.scaleX = 1.18f; goldPill.scaleY = 1.18f
            goldPill.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        }
        prevGold = game.gold
        run { val k = "${game.weapon.type}/${game.weapon.rarity}/${game.weapon.enhanceLv}"
            if (k != weaponGlyphKey) { weaponGlyphKey = k; weaponGlyph.removeAllViews()
                weaponGlyph.addView(itemIconView(game.weapon, null).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }) } }
        // v1.7.7：槽内只放短名+伤害（完整 describe 仍在宝箱/掉落卡里用），槽底半透明
        // v1.8：伤害数含锻造乘区与咪噜祝福·蛮力，锻造等级以「锻造 +N」标注
        val shownDmg = game.displayDamage(game.weapon)   // v4.66：与结算漏斗同一口径（原手拼乘区漏天赋/熟练/属性等）
        // v4.77 HUD 降噪：短标签去耐久数字（旧版 150dp 限宽截断「耐120/1…」），钝化才警告
        weaponText.text = UiLogic.weaponHudLabel(game.weapon.displayName(), shownDmg,
            game.forgeLevel, game.weapon.bluntTier())
        // v4.61：低耐久 HUD 变色警告（重钝/破损红、轻钝橙）
        weaponText.setTextColor(when (game.weapon.bluntTier()) {
            3, 2 -> 0xFFFF6B5E.toInt(); 1 -> 0xFFFFB35E.toInt()
            else -> Game.RARITY_COLORS[game.weapon.rarity]
        })
        weaponSlot.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(3).toFloat() // v4.25 武器槽直角
            setColor(UiKit.scrimBar)
            setStroke(dp(2), Game.RARITY_COLORS[game.weapon.rarity])
        }
        // v4.3：副武器小槽（⇄ + glyph + 短名，边框品质色；无副武器整槽 GONE）
        val sub = game.subWeapon
        if (sub == null) {
            subWeaponSlot.visibility = View.GONE
        } else {
            subWeaponSlot.visibility = View.VISIBLE
            subWeaponText.text = UiLogic.subWeaponHudLabel(Game.WP_NAMES[sub.type],
                sub.enhanceLv, sub.bluntTier())   // v4.77 同降噪口径
            subWeaponText.setTextColor(Game.RARITY_COLORS[sub.rarity])
            subWeaponSlot.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat() // v4.25 副武器槽直角
                setColor(UiKit.scrimBarLight)
                setStroke(dp(1), Game.RARITY_COLORS[sub.rarity])
            }
        }
        // 日志浮条：内容变化时才重新显示并重置淡出计时（sig 已保证本段只在状态变化时跑）
        val logStr = game.log.takeLast(2).joinToString("\n")
        if (logStr != lastLogText) {
            lastLogText = logStr
            mainHandler.removeCallbacks(logFadeRunnable)
            if (logStr.isNotEmpty() && game.state == Game.STATE_PLAYING) {
                logToast.text = logStr
                logToast.animate().cancel()
                logToast.alpha = 1f
                logToast.visibility = View.VISIBLE
                mainHandler.postDelayed(logFadeRunnable, 3200)
            } else {
                logToast.visibility = View.GONE
            }
        }
    }

    /**
     * v3.8：HUD「外壳」每帧更新（不依赖 refreshHud 的签名门——静止时签名不变、
     * 淡出计时恰恰要在静止时推进）：① 闲置淡出 ② 委托浮现提示 ③ HUD 实测高度
     * 同步（小地图避让/浮条/暂停键定位）④ 暂停键纵向定位。
     * alpha 叠乘口径：最终 = 设置「界面透明度」(hud_opacity 0.5–1.0) × 淡出系数；
     * 信息区（信息行+武器槽）跟随淡出系数（静止 3 秒后 0.55），血/蓝条行用
     * max(淡出系数, 0.85) 保底可读；HUD 底板跟随血条行口径。
     */
    private fun updateHudChrome() {
        val now = System.currentTimeMillis()
        // 活跃判定：触摸操作中 / 摇杆推动中 / 本帧受伤（血量下降）/ 弹窗或暂停菜单开着 / 非进行中
        val hurt = lastHpSeen >= 0 && game.hp < lastHpSeen
        if (controlsView.isUserActive() || game.joyX != 0f || game.joyY != 0f || hurt ||
            pauseMenuShowing || eventDialog?.isShowing == true ||
            game.state != Game.STATE_PLAYING) {
            lastHudActiveMs = now
        }
        lastHpSeen = game.hp
        val fadeTarget = Game.hudFadeTarget(now - lastHudActiveMs)
        hudFadeCur += (fadeTarget - hudFadeCur) * 0.2f
        if (kotlin.math.abs(hudFadeCur - fadeTarget) < 0.01f) hudFadeCur = fadeTarget
        val base = ControlSettings.hudOpacity
        val infoAlpha = base * hudFadeCur
        val barAlpha = base * maxOf(hudFadeCur, 0.85f)
        hpRow.alpha = barAlpha
        enRow.alpha = barAlpha
        infoRow.alpha = infoAlpha
        weaponSlot.alpha = if (barAlpha > 0f) (infoAlpha / barAlpha).coerceIn(0f, 1f) else 1f
        subWeaponSlot.alpha = weaponSlot.alpha   // v4.3：副槽与武器槽同淡出口径
        (hud.background as? GradientDrawable)?.alpha = (163 * barAlpha).toInt().coerceIn(0, 255)

        // 委托浮现：有委托且文本变化（新委托/进度推进）即重新浮现，4 秒后淡出
        if (game.questId != Game.QUEST_NONE && game.state == Game.STATE_PLAYING) {
            val qt = game.questHudText()   // 文案自带「📜 委托：」前缀与进度
            if (qt != lastQuestText) {
                lastQuestText = qt
                questShownAtMs = now
                questToast.text = qt
                questToast.animate().cancel()
                questToast.alpha = 1f
                questToast.visibility = View.VISIBLE
                questToastShown = true
            }
        } else if (lastQuestText != null) {
            lastQuestText = null
            if (questToastShown) {
                questToastShown = false
                questToast.animate().alpha(0f).setDuration(300).withEndAction {
                    questToast.visibility = View.GONE
                }.start()
            }
        }
        if (questToastShown && !Game.questToastVisible(now - questShownAtMs)) {
            questToastShown = false
            questToast.animate().alpha(0f).setDuration(400).withEndAction {
                questToast.visibility = View.GONE
            }.start()
        }

        // HUD 实测高度同步：小地图避让量、日志/委托浮条位置都按真实高度排（字体缩放下也准）
        val hh = hud.height
        if (hh > 0 && hh != lastHudHeightSeen) {
            lastHudHeightSeen = hh
            gameView.hudInsetPx = hh.toFloat()
            // v4.18：浮条纵向位置全走 UiKit 槽位表（日志/委托/主题横幅各占一槽，
            // 与 GameView 的 Boss 条/连击槽位同表，互不重叠；主题横幅旧版固定 186dp
            // 不随 HUD 高度走，状态栏高/徽章排出现时与委托浮条叠字）
            (logToast.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.topMargin = hh + dp(UiKit.hudLogTopDp); logToast.layoutParams = it
            }
            (questToast.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.topMargin = hh + dp(UiKit.hudQuestTopDp); questToast.layoutParams = it
            }
            (themeBanner.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.topMargin = hh + dp(UiKit.hudThemeTopDp); themeBanner.layoutParams = it
            }
            lastPausePosKey = ""   // 强制重排暂停键
        }
        // v4.77：日志浮条在场时目标条下移避让（旧版两条同槽叠字，v4.76 截图实证）
        gameView.hudLogVisible = logToast.visibility == View.VISIBLE && logToast.alpha > 0.05f
        gameView.hudLogHeightPx = logToast.height.toFloat()   // v4.77 审查P1：实测高度避让
        updatePauseBtnPos()
    }

    /** v3.8：暂停键纵向定位——HUD 之下、小地图之下（连战隐藏小地图时上移补位，不留空白）。 */
    private fun updatePauseBtnPos() {
        val key = "${game.isRush() || game.isArena()}|${gameView.hudInsetPx.toInt()}|${gameView.width}x${gameView.height}"   // v4.88 审查P2
        if (key == lastPausePosKey) return
        lastPausePosKey = key
        val lp = pauseBtn.layoutParams as? FrameLayout.LayoutParams ?: return
        val mapH = if (game.isRush() || game.isArena()) 0f else gameView.minimapHeightPx()
        // v4.30：暂停键顶边 = 小地图底边 + 8dp（MapUi.pauseTopPx 统一公式，修重叠）
        lp.topMargin = MapUi.pauseTopPx(gameView.hudInsetPx, mapH,
            resources.displayMetrics.density, game.isRush() || game.isArena()).toInt()   // v4.88 审查P2：竞技场同连战上移
        pauseBtn.layoutParams = lp
        // v3.9：属性点角标跟随暂停键（v3.19：挂在键正下方 2dp，右缘与键对齐，零重叠）
        (attrBadge.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.topMargin = lp.topMargin + dp(UiKit.minHitDp + 2)   // v4.18：随暂停键 48dp 同步
            attrBadge.layoutParams = it
        }
        refreshAttrBadge()
    }

    /** v3.9：属性点角标显隐/数字——暂停键可见且有未分配点数才显示。 */
    private fun refreshAttrBadge() {
        if (!::attrBadge.isInitialized) return
        val show = pauseBtn.visibility == View.VISIBLE && game.attrPoints > 0
        attrBadge.visibility = if (show) View.VISIBLE else View.GONE
        if (show) attrBadge.text = if (game.attrPoints > 99) "99" else game.attrPoints.toString()
    }

    /** 结算面板（v1.8：通关版首行加稿中加行「霍恩团长，站完最后一班岗。」；v2.0：无尽局标注「无尽 · 到达第 N 层」）。 */
    private fun showEndDialog() {
        if (!inGame || isFinishing || isDestroyed) return
        val victory = game.state == Game.STATE_VICTORY
        // v4.2：结算评级（纯函数 Game.runGrade；远征撤离按通关口径、连战传轮次）
        val grade = Game.runGrade(victory || (game.isExpedition() && game.expWithdrawn),
            game.mode, when { game.isRush() -> game.rushRound; game.isArena() -> game.arenaWave; else -> game.floor },
            game.maxCombo, game.kills, game.runElapsedMs())
        // v4.20：结算页层级重构——评级大字区 + 分区卡片（核心数据/战斗构成/
        // 高光/残响结算/种子码，沿用 v4.19 listCard 语言）+ 固定底栏（内容区
        // 独立滚动，长结算按钮恒可达）。信息与旧版一一对应、不增删口径；
        // 顺带修复旧拼接的运算符优先级问题：非主线模式（远征/无尽/每日/每周/
        // 连战）种子码之后的残响/战斗/高光行此前被 else 分支吞掉不显示。
        val endTitle = when {
            game.isExpedition() && game.expWithdrawn -> "🌑 远征归来"
            game.isExpedition() -> "🌑 远征终结"
            victory -> "🎉 通关！"
            else -> "💀 你倒下了"
        }
        val panel = dialogPanel()
        panel.addView(dialogTitle(endTitle).apply { setPadding(0, 0, 0, 0) })
        // 评级大字区：字母 + 「级」小字，配色随评级（S 金/A 浅金/B 蓝/C 灰）
        val gradeView = TextView(this).apply {
            text = grade
            textSize = UiKit.textGrade
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.gradeColor(grade))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
        }
        panel.addView(gradeView)
        panel.addView(TextView(this).apply {
            text = "评级 · ${Game.MODE_NAMES[game.mode]} · ${Game.DIFF_NAMES[game.difficulty]}" +
                if (game.ngLevel > 0) " · NG+${game.ngLevel}" else ""
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        })
        // 评级揭晓动效：放大淡入（动效关/省电档静态直显）
        if (uiAnimOn()) {
            gradeView.alpha = 0f
            gradeView.scaleX = 0.55f; gradeView.scaleY = 0.55f
            gradeView.post {
                gradeView.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(340).setStartDelay(90)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.6f))
                    .start()
            }
        }

        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun section(title: String, lines: List<String>, accent: Int? = null,
                    selectable: Boolean = false) {
            if (lines.isEmpty()) return
            val card = UiKit.listCard(this, accent = accent)
            card.addView(TextView(this).apply {
                text = title
                textSize = UiKit.textSmall
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.gold)
                setPadding(0, 0, 0, dp(4))
            })
            for (line in lines) {
                card.addView(TextView(this).apply {
                    text = line
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textMain)
                    setLineSpacing(0f, 1.2f)
                    if (selectable) setTextIsSelectable(true)
                })
            }
            content.addView(card)
        }

        // 核心数据：深度/轮次、击杀、连击、金币、用时两列排布
        val depthLabel = when { game.isRush() -> "轮次"; game.isArena() -> "波次"; else -> "深度" }
        val depthValue = when {
            game.isRush() -> "第 ${game.rushRound} 轮"
            game.isArena() -> "第 ${game.arenaWave} 波"
            else -> "第 ${game.floor} 层" + if (victory && !game.isExpedition()) " · 击杀魔王" else ""
        }
        val coreCard = UiKit.listCard(this, accent = UiKit.goldDeep)
        coreCard.addView(TextView(this).apply {
            text = "核心数据"
            textSize = UiKit.textSmall
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiKit.gold)
            setPadding(0, 0, 0, dp(4))
        })
        val coreStats = listOf(
            depthLabel to depthValue,
            "击杀" to "${game.kills}" + if (game.isRush()) "（Boss ${game.rushBosses}）" else "",
            "最高连击" to "${game.maxCombo}",
            "金币" to "${game.gold}",
            "用时" to Game.fmtRunTime(game.runElapsedMs()),
            "等级" to "Lv.${game.level}"
        )
        for (i in coreStats.indices step 2) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (j in i until minOf(i + 2, coreStats.size)) {
                val (k, v) = coreStats[j]
                row.addView(TextView(this).apply {
                    text = "$k  $v"
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textMain)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setPadding(0, dp(2), 0, dp(2))
                })
            }
            coreCard.addView(row)
        }
        content.addView(coreCard)

        // v4.41：死亡复盘（仅战死；致死值/承伤来源/最近受击/未用资源/建议）
        if (!victory) {
            val recap = game.deathRecapLines()
            if (recap.isNotEmpty()) section("🪦 死亡复盘", recap)
        }

        // 本局记事：通关副标题/死因/模式附注（成绩归属、远征未存口径等）
        val notes = ArrayList<String>()
        if (victory && !game.isExpedition()) notes += StoryText.VICTORY_SUBTITLE
        if (!victory && game.deathCause.isNotEmpty())
            notes += Game.deathCauseLine(game.deathCause, game.deathFloor)
        when {
            game.isDaily() -> {
                val sd = game.runSeed.toString().padStart(8, '0')
                notes += "种子日期：${sd.substring(0, 4)}-${sd.substring(4, 6)}-${sd.substring(6, 8)} · 成绩记入该日最佳。"
            }
            game.isWeekly() -> {
                notes += game.weeklySummary()
                notes += if (game.seededRun) "种子局 · 成绩只进名人堂。"
                    else "成绩记入本周最佳（种子 ${game.runSeed}）。"
            }
            game.isExpedition() -> {
                notes += if (game.expWithdrawn)
                    "存入撤离：未存远征残响 ${game.expShards} × 倍率 ${game.expeditionMultLabel()}，全额带回。"
                else
                    "未存远征残响 ${game.expShards}，战死只带回三成——其余的，深渊收下了。"
                notes += "战绩已记入纪录。"
            }
            game.isEndless() -> {
                notes += if (lastTowerRank > 0)
                    "🏔 爬塔榜第 $lastTowerRank 名（本地 Top${TowerLogic.BOARD_MAX}，名人堂可看全榜）。"
                else "🏔 未进爬塔榜 Top${TowerLogic.BOARD_MAX}——再深一点，榜上有名。"
                notes += "战绩已记入纪录。"
            }
            game.isArena() -> {
                notes += if (lastArenaRank > 0)
                    "⚔ 竞技场榜第 $lastArenaRank 名（本地 Top${ArenaLogic.BOARD_MAX}，名人堂可看全榜）。"
                else "⚔ 未进竞技场榜 Top${ArenaLogic.BOARD_MAX}——再撑几波，榜上有名。"
                notes += "战绩已记入纪录。"
            }
            else -> notes += "战绩已记入纪录。"
        }
        if (game.contractId in Game.CONTRACT_NAMES.indices) {
            notes += game.contractSummary() +
                if (lastContractBonus > 0) " · 契约加成 +$lastContractBonus 残响" else ""
        }
        if (game.factorMask != 0) {
            notes += game.factorSummary() +
                if (lastFactorBonus > 0) " · 因子加成 +$lastFactorBonus 残响" else ""
        }
        wornTitleText()?.let { notes += "称号：$it" } // v4.71 结算展示位
        section("本局记事", notes)

        // 战斗构成：总输出/承伤/最高单次 + 伤害来源占比
        section("⚔ 战斗构成", listOf(
            "总输出 ${Game.fmtNum(game.statDmgDealt)} · 总承伤 ${Game.fmtNum(game.statDmgTaken)} · 最高单次 ${Game.fmtNum(game.statMaxHit)}",
            game.dmgCompositionText()))

        // 本局高光（用时/连击已在核心数据，不重复展示）
        val hl = game.highlightLines().filter {
            !it.startsWith("本局用时") }
        section("✨ 本局高光", hl)

        // 残响结算：发放额/余额 + 各路加成 + 新成就/新周目
        val shardLines = ArrayList<String>()
        shardLines += "残响 +$lastShardsEarned（余额 $lastShardsBalance）"
        if (lastWeeklyBonus > 0) shardLines += "📅 脆皮英雄加成 +$lastWeeklyBonus 残响"
        if (lastFactorBonus > 0) shardLines += "🧬 因子加成 +$lastFactorBonus 残响"
        if (lastSacrificeBonus > 0) shardLines += "🩸 献祭祭坛 +$lastSacrificeBonus 残响"
        if (lastCodexBonus > 0) shardLines += "📖 图鉴档位加成 +$lastCodexBonus 残响" +
            "（已领 ${CodexLogic.shardBonusPct(codexClaimMask())} 档 · +${CodexLogic.shardBonusPct(codexClaimMask())}%）"
        // v4.46：本局图鉴点亮 + 可领奖励提示（引导去图鉴页领取，闭环最后一公里）
        if (lastCodexNew > 0 || lastCodexClaimShards > 0) {
            val (cg, ct) = codexTotals()
            shardLines += "📖 图鉴 $cg/$ct" +
                (if (lastCodexNew > 0) "（本局点亮 $lastCodexNew 项）" else "") +
                (if (lastCodexClaimShards > 0) " · 有 $lastCodexClaimShards 残响奖励待领" else "")
        }
        if (lastNgUnlocked > 0) shardLines += "🔓 已解锁 NG+$lastNgUnlocked——回主线选周目再战！"
        if (lastRunNewAch.isNotEmpty()) {
            shardLines += "🏆 新解锁成就：" +
                lastRunNewAch.joinToString("、") { Game.ACH_NAMES[it] } +
                "（+" + lastRunNewAch.sumOf { Game.achReward(it) } + " 残响）"
        }
        section("残响结算", shardLines, accent = UiKit.treeElem)

        // v4.49：下一局目标 + 残响预览（第二局牵引：只给一个明确目标，纯展示）
        run {
            val (cg2, ct2) = codexTotals()
            val charsMask = prefs.getInt("ach_chars", 0)
            val unused = Game.CHAR_NAMES.indices.firstOrNull {
                charsMask and (1 shl it) == 0 } ?: -1
            section("🧭 下一局", RetentionLogic.nextGoalLines(
                lastCodexClaimShards, CodexLogic.toNextTier(cg2, ct2), unused,
                metaLevels(), lastShardsBalance))
        }

        // v4.48：每日同种子对比——导入的好友目标优先，其次本机同日历史最佳（不含本局）
        if (game.isDaily()) {
            val mine = currentChallengeResult()
            val target = prefs.getString(ChallengeLogic.targetKey(mine.dateKey), null)
                ?.let { ChallengeLogic.decode(it) }
            val histBest = ChallengeLogic.bestOf(ChallengeLogic.parseHistory(
                prefs.getString(ChallengeLogic.historyKey(mine.dateKey), null))
                .filter { ChallengeLogic.encode(it) != ChallengeLogic.encode(mine) })
            val cmpLines = ArrayList<String>()
            if (target != null) cmpLines += ChallengeLogic.compareLines(mine, target, "好友")
            if (histBest != null) {
                if (cmpLines.isNotEmpty()) cmpLines += "——"
                cmpLines += ChallengeLogic.compareLines(mine, histBest, "历史最佳")
            }
            if (cmpLines.isEmpty()) cmpLines += "点下方「分享挑战」把战报发给朋友，同一地牢比一比谁更深。"
            cmpLines += DifficultyLogic.DAILY_NOTICE   // v4.53 修复轮：历史最佳口径注记
            section("🏁 同种子对比", cmpLines)
        }

        // 种子码：可长按选中复制分享
        section("种子码", listOf(
            Game.formatSeedCode(game.seedCode()) +
                if (game.seededRun) "（种子局 · 成绩只进名人堂）" else ""),
            selectable = true)

        panel.addView(UiKit.listScroll(this, content, maxFrac = 0.56f))

        // 固定底栏：再来一局=主（最宽）、回到主页=次、战绩海报=弱
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun endBtn(label: String, primary: Boolean, weight: Float,
                   action: () -> Unit): Button =
            dialogJellyButton(label, primary = primary) {
                dialogRef[0]?.dismiss(); action()
            }.apply {
                textSize = UiKit.textSmall
                if (!primary && label.contains("海报")) setTextColor(UiKit.textWeak)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, weight
                ).apply { topMargin = dp(10); if (label != "🔁 再来一局") leftMargin = dp(8) }
            }
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            // v3.20：一键再来一局——用刚结束这局的参数直接重开（见 restartRun）
            addView(endBtn("🔁 再来一局", primary = true, weight = 1.4f) { restartRun() })
            addView(endBtn("回到主页", primary = false, weight = 1f) { showStartScreen() })
            // v4.20：海报先预览后保存，保存/取消都回结算页
            addView(endBtn("🖼 海报", primary = false, weight = 0.8f) {
                showPosterPreview { showEndDialog() }
            })
        })
        // v4.48：每日局专属第二行——分享挑战（系统分享/复制兜底）+ 导入好友码对照
        if (game.isDaily()) {
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(dialogJellyButton("🏁 分享挑战", primary = false) {
                    shareChallenge(currentChallengeResult())
                }.apply {
                    textSize = UiKit.textSmall
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { topMargin = dp(8) }
                })
                addView(dialogJellyButton("导入好友码", primary = false) {
                    promptChallengeCode()
                }.apply {
                    textSize = UiKit.textSmall
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { topMargin = dp(8); leftMargin = dp(8) }
                })
            })
        }
        val d = panelDialog(panel, cancelable = false)
        dialogRef[0] = d
        d.show()
    }

    /**
     * v3.20：结算一键再来一局——取刚结束这局的角色/模式/难度/周目（Game 本局字段，
     * 非菜单当前选择）直接重开，走与 startNewRun 相同的开局漏斗（applyMetaSnapshot
     * 定格成长快照 + Game.newRun），只跳过开场导入页与覆盖存档确认（点这个按钮
     * 本身就是确认）。每日模式仍传当日种子（同日同局口径不变）；连战轮次由
     * newRun 整局重置归零；周目仅主线沿用本局值，其余模式 newRun 内部强制 0。
     */
    private fun restartRun() {
        val ch = game.character
        val df = game.difficulty
        val md = game.mode
        val ng = game.ngLevel
        // v3.22：种子局的「再来一局」= 同码重开——必须在 newRun 重置双流之前把原种子
        // 与种子局标志读出来（普通每日仍走当日种子、普通局仍取新随机种子，口径不变）
        val wasSeeded = game.seededRun
        val prevSeed = game.runSeed
        applyMetaSnapshot(forLoad = false)
        // v3.26：「再来一局」不重签契约（contract 走缺省 CONTRACT_NONE）——直接漏斗
        // 重开的定位是无缝续战，契约临场决定只属于从菜单/种子入口正式开局的两条路
        game.newRun(ch, df, md,
            when {
                wasSeeded -> prevSeed
                md == Game.MODE_DAILY -> todayDailySeed()
                md == Game.MODE_WEEKLY -> thisWeekSeed()   // v4.9：每周重开传当前周种子
                else -> null
            },
            if (md == Game.MODE_STORY) ng else 0,
            seeded = wasSeeded)
        maybeGrantEarlySupply()   // v4.49
        enterGame()
        toastSeedCode()   // v3.22
    }

    // ---------------- 游戏事件弹窗 ----------------

    private fun handlePendingEvent() {
        if (!inGame || game.pendingEvent == 0) {
            if (eventDialog?.isShowing == true && game.pendingEvent == 0) {
                // 事件被游戏侧取消（如离开范围），关掉弹窗
                eventDialog?.dismiss()
            }
            return
        }
        val key = "${game.pendingEvent}|${game.eventWeapons?.joinToString(",") { it.encode() } ?: ""}|" +
            "${game.eventItem?.weapon?.encode() ?: ""}|${game.shopWeapon?.encode() ?: ""}|${game.shopPotionLeft}|${game.shopReviveSold}|" +
            "${game.eventTalents?.joinToString(".") ?: ""}|${game.npcKind}|${game.impEventMode}|${game.impCageOpened}|" +
            "${game.eventItem?.armor?.encode() ?: ""}|${game.eventArmor?.encode() ?: ""}|${game.eliteChoiceCell}|" +   // v2.7：防具事件内容入键，防同类事件串话；v3.18：精英房抉择的房格入键
            "${game.draftRerollCount}|${game.sealedTalents.size}|" +   // v4.3：重抽计价/封印数入键——重抽出同组三张时也要重建对话框刷新价格与额度（金币不入键，防连战商店购物时对话框被重建丢页）
            "${game.hasBlackMarket}|${game.blackGoods.joinToString(".") { "${it.kind}:${it.price}:${if (it.sold) 1 else 0}" }}"   // v4.9：黑市货品/售出状态入键，防购买后对话框串话
        if (eventDialog?.isShowing == true && key == lastDialogKey) return
        // v1.7.8 P1：生命周期边缘（按 Home/锁屏同帧）不许 show——旧版无守卫会 BadToken 闪退。
        // 拦下时不消费事件：pendingEvent 与 game.paused 都原样保留，onResume 后本函数会重新尝试弹。
        if (!canShowDialog()) return
        eventDialog?.dismiss()
        lastDialogKey = key
        when (game.pendingEvent) {
            Game.EV_WEAPON_CHEST -> showWeaponChestDialog()
            Game.EV_WEAPON_DROP -> showDropDialog()
            Game.EV_ARMOR_DROP -> showArmorDropDialog()
            Game.EV_MERCHANT -> showMerchantDialog()
            Game.EV_BLACK_MARKET -> showBlackMarketDialog()   // v4.9：影商·无面
            Game.EV_TALENT_DRAFT -> showTalentDraftDialog()
            Game.EV_NPC_SMITH -> showSmithDialog()
            Game.EV_NPC_VETERAN -> showVeteranDialog()
            Game.EV_NPC_WATCHER -> showWatcherDialog()   // v3.27：守望者岑望
            Game.EV_NPC_HERBALIST -> showHerbalistDialog()     // v4.63：药剂师白芷
            Game.EV_NPC_STORYTELLER -> showStorytellerDialog() // v4.63：说书人陆九章
            Game.EV_NPC_IMP -> showImpDialog()
            Game.EV_EVENT_ALTAR -> showAltarDialog()
            Game.EV_EVENT_SPRING -> showSpringDialog()
            Game.EV_EVENT_GAMBLER -> showGamblerDialog()
            Game.EV_EVENT_WELL -> showWellDialog()
            Game.EV_EVENT_PACT -> showPactDialog()
            Game.EV_EVENT_CURSE -> showCurseDialog()
            Game.EV_EVENT_REMNANT -> showRemnantDialog()   // v3.29：事件房第四批
            Game.EV_EVENT_FOUNDRY -> showFoundryDialog()
            Game.EV_EVENT_SCRIBE -> showScribeDialog()
            Game.EV_EVENT_RIFT -> showRiftDialog()   // v4.14：事件房第五批
            Game.EV_EVENT_SACRIFICE -> showSacrificeDialog()
            Game.EV_EVENT_CURSED_CHEST -> showCursedChestDialog()
            Game.EV_ELITE_CHOICE -> showEliteChoiceDialog()
            Game.EV_WORLD_CAMP -> showWorldCampDialog()   // v4.79：大地图营地
            Game.EV_WORLD_CAVE -> showWorldCaveDialog()   // v4.79：大地图地窟入口
            Game.EV_WORLD_EVENT -> showWorldEventDialog() // v4.82：大地图野外事件
            Game.EV_WORLD_GATE -> showWorldGateDialog()   // v4.82：大地图界门
        }
    }

    /**
     * v3.18：精英房抉择——首次踏入精英房时 Game 抬成 EV_ELITE_CHOICE（进门之前先报价）。
     * 三选项的数值结算全在 Game.resolveEliteChoice，这里只管呈现：祈福金币不足时按钮
     * 置灰（Game 侧 resolve 另有同口径守卫，置灰只是呈现）。关闭语义：每房只报价一次，
     * 返回键/点外部取消 = 按「直接挑战」落定（不接受加码），与其它事件「取消不消费、
     * 走开再回来重弹」的口径不同——抉择没有可走开重谈的物件本体，房门踏入即已报价；
     * onPause 兜底 dismiss 不触发 cancel 监听，事件不消费、回来后照常重弹。
     */
    private fun showEliteChoiceDialog() {
        val panel = dialogPanel()
        panel.addView(dialogTitle("⚔ 精英房 · 抉择"))
        panel.addView(TextView(this).apply {
            text = "这间房里盘踞着精英怪。开战之前，先选一种打法："
            textSize = UiKit.textBody
            setTextColor(UiKit.textMain)
            setLineSpacing(0f, 1.35f)
            setPadding(0, 0, 0, dp(4))
        })
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun choose(choice: Int) {
            if (game.resolveEliteChoice(choice) == 0) dialogRef[0]?.dismiss()
            else Toast.makeText(this, "金币不够，选不了祈福。", Toast.LENGTH_SHORT).show()
        }
        panel.addView(shopButton(
            "⚔ 直接挑战\n按平常打法迎战，不加码也不加奖。"
        ) { choose(Game.ELITE_CHOICE_DIRECT) })
        panel.addView(shopButton(
            "🩸 血战\n本房怪物生命 +25%，房内精英多一条词缀（已有两条则改攻击 +10%）；" +
                "回报：精英必掉改装件与防具，本房击杀经验 ×1.5。"
        ) { choose(Game.ELITE_CHOICE_BLOOD) })
        val blessBtn = shopButton(
            "🙏 祈福 — ${Game.ELITE_BLESS_COST} 金币（现有 🪙 ${game.gold}）\n" +
                "身处本房间且未清空时，你的伤害 +12%。"
        ) { choose(Game.ELITE_CHOICE_BLESS) }
        if (!game.eliteBlessAffordable()) { blessBtn.isEnabled = false; blessBtn.alpha = UiKit.disabledAlpha }
        panel.addView(blessBtn)
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { game.resolveEliteChoice(Game.ELITE_CHOICE_DIRECT) }
        dialog.setOnDismissListener { if (eventDialog === dialog) eventDialog = null }
        eventDialog = dialog
        dialog.show()
    }

    private fun showTalentDraftDialog() {
        val picks = game.eventTalents
        if (picks.isNullOrEmpty()) { game.eventTalents = null; game.pendingEvent = Game.EV_NONE; game.paused = false; return }
        // v1.7.5：系统列表 → 三张竖卡横排（流派色顶条+边框、天赋名、描述、已有层数），点卡即选
        // v2.9：连战兜底卡（伪 id）同弹窗渲染——金边 + 「连战奖励」标 + 卡面文案，标题换成奖励口径
        val panel = dialogPanel()
        val titleView = dialogTitle(
            if (picks.any { it >= Game.RUSH_CARD_GOLD }) "🏆 选择一份奖励" else "⭐ 升级！选择一项天赋")
        panel.addView(titleView)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dialogRef = arrayOfNulls<Dialog>(1)
        for ((idx, id) in picks.withIndex()) {
            val isRushCard = id >= Game.RUSH_CARD_GOLD
            val tree = if (isRushCard) -1 else Game.TALENT_TREE[id]
            val treeColor = when (tree) {
                0 -> UiKit.treeBullet
                1 -> UiKit.treeElem
                -1 -> UiKit.gold
                3 -> UiKit.treeExclusive   // v4.8：角色专属玫红边
                else -> UiKit.treeGeneral
            }
            val owned = game.talentCount(id)
            // v3.13：选这张正好集齐其系羁绊 → 卡片描金边（优先于流派色边框）
            val bondCritical = !isRushCard && Game.bondWouldActivate(game.talents, id)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(10))
                background = UiKit.strokeCardBg(this@MainActivity,
                    if (bondCritical) UiKit.gold else treeColor,
                    radiusDp = UiKit.cardRadiusDp, strokeDp = 3f)
                // v4.17：三卡等高（描述长短不再造成参差），封印钮靠弹性间隔沉底对齐
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    .apply { if (idx > 0) leftMargin = dp(8) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialogRef[0]?.dismiss()
                    game.resolveTalent(id)
                }
            }
            card.addView(View(this).apply {
                background = ColorDrawable(treeColor)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(4))
            })
            card.addView(TextView(this).apply {
                text = if (isRushCard) Game.RUSH_CARD_NAMES[id - Game.RUSH_CARD_GOLD] else Game.TALENT_NAMES[id]
                textSize = UiKit.textBody
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.textMain)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            })
            card.addView(TextView(this).apply {
                // v4.8：专属卡标「【骑士专属】」等角色标签，通用卡标流派
                text = when {
                    isRushCard -> "【连战奖励】"
                    Game.TALENT_CHAR[id] >= 0 -> "【${Game.CHAR_NAMES[Game.TALENT_CHAR[id]]}专属】"
                    else -> "【${Game.TALENT_TREE_NAMES[tree]}】"
                }
                textSize = UiKit.textMicro
                setTextColor(treeColor)
                gravity = Gravity.CENTER
                setPadding(0, dp(2), 0, 0)
            })
            card.addView(TextView(this).apply {
                text = if (isRushCard) Game.RUSH_CARD_DESC[id - Game.RUSH_CARD_GOLD] else Game.TALENT_DESC[id]
                textSize = UiKit.textSmall
                setTextColor(UiKit.textSub)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            })
            if (!isRushCard) {
                // v3.13：羁绊系别与集齐进度小字（临界时金字提示「选它激活羁绊！」）
                card.addView(TextView(this).apply {
                    text = Game.bondCardLine(game.talents, id)
                    textSize = UiKit.textMicro
                    if (bondCritical) { typeface = Typeface.DEFAULT_BOLD; setTextColor(UiKit.gold) }
                    else setTextColor(UiKit.textSub)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(6), 0, 0)
                })
            }
            if (owned > 0) {
                card.addView(TextView(this).apply {
                    text = "已有 ×$owned"
                    textSize = UiKit.textMicro
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(UiKit.gold)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(6), 0, 0)
                })
            }
            // v4.3：封印小钮（每局 3 次免费）——封掉这张、本局不再出现，卡位立即补抽；
            // 额度用完置灰并显示剩余。按钮自带点击消费，不触发整卡选卡。
            // 结算后 picks 变化 → handlePendingEvent 按新键重建对话框（羁绊金边随之重算）。
            if (!isRushCard) {
                card.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                })
                val seals = game.sealsLeft()
                card.addView(Button(this).apply {
                    text = "🚫 封印（剩 $seals）"
                    isAllCaps = false
                    textSize = UiKit.textMicro
                    setTextColor(UiKit.textSub)
                    background = UiKit.jellyBtn(this@MainActivity, UiKit.panelFill,
                        UiKit.strokeDark, UiKit.textSub, baseDp = 2f)
                    minHeight = dp(UiKit.minHitDp)   // v4.17 封印钮热区 34→48dp
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                    if (seals <= 0) { isEnabled = false; alpha = UiKit.disabledAlpha }
                    UiKit.pressFeedback(this)   // v4.20
                    setOnClickListener { game.sealTalentCard(idx) }
                })
            }
            row.addView(card)
        }
        panel.addView(row)
        // v4.20：三卡入场错峰（重抽/封印重建时同样播，给换卡一个明确反馈）
        UiKit.animateStaggerIn(this,
            (0 until row.childCount).map { row.getChildAt(it) }, uiAnimOn())
        // v4.3：重抽整组（首抽 30 金、同一 draft 内每次 +20，换新 draft 重置计价）；
        // 金币不足置灰。连战兜底奖励卡不可重抽（按钮不出现）。结算在 Game.rerollDraft，
        // 重抽后 picks/计价入对话框键 → 下一帧重建对话框刷新三卡与价格。
        if (!game.draftIsRushCards()) {
            val price = Game.draftRerollPrice(game.draftRerollCount)
            val rerollBtn = dialogJellyButton("🎲 重抽三张 — $price 金币（现有 🪙 ${game.gold}）") {
                game.rerollDraft()
            }
            if (game.gold < price) { rerollBtn.isEnabled = false; rerollBtn.alpha = UiKit.disabledAlpha }
            panel.addView(rerollBtn)
        }
        // v3.12：连战间歇——同一 Dialog 内嵌「轮间商店」页（选卡页 ⇄ 商店页换页，不另起
        // Dialog：handlePendingEvent 的 eventDialog/lastDialogKey 只认这一张，另起会串话）。
        // 购物时机 = 间歇 draft 对话框打开期间：先逛商店再选卡，选完最后一张卡即开下一轮、
        // 商店随间歇结束自然消失（下一轮战斗中无任何商店入口，Game.buyFromRushShop 亦有闸）。
        // 数值结算全在 Game 侧（价格/限购/增益待生效），这里只管呈现与刷新。
        if (game.isRush() && game.rushIntermission) {
            val shopBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val shopGold = TextView(this).apply {
                textSize = UiKit.textBody
                setTextColor(UiKit.gold)
            }
            val shopList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            shopBox.addView(shopGold)
            shopBox.addView(UiKit.listScroll(this, shopList, maxFrac = 0.42f))
            panel.addView(shopBox)
            val draftTitle = titleView.text.toString()
            lateinit var toggleBtn: Button
            fun refreshShop() {
                shopGold.text = "你的金币：🪙 ${game.gold}（第 ${game.rushRound} 轮间歇 · 价格随轮次上涨）"
                shopList.removeAllViews()
                fun buy(label: String, kind: Int) {
                    shopList.addView(shopButton(label) {
                        val msg = game.buyFromRushShop(kind)
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        refreshShop()
                    })
                }
                buy("🧪 治疗药水 — ${game.rushShopPriceNow(Game.RUSH_SHOP_POTION_BASE)} 金币（现有 ${game.potions} 瓶）", 0)
                buy(if (game.rushShopBathUsed) "✨ 圣光沐浴 — 本间歇已购（限 1 次）"
                    else "✨ 圣光沐浴（生命全回复）— ${game.rushShopPriceNow(Game.RUSH_SHOP_BATH_BASE)} 金币（每间歇限 1 次）", 1)
                buy(if (game.reviveCoin) "🪙 复活币 — 已持有（限持 1 枚）"
                    else "🪙 复活币 — ${game.rushShopPriceNow(Game.RUSH_SHOP_REVIVE_BASE)} 金币（死亡时以 50% 血量复活一次）", 2)
                buy("🔩 随机改装件 — ${game.rushShopPriceNow(Game.RUSH_SHOP_MOD_BASE)} 金币（本间歇已购 ${game.rushShopModsBought}/${Game.RUSH_SHOP_MOD_LIMIT}）", 3)
                val buffPrice = game.rushShopPriceNow(Game.RUSH_SHOP_BUFF_BASE)
                if (game.rushBuffPending != Game.RUSH_BUFF_NONE) {
                    shopList.addView(shopButton("⚡ 增益已购【${Game.RUSH_BUFF_NAMES[game.rushBuffPending]}】— 下一轮全程生效") {
                        Toast.makeText(this, "本间歇已经买过增益了。", Toast.LENGTH_SHORT).show()
                    })
                } else {
                    buy("🔥 增益·狂怒（下一轮伤害 +15%）— $buffPrice 金币", 4)
                    buy("💨 增益·疾风（下一轮移速 +10%）— $buffPrice 金币", 5)
                    buy("🛡 增益·坚韧（下一轮受伤 −10%）— $buffPrice 金币", 6)
                }
            }
            var shopShown = false
            toggleBtn = dialogJellyButton("🛒 轮间商店（🪙 ${game.gold}）") {
                shopShown = !shopShown
                row.visibility = if (shopShown) View.GONE else View.VISIBLE
                shopBox.visibility = if (shopShown) View.VISIBLE else View.GONE
                titleView.text = if (shopShown) "🛒 轮间商店" else draftTitle
                toggleBtn.text = if (shopShown) "⬅ 返回选奖励" else "🛒 轮间商店（🪙 ${game.gold}）"
                if (shopShown) refreshShop()
            }
            panel.addView(toggleBtn)
        }
        val dialog = panelDialog(panel, cancelable = false)
        dialogRef[0] = dialog
        dialog.setOnDismissListener { if (eventDialog === dialog) eventDialog = null }
        eventDialog = dialog
        dialog.show()
    }

    /** 武器卡（v1.7.5）：glyph 图标 + 品质色边框 + 名称/数值 + 强弱角标；宝箱与掉落共用。 */
    private fun weaponCard(
        w: Weapon, header: String?, badge: String?, badgeColor: Int,
        onClick: (() -> Unit)?
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = UiKit.strokeCardBg(this@MainActivity,
                Game.RARITY_COLORS[w.rarity], radiusDp = UiKit.cardRadiusDp, strokeDp = 3f)
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        if (header != null) {
            card.addView(TextView(this).apply {
                text = header
                textSize = UiKit.textMicro
                setTextColor(UiKit.textSub)
                gravity = Gravity.CENTER
            })
        }
        card.addView(itemIconView(w, null).apply {
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(2) }
        })
        card.addView(TextView(this).apply {
            text = w.displayName()
            textSize = UiKit.textSmall
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Game.RARITY_COLORS[w.rarity])
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = w.describe(game.level)
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 0)
        })
        // v1.8：当前武器卡上标注锻造等级（锻造是整局乘区，换武器不失效）
        if (w === game.weapon && game.forgeLevel > 0) {
            card.addView(TextView(this).apply {
                text = "锻造 +${game.forgeLevel}（伤害 +${game.forgeLevel * 12}%）"
                textSize = UiKit.textMicro
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(UiKit.gold)
                gravity = Gravity.CENTER
                setPadding(0, dp(3), 0, 0)
            })
        }
        if (badge != null) {
            card.addView(TextView(this).apply {
                text = badge
                textSize = UiKit.textMicro
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(badgeColor)
                gravity = Gravity.CENTER
                setPadding(0, dp(5), 0, 0)
            })
        }
        return card
    }

    /** v4.60 防具图形图标（用户指定：不要文字当图标）：Canvas 画 DropIcons
     *  品质框 + 槽位轮廓（头盔/胸甲/护腿/战靴），与地面掉落/背包同源；
     *  空槽画灰框轮廓。contentDescription 给 TalkBack 槽位名。 */
    private fun armorIconView(slot: Int, rarity: Int, setId: Int, sizeDp: Int, forgeLv: Int = 0): View =
        object : View(this) {
            init {
                contentDescription = Game.SLOT_NAMES[slot]
                layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            }
            override fun onDraw(canvas: Canvas) {
                val s = minOf(width, height).toFloat() * 0.86f
                DropIcons.drawFrame(canvas, width / 2f, height / 2f, s,
                    rarity.coerceAtLeast(0), setId, 0f)
                DropIcons.drawArmorShape(canvas, width / 2f, height / 2f, s, slot, rarity, setId, forgeLv)
            }
        }

    /** v2.7：防具卡（v4.60 起槽位图形图标替代文字字形）。 */
    private fun armorCard(
        p: ArmorPiece, header: String?, badge: String?, badgeColor: Int,
        onClick: (() -> Unit)?
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = UiKit.strokeCardBg(this@MainActivity,
                Game.RARITY_COLORS[p.rarity], radiusDp = UiKit.cardRadiusDp, strokeDp = 3f)
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        if (header != null) {
            card.addView(TextView(this).apply {
                text = header
                textSize = UiKit.textMicro
                setTextColor(UiKit.textSub)
                gravity = Gravity.CENTER
            })
        }
        card.addView(armorIconView(p.slot, p.rarity, p.setId, 56, p.forgeLv))   // v4.60 图形图标
        card.addView(TextView(this).apply {
            text = p.displayName()
            textSize = UiKit.textSmall
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Game.RARITY_COLORS[p.rarity])
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = p.describe()
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 0)
        })
        if (badge != null) {
            card.addView(TextView(this).apply {
                text = badge
                textSize = UiKit.textMicro
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(badgeColor)
                gravity = Gravity.CENTER
                setPadding(0, dp(5), 0, 0)
            })
        }
        return card
    }

    private fun showWeaponChestDialog() {
        val choices = game.eventWeapons
        if (choices.isNullOrEmpty()) { game.resolveWeaponChoice(null); return }
        // v1.7.5：系统列表 → 三张武器卡横排 + 「都不换」弱按钮（回调与旧版一致）
        val panel = dialogPanel()
        panel.addView(dialogTitle("⚔ 武器宝箱：三选一"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dialogRef = arrayOfNulls<Dialog>(1)
        val cur = game.weapon.power * Game.WP_DMG_MUL[game.weapon.type]
        for ((idx, w) in choices.withIndex()) {
            // v2.7：防具卡占的格改画防具卡（防御差值对当前同槽件标红绿），点选走 resolveArmorChoice
            // v2.8：差值按「有效防御」（基础 + 强化加成）比，与总防御口径一致
            val ap = game.eventArmor
            if (idx == game.eventArmorSlot && ap != null) {
                val curDef = game.armorPieces[ap.slot]?.effDef() ?: 0
                val badge = when {
                    ap.effDef() > curDef -> "防御 +${ap.effDef() - curDef}"
                    ap.effDef() < curDef -> "防御 ${ap.effDef() - curDef}"
                    else -> "防御相同"
                }
                val badgeColor = if (ap.effDef() > curDef) UiKit.upGreen else UiKit.textWeak
                val card = armorCard(ap, "防具", badge, badgeColor) {
                    dialogRef[0]?.dismiss()
                    game.resolveArmorChoice()
                }
                card.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (idx > 0) leftMargin = dp(8) }
                row.addView(card)
                continue
            }
            val nw = w.power * Game.WP_DMG_MUL[w.type]
            val badge = when {
                nw > cur -> "↑更强"
                nw < cur -> "↓较弱"
                else -> null
            }
            val badgeColor = if (nw > cur) UiKit.upGreen else UiKit.textWeak
            val card = weaponCard(w, null, badge, badgeColor) {
                dialogRef[0]?.dismiss()
                game.resolveWeaponChoice(w)
            }
            card.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { if (idx > 0) leftMargin = dp(8) }
            row.addView(card)
        }
        panel.addView(row)
        panel.addView(dialogJellyButton("都不换") {
            dialogRef[0]?.dismiss()
            game.resolveWeaponChoice(null)
        })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { game.resolveWeaponChoice(null) }
        dialog.setOnDismissListener { if (eventDialog === dialog) eventDialog = null }
        eventDialog = dialog
        dialog.show()
    }

    private fun showDropDialog() {
        val item = game.eventItem ?: run { game.resolveDropSwap(false); return }
        val w = item.weapon ?: run { game.resolveDropSwap(false); return }
        // v1.7.5：一段话对比 → 新/旧双卡并排 + 两个果冻按钮（回调与旧版一致）
        val panel = dialogPanel()
        panel.addView(dialogTitle("发现武器"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val newCard = weaponCard(w, "新武器", null, UiKit.upGreen, null)
        newCard.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(newCard)
        val curCard = weaponCard(game.weapon, "当前武器", null, UiKit.upGreen, null)
        curCard.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { leftMargin = dp(8) }
        row.addView(curCard)
        panel.addView(row)
        panel.addView(TextView(this).apply {
            text = "换上新武器吗？（换下的会留在原地，也可先放入背包）"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        })
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("换上它", primary = true) {
            dialogRef[0]?.dismiss()
            game.resolveDropSwap(true)
        })
        panel.addView(dialogJellyButton("保持当前") {
            dialogRef[0]?.dismiss()
            game.resolveDropSwap(false)
        })
        // v3.9：第三选项——放入背包（满包时置灰文案且不关窗、只提示，玩家可改选换装或离开）
        panel.addView(dialogJellyButton(
            if (game.backpackFree() > 0) "放入背包" else "背包已满（${Game.BACKPACK_CAP} 格）") {
            if (game.backpackFree() > 0) {
                dialogRef[0]?.dismiss()
                game.resolveDropToBackpack()
            } else {
                Toast.makeText(this, "背包已满，先在暂停菜单腾个位置", Toast.LENGTH_SHORT).show()
            }
        })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { game.resolveDropSwap(false) }
        dialog.setOnDismissListener { if (eventDialog === dialog) eventDialog = null }
        eventDialog = dialog
        dialog.show()
    }

    /** v2.8：对比卡套装变化文案——按「假设换上新件」的四槽快照数件数，与现状对比。
     *  新件有套装时必给一行（件数不变也给，如「套装：守望者 2 件」）；旧件是另一套且会掉件时再补一行。 */
    private fun armorSetChangeText(newPiece: ArmorPiece, cur: ArmorPiece?): String? {
        val lines = ArrayList<String>()
        val after = game.armorPieces.copyOf()
        after[newPiece.slot] = newPiece
        fun countIn(arr: Array<ArmorPiece?>, s: Int) = arr.count { it?.setId == s }
        val ns = newPiece.setId
        if (ns >= 0) {
            val before = game.setCount(ns); val aft = countIn(after, ns)
            lines.add(if (aft != before) "套装：${Game.SET_NAMES[ns]} $before→$aft 件"
                      else "套装：${Game.SET_NAMES[ns]} $aft 件")
        }
        val cs = cur?.setId ?: -1
        if (cs >= 0 && cs != ns) {
            val before = game.setCount(cs); val aft = countIn(after, cs)
            if (aft != before) lines.add("套装：${Game.SET_NAMES[cs]} $before→$aft 件")
        }
        return if (lines.isEmpty()) null else lines.joinToString(" · ")
    }

    /** v2.7：地面防具对比卡（与武器版同构：新/旧双卡并排，防御差值标红绿，词条全文并排）。 */
    private fun showArmorDropDialog() {
        val item = game.eventItem ?: run { game.resolveArmorSwap(false); return }
        val p = item.armor ?: run { game.resolveArmorSwap(false); return }
        val cur = game.armorPieces[p.slot]
        val panel = dialogPanel()
        panel.addView(dialogTitle("发现防具"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // v2.8：差值按有效防御（含强化加成）比，与总防御口径一致
        val badge = when {
            cur == null -> "空槽"
            p.effDef() > cur.effDef() -> "防御 +${p.effDef() - cur.effDef()}"
            p.effDef() < cur.effDef() -> "防御 ${p.effDef() - cur.effDef()}"
            else -> "防御相同"
        }
        val badgeColor = if (cur == null || p.effDef() > cur.effDef()) UiKit.upGreen else UiKit.textWeak
        val newCard = armorCard(p, "新防具", badge, badgeColor, null)
        newCard.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(newCard)
        if (cur != null) {
            val curCard = armorCard(cur, "当前${Game.SLOT_NAMES[p.slot]}", null, UiKit.upGreen, null)
            curCard.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(8) }
            row.addView(curCard)
        }
        panel.addView(row)
        // v2.8：套装变化小字一行（换上后各相关套装的件数变化），不撑卡片
        val setChange = armorSetChangeText(p, cur)
        if (setChange != null) {
            panel.addView(TextView(this).apply {
                text = setChange
                textSize = UiKit.textSmall
                setTextColor(UiKit.gold)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            })
        }
        panel.addView(TextView(this).apply {
            text = "换上新防具吗？（换下的会留在原地，也可先放入背包）"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        })
        val dialogRef = arrayOfNulls<Dialog>(1)
        panel.addView(dialogJellyButton("换上它", primary = true) {
            dialogRef[0]?.dismiss()
            game.resolveArmorSwap(true)
        })
        panel.addView(dialogJellyButton("保持当前") {
            dialogRef[0]?.dismiss()
            game.resolveArmorSwap(false)
        })
        // v3.9：第三选项——放入背包（口径同武器版：满包置灰、不关窗只提示）
        panel.addView(dialogJellyButton(
            if (game.backpackFree() > 0) "放入背包" else "背包已满（${Game.BACKPACK_CAP} 格）") {
            if (game.backpackFree() > 0) {
                dialogRef[0]?.dismiss()
                game.resolveArmorToBackpack()
            } else {
                Toast.makeText(this, "背包已满，先在暂停菜单腾个位置", Toast.LENGTH_SHORT).show()
            }
        })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { game.resolveArmorSwap(false) }
        dialog.setOnDismissListener { if (eventDialog === dialog) eventDialog = null }
        eventDialog = dialog
        dialog.show()
    }

    private fun showMerchantDialog() {
        gachaTenArmedAt = 0L // v4.73：每次打开商人面板十连确认态清零，防跨面板误触
        // v1.7.5：AlertDialog → 游戏内面板（标题/金币行/商品区/离开键同面板），购买回调不变
        val panel = dialogPanel()
        panel.addView(dialogTitle("🧙 神秘商人"))
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val goldView = TextView(this).apply {
            text = "你的金币：🪙 ${game.gold}"
            textSize = UiKit.textBody
            setTextColor(UiKit.gold)
        }
        content.addView(goldView)
        panel.addView(UiKit.listScroll(this, content))

        val dialogRef = arrayOfNulls<Dialog>(1)
        fun refresh() {
            goldView.text = "你的金币：🪙 ${game.gold}"
            content.removeViews(1, content.childCount - 1)
            val sw = game.shopWeapon
            if (sw != null && !game.shopWeaponSold) {
                content.addView(gearShopRow(sw, null,
                    "${sw.displayName()}  ${UiLogic.compareMark(sw.approxDamage(game.level) - game.weapon.approxDamage(game.level))} — ${game.shopPrice(game.shopWeaponPrice)} 金币\n${sw.describe(game.level)}",
                    dimmed = game.gold < game.shopPrice(game.shopWeaponPrice)
                ) {
                    val msg = game.buyFromShop(0)
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    if (game.shopWeaponSold) {
                        game.closeMerchantEvent()
                        dialogRef[0]?.dismiss()
                    } else {
                        refresh()
                    }
                })
            }
            // v1.15：商店改装件货位（买下进背包，暂停菜单「改装」装配）
            if (game.shopMod in Game.MOD_NAMES.indices && !game.shopModSold) {
                content.addView(shopButton(
                    "🔩 ${Game.MOD_NAMES[game.shopMod]} — ${game.shopPrice(Game.MOD_SHOP_PRICE)} 金币（改装件）\n${Game.MOD_DESC[game.shopMod]}",
                    dimmed = game.gold < game.shopPrice(Game.MOD_SHOP_PRICE)
                ) {
                    val msg = game.buyFromShop(3)
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    refresh()
                })
            }
            // v2.7：商店防具货位（买下直接穿上，旧件掉在脚下；行内标注当前同槽件便于对比）
            val sa = game.shopArmor
            if (sa != null && !game.shopArmorSold) {
                content.addView(gearShopRow(null, sa,
                    "${sa.displayName()}  ${UiLogic.compareMarkOrNew(sa.effDef() - (game.armorPieces[sa.slot]?.effDef() ?: 0), game.armorPieces[sa.slot] == null)} — ${game.shopPrice(game.shopArmorPrice)} 金币（防具）\n${sa.describe()}\n当前${Game.SLOT_NAMES[sa.slot]}：${game.armorPieces[sa.slot]?.describe() ?: "（空）"}",
                    dimmed = game.gold < game.shopPrice(game.shopArmorPrice)
                ) {
                    val msg = game.buyFromShop(4)
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    refresh()
                })
            }
            if (game.shopPotionLeft > 0) {
                content.addView(shopButton(
                    "🧪 治疗药水 — ${game.shopPrice(game.shopPotionPriceNow())} 金币（剩 ${game.shopPotionLeft} 瓶，现有 ${game.potions} 瓶）",
                    dimmed = UiLogic.shopDimmed(game.gold, game.shopPrice(game.shopPotionPriceNow()))   // v4.77 买不起置灰全覆盖
                ) {
                    val msg = game.buyFromShop(1)
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    refresh()
                })
            }
            // v3.15：商店药剂货位（每店一种、按名展示；满库存由 Game 侧拒绝）
            val se = game.shopElixir
            if (se in Game.ELIX_NAMES.indices && !game.shopElixirSold) {
                content.addView(shopButton(
                    "🧫 ${Game.ELIX_NAMES[se]} — ${game.shopPrice(Game.SHOP_ELIXIR_PRICE)} 金币（药剂，现有 ${game.elixirCount(se)}/${game.elixirCap(se)} 瓶）\n${Game.ELIX_DESC[se]}",
                    dimmed = UiLogic.shopDimmed(game.gold, game.shopPrice(Game.SHOP_ELIXIR_PRICE))
                ) {
                    val msg = game.buyFromShop(5)
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    refresh()
                })
            }
            if (!game.shopReviveSold && !game.reviveCoin) {
                content.addView(shopButton(
                    "🪙 复活币 — ${game.shopPrice(game.SHOP_REVIVE_PRICE)} 金币（死亡时以 50% 血量复活一次）",
                    dimmed = UiLogic.shopDimmed(game.gold, game.shopPrice(game.SHOP_REVIVE_PRICE))
                ) {
                    val msg = game.buyFromShop(2)
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    refresh()
                })
            }

            // v4.70：扭蛋机（概率/保底/品质封顶全公示，热区同 shopButton ≥48dp）
            content.addView(shopButton(
            "🎰 扭蛋机 — ${game.gachaPrice()} 金币/抽（保底 ${game.gachaPity}/${Game.GACHA_PITY_AT}）\n" +
            "武器25%·防具15%·药剂15%·材料包30%·药水+返金15%；连续4抽未出装备第5抽必出；品质最高稀有，落地拾取",
            dimmed = game.gold < game.gachaPrice()
            ) {
            val msg = game.pullGacha()
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            refresh()
            })
            // v4.72：扭蛋十连（不打折 10×单价，金币不足抽到哪算哪，汇总播报）
            // v4.73：十连二次确认——首点只进入待确认态（按钮变文案明示实扣，5 秒内
            // 再点才真抽），防连点单抽误触十连大额扣金；金币不足一抽直接报不够。
            val tenArmed = gachaTenArmedAt > 0L &&
                System.currentTimeMillis() - gachaTenArmedAt < 5000L
            content.addView(shopButton(
            if (tenArmed)
                "⚠️ 再点一次确认十连 — 实扣 ${minOf(10, game.gold / game.gachaPrice()) * game.gachaPrice()} 金币（5 秒内有效）"
            else
                "🎰 扭蛋十连 — ${game.gachaPrice() * 10} 金币（不打折，保底照常累计）\n" +
                "逐抽同单抽概率/保底/品质封顶；装备散落脚下" +
                if (game.gold < game.gachaPrice() * 10)
                    "（当前金币可抽 ${game.gold / game.gachaPrice()} 次）" else "",
            dimmed = game.gold < game.gachaPrice()
            ) {
            // v4.73 国际版审查 P1 修复：确认态只按点击时状态重算，不信任渲染期
            // tenArmed 捕获值（旧回调/未重建按钮时防首点态误扣）；超时自动重新待确认。
            val armedNow = gachaTenArmedAt > 0L &&
                System.currentTimeMillis() - gachaTenArmedAt < 5000L
            if (game.gold < game.gachaPrice()) {
                gachaTenArmedAt = 0L
                Toast.makeText(this, "金币不够（扭蛋需要 ${game.gachaPrice()}/抽）。", Toast.LENGTH_SHORT).show()
            } else if (!armedNow) {
                gachaTenArmedAt = System.currentTimeMillis()
                refresh()
            } else {
                gachaTenArmedAt = 0L
                val msg = game.pullGachaTimes(10)
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refresh()
            }
            })
            // v4.70：雇佣兵（未雇佣显示本层职业报价；已雇佣切换治疗/解雇）
            if (game.mercAlive()) {
            content.addView(shopButton(
            "⚔ 雇佣兵 ${Game.MERC_NAMES[game.mercKind]}（血量 ${game.mercHp}/${game.mercMaxHp}·单次伤害 ${game.mercDmg}）\n" +
            "治疗回满 — ${game.shopPrice(Game.MERC_HEAL_PRICE)} 金币（跨层跟随至阵亡）",
            dimmed = game.gold < game.shopPrice(Game.MERC_HEAL_PRICE) || game.mercHp >= game.mercMaxHp
            ) {
            val msg = game.healMerc()
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            refresh()
            })
            content.addView(shopButton("⚔ 解雇 ${Game.MERC_NAMES[game.mercKind]}（免费，不返金币）") {
            val msg = game.dismissMercByPlayer()
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            refresh()
            })
            } else {
            val mk = game.mercOfferKind()
            content.addView(shopButton(
            "⚔ 雇佣 ${Game.MERC_NAMES[mk]} — ${game.mercPrice()} 金币\n" +
            "血量为你上限60%·伤害为武器结算${(Game.MERC_DMG_FRAC[mk]*100).toInt()}%快照；跨层跟随助战，阵亡不可复活，同时最多1名",
            dimmed = game.gold < game.mercPrice()
            ) {
            val msg = game.hireMerc()
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            refresh()
            })
            }

            if (content.childCount == 1) {
                content.addView(TextView(this).apply {
                    text = "（想要的都买完了）"
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(10), 0, dp(6))
                })
            }
        }
        panel.addView(dialogJellyButton("离开") {
            game.closeMerchantEvent()
            dialogRef[0]?.dismiss()
        })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { game.closeMerchantEvent() }
        dialog.setOnDismissListener { if (eventDialog === dialog) eventDialog = null }
        eventDialog = dialog
        refresh()
        dialog.show()
    }

    /** v4.9：黑市面板（复用商店面板语言）——三件保底稀有货、每件限购一次；
     *  买空后商人消失，面板留一句收摊台词。购买结算全在 Game.buyFromBlackMarket。 */
    private fun showBlackMarketDialog() {
        val panel = dialogPanel()
        panel.addView(dialogTitle("🌑 影商·无面"))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val goldView = TextView(this).apply {
            text = "你的金币：🪙 ${game.gold}"
            textSize = UiKit.textBody
            setTextColor(UiKit.gold)
        }
        content.addView(goldView)
        content.addView(TextView(this).apply {
            text = "「影子里的货，只卖识货的人。每件只此一件，价钱不讲。」"
            textSize = UiKit.textSmall
            setTextColor(UiKit.textSub)
            setPadding(0, dp(4), 0, dp(4))
        })
        panel.addView(UiKit.listScroll(this, content))
        val dialogRef = arrayOfNulls<Dialog>(1)
        fun refresh() {
            goldView.text = "你的金币：🪙 ${game.gold}"
            content.removeViews(2, content.childCount - 2)
            if (!game.hasBlackMarket) {
                content.addView(TextView(this).apply {
                    text = "（影商收起摊子，融进了影子里。）"
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(10), 0, dp(6))
                })
                return
            }
            for ((idx, good) in game.blackGoods.withIndex()) {
                if (good.sold) continue
                val label = when (good.kind) {
                    Game.BM_WEAPON -> "${good.weapon!!.displayName()} — ${good.price} 金币（传说武器）\n${good.weapon!!.describe(game.level)}"
                    Game.BM_ARMOR -> "${good.armor!!.displayName()} — ${good.price} 金币（史诗防具）\n${good.armor!!.describe()}\n当前${Game.SLOT_NAMES[good.armor!!.slot]}：${game.armorPieces[good.armor!!.slot]?.describe() ?: "（空）"}"
                    Game.BM_MODS -> "🔩 改装件【${Game.MOD_NAMES[good.mod1]}】+【${Game.MOD_NAMES[good.mod2]}】 — ${good.price} 金币（两件）\n${Game.MOD_DESC[good.mod1]} / ${Game.MOD_DESC[good.mod2]}"
                    else -> "🧫 ${Game.ELIX_NAMES[Game.ELIX_BIG]} — ${good.price} 金币（大药剂，现有 ${game.elixirCount(Game.ELIX_BIG)}/${game.elixirCap(Game.ELIX_BIG)} 瓶）\n${Game.ELIX_DESC[Game.ELIX_BIG]}"
                }
                val buyAction = {
                    val msg = game.buyFromBlackMarket(idx)
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    refresh()
                }
                if (good.kind == Game.BM_WEAPON || good.kind == Game.BM_ARMOR)
                    content.addView(gearShopRow(good.weapon, good.armor, label,
                        dimmed = game.gold < good.price, onClick = buyAction))
                else
                    content.addView(shopButton(label, dimmed = game.gold < good.price, onClick = buyAction))
            }
            if (content.childCount == 2) {
                content.addView(TextView(this).apply {
                    text = "（想要的都买完了）"
                    textSize = UiKit.textBody
                    setTextColor(UiKit.textSub)
                    setPadding(0, dp(10), 0, dp(6))
                })
            }
        }
        panel.addView(dialogJellyButton("离开") {
            game.closeBlackMarketEvent()
            dialogRef[0]?.dismiss()
        })
        val dialog = panelDialog(panel)
        dialogRef[0] = dialog
        dialog.setOnCancelListener { game.closeBlackMarketEvent() }
        dialog.setOnDismissListener { if (eventDialog === dialog) eventDialog = null }
        eventDialog = dialog
        refresh()
        dialog.show()
    }

    // ---------------- v1.8：NPC 对话 ----------------

    /**
     * NPC 对话骨架：单个 Dialog 内按「节点」刷新（台词行 + 选项按钮区），不叠多层 Dialog
     * （设计稿 4.2）。数值结算全在 Game 侧（tryForge / resolveVeteranHelp / resolveImpReward），
     * 这里只管呈现。关闭语义与商人一致：取消（返回键/点外部）走 closeNpcEvent；
     * onPause 兜底 dismiss 不消费事件，回来后 handlePendingEvent 会重弹。
     */
    private inner class NpcTalk(title: String) {
        private val lineView = TextView(this@MainActivity).apply {
            textSize = UiKit.textBody
            setTextColor(UiKit.textMain)
            setLineSpacing(0f, 1.35f)
            setPadding(0, 0, 0, dp(4))
        }
        private val btnBox = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
        }
        // v4.64：装备图标行（铁匠防具强化/洗练、诅咒箱二选一等节点用图形图标）
        private val iconRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        // v4.14：按钮区套滚动容器——献祭祭坛选件最多 12 个按钮，小屏不溢出；
        // 选项少时 WRAP_CONTENT 高度与旧版一致（node() 按选项数封顶）
        private val btnScroll = ScrollView(this@MainActivity).apply { addView(btnBox) }
        val dialog: Dialog

        init {
            val panel = dialogPanel()
            panel.addView(dialogTitle(title))
            panel.addView(iconRow)
            panel.addView(lineView)
            panel.addView(btnScroll)
            dialog = panelDialog(panel)
            dialog.setOnCancelListener { game.closeNpcEvent() }
            dialog.setOnDismissListener { if (eventDialog === dialog) eventDialog = null }
            eventDialog = dialog
        }

        fun node(line: String, vararg opts: Pair<String, () -> Unit>) {
            iconRow.visibility = View.GONE; iconRow.removeAllViews()
            lineView.text = line
            btnBox.removeAllViews()
            for ((label, fn) in opts) btnBox.addView(dialogJellyButton(label) { fn() })
            btnScroll.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (opts.size > 6) minOf(dp(360),
                    (resources.displayMetrics.heightPixels * 0.50f).toInt())
                else ViewGroup.LayoutParams.WRAP_CONTENT)
            btnScroll.scrollTo(0, 0)
        }

        /** v4.64：带装备图形图标的节点（图标在台词上方横排）。 */
        fun nodeWithIcons(line: String, icons: List<View>,
                          vararg opts: Pair<String, () -> Unit>) {
            node(line, *opts)
            if (icons.isNotEmpty()) {
                iconRow.visibility = View.VISIBLE
                for (v in icons) iconRow.addView(v)
            }
        }

        fun close() {
            game.closeNpcEvent()
            dialog.dismiss()
        }

        fun show() = dialog.show()
    }

    /**
     * v3.27：成就「四海故交」的相遇登记——四位 NPC 的对话打开时各调一次，
     * 以 prefs 的 npc_met_* 跨局标记集齐判定（咪噜在 showImpDialog 的笼子/再遇
     * 两条路径都会打开对话，统一在函数入口登记）。集齐即解锁（achUnlock 自带防重）。
     */
    private fun noteNpcMet(key: String) {
        if (!prefs.getBoolean("npc_met_$key", false)) {
            prefs.edit().putBoolean("npc_met_$key", true).apply()
        }
        if (prefs.getBoolean("npc_met_smith", false) &&
            prefs.getBoolean("npc_met_veteran", false) &&
            prefs.getBoolean("npc_met_imp", false) &&
            prefs.getBoolean("npc_met_watcher", false)) {
            achUnlock(Game.ACH_NPC_ALL)
            // v4.63：六位全相遇另立新成就（旧「四海故交」不回收、口径不改）
            if (prefs.getBoolean("npc_met_herbalist", false) &&
                prefs.getBoolean("npc_met_storyteller", false)) {
                achUnlock(Game.ACH_NPC_ALL6)
            }
        }
    }

    /** 铁匠 · 崔三娘：开刃 3 级（50/90/150 金币，伤害 +12%/级），付费服务不限次。
     *  v2.8：另加「强化防具」节点——四槽逐件强化（每件 +3 封顶，与开刃分开计级计价，
     *  委托免费共用一份：玩家先执行哪种就消费在哪种，见 Game.tryForgeArmor）。 */
    private fun showSmithDialog() {
        val talk = NpcTalk("🔨 铁匠 · 崔三娘")
        noteNpcMet("smith")   // v3.27：「四海故交」相遇登记
        val firstTime = !game.smithMet
        game.smithMet = true

        fun leaveNode() {
            talk.node("崔三娘：「${StoryText.SMITH_LEAVE}」", "离开" to { talk.close() })
        }
        var optionsNode: () -> Unit = {}
        var forgeNode: (String?) -> Unit = {}
        forgeNode = { feedback ->
            val lvl = game.forgeLevel
            val status = if (lvl >= 3) {
                "已开刃至顶（+36%）"
            } else {
                "开刃进度：$lvl / 3 级（当前全部武器伤害 +${lvl * 12}%）· 你的金币：🪙 ${game.gold}"
            }
            val line = (if (feedback != null) "崔三娘：「$feedback」\n\n" else "") + status
            if (lvl >= 3) {
                talk.node(line, "返回" to { optionsNode() })
            } else {
                talk.node(line,
                    "开刃 · 第 ${lvl + 1} 级（伤害 +12%）— ${if (game.forgeFree) "免费（委托奖励）" else "${game.forgePrice()} 金币"}" to {
                        when (game.tryForge()) {
                            0 -> forgeNode(
                                if (lvl == 0) StoryText.SMITH_FORGE_FIRST + "\n" + StoryText.SMITH_FORGE_OK
                                else StoryText.SMITH_FORGE_OK
                            )
                            1 -> forgeNode(StoryText.SMITH_FORGE_POOR)
                            else -> forgeNode(null)
                        }
                    },
                    "返回" to { optionsNode() })
            }
        }
        // v2.8：防具强化节点——四槽当前件逐件列（名/强化级/有效防御），可强化的各给一个按钮
        var armorForgeNode: (String?) -> Unit = {}
        armorForgeNode = { feedback ->
            val sb = StringBuilder()
            if (feedback != null) sb.append("崔三娘：「$feedback」\n\n")
            sb.append("防具强化：每件最高 +3 级（每级 +基础防御的 12%），强化跟件走、换装不转移。与开刃分开计价。· 你的金币：🪙 ${game.gold}")
            val opts = ArrayList<Pair<String, () -> Unit>>()
            for (slot in Game.SLOT_NAMES.indices) {
                val p = game.armorPieces[slot]
                if (p == null) {
                    sb.append("\n${Game.SLOT_NAMES[slot]}：（空）")
                    continue
                }
                sb.append("\n${p.displayName()}${if (p.forgeLv > 0) "（强化 +${p.forgeLv}）" else ""} · 防御 ${p.effDef()}")
                if (p.forgeLv < Game.ARMOR_FORGE_MAX) {
                    val gain = maxOf(1, (p.def * Game.ARMOR_FORGE_DEF_FRAC).roundToInt())
                    val price = game.armorForgePrice(p)
                    opts.add("强化${Game.SLOT_NAMES[slot]} · 第 ${p.forgeLv + 1} 级（防御 +$gain）— ${if (game.forgeFree) "免费（委托奖励）" else "$price 金币"}" to {
                        when (game.tryForgeArmor(slot)) {
                            0 -> armorForgeNode(StoryText.SMITH_FORGE_OK)
                            1 -> armorForgeNode(StoryText.SMITH_FORGE_POOR)
                            else -> armorForgeNode(null)
                        }
                    })
                }
            }
            opts.add("返回" to { optionsNode() })
            talk.nodeWithIcons(sb.toString(),
                game.armorPieces.filterNotNull().map { itemIconView(null, it) },
                *opts.toTypedArray())
        }
        // v3.9：洗点节点——已分配属性点全退回未分配池（100 金币，委托免费不适用）
        var respecNode: (String?) -> Unit = {}
        respecNode = { feedback ->
            val spent = game.attrs.sum()
            val head = if (feedback != null) "崔三娘：「$feedback」\n\n" else ""
            if (spent <= 0) {
                talk.node(head + "崔三娘：「${StoryText.SMITH_RESPEC_NONE}」",
                    "返回" to { optionsNode() })
            } else {
                talk.node(head + "洗点：把已分配的 $spent 点属性全部退回，重新分配。收费 ${Game.RESPEC_PRICE} 金币（委托的免费锻造不算在这儿）。· 你的金币：🪙 ${game.gold}",
                    "洗点（${Game.RESPEC_PRICE} 金币）" to {
                        when (game.tryRespec()) {
                            0 -> respecNode(StoryText.SMITH_RESPEC_OK)
                            1 -> respecNode(StoryText.SMITH_FORGE_POOR)
                            else -> respecNode(null)
                        }
                    },
                    "返回" to { optionsNode() })
            }
        }
        // v3.11：武器进化节点——当前手持武器改装装满后 400 金币质变（委托免费不适用）
        var evolveNode: (String?) -> Unit = {}
        evolveNode = { feedback ->
            val w = game.weapon
            val head = if (feedback != null) "崔三娘：「$feedback」\n\n" else ""
            when {
                // v4.84：已升华——终态
                w.evo2 > 0 -> talk.node(head + "崔三娘：「${StoryText.SMITH_EVO_DONE}」\n\n" +
                    "当前武器：${w.displayName()}（升华·${Game.EVO2_NAMES[w.evo2]}：${Game.evo2Desc(w.evo2)}）",
                    "返回" to { optionsNode() })
                // v4.84：已进化未升华——强化达门槛才开升华二选一，未达明示差额
                w.evolved > 0 && w.enhanceLv < Game.EVO2_ENHANCE_REQ -> talk.node(
                    head + "升华：【${w.displayName()}】已进化，还差一步——先把这件武器强化到 +${Game.EVO2_ENHANCE_REQ}（当前 +${w.enhanceLv}），" +
                        "再花 ${Game.EVO2_PRICE} 金币二选一升华（不可逆）：\n\n" +
                        "⬆ 专精：${Game.evo2Desc(1)}\n⬆ 共鸣：${Game.evo2Desc(2)}",
                    "返回" to { optionsNode() })
                w.evolved > 0 -> talk.node(
                    head + "升华：让【${w.displayName()}】再进一步——两种升华二选一（选定不可更改，作副武器时不生效、快切到手即生效）：\n\n" +
                        "⬆ 专精：${Game.evo2Desc(1)}\n" +
                        "⬆ 共鸣：${Game.evo2Desc(2)}\n\n" +
                        "收费 ${Game.EVO2_PRICE} 金币（委托的免费锻造不算在这儿）。· 你的金币：🪙 ${game.gold}",
                    "⬆ 专精（${Game.EVO2_PRICE} 金币）" to {
                        when (game.tryEvolve2(1)) {
                            0 -> evolveNode(StoryText.SMITH_EVO_OK)
                            1 -> evolveNode(StoryText.SMITH_FORGE_POOR)
                            else -> evolveNode(StoryText.SMITH_EVO_DONE)
                        }
                    },
                    "⬆ 共鸣（${Game.EVO2_PRICE} 金币）" to {
                        when (game.tryEvolve2(2)) {
                            0 -> evolveNode(StoryText.SMITH_EVO_OK)
                            1 -> evolveNode(StoryText.SMITH_FORGE_POOR)
                            else -> evolveNode(StoryText.SMITH_EVO_DONE)
                        }
                    },
                    "返回" to { optionsNode() })
                w.mods.size < w.slotCount() -> talk.node(
                    head + "崔三娘：「${StoryText.SMITH_EVO_NOMOD}」\n\n" +
                        "当前武器：${w.displayName()}（改装 ${w.mods.size}/${w.slotCount()} 槽）",
                    "返回" to { optionsNode() })
                else -> talk.node(
                    // v4.4：进化分支二选一——两张形态卡，通用增益相同，选定才扣费、返回不扣
                    head + "进化：让【${w.displayName()}】脱胎换骨——伤害 +25%、出手更快。两种形态二选一（选定不可更改）：\n\n" +
                        "✨ 觉醒形态：${Game.EVO_DESC[w.type]}\n" +
                        "🔥 狂怒形态：${Game.EVO_B_DESC[w.type]}\n" +
                        "（进化后把这件强化到 +${Game.EVO2_ENHANCE_REQ}，还能再花 ${Game.EVO2_PRICE} 金币升华二选一：专精/共鸣）\n\n" +
                        "收费 ${Game.EVO_PRICE} 金币（委托的免费锻造不算在这儿）。· 你的金币：🪙 ${game.gold}",
                    "✨ 觉醒形态（${Game.EVO_PRICE} 金币）" to {
                        when (game.tryEvolve(1)) {
                            0 -> evolveNode(StoryText.SMITH_EVO_OK)
                            1 -> evolveNode(StoryText.SMITH_FORGE_POOR)
                            2 -> evolveNode(StoryText.SMITH_EVO_NOMOD)
                            else -> evolveNode(StoryText.SMITH_EVO_DONE)
                        }
                    },
                    "🔥 狂怒形态（${Game.EVO_PRICE} 金币）" to {
                        when (game.tryEvolve(2)) {
                            0 -> evolveNode(StoryText.SMITH_EVO_OK)
                            1 -> evolveNode(StoryText.SMITH_FORGE_POOR)
                            2 -> evolveNode(StoryText.SMITH_EVO_NOMOD)
                            else -> evolveNode(StoryText.SMITH_EVO_DONE)
                        }
                    },
                    "返回" to { optionsNode() })
            }
        }
        // v3.14：洗练词条节点——120 金币重掷当前武器词条（必出一条、可能与原相同；委托免费不适用）
        var reforgeNode: (String?) -> Unit = {}
        reforgeNode = { feedback ->
            val w = game.weapon
            val head = if (feedback != null) "崔三娘：「$feedback」\n\n" else ""
            val cur = if (w.affix in Game.WAFF_NAMES.indices)
                "当前词条：${Game.WAFF_NAMES[w.affix]}（${Game.weaponAffixText(w)}）。"
            else "当前这把没有词条——洗练正好给它补一条。"
            talk.node(
                head + "洗练：给【${w.displayName()}】重掷一条词条，八条等权、必出一条——也可能跟现在这条一样，手气的事，我不打包票。$cur" +
                    "收费 ${Game.REFORGE_PRICE} 金币（委托的免费锻造不算在这儿）。· 你的金币：🪙 ${game.gold}",
                "洗练（${Game.REFORGE_PRICE} 金币）" to {
                    when (game.tryReforgeAffix()) {
                        0 -> reforgeNode(StoryText.SMITH_REFORGE_OK)
                        else -> reforgeNode(StoryText.SMITH_FORGE_POOR)
                    }
                },
                "返回" to { optionsNode() })
        }
        // v4.2：洗练防具节点——四槽已穿件逐件列（普通件无词条不可洗），选一件重掷词条
        var armorReforgeNode: (String?) -> Unit = {}
        armorReforgeNode = { feedback ->
            val sb = StringBuilder()
            if (feedback != null) sb.append("崔三娘：「$feedback」\n\n")
            sb.append("洗练防具：重掷一件已穿防具的词条（条数按品质：优秀可能洗后仍无词条、稀有/史诗 1 条、传说 2 条）。" +
                "收费 ${Game.ARMOR_REFORGE_PRICE} 金币/件（委托的免费锻造不算在这儿）。· 你的金币：🪙 ${game.gold}")
            val opts = ArrayList<Pair<String, () -> Unit>>()
            for (slot in Game.SLOT_NAMES.indices) {
                val p = game.armorPieces[slot]
                if (p == null) {
                    sb.append("\n${Game.SLOT_NAMES[slot]}：（空）")
                    continue
                }
                sb.append("\n${p.displayName()} · ${p.describe()}")
                if (p.rarity > 0) {
                    opts.add("洗练${Game.SLOT_NAMES[slot]}（${Game.ARMOR_REFORGE_PRICE} 金币）" to {
                        when (game.tryReforgeArmor(slot)) {
                            0 -> armorReforgeNode(StoryText.SMITH_REFORGE_OK)
                            1 -> armorReforgeNode(StoryText.SMITH_FORGE_POOR)
                            else -> armorReforgeNode("这件没词条可洗。")
                        }
                    })
                }
            }
            opts.add("返回" to { optionsNode() })
            talk.nodeWithIcons(sb.toString(),
                game.armorPieces.filterNotNull().map { itemIconView(null, it) },
                *opts.toTypedArray())
        }
        // v4.61：修理/每件强化/磨刀石节点——主副武器逐件列耐久与强化级
        var repairNode: (String?) -> Unit = {}
        repairNode = { feedback ->
            val sb = StringBuilder()
            if (feedback != null) sb.append("崔三娘：「$feedback」\n\n")
            sb.append("武器会磨损：耐久≤30%轻钝（伤害×0.90）、≤10%重钝（×0.80）、0 破损（×0.65，不会碎掉）。" +
                "修理只收金币；强化每件最高 +5（每级伤害+4%、100%成功不掉级、附带回复一半耐久），收金币+铁矿石。" +
                "合成药品/武器/防具在背包「⚗ 合成」里，材料攒够就能合。" +
                "· 你的金币：🪙 ${game.gold} · ⛏铁矿石：${game.ironOre} · 磨刀石：${game.whetstones}")
            val opts = ArrayList<Pair<String, () -> Unit>>()
            fun weaponOpts(w: Weapon, sub: Boolean, label: String) {
                sb.append("\n$label：${w.displayName()} · 耐久 ${w.durability}/${w.durabilityMax()}")
                val rp = game.repairPrice(w)
                if (rp > 0) opts.add("修理$label（耐久回满）— $rp 金币" to {
                    when (game.tryRepairWeapon(sub)) {
                        0 -> repairNode("修好了，刃口亮得能照人。")
                        1 -> repairNode(StoryText.SMITH_FORGE_POOR)
                        else -> repairNode(null)
                    }
                })
                val cost = game.enhanceCost(w)
                if (cost != null) opts.add(
                    "强化$label · 第 ${w.enhanceLv + 1} 级（伤害+4%）— ${cost.first} 金币 + 铁矿石×${cost.second}" to {
                        when (game.tryEnhanceWeapon(sub)) {
                            0 -> repairNode("好钢！这把又利了几分。")
                            1 -> repairNode(StoryText.SMITH_FORGE_POOR)
                            2 -> repairNode("铁矿石不够——精英、Boss、补给箱和分解装备都能得。")
                            else -> repairNode(null)
                        }
                    })
                else sb.append("（已强化至顶 +5）")
            }
            weaponOpts(game.weapon, false, "主武器")
            game.subWeapon?.let { weaponOpts(it, true, "副武器") }
            opts.add("买磨刀石（耐久+${Game.WHETSTONE_RESTORE}，背包里用）— ${Game.WHETSTONE_PRICE} 金币" to {
                when (game.buyWhetstone()) {
                    0 -> repairNode("揣好了，钝了就自己磨磨。")
                    else -> repairNode(StoryText.SMITH_FORGE_POOR)
                }
            })
            opts.add("返回" to { optionsNode() })
            talk.nodeWithIcons(sb.toString(),
                listOfNotNull(itemIconView(game.weapon, null),
                    game.subWeapon?.let { itemIconView(it, null) }),
                *opts.toTypedArray())
        }
        optionsNode = {
            val mainOpt: Pair<String, () -> Unit> = if (game.forgeLevel >= 3) {
                "聊聊炉子" to {
                    talk.node("崔三娘：「${StoryText.SMITH_MAXED}」",
                        "返回" to { optionsNode() },
                        "离开" to { leaveNode() })
                }
            } else {
                "帮我开刃" to { forgeNode(null) }
            }
            // v1.13 支线：崔三娘的委托（清精英房 → 下次锻造免费）
            val questOpt: Pair<String, () -> Unit>? = when (game.questId) {
                Game.QUEST_NONE -> "接个委托？" to {
                    talk.node("崔三娘：「${StoryText.SMITH_QUEST_OFFER}」",
                        "接下委托" to {
                            game.acceptQuest(Game.QUEST_SMITH)
                            talk.node("崔三娘：「${StoryText.SMITH_QUEST_ACCEPT}」",
                                "返回" to { optionsNode() },
                                "离开" to { leaveNode() })
                        },
                        "算了" to { optionsNode() })
                }
                Game.QUEST_SMITH -> "委托：清精英房（进行中）" to {
                    talk.node("崔三娘：「紫气最重的那间，就是精英房。清干净了，我的话自然作数。」",
                        "返回" to { optionsNode() })
                }
                else -> null
            }
            val opts = ArrayList<Pair<String, () -> Unit>>()
            opts.add(mainOpt)
            opts.add("修理 / 强化武器" to { repairNode(null) })   // v4.61：耐久修理+每件强化+磨刀石
            opts.add("强化防具" to { armorForgeNode(null) })   // v2.8：与开刃并列的第二个服务入口
            opts.add("帮我洗点" to { respecNode(null) })   // v3.9：属性洗点（100 金币全退）
            opts.add("武器进化" to { evolveNode(null) })   // v3.11：满改装武器 400 金币进化
            opts.add("洗练词条" to { reforgeNode(null) })   // v3.14：当前武器词条 120 金币重掷
            opts.add("洗练防具" to { armorReforgeNode(null) })   // v4.2：已穿防具词条 100 金币重掷
            if (questOpt != null) opts.add(questOpt)
            opts.add("你为什么留在地牢里？" to {
                talk.node("崔三娘：「${StoryText.SMITH_LORE_1}」", "继续" to {
                    talk.node("崔三娘：「${StoryText.SMITH_LORE_2}」", "返回" to { optionsNode() })
                })
            })
            opts.add("离开" to { leaveNode() })
            talk.node("崔三娘：（看向你的武器）", *opts.toTypedArray())
        }

        if (game.questDeliveryFor == Game.QUEST_SMITH) {
            // v1.13：委托已自动结算，回来播一句交付台词
            game.questDeliveryFor = 0
            talk.node("崔三娘：「${StoryText.SMITH_QUEST_DONE}」", "继续" to { optionsNode() })
        } else if (firstTime) {
            talk.node("崔三娘：「${StoryText.SMITH_FIRST_1}」", "继续" to {
                talk.node("崔三娘：「${StoryText.SMITH_FIRST_2}\n${StoryText.charLine(Game.NPC_SMITH, game.character)}」",
                    "继续" to { optionsNode() })
            })
        } else {
            val greet = when {
                game.forgeLevel >= 3 -> StoryText.SMITH_MAXED
                game.floor >= 6 -> StoryText.floorBandGreeting(Game.NPC_SMITH, game.floor)   // v4.63 层段问候
                else -> StoryText.SMITH_AGAIN
            }
            talk.node("崔三娘：「$greet」", "继续" to { optionsNode() })
        }
        talk.show()
    }

    /** 前辈 · 罗安：每层一份帮助（治疗 40% / 药水 +1 二选一）；第 3 次相遇先给旧地图。 */
    private fun showVeteranDialog() {
        val talk = NpcTalk("🏹 前辈 · 罗安")
        noteNpcMet("veteran")   // v3.27：「四海故交」相遇登记
        val firstTime = !game.veteranMet
        game.veteranMet = true

        fun leaveNode() {
            talk.node("罗安：「${StoryText.VET_DONE}」", "离开" to { talk.close() })
        }
        var optionsNode: () -> Unit = {}
        fun loreNode() {
            talk.node("罗安：「${StoryText.VET_LORE_1}」", "继续" to {
                talk.node("罗安：「${StoryText.VET_LORE_2}」", "返回" to { optionsNode() })
            })
        }
        // v1.13 支线：罗安的委托（本层击杀 12 只 → 药水 ×2，达成自动结算）
        fun questOpt(): Pair<String, () -> Unit>? = when (game.questId) {
            Game.QUEST_NONE -> "接个委托？" to {
                talk.node("罗安：「${StoryText.VET_QUEST_OFFER}」",
                    "接下委托" to {
                        game.acceptQuest(Game.QUEST_VETERAN)
                        talk.node("罗安：「${StoryText.VET_QUEST_ACCEPT}」",
                            "返回" to { optionsNode() },
                            "离开" to { leaveNode() })
                    },
                    "算了" to { optionsNode() })
            }
            Game.QUEST_VETERAN -> "委托：击杀 ${game.questProgress}/12" to {
                talk.node("罗安：「数着呢。这一层清满十二只，药就到你包里。下楼重数，别偷懒。」",
                    "返回" to { optionsNode() })
            }
            else -> null
        }
        optionsNode = {
            if (game.npcServiceUsed) {
                val opts = ArrayList<Pair<String, () -> Unit>>()
                questOpt()?.let { opts.add(it) }
                opts.add("讲讲第七层" to { loreNode() })
                opts.add("离开" to { talk.close() })
                talk.node("罗安：「${StoryText.VET_DONE}」", *opts.toTypedArray())
            } else {
                val opts = ArrayList<Pair<String, () -> Unit>>()
                opts.add("请他包扎（治疗 40%）" to {
                    if (game.resolveVeteranHelp(0) == 1) {
                        talk.node("罗安：「${StoryText.VET_FULL_HP}」", "返回" to { optionsNode() })
                    } else {
                        talk.node("罗安：「${StoryText.VET_HEAL_OK}」", "离开" to { talk.close() })
                    }
                })
                opts.add("讨一瓶药水" to {
                    val r = game.resolveVeteranHelp(1)
                    talk.node(
                        "罗安：「${if (r == 2) StoryText.VET_POTION_FULL else StoryText.VET_POTION_OK}」",
                        "离开" to { talk.close() })
                })
                questOpt()?.let { opts.add(it) }
                opts.add("讲讲第七层" to { loreNode() })
                opts.add("离开" to { leaveNode() })
                talk.node("罗安：（打量了你一眼）", *opts.toTypedArray())
            }
        }

        when {
            game.questDeliveryFor == Game.QUEST_VETERAN -> {
                // v1.13：委托已自动结算，回来播一句交付台词
                game.questDeliveryFor = 0
                talk.node("罗安：「${StoryText.VET_QUEST_DONE}」", "继续" to { optionsNode() })
            }
            game.veteranMapPending() -> {
                talk.node("罗安：「${StoryText.VET_MAP_1}」", "继续" to {
                    talk.node("罗安：「${StoryText.VET_MAP_2}」", "收下旧地图" to {
                        game.resolveVeteranMap()
                        optionsNode()
                    })
                })
            }
            firstTime -> {
                talk.node("罗安：「${StoryText.VET_FIRST_1}」", "继续" to {
                    talk.node("罗安：「${StoryText.VET_FIRST_2}\n${StoryText.charLine(Game.NPC_VETERAN, game.character)}」",
                        "继续" to { optionsNode() })
                })
            }
            else -> {
                val idle = if (game.floor >= 6) StoryText.floorBandGreeting(Game.NPC_VETERAN, game.floor)
                    else StoryText.VET_IDLE[
                        (game.veteranMeetings - 1).coerceAtLeast(0) % StoryText.VET_IDLE.size]
                talk.node("罗安：「$idle」", "继续" to { optionsNode() })
            }
        }
        talk.show()
    }

    /**
     * v3.27：守望者遗裔 · 岑望：每层一次「听潮占卜」（报本层精英/宝箱/出口方位 + 回满能量，
     * 与罗安帮助共用 npcServiceUsed）；两条整局累计委托（猎手=击杀精英 2 / 听潮=事件抉择 2，
     * 达成自动结算、回来播交付台词）。对话四态：初见 / 重逢 / 委托中 / 委托交付。
     */
    private fun showWatcherDialog() {
        val talk = NpcTalk("🌊 守望者 · 岑望")
        noteNpcMet("watcher")   // v3.27：「四海故交」相遇登记
        val firstTime = !game.watcherMet
        game.watcherMet = true

        fun leaveNode() {
            talk.node("岑望：「${StoryText.WATCHER_DONE}」", "离开" to { talk.close() })
        }
        var optionsNode: () -> Unit = {}
        fun loreNode() {
            talk.node("岑望：「${StoryText.WATCHER_LORE_1}」", "继续" to {
                talk.node("岑望：「${StoryText.WATCHER_LORE_2}」", "返回" to { optionsNode() })
            })
        }
        fun divineNode() {
            if (game.resolveWatcherDivine() == 1) {
                talk.node("岑望：「${StoryText.WATCHER_DIVINE_USED}」", "返回" to { optionsNode() })
            } else {
                val lines = game.watcherDivineLines()
                val body = if (lines.isEmpty()) "……这一层，石头什么都没说。"
                    else lines.joinToString("\n") { "· $it" }
                talk.node("岑望：「${StoryText.WATCHER_DIVINE_INTRO}」\n$body\n（能量已回满）",
                    "返回" to { optionsNode() },
                    "离开" to { leaveNode() })
            }
        }
        // 支线：岑望的两条委托（同时最多 1 条，进行中的另一条不报价——与三位前辈同口径）
        fun questOpts(opts: ArrayList<Pair<String, () -> Unit>>) {
            when (game.questId) {
                Game.QUEST_NONE -> {
                    opts.add("接个委托？（猎手）" to {
                        talk.node("岑望：「${StoryText.WATCHER_HUNT_OFFER}」",
                            "接下委托" to {
                                game.acceptQuest(Game.QUEST_WATCHER_HUNT)
                                talk.node("岑望：「${StoryText.WATCHER_HUNT_ACCEPT}」",
                                    "返回" to { optionsNode() },
                                    "离开" to { leaveNode() })
                            },
                            "算了" to { optionsNode() })
                    })
                    opts.add("接个委托？（听潮）" to {
                        talk.node("岑望：「${StoryText.WATCHER_TIDE_OFFER}」",
                            "接下委托" to {
                                game.acceptQuest(Game.QUEST_WATCHER_TIDE)
                                talk.node("岑望：「${StoryText.WATCHER_TIDE_ACCEPT}」",
                                    "返回" to { optionsNode() },
                                    "离开" to { leaveNode() })
                            },
                            "算了" to { optionsNode() })
                    })
                }
                Game.QUEST_WATCHER_HUNT -> opts.add("委托：击杀精英 ${game.questProgress}/${Game.QUEST_GOALS[Game.QUEST_WATCHER_HUNT]}" to {
                    talk.node("岑望：「带紫气的，${game.questProgress} 只了。还差 ${Game.QUEST_GOALS[Game.QUEST_WATCHER_HUNT] - game.questProgress} 只——回声不等人，你也别让它等太久。」",
                        "返回" to { optionsNode() })
                })
                Game.QUEST_WATCHER_TIDE -> opts.add("委托：事件抉择 ${game.questProgress}/${Game.QUEST_GOALS[Game.QUEST_WATCHER_TIDE]}" to {
                    talk.node("岑望：「跟这一层的东西，打过 ${game.questProgress} 回交道了。再来 ${Game.QUEST_GOALS[Game.QUEST_WATCHER_TIDE] - game.questProgress} 回——潮声，就快听全了。」",
                        "返回" to { optionsNode() })
                })
                else -> { /* 别人的委托进行中：不报价（同前辈口径） */ }
            }
        }
        optionsNode = {
            val opts = ArrayList<Pair<String, () -> Unit>>()
            if (game.npcServiceUsed) {
                opts.add("听潮占卜（本层已听过）" to { divineNode() })
            } else {
                opts.add("请他听潮占卜（方位 + 回满能量）" to { divineNode() })
            }
            questOpts(opts)
            opts.add("问问守望者的事" to { loreNode() })
            opts.add("离开" to { leaveNode() })
            talk.node("岑望：（侧耳听了听）", *opts.toTypedArray())
        }

        when {
            game.questDeliveryFor == Game.QUEST_WATCHER_HUNT -> {
                // 委托已自动结算，回来播一句交付台词（播一次）
                game.questDeliveryFor = 0
                talk.node("岑望：「${StoryText.WATCHER_HUNT_DONE}」", "继续" to { optionsNode() })
            }
            game.questDeliveryFor == Game.QUEST_WATCHER_TIDE -> {
                game.questDeliveryFor = 0
                talk.node("岑望：「${StoryText.WATCHER_TIDE_DONE}」", "继续" to { optionsNode() })
            }
            firstTime -> {
                talk.node("岑望：「${StoryText.WATCHER_FIRST_1}」", "继续" to {
                    talk.node("岑望：「${StoryText.WATCHER_FIRST_2}\n${StoryText.charLine(Game.NPC_WATCHER, game.character)}」",
                        "继续" to { optionsNode() })
                })
            }
            else -> {
                val idle = if (game.floor >= 6) StoryText.floorBandGreeting(Game.NPC_WATCHER, game.floor)
                    else StoryText.WATCHER_IDLE[
                        (game.watcherMeetings - 1).coerceAtLeast(0) % StoryText.WATCHER_IDLE.size]
                talk.node("岑望：「$idle」", "继续" to { optionsNode() })
            }
        }
        talk.show()
    }


    /** v4.63：药剂师 · 白芷——定向药剂（每层各限购 1）+ 材料回收 + 采药委托。 */
    private fun showHerbalistDialog() {
        val talk = NpcTalk("🌿 药剂师 · 白芷")
        noteNpcMet("herbalist")
        val firstTime = !game.herbalistMet
        game.herbalistMet = true
        fun leaveNode() {
            talk.node("白芷：「${StoryText.HERB_DONE}」", "离开" to { talk.close() })
        }
        var optionsNode: () -> Unit = {}
        optionsNode = {
            val opts = ArrayList<Pair<String, () -> Unit>>()
            fun elixirOpt(kind: Int, label: String) {
                val bit = if (kind == Game.ELIX_RAGE) 1 else 2
                val sold = game.herbalistStockMask and bit != 0
                opts.add("$label（定向 ${Game.HERBALIST_ELIXIR_PRICE} 金币${if (sold) " · 本层已售" else ""}，现有 ${game.elixirCount(kind)} 瓶）" to {
                    val line = when (game.buyHerbalistElixir(kind)) {
                        0 -> "拿好。${if (kind == Game.ELIX_RAGE) "喝之前想清楚，心跳太快就停。" else "护盾不是命，盾破了记得跑。"}"
                        1 -> StoryText.HERB_POOR
                        2 -> StoryText.HERB_SOLD_OUT
                        else -> StoryText.HERB_FULL
                    }
                    talk.node("白芷：「$line」", "返回" to { optionsNode() }, "离开" to { leaveNode() })
                })
            }
            elixirOpt(Game.ELIX_RAGE, "买狂暴药剂")
            elixirOpt(Game.ELIX_SHIELD, "买护盾药剂")
            fun sellOpt(kind: Int, label: String, owned: Int, price: Int, batch: String) {
                if (owned > 0) opts.add("卖$label（$batch，$price 金币/个，现有 $owned）" to {
                    game.sellMaterial(kind)
                    talk.node("白芷：「收好了。材料这东西，活人用得上才叫宝贝。」",
                        "返回" to { optionsNode() }, "离开" to { leaveNode() })
                })
            }
            sellOpt(0, "药草", game.herbs, Game.SELL_HERB_PRICE, "每次至多 5 株")
            sellOpt(1, "皮革", game.leather, Game.SELL_LEATHER_PRICE, "每次至多 5 张")
            sellOpt(2, "精华", game.essence, Game.SELL_ESSENCE_PRICE, "每次 1 颗")
            when (game.questId) {
                Game.QUEST_NONE -> opts.add("接个委托？（采药）" to {
                    talk.node("白芷：「${StoryText.HERB_QUEST_OFFER}」",
                        "接下委托" to {
                            game.acceptQuest(Game.QUEST_HERBALIST)
                            talk.node("白芷：「${StoryText.HERB_QUEST_ACCEPT}」",
                                "返回" to { optionsNode() }, "离开" to { leaveNode() })
                        },
                        "算了" to { optionsNode() })
                })
                Game.QUEST_HERBALIST -> opts.add("委托：采药草 ${game.questProgress}/${Game.QUEST_GOALS[Game.QUEST_HERBALIST]}" to {
                    talk.node("白芷：「采了 ${game.questProgress} 株了。认准三叶带银边的，别把蚀骨苔当宝贝。」",
                        "返回" to { optionsNode() })
                })
                else -> { /* 别人的委托进行中：不报价（同前辈口径） */ }
            }
            opts.add("你为什么留在地牢里？" to {
                talk.node("白芷：「${StoryText.HERB_LORE_1}」", "继续" to {
                    talk.node("白芷：「${StoryText.HERB_LORE_2}」", "返回" to { optionsNode() })
                })
            })
            opts.add("离开" to { leaveNode() })
            talk.node("白芷：（把药草按叶脉分好）· 你的金币：🪙 ${game.gold} · 🌿药草 ${game.herbs} · 🧶皮革 ${game.leather} · ✨精华 ${game.essence}",
                *opts.toTypedArray())
        }
        when {
            game.questDeliveryFor == Game.QUEST_HERBALIST -> {
                game.questDeliveryFor = 0
                talk.node("白芷：「${StoryText.HERB_QUEST_DONE}」", "继续" to { optionsNode() })
            }
            firstTime -> talk.node("白芷：「${StoryText.HERB_FIRST_1}」", "继续" to {
                talk.node("白芷：「${StoryText.HERB_FIRST_2}」", "继续" to { optionsNode() })
            })
            else -> {
                val greet = if (game.floor >= 6) StoryText.floorBandGreeting(Game.NPC_HERBALIST, game.floor)
                    else StoryText.HERB_IDLE[(game.herbalistMeetings - 1).coerceAtLeast(0) % StoryText.HERB_IDLE.size]
                talk.node("白芷：「$greet」", "继续" to { optionsNode() })
            }
        }
        talk.show()
    }

    /** v4.63：说书人 · 陆九章——每层听书得经验 + 残卷逐章解锁故人志 + 续章委托。 */
    private fun showStorytellerDialog() {
        val talk = NpcTalk("📖 说书人 · 陆九章")
        noteNpcMet("storyteller")
        val firstTime = !game.storytellerMet
        game.storytellerMet = true
        fun leaveNode() {
            talk.node("陆九章：「${StoryText.STORY_DONE}」", "离开" to { talk.close() })
        }
        var optionsNode: () -> Unit = {}
        optionsNode = {
            val opts = ArrayList<Pair<String, () -> Unit>>()
            val xpBase = Game.STORY_XP_BASE + Game.STORY_XP_PER_FLOOR * minOf(game.floor, 20)
            opts.add((if (game.npcServiceUsed) "听一段书（本层已听过）"
                else "听一段书（经验 +$xpBase，解锁故人志残卷）") to {
                val r = game.resolveStorytellerListen()
                if (r < 0) {
                    talk.node("陆九章：「${StoryText.STORY_LISTEN_DONE}」", "返回" to { optionsNode() })
                } else {
                    // 残卷逐章解锁（跨局 prefs lore_mask 三位，听满三章后只得经验）
                    val mask = prefs.getInt("lore_mask", 0)
                    val nextBit = (0..2).firstOrNull { mask and (1 shl it) == 0 }
                    val extra = if (nextBit != null) {
                        prefs.edit().putInt("lore_mask", mask or (1 shl nextBit)).apply()
                        "\n（故人志解锁：${StoryText.LORE_TITLES[11 + nextBit]}）"
                    } else ""
                    talk.node("陆九章：（醒木一拍）「……这一段，讲的是往下走的人。」$extra",
                        "返回" to { optionsNode() }, "离开" to { leaveNode() })
                }
            })
            when (game.questId) {
                Game.QUEST_NONE -> opts.add("接个委托？（续章）" to {
                    talk.node("陆九章：「${StoryText.STORY_QUEST_OFFER}」",
                        "接下委托" to {
                            game.acceptQuest(Game.QUEST_STORYTELLER)
                            talk.node("陆九章：「${StoryText.STORY_QUEST_ACCEPT}」",
                                "返回" to { optionsNode() }, "离开" to { leaveNode() })
                        },
                        "算了" to { optionsNode() })
                })
                Game.QUEST_STORYTELLER -> opts.add("委托：清房 ${game.questProgress}/${Game.QUEST_GOALS[Game.QUEST_STORYTELLER]}" to {
                    talk.node("陆九章：「清了 ${game.questProgress} 间了。这一章，越写越顺。」",
                        "返回" to { optionsNode() })
                })
                else -> { /* 别人的委托进行中：不报价 */ }
            }
            opts.add("这本书，写的是什么？" to {
                talk.node("陆九章：「${StoryText.STORY_LORE_1}」", "继续" to {
                    talk.node("陆九章：「${StoryText.STORY_LORE_2}」", "返回" to { optionsNode() })
                })
            })
            opts.add("离开" to { leaveNode() })
            talk.node("陆九章：（把书翻到新的一页）", *opts.toTypedArray())
        }
        when {
            game.questDeliveryFor == Game.QUEST_STORYTELLER -> {
                game.questDeliveryFor = 0
                talk.node("陆九章：「${StoryText.STORY_QUEST_DONE}」", "继续" to { optionsNode() })
            }
            firstTime -> talk.node("陆九章：「${StoryText.STORY_FIRST_1}」", "继续" to {
                talk.node("陆九章：「${StoryText.STORY_FIRST_2}」", "继续" to { optionsNode() })
            })
            else -> {
                val greet = if (game.floor >= 6) StoryText.floorBandGreeting(Game.NPC_STORYTELLER, game.floor)
                    else StoryText.STORY_IDLE[(game.storytellerMeetings - 1).coerceAtLeast(0) % StoryText.STORY_IDLE.size]
                talk.node("陆九章：「$greet」", "继续" to { optionsNode() })
            }
        }
        talk.show()
    }

    /** 小妖精 · 咪噜：笼子救援（奖励二选一）/ 宝箱房再遇（随机小奖励）。 */
    private fun showImpDialog() {
        val talk = NpcTalk("🧚 小妖精 · 咪噜")
        noteNpcMet("imp")   // v3.27：「四海故交」相遇登记（笼子/再遇两路统一在入口）
        if (game.impEventMode == 1) {
            // v1.13：委托交付台词优先于再遇闲话（播一次）
            val line = if (game.questDeliveryFor == Game.QUEST_IMP) {
                game.questDeliveryFor = 0
                StoryText.IMP_QUEST_DONE
            } else StoryText.IMP_AGAIN
            talk.node("咪噜：「$line」", "收下" to {
                val reward = game.resolveImpReMeet()
                talk.node("咪噜：$reward", "离开" to { talk.close() })
            })
            talk.show()
            return
        }
        // 跨局彩蛋：prefs 标记「曾见过咪噜」（设计稿可选件，丢了不影响数值）
        val seenBefore = prefs.getBoolean("imp_met", false)
        if (!seenBefore) prefs.edit().putBoolean("imp_met", true).apply()

        fun rewardNode() {
            val opts = ArrayList<Pair<String, () -> Unit>>()
            opts.add("看透本层（点亮本层全部房间）" to {
                game.resolveImpReward(0)
                talk.node("咪噜：「${StoryText.IMP_BYE}」", "离开" to { talk.close() })
            })
            opts.add("咪噜的祝福：${Game.BLESS_NAMES[game.impBlessingRolled]}" +
                "（${Game.BLESS_DESC[game.impBlessingRolled]}，本层有效）" to {
                game.resolveImpReward(1)
                talk.node("咪噜：「${StoryText.IMP_BYE}」", "离开" to { talk.close() })
            })
            // v1.13 支线：咪噜的委托（本层再开 2 个宝箱 → 祝福延长整局/金币 60，达成自动结算）
            if (game.questId == Game.QUEST_NONE) {
                opts.add("听听她的委托" to {
                    talk.node("咪噜：「${StoryText.IMP_QUEST_OFFER}」",
                        "接下委托" to {
                            game.acceptQuest(Game.QUEST_IMP)
                            talk.node("咪噜：「说定啦！开两个箱子，咪噜都听着呢。」",
                                "返回" to { rewardNode() })
                        },
                        "算了" to { rewardNode() })
                })
            }
            talk.node("咪噜：「${StoryText.IMP_FREE}」", *opts.toTypedArray())
        }
        fun optionsNode() {
            talk.node("咪噜：（扒着笼子看你）",
                "放她出来" to {
                    game.resolveImpRelease()
                    rewardNode()
                },
                "先说说，魔王是怎么回事？" to {
                    talk.node("咪噜：「${StoryText.IMP_LORE_1}」", "继续" to {
                        talk.node("咪噜：「${StoryText.IMP_LORE_2}」", "返回" to { optionsNode() })
                    })
                },
                "先不救" to { talk.close() })
        }

        if (seenBefore) {
            talk.node("咪噜：「${StoryText.IMP_SEEN_BEFORE}」", "继续" to {
                talk.node("咪噜：「${StoryText.IMP_FIRST_2}」", "继续" to { optionsNode() })
            })
        } else {
            talk.node("咪噜：「${StoryText.IMP_FIRST_1}」", "继续" to {
                talk.node("咪噜：「${StoryText.IMP_FIRST_2}」", "继续" to { optionsNode() })
            })
        }
        talk.show()
    }

    /** v3.0：祭坛——献祭当前生命 25%（支付后至少剩 1 点）换随机赐福四选一；一次性。 */
    private fun showAltarDialog() {
        val talk = NpcTalk("⛩ 地牢祭坛")
        if (game.eventUsed) {
            talk.node(StoryText.ALTAR_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        var optionsNode: () -> Unit = {}
        optionsNode = {
            val cost = game.altarSacrificeCost()
            talk.node("${StoryText.ALTAR_GREET}\n\n（你的生命：${game.hp}/${game.maxHp}）",
                "献祭（支付 $cost 点生命，换一份随机赐福）" to {
                    when (val gift = game.resolveAltarSacrifice()) {
                        -2 -> talk.node("${StoryText.ALTAR_REFUSE}\n\n（你的生命：${game.hp}/${game.maxHp}）",
                            "再想想" to { optionsNode() },
                            "离开" to { talk.close() })
                        in 0..3 -> {
                            val detail = when (gift) {
                                0 -> "选一项天赋的机会——离开祭坛就会开启。"
                                1 -> "金币 +${Game.ALTAR_GOLD_BASE + Game.ALTAR_GOLD_PER_FLOOR * game.floor}。"
                                2 -> "一件改装件已进背包（暂停菜单「改装」里装上）。"
                                else -> "本层伤害 +15%，下到下一层就散了——趁热。"
                            }
                            talk.node("${StoryText.ALTAR_GIFT_LINES[gift]}\n\n$detail",
                                "离开" to { talk.close() })
                        }
                        else -> talk.close()
                    }
                },
                "离开" to { talk.close() })
        }
        optionsNode()
        talk.show()
    }

    /** v3.0：泉水——畅饮回 50% 最大生命 / 汲水得药水 ×2，二选一，选完干涸。 */
    /** v4.79：大地图营地——休息（每区域等级一次）/ 传送已探访地标 / 离开。 */
    private fun showWorldCampDialog() {
        val talk = NpcTalk(if (game.worldRegion == 1) "⛺ 霜烬营地" else "⛺ 原野营地")
        val opts = ArrayList<Pair<String, () -> Unit>>()
        if (!game.worldCampRested) {
            opts.add("休息（回复 ${WorldLogic.CAMP_HEAL_FRAC * 100}%% 最大生命，本区域限一次）".replace("%%", "%") to {
                val healed = game.resolveWorldCampRest()
                talk.node("篝火噼啪作响，你歇了口气。（恢复 $healed 点生命）",
                    "离开" to { talk.close() })
            })
        }
        for (i in WorldLogic.LANDMARK_NAMES.indices) {
            if (game.worldLandmarkMask and (1 shl i) != 0) {
                opts.add("传送到「${WorldLogic.landmarkName(game.worldRegion, i)}」" to {
                    game.resolveWorldTeleport(i)
                    talk.close()
                })
            }
        }
        opts.add("离开" to { talk.close() })
        talk.node(
            "营地是原野上的落脚点：休息回血，或借传送阵去已探访的地标。" +
                if (game.worldLandmarkMask == 0) "\n（先去探访一处地标，传送阵才会亮起）" else "",
            *opts.toTypedArray())
        talk.show()
    }

    /** v4.79：大地图地窟入口——进一层地牢，清出口房走楼梯返回原野并升区域等级。 */
    private fun showWorldCaveDialog() {
        val talk = NpcTalk("🕳 地窟入口")
        talk.node(
            "洞口向下吹着冷风。里面是一层地牢（强度按区域等级 ${game.floor} 缩放），" +
                "清掉出口房守卫后走楼梯即可回到原野，区域等级 +1 并领取通关金币。",
            "进入地窟" to {
                game.resolveWorldCaveEnter()   // 先结算（close 会清 pendingEvent）
                talk.close()
            },
            "先在原野逛逛" to { talk.close() })
        talk.show()
    }

    /** v4.82：大地图界门——一区东侧通往霜烬荒原（区域等级 3 解锁），二区西侧返回。 */
    private fun showWorldGateDialog() {
        val talk = NpcTalk("🌀 界门")
        if (game.worldRegion == 0 && game.floor < WorldLogic.REGION2_UNLOCK_TIER) {
            talk.node(
                "界门另一侧是霜烬荒原——霜与烬同路，野怪更强、地标与采集更丰厚。" +
                    "\n门上的封印要区域等级 ${WorldLogic.REGION2_UNLOCK_TIER} 才能解开（当前 ${game.floor}）：先通关地窟提升区域等级。",
                "离开" to { talk.close() })
        } else if (game.worldRegion == 0) {
            talk.node(
                "界门另一侧是霜烬荒原：新地标、精华泉与更强的野怪群（血攻约 +12%），" +
                    "地标金币更丰厚。两区进度各自保留，可随时从西侧界门返回。",
                "穿过界门" to { game.resolveWorldGate(); talk.close() },
                "先不去" to { talk.close() })
        } else {
            talk.node(
                "界门另一侧是临渊原野。霜烬荒原的进度会保留，回来时接着探索。",
                "返回临渊原野" to { game.resolveWorldGate(); talk.close() },
                "留在霜烬荒原" to { talk.close() })
        }
        talk.show()
    }

    /** v4.82：大地图野外事件——商队买补给 / 遗迹探宝 / 兽潮迎战，均可离开不结算。 */
    private fun showWorldEventDialog() {
        val lay = game.worldLayout
        val idx = game.worldEventIdx
        val kind = lay?.eventKinds?.getOrElse(idx) { WorldLogic.EVK_CARAVAN } ?: WorldLogic.EVK_CARAVAN
        val talk = NpcTalk(when (kind) {
            WorldLogic.EVK_CARAVAN -> "🐫 商队营地"
            WorldLogic.EVK_RUIN -> "🏛 古代遗迹"
            else -> "🐺 兽潮踪迹"
        })
        when (kind) {
            WorldLogic.EVK_CARAVAN -> {
                val cost = WorldLogic.caravanCost(game.floor)
                talk.node(
                    "行商的驼队在路边歇脚。「补给包 $cost 金币：药水 ×1、药草 ×${WorldLogic.CARAVAN_HERB}，童叟无欺。」（现有金币 ${game.gold}）",
                    "买补给包（$cost 金币）" to {
                        val r = game.resolveWorldEvent(true)
                        talk.node(if (r == 1) "商人把补给包递给你，驼队继续赶路了。"
                            else "金币不够，商人摇摇头收起了补给包。",
                            "离开" to { talk.close() })
                    },
                    "先不买" to { game.resolveWorldEvent(false); talk.close() })
            }
            WorldLogic.EVK_RUIN -> talk.node(
                "残破的石门半掩着，里面隐约有金光——也可能藏着前人布下的机关。深入探宝，成败在此一举。",
                "深入探宝" to {
                    val r = game.resolveWorldEvent(true)
                    talk.node(if (r == 2) "宝箱里是前人留下的金币，机关早已锈死。"
                        else "落石机关被触发，你狼狈地退了出来。",
                        "离开" to { talk.close() })
                },
                "绕开遗迹" to { game.resolveWorldEvent(false); talk.close() })
            else -> talk.node(
                "地面满是新鲜兽爪印，远处传来低吼。迎战兽潮可领预付悬赏 ${WorldLogic.beastBounty(game.floor)} 金币，但野兽会立刻扑上来。",
                "迎战兽潮" to { game.resolveWorldEvent(true); talk.close() },
                "避开兽潮" to { game.resolveWorldEvent(false); talk.close() })
        }
        talk.show()
    }

    private fun showSpringDialog() {
        val talk = NpcTalk("💧 地脉清泉")
        if (game.eventUsed) {
            talk.node(StoryText.SPRING_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        talk.node(StoryText.SPRING_GREET,
            "畅饮（回复 50% 最大生命）" to {
                val healed = game.resolveSpringDrink()
                talk.node("${StoryText.SPRING_DRINK_OK}\n\n（恢复 $healed 点生命，泉水随之干涸）",
                    "离开" to { talk.close() })
            },
            "汲水（药水 ×2，满包折金币）" to {
                val gained = game.resolveSpringDraw()
                talk.node("${StoryText.SPRING_DRAW_OK}\n\n（得药水 $gained 瓶${if (gained < 2) "，余下折了金币" else ""}，泉水随之干涸）",
                    "离开" to { talk.close() })
            },
            "先不取（泉水还留着）" to { talk.close() })
        talk.show()
    }

    /** v3.0：赌徒 · 老张——每注 50 金币、每遇 3 注；45% 赢返 110，10% 大奖二选一。 */
    private fun showGamblerDialog() {
        val talk = NpcTalk("🎲 赌徒 · ${StoryText.GAMBLER_NAME}")
        var betNode: (String?) -> Unit = {}
        fun jackpotNode() {
            talk.node("老张：「${StoryText.GAMBLER_JACKPOT_LINE}」",
                "拿改装件（随机 1 件，进背包）" to {
                    game.resolveGambleJackpot(takeMod = true)
                    betNode("改装件已经到账——暂停菜单「改装」里能装上。")
                },
                "拿武器（稀有以上，落在脚边）" to {
                    game.resolveGambleJackpot(takeMod = false)
                    betNode("武器就落在旁边的地上，走过去就能比一比、换不换。")
                })
        }
        betNode = { feedback ->
            val left = game.gamblerBetsLeft
            if (left <= 0) {
                talk.node((if (feedback != null) "$feedback\n\n" else "") +
                    "老张：「${StoryText.GAMBLER_LEAVE}」",
                    "离开" to { talk.close() })
            } else {
                val line = (if (feedback != null) "$feedback\n\n" else "") +
                    "老张：（捻着骰子）还剩 $left 注。你的金币：🪙 ${game.gold}"
                talk.node(line,
                    "押一注（${Game.GAMBLE_COST} 金币）" to {
                        when (game.resolveGambleBet()) {
                            0 -> betNode("老张：「${StoryText.GAMBLER_LOSE_LINES.random()}」")
                            1 -> betNode("老张：「${StoryText.GAMBLER_WIN_LINES.random()}」\n（返你 ${Game.GAMBLE_WIN_PAY} 金币）")
                            2 -> jackpotNode()
                            -1 -> betNode("老张：「${StoryText.GAMBLER_POOR}」")
                            else -> betNode(null)
                        }
                    },
                    "收手离开" to {
                        talk.node("老张：「${StoryText.GAMBLER_BYE}」", "离开" to { talk.close() })
                    })
            }
        }
        talk.node("老张：「${StoryText.GAMBLER_GREET}」\n\n（你的金币：🪙 ${game.gold} · 还可押 ${game.gamblerBetsLeft} 注）",
            "坐下押注" to { betNode(null) },
            "不赌" to {
                talk.node("老张：「${StoryText.GAMBLER_BYE}」", "离开" to { talk.close() })
            })
        talk.show()
    }

    /** v3.6：许愿井——投币价 30+5×层、每井 2 次；加权结果：治疗 30% 最大生命 / 药水 / 返 2 倍金币 / 无事 / 改装件。 */
    private fun showWellDialog() {
        val talk = NpcTalk("🪙 许愿井")
        if (game.eventUsed) {
            talk.node(StoryText.WELL_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        var throwNode: (String?) -> Unit = {}
        throwNode = { feedback ->
            val left = game.wellCoinsLeft
            if (left <= 0) {
                talk.node((if (feedback != null) "$feedback\n\n" else "") + StoryText.WELL_USED,
                    "离开" to { talk.close() })
            } else {
                val cost = game.wellCost()
                talk.node((if (feedback != null) "$feedback\n\n" else "") +
                    "${StoryText.WELL_GREET}\n\n（投币价 $cost 金币 · 还可投 $left 次 · 你的金币：🪙 ${game.gold}）",
                    "投一枚金币（$cost）" to {
                        when (val r = game.resolveWellThrow()) {
                            -2 -> throwNode("井口浮起一行小字：『${StoryText.WELL_POOR}』（金币不足，这一投不算）")
                            in 0..5 -> throwNode(StoryText.WELL_RESULT_LINES[r])
                            else -> throwNode(null)
                        }
                    },
                    "离开" to { talk.close() })
            }
        }
        throwNode(null)
        talk.show()
    }

    /** v3.6：血之契约——本局生命上限 -8%（整局有效）换一次天赋三选一；一次性，签后上限 <12 会被拒。 */
    private fun showPactDialog() {
        val talk = NpcTalk("🩸 血之契约")
        if (game.eventUsed) {
            talk.node(StoryText.PACT_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        var optionsNode: () -> Unit = {}
        optionsNode = {
            val cut = game.pactCutPreview()
            talk.node("${StoryText.PACT_GREET}\n\n（签约代价：生命上限 -$cut（${game.maxHp} → ${game.maxHp - cut}），这一局都不会恢复；回报：立刻选一项天赋）",
                "以血签约" to {
                    when (game.resolvePactSign()) {
                        0 -> talk.node("${StoryText.PACT_OK}\n\n（选一项天赋的机会——离开石碑就会开启）",
                            "离开" to { talk.close() })
                        -2 -> talk.node("${StoryText.PACT_REFUSE}\n\n（你的生命上限：${game.maxHp}）",
                            "再想想" to { optionsNode() },
                            "离开" to { talk.close() })
                        else -> talk.close()
                    }
                },
                "离开" to { talk.close() })
        }
        optionsNode()
        talk.show()
    }

    /** v3.16：诅咒祭坛——自愿接受本层诅咒（全怪生命 +25% · 攻击 +15%，Boss 减半）
     *  换回报（金币 ×2 · 经验 ×1.3 · 掉落品质倾斜）；一次性接受、下楼消散。
     *  离开不消耗：先给一句挽留台词，可回心转意也可真的走（祭坛不锁、随时再来）。 */
    private fun showCurseDialog() {
        val talk = NpcTalk("💀 诅咒祭坛")
        if (game.eventUsed) {
            talk.node(StoryText.CURSE_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        var optionsNode: () -> Unit = {}
        optionsNode = {
            talk.node("${StoryText.CURSE_GREET}\n\n（接受诅咒：本层怪物生命 +25% · 攻击 +15%，Boss 减半；回报：金币 ×2 · 经验 ×1.3 · 掉落品质更好。下楼即散，一层只能接受一次）",
                "接受诅咒" to {
                    if (game.resolveCurseAccept() == 0) {
                        talk.node("${StoryText.CURSE_OK}\n\n（诅咒已生效——这一层剩下的路，疼和富都翻倍）",
                            "离开" to { talk.close() })
                    } else talk.close()
                },
                "离开" to {
                    talk.node(StoryText.CURSE_REFUSE,
                        "还是接受" to { optionsNode() },
                        "真的离开" to { talk.close() })
                })
        }
        optionsNode()
        talk.show()
    }

    /** v3.29：守望者残影——聆听（看透本层）与试炼（先赏后战）二选一，一次性；
     *  数值结算全在 Game.resolveRemnantListen/Trial，这里只管呈现。 */
    private fun showRemnantDialog() {
        val talk = NpcTalk("🌫 守望者残影")
        if (game.eventUsed) {
            talk.node(StoryText.REMNANT_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        talk.node("${StoryText.REMNANT_GREET}\n\n（聆听残影：点亮本层全部房间；接受试炼：先得馈赠——随机改装件一件 + 金币 ${Game.REMNANT_GOLD_BASE + Game.REMNANT_GOLD_PER_FLOOR * game.floor}，再迎战残影唤出的两名守卫（一名精英）。只能选一样，选过残影即散）",
            "聆听残影" to {
                if (game.resolveRemnantListen() == 0) {
                    talk.node("${StoryText.REMNANT_LISTEN_OK}\n\n（本层地图已全部点亮）",
                        "离开" to { talk.close() })
                } else talk.close()
            },
            "接受试炼" to {
                if (game.resolveRemnantTrial() == 0) {
                    talk.node("${StoryText.REMNANT_TRIAL_OK}\n\n（馈赠已到账——守卫就在房里，拔刀吧）",
                        "迎战" to { talk.close() })
                } else talk.close()
            },
            "离开" to { talk.close() })
        talk.show()
    }

    /** v3.29：残火熔炉——资源转换（药水×2→开刃+1 / 药剂×1→改装件），一次性；
     *  失败（药水不足/已满级/无药剂）不消耗事件，结算全在 Game 侧。 */
    private fun showFoundryDialog() {
        val talk = NpcTalk("🔥 残火熔炉")
        if (game.eventUsed) {
            talk.node(StoryText.FOUNDRY_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        var optionsNode: () -> Unit = {}
        optionsNode = {
            val kind = game.foundryElixirKind()
            val temperLabel = if (kind < 0) "以剂淬火（没有药剂）"
                else "以剂淬火（${Game.ELIX_NAMES[kind]} ×1 → 随机改装件）"
            talk.node("${StoryText.FOUNDRY_GREET}\n\n（当前开刃 +${game.forgeLevel}；普通药水 ${game.potions} 瓶。残火只淬一次，两种淬法选一样）",
                "以药淬火（药水 ×${Game.FOUNDRY_POTION_COST} → 开刃 +1）" to {
                    when (game.resolveFoundryQuench()) {
                        0 -> talk.node("${StoryText.FOUNDRY_QUENCH_OK}\n\n（武器开刃 +${game.forgeLevel}）",
                            "离开" to { talk.close() })
                        -3 -> talk.node(StoryText.FOUNDRY_MAXED,
                            "换个淬法" to { optionsNode() },
                            "离开" to { talk.close() })
                        else -> talk.node(StoryText.FOUNDRY_NO_POTION,
                            "换个淬法" to { optionsNode() },
                            "离开" to { talk.close() })
                    }
                },
                temperLabel to {
                    if (game.resolveFoundryTemper() == 0) {
                        talk.node(StoryText.FOUNDRY_TEMPER_OK,
                            "离开" to { talk.close() })
                    } else {
                        talk.node(StoryText.FOUNDRY_NO_ELIXIR,
                            "换个淬法" to { optionsNode() },
                            "离开" to { talk.close() })
                    }
                },
                "离开" to { talk.close() })
        }
        optionsNode()
        talk.show()
    }

    /** v3.29：无名书记——局内改约（换约 80 / 撕毁 150 / 无约免费随机补签），一次性；
     *  每日模式书记只给 flavor（Game.canAmendContract 守卫，resolve 亦同口径返回 -3）。 */
    private fun showScribeDialog() {
        val talk = NpcTalk("📜 无名书记")
        if (game.eventUsed) {
            talk.node(StoryText.SCRIBE_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        if (!game.canAmendContract()) {
            talk.node(StoryText.SCRIBE_DAILY, "离开" to { talk.close() })
            talk.show()
            return
        }
        var optionsNode: () -> Unit = {}
        optionsNode = {
            if (game.contractId == Game.CONTRACT_NONE) {
                talk.node("${StoryText.SCRIBE_GREET}\n\n（你现在没有契约在身）",
                    "请书记补签（免费 · 随机一份）" to {
                        val id = game.resolveScribeSign()
                        if (id >= 0) {
                            talk.node("${StoryText.SCRIBE_SIGN_OK}\n\n（新契约：${Game.CONTRACT_NAMES[id]}：${Game.CONTRACT_COST[id]} ⇄ ${Game.CONTRACT_GAIN[id]}）",
                                "离开" to { talk.close() })
                        } else talk.close()
                    },
                    "离开" to { talk.close() })
            } else {
                val cur = game.contractId
                talk.node("${StoryText.SCRIBE_GREET}\n\n（当前契约：${Game.CONTRACT_NAMES[cur]}：${Game.CONTRACT_COST[cur]} ⇄ ${Game.CONTRACT_GAIN[cur]}；你有 ${game.gold} 金币）",
                    "换约（${Game.SCRIBE_SWAP_COST} 金 · 随机换一份）" to {
                        val id = game.resolveScribeSwap()
                        if (id >= 0) {
                            talk.node("${StoryText.SCRIBE_SWAP_OK}\n\n（新契约：${Game.CONTRACT_NAMES[id]}：${Game.CONTRACT_COST[id]} ⇄ ${Game.CONTRACT_GAIN[id]}）",
                                "离开" to { talk.close() })
                        } else {
                            talk.node(StoryText.SCRIBE_POOR,
                                "再想想" to { optionsNode() },
                                "离开" to { talk.close() })
                        }
                    },
                    "撕毁契约（${Game.SCRIBE_TEAR_COST} 金）" to {
                        if (game.resolveScribeTear() == 0) {
                            talk.node(StoryText.SCRIBE_TEAR_OK,
                                "离开" to { talk.close() })
                        } else {
                            talk.node(StoryText.SCRIBE_POOR,
                                "再想想" to { optionsNode() },
                                "离开" to { talk.close() })
                        }
                    },
                    "离开" to { talk.close() })
            }
        }
        optionsNode()
        talk.show()
    }

    /** v4.14：时空裂隙——踏入传送+改装件 / 稳住心神回血，一次性；结算全在 Game 侧。 */
    private fun showRiftDialog() {
        val talk = NpcTalk("🌀 时空裂隙")
        if (game.eventUsed) {
            talk.node(StoryText.RIFT_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        talk.node("${StoryText.RIFT_GREET}\n\n（踏入裂隙：随机传送到本层另一间房，并得随机改装件一件——落点可能是战斗房；稳住心神：回复 ${(Game.RIFT_HEAL_FRAC * 100).toInt()}% 最大生命。只能选一样）",
            "踏入裂隙" to {
                when (game.resolveRiftEnter()) {
                    0 -> talk.node(StoryText.RIFT_ENTER_OK, "环顾四周" to { talk.close() })
                    -2 -> talk.node("裂隙那头一片混沌，落点无处可寻——它拒绝了你。换个选择吧。",
                        "稳住心神" to {
                            game.resolveRiftCalm()
                            talk.node(StoryText.RIFT_CALM_OK, "离开" to { talk.close() })
                        },
                        "离开" to { talk.close() })
                    else -> talk.close()
                }
            },
            "稳住心神（回血）" to {
                game.resolveRiftCalm()
                talk.node(StoryText.RIFT_CALM_OK, "离开" to { talk.close() })
            },
            "离开" to { talk.close() })
        talk.show()
    }

    /**
     * v4.14：献祭祭坛——先选回报（残响/天赋），再从背包选件，二次确认后献祭
     * （不可撤销）。无装备时选项文案明示、点选只给 flavor 不消耗事件。
     */
    private fun showSacrificeDialog() {
        val talk = NpcTalk("🩸 献祭祭坛")
        if (game.eventUsed) {
            talk.node(StoryText.SACRIFICE_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        var optionsNode: () -> Unit = {}
        fun pickItemNode(rewardKind: Int) {
            if (game.backpack.isEmpty()) {
                talk.node("祭坛的凹槽空等着——你的背包里没有可献的装备。已穿戴的不算，祭坛只收行囊里的。",
                    "再想想" to { optionsNode() },
                    "离开" to { talk.close() })
                return
            }
            val opts = ArrayList<Pair<String, () -> Unit>>()
            for ((idx, e) in game.backpack.withIndex()) {
                val name = e.weapon?.displayName() ?: e.armor!!.displayName()
                val rarity = game.sacrificeRarityAt(idx)
                val reward = if (rewardKind == 1) "天赋三选一"
                    else "残响 +${Game.SACRIFICE_SHARDS[rarity]}"
                opts.add("献祭 $name（$reward）" to {
                    talk.node("确定要献祭「$name」吗？献祭不可撤销，这件装备将永远消失。",
                        "确定献祭" to {
                            val r = game.resolveSacrifice(idx, rewardKind)
                            if (r >= 0) {
                                talk.node(StoryText.SACRIFICE_OK +
                                    if (rewardKind == 1) "\n\n（一次天赋三选一，关掉对话即开启）"
                                    else "\n\n（残响 +$r，结算时一并带回）",
                                    "离开" to { talk.close() })
                            } else talk.close()
                        },
                        "再想想" to { pickItemNode(rewardKind) })
                })
            }
            opts.add("再想想" to { optionsNode() })
            opts.add("离开" to { talk.close() })
            talk.node("选一件背包里的装备献上祭坛（共 ${game.backpack.size} 件）：",
                *opts.toTypedArray())
        }
        optionsNode = {
            talk.node("${StoryText.SACRIFICE_GREET}\n\n（献祭背包中一件装备：按稀有度换残响 ${Game.SACRIFICE_SHARDS.joinToString("/")}，或换一次天赋三选一。只能献一次）",
                "献祭换残响" to { pickItemNode(0) },
                "献祭换天赋" to { pickItemNode(1) },
                "离开" to { talk.close() })
        }
        optionsNode()
        talk.show()
    }

    /**
     * v4.14：诅咒宝箱——传说武器/史诗防具二选一预掷展示，开箱即刷两名精英守卫
     * 并锁门；不开箱离开不消耗、宝箱保留可回头开。
     */
    private fun showCursedChestDialog() {
        val talk = NpcTalk("🗝 诅咒宝箱")
        if (game.eventUsed) {
            talk.node(StoryText.CURSED_USED, "离开" to { talk.close() })
            talk.show()
            return
        }
        game.prepareCursedChest()
        val w = game.cursedWeapon
        val a = game.cursedArmor
        talk.nodeWithIcons("${StoryText.CURSED_GREET}\n\n（开箱二选一：上排左=传说武器「${w?.displayName()}」、右=史诗防具「${a?.displayName()}」；开箱同时唤出两名精英守卫并锁门，清完才开。不开可直接走，宝箱留着）",
            listOfNotNull(w?.let { itemIconView(it, null) }, a?.let { itemIconView(null, it) }),
            "取 ${w?.displayName()}" to {
                if (game.resolveCursedChest(true) == 0) {
                    talk.node(StoryText.CURSED_OPEN_OK, "迎战守卫" to { talk.close() })
                } else talk.close()
            },
            "取 ${a?.displayName()}" to {
                if (game.resolveCursedChest(false) == 0) {
                    talk.node(StoryText.CURSED_OPEN_OK, "迎战守卫" to { talk.close() })
                } else talk.close()
            },
            "不开，离开" to { talk.close() })
        talk.show()
    }

    /** v4.64：装备货品行（图形图标 + 文案，热区 ≥56dp）——商店/黑市武器防具
     *  不再用 ⚔/🛡 文字当图标，图标与背包/掉落同源（每件独立组合）。 */
    private fun gearShopRow(weapon: Weapon?, armor: ArmorPiece?, label: String,
                            dimmed: Boolean = false, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            background = UiKit.jellyBtn(this@MainActivity, UiKit.panelFillAlt,
                UiKit.strokeDark, UiKit.textSub, baseDp = 3f)
            setPadding(dp(8), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            isClickable = true; isFocusable = true
            contentDescription = label
            UiKit.setDimmed(this, dimmed)
            UiKit.pressFeedback(this)
            setOnClickListener { Sfx.play("click"); onClick() }
        }
        row.addView(itemIconView(weapon, armor))
        row.addView(TextView(this).apply {
            text = label
            textSize = UiKit.textBody
            setTextColor(UiKit.textMain)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10) }
        })
        return row
    }

    private fun shopButton(label: String, dimmed: Boolean = false, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = UiKit.textBody
        isAllCaps = false
        setTextColor(UiKit.textMain)
        background = UiKit.jellyBtn(
            this@MainActivity, UiKit.panelFillAlt, UiKit.strokeDark, UiKit.textSub, baseDp = 3f)
        minHeight = dp(UiKit.minHitDp)   // v4.19：货品行热区下限与全站一致
        UiKit.setDimmed(this, dimmed)    // v4.19：不可购/已购统一置灰（点击仍弹说明）
        setPadding(dp(10), dp(6), dp(10), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
        UiKit.pressFeedback(this)   // v4.20
        setOnClickListener { Sfx.play("click"); onClick() }
    }

    /**
     * 分段条（v1.7.4，规格 L2）：圆角描边槽 + 填充 + 顶部高光带 + 分段刻度。
     * alert=true 时填充在深/亮两档红色间按 0.4s 节拍闪烁（低血警示），
     * 闪烁靠 refreshHud 在低血时持续 invalidate 驱动，本类不自开计时器。
     */
    class SegmentBarView(
        context: Context,
        private val fillColor: Int,
        private val segments: Int = 10
    ) : View(context) {
        /** v4.37 评审团：掉血残影——frac 下降时旧值以白色残影留置 0.25s 再
         *  0.35s 内回落到新值，单次掉血量一眼可读；回血直接跟随不留影。 */
        var frac: Float = 1f
            set(v) {
                val nv = v.coerceIn(0f, 1f)
                if (nv < field - 0.001f) {
                    // v4.37 修复轮：连段掉血残影取累计差值——回落途中再掉血，
                    // 残影抬到当前显示值与掉血前值的大者并重置留置计时，不回跳不抖
                    val el = (System.currentTimeMillis() - ghostStartMs) / 1000f
                    val shown = if (ghostFrac <= field || el < 0.25f) ghostFrac
                        else maxOf(field, ghostFrac - (ghostFrac - field) * ((el - 0.25f) / 0.35f).coerceIn(0f, 1f))
                    ghostFrac = maxOf(shown, field)
                    ghostStartMs = System.currentTimeMillis()
                } else if (nv >= ghostFrac) {
                    ghostFrac = nv
                }
                field = nv
            }
        private var ghostFrac: Float = 1f
        private var ghostStartMs: Long = 0L
        var alert: Boolean = false
        /** v3.15：护盾覆层占比（护盾量/生命上限）——画在血量填充右侧的浅蓝段，
         *  总宽仍以生命上限为满格（护盾 + 当前血量超过上限时覆层截到右缘）。 */
        var shieldFrac: Float = 0f
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val rect = android.graphics.RectF()
        private val clipPath = android.graphics.Path()
        private val density = context.resources.displayMetrics.density

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val radius = 2f * density // v4.25 血/蓝条方头像素条（原全圆角）
            val strokeW = 2f * density
            // 槽体（填充区内缩半个描边宽，保证描边完整落在视图内）
            rect.set(strokeW / 2f, strokeW / 2f, w - strokeW / 2f, h - strokeW / 2f)
            clipPath.reset()
            clipPath.addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = Color.rgb(30, 24, 20) // v4.23 规格槽底 #1E1814
            canvas.drawRect(0f, 0f, w, h, paint)
            // v4.37 掉血残影段（填充之下、槽底之上）：留置后回落，自驱动重绘
            val fNow = frac.coerceIn(0f, 1f)
            if (ghostFrac > fNow + 0.001f) {
                val el = (System.currentTimeMillis() - ghostStartMs) / 1000f
                val g = if (el < 0.25f) ghostFrac
                        else maxOf(fNow, ghostFrac - (ghostFrac - fNow) * ((el - 0.25f) / 0.35f).coerceIn(0f, 1f))
                if (el >= 0.6f) ghostFrac = fNow
                paint.color = Color.argb(200, 255, 240, 220)
                canvas.drawRect(0f, 0f, w * g.coerceIn(0f, 1f), h, paint)
                postInvalidateDelayed(33L)
            }
            // 填充
            val f = frac.coerceIn(0f, 1f)
            if (f > 0f) {
                paint.color = if (alert) {
                    if ((System.currentTimeMillis() / 400L) % 2L == 0L) UiKit.hpRedLow else fillColor
                } else fillColor
                canvas.drawRect(0f, 0f, w * f, h, paint)
                // 顶部高光带（果冻光泽）
                paint.color = UiKit.withAlpha(Color.WHITE, 36)
                canvas.drawRect(0f, 0f, w * f, h * 0.38f, paint)
            }
            // v3.15：护盾覆层——紧贴血量右端起的浅蓝段（满血时从右缘外截断、不显示溢出）
            val sf = shieldFrac.coerceIn(0f, 1f)
            if (sf > 0f && f < 1f) {
                paint.color = UiKit.withAlpha(UiKit.infoBlue, 215)
                canvas.drawRect(w * f, 0f, w * minOf(1f, f + sf), h, paint)
                paint.color = UiKit.withAlpha(Color.WHITE, 60)
                canvas.drawRect(w * f, 0f, w * minOf(1f, f + sf), h * 0.38f, paint)
            }
            // 分段刻度
            if (segments > 1) {
                paint.color = UiKit.overlayDark
                val segW = 1.6f * density
                for (i in 1 until segments) {
                    val x = w * i / segments
                    canvas.drawRect(x - segW / 2f, 0f, x + segW / 2f, h, paint)
                }
            }
            canvas.restore()
            // 描边
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = strokeW
            paint.color = UiKit.steelDeep // v4.25 冷钢描边统一HUD
            canvas.drawRoundRect(rect, radius, radius, paint)
            paint.style = android.graphics.Paint.Style.FILL
        }
    }
}
