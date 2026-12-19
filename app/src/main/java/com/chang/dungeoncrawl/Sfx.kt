package com.chang.dungeoncrawl

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.SoundPool
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.random.Random

/**
 * 音效与背景音乐（v1.7.8）：全部程序合成的 8-bit 风格资源（scripts/gen_audio.py 生成，
 * 存 res/raw）。SoundPool 播短音效（同名 50ms 节流防叠爆），MediaPlayer 循环播 BGM。
 * 开关存 SharedPreferences("dungeon") 的 sfx_on / music_on，默认都开。
 * 所有入口都吞异常：音频子系统出任何问题都不许把游戏带崩（本版主题就是治卡退）。
 */
object Sfx {

    // 事件名 → res/raw 文件名（无扩展名）。本工程手工构建不生成 R 类，
    // 资源 id 一律走 resources.getIdentifier（与 UiKit 取 sprites 的做法一致）。
    private val RES = mapOf(
        "swing" to "sfx_swing", "hit" to "sfx_hit", "die" to "sfx_die",
        "hurt" to "sfx_hurt", "coin" to "sfx_coin", "potion" to "sfx_potion",
        "levelup" to "sfx_levelup", "door" to "sfx_door", "chest" to "sfx_chest",
        "roll" to "sfx_roll", "skill" to "sfx_skill", "click" to "sfx_click",
        "boss" to "sfx_boss", "victory" to "sfx_victory",
        // v3.20：分级命中音（重击更沉、暴击更亮）+ 12 把武器各自的开火音（gen_audio.py 合成）
        "hitheavy" to "sfx_hitheavy", "crit" to "sfx_crit",
        "wpn_pistol" to "sfx_wpn_pistol", "wpn_scatter" to "sfx_wpn_scatter",
        "wpn_bow" to "sfx_wpn_bow", "wpn_boomerang" to "sfx_wpn_boomerang",
        "wpn_laser" to "sfx_wpn_laser", "wpn_ice" to "sfx_wpn_ice",
        "wpn_poison" to "sfx_wpn_poison", "wpn_greatsword" to "sfx_wpn_greatsword",
        "wpn_spear" to "sfx_wpn_spear", "wpn_moonblade" to "sfx_wpn_moonblade",
        "wpn_blast" to "sfx_wpn_blast", "wpn_thunder" to "sfx_wpn_thunder",
        // v3.25：新武器 2 把的开火音（蓄能重炮轰隆 / 追踪蜂刺蜂鸣）
        "wpn_charge" to "sfx_wpn_charge", "wpn_homing" to "sfx_wpn_homing",
        // v4.51：补三缺音（shoot 此前无资源一直静默；爆炸/连击此前借 hitheavy/levelup）
        "shoot" to "sfx_shoot", "explosion" to "sfx_explosion", "combo" to "sfx_combo"
    )
    private const val MUSIC_VOLUME = 0.32f
    private const val SFX_BASE_VOLUME = 0.9f   // v2.3 前 play() 写死的 0.9，抽为总线基线

    private var pool: SoundPool? = null
    private val soundIds = HashMap<String, Int>()
    private val lastPlayMs = HashMap<String, Long>()
    private var music: MediaPlayer? = null
    private var fadingOut: MediaPlayer? = null   // v4.51 交叉淡化中的旧轨
    private var fadeStep: Runnable? = null      // v4.76 审查 P1：进行中的淡化回调，连切时先取消
    private var inForeground = false
    // v4.51：duck 包络（Handler 30ms 步进驱动，参数见 AudioLogic）
    private val handler = Handler(Looper.getMainLooper())
    private var duckStartMs = -1L
    private var lastHurtDuckMs = -10000L
    private var focusDuck = false    // 音频焦点 CAN_DUCK 压低
    private var focusPaused = false  // 音频焦点 TRANSIENT/LOSS 暂停
    private var coinStep = 0
    private var lastCoinMs = -10000L
    private val audioRnd = Random(System.nanoTime())  // 只供变调，绝不碰游戏 RNG
    private var appCtx: Context? = null

    // ---- v3.28：五主题专属 BGM（下标 = Game.themeOf 的主题号）----
    // 0 石砌沿用原 bgm_dungeon（开始菜单也播它）；其余四轨 v3.28 程序合成补齐
    // （scripts/gen_audio.py 的 theme_bgm 段）。切歌只由 MainActivity 在主题
    // 变化时调 setMusicTheme，Sfx 内部不读游戏状态。
    // v4.76：尾加场景三轨（5 菜单/营地 bgm_menu、6 精英房 bgm_elite、7 Boss 战
    // bgm_boss，gen_audio.py 程序合成）；选轨口径见 AudioLogic.bgmTrackFor。
    val BGM_BY_THEME = arrayOf("bgm_dungeon", "bgm_lava", "bgm_ice", "bgm_void", "bgm_abyss",
        "bgm_menu", "bgm_elite", "bgm_boss")
    private var musicTheme = -1

    var sfxEnabled = true
        private set
    var musicEnabled = true
        private set

    // ---- v2.3：音量滑杆（0–100%）----
    // 与开关的关系：开关是静音闸门（关 = 完全不播，与音量无关）；滑杆管闸门内的大小。
    // 映射按技能文件音频条：百分比先平方再作增益（slider²），低段更细腻；
    // 增益乘在总线基线上（音乐 MUSIC_VOLUME / 音效 SFX_BASE_VOLUME），不逐 clip 调。
    // 默认 100% → 增益 1.0 → 与 v2.2 及以前的实际音量逐值一致，老用户无感。
    var musicVolumePct = 100
        private set
    var sfxVolumePct = 100
        private set

    /** 滑杆百分比 → 总线增益（平方映射）。纯函数，JVM 可测。 */
    fun sliderToGain(pct: Int): Float {
        val f = pct.coerceIn(0, 100) / 100f
        return f * f
    }

    private fun musicGain(): Float =
        MUSIC_VOLUME * sliderToGain(musicVolumePct) * AudioLogic.bgmTrim(musicTheme.coerceAtLeast(0))

    /** v4.51：现行 BGM 实际增益 = 总线 × duck 包络 × 焦点压低。 */
    private fun currentMusicGain(): Float {
        var g = musicGain()
        if (duckStartMs >= 0) {
            val e = AudioLogic.duckEnvelope(SystemClock.uptimeMillis() - duckStartMs)
            g *= e
            if (e >= 1f) duckStartMs = -1L
        }
        if (focusDuck) g *= 0.3f
        return g
    }

    private fun applyMusicVolume() {
        try { val g = currentMusicGain(); music?.setVolume(g, g) } catch (e: Exception) { }
    }

    private val duckTick = object : Runnable {
        override fun run() {
            applyMusicVolume()
            if (duckStartMs >= 0) handler.postDelayed(this, 30L)
        }
    }

    /** v4.51：大事件 duck（受击带 2s 冷却防泵；其余事件直接触发/续期）。 */
    private fun triggerDuck(name: String) {
        if (!AudioLogic.duckTrigger(name)) return
        val now = SystemClock.uptimeMillis()
        if (name == "hurt") {
            if (now - lastHurtDuckMs < AudioLogic.DUCK_HURT_COOLDOWN_MS) return
            lastHurtDuckMs = now
        }
        duckStartMs = now
        handler.removeCallbacks(duckTick)
        handler.post(duckTick)
    }
    private fun sfxGain(): Float = SFX_BASE_VOLUME * sliderToGain(sfxVolumePct)

    fun init(ctx: Context) {
        try {
            appCtx = ctx.applicationContext
            val prefs = ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
            sfxEnabled = prefs.getBoolean("sfx_on", true)
            musicEnabled = prefs.getBoolean("music_on", true)
            musicVolumePct = prefs.getInt("music_vol", 100).coerceIn(0, 100)
            sfxVolumePct = prefs.getInt("sfx_vol", 100).coerceIn(0, 100)
            if (pool == null) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                pool = SoundPool.Builder().setMaxStreams(AudioLogic.MAX_STREAMS).setAudioAttributes(attrs).build()
                val p = pool!!
                for ((name, file) in RES) {
                    val id = ctx.resources.getIdentifier(file, "raw", ctx.packageName)
                    if (id != 0) soundIds[name] = p.load(ctx, id, 1)
                }
            }
            if (music == null) {
                musicTheme = AudioLogic.BGM_MENU   // v4.76：启动即菜单轨
                music = createMusic(BGM_BY_THEME[AudioLogic.BGM_MENU])
            }
        } catch (e: Exception) { /* 音频初始化失败就全程静默，不影响游戏 */ }
    }

    /** 按资源名建循环播放器（音量走现行总线增益）；资源缺失/创建失败返回 null。 */
    private fun createMusic(resName: String): MediaPlayer? {
        val c = appCtx ?: return null
        val id = c.resources.getIdentifier(resName, "raw", c.packageName)
        if (id == 0) return null
        return MediaPlayer.create(c, id)?.apply {
            isLooping = true
            val g = currentMusicGain()
            setVolume(g, g)
        }
    }

    /**
     * v3.28：切换主题 BGM。同主题重复调用无操作；新轨创建失败则保留旧轨继续播
     * （不至于静默）；切换后按现行开关/前台状态决定播/停（syncMusic 收口）。
     */
    fun setMusicTheme(theme: Int) {
        try {
            if (theme !in BGM_BY_THEME.indices) return
            if (theme == musicTheme && music != null) return
            val np = createMusic(BGM_BY_THEME[theme]) ?: return
            val old = music
            music = np
            musicTheme = theme
            // v4.51：0.4s 等功率交叉淡化（旧轨淡出后释放；无旧轨/未在播直接切）
            if (old != null && old.isPlaying && musicEnabled && inForeground && !focusPaused) {
                fadeStep?.let { handler.removeCallbacks(it) }; fadeStep = null
                try { fadingOut?.release() } catch (e: Exception) { }
                fadingOut = old
                np.setVolume(0f, 0f)
                np.start()
                val t0 = SystemClock.uptimeMillis()
                val base = currentMusicGain()
                val step = object : Runnable {
                    override fun run() {
                        val t = (SystemClock.uptimeMillis() - t0).toFloat() / AudioLogic.CROSSFADE_MS
                        val (go, gn) = AudioLogic.crossfadeGains(t)
                        try { old.setVolume(base * go, base * go) } catch (e: Exception) { }
                        try { np.setVolume(base * gn, base * gn) } catch (e: Exception) { }
                        if (t < 1f) handler.postDelayed(this, 30L)
                        else {
                            fadeStep = null
                            try { old.stop() } catch (e: Exception) { }
                            try { old.release() } catch (e: Exception) { }
                            if (fadingOut === old) fadingOut = null
                            applyMusicVolume()
                        }
                    }
                }
                fadeStep = step
                handler.post(step)
            } else {
                try { old?.stop() } catch (e: Exception) { }
                try { old?.release() } catch (e: Exception) { }
                syncMusic()
            }
        } catch (e: Exception) { }
    }

    /** v4.81：rateMul≠1 时为定向变调（专属机制/击杀分档/低血心跳），精确采用、
     *  不叠随机变调保身份；rateMul=1 走原口径（金币阶梯/随机变调/原调）。 */
    fun play(name: String, rateMul: Float = 1f) {
        if (!sfxEnabled) return
        val p = pool ?: return
        val id = soundIds[name] ?: return
        val now = SystemClock.uptimeMillis()
        // v4.81：同名节流分级（AudioLogic.throttleMs，替代统一 50ms）；
        // 审查 P2 修：定向变调（rateMul≠1）用独立节流键——专属音与自家武器开火音
        // 同名（如游侠 wpn_bow）不再互吞，低血心跳 hitheavy×0.5 也不与真实重击争流
        val throttleKey = if (rateMul != 1f) "$name@$rateMul" else name
        if (now - (lastPlayMs[throttleKey] ?: 0L) < AudioLogic.throttleMs(name)) return
        lastPlayMs[throttleKey] = now
        val g = sfxGain()
        // v4.51：金币连拾阶梯优先于随机变调；其余高频重复音 ±5% 变调抗疲劳
        val rate = when {
            rateMul != 1f -> rateMul.coerceIn(0.5f, 2f)
            name == "coin" -> {
                coinStep = if (now - lastCoinMs <= AudioLogic.COIN_LADDER_WINDOW_MS)
                    minOf(coinStep + 1, AudioLogic.COIN_LADDER_MAX) else 0
                lastCoinMs = now
                AudioLogic.coinRate(coinStep)
            }
            AudioLogic.pitchVaries(name) -> AudioLogic.pitchRate(audioRnd.nextFloat())
            else -> 1f
        }
        try { p.play(id, g, g, AudioLogic.priorityOf(name), 0, rate) } catch (e: Exception) { }
        triggerDuck(name)
    }

    /** 前台：音乐开着就（继续）播。 */
    fun onForeground() {
        inForeground = true
        requestFocus()
        syncMusic()
    }

    // ---- v4.51：音频焦点（来电/其他 App 播放时让位，恢复自动续播）----
    private var focusRequest: AudioFocusRequest? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        try {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    focusDuck = true; applyMusicVolume()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS -> {
                    focusPaused = true; syncMusic()
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    focusDuck = false; focusPaused = false; syncMusic()
                }
            }
        } catch (e: Exception) { }
    }

    private fun requestFocus() {
        try {
            val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (focusRequest == null) {
                focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setOnAudioFocusChangeListener(focusListener, handler)
                    .build()
            }
            am.requestAudioFocus(focusRequest!!)
        } catch (e: Exception) { }
    }

    /** 后台：音乐暂停（不释放，回来续播）。 */
    fun onBackground() {
        inForeground = false
        try { if (music?.isPlaying == true) music?.pause() } catch (e: Exception) { }
    }

    private fun syncMusic() {
        try {
            val m = music ?: return
            if (musicEnabled && inForeground && !focusPaused) {
                if (!m.isPlaying) m.start()
                applyMusicVolume()
            } else if (m.isPlaying) {
                m.pause()
            }
        } catch (e: Exception) { }
    }

    fun setSfxEnabled(ctx: Context, on: Boolean) {
        sfxEnabled = on
        try {
            ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
                .edit().putBoolean("sfx_on", on).apply()
        } catch (e: Exception) { }
        if (on) play("click")
    }

    fun setMusicEnabled(ctx: Context, on: Boolean) {
        musicEnabled = on
        try {
            ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
                .edit().putBoolean("music_on", on).apply()
        } catch (e: Exception) { }
        syncMusic()
    }

    /** v2.3：音乐音量（0–100），立即作用到 MediaPlayer 并落 prefs（键 music_vol）。 */
    fun setMusicVolume(ctx: Context, pct: Int) {
        musicVolumePct = pct.coerceIn(0, 100)
        try {
            ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
                .edit().putInt("music_vol", musicVolumePct).apply()
            applyMusicVolume()
        } catch (e: Exception) { }
    }

    /** v2.3：音效音量（0–100），下一次 play 起效（总线增益），落 prefs（键 sfx_vol）。 */
    fun setSfxVolume(ctx: Context, pct: Int) {
        sfxVolumePct = pct.coerceIn(0, 100)
        try {
            ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
                .edit().putInt("sfx_vol", sfxVolumePct).apply()
        } catch (e: Exception) { }
    }

    fun release() {
        handler.removeCallbacks(duckTick)
        try { fadingOut?.release() } catch (e: Exception) { }
        fadingOut = null
        try { music?.release() } catch (e: Exception) { }
        music = null
        musicTheme = -1
        appCtx = null
        try { pool?.release() } catch (e: Exception) { }
        pool = null
        soundIds.clear()
        lastPlayMs.clear()
    }
}
