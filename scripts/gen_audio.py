#!/usr/bin/env python3
"""v1.7.8 音效合成：8-bit 复古风短音效 + 地牢氛围 BGM，全部程序合成、无外部素材。
输出 WAV 到 /tmp 后由调用方 ffmpeg 转 OGG 进 res/raw。采样率 22050 单声道。
"""
import numpy as np, math, os, sys

SR = 22050
OUT = sys.argv[1] if len(sys.argv) > 1 else "/tmp/dungeon_audio"
os.makedirs(OUT, exist_ok=True)
rng = np.random.default_rng(42)

def t_axis(dur): return np.arange(int(SR * dur)) / SR

def env_ad(n, a=0.01, d=None):
    """attack-decay 包络，长度 n"""
    t = np.arange(n)
    e = np.exp(-t / (SR * (d if d else 0.08)))
    atk = np.minimum(1.0, t / max(1, int(SR * a)))
    return e * atk

def tone(freq, dur, wave="square", vol=0.5, slide_to=None, decay=0.08):
    t = t_axis(dur); n = len(t)
    if slide_to is not None:
        f = freq + (slide_to - freq) * (t / dur)
        ph = 2 * np.pi * np.cumsum(f) / SR
    else:
        ph = 2 * np.pi * freq * t
    if wave == "square": s = np.sign(np.sin(ph))
    elif wave == "saw": s = 2 * (ph / (2 * np.pi) - np.floor(0.5 + ph / (2 * np.pi)))
    elif wave == "tri": s = 2 * np.abs(2 * (ph / (2 * np.pi) - np.floor(0.5 + ph / (2 * np.pi)))) - 1
    else: s = np.sin(ph)
    # 方波/锯齿过一遍简单低通去毛刺
    if wave in ("square", "saw"):
        k = 4
        s = np.convolve(s, np.ones(k) / k, mode="same")
    return s * env_ad(n, d=decay) * vol

def noise(dur, vol=0.4, decay=0.06, lp=8):
    n = int(SR * dur)
    s = rng.standard_normal(n)
    s = np.convolve(s, np.ones(lp) / lp, mode="same")
    return s * env_ad(n, d=decay) * vol

def arp(notes, step, wave="square", vol=0.42, decay=0.09, tail=0.05):
    total = step * len(notes) + tail
    out = np.zeros(int(SR * total))
    for i, f in enumerate(notes):
        seg = tone(f, step + tail, wave, vol, decay=decay)
        o = int(SR * step * i)
        out[o:o + len(seg)] += seg[:len(out) - o]
    return out

def mix(*tracks):
    n = max(len(x) for x in tracks)
    out = np.zeros(n)
    for x in tracks: out[:len(x)] += x
    return out

# v4.51 音响优化：逐 clip RMS 响度配平（评审团共识 A）。旧版全峰值归一，
# RMS 极差 8.6dB（回旋镖-8.5 vs 雷电-17.1）；现按层级目标 RMS 归一，
# tanh 软限幅保峰值 <=0.89，迭代 4 次逼近目标（实测偏差 <0.3dB）。
RMS_TARGET_DB = {
    "sfx_boss": -10.0, "sfx_victory": -10.5, "sfx_levelup": -10.5,
    "sfx_explosion": -10.0, "sfx_die": -10.5, "sfx_combo": -11.0,
    "sfx_hurt": -11.0, "sfx_hitheavy": -11.5, "sfx_crit": -12.0,
    "sfx_chest": -12.0, "sfx_door": -12.5, "sfx_skill": -12.5,
    "sfx_potion": -13.0, "sfx_hit": -12.7, "sfx_coin": -14.0,  # hit设计-13.5短clip补偿+0.8
    "sfx_shoot": -14.5, "sfx_swing": -14.5, "sfx_roll": -15.0,
    "sfx_click": -13.6,  # 设计-15短clip补偿+1.4
}
for _w in ["pistol","scatter","bow","boomerang","laser","ice","poison",
           "greatsword","spear","moonblade","blast","thunder","charge","homing"]:
    RMS_TARGET_DB["sfx_wpn_" + _w] = -13.5

def save(name, s, peak=0.82):
    s = np.asarray(s, dtype=np.float64)
    if name in RMS_TARGET_DB:
        target = 10 ** (RMS_TARGET_DB[name] / 20.0)
        g = target / (np.sqrt(np.mean(s ** 2)) or 1.0)
        for _ in range(4):
            y = np.tanh(s * g / 0.89) * 0.89
            rms = np.sqrt(np.mean(y ** 2)) or 1.0
            g *= target / rms
        s = np.tanh(s * g / 0.89) * 0.89
    else:
        m = np.max(np.abs(s)) or 1.0
        s = s / m * peak
    pcm = (s * 32767).astype(np.int16)
    import wave
    with wave.open(os.path.join(OUT, name + ".wav"), "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        w.writeframes(pcm.tobytes())
    print(f"{name}: {len(s)/SR:.2f}s")

# ---------------- SFX ----------------
save("sfx_swing", mix(noise(0.16, 0.5, 0.05, lp=24), tone(700, 0.14, "sine", 0.25, slide_to=180, decay=0.05)))
save("sfx_hit", mix(tone(210, 0.1, "square", 0.5, slide_to=70, decay=0.035), noise(0.05, 0.3, 0.02, lp=3)))
save("sfx_die", arp([392, 311, 233, 116], 0.07, "square", 0.45, decay=0.07, tail=0.1))
save("sfx_hurt", tone(170, 0.2, "saw", 0.5, slide_to=85, decay=0.07))
save("sfx_coin", arp([988, 1319], 0.07, "sine", 0.55, decay=0.12, tail=0.12))
save("sfx_potion", tone(420, 0.28, "sine", 0.5, slide_to=940, decay=0.12))
save("sfx_levelup", arp([523, 659, 784, 1047], 0.09, "square", 0.42, decay=0.1, tail=0.18))
save("sfx_door", mix(tone(95, 0.3, "sine", 0.6, slide_to=55, decay=0.12), noise(0.22, 0.18, 0.1, lp=40)))
save("sfx_chest", mix(tone(660, 0.09, "square", 0.35, decay=0.05),
                      np.concatenate([np.zeros(int(SR * 0.08)), tone(880, 0.12, "square", 0.35, decay=0.07)]),
                      np.concatenate([np.zeros(int(SR * 0.16)), tone(1320, 0.2, "sine", 0.35, decay=0.1)])))
save("sfx_roll", noise(0.22, 0.5, 0.09, lp=30))
save("sfx_skill", mix(tone(300, 0.35, "square", 0.4, slide_to=1250, decay=0.13),
                      tone(150, 0.35, "tri", 0.3, slide_to=620, decay=0.13)))
save("sfx_click", tone(1050, 0.055, "sine", 0.45, decay=0.02))
_tt = t_axis(0.65)
_growl = (np.sign(np.sin(2 * np.pi * 55 * _tt)) * 0.6 + np.sin(2 * np.pi * 58.3 * _tt) * 0.4) * (0.75 + 0.25 * np.sin(2 * np.pi * 9 * _tt))
save("sfx_boss", _growl * env_ad(len(_tt), a=0.03, d=0.3) * 0.55)
save("sfx_victory", arp([523, 659, 784, 1047, 784, 1047], 0.1, "square", 0.42, decay=0.11, tail=0.25))

# ---------------- v3.20：分级命中音 + 12 把武器开火音 ----------------
# 命中分档与 Game.dmgTierOf 对齐：普通 hit（已有）/ 重击 hitheavy（更低更沉）/ 暴击 crit（更亮）。
save("sfx_hitheavy", mix(tone(140, 0.15, "square", 0.55, slide_to=48, decay=0.05), noise(0.09, 0.35, 0.03, lp=18)))
save("sfx_crit", mix(arp([1319, 1760, 2217], 0.045, "square", 0.4, decay=0.05, tail=0.08), noise(0.06, 0.22, 0.02, lp=2)))
# 手枪：短促脆响（高频方波脆点 + 噪声咔哒）
save("sfx_wpn_pistol", mix(tone(880, 0.07, "square", 0.42, slide_to=240, decay=0.02), noise(0.04, 0.3, 0.012, lp=2)))
# 散射弩：闷响散射（重低通噪声 + 低频砰）
save("sfx_wpn_scatter", mix(noise(0.2, 0.55, 0.06, lp=26), tone(150, 0.16, "sine", 0.5, slide_to=55, decay=0.05)))
# 长弓：弦响破空（锯齿低滑 + 亮噪声呼啸）
save("sfx_wpn_bow", mix(tone(210, 0.13, "saw", 0.32, slide_to=95, decay=0.04), noise(0.11, 0.3, 0.035, lp=5)))
# 回旋镖：往返呼啸（正弦滑音去而复返）
save("sfx_wpn_boomerang", np.concatenate([tone(480, 0.13, "sine", 0.4, slide_to=920, decay=0.3),
                                           tone(920, 0.13, "sine", 0.4, slide_to=480, decay=0.06)]))
# 激光法杖：高频电滋（锯齿嗡鸣 + 方波泛音）
save("sfx_wpn_laser", mix(tone(1350, 0.16, "saw", 0.3, slide_to=1050, decay=0.05), tone(2700, 0.16, "square", 0.14, slide_to=2100, decay=0.05)))
# 冰杖：冰晶脆鸣（高频正弦琶音、长尾）
save("sfx_wpn_ice", arp([1568, 2093, 2637], 0.05, "sine", 0.42, decay=0.09, tail=0.14))
# 毒弩：低沉噗声（正弦下坠 + 钝噪声）
save("sfx_wpn_poison", mix(tone(320, 0.14, "sine", 0.5, slide_to=110, decay=0.045), noise(0.09, 0.26, 0.03, lp=14)))
# 大剑：沉重挥风（大低通噪声扫过 + 低频下坠）
save("sfx_wpn_greatsword", mix(noise(0.27, 0.55, 0.085, lp=34), tone(300, 0.22, "sine", 0.3, slide_to=75, decay=0.07)))
# 战矛：锐利突刺（亮噪声短促 + 高频下坠点）
save("sfx_wpn_spear", mix(noise(0.11, 0.42, 0.03, lp=4), tone(760, 0.09, "square", 0.3, slide_to=210, decay=0.03)))
# 月刃轮：环绕嗡鸣（三角波微颤滑音）
save("sfx_wpn_moonblade", mix(tone(820, 0.2, "tri", 0.42, slide_to=610, decay=0.06), tone(1640, 0.2, "sine", 0.16, slide_to=1220, decay=0.06)))
# 爆裂弩：低频爆响（大噪声 + 次低频轰）
save("sfx_wpn_blast", mix(noise(0.3, 0.6, 0.1, lp=44), tone(95, 0.28, "sine", 0.6, slide_to=38, decay=0.09)))
# 雷电法杖：电弧噼啪（极亮噪声脆裂 + 方波下坠）
save("sfx_wpn_thunder", mix(noise(0.15, 0.5, 0.04, lp=2), tone(190, 0.13, "square", 0.36, slide_to=55, decay=0.04)))
# 蓄能重炮：低沉轰隆 + 炮口闷爆（v3.25 新增）
save("sfx_wpn_charge", mix(noise(0.34, 0.62, 0.1, lp=40), tone(110, 0.32, "sine", 0.6, slide_to=42, decay=0.09)))
# 追踪蜂刺：高频蜂鸣上扬（方波双层，v3.25 新增）
save("sfx_wpn_homing", mix(tone(620, 0.16, "square", 0.2, slide_to=920, decay=0.05), tone(1240, 0.16, "square", 0.09, slide_to=1840, decay=0.05)))

# ---------------- v4.51：补三缺音（评审团共识 F）----------------
# shoot：炮台/宠物攻击（此前 sfx("shoot") 无资源一直静默）——轻短 pew，高频发射宜轻
save("sfx_shoot", mix(tone(920, 0.11, "sine", 0.4, slide_to=320, decay=0.035),
                      noise(0.03, 0.18, 0.012, lp=3)))
# explosion：爆裂桶（此前借 hitheavy）——低频轰 + 噪声爆，主能量 60-200Hz
save("sfx_explosion", mix(noise(0.45, 0.65, 0.13, lp=48),
                          tone(92, 0.42, "sine", 0.65, slide_to=36, decay=0.13),
                          noise(0.08, 0.3, 0.03, lp=4)))
# combo：连击里程碑（此前借 levelup）——五声音阶上行三音
save("sfx_combo", arp([784, 988, 1319], 0.06, "square", 0.4, decay=0.07, tail=0.1))

# ---------------- BGM：48 秒无缝循环（12 小节 × 4 秒，A 小调） ----------------
BAR = 4.0
CHORDS = [  # (根音 Hz, 和弦音 Hz 列表)
    (55.0, [220.0, 261.6, 329.6]),   # Am
    (55.0, [220.0, 261.6, 329.6]),   # Am
    (43.7, [174.6, 220.0, 261.6]),   # F
    (49.0, [196.0, 246.9, 293.7]),   # G
    (55.0, [220.0, 261.6, 329.6]),   # Am
    (55.0, [220.0, 261.6, 329.6]),   # Am
    (43.7, [174.6, 220.0, 261.6]),   # F
    (41.2, [164.8, 207.7, 246.9]),   # E
    (55.0, [220.0, 261.6, 329.6]),   # Am
    (43.7, [174.6, 220.0, 261.6]),   # F
    (65.4, [261.6, 329.6, 392.0]),   # C
    (41.2, [164.8, 207.7, 329.6]),   # E
]
total = BAR * len(CHORDS)
bgm = np.zeros(int(SR * total))
for bi, (root, notes) in enumerate(CHORDS):
    o = int(SR * BAR * bi); bl = int(SR * BAR)
    tt = t_axis(BAR)
    # 低音垫：根音正弦 + 五度，整小节缓慢呼吸包络
    pad_env = np.sin(np.pi * tt / BAR) ** 1.5
    bass = (np.sin(2 * np.pi * root * tt) + 0.5 * np.sin(2 * np.pi * root * 1.5 * tt)) * pad_env * 0.30
    bgm[o:o + bl] += bass
    # 和弦垫：正弦叠音（基频+轻微泛音），音量低
    for f in notes:
        bgm[o:o + bl] += (np.sin(2 * np.pi * f * tt) + 0.3 * np.sin(2 * np.pi * f * 2 * tt)) * pad_env * 0.045
    # 琶音：每 0.5 秒一个音，固定图案轮转和弦音（+八度点缀），短促衰减
    pat = [0, 1, 2, 1, 0, 2, 1, 2]
    for si, ci in enumerate(pat):
        f = notes[ci] * (2 if si == 7 else 1)
        seg = tone(f, 0.5, "tri", 0.16, decay=0.16)
        so = o + int(SR * 0.5 * si)
        bgm[so:so + len(seg)] += seg[:len(bgm) - so]
# 轻微回声让琶音连成氛围
d = int(SR * 0.375)
echo = np.zeros_like(bgm); echo[d:] = bgm[:-d] * 0.25
bgm = bgm + echo
save("bgm_dungeon", bgm, peak=0.5)

# ---------------- v3.28：四主题专属 BGM（与 bgm_dungeon 同规格：48 秒 / 12 小节 × 4 秒无缝循环） ----------------
# 五主题对照：0 石砌 = bgm_dungeon（A 小调三角琶音，原样不动）；1 熔火 = D 小调低沉 + 心跳
# 脉冲 + 慢琶音；2 寒冰 = C 小调高音正弦钟声琶音（亮、疏）；3 虚空 = E 弗里几亚失谐垫 +
# 极疏单音（漂移、无脉冲）；4 深渊回廊 = A 小调低声部 + 心跳脉冲 + 正弦琶音长回声（最暗）。
# 无缝手法：垫层每小节 sin^1.5 包络首尾归零；回声用 np.roll 绕回开头（尾巴不切断）。
def theme_bgm(name, chords, arp_step=0.5, arp_wave="tri", arp_vol=0.16, arp_decay=0.16,
              bass_vol=0.30, pad_vol=0.045, echo_delay=0.375, echo_amt=0.25,
              arp_pat=(0, 1, 2, 1, 0, 2, 1, 2), detune=0.0, pulse=False, perc=0):
    bar = 4.0
    total = bar * len(chords)
    out = np.zeros(int(SR * total))
    tt = t_axis(bar)
    pad_env = np.sin(np.pi * tt / bar) ** 1.5
    for bi, (root, notes) in enumerate(chords):
        o = int(SR * bar * bi); bl = int(SR * bar)
        out[o:o + bl] += (np.sin(2 * np.pi * root * tt) + 0.5 * np.sin(2 * np.pi * root * 1.5 * tt)) * pad_env * bass_vol
        if pulse:
            # 每小节两下低脉冲（根音低八度正弦短包络），熔火/深渊的「心跳」
            for pb in (0.0, 1.6):
                po = o + int(SR * pb)
                seg = tone(root / 2, 0.5, "sine", 0.5, decay=0.18)
                out[po:po + len(seg)] += seg[:len(out) - po] * 0.55
        for f in notes:
            for sgn in ((1.0,) if detune == 0 else (1.0 - detune, 1.0 + detune)):
                out[o:o + bl] += (np.sin(2 * np.pi * f * sgn * tt) + 0.3 * np.sin(2 * np.pi * f * 2 * sgn * tt)) * \
                    pad_env * (pad_vol / (2 if detune else 1))
        steps = int(bar / arp_step)
        for si in range(steps):
            ci = arp_pat[si % len(arp_pat)]
            f = notes[ci % len(notes)] * (2 if si == steps - 1 else 1)
            seg = tone(f, arp_step + 0.3, arp_wave, arp_vol, decay=arp_decay)
            so = o + int(SR * arp_step * si)
            out[so:so + len(seg)] += seg[:len(out) - so]
    if perc:
        # v4.76 打击乐层: perc=1 精英(每拍底鼓+反拍踩镲) / perc=2 Boss(双倍密度+军鼓噪声)
        beat = 0.5 if perc == 1 else 0.25
        t = 0.0
        while t < total:
            o = int(SR * t)
            kick = tone(120, 0.16, "sine", 0.55, slide_to=45, decay=0.05)
            out[o:o + len(kick)] += kick[:len(out) - o]
            if perc == 2 and round(t / beat) % 2 == 1:
                sn = noise(0.09, 0.30, 0.03, lp=3)
                out[o:o + len(sn)] += sn[:len(out) - o]
            ho = o + int(SR * beat / 2)
            if ho < len(out):
                hat = noise(0.04, 0.16, 0.012, lp=2)
                out[ho:ho + len(hat)] += hat[:len(out) - ho]
            t += beat
    if echo_amt > 0:
        out = out + np.roll(out, int(SR * echo_delay)) * echo_amt
    save(name, out, peak=0.5)

_DM = (73.4, [146.8, 174.6, 220.0]); _BB = (58.3, [116.5, 146.8, 174.6])
_AM_LOW = (55.0, [110.0, 130.8, 164.8]); _C = (65.4, [130.8, 164.8, 196.0])
theme_bgm("bgm_lava", [_DM, _DM, _BB, _AM_LOW, _DM, _DM, _BB, _AM_LOW, _DM, _BB, _C, _AM_LOW],
          arp_step=1.0, arp_wave="tri", arp_vol=0.13, arp_decay=0.30, bass_vol=0.34,
          echo_delay=0.5, echo_amt=0.2, arp_pat=(0, 2, 1, 0), pulse=True)
_CM = (65.4, [261.6, 311.1, 392.0]); _AB = (51.9, [207.7, 261.6, 311.1])
_EB = (77.8, [311.1, 392.0, 466.2]); _BB_HI = (58.3, [233.1, 293.7, 349.2])
theme_bgm("bgm_ice", [_CM, _CM, _AB, _EB, _CM, _CM, _AB, _BB_HI, _CM, _AB, _EB, _BB_HI],
          arp_step=0.5, arp_wave="sine", arp_vol=0.10, arp_decay=0.35, bass_vol=0.16,
          pad_vol=0.03, echo_delay=0.5, echo_amt=0.35)
_EM = (41.2, [164.8, 196.0, 246.9]); _F = (43.7, [174.6, 220.0, 261.6])
_DM_HI = (73.4, [146.8, 174.6, 220.0])
theme_bgm("bgm_void", [_EM, _EM, _F, _EM, _EM, _F, _DM_HI, _EM, _EM, _F, _DM_HI, _EM],
          arp_step=2.0, arp_wave="sine", arp_vol=0.08, arp_decay=0.8, bass_vol=0.26,
          pad_vol=0.05, echo_delay=0.75, echo_amt=0.3, arp_pat=(0, 2), detune=0.004)
_F_LOW = (43.7, [87.3, 110.0, 130.8]); _E_LOW = (41.2, [82.4, 103.8, 123.5])
theme_bgm("bgm_abyss", [_AM_LOW, _AM_LOW, _F_LOW, _C, _AM_LOW, _AM_LOW, _F_LOW, _E_LOW,
                        _AM_LOW, _F_LOW, _C, _E_LOW],
          arp_step=1.0, arp_wave="sine", arp_vol=0.14, arp_decay=0.4, bass_vol=0.32,
          echo_delay=0.5, echo_amt=0.35, arp_pat=(0, 1, 2, 1), pulse=True)
# ---------------- v4.76：场景 BGM 三轨（菜单/营地、精英房、Boss 战） ----------------
# 与五主题同规格 48 秒无缝循环；菜单=G 大调暖琶音慢速（营地感，与地牢小调区分）；
# 精英=A 小调主题琶音加密 + 打击乐层（国际版建议「层主题+打击乐层」的落地形态）；
# Boss=D 小调锯齿快琶音 + 双倍打击乐（快切由 Sfx 交叉淡化承担）。
_GM = (49.0, [196.0, 246.9, 293.7]); _CM_HI = (65.4, [261.6, 329.6, 392.0])
_EM_HI = (82.4, [164.8, 196.0, 246.9]); _DMaj = (73.4, [146.8, 185.0, 220.0])
theme_bgm("bgm_menu", [_GM, _CM_HI, _EM_HI, _DMaj, _GM, _CM_HI, _EM_HI, _DMaj,
                       _GM, _EM_HI, _CM_HI, _DMaj],
          arp_step=1.0, arp_wave="sine", arp_vol=0.12, arp_decay=0.45, bass_vol=0.20,
          pad_vol=0.04, echo_delay=0.5, echo_amt=0.3, arp_pat=(0, 1, 2, 1))
_AM = (55.0, [220.0, 261.6, 329.6]); _F_HI = (87.3, [174.6, 220.0, 261.6])
theme_bgm("bgm_elite", [_AM, _AM, _F_HI, _EM_HI, _AM, _AM, _F_HI, _EM_HI,
                        _AM, _F_HI, _AM, _EM_HI],
          arp_step=0.25, arp_wave="tri", arp_vol=0.13, arp_decay=0.10, bass_vol=0.30,
          echo_delay=0.25, echo_amt=0.18, pulse=True, perc=1)
theme_bgm("bgm_boss", [_DM, _DM, _BB, _DM, _DM, _BB, _AM_LOW, _DM,
                       _DM, _BB, _C, _AM_LOW],
          arp_step=0.25, arp_wave="saw", arp_vol=0.09, arp_decay=0.09, bass_vol=0.36,
          echo_delay=0.25, echo_amt=0.15, arp_pat=(0, 2, 1, 2, 0, 2, 1, 0),
          pulse=True, perc=2)
print("done")
