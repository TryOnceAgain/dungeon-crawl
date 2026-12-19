#!/usr/bin/env python3
"""v4.89 商店手机截图集生成器：既有云机（InstaBox）实拍截图 + 程序化文案边框。

诚实口径：画面本体全部是真实游戏的云机实拍（源文件见 SHOTS 的 src，
版本 v4.62–v4.87，逐张人工看过内容）；本脚本只做裁状态栏/导航栏、
缩放、加标题文案与边框，不改游戏画面内容，不用 AI 图冒充实机画面。
v4.88 新增的竞技场模式尚无实拍图（云机冷却），截图集未含竞技场画面，
文案也不宣称图中可见竞技场；云机恢复后应补拍竞技场并替换/新增一张。

源截图在仓库外 ~/workspace/ui-round/ 下（本机工作目录），缺失时报错退出；
产物写 store-assets/phone-screenshot-0N-<slug>.png（1080x1920，顶层放置
以便 sync-dungeon.sh 的 .gitignore 放行 store-assets/*.png）。
用法：gen_store_screenshots.py [--check]  --check 只校验产物规格不重生成。
"""
import os
import sys

from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.join(os.path.dirname(__file__), "..")
STORE = os.path.join(ROOT, "store-assets")
WORKSPACE = os.path.expanduser("~/workspace")
W, H = 1080, 1920
BG = (20, 16, 30)
BG2 = (26, 21, 40)
GOLD = (245, 197, 66)
CREAM = (240, 234, 220)
LAV = (178, 166, 205)
SERIF_B = "/usr/share/fonts/opentype/noto/NotoSerifCJK-Bold.ttc"
SANS = "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"
# 源图 720x1280 云机截图：裁掉顶部状态栏与底部导航栏后的游戏画面区
CROP = (0, 46, 720, 1196)

# (slug, 标题, 副标题, 源实拍相对路径, 源版本)
SHOTS = [
    ("characters", "七位英雄，各有专属武器",
     "骑士 · 游侠 · 法师 · 刺客 · 唤魂者 · 炼金术士 · 机械师",
     "ui-round/v487/v487_start.png", "v4.87"),
    ("modes", "多种模式，一局一种活法",
     "主线 · 无尽 · 每日挑战 · Boss 连战 · 深渊远征 · 大地图探索等",
     "ui-round/v482/v482_modes.png", "v4.82"),
    ("dungeon", "程序化地牢，层层不一样",
     "探索房间 · 开宝箱 · 找出口，种子码可复现同一局",
     "ui-round/v481/v481_game.png", "v4.81"),
    ("boss", "Boss 连战，阶段血条",
     "击败本轮 Boss，轮间选天赋再战下一轮",
     "ui-round/shots/after-v472/game-aura4.png", "v4.72"),
    ("world", "大地图原野，采集与事件",
     "区域探索 · 地标委托 · 材料与地牢互通",
     "ui-round/v482/v482_world.png", "v4.82"),
    ("craft", "合成装备，词条套装自己搭",
     "药品 · 武器 · 防具合成，稀有词条与套装搭配",
     "ui-round/shots/after-v462/backpack-final.png", "v4.62"),
    ("camp", "营地故人，局外成长",
     "铁匠 · 药剂师委托，残响强化六系天赋",
     "ui-round/shots/after-v465/camp1.png", "v4.65"),
    ("skilltree", "角色技能树，每层二选一",
     "Lv.3 / 6 / 9 解锁，本局选定不可更改",
     "ui-round/v483/v483_tree3.png", "v4.83"),
]


def out_name(i, slug):
    return f"phone-screenshot-{i:02d}-{slug}.png"


def render(shot):
    slug, title, sub, src_rel, _ver = shot
    src = os.path.join(WORKSPACE, src_rel)
    if not os.path.isfile(src):
        raise SystemExit(f"missing source screenshot: {src}")
    im = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(im)
    for r in range(0, H, 48):
        for c in range(0, W, 48):
            if (r // 48 + c // 48) % 7 == 0:
                d.rectangle([c, r, c + 47, r + 47], fill=BG2)
    for fp in (SERIF_B, SANS):
        if not os.path.isfile(fp):
            raise SystemExit(f"missing font {fp} (needs fonts-noto-cjk)")
    f_title = ImageFont.truetype(SERIF_B, 76)
    f_sub = ImageFont.truetype(SANS, 37)
    f_foot = ImageFont.truetype(SANS, 32)
    for text, font in ((title, f_title), (sub, f_sub)):
        if d.textlength(text, font=font) > W - 40:
            raise SystemExit(f"caption too wide: {text}")
    d.text((W / 2, 78), title, font=f_title, fill=GOLD, anchor="ma")
    d.text((W / 2, 196), sub, font=f_sub, fill=LAV, anchor="ma")
    raw = Image.open(src).convert("RGB")
    if raw.size != (720, 1280):
        raise SystemExit(f"source screenshot size {raw.size} != (720, 1280): {src}")
    game = raw.crop(CROP)
    shot_w = 920
    shot_h = round(shot_w * game.height / game.width)
    game = game.resize((shot_w, shot_h), Image.LANCZOS)
    x, y = (W - shot_w) // 2, 308
    im.paste(game, (x, y))
    d.rectangle([x - 3, y - 3, x + shot_w + 2, y + shot_h + 2],
                outline=GOLD, width=4)
    d.text((W / 2, y + shot_h + 34), "地牢探险 · 实时动作 · 离线可玩",
           font=f_foot, fill=CREAM, anchor="ma")
    return im


def check():
    """规格校验：数量/尺寸/模式/非空/文件大小，返回 (pass, fail) 明细行。"""
    lines, ok = [], True
    if len(SHOTS) != 8:
        ok = False
        lines.append(f"FAIL count shots={len(SHOTS)} want 8")
    else:
        lines.append("PASS count 8")
    for i, shot in enumerate(SHOTS, 1):
        path = os.path.join(STORE, out_name(i, shot[0]))
        if not os.path.isfile(path):
            ok = False
            lines.append(f"FAIL missing {out_name(i, shot[0])}")
            continue
        size = os.path.getsize(path)
        with Image.open(path) as im:
            good = im.size == (W, H) and im.mode == "RGB" and size > 50000
            # 非空画面：采样颜色数（纯色/空白图颜色数极低）
            colors = len(im.resize((108, 192)).getcolors(108 * 192) or [])
        good = good and colors > 200
        ok = ok and good
        lines.append(f"{'PASS' if good else 'FAIL'} {out_name(i, shot[0])} "
                     f"{im.size[0]}x{im.size[1]} {im.mode} {size}B colors={colors}")
    # 商店图标与主图规格一并校验
    for name, want in [("icon-512.png", (512, 512)),
                       ("feature-graphic-1024x500.png", (1024, 500))]:
        path = os.path.join(STORE, name)
        if not os.path.isfile(path):
            ok = False
            lines.append(f"FAIL missing {name}")
            continue
        with Image.open(path) as im:
            good = im.size == want and os.path.getsize(path) > 1000
        ok = ok and good
        lines.append(f"{'PASS' if good else 'FAIL'} {name} {want[0]}x{want[1]} "
                     f"{os.path.getsize(path)}B")
    return ok, lines


if __name__ == "__main__":
    if "--check" in sys.argv:
        ok, lines = check()
        print("\n".join(lines))
        print("RESULT", "ok" if ok else "FAIL")
        sys.exit(0 if ok else 1)
    os.makedirs(STORE, exist_ok=True)
    for i, shot in enumerate(SHOTS, 1):
        out = os.path.join(STORE, out_name(i, shot[0]))
        render(shot).save(out, optimize=True)
        print("wrote", out, os.path.getsize(out), "src", shot[3], shot[4])
